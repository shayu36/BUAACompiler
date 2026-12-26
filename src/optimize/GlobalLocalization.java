package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 把只有主函数直接读写的全局标量转为主函数局部变量。后续可以做标量传播和寄存器分配，
 * 减少反复访问全局内存。
 */
public final class GlobalLocalization {
    /** 候选变量与使用位置都在扫描当前模块时收集，每一轮独立判断。 */
    private GlobalLocalization() { }
    /**
     * 筛出仅由主函数直接读写、且初值已知的全局标量。在主函数入口为它们建立局部槽并写入初值，
     * 随后把原地址的全部使用者改接到局部槽。
     * 全局定义仍保留在模块里，函数体的实际读写已改为局部操作，后续可以继续传播或分配寄存器。
     */
    public static void run(IrModule module) {
        IrFunction main = module.GetMainFunction();
        Set<IrGlobalValue> candidates = new LinkedHashSet<>();
        for (IrGlobalValue global : module.GetGlobalValues()) {
            if (IrSupport.isNumber(global.GetInitializer())) candidates.add(global);
        }
        Set<IrGlobalValue> used = new HashSet<>();
        for (IrFunction function : module.GetFunctions()) for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 若程序内部还会调用主函数，每次进入都重置局部初值就会改变原全局变量的生命周期。
                if (instr instanceof CallInstr call && call.GetTargetFunction() == main) return;
                List<IrValue> args = instr.GetUseValueList();
                for (int i = 0; i < args.size(); i++) if (args.get(i) instanceof IrGlobalValue global) {
                    used.add(global);
                    if (function != main || !((instr instanceof LoadInstr && i == 0) ||
                        (instr instanceof StoreInstr && i == 1))) candidates.remove(global);
                }
            }
        }
        candidates.retainAll(used);
        if (candidates.isEmpty()) return;
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(), main);
        IrBuilder.SetCurrentFunction(main);
        IrBuilder.SetCurrentBasicBlock(temporary);
        try {
            for (IrGlobalValue global : candidates) {
                AllocateInstr slot = new AllocateInstr(global.GetInitializer().GetIrType());
                StoreInstr initial = new StoreInstr(global.GetInitializer(), slot);
                utils.CompilerTrace.derive(slot, "全局变量局部化", global);
                utils.CompilerTrace.derive(initial, "全局初值写入局部槽", global);
                // 先替换旧地址的所有使用者，再把分配和初始化插入主函数开头，保证首次读取前已有初值。
                global.ModifyAllUsersToNewValue(slot);
            }
            IrBasicBlock entry = main.GetBasicBlocks().get(0);
            for (Instr instr : temporary.GetInstrList()) instr.SetInBasicBlock(entry);
            entry.GetInstrList().addAll(0, temporary.GetInstrList());
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
