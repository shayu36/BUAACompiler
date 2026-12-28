package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 短函数只有一段顺序执行的代码时，可以把这段计算直接放到调用的位置。
 * 形参换成本次传入的实参，临时值换成本次复制出来的结果，最后把返回的值交给原调用的使用者。
 */
public final class SmallFunctionInline {
    /**
     * 单块内联通过静态方法复制指令。私有构造函数限制实例化，
     * 每个调用点独立维护形参与实参、新旧定义之间的对应关系。
     */
    private SmallFunctionInline() { }

    /**
     * 把传入模块中符合条件的短函数体直接放到调用点，减少实参搬运、建立新栈帧、跳转和返回的开销。
     * 形参与实参合并后，函数内部原本依赖形参的表达式可能出现常量，后续还能继续传播和折叠。
     * 复制会增加调用者的代码量，因此每个调用者本轮最多复制三百条原指令。
     * 只扫描原有调用点，避免本轮内反复复制新增代码。
     */
    public static void run(IrModule module) {
        for (IrFunction caller : module.GetFunctions()) {
            int remaining = 300;
            for (IrBasicBlock block : new ArrayList<>(caller.GetBasicBlocks())) {
                for (Instr instr : new ArrayList<>(block.GetInstrList())) {
                    if (!(instr instanceof CallInstr call)) continue;
                    IrFunction callee = call.GetTargetFunction();
                    // 自调用直接展开会把当前正在处理的函数再复制一遍。其他调用也要先确认被调函数能按顺序完整复制。
                    if (callee == caller || !eligible(callee)) continue;
                    int size = callee.GetBasicBlocks().get(0).GetInstrList().size();
                    // 剩余预算不够就跳过当前调用点，继续找更短的候选。真正完成内联后才扣减指令数。
                    if (size > remaining) continue;
                    OptimizationTrace.inline(call);
                    inline(call, caller, block);
                    remaining -= size;
                }
            }
        }
    }

    /**
     * 判断传入的被调函数能否作为一段顺序执行的代码直接插入调用者。
     * 只接受末尾返回、非空且至多二十四条指令的单块函数。
     * 跳转需要重新连接目标，嵌套调用会增加调用关系，局部数组会增加整段存储空间，这些情形不走这条处理路径。
     * 返回真表示结构适合直线复制，是否实际内联还取决于调用者剩余的复制额度。
     */
    private static boolean eligible(IrFunction function) {
        if (function.GetBasicBlocks().size() != 1) return false;
        List<Instr> instructions = function.GetBasicBlocks().get(0).GetInstrList();
        if (instructions.size() > 24 || instructions.isEmpty()) return false;
        for (Instr instr : instructions) {
            if (IrSupport.isCall(instr) || instr instanceof BranchInstr || instr instanceof JumpInstr) return false;
            if (instr instanceof AllocateInstr alloc && alloc.GetTargetType().IsArrayType()) return false;
        }
        return instructions.get(instructions.size() - 1) instanceof ReturnInstr;
    }

