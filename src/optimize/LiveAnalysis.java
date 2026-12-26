package optimize;

import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 分析程序中每个位置还需要保留哪些值。如果沿某条路径可能先读到旧值再重新定义，
 * 该旧值在这里就活跃。
 * 先记录每个基本块内部的读写，再让后继的需求沿控制流反向传递。
 * 稳定后的入口和出口集合用于分配寄存器及判断写入是否多余。
 */
public final class LiveAnalysis {
    public final ControlFlow flow;
    public final Set<IrValue> slots;
    public final Map<IrBasicBlock, Set<IrValue>> in = new LinkedHashMap<>();
    public final Map<IrBasicBlock, Set<IrValue>> out = new LinkedHashMap<>();
    private final Map<IrBasicBlock, Set<IrValue>> uses = new LinkedHashMap<>();
    private final Map<IrBasicBlock, Set<IrValue>> defs = new LinkedHashMap<>();

    /**
     * 正向扫描每个块，分别收集第一次定义前读过的值和块内定义的值。再反向迭代，
     * 合并各后继的入口活跃集得到本块出口活跃集。
     * 出口集合去掉本块重新定义的值，再加入定义前读取的值，就得到入口集合。
     * 各块的入口和出口都不再变化时结束。
     */
    public LiveAnalysis(IrFunction function) {
        flow = new ControlFlow(function);
        slots = IrSupport.scalarSlots(function);
        for (IrBasicBlock block : flow.blocks) {
            Set<IrValue> use = new LinkedHashSet<>(), def = new LinkedHashSet<>();
            for (Instr instr : block.GetInstrList()) {
                // 若本块先给变量赋值再读取，读取的是本块刚写的新值，进入本块时无需保留旧值。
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
                // 后继只要有一条路还要使用某个值，当前块离开时就得保留它，所以这里取并集。
                for (IrBasicBlock successor : flow.successors.get(block)) next.addAll(in.get(successor));
                Set<IrValue> before = new LinkedHashSet<>(next);
                // 本块的定义会覆盖进入时的旧值，因此从后继需求中减掉这些定义。覆盖前若已读过旧值，
                // 下一步还会把它加回来。
                before.removeAll(defs.get(block));
                before.addAll(uses.get(block));
                // 循环尾的活跃信息会经回边影响下一轮循环头。整轮没有集合变化时才算稳定。
                if (!next.equals(out.get(block)) || !before.equals(in.get(block))) changed = true;
                out.put(block, next);
                in.put(block, before);
            }
        } while (changed);
    }

    /**
     * 普通计算定义自己的结果。写入可独立分析的局部标量时，定义的是这个变量的新值，
     * 分配空间本身不产生变量值。
     */
    public IrValue definition(Instr instr) {
        if (instr instanceof StoreInstr && slots.contains(instr.GetUseValueList().get(1))) {
            return instr.GetUseValueList().get(1);
        }
        return instr.DefValue() && !(instr instanceof AllocateInstr) ? instr : null;
    }

    /**
     * 收集指令读取的形参和计算结果。写局部标量时目标槽的旧值不会被读取，
     * 写数组时仍要读取用于定位的指针。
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
