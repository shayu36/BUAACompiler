package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/** Fully expand small counted loops left over after affine reduction. */
final class SmallLoopUnroll {
    private static final int MAX_TRIPS = 8;
    private static final int MAX_COPIES = 96;

    private SmallLoopUnroll() { }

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
            List<Instr> work = instructions.subList(0, instructions.size() - 1);
            if (work.size() > 24 || escapes(header, body) || escapes(body, body)) continue;
            int step = stride(work, index, load, body);
            if (step == 0) continue;
            int count = trips(cmp, load, onTrue, number(start), step);
            if (count < 0 || count * work.size() > MAX_COPIES) continue;
            expand(function, header, body, exit, work, count, load, number(start), step, onTrue);
            return true; // Rebuild the CFG before handling another loop.
        }
        return false;
    }

    private static boolean jumpsTo(IrBasicBlock from, IrBasicBlock to) {
        List<Instr> list = from.GetInstrList();
        return !list.isEmpty() && list.get(list.size() - 1) instanceof JumpInstr jump && jump.GetTargetBlock() == to;
    }

    private static boolean escapes(IrBasicBlock block, IrBasicBlock body) {
        for (Instr def : block.GetInstrList()) {
            for (var use : def.GetUseList()) {
                if (!(use.GetUser() instanceof Instr user) ||
                    (user.GetInBasicBlock() != block && user.GetInBasicBlock() != body)) return true;
            }
        }
        return false;
    }

    // The single write must use this iteration's counter, not a pre-loop snapshot.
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

    // Simulate only the comparison and increment. Reject overflow or a ninth trip.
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
                Map<IrValue, IrValue> values = new HashMap<>();
                values.put(load, constant(start + i * step, load.GetIrType()));
                values.put(cmp, constant(onTrue ? 1 : 0, cmp.GetIrType()));
                for (Instr instr : work) values.put(instr, SmallFunctionInline.copy(instr, values));
            }
            new JumpInstr(exit);
            body.GetInstrList().forEach(IrSupport::detach);
            function.GetBasicBlocks().remove(body);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
