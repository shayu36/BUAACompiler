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
    private ScalarGlobalCache() { }
    /**
     * 先排除地址还有其他用途的全局变量，再统计每个函数读写了哪些变量、从哪里返回。
     * 只处理没有其他调用的函数，这样使用副本期间不会有被调函数读到尚未写回的旧值。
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
                    // 只有一处访问时，单独建立副本并不能省下重复的全局访问。
                    if (entry.getValue().size() < 2) continue;
                    IrGlobalValue global = entry.getKey();
                    AllocateInstr slot = new AllocateInstr(global.GetInitializer().GetIrType());
                    // 上一次调用可能已经改过全局变量。所以这里读取本次进入函数时的实际值，不能直接套用声明时的初值。
                    LoadInstr initial = new LoadInstr(global);
                    StoreInstr cache = new StoreInstr(initial, slot);

                    for (Instr instr : entry.getValue()) {
                        // 读取的第一个操作数是地址，写入的第一个是数据、第二个才是地址。换掉地址后，把这次使用从全局变量移到局部槽。
                        int position = instr instanceof LoadInstr ? 0 : 1;
                        instr.GetUseValueList().set(position, slot);
                        global.DeleteUser(instr);
                        slot.AddUse(new IrUse(instr, slot));
                    }
                    // 函数可能提前返回，所以每个返回点前都要把改过的变量写回去。始终只读的变量可以省掉这一步。
                    if (writes.contains(global)) for (ReturnInstr ret : returns) {
                        IrBasicBlock block = ret.GetInBasicBlock();
                        IrBasicBlock epilogue = new IrBasicBlock(IrBuilder.GetBasicBlockName(), f);
                        IrBuilder.SetCurrentBasicBlock(epilogue);
                        new StoreInstr(new LoadInstr(slot), global);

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
