package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 将只有一个基本块的短函数体复制到原调用位置。用实参替换形参，按定义顺序重建临时值，
 * 把原调用结果的使用者改接到副本的返回值。
 * 内联后被调函数内部的计算直接出现在调用者中，调用边消失，
 * 跨越原函数边界的常量和重复表达式可以一起化简。
 */
public final class SmallFunctionInline {
    /** 每个调用点单独建立形参与实参、旧结果与新结果的对应关系。 */
    private SmallFunctionInline() { }

    /**
     * 逐个调用者扫描现有调用指令，用被调函数的指令数扣减每个调用者的 300 条复制预算。
     * 遍历快照可以避免新插入的指令干扰本轮扫描。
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
                    OptimizationTrace.inline(call);
                    inline(call, caller, block);
                    remaining -= size;
                }
            }
        }
    }

    /**
     * 以末尾的返回指令为界确认函数体是一段直线计算。单块至多 24 条，遇到调用、
     * 跳转或局部数组就不按这种方式展开。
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
     * 按位置把每个形参换成当前实参，顺序复制函数体。遇到返回时记下对应的新值，
     * 最后替换原调用的所有使用者，将副本插在原调用位置。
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
            // 每复制一条指令就登记它的新结果。后面的计算读取前面已经生成的副本，
            // 不再依赖原函数内部的临时变量。
            for (Instr original : callee.GetBasicBlocks().get(0).GetInstrList()) {
                if (original instanceof ReturnInstr ret) {
                    result = values.getOrDefault(ret.GetReturnValue(), ret.GetReturnValue());
                } else {
                    Instr copy = copy(original, values);
                    utils.CompilerTrace.derive(copy, "单块内联", original, call);
                    values.put(original, copy);
                }
            }
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
        if (result != null) OptimizationTrace.replace(call, result, "内联返回值");
        // 有返回值时将使用者改接到副本的计算结果。无返回值时保留副本中的写入等实际操作，随后移除原调用。
        if (result != null) call.ModifyAllUsersToNewValue(result);
        int index = block.GetInstrList().indexOf(call);
        block.GetInstrList().remove(index);
        IrSupport.detach(call);
        for (Instr copy : temporary.GetInstrList()) copy.SetInBasicBlock(block);
        block.GetInstrList().addAll(index, temporary.GetInstrList());
    }

    /**
     * 先把原操作数逐个换成本次副本里的值，再按原指令种类新建对象。每份副本有自己的结果和使用关系，
     * 常量和未重映射的全局对象可以共享。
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

    /** 将内部运算名还原为新算术指令识别的运算符。普通加减乘除余恢复成符号，其他操作保留原来的名字。 */
    private static String aluSymbol(String operation) {
        return switch (operation) {
            case "add" -> "+"; case "sub" -> "-"; case "mul" -> "*";
            case "sdiv" -> "/"; case "srem" -> "%"; default -> operation;
        };
    }

    /** 将相等和有符号大小比较还原为关系符号。其余比较保留表示符号属性的操作名并转成小写。 */
    private static String compareSymbol(CompareInstr.CompareOp operation) {
        return switch (operation) {
            case EQ -> "=="; case NE -> "!="; case SGT -> ">";
            case SGE -> ">="; case SLT -> "<"; case SLE -> "<=";
            default -> operation.toString().toLowerCase(Locale.ROOT);
        };
    }
}
