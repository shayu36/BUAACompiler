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

    /**
     * 根据传入函数各基本块末尾的跳转建立控制流图，描述程序真正可能经过的路径，供后续分析跨块传递信息。
     * 无条件跳转给出一个去向，条件分支可能有两个去向，
     * 返回没有函数内的后继。块在列表中前后相邻并不能证明二者相通。
     * 每条边同时登记后继和前驱。可达性沿后继查找，汇合点分析和循环体识别则需要反向查找前驱。
     */
    public ControlFlow(IrFunction function) {
        blocks = function.GetBasicBlocks();
        // 先为所有块建空集合，稍后遇到向前或向后的跳转都能直接登记。没有后继的返回块也保留一个空集合。
        for (IrBasicBlock block : blocks) {
            successors.put(block, new LinkedHashSet<>());
            predecessors.put(block, new LinkedHashSet<>());
        }
        for (IrBasicBlock block : blocks) {
            List<Instr> instructions = block.GetInstrList();
            // 空块没有末指令。其余块只看最后一条，因为前面的普通计算不会决定下一步执行哪个块。
            if (instructions.isEmpty()) continue;
            Instr last = instructions.get(instructions.size() - 1);
            // 直接跳转只有一个目标，条件跳转把真假目标都列出来。两个目标相同时，集合会自动合并成一条边。
            if (last instanceof JumpInstr jump) successors.get(block).add(jump.GetTargetBlock());
            if (last instanceof BranchInstr branch) {
                successors.get(block).add(branch.GetTrueBlock());
                successors.get(block).add(branch.GetFalseBlock());
            }
            // 每找到一条从当前块出发的边，也把当前块填进目标块的前驱表，这样同一条边就能双向查询。
            for (IrBasicBlock next : successors.get(block)) predecessors.get(next).add(block);
        }
    }

    /**
     * 从函数入口得到可达基本块的逆后序排列，让沿控制流向前传播的信息尽量在处理使用者之前准备好。
     * 先访问后继再记录完成顺序，最后反转。没有回边时前面的定义通常能先到达后面的读取，循环回边仍需单独考虑。
     * 返回的是分析使用的遍历顺序，实际跳转关系和最终汇编中各块的排列都由其他步骤决定。
     */
    List<IrBasicBlock> reversePostOrder() {
        // 两个集合分别记已经完成的块和已经展开过的块。完成集合还保留插入顺序，最后才能按它的逆序排列。
        Set<IrBasicBlock> finished = new LinkedHashSet<>();
        Set<IrBasicBlock> seen = new HashSet<>();
        Deque<IrBasicBlock> stack = new ArrayDeque<>();
        // 先压入入口块。只沿实际的后继边继续，入口走不到的块不会进入结果。
        stack.push(blocks.get(0));
        while (!stack.isEmpty()) {
            // 先看栈顶但暂不弹出，这样后继退栈后还能回到当前块完成登记。
            IrBasicBlock block = stack.peek();
            // 第一次遇到块时先把它留在栈上，转去访问还没见过的后继。再回到它时才出栈，遇到回边也不会反复进入循环头。
            if (seen.add(block)) {
                for (IrBasicBlock next : successors.get(block)) {
                    if (!seen.contains(next)) stack.push(next);
                }
            } else {
                stack.pop();
                // 同一个块可能由不同前驱压栈多次，集合只保留第一次完成时的位置。
                finished.add(block);
            }
        }
        List<IrBasicBlock> order = new ArrayList<>(finished);
        // 此时最先完成的通常是路径末端，反转列表就得到从入口开始的处理次序。
        Collections.reverse(order);
        return order;
    }

    /**
     * 判断一个基本块是否是到达另一个块的必经之地，把每个块的全部支配者保存在支配表中。
     * 入口只由自己支配。其他块保留所有前驱共同的支配者，再加上自身，反复求交直到不再变化。
     * 公共子表达式消除借此保证复用的结果已经算出。
     * 若一条边的终点支配起点，执行到起点前就经过了终点，这条边还能用于识别循环。
     */
    public void computeDominators() {
        IrBasicBlock entry = blocks.get(0);
        for (IrBasicBlock block : blocks) {
            // 入口只认自身为必经点。其他块先把所有块列为可能的支配者，后面逐轮排除能绕过去的块。
            dominators.put(block, new LinkedHashSet<>(block == entry ? List.of(entry) : blocks));
        }
        boolean changed;
        do {
            changed = false;
            for (IrBasicBlock block : blocks) {
                // 入口没有需要合并的来路，保留初值。其余块每轮都从全集重新求交集。
                if (block == entry) continue;
                Set<IrBasicBlock> result = new LinkedHashSet<>(blocks);
                // 经哪个前驱都绕不开的块，才是所有路径共同经过的块，所以这里取交集。最后还要把当前块自己加回来。
                for (IrBasicBlock before : predecessors.get(block)) result.retainAll(dominators.get(before));
                // 即使所有来路之前没有经过当前块，到达它本身时也一定经过了它，所以把自身补回集合。
                result.add(block);
                if (!result.equals(dominators.get(block))) {
                    dominators.put(block, result);
                    // 这一块的变化也可能缩小后继的支配集合。再走一轮，让改变沿着边传下去，包括循环回边。
                    changed = true;
                }
            }
        } while (changed);
    }
}
