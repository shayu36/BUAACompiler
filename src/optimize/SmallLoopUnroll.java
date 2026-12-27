package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/**
 * 如果编译时就能确定循环执行几轮，就把循环体按轮次排开。每一份都代入这一轮的计数值。
 * 执行完一份直接接着执行下一份，最后跳到出口，中间不必反复判断条件。
 */
final class SmallLoopUnroll {
    private static final int MAX_TRIPS = 8;
    private static final int MAX_COPIES = 96;

    private SmallLoopUnroll() { }

    /**
     * 先认出循环头里连续的读取、比较和条件跳转，再到循环外找计数初值，到循环体里找步长。
     * 用这两个数模拟条件判断，能确定轮数才展开。改完一个循环就结束本轮，下一轮再看新的控制流。
     */
    static boolean run(IrFunction function) {
        if (function.GetBasicBlocks().stream().mapToInt(b -> b.GetInstrList().size()).sum() > 500) return false;
        ControlFlow flow = new ControlFlow(function);
        Set<IrValue> slots = scalarSlots(function);
        for (IrBasicBlock header : flow.blocks) {
            List<Instr> test = header.GetInstrList();
            if (test.size() != 3 || !(test.get(0) instanceof LoadInstr load) ||
                !(test.get(1) instanceof CompareInstr cmp) || !(test.get(2) instanceof BranchInstr branch) ||
                branch.GetCond() != cmp || !load.GetIrType().IsInt32Type() ||
                flow.predecessors.get(header).size() != 2) continue;
            IrValue index = load.GetUseValueList().get(0);
            if (!slots.contains(index)) continue;
            // 条件成立也可能是退出循环。先看哪一侧会跳回来，后面模拟时就知道比较结果为真究竟是继续还是退出。
            boolean onTrue = jumpsTo(branch.GetTrueBlock(), header);
            IrBasicBlock body = onTrue ? branch.GetTrueBlock() : branch.GetFalseBlock();
            IrBasicBlock exit = onTrue ? branch.GetFalseBlock() : branch.GetTrueBlock();
            if (body == header || exit == header || body == exit || !jumpsTo(body, header) ||
                flow.predecessors.get(body).size() != 1) continue;
            IrBasicBlock pre = flow.predecessors.get(header).stream().filter(b -> b != body).findFirst().orElseThrow();
            if (!jumpsTo(pre, header)) continue;
            IrValue start = null;
            for (Instr instr : pre.GetInstrList()) {
                // 同一个计数器可能被赋值多次。从前往后不断更新，最后留下的才是第一次判断时读到的值。
                if (instr instanceof StoreInstr && instr.GetUseValueList().get(1) == index)
                    start = instr.GetUseValueList().get(0);
            }
            if (!isNumber(start)) continue;
            List<Instr> instructions = body.GetInstrList();
            // 最后一条是回到循环头的跳转。如果也复制进去，第一份执行完就会跳走，后面的副本都执行不到。
            List<Instr> work = instructions.subList(0, instructions.size() - 1);
            if (work.size() > 24 || escapes(header, body) || escapes(body, body)) continue;
            int step = stride(work, index, load, body);
            if (step == 0) continue;
            int count = trips(cmp, load, onTrue, number(start), step);
            // 轮数和复制量要一起看。最多展开八轮，所有副本加起来不超过九十六条指令。
            if (count < 0 || count * work.size() > MAX_COPIES) continue;

            expand(function, header, body, exit, work, count, load, number(start), step, onTrue);
            return true;
        }
        return false;
    }

    /** 看块末尾是否无条件跳到目标块。进入循环的前置块和执行完一轮的循环体都要跳到循环头。 */
    private static boolean jumpsTo(IrBasicBlock from, IrBasicBlock to) {
        List<Instr> list = from.GetInstrList();
        return !list.isEmpty() && list.get(list.size() - 1) instanceof JumpInstr jump && jump.GetTargetBlock() == to;
    }

    /**
     * 展开会删掉循环头和循环体里的旧定义。逐个检查谁还在用这些结果，
     * 一旦外面的指令也直接依赖它们，只改循环内部就会留下找不到来源的值。
     */
    private static boolean escapes(IrBasicBlock block, IrBasicBlock body) {
        for (Instr def : block.GetInstrList()) {
            for (var use : def.GetUseList()) {
                if (!(use.GetUser() instanceof Instr user) ||
                    (user.GetInBasicBlock() != block && user.GetInBasicBlock() != body)) return true;
            }
        }
        return false;
    }

