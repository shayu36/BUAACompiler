package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.type.IrBaseType;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/**
 * 将循环内的整型更新表示为各变量初值的线性组合与常数项。迭代次数已知时，
 * 用矩阵快速幂合成所有轮次的变化。
 * 次数由运行时边界决定时，分别推导独立累加量和覆盖写入的终值。改写后只需执行求终值的算术和写回，
 * 原来的逐轮计算不再重复执行。
 */
public final class AffineLoops {
    /** 每次匹配都根据当前基本块重新推导递推式，改写一处后交回调度器重做分析。 */
    private AffineLoops() { }
    /** 取基本块末尾的指令来判断它是条件分叉还是直接跳转。空块没有末指令，不能据此确定循环边。 */
    private static Instr last(IrBasicBlock b) {
        return b.GetInstrList().isEmpty() ? null : b.GetInstrList().get(b.GetInstrList().size() - 1);
    }

    /**
     * 从带比较的循环头开始，寻找进入循环的前置块、单块循环体和出口。按指令顺序模拟一轮，
     * 把每个变量的新值表示成旧值的整数倍之和再加常数。
     * 从计数器的更新式提取步长。只有计数变化时可直接写入终值，
     * 多变量更新则按边界是否已知选择运行时公式或编译期矩阵计算。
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
            // 若假分支才是跳回循环头的那一侧，就互换循环体和出口并取反比较关系。
            // 后面统一按条件成立时继续循环推导。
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
            // 循环体被替换后，外面的指令不能再依赖原来的中间结果。循环头的值若在外面使用，
            // 部分改写会保留最后一次条件计算。
            boolean escapes = false, headerEscapes = false;
            for (IrBasicBlock b : loop) for (Instr instr : b.GetInstrList()) {
                if (instr.GetUseList().stream().anyMatch(use -> !(use.GetUser() instanceof Instr user) ||
                    !loop.contains(user.GetInBasicBlock()))) {
                    if (b == header) headerEscapes = true; else escapes = true;
                }
            }
            if (escapes) continue;
            // 一张表表示当前各局部变量的表达式，另一张表表示每条计算指令产生的表达式，
            // 另记哪些变量在本轮被写过。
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
                    // 第一次读某个槽时，用系数为一的变量表示它的轮初值。若前面已改写过，就取写入后的表达式，
                    // 保持语句顺序。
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
                            // 一侧为常量的乘法只会缩放系数。若两侧都带变量，就会产生变量的乘积，无法用当前形式表示。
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
            // 计数器的新值必须等于旧值加常数。旧值的系数为一且没有其他变量项时，剩下的常数就是步长。
            if (update.terms.size() != 1 || update.terms.getOrDefault(index, 0) != 1) continue;
            int step = update.constant;
            IrValue startValue = null;
            for (Instr instr : pre.GetInstrList()) if (instr instanceof StoreInstr && instr.GetUseValueList().get(1) == index) startValue = instr.GetUseValueList().get(0);
            // 只有计数器每轮加一且条件为严格小于时，保留第一次判断。能进入循环就直接写上界，
            // 原本执行零轮时保持初值。
            if (!headerEscapes && step == 1 && written.size() == 1 && condition == CompareInstr.CompareOp.SLT &&
                resolve(bound, expressions, pre, flow) != null && !expressions.containsKey(bound)) {
                if (utils.CompilerTrace.active()) OptimizationTrace.loop(compare, "只更新归纳变量 " + utils.CompilerTrace.value(index)
                    + "，保留入口条件，循环体直接写入上界 " + utils.CompilerTrace.value(bound));
                rewriteEmpty(function, body, exit, index, bound);
                return true;
            }
            Form boundForm = resolve(bound, expressions, pre, flow);
            // 运行时才知道边界时，检查步长为一或负一、边界不被循环改写，并确认各累加量能分开求和。
            if (!isNumber(bound) || !isNumber(startValue)) {
                boolean forward = step == 1 && (condition == CompareInstr.CompareOp.SLT || condition == CompareInstr.CompareOp.NE);
                boolean backward = step == -1 && (condition == CompareInstr.CompareOp.SGT || condition == CompareInstr.CompareOp.NE);
                boolean inclusive = (step == 1 && condition == CompareInstr.CompareOp.SLE) ||
                    (step == -1 && condition == CompareInstr.CompareOp.SGE);
                if ((forward || backward) && boundForm != null &&
                    Collections.disjoint(boundForm.terms.keySet(), written) && independentReductions(state, written, index)) {
                    if (utils.CompilerTrace.active()) OptimizationTrace.loop(compare, "归纳变量 " + utils.CompilerTrace.value(index)
                        + " 的步长为 " + step + "。在运行时用" + (step > 0 ? "上界 " + utils.CompilerTrace.value(bound) + " 减去初值"
                            : "初值减去下界 " + utils.CompilerTrace.value(bound))
                        + " 得到次数，把逐轮更新改成直接计算 "
                        + String.join("、", written.stream().map(utils.CompilerTrace::value).toList()) + " 的结束值");
                    summarizeDynamic(function, body, headerEscapes ? header : exit, index, indexLoad, bound, step, 0, state, written, slots);
                    return true;
                }
                if (inclusive && boundForm != null && Collections.disjoint(boundForm.terms.keySet(), written) &&
                    independentReductions(state, written, index)) {
                    if (utils.CompilerTrace.active()) OptimizationTrace.loop(compare, "该比较包含边界值"
                        + "，步长 " + step + "，极值边界走原循环，其余进入快速计算块");
                    versionInclusive(function, header, body, headerEscapes ? header : exit, branch,
                        index, indexLoad, bound, step, state, written, slots);
                    return true;
                }
            }
            if (headerEscapes || !isNumber(startValue) || !isNumber(bound) || step == 0) continue;
            long start = number(startValue), end = number(bound), count;
            // 严格小于时用距离除以正步长并向上取整。小于等于时还要包含刚好等于边界的那一轮，
            // 递减情形反向计算。
            switch (condition) {
                case SLT -> { if (step <= 0) continue; count = end <= start ? 0 : (end - start + step - 1) / step; }
                case SLE -> { if (step <= 0) continue; count = end < start ? 0 : (end - start) / step + 1; }
                case SGT -> { if (step >= 0) continue; count = end >= start ? 0 : (start - end - step - 1) / -(long) step; }
                case SGE -> { if (step >= 0) continue; count = end > start ? 0 : (start - end) / -(long) step + 1; }
                case NE -> { if (step != 1 && step != -1) continue; count = Integer.toUnsignedLong((int)(step > 0 ? end - start : start - end)); }
                default -> { continue; }
            }
            // 确认最终计数值能正确表示，避免把本来会发生回绕的有序比较当成普通的有限次循环。
            long finalIndex = start + count * step;
            if (condition != CompareInstr.CompareOp.NE && (finalIndex < Integer.MIN_VALUE || finalIndex > Integer.MAX_VALUE)) continue;
            List<IrValue> basis = new ArrayList<>(state.keySet());
            for (Form f : state.values()) for (IrValue term : f.terms.keySet()) if (!basis.contains(term)) basis.add(term);
            if (basis.size() > 24) continue;
            // 为每个变量分配一列，末列保留给常数项。额外一维恒为一，
            // 这样一次矩阵乘法就能同时表示系数变化与常量增量。
            int size = basis.size() + 1;
            int[][] matrix = identity(size);
            for (var entry : state.entrySet()) {
                int row = basis.indexOf(entry.getKey());
                Arrays.fill(matrix[row], 0);
                for (var term : entry.getValue().terms.entrySet()) matrix[row][basis.indexOf(term.getKey())] = term.getValue();
                matrix[row][size - 1] = entry.getValue().constant;
            }
            // 单轮矩阵连续作用的次数就是迭代次数。编译时把这些变换合成一个矩阵，
            // 运行时只需算最后各行表示的表达式。
            int[][] transform = power(matrix, count);
            if (utils.CompilerTrace.active()) OptimizationTrace.loop(compare, "归纳变量 " + utils.CompilerTrace.value(index)
                + "，初值 " + start + "，步长 " + step + "，迭代 " + count + " 次。把每轮对 "
                + String.join("、", written.stream().map(utils.CompilerTrace::value).toList())
                + " 的更新写成线性变换，计算单轮矩阵的 " + count + " 次幂，直接生成循环结束时的值"
                + "\n    状态向量 " + utils.CompilerTrace.names(basis) + "，末维补常数 1"
                + "\n    单轮矩阵 " + Arrays.deepToString(matrix)
                + "\n    矩阵快速幂 " + Arrays.deepToString(transform) + "，写回 " + utils.CompilerTrace.names(written));
            summarize(function, pre, exit, basis, written, slots, transform);
            return true;
        }
        return false;
    }

    /**
     * 把常量转成纯常数式，循环内已经分析过的结果取现成表达式。
     * 循环外的整型值若在到达前置块前已经定义，就当作一个独立变量。
     */
    private static Form resolve(IrValue value, Map<IrValue, Form> expressions, IrBasicBlock pre, ControlFlow flow) {
        if (isNumber(value)) return new Form(number(value));
        if (expressions.containsKey(value)) return expressions.get(value);
        if (!value.GetIrType().IsInt32Type()) return null;
        if (value instanceof Instr instr && !flow.dominators.get(pre).contains(instr.GetInBasicBlock())) return null;
        return Form.variable(value);
    }

