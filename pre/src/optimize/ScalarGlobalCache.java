package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.use.IrUse;
import midend.llvm.value.*;
import java.util.*;

/**
 * 叶函数反复读写同一个全局标量时，先在入口读一次，函数体里改用局部副本。
 * 如果函数改过它，返回前再把副本里的最终值写回全局变量。
 */
public final class ScalarGlobalCache {
    /**
     * 私有构造函数限制创建工具类实例。实际缓存由生成的局部变量承担，每个函数的候选量和写回位置分别分析。
     */
    private ScalarGlobalCache() { }
    /**
     * 减少一个函数执行期间反复访问全局区的次数。
     * 参数包含整个模块，便于先检查全局标量的地址是否可能通过其他途径访问。
     * 选择没有调用和输入输出、且至少两次访问同一候选量的函数。入口读入全局量的当前值，函数内部改用局部副本。
     * 如果函数可能修改该值，就在每个返回点之前写回全局区，使其他函数随后仍能读到更新。只读取的副本不必写回。
     * 每次进入函数都重新取得当前值，因此不同调用之间仍保留全局变量的状态，局部副本则有机会常驻寄存器。
     */
    public static void run(IrModule module) {
        Set<IrGlobalValue> globals = new LinkedHashSet<>();
        // 只收集有数值初值的全局标量。只要它的地址还有直接读取或写入目标以外的用途，就无法保证所有访问都经过副本。
        for (IrGlobalValue g : module.GetGlobalValues()) if (IrSupport.isNumber(g.GetInitializer())) globals.add(g);
        for (IrFunction f : module.GetFunctions()) for (IrBasicBlock b : f.GetBasicBlocks()) for (Instr instr : b.GetInstrList()) {
            List<IrValue> values = instr.GetUseValueList();
            for (int i = 0; i < values.size(); i++) if (values.get(i) instanceof IrGlobalValue g &&
                !((instr instanceof LoadInstr && i == 0) || (instr instanceof StoreInstr && i == 1))) globals.remove(g);
        }
        for (IrFunction f : module.GetFunctions()) {
            // 按全局对象收集访问指令，另记哪些对象发生过写入以及所有可能的返回点。三份记录都要按函数重新建立。
            Map<IrGlobalValue,List<Instr>> uses = new LinkedHashMap<>();
            Set<IrGlobalValue> writes = new HashSet<>();
            List<ReturnInstr> returns = new ArrayList<>();
            boolean leaf = true;
            for (IrBasicBlock b : f.GetBasicBlocks()) for (Instr instr : b.GetInstrList()) {
                // 普通调用或输入输出都可能观察到外部状态，遇到它们就不再把当前函数视为叶函数。
                if (IrSupport.isCall(instr)) leaf = false;
                if (instr instanceof ReturnInstr ret) returns.add(ret);
                // 读取的第一项和写入的第二项才是地址，其他指令不算直接内存访问。按地址把同一对象的读写归到一处。
                IrValue pointer = instr instanceof LoadInstr ? instr.GetUseValueList().get(0) :
                    instr instanceof StoreInstr ? instr.GetUseValueList().get(1) : null;
                if (pointer instanceof IrGlobalValue g && globals.contains(g)) {
                    uses.computeIfAbsent(g, ignored -> new ArrayList<>()).add(instr);
                    if (instr instanceof StoreInstr) writes.add(g);
                }
            }
            // 没有可替换的读写就直接跳过。入口需要的初始化先在临时块中按顺序生成，避免插到原有代码后面。
            if (!leaf || uses.isEmpty()) continue;
            IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
            IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
            IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(), f);
            IrBuilder.SetCurrentFunction(f);
            IrBuilder.SetCurrentBasicBlock(temporary);
            try {
                for (var entry : uses.entrySet()) {
                    // 只有一处访问时，单独建立副本并不能省下重复的全局访问。
                    if (entry.getValue().size() < 2) continue;
                    IrGlobalValue global = entry.getKey();
                    // 局部槽沿用全局初值的类型，之后的读写宽度才能保持不变。
                    AllocateInstr slot = new AllocateInstr(global.GetInitializer().GetIrType());
                    // 上一次调用可能已经改过全局变量。所以这里读取本次进入函数时的实际值，不能直接套用声明时的初值。
                    LoadInstr initial = new LoadInstr(global);
                    // 把刚读出的实际内容写到局部槽。从此函数中原有的访问改读写这个槽，初始化本身仍从全局读取。
                    StoreInstr cache = new StoreInstr(initial, slot);
                    if (utils.CompilerTrace.active()) {
                        for (Instr item : List.of(slot, initial, cache)) utils.CompilerTrace.derive(item, "全局缓存初始化", global);
                        OptimizationTrace.note(entry.getValue().get(0), global.GetIrName() + " 的 " + entry.getValue().size()
                            + " 次访问改用 " + slot.GetIrName() + "，返回时" + (writes.contains(global) ? "写回" : "无需写回"));
                    }
                    for (Instr instr : entry.getValue()) {
                        // 读取的第一个操作数是地址，写入的第一个是数据、第二个才是地址。换掉地址后，把这次使用从全局变量移到局部槽。
                        int position = instr instanceof LoadInstr ? 0 : 1;
                        instr.GetUseValueList().set(position, slot);
                        // 操作数改成局部槽以后，还要把这条指令从全局对象的使用者中移走，加入新槽的使用者集合。
                        global.DeleteUser(instr);
                        slot.AddUse(new IrUse(instr, slot));
                    }
                    // 函数可能提前返回，所以每个返回点前都要把改过的变量写回去。始终只读的变量可以省掉这一步。
                    if (writes.contains(global)) for (ReturnInstr ret : returns) {
                        IrBasicBlock block = ret.GetInBasicBlock();
                        // 为每个返回位置单独生成读取副本和写回全局的两条指令，插到返回之前，随后切回收集入口初始化的临时块。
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
                // 所有变量的初始化准备好后，把它们的所属块改成入口并放到原有指令前面，保证第一次读取就能拿到有效内容。
                IrBasicBlock entry = f.GetBasicBlocks().get(0);
                for (Instr instr : temporary.GetInstrList()) instr.SetInBasicBlock(entry);
                entry.GetInstrList().addAll(0, temporary.GetInstrList());
            } finally {
                // 最后恢复进入本次改写前的生成位置，临时块不再接收指令。
                IrBuilder.SetCurrentFunction(savedFunction);
                IrBuilder.SetCurrentBasicBlock(savedBlock);
            }
        }
    }
}
