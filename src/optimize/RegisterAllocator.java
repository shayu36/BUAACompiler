package optimize;

import midend.llvm.constant.IrConstantString;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 两个值能不能共用寄存器，关键看写入其中一个时，另一个还要不要用。把不能共用的值连起来，就得到了冲突图。
 * 分配时避开相邻的值已经占用的寄存器。如果一个值在函数调用返回后还要用，还得避开可能被这次调用改写的寄存器。
 */
public final class RegisterAllocator {
    private static final List<String> SAVED = List.of("$s0", "$s1", "$s2", "$s3", "$s4", "$s5", "$s6", "$s7");
    // 零到二号临时寄存器留给单条指令取数和计算，三号留给大偏移寻址。四到九号才分给中间结果，它们的内容可能被下一次调用改写。
    private static final List<String> TEMPORARY = List.of("$t4", "$t5", "$t6", "$t7", "$t8", "$t9");
    private static final List<String> ARGUMENTS = List.of("$a0", "$a1", "$a2", "$a3");
    public final Map<IrValue, String> registers = new LinkedHashMap<>();
    public final Set<IrValue> slots;
    public final List<String> savedRegisters;

    /**
     * 从每个块的出口往前推，找出哪些值必须同时保留。分配结束后，一张表记下每个值放在哪里，
     * 另一张表列出本函数用过哪些保存寄存器，后端据此安排入口的备份和返回前的恢复。
     */
    public RegisterAllocator(IrFunction function) {
        this(function, Set.of());
    }