    /**
     * 在指定调用点用函数体副本替换调用指令，参数依次是本次调用、调用者及所在基本块。
     * 先用本次实参替代形参，再让每条复制出的指令使用本次副本产生的值，保留原有计算与读写的先后次序。
     * 原返回指令只用于确定结果。把使用调用结果的地方改成读取这个值后，副本末尾就能直接接回调用者的后续代码。
     * 同一函数在别处仍可正常调用，因为本次改写只替换这个调用点，原函数体仍然独立存在。
     */
    private static void inline(CallInstr call, IrFunction caller, IrBasicBlock block) {
        // 保留生成器原来的插入位置。先往调用者名下的临时块追加副本，整段准备好再插回原调用的位置。
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(), caller);
        Map<IrValue, IrValue> values = new HashMap<>();
        IrFunction callee = call.GetTargetFunction();
        // 按声明顺序把每个形参配到这次传来的实参。函数体内再次读取形参就会取到相应的实参。
        for (int i = 0; i < call.GetParamList().size(); i++) {
            values.put(callee.GetParameterList().get(i), call.GetParamList().get(i));
        }
        IrValue result = null;
        IrBuilder.SetCurrentFunction(caller);
        IrBuilder.SetCurrentBasicBlock(temporary);
        try {
            // 每复制完一条指令，就把旧定义和新定义配成一对。后面再读这个中间结果时，就能找到本次复制出来的那一份。
            for (Instr original : callee.GetBasicBlocks().get(0).GetInstrList()) {
                if (original instanceof ReturnInstr ret) {
                    // 返回的可能是新算出的值或形参，需要查表。若直接返回常量，则沿用原值，不复制返回指令。
                    result = values.getOrDefault(ret.GetReturnValue(), ret.GetReturnValue());
                } else {
                    Instr copy = copy(original, values);
                    utils.CompilerTrace.derive(copy, "单块内联", original, call);
                    // 后一条指令要用前一条的结果时，就能从这里找到刚生成的副本。
                    values.put(original, copy);
                }
            }
        } finally {
            // 即使复制中途退出也恢复原来的生成位置，防止后续指令误入临时块。
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
        if (result != null) OptimizationTrace.replace(call, result, "内联返回值");
        // 有返回值就把原来使用调用结果的地方接到新值上。即使没有返回值，函数体里的写入等操作仍要放回原处。
        if (result != null) call.ModifyAllUsersToNewValue(result);
        // 先保存原下标再删除调用及其使用记录。把每条副本的所属块改正后，从原下标一次插入整段。
        int index = block.GetInstrList().indexOf(call);
        block.GetInstrList().remove(index);
        IrSupport.detach(call);
        for (Instr copy : temporary.GetInstrList()) copy.SetInBasicBlock(block);
        block.GetInstrList().addAll(index, temporary.GetInstrList());
    }

    /**
     * 复制一条普通计算或访存指令，为函数内联和循环展开创建独立的中间结果。
     * 第一个参数提供原指令，第二个参数记录输入替换关系。
     * 原形参换成本次实参，已复制的定义换成本轮副本，
     * 常量等可以共享的输入继续沿用。新指令保留原运算种类和必要的目标类型。
     * 返回的是新的定义对象，后续修改某个副本的使用者或所属基本块时，不会连带修改原来的计算。
     */
    static Instr copy(Instr instr, Map<IrValue, IrValue> values) {
        // 表里找不到的常量或外部对象可以直接沿用。后面的构造函数会按这组新操作数建立各自的使用关系。
        List<IrValue> operands = instr.GetUseValueList().stream().map(v -> values.getOrDefault(v, v)).toList();
        return switch (instr.GetInstrType()) {
            case ALLOCATE -> new AllocateInstr(((AllocateInstr) instr).GetTargetType());
            case LOAD -> new LoadInstr(operands.get(0));
            case STORE -> new StoreInstr(operands.get(0), operands.get(1));
            case GEP -> new GepInstr(operands.get(0), operands.get(1));
            case EXTEND -> new ExtendInstr(operands.get(0), instr.GetIrType());
            case TRUNC -> new TruncInstr(operands.get(0), instr.GetIrType());
            case ALU -> new AluInstr(aluSymbol(((AluInstr) instr).GetOpName()), operands.get(0), operands.get(1));
            case CMP -> new CompareInstr(compareSymbol(((CompareInstr) instr).GetCompareOp()), operands.get(0), operands.get(1));
            default -> throw new IllegalArgumentException("Unsupported inline instruction " + instr.GetInstrType());
        };
    }

    /**
     * 把传入的内部算术操作名还原为创建指令副本时能识别的运算符。
     * 加减乘和有符号除余使用通常的符号，无符号操作保留专门的名称，防止复制后改变高位为一的操作数的解释。
     */
    private static String aluSymbol(String operation) {
        return switch (operation) {
            case "add" -> "+"; case "sub" -> "-"; case "mul" -> "*";
            case "sdiv" -> "/"; case "srem" -> "%"; default -> operation;
        };
    }

    /**
     * 将传入的比较种类还原成构造新比较指令所需的关系表达。
     * 除了大小方向和等号，还要保留有无符号的区别。相同位模式按两种方式比较时，可能进入不同分支。
     */
    private static String compareSymbol(CompareInstr.CompareOp operation) {
        return switch (operation) {
            case EQ -> "=="; case NE -> "!="; case SGT -> ">";
            case SGE -> ">="; case SLT -> "<"; case SLE -> "<=";
            default -> operation.toString().toLowerCase(Locale.ROOT);
        };
    }
}
