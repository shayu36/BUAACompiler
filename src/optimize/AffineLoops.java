package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.type.IrBaseType;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/**
 * 先看执行一轮以后，每个变量的值能不能写成若干个旧值乘上固定系数再加常数。
 * 轮数已知时，把一轮的变化写成矩阵，求出所有轮次合起来的效果。轮数要到运行时才知道时，
 * 再看能不能用等差数列求和，直接算出循环结束时各变量的值。
 */
public final class AffineLoops {
    private AffineLoops() { }
    /** 看一个块最后怎么离开，就能判断它是分成两条路还是直接跳回去。空块没有可供判断的末指令。 */
    private static Instr last(IrBasicBlock b) {
        return b.GetInstrList().isEmpty() ? null : b.GetInstrList().get(b.GetInstrList().size() - 1);
    }

    /**
     * 从循环头的条件跳转出发，找到循环外的入口、执行一轮的循环体和出口。
     * 按原顺序跟踪每次读写，推导出计数器的步长以及其他变量的变化。能直接算出最终值时才替换循环。
     */
    public static boolean run(IrFunction function) {
        ControlFlow flow = new ControlFlow(function);
        flow.computeDominators();
        Set<IrValue> slots = scalarSlots(function);
        for (IrBasicBlock header : new ArrayList<>(flow.blocks)) {
            if (!(last(header) instanceof BranchInstr branch) ||
                !(branch.GetCond() instanceof CompareInstr compare)) continue;
            IrBasicBlock body = branch.GetTrueBlock(), exit = branch.GetFalseBlock();
            CompareInstr.CompareOp condition = compare.GetCompareOp();
            // 先看哪条路会回到循环头。如果条件为假才继续，就交换循环体和出口，同时把比较关系取反。
            // 这样后面都可以按条件成立就继续来计算轮数。
            if (!(last(body) instanceof JumpInstr candidateBack && candidateBack.GetTargetBlock() == header) &&
                last(exit) instanceof JumpInstr reverseBack && reverseBack.GetTargetBlock() == header) {
                IrBasicBlock swap = body; body = exit; exit = swap;
                condition = switch (condition) {
                    case EQ -> CompareInstr.CompareOp.NE; case NE -> CompareInstr.CompareOp.EQ;
                    case SLT -> CompareInstr.CompareOp.SGE; case SGE -> CompareInstr.CompareOp.SLT;
                    case SGT -> CompareInstr.CompareOp.SLE; case SLE -> CompareInstr.CompareOp.SGT;
                    case ULT -> CompareInstr.CompareOp.UGE; case UGE -> CompareInstr.CompareOp.ULT;
                    case UGT -> CompareInstr.CompareOp.ULE; case ULE -> CompareInstr.CompareOp.UGT;
                };
            }
            if (body == header || exit == header || body == exit ||
                !(last(body) instanceof JumpInstr back) || back.GetTargetBlock() != header ||
                flow.predecessors.get(body).size() != 1 || flow.predecessors.get(header).size() != 2) continue;
            IrBasicBlock loopBody = body;
            IrBasicBlock pre = flow.predecessors.get(header).stream().filter(b -> b != loopBody).findFirst().orElse(null);
            if (pre == null || !(last(pre) instanceof JumpInstr enter) || enter.GetTargetBlock() != header) continue;
            List<IrValue> args = compare.GetUseValueList();
            if (!(args.get(0) instanceof LoadInstr indexLoad) || !args.get(0).GetIrType().IsInt32Type()) continue;
            IrValue index = indexLoad.GetUseValueList().get(0), bound = args.get(1);
            if (!slots.contains(index)) continue;
            Set<IrBasicBlock> loop = Set.of(header, body);
            // 循环体会被整段替换，外部如果还要用里面的中间结果，就不能删。
            // 循环头的结果单独记录，有些改写可以在算完最终值后再回到循环头做最后一次判断。
            boolean escapes = false, headerEscapes = false;
            for (IrBasicBlock b : loop) for (Instr instr : b.GetInstrList()) {
                if (instr.GetUseList().stream().anyMatch(use -> !(use.GetUser() instanceof Instr user) ||
                    !loop.contains(user.GetInBasicBlock()))) {
                    if (b == header) headerEscapes = true; else escapes = true;
                }
            }
            if (escapes) continue;
            // 一张表跟踪每个局部变量当前等于什么，另一张表记住每条指令当时算出了什么。
            // 同一变量后来即使被改写，先前读出来的中间结果也不会跟着变。
            LinkedHashMap<IrValue, Form> state = new LinkedHashMap<>();
            Map<IrValue, Form> expressions = new HashMap<>();
            Set<IrValue> written = new LinkedHashSet<>();
            boolean valid = true;
            for (IrBasicBlock b : List.of(header, body)) for (Instr instr : b.GetInstrList()) {
                List<IrValue> operands = instr.GetUseValueList();
                if (instr instanceof BranchInstr || instr instanceof JumpInstr || instr == compare) continue;
                Form form = null;
                if (instr instanceof LoadInstr) {
                    IrValue pointer = operands.get(0);
                    if (!slots.contains(pointer) || !instr.GetIrType().IsInt32Type()) { valid = false; break; }
                    // 第一次读这个位置时，先把它当成本轮开始时的值。前面若写过，读到的就应该是刚写入的表达式。
                    form = state.computeIfAbsent(pointer, Form::variable);
                } else if (instr instanceof StoreInstr) {
                    IrValue pointer = operands.get(1);
                    form = resolve(operands.get(0), expressions, pre, flow);
                    if (b == header || !slots.contains(pointer) || !operands.get(0).GetIrType().IsInt32Type() || form == null) { valid = false; break; }
                    state.put(pointer, form);
                    written.add(pointer);
                    continue;
                } else if (instr instanceof AluInstr alu) {
                    Form a = resolve(operands.get(0), expressions, pre, flow);
                    Form c = resolve(operands.get(1), expressions, pre, flow);
                    if (a != null && c != null && instr.GetIrType().IsInt32Type()) {
                        form = switch (alu.GetOpName()) {
                            case "add" -> a.plus(c, 1);
                            case "sub" -> a.plus(c, -1);
                            // 乘常数时，把每一项的系数和常数项一起放大即可。两边都含变量就会出现变量相乘，现有的系数表表示不了。
                            case "mul" -> a.isConstant() ? c.scale(a.constant) : c.isConstant() ? a.scale(c.constant) : null;
                            default -> null;
                        };
                    }
                }
                if (form == null) { valid = false; break; }
                expressions.put(instr, form);
            }
            if (!valid || !written.contains(index)) continue;
            Form update = state.get(index);
            // 计数器每轮应该在旧值上加一个固定的数。确认只剩计数器自身且系数为一，剩下的常数项才是步长。
            if (update.terms.size() != 1 || update.terms.getOrDefault(index, 0) != 1) continue;
            int step = update.constant;
            IrValue startValue = null;
            for (Instr instr : pre.GetInstrList()) if (instr instanceof StoreInstr && instr.GetUseValueList().get(1) == index) startValue = instr.GetUseValueList().get(0);
            // 循环只把计数器逐次加一，严格小于上界时继续。只要能进入循环，最后就会刚好停在上界。
            // 保留入口判断，初值已经达到或超过上界时就不会误改计数器。
            if (!headerEscapes && step == 1 && written.size() == 1 && condition == CompareInstr.CompareOp.SLT &&
                resolve(bound, expressions, pre, flow) != null && !expressions.containsKey(bound)) {
                rewriteEmpty(function, body, exit, index, bound);
                return true;
            }
            Form boundForm = resolve(bound, expressions, pre, flow);
            // 初值或边界要等到运行时才能确定。先确认每轮只走一步、边界不会被改写，再看其他变量能否各自求出最终值。
            if (!isNumber(bound) || !isNumber(startValue)) {
                boolean forward = step == 1 && (condition == CompareInstr.CompareOp.SLT || condition == CompareInstr.CompareOp.NE);
                boolean backward = step == -1 && (condition == CompareInstr.CompareOp.SGT || condition == CompareInstr.CompareOp.NE);
                boolean inclusive = (step == 1 && condition == CompareInstr.CompareOp.SLE) ||
                    (step == -1 && condition == CompareInstr.CompareOp.SGE);
                if ((forward || backward) && boundForm != null &&
                    Collections.disjoint(boundForm.terms.keySet(), written) && independentReductions(state, written, index)) {
                    summarizeDynamic(function, body, headerEscapes ? header : exit, index, indexLoad, bound, step, 0, state, written, slots);
                    return true;
                }
                if (inclusive && boundForm != null && Collections.disjoint(boundForm.terms.keySet(), written) &&
                    independentReductions(state, written, index)) {
                    versionInclusive(function, header, body, headerEscapes ? header : exit, branch,
                        index, indexLoad, bound, step, state, written, slots);
                    return true;
                }
            }
            if (headerEscapes || !isNumber(startValue) || !isNumber(bound) || step == 0) continue;
            long start = number(startValue), end = number(bound), count;
            // 递增且严格小于时，用到上界的距离除以步长，走不满一步也算一轮。
            // 允许等于时，恰好踩在上界上还能再走一轮。递减时反过来计算距离。
            switch (condition) {
                case SLT -> { if (step <= 0) continue; count = end <= start ? 0 : (end - start + step - 1) / step; }
                case SLE -> { if (step <= 0) continue; count = end < start ? 0 : (end - start) / step + 1; }
                case SGT -> { if (step >= 0) continue; count = end >= start ? 0 : (start - end - step - 1) / -(long) step; }
                case SGE -> { if (step >= 0) continue; count = end > start ? 0 : (start - end) / -(long) step + 1; }
                case NE -> { if (step != 1 && step != -1) continue; count = Integer.toUnsignedLong((int)(step > 0 ? end - start : start - end)); }
                default -> { continue; }
            }
            // 有序比较遇到整数回绕时，计数器可能重新落回满足条件的范围。先用更宽的整数检查退出值，避免算错轮数。
            long finalIndex = start + count * step;
            if (condition != CompareInstr.CompareOp.NE && (finalIndex < Integer.MIN_VALUE || finalIndex > Integer.MAX_VALUE)) continue;
            List<IrValue> basis = new ArrayList<>(state.keySet());
            for (Form f : state.values()) for (IrValue term : f.terms.keySet()) if (!basis.contains(term)) basis.add(term);
            if (basis.size() > 24) continue;
            // 每一行描述一个变量下一轮的值，每一列放一个旧值的系数。最后补一个始终为一的分量，
            // 这样把常数项放在最后一列，做一次矩阵乘法就能连同常数一起加进去。
            int size = basis.size() + 1;
            int[][] matrix = identity(size);
            for (var entry : state.entrySet()) {
                int row = basis.indexOf(entry.getKey());
                Arrays.fill(matrix[row], 0);
                for (var term : entry.getValue().terms.entrySet()) matrix[row][basis.indexOf(term.getKey())] = term.getValue();
                matrix[row][size - 1] = entry.getValue().constant;
            }
            // 一次矩阵乘法代表一轮更新。编译时先求出这个矩阵的相应次幂，运行时用初值算一次就能得到所有轮次的结果。
            int[][] transform = power(matrix, count);

            summarize(function, pre, exit, basis, written, slots, transform);
            return true;
        }
        return false;
    }

