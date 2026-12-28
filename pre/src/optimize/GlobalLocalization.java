package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/** 如果一个全局标量只有主函数直接读写，就把它放进主函数的局部槽，后续可以像其他局部变量一样传播和分配寄存器。 */
public final class GlobalLocalization {
    /**
     * 内联和函数删除会改变全局变量的使用范围。
     * 每轮都在静态入口重新筛选候选，私有构造函数不为它们建立跨轮次的状态。
     */
    private GlobalLocalization() { }
    /**
     * 将传入模块中只由主函数直接读写的全局标量转成主函数入口建立的局部变量，使其参与局部值传播和寄存器分配。
     * 入口先写入原全局初值，随后所有使用处都转向同一局部位置。
     * 其他函数观察不到这个位置，退出时也就无需再写回全局区。
     * 如果程序还会调用主函数，重新进入时局部初始化可能覆盖跨调用应当保留的状态，因此放弃这次转换。
     * 因此数据段即使仍保留全局声明，主函数体中也可能找不到按该标签读写的指令。
     */
    public static void run(IrModule module) {
        IrFunction main = module.GetMainFunction();
        Set<IrGlobalValue> candidates = new LinkedHashSet<>();
        for (IrGlobalValue global : module.GetGlobalValues()) {
            // 先挑有数值初值的全局标量，数组需要按元素处理，不进入这一组候选。
            if (IrSupport.isNumber(global.GetInitializer())) candidates.add(global);
        }
        Set<IrGlobalValue> used = new HashSet<>();
        for (IrFunction function : module.GetFunctions()) for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 如果程序还能再次调用主函数，局部初始化就会重复执行，原本应当保留下来的全局值会被重置。
                if (instr instanceof CallInstr call && call.GetTargetFunction() == main) return;
                List<IrValue> args = instr.GetUseValueList();
                for (int i = 0; i < args.size(); i++) if (args.get(i) instanceof IrGlobalValue global) {
                    // 分开记录确实出现过的全局量和仍然允许局部化的全局量，避免给根本没有使用的变量分配局部空间。
                    used.add(global);
                    // 其他函数也用这个对象，或主函数把地址当作数据传出，都可能让外部读到它，不能只保留主函数的局部副本。
                    if (function != main || !((instr instanceof LoadInstr && i == 0) ||
                        (instr instanceof StoreInstr && i == 1))) candidates.remove(global);
                }
            }
        }
        // 两个集合取交集，留下只被主函数直接读写而且至少使用过一次的变量。
        candidates.retainAll(used);
        if (candidates.isEmpty()) return;
        // 先记下当前正在生成代码的位置。用临时块收集初始化指令，避免把它们追加到原入口末尾的跳转之后。
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(), main);
        IrBuilder.SetCurrentFunction(main);
        IrBuilder.SetCurrentBasicBlock(temporary);
        try {
            for (IrGlobalValue global : candidates) {
                // 每个变量先按初值类型建槽，再把初值存进去。先分配后写入，运行时读取的第一份内容才是原来的全局初值。
                AllocateInstr slot = new AllocateInstr(global.GetInitializer().GetIrType());
                StoreInstr initial = new StoreInstr(global.GetInitializer(), slot);
                utils.CompilerTrace.derive(slot, "全局变量局部化", global);
                utils.CompilerTrace.derive(initial, "全局初值写入局部槽", global);
                // 把原来的读写全部改到新槽上。分配和写入初值的指令统一插到主函数开头，保证任何读取之前都已初始化。
                global.ModifyAllUsersToNewValue(slot);
            }
            IrBasicBlock entry = main.GetBasicBlocks().get(0);
            // 把临时指令的所属块改为主函数入口，再整段插到最前面，保证所有原有使用都排在初始化之后。
            for (Instr instr : temporary.GetInstrList()) instr.SetInBasicBlock(entry);
            entry.GetInstrList().addAll(0, temporary.GetInstrList());
        } finally {
            // 恢复之前的函数和插入点，后面生成的指令就不会落入本次用来收集初值的临时块。
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
