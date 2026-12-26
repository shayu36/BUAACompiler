package backend;

import midend.llvm.instr.BranchInstr;
import midend.llvm.value.*;
import optimize.ControlFlow;
import java.util.*;

/**
 * 改变基本块在汇编里的排列顺序，使循环尾更容易直接接上下一次条件判断。
 * 各条边的实际目标仍由原跳转指令指定。
 */
final class BlockLayout {
    /**
     * 复制基本块顺序表，找出带条件分支且支配回边起点的循环头。
     * 只有一个回边起点且它的唯一后继是循环头时，将循环头排在它之后。
     * 块之间的逻辑边保持不变。循环尾可以顺序进入条件判断，后端便能省掉每轮执行一次的无条件回跳。
     */
    static List<IrBasicBlock> order(IrFunction function) {
        ControlFlow flow = new ControlFlow(function);
        flow.computeDominators();
        List<IrBasicBlock> result = new ArrayList<>(flow.blocks);
        for (IrBasicBlock header : flow.blocks) {
            if (header == flow.blocks.get(0) || header.GetInstrList().isEmpty() ||
                !(header.GetInstrList().get(header.GetInstrList().size() - 1) instanceof BranchInstr)) continue;
            List<IrBasicBlock> tails = flow.predecessors.get(header).stream()
                .filter(b -> flow.dominators.get(b).contains(header)).toList();
            if (tails.size() != 1 || tails.get(0) == header) continue;
            IrBasicBlock tail = tails.get(0);
            if (flow.successors.get(tail).size() != 1) continue;
            result.remove(header);
            result.add(result.indexOf(tail) + 1, header);
        }
        return result;
    }
}
