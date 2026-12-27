package optimize;

import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/**
 * 有些化简要看整个程序还有谁调用谁，有些只要看当前函数里一个值从哪来、在哪里用。
 * 这两类工作交替进行。内联让调用处看到了函数体里的计算，算出常量以后，原来必须保留的分支又可能整段消失。
 */
public final class OptimizeManager {
    private OptimizeManager() { }

    /**
     * 先从主函数找出可能执行的函数，再处理尾递归和反复读写的全局标量。接着交替做函数内化简、内联和常量求值。
     * 等调用关系更新，再看循环里哪些计算只需做一次，哪些循环能直接求出结果或完全展开。最后清掉已经没人调用的函数。
     */
    public static void optimize(IrModule module) {
        removeUnusedFunctions(module);
        for (IrFunction function : module.GetFunctions())
            TailRecursion.run(function);
        ScalarGlobalCache.run(module);
        // 这里连做三轮，因为这一轮的改动可能让前面跳过的地方也满足条件。
        // 比如函数体搬进主函数后，原来由多个函数共用的全局变量就可能只剩主函数还在读写。
        for (int iteration = 0; iteration < 3; iteration++) {
            GlobalLocalization.run(module);
            simplifyFunctions(module);
            for (IrFunction function : module.GetFunctions())
                AffineLoops.run(function);
            simplifyFunctions(module);
            GlobalConstants.run(module);
            SmallFunctionInline.run(module);
            ControlFlowInline.run(module);
            new ConstantCallEvaluation(module).run(module);
            removeUnusedFunctions(module);
        }
        simplifyFunctions(module);

        // 内联和求值已经改变了调用关系。重新检查哪些函数会改动外部数据，才能判断一次读取或调用的结果能不能留到下一轮用。
        FunctionEffects effects = new FunctionEffects(module);
        for (IrFunction function : module.GetFunctions()) {
            hoistInvariants(function, effects);
            LoopInvariantCalls.run(function, effects);
        }
        simplifyFunctions(module);
        for (int round = 0; round < 8; round++) {
            boolean changed = false;
            for (IrFunction function : module.GetFunctions()) {
                // 先试着直接算出循环结束时的值。当前函数里没有这样的循环，才尝试把短循环逐轮展开。每轮每个函数至多改一处。
                changed |= AffineLoops.run(function)
                    || SmallLoopUnroll.run(function);
            }
            if (!changed) break;
            simplifyFunctions(module);
            // 展开以后，各轮访问数组时用的下标可能都确定了。只读数组就能直接取对应的初值，接着把用到它的运算也算出来。
            if (GlobalConstants.run(module))
                simplifyFunctions(module);
        }

        removeUnusedFunctions(module);
    }

    /**
     * 先删去走不到的路径，沿剩下的路径推断变量的值。再化简运算、复用算过的结果和读过的值，最后删掉没有用途的指令。
     * 本轮算出的常量可能让下一轮的分支只剩一种走法。每轮比较函数的中间代码，内容不再变化就停，最多做八轮。
     */
    private static void simplifyFunctions(IrModule module) {
        FunctionEffects effects = new FunctionEffects(module);
        for (IrFunction function : module.GetFunctions()) {
            for (int round = 0; round < 8; round++) {
                String before = function.toString();
                simplifyControlFlow(function);
                propagateMemory(function);
                // 前面可能已经删掉或合并了基本块。按现在的跳转关系重新建图，才能判断先前的计算是不是每条来路都执行过。
                ControlFlow flow = new ControlFlow(function);
                foldAndNumber(flow);
                MemoryForwarding.run(function, flow, effects);
                DivisionRemainders.run(function);
                removeDead(function);
                if (before.equals(function.toString())) break;
            }
        }
    }

