package optimize;

import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/** 从每个基本块的末尾找出可能走到的下一块。沿后继能找到从这里出发的路径，沿前驱能查到哪些路径会在这里汇合。 */
public final class ControlFlow {
    public final List<IrBasicBlock> blocks;
    public final Map<IrBasicBlock, Set<IrBasicBlock>> successors = new LinkedHashMap<>();
    public final Map<IrBasicBlock, Set<IrBasicBlock>> predecessors = new LinkedHashMap<>();
    public final Map<IrBasicBlock, Set<IrBasicBlock>> dominators = new LinkedHashMap<>();

    /** 先给每个块准备前驱表和后继表。无条件跳转只有一个目标，条件分支登记真假两个目标，返回指令没有后继。 */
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
            // 每找到一条从当前块出发的边，也把当前块填进目标块的前驱表，这样同一条边就能双向查询。
            for (IrBasicBlock next : successors.get(block)) predecessors.get(next).add(block);
        }
    }

    /** 从入口深度优先遍历，等一个块的后继都处理过再记下这个块。把完成顺序反过来，大多数普通前驱就能排在后继之前。 */
    List<IrBasicBlock> reversePostOrder() {
        Set<IrBasicBlock> finished = new LinkedHashSet<>();
        Set<IrBasicBlock> seen = new HashSet<>();
        Deque<IrBasicBlock> stack = new ArrayDeque<>();
        stack.push(blocks.get(0));
        while (!stack.isEmpty()) {
            IrBasicBlock block = stack.peek();
            // 第一次遇到块时先把它留在栈上，转去访问还没见过的后继。再回到它时才出栈，遇到回边也不会反复进入循环头。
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
     * 从入口走到某块的每条路径都经过同一个块，就说这个块支配它。
     * 入口只受自己支配。其他块先把所有块都当作候选，每轮排除并非必经的块，直到集合不再变化。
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
                // 经哪个前驱都绕不开的块，才是所有路径共同经过的块，所以这里取交集。最后还要把当前块自己加回来。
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
