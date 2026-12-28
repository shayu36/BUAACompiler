package optimize;

import midend.llvm.IrModule;
import midend.llvm.constant.IrConstantArray;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/** 如果全局对象的内容一直等于初值，读取时就能直接给出那个常量。后面的运算和条件判断也能继续化简。 */
public final class GlobalConstants {
    /**
     * 全局量能否当作常量，要随整个模块的使用情况重新判断。
     * 私有构造函数使这一步只通过静态入口运行，候选表仅在本轮有效。
     */
    private GlobalConstants() { }

    /**
     * 在传入模块中找出始终保持初值的全局内容，用同类型的常量代替读取，让后面的运算和分支继续化简。
     * 标量可以被反复读取，写回相同的常量也不改变结论。发现其他写入或地址被用于别处时，就不再假定内容恒定。
     * 只读数组还要知道具体下标并确认它在范围内。已给初值的元素取原值，声明中未逐项给出的尾部元素按零处理。
     * 返回真表示至少替换过一次读取。某个全局量即使没有声明为常量，也可能因为整个程序从未改变它而省去访存。
     */
    public static boolean run(IrModule module) {
        boolean changed = false;
        Map<IrValue, IrValue> known = new HashMap<>();
        Map<IrValue, IrConstantArray> arrays = new HashMap<>();
        for (IrGlobalValue global : module.GetGlobalValues()) {
            // 标量暂时按声明时的初值登记，后面还要检查是否有写入会改变它。数组则先沿各级元素地址确认只有读取。
            if (isNumber(global.GetInitializer())) known.put(global, global.GetInitializer());
            if (global.GetInitializer() instanceof IrConstantArray array &&
                ArrayUses.onlyAccessedBy(global, LoadInstr.class)) arrays.put(global, array);
        }
        // 先看完所有函数里的使用，才能在任意一个函数里替换读取。另一个函数也可能通过同一全局地址写入。
        for (IrFunction function : module.GetFunctions()) {
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                for (Instr instr : block.GetInstrList()) {
                    List<IrValue> args = instr.GetUseValueList();
                    for (int i = 0; i < args.size(); i++) {
                        IrValue argument = args.get(i);
                        if (!known.containsKey(argument)) continue;
                        // 读取不会改变初值，写回同一个常量也不会改变它，所以这两种用法都能保留候选。
                        if (instr instanceof LoadInstr && i == 0) continue;
                        // 写回与初值相同的常量也不会改变已知内容。其他写入或把地址交给别处都会让这一项失去依据。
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
                    // 逐条检查读取的地址。直接按地址先查标量，若地址来自取元素操作，就拆开数组起点和下标。
                    if (!(instr instanceof LoadInstr load)) continue;
                    IrValue address = load.GetUseValueList().get(0);
                    IrValue value = known.get(address);
                    if (address instanceof GepInstr gep) {
                        IrConstantArray array = arrays.get(gep.GetUseValueList().get(0));
                        IrValue offset = gep.GetUseValueList().get(1);
                        // 数组下标要能直接算出，且位于声明范围内，才能按它查找对应的初值。
                        if (array == null || !isNumber(offset)) continue;
                        // 用有符号下标检查声明范围，负数和越过末项的下标都不能拿去索引初值表。
                        int index = signedNumber(offset);
                        if (index < 0 || index >= array.GetArraySize()) continue;
                        var elements = array.GetValues();
                        // 还在数组范围内却没写出初值的元素由零补齐。这里按读取结果的类型构造零。
                        value = index < elements.size() ? elements.get(index) : constant(0, load.GetIrType());
                    }
                    // 替代常量的类型和读取结果必须一致。先让所有使用者改读常量，再移除读取对地址的使用和这次读取本身。
                    if (!isNumber(value) || value.GetIrType() != load.GetIrType()) continue;
                    OptimizationTrace.replace(load, value, "从全局初始化数据读取");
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