    /**
     * 常量直接写成常数项，循环里已经算过的结果直接查表。
     * 遇到外部指令产生的整数，还要确认每条进入前置块的路径上都有这个值，才能把它当成公式里的一个初值。
     */
    private static Form resolve(IrValue value, Map<IrValue, Form> expressions, IrBasicBlock pre, ControlFlow flow) {
        if (isNumber(value)) return new Form(number(value));
        if (expressions.containsKey(value)) return expressions.get(value);
        if (!value.GetIrType().IsInt32Type()) return null;
        if (value instanceof Instr instr && !flow.dominators.get(pre).contains(instr.GetInBasicBlock())) return null;
        return Form.variable(value);
    }

    /**
     * 保留第一次条件判断，只把循环体改成写入上界并跳到出口。
     * 这样原本不进入循环的路径仍绕过写入，原本需要多轮递增的路径只写一次。
     */
    private static void rewriteEmpty(IrFunction function, IrBasicBlock body, IrBasicBlock exit, IrValue slot, IrValue bound) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(body);
        try {
            body.GetInstrList().forEach(IrSupport::detach);
            body.GetInstrList().clear();
            new StoreInstr(bound, slot);
            new JumpInstr(exit);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }

    /**
     * 看每个变量的更新式里还剩几份自己的旧值。一份表示在原值上累加，零份表示直接覆盖。
     * 除了计数器，如果还依赖别的逐轮变化的变量，就不能把这些更新分开求和。
     */
    private static boolean independentReductions(Map<IrValue, Form> state, Set<IrValue> written, IrValue index) {
        for (IrValue target : written) {
            if (target == index) continue;
            Form form = state.get(target);
            int self = form.terms.getOrDefault(target, 0);
            if (self != 0 && self != 1) return false;
            for (IrValue term : form.terms.keySet())
                if (written.contains(term) && term != target && term != index) return false;
        }
        return true;
    }

