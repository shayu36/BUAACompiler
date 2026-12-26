package optimize;

import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 将基本块末尾的跳转转成前驱表和后继表。沿后继可以找可达路径，
 * 沿前驱可以追溯某个值可能从哪里传来。
 */
public final class ControlFlow {
    public final List<IrBasicBlock> blocks;
    public final Map<IrBasicBlock, Set<IrBasicBlock>> successors = new LinkedHashMap<>();
    public final Map<IrBasicBlock, Set<IrBasicBlock>> predecessors = new LinkedHashMap<>();
    public final Map<IrBasicBlock, Set<IrBasicBlock>> dominators = new LinkedHashMap<>();

    /**
     * 先为所有基本块建立空的前驱和后继集合，再按各块末尾的指令建立边。无条件跳转登记一个目标，
     * 条件跳转登记真假两个目标，返回没有后继。
     * 每条边都在终点反向登记起点，后续分析可以顺着执行方向或反着执行方向遍历。
     */
    public ControlFlow(IrFunction function) {
        blocks = function.GetBasicBlocks();
        for (IrBasicBlock block : blocks) {
            successors.put(block, new LinkedHashSet<>());
            predecessors.put(block, new LinkedHashSet<>());
        }
        for (IrBasicBlock block : blocks) {
            List<Instr> instructions = block.GetInstrList();
            if (instructions.isEmpty()) continue;
            Instr last = instructions.get(instructions.size() - 1);
            if (last instanceof JumpInstr jump) successors.get(block).add(jump.GetTargetBlock());
            if (last instanceof BranchInstr branch) {
                successors.get(block).add(branch.GetTrueBlock());
                successors.get(block).add(branch.GetFalseBlock());
            }
            for (IrBasicBlock next : successors.get(block)) predecessors.get(next).add(block);
        }
    }

    /**
     * 用栈从入口深度优先遍历。第一次到达时压入后继，再次处理时记为完成，最后把完成顺序反转。
     * 这样能优先处理多数普通前驱。
     */
    List<IrBasicBlock> reversePostOrder() {
        Set<IrBasicBlock> finished = new LinkedHashSet<>();
        Set<IrBasicBlock> seen = new HashSet<>();
        Deque<IrBasicBlock> stack = new ArrayDeque<>();
        stack.push(blocks.get(0));
        while (!stack.isEmpty()) {
            IrBasicBlock block = stack.peek();
            // 首次遇到块时先将还未访问的后继压栈，当前块留在栈中。再次回到它时记录完成顺序，
            // 已访问集合阻止回边造成无限展开。
            if (seen.add(block)) {
                for (IrBasicBlock next : successors.get(block)) {
                    if (!seen.contains(next)) stack.push(next);
                }
            } else {
                stack.pop();
                finished.add(block);
            }
        }
        List<IrBasicBlock> order = new ArrayList<>(finished);
        Collections.reverse(order);
        return order;
    }

    /**
     * 如果从入口到某块的每条路径都经过另一块，后者就支配前者。入口起初只有自己，
     * 其他块先假设所有块都支配它。
     * 每轮取全部前驱支配集合的交集，再加上当前块，直到稳定。若一条边的终点支配起点，
     * 就找到了循环回边。
     */
    public void computeDominators() {
        IrBasicBlock entry = blocks.get(0);
        for (IrBasicBlock block : blocks) {
            dominators.put(block, new LinkedHashSet<>(block == entry ? List.of(entry) : blocks));
        }
        boolean changed;
        do {
            changed = false;
            for (IrBasicBlock block : blocks) {
                if (block == entry) continue;
                Set<IrBasicBlock> result = new LinkedHashSet<>(blocks);
                // 一个块必须出现在到达所有前驱的路径上，才能在这里继续作为共同的支配块。当前块自身也支配当前块。
                for (IrBasicBlock before : predecessors.get(block)) result.retainAll(dominators.get(before));
                result.add(block);
                if (!result.equals(dominators.get(block))) {
                    dominators.put(block, result);
                    changed = true;
                }
            }
        } while (changed);
    }
}
