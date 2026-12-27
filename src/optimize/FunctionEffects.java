package optimize;

import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/** 判断一次调用的结果能否由标量实参确定。只有确认没有外部读写等影响，才考虑提前求值或复用上次调用的结果。 */
public final class FunctionEffects {
    private final Set<IrFunction> pure = new HashSet<>();

    /**
     * 先检查每个函数自己的操作，再沿调用关系排除不符合条件的函数。
     * 一个函数被排除后，调用它的函数也要重新检查，直到一整轮都没有变化。
     */
    public FunctionEffects(IrModule module) {
        for (IrFunction function : module.GetFunctions()) {
            if (locallyPure(function)) pure.add(function);
        }
        boolean changed;
        do {
            changed = false;
            for (IrFunction function : new ArrayList<>(pure)) {
                for (IrBasicBlock block : function.GetBasicBlocks()) {
                    for (Instr instr : block.GetInstrList()) {
                        // 即使本函数只操作局部变量，被调函数仍可能影响外部状态。只要有一次调用不在候选集合里，就把调用者也移出。
                        if (instr instanceof CallInstr call && !pure.contains(call.GetTargetFunction())) {
                            changed |= pure.remove(function);
                        }
                    }
                }
            }
        } while (changed);
    }

    /** 看函数经过全部检查后是否仍在集合中。仅仅调用自己不会让一个纯递归函数失去资格。 */
    public boolean isPure(IrFunction function) {
        return pure.contains(function);
    }

    /** 先筛出只读写独立局部标量且有返回值的函数。指针形参、数组取址、输入输出和访问其他内存都会让本次检查失败。 */
    private boolean locallyPure(IrFunction function) {
        if (function.GetBasicBlocks().isEmpty() || function.GetReturnType().IsVoidType()) return false;
        for (IrParameter parameter : function.GetParameterList()) {
            if (parameter.GetIrType().IsPointerType()) return false;
        }
        Set<IrValue> slots = IrSupport.scalarSlots(function);
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                if (instr.GetInstrType() == InstrType.IO || instr instanceof GepInstr) return false;
                if (instr instanceof AllocateInstr && !slots.contains(instr)) return false;
                if (instr instanceof LoadInstr && !slots.contains(instr.GetUseValueList().get(0))) return false;
                if (instr instanceof StoreInstr && !slots.contains(instr.GetUseValueList().get(1))) return false;
            }
        }
        return true;
    }
}
