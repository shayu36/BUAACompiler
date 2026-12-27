package optimize;

import midend.llvm.IrModule;
import midend.llvm.constant.IrConstantArray;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/** 如果全局对象的内容一直等于初值，读取时就能直接给出那个常量。后面的运算和条件判断也能继续化简。 */
public final class GlobalConstants {
    private GlobalConstants() { }

    /** 先从全局初值收集标量和只读数组。检查完全部函数的用法，再把能确定内容的读取换成常量。 */
    public static boolean run(IrModule module) {
        boolean changed = false;
        Map<IrValue, IrValue> known = new HashMap<>();
        Map<IrValue, IrConstantArray> arrays = new HashMap<>();
        for (IrGlobalValue global : module.GetGlobalValues()) {
            if (isNumber(global.GetInitializer())) known.put(global, global.GetInitializer());
            if (global.GetInitializer() instanceof IrConstantArray array &&
                ArrayUses.onlyAccessedBy(global, LoadInstr.class)) arrays.put(global, array);
        }
        for (IrFunction function : module.GetFunctions()) {
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                for (Instr instr : block.GetInstrList()) {
                    List<IrValue> args = instr.GetUseValueList();
                    for (int i = 0; i < args.size(); i++) {
                        IrValue argument = args.get(i);
                        if (!known.containsKey(argument)) continue;
                        // 读取不会改变初值，写回同一个常量也不会改变它，所以这两种用法都能保留候选。
                        if (instr instanceof LoadInstr && i == 0) continue;
                        if (instr instanceof StoreInstr && i == 1 && isNumber(args.get(0)) &&
                            number(args.get(0)) == number(known.get(argument))) continue;
                        // 出现其他写入或把地址交给别处，就不能保证每次读取都等于初值。即使后来又写回初值，中间的读取也可能已变。
                        known.remove(argument);
                    }
                }
            }
        }
        for (IrFunction function : module.GetFunctions()) {
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                for (Iterator<Instr> iterator = block.GetInstrList().iterator(); iterator.hasNext();) {
                    Instr instr = iterator.next();
                    if (!(instr instanceof LoadInstr load)) continue;
                    IrValue address = load.GetUseValueList().get(0);
                    IrValue value = known.get(address);
                    if (address instanceof GepInstr gep) {
                        IrConstantArray array = arrays.get(gep.GetUseValueList().get(0));
                        IrValue offset = gep.GetUseValueList().get(1);
                        // 数组下标要能直接算出，且位于声明范围内，才能按它查找对应的初值。
                        if (array == null || !isNumber(offset)) continue;
                        int index = signedNumber(offset);
                        if (index < 0 || index >= array.GetArraySize()) continue;
                        var elements = array.GetValues();
                        // 还在数组范围内却没写出初值的元素由零补齐。这里按读取结果的类型构造零。
                        value = index < elements.size() ? elements.get(index) : constant(0, load.GetIrType());
                    }
                    // 先确认替代常量和读取结果类型相同，再让所有使用者改读常量，移除这次读取。
                    if (!isNumber(value) || value.GetIrType() != load.GetIrType()) continue;

                    load.ModifyAllUsersToNewValue(value);
                    detach(load);
                    iterator.remove();
                    changed = true;
                }
            }
        }
        return changed;
    }
}
