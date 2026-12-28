package optimize;

import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/** 判断一次调用的结果能否由标量实参确定。只有确认没有外部读写等影响，才考虑提前求值或复用上次调用的结果。 */
public final class FunctionEffects {
    private final Set<IrFunction> pure = new HashSet<>();

    /**
     * 对整个模块分析哪些函数的计算结果只依赖实参、调用过程不改变外部可见状态，为调用复用和递归缓存提供依据。
     * 先依据各自的参数和读写行为筛出候选，再沿调用关系反复剔除依赖非候选函数的调用者，直到集合稳定。
     * 这样即使函数自己只做局部运算，间接调用带来的输入输出也不会漏掉。只在候选集合内部递归的函数仍有机会保留。
     */
    public FunctionEffects(IrModule module) {
        for (IrFunction function : module.GetFunctions()) {
            // 第一轮只看函数内部能直接判断的行为。先把合格的函数都放进去，彼此调用或递归本身不会立刻导致排除。
            if (locallyPure(function)) pure.add(function);
        }
        boolean changed;
        do {
            changed = false;
            // 遍历副本并修改原集合，既能让后续检查立刻看见删除，也不会在遍历过程中破坏迭代器。
            for (IrFunction function : new ArrayList<>(pure)) {
                for (IrBasicBlock block : function.GetBasicBlocks()) {
                    for (Instr instr : block.GetInstrList()) {
                        // 即使本函数只操作局部变量，被调函数仍可能影响外部状态。只要有一次调用不在候选集合里，就把调用者也移出。
                        if (instr instanceof CallInstr call && !pure.contains(call.GetTargetFunction())) {
                            // 即使前面已经删过其他函数，这里仍要实际执行删除。把本次是否删掉和本轮已有的变化合在一起。
                            changed |= pure.remove(function);
                        }
                    }
                }
            }
        } while (changed);
    }

    /**
     * 查询传入的函数是否通过本轮局部检查和调用关系检查。返回真时，相同输入的已有结果可以作为复用候选。
     * 这个结论只涉及函数的输入和外部影响。复用时还须确认实参一致、结果已经得到并且在当前路径可用。
     */
    public boolean isPure(IrFunction function) {
        return pure.contains(function);
    }

    /**
     * 检查传入函数自身是否只依赖普通参数和独立的局部标量。允许局部赋值，因为每次调用都有自己的局部状态。
     * 输入输出、外部存储、指针形参和超出独立标量范围的内存访问都可能引入实参之外的影响，因此排除这些候选。
     * 这里只给出本函数内部的初步判断。被调函数是否引入外部影响还要沿调用关系继续分析。
     */
    private boolean locallyPure(IrFunction function) {
        if (function.GetBasicBlocks().isEmpty() || function.GetReturnType().IsVoidType()) return false;
        for (IrParameter parameter : function.GetParameterList()) {
            // 指针参数指向的内容可以随外部写入变化，只有指针值相同不足以保证每次读到相同内容。
            if (parameter.GetIrType().IsPointerType()) return false;
        }
        Set<IrValue> slots = IrSupport.scalarSlots(function);
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 输入输出会直接影响外界，元素取址也超出了只跟踪局部标量的范围。遇到这些行为就停止本次检查。
                if (instr.GetInstrType() == InstrType.IO || instr instanceof GepInstr) return false;
                if (instr instanceof AllocateInstr && !slots.contains(instr)) return false;
                // 读取看第一个操作数，写入看第二个操作数。两个位置都得落在独立的局部槽内，才不会依赖或修改外部数据。
                if (instr instanceof LoadInstr && !slots.contains(instr.GetUseValueList().get(0))) return false;
                if (instr instanceof StoreInstr && !slots.contains(instr.GetUseValueList().get(1))) return false;
            }
        }
        return true;
    }
}
