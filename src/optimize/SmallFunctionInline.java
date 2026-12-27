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
    private SmallFunctionInline() { }

    /**
     * 每个调用者从三百条指令的预算开始，展开一个函数就扣掉它的指令数。
     * 遍历的是原指令列表的副本，这样在原位置插入和删除指令都不会打乱扫描顺序。
     */
    public static void run(IrModule module) {
        for (IrFunction caller : module.GetFunctions()) {
            int remaining = 300;
            for (IrBasicBlock block : new ArrayList<>(caller.GetBasicBlocks())) {
                for (Instr instr : new ArrayList<>(block.GetInstrList())) {
                    if (!(instr instanceof CallInstr call)) continue;
                    IrFunction callee = call.GetTargetFunction();
                    if (callee == caller || !eligible(callee)) continue;
                    int size = callee.GetBasicBlocks().get(0).GetInstrList().size();
                    if (size > remaining) continue;

                    inline(call, caller, block);
                    remaining -= size;
                }
            }
        }
    }

    /**
     * 确认函数只有一个块，最多二十四条指令，最后一条负责返回。
     * 中间一旦出现调用、跳转或局部数组分配，就不再按一段直线代码复制。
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
     * 先按参数位置建好对应表，再把函数体复制到临时块。遇到返回指令只记下要返回的值。
     * 最后把这段计算插回原调用的位置，后面的指令就能直接用它算出的结果。
     */
    private static void inline(CallInstr call, IrFunction caller, IrBasicBlock block) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(), caller);
        Map<IrValue, IrValue> values = new HashMap<>();
        IrFunction callee = call.GetTargetFunction();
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
                    result = values.getOrDefault(ret.GetReturnValue(), ret.GetReturnValue());
                } else {
                    Instr copy = copy(original, values);

                    values.put(original, copy);
                }
            }
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }

        // 有返回值就把原来使用调用结果的地方接到新值上。即使没有返回值，函数体里的写入等操作仍要放回原处。
        if (result != null) call.ModifyAllUsersToNewValue(result);
        int index = block.GetInstrList().indexOf(call);
        block.GetInstrList().remove(index);
        IrSupport.detach(call);
        for (Instr copy : temporary.GetInstrList()) copy.SetInBasicBlock(block);
        block.GetInstrList().addAll(index, temporary.GetInstrList());
    }

    /**
     * 先查表换掉每个操作数，再按原来的指令种类重建计算。新指令有自己的结果和使用记录，
     * 常量、全局变量等没有换过位置的操作数仍沿用原对象。
     */
    static Instr copy(Instr instr, Map<IrValue, IrValue> values) {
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

    /** 复制算术指令时，把内部记录的加减乘和有符号除余还原成运算符，其他运算沿用原名。 */
    private static String aluSymbol(String operation) {
        return switch (operation) {
            case "add" -> "+"; case "sub" -> "-"; case "mul" -> "*";
            case "sdiv" -> "/"; case "srem" -> "%"; default -> operation;
        };
    }

    /** 相等、不等和有符号的大小比较还原成关系符。其余比较保留原名里的符号信息，避免改变比较的含义。 */
    private static String compareSymbol(CompareInstr.CompareOp operation) {
        return switch (operation) {
            case EQ -> "=="; case NE -> "!="; case SGT -> ">";
            case SGE -> ">="; case SLT -> "<"; case SLE -> "<=";
            default -> operation.toString().toLowerCase(Locale.ROOT);
        };
    }
}
