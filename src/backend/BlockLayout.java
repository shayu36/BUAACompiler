package backend;

import midend.llvm.instr.BranchInstr;
import midend.llvm.value.*;
import optimize.ControlFlow;
import java.util.*;

/** 调整循环头和循环尾在汇编里的相对位置，让一次循环结束后能顺序进入下一次判断。 */
final class BlockLayout {
    /** 只移动输出顺序表中的基本块。原来的跳转目标仍然有效，生成指令时再去掉跳往相邻块的无条件跳转。 */
    static List<IrBasicBlock> order(IrFunction function) {
        ControlFlow flow = new ControlFlow(function);
        flow.computeDominators();
        List<IrBasicBlock> result = new ArrayList<>(flow.blocks);
        for (IrBasicBlock header : flow.blocks) {
            if (header == flow.blocks.get(0) || header.GetInstrList().isEmpty() ||
                !(header.GetInstrList().get(header.GetInstrList().size() - 1) instanceof BranchInstr)) continue;
            // 到达某个前驱的所有路径都先经过这个循环头，说明从它返回循环头的边是一条回边。
            List<IrBasicBlock> tails = flow.predecessors.get(header).stream()
                .filter(b -> flow.dominators.get(b).contains(header)).toList();
            if (tails.size() != 1 || tails.get(0) == header) continue;
            IrBasicBlock tail = tails.get(0);
            // 只有一个循环尾且它只能回到循环头时，把判断紧接在循环尾之后，每轮就能少跳一次。
            if (flow.successors.get(tail).size() != 1) continue;
            result.remove(header);
            result.add(result.indexOf(tail) + 1, header);
        }
        return result;
    }
}
