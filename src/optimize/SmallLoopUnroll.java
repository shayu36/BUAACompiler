package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/**
 * 在编译时根据初值、比较关系和固定步长确定迭代次数，再将循环体复制为顺序执行的指令。
 * 每份副本都代入对应轮次的计数值。
 * 原有判断和回边被一次到出口的直接跳转替代。各轮下标和算术操作数变成常量后，
 * 还可以继续化简地址与运算。
 */
final class SmallLoopUnroll {
    private static final int MAX_TRIPS = 8;
    private static final int MAX_COPIES = 96;

    /** 每次分析独立计算轮数和复制量，展开后由调度器重新分析新的控制流。 */
    private SmallLoopUnroll() { }

    /**
     * 找出读取计数器、比较、条件跳转组成的循环头，再从进入循环前的最后一次写入找初值，
     * 从循环体找步长。
     * 模拟得到确切轮数后才复制。每次改写一个循环，原循环体被删除，下一次分析需要重建前驱和后继关系。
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
            // 回到循环头的一侧才是循环体。记录条件为真还是为假时继续，后面模拟判断时沿用同一个方向。
            boolean onTrue = jumpsTo(branch.GetTrueBlock(), header);
            IrBasicBlock body = onTrue ? branch.GetTrueBlock() : branch.GetFalseBlock();
            IrBasicBlock exit = onTrue ? branch.GetFalseBlock() : branch.GetTrueBlock();
            if (body == header || exit == header || body == exit || !jumpsTo(body, header) ||
                flow.predecessors.get(body).size() != 1) continue;
            IrBasicBlock pre = flow.predecessors.get(header).stream().filter(b -> b != body).findFirst().orElseThrow();
            if (!jumpsTo(pre, header)) continue;
            IrValue start = null;
            for (Instr instr : pre.GetInstrList()) {
                if (instr instanceof StoreInstr && instr.GetUseValueList().get(1) == index)
                    start = instr.GetUseValueList().get(0);
            }
            if (!isNumber(start)) continue;
            List<Instr> instructions = body.GetInstrList();
            // 复制时去掉末尾跳回条件块的指令。否则第一份副本执行完就跳走，后面的副本不会被执行。
            List<Instr> work = instructions.subList(0, instructions.size() - 1);
            if (work.size() > 24 || escapes(header, body) || escapes(body, body)) continue;
            int step = stride(work, index, load, body);
            if (step == 0) continue;
            int count = trips(cmp, load, onTrue, number(start), step);
            // 最多展开八轮，所有副本合计最多九十六条指令，避免为了省几次跳转而生成过长的直线代码。
            if (count < 0 || count * work.size() > MAX_COPIES) continue;
            if (utils.CompilerTrace.active()) OptimizationTrace.note(load, "初值 " + number(start)
                + "，步长 " + step + "，展开 " + count + " 次，退出块 " + exit.GetIrName());
            expand(function, header, body, exit, work, count, load, number(start), step, onTrue);
            return true;
        }
        return false;
    }

    /** 检查块末尾是否直接跳到指定块，用于寻找进入循环和回到循环头的两条边。 */
    private static boolean jumpsTo(IrBasicBlock from, IrBasicBlock to) {
        List<Instr> list = from.GetInstrList();
        return !list.isEmpty() && list.get(list.size() - 1) instanceof JumpInstr jump && jump.GetTargetBlock() == to;
    }

    /**
     * 沿每个定义的使用者检查是否还有循环外的引用。展开会删除旧定义，若外部还要直接用它，
     * 就不能只复制循环内部。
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
     * 找出唯一一次写回计数器的指令，追溯其右侧表达式。读取本轮计数器再加常量得到正向步长，
     * 减常量则将常量取负。
     * 若读取来自循环之前，更新用的是固定旧值，就不能当成每一轮都在原值上递增。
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
     * 只模拟比较和计数器更新，不执行实际循环体。每次先按原来左右操作数的位置求出真假，
     * 再看是否走向出口。
     * 第一次就退出时得到零轮。超过八轮还未退出或计数器超出三十二位范围时放弃展开。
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
     * 清掉循环头原来的判断。每轮新建一张替换表，把计数器读数换成初值加轮号乘步长，
     * 再按顺序复制本轮指令。
     * 最后一份副本之后直接跳向出口，解除旧循环体的引用并删去旧块。零轮时只生成出口跳转。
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
                // 每一轮都使用独立的结果映射，防止本轮引用上一份副本的临时值。
                // 通过内存传递的读写仍按原先顺序执行。
                Map<IrValue, IrValue> values = new HashMap<>();
                // 把循环头读取的计数值和本轮进入循环体时的比较结果换成常量。
                // 其他指令的结果随复制逐个加入本轮的替换表。
                values.put(load, constant(start + i * step, load.GetIrType()));
                values.put(cmp, constant(onTrue ? 1 : 0, cmp.GetIrType()));
                for (Instr instr : work) {
                    Instr copy = SmallFunctionInline.copy(instr, values);
                    if (utils.CompilerTrace.active())
                        utils.CompilerTrace.derive(copy, "展开第 " + (i + 1) + " 轮，计数值 " + (start + i * step), instr, load);
                    values.put(instr, copy);
                }
            }
            JumpInstr done = new JumpInstr(exit);
            utils.CompilerTrace.derive(done, "展开后跳至出口", load);
            body.GetInstrList().forEach(IrSupport::detach);
            function.GetBasicBlocks().remove(body);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
