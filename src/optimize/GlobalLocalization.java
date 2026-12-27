package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/** 如果一个全局标量只有主函数直接读写，就把它放进主函数的局部槽，后续可以像其他局部变量一样传播和分配寄存器。 */
public final class GlobalLocalization {
    private GlobalLocalization() { }
    /** 先从有数值初值的全局量里筛出实际使用的对象。所有读写都在主函数中，且地址没有传出去时，才把它改到局部位置。 */
    public static void run(IrModule module) {
        IrFunction main = module.GetMainFunction();
        Set<IrGlobalValue> candidates = new LinkedHashSet<>();
        for (IrGlobalValue global : module.GetGlobalValues()) {
            if (IrSupport.isNumber(global.GetInitializer())) candidates.add(global);
        }
        Set<IrGlobalValue> used = new HashSet<>();
        for (IrFunction function : module.GetFunctions()) for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 如果程序还能再次调用主函数，局部初始化就会重复执行，原本应当保留下来的全局值会被重置。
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

                // 把原来的读写全部改到新槽上。分配和写入初值的指令统一插到主函数开头，保证任何读取之前都已初始化。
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