    /** 公式里的系数和调整边界用的整数都按三十二位表示，和计数器的运算位宽一致。 */
    private static IrValue literal(int n) { return constant(n, IrBaseType.INT32); }
    /** 系数为一时这一项就是原值，其他系数才需要额外生成一条乘法。 */
    private static IrValue times(IrValue value, int n) { return n == 1 ? value : new AluInstr("*", value, literal(n)); }

    /**
     * 比较允许等于时，最后还要在边界上执行一轮。通常把终点往前移一步，就能按不含终点的情形求和。
     * 但最大整数再加一、最小整数再减一都会回绕，所以先判断边界，遇到这两种情况就走原循环。
     */
    private static void versionInclusive(IrFunction function, IrBasicBlock header, IrBasicBlock original,
                                          IrBasicBlock exit, BranchInstr branch, IrValue index, IrValue start,
                                          IrValue bound, int step, Map<IrValue,Form> state,
                                          Set<IrValue> written, Set<IrValue> slots) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBasicBlock dispatch = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        IrBasicBlock fast = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(dispatch);
        try {
            CompareInstr safe = new CompareInstr("!=", bound, literal(step > 0 ? Integer.MAX_VALUE : Integer.MIN_VALUE));
            new BranchInstr(safe, fast, original);
            // 把判断插在原本通往循环体的那条边上。第一次比较就退出时，既不进入原循环，也不会执行求和公式。
            int operand = branch.GetTrueBlock() == original ? 1 : 2;
            original.DeleteUser(branch);
            branch.GetUseValueList().set(operand, dispatch);
            dispatch.AddUse(new midend.llvm.use.IrUse(branch, dispatch));
            function.GetBasicBlocks().add(function.GetBasicBlocks().indexOf(header) + 1, dispatch);
            function.GetBasicBlocks().add(function.GetBasicBlocks().indexOf(dispatch) + 1, fast);
            summarizeDynamic(function, fast, exit, index, start, bound, step, step, state, written, slots);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }

