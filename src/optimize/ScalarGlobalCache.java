package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.use.IrUse;
import midend.llvm.value.*;
import java.util.*;

/**
 * 将叶函数反复访问的全局标量暂存在本次调用的局部槽。入口读取一次，函数内部改读写副本，
 * 若改过值则在各个返回点写回。
 */
public final class ScalarGlobalCache {
    /** 各函数的访问次数、写入集合和返回点都在本轮扫描中统计。 */
    private ScalarGlobalCache() { }
    /**
     * 先排除地址可能外传的全局量，再按函数收集直接访问、写入和返回点。
     * 无调用的函数重复使用同一全局标量时，在入口建立局部副本。
     * 将原来的读写重定向到副本。只要函数内存在写入，就在每条返回路径将副本的最终值存回原对象，
     * 使下一次访问能看见更新。
     */
    public static void run(IrModule module) {
        Set<IrGlobalValue> globals = new LinkedHashSet<>();
        for (IrGlobalValue g : module.GetGlobalValues()) if (IrSupport.isNumber(g.GetInitializer())) globals.add(g);
        for (IrFunction f : module.GetFunctions()) for (IrBasicBlock b : f.GetBasicBlocks()) for (Instr instr : b.GetInstrList()) {
            List<IrValue> values = instr.GetUseValueList();
            for (int i = 0; i < values.size(); i++) if (values.get(i) instanceof IrGlobalValue g &&
                !((instr instanceof LoadInstr && i == 0) || (instr instanceof StoreInstr && i == 1))) globals.remove(g);
        }
        for (IrFunction f : module.GetFunctions()) {
            Map<IrGlobalValue,List<Instr>> uses = new LinkedHashMap<>();
            Set<IrGlobalValue> writes = new HashSet<>();
            List<ReturnInstr> returns = new ArrayList<>();
            boolean leaf = true;
            for (IrBasicBlock b : f.GetBasicBlocks()) for (Instr instr : b.GetInstrList()) {
                if (IrSupport.isCall(instr)) leaf = false;
                if (instr instanceof ReturnInstr ret) returns.add(ret);
                IrValue pointer = instr instanceof LoadInstr ? instr.GetUseValueList().get(0) :
                    instr instanceof StoreInstr ? instr.GetUseValueList().get(1) : null;
                if (pointer instanceof IrGlobalValue g && globals.contains(g)) {
                    uses.computeIfAbsent(g, ignored -> new ArrayList<>()).add(instr);
                    if (instr instanceof StoreInstr) writes.add(g);
                }
            }
            if (!leaf || uses.isEmpty()) continue;
            IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
            IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
            IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(), f);
            IrBuilder.SetCurrentFunction(f);
            IrBuilder.SetCurrentBasicBlock(temporary);
            try {
                for (var entry : uses.entrySet()) {
                    if (entry.getValue().size() < 2) continue;
                    IrGlobalValue global = entry.getKey();
                    AllocateInstr slot = new AllocateInstr(global.GetInitializer().GetIrType());
                    // 入口取的是这次进入函数时内存中的当前值。上一次调用可能已经改过它，不能每次都重新使用声明初值。
                    LoadInstr initial = new LoadInstr(global);
                    StoreInstr cache = new StoreInstr(initial, slot);
                    if (utils.CompilerTrace.active()) {
                        for (Instr item : List.of(slot, initial, cache)) utils.CompilerTrace.derive(item, "全局缓存初始化", global);
                        OptimizationTrace.note(entry.getValue().get(0), global.GetIrName() + " 的 " + entry.getValue().size()
                            + " 次访问改用 " + slot.GetIrName() + "，返回时" + (writes.contains(global) ? "写回" : "无需写回"));
                    }
                    for (Instr instr : entry.getValue()) {
                        // 读指令的地址在第一项，写指令的地址在第二项。改完地址同时维护新旧对象的使用者，
                        // 供后续传播和删除使用。
                        int position = instr instanceof LoadInstr ? 0 : 1;
                        instr.GetUseValueList().set(position, slot);
                        global.DeleteUser(instr);
                        slot.AddUse(new IrUse(instr, slot));
                    }
                    // 函数可能从多个分支提前返回。每个返回点前都插入读副本和写全局两步，纯读取的变量无需写回。
                    if (writes.contains(global)) for (ReturnInstr ret : returns) {
                        IrBasicBlock block = ret.GetInBasicBlock();
                        IrBasicBlock epilogue = new IrBasicBlock(IrBuilder.GetBasicBlockName(), f);
                        IrBuilder.SetCurrentBasicBlock(epilogue);
                        new StoreInstr(new LoadInstr(slot), global);
                        if (utils.CompilerTrace.active()) for (Instr item : epilogue.GetInstrList())
                            utils.CompilerTrace.derive(item, "全局缓存写回", global, ret);
                        for (Instr instr : epilogue.GetInstrList()) instr.SetInBasicBlock(block);
                        block.GetInstrList().addAll(block.GetInstrList().indexOf(ret), epilogue.GetInstrList());
                        IrBuilder.SetCurrentBasicBlock(temporary);
                    }
                }
                IrBasicBlock entry = f.GetBasicBlocks().get(0);
                for (Instr instr : temporary.GetInstrList()) instr.SetInBasicBlock(entry);
                entry.GetInstrList().addAll(0, temporary.GetInstrList());
            } finally {
                IrBuilder.SetCurrentFunction(savedFunction);
                IrBuilder.SetCurrentBasicBlock(savedBlock);
            }
        }
    }
}
