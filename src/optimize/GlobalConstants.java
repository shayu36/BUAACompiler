package optimize;

import midend.llvm.IrModule;
import midend.llvm.constant.IrConstantArray;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/**
 * 从全局初值推导程序执行期间始终已知的内容。把对这些标量和只读数组固定元素的读取替换成常量，
 * 让后续算术与分支继续折叠。
 */
public final class GlobalConstants {
    /** 每次从当前模块的初始化数据重新收集候选，前一轮内联或展开后新出现的常量下标也能被发现。 */
    private GlobalConstants() { }

    /**
     * 先假设有数值初值的全局标量保持原值，再扫描所有函数排除可能改变它的用法。
     * 数组则沿地址的全部用途验证只读。
     * 第二遍找到确定的读取后，修改所有使用者并删去读取。若有替换发生，调度器就可以继续化简。
     */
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
                        // 只读或再次写入相同常量都不改变已知值。其他写入和地址外传会使该标量退出候选。
                        if (instr instanceof LoadInstr && i == 0) continue;
                        if (instr instanceof StoreInstr && i == 1 && isNumber(args.get(0)) &&
                            number(args.get(0)) == number(known.get(argument))) continue;
                        // 只要出现一次无法证明保持原值的使用，就删除这个候选。后续即使又写回初值，
                        // 也无法据此替换所有读取。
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
                        if (array == null || !isNumber(offset)) continue;
                        int index = signedNumber(offset);
                        if (index < 0 || index >= array.GetArraySize()) continue;
                        var elements = array.GetValues();
                        // 下标仍在声明长度内但超过显式初始化列表时，该位置由隐式补零得到，直接构造对应类型的零。
                        value = index < elements.size() ? elements.get(index) : constant(0, load.GetIrType());
                    }
                    // 替换值还要与原读取的位宽一致。改接使用者后移除读取，标记本轮已改变，后续可以继续折叠常量。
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
