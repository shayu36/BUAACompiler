package backend;

import midend.llvm.instr.BranchInstr;
import midend.llvm.value.*;
import optimize.ControlFlow;
import java.util.*;

/** 调整循环头和循环尾在汇编里的相对位置，让一次循环结束后能顺序进入下一次判断。 */
final class BlockLayout {
    /**
     * 调整传入函数中基本块的输出顺序，让循环执行完一轮后顺序进入条件判断，减少每轮回到循环头的无条件跳转。
     * 循环头支配循环尾，说明从入口到尾部的每条路径都经过这个判断点。尾部返回判断点的边就是回边。
     * 只有单一回边且尾部只通往判断块时，才把判断块排到尾部之后。首次进入循环仍从原来的入口到达判断块。
     * 返回的是新的排列顺序。基本块内部的运算、原来的跳转目标和循环首次判断的时机都保持不变。
     */
    static List<IrBasicBlock> order(IrFunction function) {
        ControlFlow flow = new ControlFlow(function);
        flow.computeDominators();
        // 单独复制排列顺序，扫描时仍按原顺序找候选。移动已经找到的块不会打乱后面还没检查的部分。
        List<IrBasicBlock> result = new ArrayList<>(flow.blocks);
        for (IrBasicBlock header : flow.blocks) {
            // 函数入口必须排在最前面。其余块只有末尾按条件分成两条路时，才可能作为这里要找的判断块。
            if (header == flow.blocks.get(0) || header.GetInstrList().isEmpty() ||
                !(header.GetInstrList().get(header.GetInstrList().size() - 1) instanceof BranchInstr)) continue;
            // 到达某个前驱的所有路径都先经过这个循环头，说明从它返回循环头的边是一条回边。
            List<IrBasicBlock> tails = flow.predecessors.get(header).stream()
                .filter(b -> flow.dominators.get(b).contains(header)).toList();
            // 多条回边没法同时紧挨同一个循环头，自己跳回自己的块也无法靠移动改变这条边。
            if (tails.size() != 1 || tails.get(0) == header) continue;
            IrBasicBlock tail = tails.get(0);
            // 只有一个循环尾且它只能回到循环头时，把判断紧接在循环尾之后，每轮就能少跳一次。
            if (flow.successors.get(tail).size() != 1) continue;
            // 先移除原位置再找循环尾的新下标，避免删除靠前的块后把插入位置算偏一格。
            result.remove(header);
            result.add(result.indexOf(tail) + 1, header);
        }
        return result;
    }
}