    /**
     * 从主函数开始，遇到调用就把目标函数放进队列。每个函数只展开一次，递归调用也不会让遍历兜圈。
     * 最后删掉从主函数找不到的定义。内联或直接算出调用结果后，原来能到达的函数也可能失去最后一个调用点。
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
     * 先清掉同一块里跳转或返回之后的指令，把去向已经确定的条件跳转换成直接跳转。
     * 再从入口找出还能执行的块，删掉走不到的，最后把必定连续执行的块接在一起。
     */
    private static void simplifyControlFlow(IrFunction function) {
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            List<Instr> instructions = block.GetInstrList();
            boolean terminated = false;
            for (ListIterator<Instr> it = instructions.listIterator(); it.hasNext();) {
                Instr instr = it.next();
                // 遇到过跳转或返回，控制流就已经离开了这个块。后面的指令执行不到，删除时也要解除它们对操作数的引用。
                if (terminated) { detach(instr); it.remove(); continue; }
                // 条件是常量时，按真假选出唯一的去处。两条路本来就去同一个块时，连条件的值都不用知道。
                if (instr instanceof BranchInstr branch &&
                    (isNumber(branch.GetCond()) || branch.GetTrueBlock() == branch.GetFalseBlock())) {
                    IrBasicBlock target = branch.GetTrueBlock();
                    if (isNumber(branch.GetCond()) && number(branch.GetCond()) == 0) target = branch.GetFalseBlock();

                    detach(instr);
                    instr = new JumpInstr(target, block);

                    it.set(instr);
                }
                terminated = instr instanceof JumpInstr || instr instanceof BranchInstr || instr instanceof ReturnInstr;
            }
        }
        ControlFlow flow = new ControlFlow(function);
        Set<IrBasicBlock> reachable = new HashSet<>();
        Deque<IrBasicBlock> queue = new ArrayDeque<>();
        // 刚删掉一条边，并不代表它指向的块一定没用。重新从入口走一遍，连别的路径也到不了的块才能删。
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
        // 每接起两个块，周围的前驱和后继关系都会变化。重新建图再找下一对，避免拿已经删掉的块来判断。
        for (int round = 0; round < 100; round++) {
            flow = new ControlFlow(function);
            boolean merged = false;
            for (IrBasicBlock block : new ArrayList<>(flow.blocks)) {
                // 当前块只能从这个前驱进入，前驱又只能到当前块，两段代码就一定连着执行。删掉中间的跳转，接上后一段指令。
                if (block == flow.blocks.get(0) || flow.predecessors.get(block).size() != 1) continue;
                IrBasicBlock pred = flow.predecessors.get(block).iterator().next();
                if (pred == block || flow.successors.get(pred).size() != 1) continue;
                List<Instr> list = pred.GetInstrList();
                if (!(list.get(list.size() - 1) instanceof JumpInstr)) continue;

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
     * 同一个局部变量从不同分支过来，最后一次写入的值可能不同。先拿第一个前驱的记录，再逐项和其他前驱对照。
     * 任何一路不知道这个值，或者知道的值不一样，都不能在汇合处直接替换读取。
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
     * 先推算各块执行结束时每个局部槽里存着什么。等所有块的结果稳定，再逐条检查哪些读取能换成已知值。
     * 普通指针可能指向同一片内存，所以这里只在同一块里、没有写入和调用隔开的情况下复用它们的读取结果。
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
                // 循环头既能从外面进入，也能从上一轮跳回来。先只模拟写入，反复合并各条来路，等出口记录稳定再改指令。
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
            // 局部标量的值从各个前驱合并得到。其他指针单独记在下面这张表里，每进一个块就从空表开始。
            Map<IrValue, IrValue> loads = new HashMap<>();
            for (Instr instr : block.GetInstrList()) {
                List<IrValue> args = instr.GetUseValueList();
                if (instr instanceof StoreInstr) {
                    // 两个不同的指针也可能指向同一地址，写入后先清掉普通指针的读取记录。独立的局部槽只更新刚写入的那一个。
                    loads.clear();
                    if (slots.contains(args.get(1))) {
                        values.put(args.get(1), args.get(0));
                    }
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
            // 一次读取可能被换成更早的读取，而那次读取又能换成别的值。沿着这条链找到最终来源，遇到环就放弃替换。
            while (value instanceof Instr next && replacements.containsKey(next) && visited.add(value)) {
                value = replacements.get(next);
            }
            if (value == instr || visited.contains(value)) continue;

            // 先让用到读取结果的指令改用新值，再从原操作数的使用记录中去掉这次读取，最后删掉指令本身。
            instr.ModifyAllUsersToNewValue(value);
            detach(instr);
            instr.GetInBasicBlock().GetInstrList().remove(instr);
        }
    }

    /**
     * 先看当前指令能不能直接算出结果，或者化简成已有的值。还需要计算的纯运算，再按运算种类、类型和操作数查重。
     * 找到相同的式子还要看控制流，只有走到这里一定已经算过的结果才能复用。
     */
    private static void foldAndNumber(ControlFlow flow) {
        flow.computeDominators();
        Map<String, List<Instr>> expressions = new HashMap<>();
        for (IrBasicBlock block : flow.blocks) {
            for (Iterator<Instr> it = block.GetInstrList().iterator(); it.hasNext();) {
                Instr instr = it.next();
                IrValue replacement = fold(instr);

                if (replacement == null && isPure(instr)) {
                    String key = expressionKey(instr);

                    List<Instr> candidates = expressions.computeIfAbsent(key, ignored -> new ArrayList<>());
                    for (Instr previous : candidates) {
                        // 旧计算若只在其中一个分支执行，走另一条路过来就拿不到结果。检查支配关系可以排除这种情况。
                        if (flow.dominators.get(block).contains(previous.GetInBasicBlock())) {
                            replacement = previous;

                            break;
                        }
                    }
                    if (replacement == null) candidates.add(instr);
                }
                // 替代值接手原结果的所有用途。这条指令也不再读取原来的操作数，先解除引用再从块中删掉。
                if (replacement != null) {
                    instr.ModifyAllUsersToNewValue(replacement);
                    detach(instr);
                    it.remove();
                }
            }
        }
    }

    /**
     * 用运算种类、结果类型和各操作数的类型与名字来区分表达式。
     * 加法、乘法、相等和不等可以交换两边，先排序就能认出顺序相反的同一计算。减法和除法要保留原顺序。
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
     * 两边都是常量时，按原运算的符号和位宽求出结果。只有一边是常量时，也可以利用加零、乘一等关系省掉计算。
     * 再看多层加减里有没有互相抵消的项。没有找到替代值的表达式，留给后面的查重过程。
     */
    private static IrValue fold(Instr instr) {
        List<IrValue> args = instr.GetUseValueList();
        if (instr instanceof CompareInstr compare && compare.GetCompareOp() == CompareInstr.CompareOp.NE) {
            for (int i = 0; i < 2; i++) {
                if (isNumber(args.get(1 - i)) && number(args.get(1 - i)) == 0) {
                    IrValue value = args.get(i);
                    // 布尔值扩展成整数后仍然只有零和一，再判断它是否非零，答案就是原来的布尔值。沿扩展指令往回找就能拿到它。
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
                // 除数为零时保留原指令，防止编译器自己执行除零。其余情况按原来的有符号或无符号规则求商和余数。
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
                IrValue folded = constant(value, instr.GetIrType());

                return folded;
            }
            // 只知道右边的数也能继续判断。加减零、乘除一都保留左值，乘零和对一取余则直接得到零。
            if (isNumber(right)) {
                int n = number(right);
                if (n == 0 && (op.equals("add") || op.equals("sub"))) return left;
                if (n == 1 && (op.equals("mul") || op.endsWith("div"))) return left;
                if ((n == 0 && op.equals("mul")) || (n == 1 && op.endsWith("rem"))) return constant(0, instr.GetIrType());
            }
            if (isNumber(left) && op.equals("add") && number(left) == 0) return right;
            if (left == right && op.equals("sub")) return constant(0, instr.GetIrType());
            if (instr.GetIrType().IsInt32Type() && (op.equals("add") || op.equals("sub"))) {
                // 展开多层加减，把同一个值出现的正负次数加起来。抵消后若只剩常数，或恰好只剩一份原值，就用它换掉整段计算。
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
     * 沿三十二位加减表达式往下拆。遇到减法只翻转右边的符号，常量并入总和，其他值分别累计系数。
     * 递归太深或访问的项太多就退出，已经统计的部分只代表半个式子，不能拿去替换原计算。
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
     * 先删除只写不读的局部数组写入，再倒着找出局部标量里没被读过就失效的写入。
     * 从剩下必须执行的指令出发，沿操作数追到产生它们的指令。最后没有被追到的计算就可以整条删掉。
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
                // 从块尾倒推到一次写入，如果这个槽里的新值在下次覆盖或退出前都用不到，就删掉写入，也不再为它保留源值。
                if (instr instanceof StoreInstr && live.slots.contains(definition) && !active.contains(definition)) {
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
                // 返回、跳转和剩余的写入都要保留。调用即使没人接收返回值，也可能修改外部状态，所以一起放进队列。
                if (!instr.DefValue() || isCall(instr)) queue.add(instr);
            }
        }
        while (!queue.isEmpty()) {
            Instr instr = queue.remove();
            if (!needed.add(instr)) continue;
            // 如果一个操作数是前面某条指令算出来的，那条指令也必须留下。多个地方共用同一个结果时，只追溯一次它的来源。
            for (IrValue value : instr.GetUseValueList()) if (value instanceof Instr dependency) queue.add(dependency);
        }
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            block.GetInstrList().removeIf(instr -> {
                if (needed.contains(instr)) return false;

                detach(instr);
                return true;
            });
        }
    }

    /**
     * 先用回边圈出一整个循环，再找每轮都算出同一个值的指令。只有提前执行也安全，才移到循环前面。
     * 对读取还要多查一步，地址相同并不能保证里面存的值每轮都相同。
     */
    private static void hoistInvariants(IrFunction function, FunctionEffects effects) {
        ControlFlow flow = new ControlFlow(function);
        flow.computeDominators();
        Map<IrBasicBlock, Set<IrBasicBlock>> loops = new LinkedHashMap<>();
        for (IrBasicBlock tail : flow.blocks) {
            for (IrBasicBlock header : flow.successors.get(tail)) {
                // 回边指向的循环头支配回边的起点。从各个起点沿前驱往回找，把回到同一循环头的路径合起来，才不会漏掉某条路径上的写入。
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
            // 找到唯一从循环外进入的块，再确认它没有别的去处。这样移到这里的计算不会跑到无关分支上。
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
                        // 这里保留循环里的元素地址计算。除法和取余只有除数是非零常量才继续检查，避免循环原本一次也不执行却提前触发除零。
                        if ((!isPure(instr) && !stableLoad) || instr instanceof GepInstr) continue;
                        if (instr instanceof AluInstr alu && (alu.GetOpName().endsWith("div") || alu.GetOpName().endsWith("rem"))) {
                            IrValue divisor = alu.GetUseValueList().get(1);
                            if (!isNumber(divisor) || number(divisor) == 0) continue;
                        }
                        boolean invariant = true;
                        for (IrValue value : instr.GetUseValueList()) {
                            // 所有操作数都得在循环外算好，而且从哪条路走到前置块都能拿到。
                            // 一条定义被移出去以后，依赖它的下一条指令也可能符合条件，所以还要再扫一轮。
                            if (value instanceof Instr definition && (loop.contains(definition.GetInBasicBlock()) ||
                                !flow.dominators.get(preheader).contains(definition.GetInBasicBlock()))) invariant = false;
                        }
                        if (invariant) {
                            // 把计算插到前置块的跳转之前。第一次进入循环时结果已经就绪，后面每轮只跳回循环头，不会重复执行这条指令。
                            it.remove(); preheader.AddInstrBeforeTerminator(instr); changed = true;
                        }
                    }
                }
            } while (changed);
        }
    }

    /**
     * 要把循环里的读取挪到入口，先沿每次写入的地址找到最初的对象，检查有没有写到同一处。
     * 局部槽的地址没有传出去，全局标量却可能被其他指针或被调函数改写，所以还要排查来源不明的写入和调用。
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