    /** 即使比较会并入分支，分析时仍沿用原指令的读写关系。先建冲突图，再分配寄存器，最后检查哪些复制可以合并。 */
    public RegisterAllocator(IrFunction function, Set<CompareInstr> fused) {
        LiveAnalysis analysis = new LiveAnalysis(function);

        slots = analysis.slots;

        // 冲突关系决定哪些位置不能选，复制关系决定优先试哪个位置，引用次数和是否跨调用决定先给谁分。
        Map<IrValue, Set<IrValue>> graph = new LinkedHashMap<>();
        Map<IrValue, Integer> references = new HashMap<>();
        Map<IrValue, Set<IrValue>> copies = new HashMap<>();
        Set<IrValue> acrossCalls = new HashSet<>();
        boolean copyAware = !System.getProperty("compiler.copyAware","on").equalsIgnoreCase("off");
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            // 走出当前块以后，后继块可能还要读这里算出的值。所以从块的出口集合开始倒推，不能每个块都从空集合开始。
            Set<IrValue> live = new LinkedHashSet<>(analysis.out.get(block));
            List<Instr> instructions = block.GetInstrList();

            for (int i = instructions.size() - 1; i >= 0; i--) {
                Instr instr = instructions.get(i);
                IrValue definition = analysis.definition(instr);

                IrValue copySource = null;
                // 这次读写只是原样复制一个三十二位整数，源和结果在这一刻内容相同，可以暂时共用位置。
                // 以后若改写其中一个时另一个还要用，仍会在那次改写处发现冲突。
                if (copyAware && instr instanceof LoadInstr && instr.GetIrType().IsInt32Type() &&
                    slots.contains(instr.GetUseValueList().get(0))) copySource = instr.GetUseValueList().get(0);
                if (copyAware && instr instanceof StoreInstr && slots.contains(definition) &&
                    instr.GetUseValueList().get(0).GetIrType().IsInt32Type() &&
                    ((AllocateInstr)definition).GetTargetType().IsInt32Type()) copySource = instr.GetUseValueList().get(0);
                if (instr instanceof midend.llvm.instr.LoadInstr && slots.contains(instr.GetUseValueList().get(0))) {
                    preferCopy(copies, instr, instr.GetUseValueList().get(0));
                } else if (instr instanceof midend.llvm.instr.StoreInstr && slots.contains(definition)) {
                    preferCopy(copies, definition, instr.GetUseValueList().get(0));
                }
                if (candidate(definition)) {
                    graph.computeIfAbsent(definition, ignored -> new LinkedHashSet<>());
                    // 写入新结果会覆盖寄存器的旧内容。凡是写完还要用的其他值，都要和新结果连边，本次等值复制的源除外。
                    for (IrValue other : live) if (other != copySource) connect(graph, definition, other);
                    // 继续往前推时，这条指令的结果还没产生，先把它移出去。对调用来说，刚返回的值就不会被当成调用前的旧值。
                    live.remove(definition);
                }
                // 现在已经去掉返回值，还没加进本次传入的实参。此时留下的值在调用前就存在，调用结束后还要用。
                // 如果先把实参加进来，那些只用来传参、返回后再也不用的值也会被误判成需要保护。
                if (IrSupport.isCall(instr)) {
                    acrossCalls.addAll(live);
                }

                // 再把这条指令要读的值加进来，就得到了执行它之前必须准备好的值。每读到一个候选值，也给它多记一次引用。
                for (IrValue use : analysis.uses(instr)) {
                    if (candidate(use)) {
                        graph.computeIfAbsent(use, ignored -> new LinkedHashSet<>());
                        references.merge(use, 1, Integer::sum);
                        live.add(use);
                    }
                }
            }
            // 形参在进入函数时就已经有值，函数体里找不到对应的定义指令。在入口给同时活跃的值两两连边，避免接收后一个参数时覆盖前一个。
            if (block == function.GetBasicBlocks().get(0)) {
                for (IrValue value : live) for (IrValue other : live) connect(graph, value, other);
            }
        }
        List<IrValue> order = new ArrayList<>(graph.keySet());
        // 跨调用的值能选的位置少，先给它们分。同一组里先分经常被读的值，尽量减少反复从栈里取数的次数。
        order.sort(Comparator.<IrValue>comparingInt(v -> acrossCalls.contains(v) ? 1 : 0).reversed()
            .thenComparing(Comparator.<IrValue>comparingInt(v -> references.getOrDefault(v, 0)).reversed())
            .thenComparing(IrValue::GetIrName));
        // 基址和偏移都已确定的地址，用到时可以重新算。第一遍先不为它们占用寄存器。
        List<IrValue> materialized = order.stream().filter(v -> !staticAddress(v)).toList();
        Map<IrValue, String> chosen = color(materialized, graph, copies, acrossCalls, Map.of(), List.of());

        // 分配顺序会影响谁先拿到寄存器。如果还有值没分到，就让固定地址也参与一次，再去掉这些地址，比较其他值的分配结果。
        if (chosen.size() < materialized.size() && materialized.size() < order.size()) {
            Map<IrValue, String> original = color(order, graph, copies, acrossCalls, Map.of(), List.of());
            original.keySet().removeIf(RegisterAllocator::staticAddress);
            if (!preservesAllocation(function, original, chosen, copies)) chosen = original;
        }
        // 函数里没有调用和输入输出时，参数寄存器不会被下一次传参占用。试着把前四个形参留在原位，连入口的搬运也能省下。
        boolean leafArguments = !System.getProperty("compiler.leafArguments", "on").equalsIgnoreCase("off") &&
            function.GetBasicBlocks().stream().flatMap(b -> b.GetInstrList().stream()).noneMatch(IrSupport::isCall);
        if (leafArguments) {
            Map<IrValue, String> incoming = new LinkedHashMap<>();
            for (int i = 0; i < Math.min(4, function.GetParameterList().size()); i++) {
                IrValue parameter = function.GetParameterList().get(i);
                if (graph.containsKey(parameter)) incoming.put(parameter, ARGUMENTS.get(i));
            }
            Map<IrValue, String> proposed = color(materialized, graph, copies, acrossCalls, incoming, ARGUMENTS);
            if (preservesAllocation(function, chosen, proposed, copies)) chosen = proposed;
        }