    /**
     * 走到这里说明循环至少会执行一次。先按递增或递减的方向算出轮数，再把每个更新式拆成固定部分、计数器项和旧值项。
     * 保留自身旧值的变量要把各轮增量加起来，直接覆盖的变量只看最后一轮。
     */
    private static void summarizeDynamic(IrFunction function, IrBasicBlock body, IrBasicBlock exit,
                                          IrValue index, IrValue start, IrValue bound, int step,
                                          int exclusiveAdjustment,
                                          Map<IrValue, Form> state, Set<IrValue> written, Set<IrValue> slots) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(body);
        try {
            body.GetInstrList().forEach(IrSupport::detach);
            body.GetInstrList().clear();
            // 如果边界本身也要参与计算，就沿计数方向再走一步。调整后的边界正好是退出时计数器的值。
            if (exclusiveAdjustment != 0) bound = new AluInstr("+", bound, literal(exclusiveAdjustment));
            IrValue count = new AluInstr("-", step > 0 ? bound : start, step > 0 ? start : bound);
            IrValue sumIndex = null;
            Map<IrValue, IrValue> initial = new HashMap<>();
            Map<IrValue, IrValue> results = new LinkedHashMap<>();
            for (IrValue target : written) {
                if (target == index) { results.put(target, bound); continue; }
                Form form = state.get(target);
                int self = form.terms.getOrDefault(target, 0);
                IrValue invariant = literal(form.constant);
                for (var term : form.terms.entrySet()) {
                    IrValue key = term.getKey();
                    if (key == index || key == target) continue;
                    IrValue value = initial.computeIfAbsent(key, k -> slots.contains(k) ? new LoadInstr(k) : k);
                    invariant = new AluInstr("+", invariant, times(value, term.getValue()));
                }
                IrValue result;
                int coefficient = form.terms.getOrDefault(index, 0);
                // 每轮的固定增量都相同，直接乘轮数再加到初值上。若增量还跟计数器有关，下面再补上计数器那一项的总和。
                if (self == 1) {
                    result = new AluInstr("+", new LoadInstr(target), new AluInstr("*", count, invariant));
                    if (coefficient != 0) {
                        if (sumIndex == null) {
                            // 从零加到轮数减一，要把轮数与轮数减一相乘再除以二。先除再乘可以避免乘积丢掉高位。
                            // 轮数为偶数时把轮数减半，为奇数时整数除法恰好把前一个偶数减半，另一个因子就用轮数本身。
                            IrValue half = new AluInstr("udiv", count, literal(2));
                            IrValue parity = new AluInstr("urem", count, literal(2));
                            IrValue factor = new AluInstr("+", new AluInstr("-", count, literal(1)), parity);
                            IrValue triangle = new AluInstr("*", half, factor);
                            // 每一轮都有一份初值，递增时再加上各轮走过的步数之和，递减时减掉它。多个变量都用到这个和时只算一次。
                            sumIndex = new AluInstr(step > 0 ? "+" : "-", new AluInstr("*", count, start), triangle);
                        }
                        result = new AluInstr("+", result, times(sumIndex, coefficient));
                    }
                // 这一轮直接覆盖上一轮的值，所以只算最后一次写入。退出时计数器已经多走了一步，减去步长才是最后用过的下标。
                } else {
                    result = invariant;
                    if (coefficient != 0) result = new AluInstr("+", result,
                        times(new AluInstr("-", bound, literal(step)), coefficient));
                }
                results.put(target, result);
            }
            // 先算完所有结果再统一写回，否则先更新的变量可能覆盖其他公式还要读取的初值。
            for (var result : results.entrySet()) new StoreInstr(result.getValue(), result.getKey());
            new JumpInstr(exit);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }

