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
    /**
     * 单轮更新式和边界取决于当前循环，分析结果不在循环间共享。私有构造函数让外层只提供静态的识别和改写方法。
     */
    private AffineLoops() { }
    /**
     * 取得传入基本块决定执行去向的末指令，供循环识别检查入口判断、循环体回跳和循环出口。
     * 空块返回空值。定位循环依据实际跳转目标，不能仅凭两个基本块在函数中的先后位置判断。
     */
    private static Instr last(IrBasicBlock b) {
        return b.GetInstrList().isEmpty() ? null : b.GetInstrList().get(b.GetInstrList().size() - 1);
    }

    /**
     * 在传入函数中寻找能直接算出结束状态的计数循环。
     * 若所有有效更新都能合并，就让目标程序用一组计算代替逐轮重复执行。
     * 先确认循环的入口、回边和出口，再按原指令顺序推导每轮更新，把变量的新值表示为若干旧值乘固定系数再加常数。
     * 只递增计数器的循环可以直接写入上界。轮数运行时才知道时，
     * 符合条件的累加可以化成等差求和或直接计算最后一次赋值。
     * 轮数已知时，把一轮更新写成矩阵，在编译期间合成多轮变化。变量之间即使相互依赖，也可以一起求得最终表达式。
     * 如果循环中还有无法表示的作用，或者某个中间结果必须在循环外继续使用又无法保留，
     * 就放弃对应改写。每次成功处理一处便返回真。
     */
    public static boolean run(IrFunction function) {
        // 控制流图给出块之间的来路和去处。支配关系用来确认循环外的值在每条入口路径上都已经算好。
        ControlFlow flow = new ControlFlow(function);
        flow.computeDominators();
        // 只跟踪能独立读写的局部标量。遍历基本块列表的副本，避免添加新块时改变这一轮的扫描顺序。
        Set<IrValue> slots = scalarSlots(function);
        for (IrBasicBlock header : new ArrayList<>(flow.blocks)) {
            // 先要求块尾由比较结果决定去向。暂按真分支进入循环体，下一步根据哪条边能跳回来校正方向。
            if (!(last(header) instanceof BranchInstr branch) ||
                !(branch.GetCond() instanceof CompareInstr compare)) continue;
            IrBasicBlock body = branch.GetTrueBlock(), exit = branch.GetFalseBlock();
            CompareInstr.CompareOp condition = compare.GetCompareOp();
            // 先看哪条路会回到循环头。如果条件为假才继续，就交换循环体和出口，同时把比较关系取反。
            // 这样后面都可以按条件成立就继续来计算轮数。
            if (!(last(body) instanceof JumpInstr candidateBack && candidateBack.GetTargetBlock() == header) &&
                last(exit) instanceof JumpInstr reverseBack && reverseBack.GetTargetBlock() == header) {
                IrBasicBlock swap = body; body = exit; exit = swap;
                // 交换分支还要同时取反关系。严格小于的反面包含等于，有无符号的解释也必须保持原样。
                condition = switch (condition) {
                    case EQ -> CompareInstr.CompareOp.NE; case NE -> CompareInstr.CompareOp.EQ;
                    case SLT -> CompareInstr.CompareOp.SGE; case SGE -> CompareInstr.CompareOp.SLT;
                    case SGT -> CompareInstr.CompareOp.SLE; case SLE -> CompareInstr.CompareOp.SGT;
                    case ULT -> CompareInstr.CompareOp.UGE; case UGE -> CompareInstr.CompareOp.ULT;
                    case UGT -> CompareInstr.CompareOp.ULE; case ULE -> CompareInstr.CompareOp.UGT;
                };
            }
            // 排除循环头、循环体和出口重合的情况。单块循环体只能从循环头进入，循环头只接受第一次进入和一条回边。
            if (body == header || exit == header || body == exit ||
                !(last(body) instanceof JumpInstr back) || back.GetTargetBlock() != header ||
                flow.predecessors.get(body).size() != 1 || flow.predecessors.get(header).size() != 2) continue;
            IrBasicBlock loopBody = body;
            // 从循环头的前驱中除去循环体，剩下的应是前置块。它得无条件进入循环头，后面才能在这里直接算最终值。
            IrBasicBlock pre = flow.predecessors.get(header).stream().filter(b -> b != loopBody).findFirst().orElse(null);
            if (pre == null || !(last(pre) instanceof JumpInstr enter) || enter.GetTargetBlock() != header) continue;
            List<IrValue> args = compare.GetUseValueList();
            // 从比较左侧的整型读取找出计数器槽，右边作为终止边界。计数器能被间接写入时就没法可靠推断步长。
            if (!(args.get(0) instanceof LoadInstr indexLoad) || !args.get(0).GetIrType().IsInt32Type()) continue;
            IrValue index = indexLoad.GetUseValueList().get(0), bound = args.get(1);
            if (!slots.contains(index)) continue;
            Set<IrBasicBlock> loop = Set.of(header, body);
            // 循环体会被整段替换，外部如果还要用里面的中间结果，就不能删。
            // 循环头的结果单独记录，有些改写可以在算完最终值后再回到循环头做最后一次判断。
            boolean escapes = false, headerEscapes = false;
            for (IrBasicBlock b : loop) for (Instr instr : b.GetInstrList()) {
                // 只要使用者位于循环头和循环体之外，就要检查旧定义能否移除。循环头与循环体分别记，便于决定是否保留最后一次判断。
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
            // 另记哪些槽确实写过。只读的量可以参与计算，但最后不必重新给它们赋值。
            Set<IrValue> written = new LinkedHashSet<>();
            boolean valid = true;
            // 先看循环头，再顺着循环体往下走。遇到分支和控制循环的比较直接跳过，它们只决定执行次数。
            for (IrBasicBlock b : List.of(header, body)) for (Instr instr : b.GetInstrList()) {
                List<IrValue> operands = instr.GetUseValueList();
                if (instr instanceof BranchInstr || instr instanceof JumpInstr || instr == compare) continue;
                Form form = null;
                if (instr instanceof LoadInstr) {
                    IrValue pointer = operands.get(0);
                    // 只有独立的三十二位标量可以直接代入这套整数公式。读到其他内存就停止使用当前推导。
                    if (!slots.contains(pointer) || !instr.GetIrType().IsInt32Type()) { valid = false; break; }
                    // 第一次读这个位置时，先把它当成本轮开始时的值。前面若写过，读到的就应该是刚写入的表达式。
                    form = state.computeIfAbsent(pointer, Form::variable);
                } else if (instr instanceof StoreInstr) {
                    // 写入的第二项是目的槽，第一项是新内容。先把新内容还原成表达式，再覆盖这个槽的当前记录。
                    IrValue pointer = operands.get(1);
                    form = resolve(operands.get(0), expressions, pre, flow);
                    // 最后一次条件判断即使失败也会执行循环头。若循环头本身有写入，按循环体轮数计算就会漏掉最后一次写入。
                    if (b == header || !slots.contains(pointer) || !operands.get(0).GetIrType().IsInt32Type() || form == null) { valid = false; break; }
                    state.put(pointer, form);
                    written.add(pointer);
                    continue;
                } else if (instr instanceof AluInstr alu) {
                    // 左右两侧都能表示成系数和常数时才继续。加减直接合并同类项，减法把右边各项的系数一起取反。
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
                // 任何未识别的计算都可能影响最终状态。只有完整求出结果才以原指令为键保存，供下一条指令代入。
                if (form == null) { valid = false; break; }
                expressions.put(instr, form);
            }
            // 计数器没有更新就推不出退出位置。取它在本轮最后一次写入后的表达式，检查每轮变化是否固定。
            if (!valid || !written.contains(index)) continue;
            Form update = state.get(index);
            // 计数器每轮应该在旧值上加一个固定的数。确认只剩计数器自身且系数为一，剩下的常数项才是步长。
            if (update.terms.size() != 1 || update.terms.getOrDefault(index, 0) != 1) continue;
            int step = update.constant;
            IrValue startValue = null;
            // 前置块可能多次给计数器赋值，按原顺序看完，留下的最后一次写入才是首次进入循环时的值。
            for (Instr instr : pre.GetInstrList()) if (instr instanceof StoreInstr && instr.GetUseValueList().get(1) == index) startValue = instr.GetUseValueList().get(0);
            // 循环只把计数器逐次加一，严格小于上界时继续。只要能进入循环，最后就会刚好停在上界。
            // 保留入口判断，初值已经达到或超过上界时就不会误改计数器。
            // 这里要求边界在循环外就能取得。若它本身来自循环里的读取，就不能省掉后面各轮对边界的读取。
            if (!headerEscapes && step == 1 && written.size() == 1 && condition == CompareInstr.CompareOp.SLT &&
                resolve(bound, expressions, pre, flow) != null && !expressions.containsKey(bound)) {
                if (utils.CompilerTrace.active()) OptimizationTrace.loop(compare, "只更新归纳变量 " + utils.CompilerTrace.value(index)
                    + "，保留入口条件，循环体直接写入上界 " + utils.CompilerTrace.value(bound));
                rewriteEmpty(function, body, exit, index, bound);
                return true;
            }
            // 先找出边界表达式依赖哪些量。只要有一项会被循环写入，第一次看到的边界就未必等于退出时的边界。
            Form boundForm = resolve(bound, expressions, pre, flow);
            // 初值或边界要等到运行时才能确定。先确认每轮只走一步、边界不会被改写，再看其他变量能否各自求出最终值。
            if (!isNumber(bound) || !isNumber(startValue)) {
                // 递增一步时按小于或不等继续，递减一步时按大于或不等继续。允许相等的情形需要另外把最后一轮算进去。
                boolean forward = step == 1 && (condition == CompareInstr.CompareOp.SLT || condition == CompareInstr.CompareOp.NE);
                boolean backward = step == -1 && (condition == CompareInstr.CompareOp.SGT || condition == CompareInstr.CompareOp.NE);
                boolean inclusive = (step == 1 && condition == CompareInstr.CompareOp.SLE) ||
                    (step == -1 && condition == CompareInstr.CompareOp.SGE);
                // 边界表达式的变量集合与本轮写入集合必须没有交集。其余每个目标也要能独立求出终值。
                if ((forward || backward) && boundForm != null &&
                    Collections.disjoint(boundForm.terms.keySet(), written) && independentReductions(state, written, index)) {
                    if (utils.CompilerTrace.active()) OptimizationTrace.loop(compare, "归纳变量 " + utils.CompilerTrace.value(index)
                        + " 的步长为 " + step + "。在运行时用" + (step > 0 ? "上界 " + utils.CompilerTrace.value(bound) + " 减去初值"
                            : "初值减去下界 " + utils.CompilerTrace.value(bound))
                        + " 得到次数，把逐轮更新改成直接计算 "
                        + String.join("、", written.stream().map(utils.CompilerTrace::value).toList()) + " 的结束值");
                    // 循环头里的结果若还被外面读取，算完终值再回去做最后一次判断，保留这次读取。否则可以直接到出口。
                    summarizeDynamic(function, body, headerEscapes ? header : exit, index, indexLoad, bound, step, 0, state, written, slots);
                    return true;
                }
                // 包含等号的循环要多走一步。若边界已经是整数极值，这一步会回绕，下面另建判断保留原循环作为备选路径。
                if (inclusive && boundForm != null && Collections.disjoint(boundForm.terms.keySet(), written) &&
                    independentReductions(state, written, index)) {
                    if (utils.CompilerTrace.active()) OptimizationTrace.loop(compare, "该比较包含边界值"
                        + "，步长 " + step + "，极值边界走原循环，其余进入快速计算块");
                    versionInclusive(function, header, body, headerEscapes ? header : exit, branch,
                        index, indexLoad, bound, step, state, written, slots);
                    return true;
                }
            }
            // 接下来要直接绕开循环头，外面不能再依赖它的结果。初值、终点和非零步长也都要在编译时确定。
            if (headerEscapes || !isNumber(startValue) || !isNumber(bound) || step == 0) continue;
            long start = number(startValue), end = number(bound), count;
            // 递增且严格小于时，用到上界的距离除以步长，走不满一步也算一轮。
            // 允许等于时，恰好踩在上界上还能再走一轮。递减时反过来计算距离。
            switch (condition) {
                case SLT -> { if (step <= 0) continue; count = end <= start ? 0 : (end - start + step - 1) / step; }
                case SLE -> { if (step <= 0) continue; count = end < start ? 0 : (end - start) / step + 1; }
                case SGT -> { if (step >= 0) continue; count = end >= start ? 0 : (start - end - step - 1) / -(long) step; }
                case SGE -> { if (step >= 0) continue; count = end > start ? 0 : (start - end) / -(long) step + 1; }
                // 不等比较只在每轮增减一时处理。把两个端点的差按无符号距离解释，可以把经过整数边界回绕的步数也计入。
                case NE -> { if (step != 1 && step != -1) continue; count = Integer.toUnsignedLong((int)(step > 0 ? end - start : start - end)); }
                default -> { continue; }
            }
            // 有序比较遇到整数回绕时，计数器可能重新落回满足条件的范围。先用更宽的整数检查退出值，避免算错轮数。
            long finalIndex = start + count * step;
            if (condition != CompareInstr.CompareOp.NE && (finalIndex < Integer.MIN_VALUE || finalIndex > Integer.MAX_VALUE)) continue;
            // 先把读写过的槽列为基底，再补入公式中出现的循环外整数。每个独立量只占一列，所有行沿用同一顺序。
            List<IrValue> basis = new ArrayList<>(state.keySet());
            for (Form f : state.values()) for (IrValue term : f.terms.keySet()) if (!basis.contains(term)) basis.add(term);
            // 矩阵相乘的计算量随维数增长很快，超过二十四个独立变量就保留原循环。
            if (basis.size() > 24) continue;
            // 每一行描述一个变量下一轮的值，每一列放一个旧值的系数。最后补一个始终为一的分量，
            // 这样把常数项放在最后一列，做一次矩阵乘法就能连同常数一起加进去。
            int size = basis.size() + 1;
            // 从单位矩阵开始，让从未写入的变量在每轮保持原样。只有存在更新式的行才需要重填。
            int[][] matrix = identity(size);
            for (var entry : state.entrySet()) {
                int row = basis.indexOf(entry.getKey());
                // 先清除该行默认的自身系数，再把各个旧值的系数填到对应列，最后一列放本轮额外增加的常数。
                Arrays.fill(matrix[row], 0);
                for (var term : entry.getValue().terms.entrySet()) matrix[row][basis.indexOf(term.getKey())] = term.getValue();
                matrix[row][size - 1] = entry.getValue().constant;
            }
            // 一次矩阵乘法代表一轮更新。编译时先求出这个矩阵的相应次幂，运行时用初值算一次就能得到所有轮次的结果。
            int[][] transform = power(matrix, count);
            if (utils.CompilerTrace.active()) OptimizationTrace.loop(compare, "归纳变量 " + utils.CompilerTrace.value(index)
                + "，初值 " + start + "，步长 " + step + "，迭代 " + count + " 次。把每轮对 "
                + String.join("、", written.stream().map(utils.CompilerTrace::value).toList())
                + " 的更新写成线性变换，计算单轮矩阵的 " + count + " 次幂，直接生成循环结束时的值"
                + "\n    状态向量 " + utils.CompilerTrace.names(basis) + "，末维补常数 1"
                + "\n    单轮矩阵 " + Arrays.deepToString(matrix)
                + "\n    矩阵快速幂 " + Arrays.deepToString(transform) + "，写回 " + utils.CompilerTrace.names(written));
            // 到这里编译器已经合并了所有轮次。生成的目标程序只需把真实初值代入合并后的表达式，无需在运行时求矩阵幂。
            summarize(function, pre, exit, basis, written, slots, transform);
            return true;
        }
        return false;
    }

    /**
     * 把传入的中间值还原成当前循环所用的表达式。其余参数提供已知表达式、前置块及检查支配关系所需的控制流图。
     * 常量只贡献固定项，已经分析过的运算直接沿用它的表达式。
     * 循环外的整数只有在进入循环之前必然可用时，才能当作独立输入。
     * 来源无法确定时返回空值，防止把某一轮才产生的结果错当成每一轮都相同的初值。
     */
    private static Form resolve(IrValue value, Map<IrValue, Form> expressions, IrBasicBlock pre, ControlFlow flow) {
        if (isNumber(value)) return new Form(number(value));
        if (expressions.containsKey(value)) return expressions.get(value);
        if (!value.GetIrType().IsInt32Type()) return null;
        // 若定义块不支配前置块，就存在一条来路没有这个值，不能在前置块无条件用它求最终结果。
        if (value instanceof Instr instr && !flow.dominators.get(pre).contains(instr.GetInBasicBlock())) return null;
        return Form.variable(value);
    }

    /**
     * 消去只让计数器逐次加一、直到不再小于上界的循环。参数依次是所属函数、原循环体、出口、计数器位置和上界。
     * 只要通过首次判断，退出时计数器一定等于上界，所以可以一次写入这个值并直接离开，不必保留循环回跳。
     * 第一次判断仍然保留。若初值已经大于上界，原循环应当执行零次，直接无条件写上界反而会改变初值。
     */
    private static void rewriteEmpty(IrFunction function, IrBasicBlock body, IrBasicBlock exit, IrValue slot, IrValue bound) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        // 暂时让新指令写入原循环体，保留循环头指向这个块的那条边。
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(body);
        try {
            // 移除旧指令之前解除它们对输入的引用。清空后依次写入上界、跳向出口，原来的回边就消失了。
            body.GetInstrList().forEach(IrSupport::detach);
            body.GetInstrList().clear();
            new StoreInstr(bound, slot);
            new JumpInstr(exit);
        } finally {
            // 恢复原先正在生成代码的函数和块，后续指令不会被接到新跳转后面。
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }

    /**
     * 判断各个变量能否独立求出终值，参数分别给出一轮后的表达式、发生写入的位置和计数器。
     * 某个变量自身的系数为一，表示在旧值上累加每轮贡献。系数为零，表示每轮覆盖旧值，最后一次写入决定结果。
     * 除此之外可以依赖计数器和循环不变量。若还要用另一个每轮变化的量，就不能分别套用这里的求和公式。
     */
    private static boolean independentReductions(Map<IrValue, Form> state, Set<IrValue> written, IrValue index) {
        for (IrValue target : written) {
            if (target == index) continue;
            Form form = state.get(target);
            // 自身系数为零表示覆盖旧值，为一表示在旧值上累加。其他系数会让上一轮结果成倍变化，不能套用这里的求和公式。
            int self = form.terms.getOrDefault(target, 0);
            if (self != 0 && self != 1) return false;
            // 逐个排查式子中仍会变化的量，只有计数器和目标本身允许每轮更新。
            for (IrValue term : form.terms.keySet())
                if (written.contains(term) && term != target && term != index) return false;
        }
        return true;
    }

    /**
     * 将公式中的固定系数或边界调整量构造成三十二位整数常量，使生成的中间运算与原计数器保持相同位宽。
     */
    private static IrValue literal(int n) { return constant(n, IrBaseType.INT32); }
    /**
     * 生成求和公式中的一项，两个参数分别给出参与计算的值和固定系数。
     * 系数为一时原值就是所需结果，可以省去一条乘法和一个临时结果。其他系数交给后续常量乘法处理。
     */
    private static IrValue times(IrValue value, int n) { return n == 1 ? value : new AluInstr("*", value, literal(n)); }

    /**
     * 为包含终点的递增或递减循环生成两条路径，允许普通边界直接求终值，同时保留整数极值时原有的执行方式。
     * 前五个参数确定所属函数、循环头、原循环体、计算完成后的去向以及需要改接的分支。
     * 计数器位置、初值、边界和步长决定端点调整方向。
     * 最后三项给出本轮更新式、需要写回的目标和局部位置。
     * 正常情况下把边界沿步长再推一格，就可以复用不包含终点的公式。
     * 递增到最大整数或递减到最小整数时，再推一格会回绕，
     * 导致公式中的轮数失真。因此在运行时检查边界，遇到极值仍走原循环。
     */
    private static void versionInclusive(IrFunction function, IrBasicBlock header, IrBasicBlock original,
                                          IrBasicBlock exit, BranchInstr branch, IrValue index, IrValue start,
                                          IrValue bound, int step, Map<IrValue,Form> state,
                                          Set<IrValue> written, Set<IrValue> slots) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        // 分开建两个块。判断块只检查边界能否再向前走一步，快速计算块才真正求出终值。
        IrBasicBlock dispatch = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        IrBasicBlock fast = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(dispatch);
        try {
            // 正向走时不能给最大整数再加一，反向走时不能给最小整数再减一。与相应极值不等才走快速计算。
            CompareInstr safe = new CompareInstr("!=", bound, literal(step > 0 ? Integer.MAX_VALUE : Integer.MIN_VALUE));
            new BranchInstr(safe, fast, original);
            // 把判断插在原本通往循环体的那条边上。第一次比较就退出时，既不进入原循环，也不会执行求和公式。
            // 分支操作数的首项是条件，随后才是真假目标。先找原循环体在哪个位置，再只替换那一个目标。
            int operand = branch.GetTrueBlock() == original ? 1 : 2;
            // 从原目标移除分支的使用记录，改掉操作数后给判断块补上反向引用，避免两张使用表还指向旧边。
            original.DeleteUser(branch);
            branch.GetUseValueList().set(operand, dispatch);
            dispatch.AddUse(new midend.llvm.use.IrUse(branch, dispatch));
            // 把判断块和计算块依次排在循环头后面。把步长也作为端点调整量传入，包含边界的最后一轮就能计入。
            function.GetBasicBlocks().add(function.GetBasicBlocks().indexOf(header) + 1, dispatch);
            function.GetBasicBlocks().add(function.GetBasicBlocks().indexOf(dispatch) + 1, fast);
            summarizeDynamic(function, fast, exit, index, start, bound, step, step, state, written, slots);
        } finally {
            // 新块已经接入函数，恢复之前的插入位置，后续生成的指令不再进入这条判断路径。
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }

    /**
     * 为运行时才知道轮数的循环生成终值公式。原入口判断保证执行到这里时至少有一轮，零轮路径仍然保留原值。
     * 前三个参数给出函数、放置公式的块和后续去向。
     * 计数器位置、起点、边界、步长与终点调整量决定轮数及最后一次计数值。
     * 最后三项描述更新式、写回目标和局部位置。每轮累加的固定部分乘以轮数，随计数器变化的部分利用等差数列求和。
     * 求连续整数之和时，按轮数的奇偶性先把一个偶数因子除以二，
     * 避免先乘再除丢掉高位。每轮覆盖的变量只需计算最后一次赋值。
     * 所有结果先根据同一组初值算出，再统一写回，避免前一个变量的新值影响后一个变量仍需使用的旧值。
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
            // 要写入的块可能就是旧循环体。先解除原指令的使用关系，再把原来的逐轮运算换成只执行一次的计算。
            body.GetInstrList().forEach(IrSupport::detach);
            body.GetInstrList().clear();
            // 如果边界本身也要参与计算，就沿计数方向再走一步。调整后的边界正好是退出时计数器的值。
            if (exclusiveAdjustment != 0) bound = new AluInstr("+", bound, literal(exclusiveAdjustment));
            // 步长的绝对值是一，端点之差就是轮数。递增用终点减起点，递减反过来，结果保留在一条运行时减法里。
            IrValue count = new AluInstr("-", step > 0 ? bound : start, step > 0 ? start : bound);
            // 计数器总和等真正用到再建。另用两张表分别缓存读出的初值和算好的终值，读写阶段互不干扰。
            IrValue sumIndex = null;
            Map<IrValue, IrValue> initial = new HashMap<>();
            Map<IrValue, IrValue> results = new LinkedHashMap<>();
            for (IrValue target : written) {
                // 计数器的退出值已经由边界确定，直接记为最终结果。其余变量再从本轮更新式里拆出旧值项和固定项。
                if (target == index) { results.put(target, bound); continue; }
                Form form = state.get(target);
                int self = form.terms.getOrDefault(target, 0);
                // 先取常数项作为固定部分，再加上不会随循环变化的各项。计数器和目标自身稍后分别处理。
                IrValue invariant = literal(form.constant);
                for (var term : form.terms.entrySet()) {
                    IrValue key = term.getKey();
                    if (key == index || key == target) continue;
                    // 局部槽要先读出初值，普通中间值可以直接用。多个公式依赖同一个初值时只生成一次读取。
                    IrValue value = initial.computeIfAbsent(key, k -> slots.contains(k) ? new LoadInstr(k) : k);
                    invariant = new AluInstr("+", invariant, times(value, term.getValue()));
                }
                IrValue result;
                int coefficient = form.terms.getOrDefault(index, 0);
                // 每轮的固定增量都相同，直接乘轮数再加到初值上。若增量还跟计数器有关，下面再补上计数器那一项的总和。
                if (self == 1) {
                    // 累加从目标原值出发，每一轮都有同样的固定增量，先一次加上轮数乘固定部分。
                    result = new AluInstr("+", new LoadInstr(target), new AluInstr("*", count, invariant));
                    if (coefficient != 0) {
                        // 只有计数器系数非零才需要它的总和。第一次生成求和的指令，以后的变量直接复用这个结果。
                        if (sumIndex == null) {
                            // 从零加到轮数减一，要把相邻两个整数相乘再除以二。先把其中的偶数除以二，避免先乘时高位已被截断。
                            IrValue half = new AluInstr("udiv", count, literal(2));
                            // 轮数除以二的余数只可能是零或一。上一步取得向下取整的一半，这一步用余数判断哪一个因子已经除过二。
                            IrValue parity = new AluInstr("urem", count, literal(2));
                            // 偶数轮时第二个因子取轮数减一，奇数轮时加回一取轮数本身，和前面向下取整的一半相乘就得到步数之和。
                            IrValue factor = new AluInstr("+", new AluInstr("-", count, literal(1)), parity);
                            IrValue triangle = new AluInstr("*", half, factor);
                            // 每一轮都有一份初值，递增时再加上各轮走过的步数之和，递减时减掉它。多个变量都用到这个和时只算一次。
                            sumIndex = new AluInstr(step > 0 ? "+" : "-", new AluInstr("*", count, start), triangle);
                        }
                        // 计数器总和乘上它在本式里的系数，再并入已经算好的固定部分和旧值。
                        result = new AluInstr("+", result, times(sumIndex, coefficient));
                    }
                // 这一轮直接覆盖上一轮的值，所以只算最后一次写入。退出时计数器已经多走了一步，减去步长才是最后用过的下标。
                } else {
                    result = invariant;
                    // 最后一轮进入循环体时，计数还没有跨到退出边界。因此用退出边界减去这一步，取出最后实际参与计算的计数。
                    if (coefficient != 0) result = new AluInstr("+", result,
                        times(new AluInstr("-", bound, literal(step)), coefficient));
                }
                results.put(target, result);
            }
            // 先算完所有结果再统一写回，否则先更新的变量可能覆盖其他公式还要读取的初值。
            for (var result : results.entrySet()) new StoreInstr(result.getValue(), result.getKey());
            // 全部写入完成后跳到指定位置。若外面还使用循环头的读数，目标会设为循环头，让最后一次判断留下正确的结果。
            new JumpInstr(exit);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }

    /**
     * 将编译期间已经合成的多轮变换翻译为一次求终值的中间代码。前三个参数确定函数、原前置块以及执行完毕的出口。
     * 其余参数给出各列对应的输入、需要更新的目标、局部存储位置和最终变换矩阵。
     * 矩阵的一行描述某个变量的终值怎样从各个初值得到。
     * 系数为零的项直接略去，系数为一的项直接使用输入。共享的初值只需取一次，所有表达式都算好后再写回目标。
     * 前置块随后直接到达出口。目标程序只执行留下的乘加运算，原循环失去入口后可由控制流清理移除。
     */
    private static void summarize(IrFunction function, IrBasicBlock pre, IrBasicBlock exit,
                                  List<IrValue> basis, Set<IrValue> written, Set<IrValue> slots, int[][] matrix) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(pre);
        try {
            // 先拆掉原来从前置块跳到循环头的那条指令。新的计算要接在原初始化之后，最后再补新的跳转。
            detach(pre.GetInstrList().remove(pre.GetInstrList().size() - 1));
            Map<IrValue, IrValue> initial = new HashMap<>();
            Map<IrValue, IrValue> results = new LinkedHashMap<>();
            for (IrValue target : written) {
                // 用目标变量在基底里的位置选择一行，从最后一列的常数开始累加。其他列分别给出各个初值的系数。
                int[] row = matrix[basis.indexOf(target)];
                IrValue sum = constant(row[basis.size()], IrBaseType.INT32);
                for (int j = 0; j < basis.size(); j++) {
                    // 系数为零不必取值。其余项按列找回变量，槽中的原值按需加载一次，系数为一时省掉乘法。
                    if (row[j] == 0) continue;
                    IrValue key = basis.get(j);
                    IrValue term = initial.computeIfAbsent(key, k -> slots.contains(k) ? new LoadInstr(k) : k);
                    if (row[j] != 1) term = new AluInstr("*", term, constant(row[j], IrBaseType.INT32));
                    sum = new AluInstr("+", sum, term);
                }
                // 先收集这一行的结果，不立刻写回。别的行可能还要读取这个目标在循环开始前的旧值。
                results.put(target, sum);
            }
            // 所有目标都算完才依次写入。最后把原来通向循环头的路径改成通向出口。
            for (var entry : results.entrySet()) new StoreInstr(entry.getValue(), entry.getKey());
            new JumpInstr(exit);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }

    /**
     * 根据传入的阶数建立单位矩阵，让每个输出都等于相应的输入。它表示还没有执行任何一轮更新时的状态。
     * 以它作为累计变换的起点，可以统一处理零轮和多轮。轮数为零时直接保留原值，无需另外设计更新公式。
     */
    private static int[][] identity(int size) {
        int[][] matrix = new int[size][size];
        for (int i = 0; i < size; i++) matrix[i][i] = 1;
        return matrix;
    }
    /**
     * 将两个方阵代表的连续更新合成一次更新，返回新的系数矩阵。状态按列排列时先执行右侧变换，再执行左侧变换。
     * 所得矩阵同时保留各个变量之间的依赖和常数项的影响。跳过系数为零的项可以减少编译期间无意义的乘加。
     */
    private static int[][] multiply(int[][] a, int[][] b) {
        int n = a.length;
        int[][] result = new int[n][n];
        // 固定左矩阵的一行，逐个取该行系数。系数为零时，右矩阵对应的一整行都没有贡献，可以一起跳过。
        for (int i = 0; i < n; i++) for (int k = 0; k < n; k++) if (a[i][k] != 0)
            // 用当前系数乘右矩阵对应行的各项，分别累加到结果行的各列，直到这一行所有系数都处理完。
            for (int j = 0; j < n; j++) result[i][j] += a[i][k] * b[k][j];
        return result;
    }
    /**
     * 根据一轮更新矩阵和总轮数，通过矩阵快速幂求出从初值直接得到最终值的变换。
     * 反复平方可以依次表示一轮、两轮、四轮等变化，
     * 再按轮数的二进制位选出所需组合，矩阵乘法次数随轮数的位数增长。
     * 这些工作都在编译器内部完成。目标程序只保留最终表达式，无需在运行时做矩阵运算，也无需复制每一轮循环体。
     */
    private static int[][] power(int[][] matrix, long count) {
        // 累积结果先取单位矩阵。轮数是零时循环一次也不进入，正好让所有变量保持原值。
        int[][] result = identity(matrix.length);
        for (; count > 0; count >>= 1) {
            // 最低位为一表示要把当前这组轮次算进结果。随后把矩阵自乘，让它代表两倍轮数，轮数右移后再看下一位。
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
        /**
         * 用传入的整数建立只含常数项的表达式。变量系数表初始为空，后续可以在同一表示下合并常数、初值和每轮增量。
         */
        Form(int constant) { this.constant = constant; }
        /**
         * 为传入的独立输入建立只表示它自身的表达式。该输入的系数为一，
         * 常数项为零，后面的更新都可以据此追溯到一轮开始时的原值。
         */
        static Form variable(IrValue value) { Form f = new Form(0); f.terms.put(value, 1); return f; }
        /**
         * 判断合并同类项后是否已经消除了全部变量依赖。返回真时可以把这个表达式作为固定乘数。
         * 两个都依赖变量的表达式相乘会产生变量之间的乘积，超出当前线性组合能表示的范围。
         */
        boolean isConstant() { return terms.isEmpty(); }
        /**
         * 把右侧表达式乘以第二个参数给出的系数，再与当前表达式相加，返回合并好的新表达式。
         * 系数取一或负一就能统一处理加法和减法。
         * 合并同一变量的系数并移除抵消项，可以识别已经不再依赖某个旧值的更新。
         * 保留左右原式，使这一轮较早算出的结果在后面再次使用时仍代表当时的内容。
         */
        Form plus(Form other, int factor) {
            // 常数先合并，变量系数先复制左边，再把右边各项乘上指定倍数，按变量身份加到同一项中。
            Form f = new Form(constant + factor * other.constant);
            f.terms.putAll(terms);
            for (var t : other.terms.entrySet()) f.terms.merge(t.getKey(), factor * t.getValue(), Integer::sum);
            // 系数为零代表两边完全抵消。删除这一项，后面判断表达式是否为常量时才不会误判它仍依赖某个变量。
            f.terms.values().removeIf(v -> v == 0);
            return f;
        }
        /**
         * 将整个表达式乘以传入的固定整数，返回各变量系数和常数项一起缩放的新表达式。
         * 乘常量不会引入两个变量的乘积，因此结果仍能写成一行固定系数，用于合并多轮更新。
         */
        Form scale(int factor) { return new Form(0).plus(this, factor); }
    }
}
