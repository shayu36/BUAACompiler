package optimize;

import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 通过函数自身的内存读写和调用关系，筛出结果只由标量参数决定的函数。这个结论用于调用求值、
 * 循环缓存和跨调用的内存复用。
 */
public final class FunctionEffects {
    private final Set<IrFunction> pure = new HashSet<>();

    /**
     * 先根据函数自身是否只操作局部数据建立候选集合。若候选函数调用了集合外的函数，
     * 就把它从集合中剔除。
     * 重复检查直到集合稳定，使外部读写与输入输出的影响沿调用关系传播。
     * 只互相调用且自身检查都通过的一组函数可以留在集合中。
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
                        if (instr instanceof CallInstr call && !pure.contains(call.GetTargetFunction())) {
                            changed |= pure.remove(function);
                        }
                    }
                }
            }
        } while (changed);
    }

    /** 查询函数经过多轮剔除后是否还在集合中。纯递归只调用自身时，递归关系本身不会使它出局。 */
    public boolean isPure(IrFunction function) {
        return pure.contains(function);
    }

    /**
     * 检查函数体是否只读写独立的局部标量。指针参数、数组寻址、
     * 输入输出和外部内存访问都会使函数退出候选。后面再单独检查它调用了谁。
     */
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
