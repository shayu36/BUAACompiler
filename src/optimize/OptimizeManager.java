package optimize;

import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;
import static optimize.OptimizationTrace.Pass.*;

/**
 * 按控制流、数据依赖和调用关系分层改写中间代码。模块级变换改变函数边界和全局数据的使用方式，
 * 函数级变换简化基本块、运算和内存访问。
 * 每次替换结果都让后续使用者改读新值。由此产生的常量、不可达路径和无用指令在后续轮次继续清理。
 */
public final class OptimizeManager {
    /**
     * 调度器没有实例状态。空的私有构造器将调度过程与具体模块的数据分开，
     * 分析结果只在对应的变换阶段建立。
     */
    private OptimizeManager() { }

    /**
     * 从主函数出发移除不可达函数，再处理尾递归和全局标量缓存。随后交替执行函数内化简、循环化简、
     * 全局传播、内联与纯调用求值。
     * 等调用关系稳定到当前阶段后，重建副作用信息，处理循环不变计算。循环变换不再生效或用完轮数后，
     * 按剩余调用关系清理函数定义。
     */
    public static void optimize(IrModule module) {
        OptimizationTrace.begin();
        OptimizationTrace.module(UNUSED, module, () -> removeUnusedFunctions(module));
        for (IrFunction function : module.GetFunctions())
            OptimizationTrace.function(TAIL, function, 0, () -> TailRecursion.run(function));
        OptimizationTrace.module(CACHE, module, () -> ScalarGlobalCache.run(module));
        // 三轮交替处理函数和全局数据。一个函数内联进主函数后，
        // 原先跨函数使用的全局量可能就只剩主函数在用。
        for (int iteration = 0; iteration < 3; iteration++) {
            OptimizationTrace.phase("模块优化第 " + (iteration + 1) + " 轮");
            OptimizationTrace.module(LOCAL, module, () -> GlobalLocalization.run(module));
            simplifyFunctions(module);
            for (IrFunction function : module.GetFunctions())
                OptimizationTrace.function(AFFINE, function, 0, () -> AffineLoops.run(function));
            simplifyFunctions(module);
            OptimizationTrace.module(GLOBAL, module, () -> GlobalConstants.run(module));
            OptimizationTrace.module(INLINE, module, () -> SmallFunctionInline.run(module));
            OptimizationTrace.module(MULTI, module, () -> ControlFlowInline.run(module));
            OptimizationTrace.module(EVAL, module, () -> new ConstantCallEvaluation(module).run(module));
            OptimizationTrace.module(UNUSED, module, () -> removeUnusedFunctions(module));
        }
        simplifyFunctions(module);
        OptimizationTrace.phase("循环不变式与纯调用");
        // 在调用关系变化之后重新判断函数副作用，用来决定哪些读取可以移出循环、哪些调用结果可以复用。
        FunctionEffects effects = new FunctionEffects(module);
        for (IrFunction function : module.GetFunctions()) {
            OptimizationTrace.function(HOIST, function, 0, () -> hoistInvariants(function, effects));
            OptimizationTrace.function(LOOP_CALL, function, 0, () -> LoopInvariantCalls.run(function, effects));
        }
        simplifyFunctions(module);
        for (int round = 0; round < 8; round++) {
            OptimizationTrace.phase("循环化简与展开第 " + (round + 1) + " 轮");
            boolean changed = false;
            for (IrFunction function : module.GetFunctions()) {
                // 先试把整段循环换成公式。当前函数没有命中时再试完全展开。每次改完都要重新分析新的基本块。
                changed |= OptimizationTrace.attempt(AFFINE, null, function, 0, () -> AffineLoops.run(function))
                    || OptimizationTrace.attempt(UNROLL, null, function, 0, () -> SmallLoopUnroll.run(function));
            }
            if (!changed) break;
            simplifyFunctions(module);
            // 展开后各轮下标可能变成常量。只读数组的元素因此可以直接取初值，再继续折叠使用这些值的运算。
            if (OptimizationTrace.attempt(GLOBAL, module, null, 0, () -> GlobalConstants.run(module)))
                simplifyFunctions(module);
        }
        OptimizationTrace.phase("最终可达性清理");
        OptimizationTrace.module(UNUSED, module, () -> removeUnusedFunctions(module));
        OptimizationTrace.finish();
    }

