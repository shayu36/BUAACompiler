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
     * 求出传入函数中每个基本块入口和出口必须保留哪些值。
     * 某个值只要沿一条可能的路径在下次被覆盖前还会被读，它就是活跃的。
     * 出口活跃集合取所有后继入口集合的并集。
     * 实际运行时可能走任一分支，所以即使只有一个后继需要旧值，也要在出口保留。
     * 入口集合由出口集合扣掉块内已重新定义的值，再补上本块先读后写或只读的旧值。
     * 循环回边让这些集合彼此依赖，需要迭代到稳定。
     * 寄存器分配用它判断哪些值必须同时存在，死存储删除用它判断某一次写入是否还有机会被读取。
     */
    public LiveAnalysis(IrFunction function) {
        // 控制流图告诉我们要把哪些后继的需求合并。独立标量槽则允许把一次内存写入当作一次变量定义。
        flow = new ControlFlow(function);
        slots = IrSupport.scalarSlots(function);
        for (IrBasicBlock block : flow.blocks) {
            // 两个集合只统计本块的行为。一个值可能先被读取再被赋新值，这种情况下两个集合里都会出现它。
            Set<IrValue> use = new LinkedHashSet<>(), def = new LinkedHashSet<>();
            for (Instr instr : block.GetInstrList()) {
                // 这次读取如果排在本块第一次赋值之前，就要从块外带入旧值。先写再读时，读到的是本块自己写入的新值。
                for (IrValue value : uses(instr)) if (!def.contains(value)) use.add(value);
                // 必须先检查操作数，再登记本条指令产生的新值。若赋值右侧用到自己的旧值，旧值仍要从块外带进来。
                IrValue definition = definition(instr);
                if (definition != null) def.add(definition);
            }
            uses.put(block, use);
            defs.put(block, def);
            // 入口和出口都从空集合开始。先前统计的块内读写固定不变，接下来变化的是各块之间传递的需求。
            in.put(block, new LinkedHashSet<>());
            out.put(block, new LinkedHashSet<>());
        }
        boolean changed;
        do {
            changed = false;
            // 从后往前扫描让多数后继先更新。循环回边可能把新的需求带回已处理的块，所以外面还要反复扫描。
            for (int i = flow.blocks.size() - 1; i >= 0; i--) {
                IrBasicBlock block = flow.blocks.get(i);
                Set<IrValue> next = new LinkedHashSet<>();
                // 只要有一个后继要用这个值，离开当前块时就不能丢掉它。因此把全部后继的入口集合合并起来。
                for (IrBasicBlock successor : flow.successors.get(block)) next.addAll(in.get(successor));
                // 复制出口集合再倒推入口，下面删掉本块定义的值时，不能连出口记录也一起改掉。
                Set<IrValue> before = new LinkedHashSet<>(next);
                // 后继需要的值如果已经在本块重新定义，入口就不用为后继保留旧值。
                // 本块自己在覆盖之前读过的值仍要保留，所以下一步再把这些读取加回来。
                before.removeAll(defs.get(block));
                // 块内第一次赋值前就读过的值必须补回来，哪怕本块后面又覆盖了它。
                before.addAll(uses.get(block));
                // 回边会把循环尾的信息带回循环头。必须整轮都没有变化，才能确定入口和出口的集合算完了。
                if (!next.equals(out.get(block)) || !before.equals(in.get(block))) changed = true;
                // 分别记住离开本块和刚进入本块时必须保留的值。所有块的两份记录都没变，才算传递完毕。
                out.put(block, next);
                in.put(block, before);
            }
        } while (changed);
    }

    /**
     * 确定传入指令会产生哪个新值或覆盖哪个旧值，作为反向推算活跃范围时的删除依据。
     * 普通计算由指令自身代表结果。对独立标量的写入会替换变量内容，所以把目标存储位置视为本次定义。
     * 单纯预留局部空间不会给变量赋初值。没有可跟踪的新定义时返回空值，原有活跃信息继续向前传递。
     */
    public IrValue definition(Instr instr) {
        if (instr instanceof StoreInstr && slots.contains(instr.GetUseValueList().get(1))) {
            // 写入指令的第一项是新数据，第二项才是被覆盖的位置。倒推时要移除的是这个位置的新值。
            return instr.GetUseValueList().get(1);
        }
        // 分配空间只确定局部对象放在哪里，尚未给它的内容赋值。其余能产生结果的指令就在这里定义自己的结果。
        return instr.DefValue() && !(instr instanceof AllocateInstr) ? instr : null;
    }

    /**
     * 找出执行传入指令前必须准备好的形参或中间值。返回集合中的每个值都要加入这条指令之前的活跃集合。
     * 给独立标量赋值只需要新数据，无须读取即将被覆盖的旧内容。
     * 若右侧还用到了旧值，前面的读取会单独体现这次依赖。
     * 通过普通指针写内存时还必须知道目标地址，因此指针本身也要作为输入保留。
     */
    public Set<IrValue> uses(Instr instr) {
        Set<IrValue> result = new LinkedHashSet<>();
        List<IrValue> args = instr.GetUseValueList();
        for (int i = 0; i < args.size(); i++) {
            IrValue value = args.get(i);
            // 只排除独立槽充当写入目标的情况。写进去的数据仍然要读，因此第一个操作数继续参加分析。
            if (instr instanceof StoreInstr && i == 1 && slots.contains(value)) continue;
            // 字面常量随时可以重新装入，全局标签和块标签也有自己的定位方式，不用为它们保留先前的一次计算。
            if (value instanceof IrParameter || value instanceof Instr) result.add(value);
        }
        return result;
    }
}