    /**
     * 在前置块去掉原先进入循环的跳转，按矩阵的每一行生成对应变量的最终值。
     * 系数为零就跳过，系数为一就省掉乘法，同一个初值只读一次。全部写回后直接跳到出口。
     */
    private static void summarize(IrFunction function, IrBasicBlock pre, IrBasicBlock exit,
                                  List<IrValue> basis, Set<IrValue> written, Set<IrValue> slots, int[][] matrix) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(pre);
        try {
            detach(pre.GetInstrList().remove(pre.GetInstrList().size() - 1));
            Map<IrValue, IrValue> initial = new HashMap<>();
            Map<IrValue, IrValue> results = new LinkedHashMap<>();
            for (IrValue target : written) {
                int[] row = matrix[basis.indexOf(target)];
                IrValue sum = constant(row[basis.size()], IrBaseType.INT32);
                for (int j = 0; j < basis.size(); j++) {
                    if (row[j] == 0) continue;
                    IrValue key = basis.get(j);
                    IrValue term = initial.computeIfAbsent(key, k -> slots.contains(k) ? new LoadInstr(k) : k);
                    if (row[j] != 1) term = new AluInstr("*", term, constant(row[j], IrBaseType.INT32));
                    sum = new AluInstr("+", sum, term);
                }
                results.put(target, sum);
            }
            for (var entry : results.entrySet()) new StoreInstr(entry.getValue(), entry.getKey());
            new JumpInstr(exit);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }

    /** 单位矩阵只在主对角线上放一，每个变量都保留自身的原值。这也正好表示执行零轮的结果。 */
    private static int[][] identity(int size) {
        int[][] matrix = new int[size][size];
        for (int i = 0; i < size; i++) matrix[i][i] = 1;
        return matrix;
    }
    /** 用左边的一行和右边的各列逐项相乘求和，把两次更新合成一次。左边某个系数为零时，对应的整组乘加都能跳过。 */
    private static int[][] multiply(int[][] a, int[][] b) {
        int n = a.length;
        int[][] result = new int[n][n];
        for (int i = 0; i < n; i++) for (int k = 0; k < n; k++) if (a[i][k] != 0)
            for (int j = 0; j < n; j++) result[i][j] += a[i][k] * b[k][j];
        return result;
    }
    /**
     * 把轮数按二进制从低位往高位看。当前位为一，就把这一组轮次的变化乘进结果。
     * 每看完一位就把矩阵自乘一次，它代表的轮数也随之翻倍，所以不必逐轮计算。
     */
    private static int[][] power(int[][] matrix, long count) {
        int[][] result = identity(matrix.length);
        for (; count > 0; count >>= 1) {
            if ((count & 1) != 0) result = multiply(result, matrix);
            matrix = multiply(matrix, matrix);
        }
        return result;
    }
    /**
     * 一个表达式只记两部分，每个变量前面的系数和最后的常数项。
     * 顺着循环体把读到的表达式代入后续计算，就能用一轮开始时的值表示这一轮结束时的值。
     */
    private static final class Form {
        final Map<IrValue, Integer> terms = new LinkedHashMap<>();
        int constant;
        /** 只给出常数项时，系数表还是空的，整个表达式就等于这个数。 */
        Form(int constant) { this.constant = constant; }
        /** 单独一个变量可以写成一倍的自身加零，后面遇到加减就能直接合并系数。 */
        static Form variable(IrValue value) { Form f = new Form(0); f.terms.put(value, 1); return f; }
        /** 同类项相互抵消后，表里没有剩下的变量，整个式子就可以当作常数。 */
        boolean isConstant() { return terms.isEmpty(); }
        /**
         * 先复制左边的式子，再把右边各项乘上给定倍数，加到同名变量的系数上。
         * 倍数为负一时就完成了减法。合并后系数为零的变量不再影响结果，直接删去。
         */
        Form plus(Form other, int factor) {
            Form f = new Form(constant + factor * other.constant);
            f.terms.putAll(terms);
            for (var t : other.terms.entrySet()) f.terms.merge(t.getKey(), factor * t.getValue(), Integer::sum);
            f.terms.values().removeIf(v -> v == 0);
            return f;
        }
        /** 从零开始加上原式的指定倍数，常数项和变量系数会一起缩放，原式仍可供别处使用。 */
        Form scale(int factor) { return new Form(0).plus(this, factor); }
    }
}