        if (copyAware) coalesceResults(materialized, graph, copies, acrossCalls, chosen);
        registers.putAll(chosen);
        // 只列出这次真正用过的保存寄存器。函数入口把它们原来的内容存到本层栈帧，返回前再恢复，上一层的值就不会丢。
        savedRegisters = SAVED.stream().filter(registers::containsValue).toList();
    }

    /**
     * 分配结果时，复制源可能还没有位置。等全部分完，再试着让结果和源共用寄存器，扩展和截断也一起检查。
     * 已经与某个复制对象共用位置的结果保持原样，免得省下一次搬运又多出另一次。
     */
    private static void coalesceResults(List<IrValue> order, Map<IrValue, Set<IrValue>> graph,
            Map<IrValue, Set<IrValue>> copies, Set<IrValue> acrossCalls, Map<IrValue, String> chosen) {
        for (IrValue value : order) {
            if (value instanceof ExtendInstr || value instanceof TruncInstr) {
                preferCopy(copies, value, ((Instr) value).GetUseValueList().get(0));
            }
        }
        for (IrValue value : order) {
            if (!(value instanceof Instr) || value instanceof AllocateInstr) continue;
            String current = chosen.get(value);
            Set<IrValue> partners = copies.get(value);
            if (current == null || partners == null || partners.stream().anyMatch(v -> current.equals(chosen.get(v)))) continue;
            for (IrValue partner : partners) {
                String color = chosen.get(partner);
                if (color == null || ARGUMENTS.contains(color)) continue;
                // 复制源用完就可以丢，结果却可能要留到下次调用返回。遇到这种情况，结果不能跟着源搬到临时寄存器里。
                if (acrossCalls.contains(value) && !SAVED.contains(color)) continue;
                // 还要看所有冲突邻居。只要其中一个占了这个位置，改过去就可能把它的值盖掉。
                if (graph.get(value).stream().anyMatch(v -> color.equals(chosen.get(v)))) continue;
                chosen.put(value, color);
                break;
            }
        }
    }

    /**
     * 把一个物理寄存器看成一种颜色。按顺序给每个值挑颜色，相邻的点不能同色。
     * 先试能省掉复制的位置，再试其余位置。分不到颜色的值由后端安排到栈上。
     */
    private static Map<IrValue, String> color(List<IrValue> order, Map<IrValue, Set<IrValue>> graph,
            Map<IrValue, Set<IrValue>> copies, Set<IrValue> acrossCalls,
            Map<IrValue, String> fixed, List<String> extraColors) {
        // 先填入已经固定的位置。以后处理相邻的值时，这些寄存器从一开始就算作已被占用。
        Map<IrValue, String> allocation = new LinkedHashMap<>(fixed);
        for (IrValue value : order) {
            if (allocation.containsKey(value)) continue;
            Set<String> occupied = new HashSet<>();
            for (IrValue neighbor : graph.get(value)) occupied.add(allocation.get(neighbor));
            List<String> colors = new ArrayList<>();
            // 调用可能改写临时寄存器，跨调用的值只能从保存寄存器里挑。额外的参数寄存器只在没有调用时才会加入。
            if (!acrossCalls.contains(value)) colors.addAll(TEMPORARY);
            colors.addAll(extraColors);
            colors.addAll(SAVED);
            List<String> preferred = new ArrayList<>();
            // 如果复制的另一端已经有寄存器，就把它提前到候选列表前面。这个位置仍要符合当前值的保护要求，也不能与邻居冲突。
            for (IrValue copy : copies.getOrDefault(value, Set.of())) {
                String color = allocation.get(copy);
                if (color != null && colors.contains(color) && !preferred.contains(color)) preferred.add(color);
            }
            colors.removeAll(preferred);
            colors.addAll(0, preferred);
            // 找到第一个没被邻居占用的位置就记下来。全部被占用时表里不填这一项，后端据此知道要给它留栈槽。
            for (String color : colors) {
                if (!occupied.contains(color)) { allocation.put(value, color); break; }
            }
        }
        return allocation;
    }

    /**
     * 换方案前先看原来有寄存器的值是否都还能分到，再看入口是否多了栈参数加载、需要备份的寄存器是否变多。
     * 最后检查原来共用位置的复制和位宽转换有没有被拆开，避免在别处多出搬运。
     */
    private static boolean preservesAllocation(IrFunction function, Map<IrValue, String> old,
            Map<IrValue, String> proposed, Map<IrValue, Set<IrValue>> copies) {
        if (!proposed.keySet().containsAll(old.keySet())) return false;
        // 第五个及以后的参数本来就在栈上，可以等用到时再读。给它新分一个寄存器，反而可能让根本用不到它的路径也在入口多读一次。
        for (int i = 4; i < function.GetParameterList().size(); i++) {
            IrValue parameter = function.GetParameterList().get(i);
            if (!old.containsKey(parameter) && proposed.containsKey(parameter)) return false;
        }
        if (SAVED.stream().filter(proposed::containsValue).count() > SAVED.stream().filter(old::containsValue).count()) return false;
        for (var entry : copies.entrySet()) for (IrValue other : entry.getValue()) {
            String before = old.get(entry.getKey());
            if (before != null && before.equals(old.get(other)) &&
                !Objects.equals(proposed.get(entry.getKey()), proposed.get(other))) return false;
        }
        for (IrBasicBlock block : function.GetBasicBlocks()) for (Instr instr : block.GetInstrList()) {
            if (instr.GetInstrType() != InstrType.EXTEND && instr.GetInstrType() != InstrType.TRUNC) continue;
            String before = old.get(instr);
            IrValue source = instr.GetUseValueList().get(0);
            if (before != null && before.equals(old.get(source)) && !Objects.equals(proposed.get(instr), proposed.get(source))) return false;
        }
        return true;
    }

    /**
     * 沿着常量下标往回找，直到找到局部对象、全局对象或字符串，就能用固定基址和偏移重建地址。
     * 数组形参的基址来自调用者，即使下标固定，也得先拿到这次传入的地址。
     */
    private static boolean staticAddress(IrValue value) {
        if (!(value instanceof GepInstr)) return false;
        while (value instanceof GepInstr gep && IrSupport.isNumber(gep.GetUseValueList().get(1))) {
            value = gep.GetUseValueList().get(0);
        }
        return value instanceof AllocateInstr || value instanceof IrGlobalValue || value instanceof IrConstantString;
    }

    /** 形参和计算结果都可以参与分配。分配局部空间的指令里，只有能单独追踪的标量槽参与，局部数组仍要占一段连续内存。 */
    private boolean candidate(IrValue value) {
        return value instanceof IrParameter || (value instanceof Instr &&
            (!(value instanceof AllocateInstr) || slots.contains(value)));
    }

    /** 复制两端互相登记。无论哪一端先分到寄存器，另一端都会优先试同一个位置。 */
    private static void preferCopy(Map<IrValue, Set<IrValue>> copies, IrValue a, IrValue b) {
        copies.computeIfAbsent(a, ignored -> new LinkedHashSet<>()).add(b);
        copies.computeIfAbsent(b, ignored -> new LinkedHashSet<>()).add(a);
    }

    /** 一个值不会和自己冲突。其余参与分配的两个值互相登记为邻居，这样无论先分哪一个，另一个都能避开它。 */
    private void connect(Map<IrValue, Set<IrValue>> graph, IrValue left, IrValue right) {
        if (left == right || !candidate(left) || !candidate(right)) return;
        graph.computeIfAbsent(left, ignored -> new LinkedHashSet<>()).add(right);
        graph.computeIfAbsent(right, ignored -> new LinkedHashSet<>()).add(left);
    }
}