    /**
     * 在每个函数内先简化控制流并传播已知的局部值，再基于新的控制流图折叠运算、复用表达式、
     * 转发内存值和复用商，最后删除无用指令。
     * 某轮求出的常量可能使下一轮的分支只剩一条路径。每轮比较前后函数文本，
     * 内容不再变化或达到八轮就结束。
     */
    private static void simplifyFunctions(IrModule module) {
        OptimizationTrace.simplify();
        FunctionEffects effects = new FunctionEffects(module);
        for (IrFunction function : module.GetFunctions()) {
            for (int round = 0; round < 8; round++) {
                String before = function.toString();
                OptimizationTrace.function(CFG, function, round + 1, () -> simplifyControlFlow(function));
                OptimizationTrace.function(PROP, function, round + 1, () -> propagateMemory(function));
                // 前面可能已经删块或合并块。用当前代码重建控制流图，后续才知道哪个旧计算一定先于当前计算执行。
                ControlFlow flow = new ControlFlow(function);
                OptimizationTrace.function(FOLD, function, round + 1, () -> foldAndNumber(flow));
                OptimizationTrace.function(MEMORY, function, round + 1, () -> MemoryForwarding.run(function, flow, effects));
                OptimizationTrace.function(DIV, function, round + 1, () -> DivisionRemainders.run(function));
                OptimizationTrace.function(DEAD, function, round + 1, () -> removeDead(function));
                if (before.equals(function.toString())) break;
            }
        }
    }

