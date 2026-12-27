package optimize;

import midend.llvm.constant.IrConstantString;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import utils.CompilerTrace;

/**
 * 为每个函数建立值与物理寄存器的对应关系。先反向分析同时存活的值，互相不能覆盖的值之间连边，
 * 内容相同的复制双方则优先共用寄存器。
 * 跨调用仍要保留的值从保存寄存器中选取。没有可用位置的值由栈槽保存，
 * 能够静态重算的地址由基址和偏移重新得到。
 */
public final class RegisterAllocator {
    private static final List<String> SAVED = List.of("$s0", "$s1", "$s2", "$s3", "$s4", "$s5", "$s6", "$s7");
    // 零到二号临时寄存器供单条指令展开，三号用于计算大偏移地址。四到九号参与分配，
    // 函数调用可能改写它们。
    private static final List<String> TEMPORARY = List.of("$t4", "$t5", "$t6", "$t7", "$t8", "$t9");
    private static final List<String> ARGUMENTS = List.of("$a0", "$a1", "$a2", "$a3");
    public final Map<IrValue, String> registers = new LinkedHashMap<>();
    public final Set<IrValue> slots;
    public final List<String> savedRegisters;

    /**
     * 从块出口开始逐条逆推，分别记录冲突边、复制关系、引用次数和跨调用仍活跃的值。
     * 优先为跨调用值分配，其次考虑引用次数，最后按名字稳定排序。
     * 初次着色后比较可选方案，再尝试合并复制。最终分配表决定每个值的位置，
     * 实际用过的保存寄存器决定函数入口和出口要保护哪些旧值。
     */
    public RegisterAllocator(IrFunction function) {
        LiveAnalysis analysis = new LiveAnalysis(function);
        boolean trace = CompilerTrace.active();
        StringBuilder scan = trace ? new StringBuilder() : null;
        Set<Integer> sourceLines = trace ? new TreeSet<>() : null;
        slots = analysis.slots;
        if (trace) for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) if (instr instanceof LoadInstr load) CompilerTrace.variableRead(load);
        }
        Map<IrValue, Set<IrValue>> graph = new LinkedHashMap<>();
        Map<IrValue, Integer> references = new HashMap<>();
        Map<IrValue, Set<IrValue>> copies = new HashMap<>();
        Set<IrValue> acrossCalls = new HashSet<>();
        boolean copyAware = !System.getProperty("compiler.copyAware","on").equalsIgnoreCase("off");
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            // 后继块可能还会读取前面计算的值，因此从块出口的活跃集合开始，逐条倒推。
            Set<IrValue> live = new LinkedHashSet<>(analysis.out.get(block));
            List<Instr> instructions = block.GetInstrList();
            if (trace) {
                scan.append("\n块 ").append(block.GetIrName())
                    .append("  前驱=").append(CompilerTrace.names(analysis.flow.predecessors.get(block)))
                    .append("  后继=").append(CompilerTrace.names(analysis.flow.successors.get(block)))
                    .append("\n  IN=").append(CompilerTrace.names(analysis.in.get(block)))
                    .append("  OUT=").append(CompilerTrace.names(live)).append('\n');
            }
            for (int i = instructions.size() - 1; i >= 0; i--) {
                Instr instr = instructions.get(i);
                IrValue definition = analysis.definition(instr);
                if (trace) {
                    sourceLines.addAll(CompilerTrace.lines(instr));
                    scan.append("  #").append(i + 1).append(" ").append(CompilerTrace.location(instr))
                        .append("  ").append(instr.toString().strip()).append("\n    指令后活跃=").append(CompilerTrace.names(live))
                        .append("  DEF=").append(definition == null ? "∅" : definition.GetIrName())
                        .append("  USE=").append(CompilerTrace.names(analysis.uses(instr)));
                }
                IrValue copySource = null;
                // 三十二位标量的读写是等值复制。这次可以共用位置，但以后若一方改写时另一方仍活跃，仍会产生冲突。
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
                    // 新定义会覆盖目标寄存器，所以它和指令执行后仍要保留的其他值不能共用寄存器。
                    for (IrValue other : live) if (other != copySource) connect(graph, definition, other);
                    // 逆向越过定义后，新值还没有产生。特别是调用的返回值只在返回后存在，不能算成需要保护的旧值。
                    live.remove(definition);
                }
                // 此时已去掉本条指令定义的结果，还未加入本条指令读取的实参。留下的是调用前已经存在、
                // 调用返回后仍要读取的值。
                if (IrSupport.isCall(instr)) {
                    acrossCalls.addAll(live);
                    if (trace) {
                        scan.append("  跨调用存活=").append(CompilerTrace.names(live));
                        for (IrValue value : live) CompilerTrace.variableLiveAcross(value, instr);
                    }
                }
                if (trace && copySource != null) scan.append("  等值复制，跳过与 ").append(copySource.GetIrName()).append(" 的本次连边");
                // 加回本条指令读取的值后，集合就表示执行这条指令之前必须准备好的内容。
                for (IrValue use : analysis.uses(instr)) {
                    if (candidate(use)) {
                        graph.computeIfAbsent(use, ignored -> new LinkedHashSet<>());
                        references.merge(use, 1, Integer::sum);
                        live.add(use);
                    }
                }
                if (trace) scan.append("  指令前活跃=").append(CompilerTrace.names(live)).append('\n');
            }
            // 形参在第一条指令之前就已存在。入口同时活跃的形参要两两连边，防止接收参数时互相覆盖。
            if (block == function.GetBasicBlocks().get(0)) {
                for (IrValue value : live) for (IrValue other : live) connect(graph, value, other);
            }
        }
        List<IrValue> order = new ArrayList<>(graph.keySet());
        // 先分配选择范围较窄的跨调用值。同一组中优先照顾读取次数多的值，降低频繁读写栈槽的机会。
        order.sort(Comparator.<IrValue>comparingInt(v -> acrossCalls.contains(v) ? 1 : 0).reversed()
            .thenComparing(Comparator.<IrValue>comparingInt(v -> references.getOrDefault(v, 0)).reversed())
            .thenComparing(IrValue::GetIrName));
        // 常量地址可直接用基址和位移重建。先把它们排除，给实际需要保存的值腾出寄存器。
        List<IrValue> materialized = order.stream().filter(v -> !staticAddress(v)).toList();
        Map<IrValue, String> chosen = color(materialized, graph, copies, acrossCalls, Map.of(), List.of());
        StringBuilder coloring = trace ? new StringBuilder("候选顺序为跨调用优先、引用次数降序、IR 名字升序。\n"
            + "常规临时寄存器 " + TEMPORARY + "，被调用者保存寄存器 " + SAVED
            + "。跨调用值优先使用保存寄存器，无可用颜色则留在栈上。\n") : null;
        // 贪心分配依赖处理顺序。若仍有值溢出，再让静态地址参与一次，比较哪种方案保留了原有的寄存器分配。
        if (chosen.size() < materialized.size() && materialized.size() < order.size()) {
            Map<IrValue, String> original = color(order, graph, copies, acrossCalls, Map.of(), List.of());
            original.keySet().removeIf(RegisterAllocator::staticAddress);
            if (!preservesAllocation(function, original, chosen, copies)) chosen = original;
            if (trace) coloring.append(chosen == original ? "保留含静态地址参与时的分配。\n" : "保留排除静态地址后的分配。\n");
        }
        // 没有调用和输入输出的函数还可复用参数寄存器。尝试让前四个形参留在原位，省掉函数入口的搬运。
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
            if (trace) coloring.append(chosen == proposed ? "采用叶函数方案，前四个入参可固定于 $a0～$a3。\n" : "叶函数方案未通过保留检查，使用原分配。\n");
        }
        Map<IrValue, String> beforeMerge = trace ? new LinkedHashMap<>(chosen) : null;
        if (copyAware) coalesceResults(materialized, graph, copies, acrossCalls, chosen);
        registers.putAll(chosen);
        // 只要本函数用过某个保存寄存器，就在入口备份、出口恢复一次。被调函数若也用它，
        // 会在自己的栈帧再保护一份。
        savedRegisters = SAVED.stream().filter(registers::containsValue).toList();
        if (trace) {
            IrBasicBlock example = analysis.flow.blocks.stream().filter(block -> !analysis.out.get(block).isEmpty())
                .findFirst().orElse(analysis.flow.blocks.get(0));
            String liveExample = "本函数有 " + analysis.flow.blocks.size() + " 个基本块。把各后继的入口活跃值合并，"
                + "从块尾向前每遇到定义就移除该值，再加入本条读取的值，直到各块集合稳定。"
                + "例如 " + CompilerTrace.code(example.GetIrName()) + " 的入口活跃值为 "
                + CompilerTrace.code(analysis.in.get(example).stream().map(CompilerTrace::value).toList().toString())
                + "，出口活跃值为 "
                + CompilerTrace.code(analysis.out.get(example).stream().map(CompilerTrace::value).toList().toString()) + "。";
            CompilerTrace.event("控制流与活跃变量", function.GetIrName(),
                "`LiveAnalysis` 求出块边界，`RegisterAllocator` 从末条指令向前扫描。", sourceLines,
                "OUT 为后继 IN 的并集，IN = USE ∪ (OUT − DEF)。逆扫时用定义连接冲突边，移除定义，记录跨调用值，再加入候选使用值。\n"
                    + "可按变量分析的标量槽 " + CompilerTrace.names(slots) + "\n" + scan, liveExample, Map.of());
            for (IrValue value : order) {
                String home = registers.getOrDefault(value, staticAddress(value) ? "按静态地址重算" : "栈槽");
                coloring.append(value.GetIrName()).append("  引用=").append(references.getOrDefault(value, 0))
                    .append("  跨调用=").append(acrossCalls.contains(value) ? "是" : "否")
                    .append("  冲突=").append(CompilerTrace.names(graph.get(value)))
                    .append("  复制偏好=").append(CompilerTrace.names(copies.getOrDefault(value, Set.of())));
                if (!Objects.equals(beforeMerge.get(value), registers.get(value)))
                    coloring.append("  合并前=").append(beforeMerge.get(value));
                coloring.append("  → ").append(home).append('\n');
            }
            coloring.append("本函数序言和尾声需保护 ").append(savedRegisters);
            StringJoiner protectedValues = new StringJoiner("、");
            String conflict = "";
            for (IrValue v : materialized) {
                if (acrossCalls.contains(v)) protectedValues.add(CompilerTrace.code(CompilerTrace.value(v))
                    + " 放在 " + CompilerTrace.code(registers.getOrDefault(v, "栈槽")));
                if (!conflict.isEmpty() || !registers.containsKey(v)) continue;
                for (IrValue neighbor : graph.get(v)) if (registers.containsKey(neighbor)) {
                    conflict = "例如 " + CompilerTrace.code(CompilerTrace.value(v)) + " 与 "
                        + CompilerTrace.code(CompilerTrace.value(neighbor)) + " 有冲突，分别使用 "
                        + CompilerTrace.code(registers.get(v)) + " 和 " + CompilerTrace.code(registers.get(neighbor)) + "。";
                    break;
                }
            }
            String protection = protectedValues.length() == 0 ? "没有需要跨调用保存的寄存器候选值。"
                : "调用结束后仍要使用的值中，" + protectedValues + "。";
            protection += "分配寄存器时先处理跨调用的值，排除冲突邻居已经使用的寄存器。" + conflict;
            CompilerTrace.event("寄存器分配与跨调用保护", function.GetIrName(),
                "`RegisterAllocator.color` 排除冲突邻居已占的颜色，尝试复制伙伴的颜色，最后选择空闲寄存器。", sourceLines,
                coloring.toString(), protection, Map.of());
        }
    }

    /**
     * 等全部寄存器确定后，回头处理先分配结果、后分配源值的复制。把不冲突的结果改到源寄存器，
     * 现有的同寄存器复制保持不动。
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
                // 合并也要遵守跨调用保护。即使复制源在临时寄存器，跨调用的结果也不能跟过去。
                if (acrossCalls.contains(value) && !SAVED.contains(color)) continue;
                if (graph.get(value).stream().anyMatch(v -> color.equals(chosen.get(v)))) continue;
                chosen.put(value, color);
                break;
            }
        }
    }

    /**
     * 用贪心着色给值分配物理寄存器。先收集冲突邻居已经占用的寄存器，再按当前值的活跃范围筛选候选。
     * 优先尝试复制双方已经使用的位置。若所有候选都已被占用，分配表中就不登记这个值，后端改用栈槽。
     */
    private static Map<IrValue, String> color(List<IrValue> order, Map<IrValue, Set<IrValue>> graph,
            Map<IrValue, Set<IrValue>> copies, Set<IrValue> acrossCalls,
            Map<IrValue, String> fixed, List<String> extraColors) {
        // 先复制已经确定的分配。后续处理其他值时，冲突邻居中这些固定的位置同样视为已占用。
        Map<IrValue, String> allocation = new LinkedHashMap<>(fixed);
        for (IrValue value : order) {
            if (allocation.containsKey(value)) continue;
            Set<String> occupied = new HashSet<>();
            for (IrValue neighbor : graph.get(value)) occupied.add(allocation.get(neighbor));
            List<String> colors = new ArrayList<>();
            // 跨调用仍然活跃的值排除临时寄存器，避免被调函数覆盖。额外的参数寄存器只在没有调用的方案中提供。
            if (!acrossCalls.contains(value)) colors.addAll(TEMPORARY);
            colors.addAll(extraColors);
            colors.addAll(SAVED);
            List<String> preferred = new ArrayList<>();
            // 复制伙伴的位置必须属于当前候选集合。优先级只改变尝试顺序，不能放宽跨调用保护和冲突条件。
            for (IrValue copy : copies.getOrDefault(value, Set.of())) {
                String color = allocation.get(copy);
                if (color != null && colors.contains(color) && !preferred.contains(color)) preferred.add(color);
            }
            colors.removeAll(preferred);
            colors.addAll(0, preferred);
            // 找到第一个空闲位置就停止。所有候选都冲突时，分配表里没有这一项，后端改从栈槽读写这个值。
            for (String color : colors) {
                if (!occupied.contains(color)) { allocation.put(value, color); break; }
            }
        }
        return allocation;
    }

    /**
     * 比较两份分配方案，先确认原有寄存器中的值仍然有位置，再核对传入参数有无增加额外加载、
     * 保存区是否扩大、原本合并的复制是否被拆开。
     * 任何一项退化都放弃替代方案，避免局部少用一个寄存器却在其他位置增加读写或搬运。
     */
    private static boolean preservesAllocation(IrFunction function, Map<IrValue, String> old,
            Map<IrValue, String> proposed, Map<IrValue, Set<IrValue>> copies) {
        if (!proposed.keySet().containsAll(old.keySet())) return false;
        // 栈上传入的形参可以等到首次使用时再取值。替代方案若为它新分配寄存器，
        // 可能在从不使用它的路径上也增加一次入口加载。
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
     * 沿常量下标回溯到局部对象、全局对象或字符串时，可以直接重算地址。数组形参的基址由调用者传入，
     * 即使下标是常量也得先取得该基址。
     */
    private static boolean staticAddress(IrValue value) {
        if (!(value instanceof GepInstr)) return false;
        while (value instanceof GepInstr gep && IrSupport.isNumber(gep.GetUseValueList().get(1))) {
            value = gep.GetUseValueList().get(0);
        }
        return value instanceof AllocateInstr || value instanceof IrGlobalValue || value instanceof IrConstantString;
    }

    /** 把形参、产生结果的指令和可独立跟踪的标量槽作为候选。普通局部数组的整片存储仍放在栈里。 */
    private boolean candidate(IrValue value) {
        return value instanceof IrParameter || (value instanceof Instr &&
            (!(value instanceof AllocateInstr) || slots.contains(value)));
    }

    /** 在复制双方的集合中互相登记。先分配的任意一方都能给另一方提供首选寄存器，冲突关系仍然优先。 */
    private static void preferCopy(Map<IrValue, Set<IrValue>> copies, IrValue a, IrValue b) {
        copies.computeIfAbsent(a, ignored -> new LinkedHashSet<>()).add(b);
        copies.computeIfAbsent(b, ignored -> new LinkedHashSet<>()).add(a);
    }

    /** 排除同一值和不参与分配的对象，再把两端分别加入对方的邻居集合，保证无论谁先分配都能看到冲突。 */
    private void connect(Map<IrValue, Set<IrValue>> graph, IrValue left, IrValue right) {
        if (left == right || !candidate(left) || !candidate(right)) return;
        graph.computeIfAbsent(left, ignored -> new LinkedHashSet<>()).add(right);
        graph.computeIfAbsent(right, ignored -> new LinkedHashSet<>()).add(left);
    }
}