    /**
     * 找到唯一一次写回计数器的操作，沿写入的值往前看。只有读出本轮计数再加减常数，才有固定步长。
     * 如果读的是进循环前的值，每轮都会从同一个旧值开始，不能把它当作逐轮递增。
     */
    private static int stride(List<Instr> work, IrValue index, LoadInstr test, IrBasicBlock body) {
        AluInstr update = null;
        for (Instr instr : work) {
            if (isPure(instr) || instr instanceof LoadInstr) continue;
            if (!(instr instanceof StoreInstr store)) return 0;
            if (store.GetUseValueList().get(1) != index) continue;
            if (update != null || !(store.GetUseValueList().get(0) instanceof AluInstr op)) return 0;
            update = op;
        }
        if (update == null || update.GetInBasicBlock() != body) return 0;
        IrValue a = update.GetUseValueList().get(0), b = update.GetUseValueList().get(1);
        if (isNumber(a) && update.GetOpName().equals("add")) {
            IrValue swap = a; a = b; b = swap;
        }
        if (!isNumber(b) || !(a instanceof LoadInstr read) || read.GetUseValueList().get(0) != index ||
            (read != test && read.GetInBasicBlock() != body)) return 0;
        return switch (update.GetOpName()) {
            case "add" -> number(b);
            case "sub" -> -number(b);
            default -> 0;
        };
    }

    /**
     * 只模拟每轮的比较和计数更新。计数器放在比较符的哪一侧、比较结果为真时走哪一侧，都照原代码处理。
     * 第一次就退出说明执行零轮。超过八轮还没退出，或者计数越界，就保留循环。
     */
    private static int trips(CompareInstr cmp, LoadInstr load, boolean onTrue, int start, int step) {
        List<IrValue> args = cmp.GetUseValueList();
        boolean left = args.get(0) == load;
        IrValue bound = args.get(left ? 1 : 0);
        if (args.get(left ? 0 : 1) != load || !isNumber(bound)) return -1;
        int limit = number(bound);
        long index = start;
        for (int n = 0; n <= MAX_TRIPS; n++, index += step) {
            if (index < Integer.MIN_VALUE || index > Integer.MAX_VALUE) return -1;
            long a = left ? index : limit, b = left ? limit : index;
            boolean condition;
            switch (cmp.GetCompareOp()) {
                case EQ -> condition = a == b;
                case NE -> condition = a != b;
                case SLT -> condition = a < b;
                case SLE -> condition = a <= b;
                case SGT -> condition = a > b;
                case SGE -> condition = a >= b;
                default -> { return -1; }
            }
            if (condition != onTrue) return n;
        }
        return -1;
    }

    /**
     * 去掉循环头原来的判断，把各轮的指令依次写进这个块，再补一条到出口的跳转。
     * 原来的循环体和回边都用不上了。若执行零轮，块里就只剩下跳转。
     */
    private static void expand(IrFunction function, IrBasicBlock header, IrBasicBlock body, IrBasicBlock exit,
                               List<Instr> work, int count, LoadInstr load, int start, int step, boolean onTrue) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(header);
        try {
            Instr cmp = header.GetInstrList().get(1);
            header.GetInstrList().forEach(IrSupport::detach);
            header.GetInstrList().clear();
            for (int i = 0; i < count; i++) {
                // 每轮都重新建表。这样本轮引用的中间结果来自本轮的副本，原来通过内存传递的值仍按顺序读写。
                Map<IrValue, IrValue> values = new HashMap<>();
                // 初值加上轮号乘步长，就是本轮读到的计数。既然已经进入循环体，比较结果也能按分支方向直接确定。
                values.put(load, constant(start + i * step, load.GetIrType()));
                values.put(cmp, constant(onTrue ? 1 : 0, cmp.GetIrType()));
                for (Instr instr : work) {
                    Instr copy = SmallFunctionInline.copy(instr, values);

                    values.put(instr, copy);
                }
            }
            JumpInstr done = new JumpInstr(exit);

            body.GetInstrList().forEach(IrSupport::detach);
            function.GetBasicBlocks().remove(body);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