    /**
     * 保留循环入口的条件判断，清空只负责递增的循环体，换成写上界和跳到出口两步。
     * 初值已经达到上界时仍然会跳过写入。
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
     * 对每个被改写的变量检查自身旧值的系数。系数一表示逐轮累加，零表示每轮覆盖。
     * 除计数器外若还依赖另一个不断变化的变量，就无法分别用一个等差求和公式计算，交给其他路径处理。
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

    /** 将公式中的整数系数和边界调整量构造成三十二位常量，后面可直接参与中间代码运算。 */
    private static IrValue literal(int n) { return constant(n, IrBaseType.INT32); }
    /** 系数为一时沿用原值，其余情况生成乘常数的指令。这样展开公式时少引入一次无效乘法。 */
    private static IrValue times(IrValue value, int n) { return n == 1 ? value : new AluInstr("*", value, literal(n)); }

    /**
     * 对包含端点的循环，在原循环体之前加一道判断。递增时若上界已是最大整数，加一会回绕，
     * 因而走原循环。递减时同理检查最小整数。
     * 其他情况下把边界沿步长方向移动一格，再用不含端点的公式一次求出结果。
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
            // 只改进入循环体的那条边。第一次条件判断已经失败的路径仍直接到出口，零轮循环不会误算。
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
     * 在原本进入循环体的路径上按步长方向求边界差，得到执行次数。将每个变量的更新拆成固定部分、
     * 计数器项和自身旧值三部分。
     * 累加型变量保留初值，加上固定增量乘次数和计数器序列之和乘系数。
     * 覆盖型变量只取最后一轮的计算结果。所有终值求完后统一写回。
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
            // 包含端点的比较先把终点沿步长方向移动一格。此后计数器退出时的值正好就是调整后的边界。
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
                // 逐轮累加时，从原值开始，加上次数乘固定增量，再加计数器总和乘其系数。
                if (self == 1) {
                    result = new AluInstr("+", new LoadInstr(target), new AluInstr("*", count, invariant));
                    if (coefficient != 0) {
                        if (sumIndex == null) {
                            // 连续自然数的增量和等于次数乘前一个数再除以二。偶数先把次数减半，奇数先把前一个数减半，
                            // 避免先乘再除丢失高位。
                            IrValue half = new AluInstr("udiv", count, literal(2));
                            IrValue parity = new AluInstr("urem", count, literal(2));
                            IrValue factor = new AluInstr("+", new AluInstr("-", count, literal(1)), parity);
                            IrValue triangle = new AluInstr("*", half, factor);
                            // 计数器总和等于初值乘次数，再按递增或递减方向加上或减去从零到次数减一的整数和。
                            // 多个累加量共用这一次求和。
                            sumIndex = new AluInstr(step > 0 ? "+" : "-", new AluInstr("*", count, start), triangle);
                        }
                        result = new AluInstr("+", result, times(sumIndex, coefficient));
                    }
                // 每轮直接覆盖旧值时，只保留最后一轮的表达式。最后一次参与计算的下标等于退出边界减步长。
                } else {
                    result = invariant;
                    if (coefficient != 0) result = new AluInstr("+", result,
                        times(new AluInstr("-", bound, literal(step)), coefficient));
                }
                results.put(target, result);
            }
            // 所有结果算完再统一写回，避免较早写入的新值干扰后面仍要读取的原始值。
            for (var result : results.entrySet()) new StoreInstr(result.getValue(), result.getKey());
            new JumpInstr(exit);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }

    /**
     * 将已经求好幂的矩阵逐行翻译成乘加指令。跳过系数为零的项，系数为一时直接使用原值，
     * 各初值按需读取并复用。
     * 在前置块统一写回所有结果后直接跳到出口，旧循环不再可达，后续控制流清理会把它删掉。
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

    /** 构造主对角线为一、其他位置为零的矩阵，表示所有变量保持原值。零轮循环的最终变换就是它。 */
    private static int[][] identity(int size) {
        int[][] matrix = new int[size][size];
        for (int i = 0; i < size; i++) matrix[i][i] = 1;
        return matrix;
    }
    /** 用左矩阵的一行与右矩阵各列相乘累加，把两次状态更新合成一次。左侧系数为零时跳过对应的整行乘加。 */
    private static int[][] multiply(int[][] a, int[][] b) {
        int n = a.length;
        int[][] result = new int[n][n];
        for (int i = 0; i < n; i++) for (int k = 0; k < n; k++) if (a[i][k] != 0)
            for (int j = 0; j < n; j++) result[i][j] += a[i][k] * b[k][j];
        return result;
    }
    /**
     * 用单位矩阵表示尚未执行任何更新。按迭代次数从低位到高位处理，每轮把当前变换平方，
     * 遇到为一的位就乘进累计结果。
     * 每次平方将代表的轮数翻倍，只需与迭代次数的二进制位数相当的轮次就能合成全部更新。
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
     * 用变量到整数系数的映射和一个常数项表示线性组合。把一次循环里的读写依次代入，
     * 就能得到下一轮相对本轮的更新式。
     */
    private static final class Form {
        final Map<IrValue, Integer> terms = new LinkedHashMap<>();
        int constant;
        /** 初始化常数项并保留空的系数表，表示一个不依赖变量的数。 */
        Form(int constant) { this.constant = constant; }
        /** 给一个独立变量设置系数一、常数项零，作为推导递推式的起点。 */
        static Form variable(IrValue value) { Form f = new Form(0); f.terms.put(value, 1); return f; }
        /** 检查化简后是否还含变量项。没有变量项的表达式可以当作固定乘数。 */
        boolean isConstant() { return terms.isEmpty(); }
        /**
         * 先复制左侧系数，再把右侧各项乘给定倍数后合并同类项。倍数为负一就实现减法，
         * 互相抵消的系数从表中删除。
         */
        Form plus(Form other, int factor) {
            Form f = new Form(constant + factor * other.constant);
            f.terms.putAll(terms);
            for (var t : other.terms.entrySet()) f.terms.merge(t.getKey(), factor * t.getValue(), Integer::sum);
            f.terms.values().removeIf(v -> v == 0);
            return f;
        }
        /** 从零表达式出发加上当前表达式的指定倍数，同时缩放所有系数和常数项，保留原式供其他指令使用。 */
        Form scale(int factor) { return new Form(0).plus(this, factor); }
    }
}
