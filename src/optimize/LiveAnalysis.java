package optimize;

import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 只要有一条可能的路径会在下次赋值之前读到当前值，这个值在这里就仍然活跃。
 * 分配寄存器时要保留这些值，删除写入时也要先确认后面不会再读它们。
 */
public final class LiveAnalysis {
    public final ControlFlow flow;
    public final Set<IrValue> slots;
    public final Map<IrBasicBlock, Set<IrValue>> in = new LinkedHashMap<>();
    public final Map<IrBasicBlock, Set<IrValue>> out = new LinkedHashMap<>();
    private final Map<IrBasicBlock, Set<IrValue>> uses = new LinkedHashMap<>();
    private final Map<IrBasicBlock, Set<IrValue>> defs = new LinkedHashMap<>();

    /**
     * 先在每个块内向前看，记下进入块时就需要的旧值和块内会写出的新值。
     * 再沿控制流往回推，把后继块需要的值传到前驱，直到每个块入口和出口的活跃集合都稳定。
     */
    public LiveAnalysis(IrFunction function) {
        flow = new ControlFlow(function);
        slots = IrSupport.scalarSlots(function);
        for (IrBasicBlock block : flow.blocks) {
            Set<IrValue> use = new LinkedHashSet<>(), def = new LinkedHashSet<>();
            for (Instr instr : block.GetInstrList()) {
                // 这次读取如果排在本块第一次赋值之前，就要从块外带入旧值。先写再读时，读到的是本块自己写入的新值。
                for (IrValue value : uses(instr)) if (!def.contains(value)) use.add(value);
                IrValue definition = definition(instr);
                if (definition != null) def.add(definition);
            }
            uses.put(block, use);
            defs.put(block, def);
            in.put(block, new LinkedHashSet<>());
            out.put(block, new LinkedHashSet<>());
        }
        boolean changed;
        do {
            changed = false;
            for (int i = flow.blocks.size() - 1; i >= 0; i--) {
                IrBasicBlock block = flow.blocks.get(i);
                Set<IrValue> next = new LinkedHashSet<>();
                // 只要有一个后继要用这个值，离开当前块时就不能丢掉它。因此把全部后继的入口集合合并起来。
                for (IrBasicBlock successor : flow.successors.get(block)) next.addAll(in.get(successor));
                Set<IrValue> before = new LinkedHashSet<>(next);
                // 后继需要的值如果已经在本块重新定义，入口就不用为后继保留旧值。
                // 本块自己在覆盖之前读过的值仍要保留，所以下一步再把这些读取加回来。
                before.removeAll(defs.get(block));
                before.addAll(uses.get(block));
                // 回边会把循环尾的信息带回循环头。必须整轮都没有变化，才能确定入口和出口的集合算完了。
                if (!next.equals(out.get(block)) || !before.equals(in.get(block))) changed = true;
                out.put(block, next);
                in.put(block, before);
            }
        } while (changed);
    }

    /** 一般运算产生自己的结果。写入独立的局部标量时，被重新定义的是这个变量。只分配位置还没有写入变量值。 */
    public IrValue definition(Instr instr) {
        if (instr instanceof StoreInstr && slots.contains(instr.GetUseValueList().get(1))) {
            return instr.GetUseValueList().get(1);
        }
        return instr.DefValue() && !(instr instanceof AllocateInstr) ? instr : null;
    }

    /**
     * 找出执行这条指令之前必须准备好的形参和中间值。写局部标量会覆盖旧值，所以跳过目标槽。
     * 写数组元素时还得先拿到它的地址，用来定位的指针仍属于本次读取。
     */
    public Set<IrValue> uses(Instr instr) {
        Set<IrValue> result = new LinkedHashSet<>();
        List<IrValue> args = instr.GetUseValueList();
        for (int i = 0; i < args.size(); i++) {
            IrValue value = args.get(i);
            if (instr instanceof StoreInstr && i == 1 && slots.contains(value)) continue;
            if (value instanceof IrParameter || value instanceof Instr) result.add(value);
        }
        return result;
    }
}