    /**
     * 从主函数沿调用指令逐层收集被调函数，已访问集合使递归边只处理一次。
     * 删去模块里所有无法从入口到达的函数定义。
     * 内联或编译期求值会减少调用边，因此后续重新扫描时还能发现新失去入口的函数。
     */
    private static void removeUnusedFunctions(IrModule module) {
        Set<IrFunction> reachable = new HashSet<>();
        Deque<IrFunction> queue = new ArrayDeque<>();
        queue.add(module.GetMainFunction());
        while (!queue.isEmpty()) {
            IrFunction function = queue.remove();
            if (!reachable.add(function)) continue;
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                for (Instr instr : block.GetInstrList()) {
                    if (instr instanceof CallInstr call) queue.add(call.GetTargetFunction());
                }
            }
        }
        module.GetFunctions().removeIf(function -> !reachable.contains(function));
    }

    /**
     * 清理三类多余控制流。先删掉终结指令之后的内容，再把结果确定的分支改成直跳，
     * 最后从入口检查可达性并拼接连续基本块。
     */
    private static void simplifyControlFlow(IrFunction function) {
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            List<Instr> instructions = block.GetInstrList();
            boolean terminated = false;
            for (ListIterator<Instr> it = instructions.listIterator(); it.hasNext();) {
                Instr instr = it.next();
                if (terminated) { detach(instr); it.remove(); continue; }
                // 条件已经是常量时只保留会走的路径。两个目标相同的分支连条件值也不需要。
                if (instr instanceof BranchInstr branch &&
                    (isNumber(branch.GetCond()) || branch.GetTrueBlock() == branch.GetFalseBlock())) {
                    IrBasicBlock target = branch.GetTrueBlock();
                    if (isNumber(branch.GetCond()) && number(branch.GetCond()) == 0) target = branch.GetFalseBlock();
                    detach(instr);
                    OptimizationTrace.note(branch, "分支改为直跳 " + target.GetIrName());
                    instr = new JumpInstr(target, block);
                    utils.CompilerTrace.derive(instr, "分支折叠", branch);
                    it.set(instr);
                }
                terminated = instr instanceof JumpInstr || instr instanceof BranchInstr || instr instanceof ReturnInstr;
            }
        }
        ControlFlow flow = new ControlFlow(function);
        Set<IrBasicBlock> reachable = new HashSet<>();
        Deque<IrBasicBlock> queue = new ArrayDeque<>();
        // 从入口沿剩下的边重新遍历。只靠刚被删除的边才能到达的整块代码都会被清掉。
        queue.add(flow.blocks.get(0));
        while (!queue.isEmpty()) {
            IrBasicBlock block = queue.remove();
            if (reachable.add(block)) queue.addAll(flow.successors.get(block));
        }
        for (IrBasicBlock block : new ArrayList<>(flow.blocks)) {
            if (!reachable.contains(block)) {
                block.GetInstrList().forEach(IrSupport::detach);
                function.GetBasicBlocks().remove(block);
            }
        }
        // 每合并一对块就重新建立前驱和后继关系。原来有多个入口的块在删边后可能成为新的合并对象。
        for (int round = 0; round < 100; round++) {
            flow = new ControlFlow(function);
            boolean merged = false;
            for (IrBasicBlock block : new ArrayList<>(flow.blocks)) {
                // 当前块只有这一个前驱，前驱又只能到当前块时，删掉中间的跳转，将两块指令顺次接起来。
                if (block == flow.blocks.get(0) || flow.predecessors.get(block).size() != 1) continue;
                IrBasicBlock pred = flow.predecessors.get(block).iterator().next();
                if (pred == block || flow.successors.get(pred).size() != 1) continue;
                List<Instr> list = pred.GetInstrList();
                if (!(list.get(list.size() - 1) instanceof JumpInstr)) continue;
                OptimizationTrace.note(list.get(list.size() - 1), "删除直跳，把 " + block.GetIrName() + " 接到 " + pred.GetIrName());
                detach(list.remove(list.size() - 1));
                for (Instr instr : block.GetInstrList()) pred.AddInstr(instr);
                function.GetBasicBlocks().remove(block);
                merged = true;
                break;
            }
            if (!merged) break;
        }
    }

    /**
     * 对同一个局部槽合并来自所有前驱的已知值。先复制第一个前驱的出口记录，
     * 再逐项排除其他路径缺失或取值不一致的记录。
     * 留下的映射对每一条进入路径都成立，因此能直接作为当前块开始时的内存状态。
     */
    private static Map<IrValue, IrValue> incoming(ControlFlow flow, IrBasicBlock block,
            Map<IrBasicBlock, Map<IrValue, IrValue>> outgoing) {
        Map<IrValue, IrValue> result = new LinkedHashMap<>();
        if (block == flow.blocks.get(0)) return result;
        boolean first = true;
        for (IrBasicBlock pred : flow.predecessors.get(block)) {
            Map<IrValue, IrValue> values = outgoing.get(pred);
            if (first) { result.putAll(values); first = false; }
            else result.entrySet().removeIf(entry -> !same(entry.getValue(), values.get(entry.getKey())));
        }
        return result;
    }

    /**
     * 先对每个块反复模拟写入，直到块出口的已知值稳定。再顺序扫描指令，把可确定的读取登记为替换项。
     * 局部标量沿控制流传递最近写入的值，其他地址在块内复用同一指针的读取。最后沿替换关系找到最终值，
     * 改接使用者并删除多余读取。
     */
    private static void propagateMemory(IrFunction function) {
        ControlFlow flow = new ControlFlow(function);
        Set<IrValue> slots = scalarSlots(function);
        Map<IrBasicBlock, Map<IrValue, IrValue>> outgoing = new LinkedHashMap<>();
        for (IrBasicBlock block : flow.blocks) outgoing.put(block, new LinkedHashMap<>());
        boolean changed;
        do {
            changed = false;
            for (IrBasicBlock block : flow.blocks) {
                // 第一遍只模拟写入。循环回边也会带来上一轮的值，在结果稳定之前不急着改指令。
                Map<IrValue, IrValue> values = incoming(flow, block, outgoing);
                for (Instr instr : block.GetInstrList()) {
                    List<IrValue> args = instr.GetUseValueList();
                    if (instr instanceof StoreInstr && slots.contains(args.get(1))) values.put(args.get(1), args.get(0));
                }
                if (!values.equals(outgoing.get(block))) { outgoing.put(block, values); changed = true; }
            }
        } while (changed);
        Map<Instr, IrValue> replacements = new LinkedHashMap<>();
        for (IrBasicBlock block : flow.blocks) {
            Map<IrValue, IrValue> values = incoming(flow, block, outgoing);
            // 两张表分别记录不会经其他指针改写的局部标量，以及本块里从同一指针读过的结果。
            // 后者遇到写入或调用就清空。
            Map<IrValue, IrValue> loads = new HashMap<>();
            for (Instr instr : block.GetInstrList()) {
                List<IrValue> args = instr.GetUseValueList();
                if (instr instanceof StoreInstr) {
                    // 普通指针可能指向刚被修改的对象，因此清空已读取的内容。独立标量按各自的槽更新，其他槽仍可保留。
                    loads.clear();
                    if (slots.contains(args.get(1))) values.put(args.get(1), args.get(0));
                } else if (isCall(instr)) {
                    loads.clear();
                } else if (instr instanceof LoadInstr) {
                    IrValue pointer = args.get(0);
                    IrValue known = slots.contains(pointer) ? values.get(pointer) : loads.get(pointer);
                    if (known != null && known != instr) replacements.put(instr, known);
                    else loads.put(pointer, instr);
                }
            }
        }
        for (Map.Entry<Instr, IrValue> replacement : replacements.entrySet()) {
            Instr instr = replacement.getKey();
            IrValue value = replacement.getValue();
            Set<IrValue> visited = new HashSet<>();
            // 一个读出的值可能又被存进另一个槽。沿替换链一直追到最后的值，若绕回已访问的值就放弃这条替换。
            while (value instanceof Instr next && replacements.containsKey(next) && visited.add(value)) {
                value = replacements.get(next);
            }
            if (value == instr || visited.contains(value)) continue;
            OptimizationTrace.replace(instr, value, "沿已知槽值或先前读取追到最终值");
            // 先让所有使用者改读新值，再解除旧指令对操作数的引用，最后从基本块删除旧指令。
            instr.ModifyAllUsersToNewValue(value);
            detach(instr);
            instr.GetInBasicBlock().GetInstrList().remove(instr);
        }
    }

    /**
     * 逐条尝试常量折叠与代数化简。其余纯运算按操作、类型和操作数分组，
     * 再检查同组中是否有支配当前块的旧定义。
     * 折叠成功后直接替换，省去后续查找。相同的地址计算可以复用指针，
     * 读取的内容还要单独判断是否被改写。
     */
    private static void foldAndNumber(ControlFlow flow) {
        flow.computeDominators();
        Map<String, List<Instr>> expressions = new HashMap<>();
        for (IrBasicBlock block : flow.blocks) {
            for (Iterator<Instr> it = block.GetInstrList().iterator(); it.hasNext();) {
                Instr instr = it.next();
                IrValue replacement = fold(instr);
                String rule = "常量折叠或代数化简";
                if (replacement == null && isPure(instr)) {
                    String key = expressionKey(instr);
                    List<Instr> candidates = expressions.computeIfAbsent(key, ignored -> new ArrayList<>());
                    for (Instr previous : candidates) {
                        // 旧计算所在块必须支配当前块。若它仅在某一条分支中执行，另一条路径到达这里时就没有可用结果。
                        if (flow.dominators.get(block).contains(previous.GetInBasicBlock())) {
                            replacement = previous;
                            if (utils.CompilerTrace.active())
                                rule = "公共子表达式，键 " + key + "，复用支配块 " + previous.GetInBasicBlock().GetIrName();
                            break;
                        }
                    }
                    if (replacement == null) candidates.add(instr);
                }
                // 先把后续所有引用转给替代值，再从原操作数的使用者表和当前指令列表中删除本条指令。
                if (replacement != null) {
                    OptimizationTrace.replace(instr, replacement, rule);
                    instr.ModifyAllUsersToNewValue(replacement);
                    detach(instr);
                    it.remove();
                }
            }
        }
    }

    /**
     * 把操作种类、结果类型、各操作数的类型和名字合成查重依据。加法、乘法、相等和不等先排序，
     * 交换左右顺序仍能匹配。减法和除法保留原顺序。
     */
    private static String expressionKey(Instr instr) {
        List<String> operands = new ArrayList<>();
        for (IrValue value : instr.GetUseValueList()) operands.add(value.GetIrType() + " " + value.GetIrName());
        String operation = instr.GetInstrType().toString();
        if (instr instanceof AluInstr alu) {
            operation = alu.GetOpName();
            if (operation.equals("add") || operation.equals("mul")) Collections.sort(operands);
        }
        if (instr instanceof CompareInstr compare) {
            operation = compare.GetCompareOp().toString();
            if (operation.equals("EQ") || operation.equals("NE")) Collections.sort(operands);
        }
        return operation + "/" + instr.GetIrType() + "/" + String.join(",", operands);
    }

    /**
     * 按指令种类计算能在编译期确定的结果。位宽转换保留目标位数，常量算术按符号属性求值，
     * 常量比较得到布尔值。
     * 只有部分操作数已知时，利用恒等关系和加减项抵消，直接复用已有值或构造常量。
     * 仍需运行时计算的表达式继续参与公共子表达式查找。
     */
    private static IrValue fold(Instr instr) {
        List<IrValue> args = instr.GetUseValueList();
        if (instr instanceof CompareInstr compare && compare.GetCompareOp() == CompareInstr.CompareOp.NE) {
            for (int i = 0; i < 2; i++) {
                if (isNumber(args.get(1 - i)) && number(args.get(1 - i)) == 0) {
                    IrValue value = args.get(i);
                    // 已有布尔值扩展后再与零比较是否不等，结果仍是原布尔值。沿扩展链退回去就能省掉重复比较。
                    while (value instanceof ExtendInstr) value = ((Instr) value).GetUseValueList().get(0);
                    if (value.GetIrType().IsInt1Type()) return value;
                }
            }
        }
        if ((instr instanceof TruncInstr || instr instanceof ExtendInstr) && isNumber(args.get(0))) {
            return constant(number(args.get(0)), instr.GetIrType());
        }
        if (instr instanceof AluInstr alu) {
            IrValue left = args.get(0), right = args.get(1);
            String op = alu.GetOpName();
            if (isNumber(left) && isNumber(right)) {
                int a = number(left), b = number(right);
                if (op.startsWith("s")) { a = signedNumber(left); b = signedNumber(right); }
                // 有符号和无符号除余分开计算。遇到常量零除数时保留原运算，避免优化器自己执行除零。
                if ((op.endsWith("div") || op.endsWith("rem")) && b == 0) return null;
                int value = switch (op) {
                    case "add" -> a + b;
                    case "sub" -> a - b;
                    case "mul" -> a * b;
                    case "sdiv" -> a / b;
                    case "srem" -> a % b;
                    case "udiv" -> Integer.divideUnsigned(a, b);
                    case "urem" -> Integer.remainderUnsigned(a, b);
                    default -> throw new IllegalStateException(op);
                };
                return constant(value, instr.GetIrType());
            }
            if (isNumber(right)) {
                int n = number(right);
                if (n == 0 && (op.equals("add") || op.equals("sub"))) return left;
                if (n == 1 && (op.equals("mul") || op.endsWith("div"))) return left;
                if ((n == 0 && op.equals("mul")) || (n == 1 && op.endsWith("rem"))) return constant(0, instr.GetIrType());
            }
            if (isNumber(left) && op.equals("add") && number(left) == 0) return right;
            if (left == right && op.equals("sub")) return constant(0, instr.GetIrType());
            if (instr.GetIrType().IsInt32Type() && (op.equals("add") || op.equals("sub"))) {
                // 把嵌套加减拆成常量之和与各项系数。消去相反项后，若只剩常量或原来的某一个值，
                // 就直接替换整个表达式。
                Map<IrValue, Integer> terms = new LinkedHashMap<>();
                int[] sumAndBudget = {0, 128};
                if (collectLinear(instr, 1, terms, sumAndBudget, 0)) {
                    terms.values().removeIf(coefficient -> coefficient == 0);
                    if (terms.isEmpty()) return constant(sumAndBudget[0], instr.GetIrType());
                    if (terms.size() == 1 && sumAndBudget[0] == 0) {
                        var term = terms.entrySet().iterator().next();
                        if (term.getValue() == 1) return term.getKey();
                    }
                }
            }
        }
        if (instr instanceof CompareInstr compare && isNumber(args.get(0)) && isNumber(args.get(1))) {
            int a = signedNumber(args.get(0)), b = signedNumber(args.get(1));
            int unsigned = Integer.compareUnsigned(number(args.get(0)), number(args.get(1)));
            boolean result = switch (compare.GetCompareOp()) {
                case EQ -> a == b; case NE -> a != b;
                case SGT -> a > b; case SGE -> a >= b; case SLT -> a < b; case SLE -> a <= b;
                case UGT -> unsigned > 0; case UGE -> unsigned >= 0; case ULT -> unsigned < 0; case ULE -> unsigned <= 0;
            };
            return constant(result ? 1 : 0, instr.GetIrType());
        }
        return null;
    }

    /**
     * 沿三十二位加减树递归分解，常量并入总和，其他值累加各自的系数。加法保留两侧符号，
     * 减法只改变右侧符号。
     * 访问数量与递归深度共同控制展开规模。若中途停止，上层放弃本次化简，
     * 避免把不完整的系数当成整个表达式。
     */
    private static boolean collectLinear(IrValue value, int sign, Map<IrValue, Integer> terms,
                                         int[] sumAndBudget, int depth) {
        if (--sumAndBudget[1] < 0 || depth > 16) return false;
        if (isNumber(value)) sumAndBudget[0] += sign * number(value);
        else if (value instanceof AluInstr alu && alu.GetIrType().IsInt32Type() &&
            (alu.GetOpName().equals("add") || alu.GetOpName().equals("sub"))) {
            int rightSign = alu.GetOpName().equals("sub") ? -sign : sign;
            return collectLinear(alu.GetUseValueList().get(0), sign, terms, sumAndBudget, depth + 1) &&
                collectLinear(alu.GetUseValueList().get(1), rightSign, terms, sumAndBudget, depth + 1);
        } else terms.merge(value, sign, Integer::sum);
        return true;
    }

    /**
     * 先去掉只写局部数组的存储，再根据活跃集合反向删除覆盖前不会被读取的标量写入。
     * 以剩余写入、控制转移和调用等必须执行的指令为起点，沿操作数反向标记全部依赖。
     * 没有被标记的计算与分配指令从基本块中移除。
     */
    private static void removeDead(IrFunction function) {
        ArrayUses.removeWriteOnlyStores(function);
        LiveAnalysis live = new LiveAnalysis(function);
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            Set<IrValue> active = new HashSet<>(live.out.get(block));
            List<Instr> list = block.GetInstrList();
            for (int i = list.size() - 1; i >= 0; i--) {
                Instr instr = list.get(i);
                IrValue definition = live.definition(instr);
                // 从块尾往前看，如果变量的新值在下一次覆盖前不会被读，就连这次写入及其对源值的需求一起去掉。
                if (instr instanceof StoreInstr && live.slots.contains(definition) && !active.contains(definition)) {
                    if (utils.CompilerTrace.active()) OptimizationTrace.note(instr, "删除无后续读取的写入，槽 "
                        + definition.GetIrName() + " 不在活跃集合 " + utils.CompilerTrace.names(active));
                    detach(instr); list.remove(i); continue;
                }
                active.remove(definition);
                active.addAll(live.uses(instr));
            }
        }
        Set<Instr> needed = new HashSet<>();
        Deque<Instr> queue = new ArrayDeque<>();
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 把返回、跳转、剩余写内存等无结果指令和所有调用放进队列。即使没有使用返回值，
                // 调用仍可能改变外部状态。
                if (!instr.DefValue() || isCall(instr)) queue.add(instr);
            }
        }
        while (!queue.isEmpty()) {
            Instr instr = queue.remove();
            if (!needed.add(instr)) continue;
            // 每遇到一个由其他指令产生的操作数，就把那条定义指令也放入队列。
            // 已标记集合保证共享的依赖只需展开一次。
            for (IrValue value : instr.GetUseValueList()) if (value instanceof Instr dependency) queue.add(dependency);
        }
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            block.GetInstrList().removeIf(instr -> {
                if (needed.contains(instr)) return false;
                if (utils.CompilerTrace.active()) OptimizationTrace.note(instr, instr.GetIrName() + " 未被有效指令的依赖链标记");
                detach(instr);
                return true;
            });
        }
    }

    /**
     * 通过回边确定循环范围，把操作数在进入循环前就已确定、提前执行也安全的计算移到前置块。
     * 读取指令还要证明相关内存不会在循环中改变。
     * 每次移动保留原指令对象，原来的使用关系仍然有效。
     * 继续扫描可将依赖已移出结果的其他计算也移到循环外。
     */
    private static void hoistInvariants(IrFunction function, FunctionEffects effects) {
        ControlFlow flow = new ControlFlow(function);
        flow.computeDominators();
        Map<IrBasicBlock, Set<IrBasicBlock>> loops = new LinkedHashMap<>();
        for (IrBasicBlock tail : flow.blocks) {
            for (IrBasicBlock header : flow.successors.get(tail)) {
                // 回边的终点支配起点。沿前驱从各条回边往回找，把通向同一循环头的路径合在一起，
                // 避免漏看某条路径上的写入。
                if (!flow.dominators.get(tail).contains(header)) continue;
                Set<IrBasicBlock> loop = loops.computeIfAbsent(header, ignored -> new LinkedHashSet<>());
                loop.add(header);
                Deque<IrBasicBlock> queue = new ArrayDeque<>();
                queue.add(tail);
                while (!queue.isEmpty()) {
                    IrBasicBlock block = queue.remove();
                    if (loop.add(block)) queue.addAll(flow.predecessors.get(block));
                }
            }
        }
        for (var entry : loops.entrySet()) {
            Set<IrBasicBlock> loop = entry.getValue();
            Set<IrValue> slots = scalarSlots(function);
            // 选择唯一的循环外前驱，并确认它只通向循环头。外提的指令插在这个块的最后一次跳转之前。
            List<IrBasicBlock> outside = flow.predecessors.get(entry.getKey()).stream().filter(b -> !loop.contains(b)).toList();
            if (outside.size() != 1) continue;
            IrBasicBlock preheader = outside.get(0);
            if (flow.successors.get(preheader).size() != 1) continue;
            boolean changed;
            do {
                changed = false;
                for (IrBasicBlock block : loop) {
                    for (Iterator<Instr> it = block.GetInstrList().iterator(); it.hasNext();) {
                        Instr instr = it.next();
                        boolean stableLoad = instr instanceof LoadInstr &&
                            stableMemory(instr.GetUseValueList().get(0), slots, loop, effects);
                        // 地址计算本身留在循环里。除法和取余还要确认除数是非零常量，
                        // 以免在循环一次都不执行时提前触发除零。
                        if ((!isPure(instr) && !stableLoad) || instr instanceof GepInstr) continue;
                        if (instr instanceof AluInstr alu && (alu.GetOpName().endsWith("div") || alu.GetOpName().endsWith("rem"))) {
                            IrValue divisor = alu.GetUseValueList().get(1);
                            if (!isNumber(divisor) || number(divisor) == 0) continue;
                        }
                        boolean invariant = true;
                        for (IrValue value : instr.GetUseValueList()) {
                            // 操作数必须在循环外产生，而且每条到达插入位置的路径都已经算出它。移走一条定义后，
                            // 再扫描一轮可能让后续使用者也满足条件。
                            if (value instanceof Instr definition && (loop.contains(definition.GetInBasicBlock()) ||
                                !flow.dominators.get(preheader).contains(definition.GetInBasicBlock()))) invariant = false;
                        }
                        if (invariant) {
                            if (utils.CompilerTrace.active()) OptimizationTrace.note(instr, "循环头 " + entry.getKey().GetIrName()
                                + "，循环块 " + utils.CompilerTrace.names(loop) + "，移动到 " + preheader.GetIrName()
                                + (stableLoad ? "，循环内存稳定" : "，操作数均为循环不变量"));
                            // 插在前置块的终结指令之前，保证进入循环时值已算好。后续回边只回到循环头，不会反复执行这条计算。
                            it.remove(); preheader.AddInstrBeforeTerminator(instr); changed = true;
                        }
                    }
                }
            } while (changed);
        }
    }

    /**
     * 判断循环里的读取能否改成进入循环前只读一次。逐条回溯写入地址的根对象，
     * 查找可能覆盖该局部标量或全局标量的写入。
     * 局部槽的地址没有传出。全局量还可能经未知指针或其他函数被修改，
     * 因此额外检查写入来源和调用副作用。
     */
    private static boolean stableMemory(IrValue pointer, Set<IrValue> slots,
                                        Set<IrBasicBlock> loop, FunctionEffects effects) {
        boolean local = slots.contains(pointer);
        if (!local && !(pointer instanceof IrGlobalValue global && isNumber(global.GetInitializer()))) return false;
        for (IrBasicBlock block : loop) {
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof StoreInstr) {
                    IrValue target = instr.GetUseValueList().get(1);
                    while (target instanceof GepInstr) target = ((Instr) target).GetUseValueList().get(0);
                    if (target == pointer) return false;
                    if (!local && !(target instanceof IrGlobalValue) && !(target instanceof AllocateInstr)) return false;
                }
                if (!local && isCall(instr) &&
                    (!(instr instanceof CallInstr call) || !effects.isPure(call.GetTargetFunction()))) return false;
            }
        }
        return true;
    }
}
