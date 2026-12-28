package optimize;

import midend.llvm.constant.IrConstantString;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import utils.CompilerTrace;
import utils.RegisterReport;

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
     * 为传入函数建立中间值和物理寄存器之间的对应关系，同时确定哪些保存寄存器的原值需要在入口备份。
     * 入口未收到分支合并信息时使用空集合，仍按函数的全部读写分析活跃范围。
     * 分配只决定位置，真正的保存和恢复由函数入口与出口生成。
     */
    public RegisterAllocator(IrFunction function) {
        this(function, Set.of());
    }

    /**
     * 依据一个函数中各个值的生存范围分配寄存器，
     * 目标是让同时需要的值相互独立，让使用时间错开的值复用有限的寄存器。
     * 第一个参数是函数，第二个集合说明哪些比较将并入分支。
     * 冲突分析仍依据原指令的读写顺序，原比较的输入仍参与活跃分析。
     * 从基本块出口向前推，定义新值时仍要保留的其他值与它冲突。
     * 遇到调用时，先排除调用刚产生的结果，再记录必须跨调用保留的旧值。
     * 只为这次调用提供实参的值，用完就可以释放。返回后仍要读的旧值要放到保存寄存器或栈中，以免被调函数覆盖。
     * 因此，调用点附近可能看不到成组保存临时寄存器的指令。
     * 保护工作由跨调用值的位置选择和被调函数的入口、出口共同完成。
     * 没有调用和输入输出的函数还可以尝试沿用参数寄存器。
     * 最终分配表供后端取数和写回，实际使用的保存寄存器决定栈帧的备份范围。
     */
    public RegisterAllocator(IrFunction function, Set<CompareInstr> fused) {
        // 先求整张控制流图的活跃集合。块尾可能没有读取某个值，但后继块仍会用到它，因此不能只在当前块里数引用。
        LiveAnalysis analysis = new LiveAnalysis(function);
        boolean trace = CompilerTrace.active();
        StringBuilder scan = trace ? new StringBuilder() : null;
        Set<Integer> sourceLines = trace ? new TreeSet<>() : null;
        // 同一块里每条指令执行前后，要保留的值都可能不同。跨调用的值也要按具体调用位置分别记下来。
        Map<Instr, String> liveSteps = trace ? new LinkedHashMap<>() : null;
        Map<Instr, List<IrValue>> protectedAt = trace ? new LinkedHashMap<>() : null;
        // 独立标量槽在这里只代表槽内当前保存的值。其他内存对象保留地址和内容的区别，不能混成同一个分配对象。
        slots = analysis.slots;
        if (trace) for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) if (instr instanceof LoadInstr load) CompilerTrace.variableRead(load);
        }
        // 图里每个点是一个候选值，邻居表示不能共用寄存器的其他值。引用计数决定先分给谁，复制表决定先试哪个位置。
        Map<IrValue, Set<IrValue>> graph = new LinkedHashMap<>();
        Map<IrValue, Integer> references = new HashMap<>();
        Map<IrValue, Set<IrValue>> copies = new HashMap<>();
        // 同一个值只要在任意一个调用点前后都要保留，分配它的时候就必须满足跨调用的要求。
        Set<IrValue> acrossCalls = new HashSet<>();
        boolean copyAware = !System.getProperty("compiler.copyAware","on").equalsIgnoreCase("off");
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            // 走出当前块以后，后继块可能还要读这里算出的值。所以从块的出口集合开始倒推，不能每个块都从空集合开始。
            Set<IrValue> live = new LinkedHashSet<>(analysis.out.get(block));
            List<Instr> instructions = block.GetInstrList();
            if (trace) {
                scan.append("\n块 ").append(block.GetIrName())
                    .append("  前驱=").append(CompilerTrace.names(analysis.flow.predecessors.get(block)))
                    .append("  后继=").append(CompilerTrace.names(analysis.flow.successors.get(block)))
                    .append("\n  IN=").append(CompilerTrace.names(analysis.in.get(block)))
                    .append("  OUT=").append(CompilerTrace.names(live)).append('\n');
            }
            // 从最后一条往前看。每轮开始时集合表示当前指令执行后的需求，处理结束时才变成执行之前的需求。
            for (int i = instructions.size() - 1; i >= 0; i--) {
                Instr instr = instructions.get(i);
                // 先认出本条会改写哪个值。普通计算定义自己的结果，直接给局部标量赋值则重新定义目标槽。
                IrValue definition = analysis.definition(instr);
                String after = trace ? describe(live) : null;
                if (trace) {
                    sourceLines.addAll(CompilerTrace.lines(instr));
                    scan.append("  #").append(i + 1).append(" ").append(CompilerTrace.location(instr))
                        .append("  ").append(instr.toString().strip()).append("\n    指令后活跃=").append(CompilerTrace.names(live))
                        .append("  DEF=").append(definition == null ? "∅" : definition.GetIrName())
                        .append("  USE=").append(CompilerTrace.names(analysis.uses(instr)));
                }
                // 每条指令重新确定复制源。只在这一次写入确实不改变位模式时，才允许略过源和目标之间的本次连边。
                IrValue copySource = null;
                // 这次读写只是原样复制一个三十二位整数，源和结果在这一刻内容相同，可以暂时共用位置。
                // 以后若改写其中一个时另一个还要用，仍会在那次改写处发现冲突。
                if (copyAware && instr instanceof LoadInstr && instr.GetIrType().IsInt32Type() &&
                    slots.contains(instr.GetUseValueList().get(0))) copySource = instr.GetUseValueList().get(0);
                // 写入还要看目标槽的类型。若宽值写进窄槽会丢掉高位，源和写完的结果就不一定相等。
                if (copyAware && instr instanceof StoreInstr && slots.contains(definition) &&
                    instr.GetUseValueList().get(0).GetIrType().IsInt32Type() &&
                    ((AllocateInstr)definition).GetTargetType().IsInt32Type()) copySource = instr.GetUseValueList().get(0);
                // 即使不能直接跳过冲突检查，仍可登记复制偏好。以后双方没有冲突时，争取把读取结果或写入数据留在原寄存器里。
                if (instr instanceof midend.llvm.instr.LoadInstr && slots.contains(instr.GetUseValueList().get(0))) {
                    preferCopy(copies, instr, instr.GetUseValueList().get(0));
                } else if (instr instanceof midend.llvm.instr.StoreInstr && slots.contains(definition)) {
                    preferCopy(copies, definition, instr.GetUseValueList().get(0));
                }
                if (candidate(definition)) {
                    // 新值即使没有冲突邻居，也要先在图里建一个点，后面才会进入分配顺序。
                    graph.computeIfAbsent(definition, ignored -> new LinkedHashSet<>());
                    // 写入新结果会覆盖寄存器的旧内容。凡是写完还要用的其他值，都要和新结果连边，本次等值复制的源除外。
                    for (IrValue other : live) if (other != copySource) connect(graph, definition, other);
                    // 继续往前推时，这条指令的结果还没产生，先把它移出去。对调用来说，刚返回的值就不会被当成调用前的旧值。
                    live.remove(definition);
                }
                // 现在已经去掉返回值，还没加进本次传入的实参。此时留下的值在调用前就存在，调用结束后还要用。
                // 如果先把实参加进来，那些只用来传参、返回后再也不用的值也会被误判成需要保护。
                if (IrSupport.isCall(instr)) {
                    // 取的是删掉返回值、还没补实参时的集合。把这些值并入全函数的跨调用集合，同一值经过多次调用也只记一次。
                    acrossCalls.addAll(live);
                    if (trace) {
                        scan.append("  跨调用存活=").append(CompilerTrace.names(live));
                        // 这里复制当时的集合。后面还会往活跃集合里加实参，直接保留原集合会把这个时刻的判断改掉。
                        protectedAt.put(instr, List.copyOf(live));
                        for (IrValue value : live) CompilerTrace.variableLiveAcross(value, instr);
                    }
                }
                if (trace && copySource != null) scan.append("  等值复制，跳过与 ").append(copySource.GetIrName()).append(" 的本次连边");
                // 再把这条指令要读的值加进来，就得到了执行它之前必须准备好的值。每读到一个候选值，也给它多记一次引用。
                for (IrValue use : analysis.uses(instr)) {
                    if (candidate(use)) {
                        // 形参可能只有读取、没有普通定义指令，第一次看到它时也要在图里建点。
                        graph.computeIfAbsent(use, ignored -> new LinkedHashSet<>());
                        // 每条指令的输入已经去重，这里统计有多少条指令读取该值，再要求前一条指令为它保留内容。
                        references.merge(use, 1, Integer::sum);
                        live.add(use);
                    }
                }
                if (trace) {
                    // 把刚求出的指令前集合和先前的指令后集合配在一起，能看出是哪次定义移除了旧需求、哪次读取增加了需求。
                    scan.append("  指令前活跃=").append(CompilerTrace.names(live)).append('\n');
                    Set<IrValue> uses = analysis.uses(instr);
                    String action = definition == null && uses.isEmpty()
                        ? "没有需要跟踪的读入值或新定义，活跃集合保持为 " + after + "。"
                        : "读入 " + describe(uses) + (definition == null ? "，没有新定义" : "，定义 " + describe(definition))
                            + "。从指令后的 " + after + " 逆推，指令前活跃 " + describe(live) + "。";
                    liveSteps.put(instr, CompilerTrace.code(block.GetIrName() + " #" + (i + 1))
                        + " " + CompilerTrace.code(instr.getClass().getSimpleName()) + "　" + action);
                }
            }
            // 形参在进入函数时就已经有值，函数体里找不到对应的定义指令。在入口给同时活跃的值两两连边，避免接收后一个参数时覆盖前一个。
            if (block == function.GetBasicBlocks().get(0)) {
                for (IrValue value : live) for (IrValue other : live) connect(graph, value, other);
            }
        }
        // 收集图里全部候选值再排序。冲突图只说明谁不能共用位置，实际先给谁分还要看下面的顺序。
        List<IrValue> order = new ArrayList<>(graph.keySet());
        // 跨调用的值只能用保存寄存器，选择少，所以先分。组内优先处理引用次数多的值，减少反复写栈和读栈。
        // 引用次数也相同时再按名字排序，保证遍历顺序变化不会影响同一组值的先后次序。
        order.sort(Comparator.<IrValue>comparingInt(v -> acrossCalls.contains(v) ? 1 : 0).reversed()
            .thenComparing(Comparator.<IrValue>comparingInt(v -> references.getOrDefault(v, 0)).reversed())
            .thenComparing(IrValue::GetIrName));
        // 基址和偏移都已确定的地址，用到时可以重新算。第一遍先不为它们占用寄存器。
        List<IrValue> materialized = order.stream().filter(v -> !staticAddress(v)).toList();
        // 第一次尝试只使用普通临时寄存器和保存寄存器，没有提前固定的形参位置，也不借用参数寄存器。
        Map<IrValue, String> chosen = color(materialized, graph, copies, acrossCalls, Map.of(), List.of());
        StringBuilder coloring = trace ? new StringBuilder("候选顺序为跨调用优先、引用次数降序、IR 名字升序。\n"
            + "常规临时寄存器 " + TEMPORARY + "，被调用者保存寄存器 " + SAVED
            + "。跨调用值优先使用保存寄存器，无可用颜色则留在栈上。\n") : null;
        // 分配顺序会影响谁先拿到寄存器。如果还有值没分到，就让固定地址也参与一次，再去掉这些地址，比较其他值的分配结果。
        if (chosen.size() < materialized.size() && materialized.size() < order.size()) {
            // 用包含固定地址的旧顺序再分一次。比较时去掉可以直接重算的地址，只核对真正要保留的那些值。
            Map<IrValue, String> original = color(order, graph, copies, acrossCalls, Map.of(), List.of());
            original.keySet().removeIf(RegisterAllocator::staticAddress);
            // 如果排除固定地址反而让原先有位置的值需要写栈或增加额外搬运，就沿用这次对照分配。
            if (!preservesAllocation(function, original, chosen, copies)) chosen = original;
            if (trace) coloring.append(chosen == original ? "保留含静态地址参与时的分配。\n" : "保留排除静态地址后的分配。\n");
        }
        // 函数里没有调用和输入输出时，参数寄存器不会被下一次传参占用。试着把前四个形参留在原位，连入口的搬运也能省下。
        boolean leafArguments = !System.getProperty("compiler.leafArguments", "on").equalsIgnoreCase("off") &&
            function.GetBasicBlocks().stream().flatMap(b -> b.GetInstrList().stream()).noneMatch(IrSupport::isCall);
        if (leafArguments) {
            // 参数寄存器这里有两个用途。先固定实际用到的前四个形参，其余值在不冲突时也可以复用空闲位置。
            Map<IrValue, String> incoming = new LinkedHashMap<>();
            for (int i = 0; i < Math.min(4, function.GetParameterList().size()); i++) {
                IrValue parameter = function.GetParameterList().get(i);
                if (graph.containsKey(parameter)) incoming.put(parameter, ARGUMENTS.get(i));
            }
            // 带着固定位置重新分配，比较新旧两套结果。固定形参虽然省了入口搬运，也可能挤掉其他值，所以要检查整体代价。
            Map<IrValue, String> proposed = color(materialized, graph, copies, acrossCalls, incoming, ARGUMENTS);
            if (preservesAllocation(function, chosen, proposed, copies)) chosen = proposed;
            if (trace) coloring.append(chosen == proposed ? "采用叶函数方案，前四个入参可固定于 $a0～$a3。\n" : "叶函数方案未通过保留检查，使用原分配。\n");
        }
        // 保存合并前的位置，再让复制结果向已有的源寄存器靠拢。最后写进分配表的是合并完成的位置。
        Map<IrValue, String> beforeMerge = trace ? new LinkedHashMap<>(chosen) : null;
        if (copyAware) coalesceResults(materialized, graph, copies, acrossCalls, chosen);
        registers.putAll(chosen);
        // 只列出这次真正用过的保存寄存器。函数入口把它们原来的内容存到本层栈帧，返回前再恢复，上一层的值就不会丢。
        savedRegisters = SAVED.stream().filter(registers::containsValue).toList();
        if (trace) {
            // 在追加逐点日志之前保存本轮实际选择的方案，静态地址沿用分配器本身的判定。
            Set<IrValue> fixedAddresses = new HashSet<>(order);
            fixedAddresses.removeAll(materialized);
            CompilerTrace.registerGraph(function, new RegisterReport(order, graph, references, acrossCalls,
                beforeMerge, registers, fused, fixedAddresses, coloring.toString()));
            // 优先挑一个出口仍有活跃值的块，便于同时看出本块的读取需求和后继带来的需求。没有这样的块就取入口。
            IrBasicBlock example = analysis.flow.blocks.stream().filter(block -> !analysis.out.get(block).isEmpty())
                .findFirst().orElse(analysis.flow.blocks.get(0));
            String liveExample = "本函数有 " + analysis.flow.blocks.size() + " 个基本块。把各后继的入口活跃值合并，"
                + "从块尾向前每遇到定义就移除该值，再加入本条读取的值，直到各块集合稳定。"
                + "例如 " + CompilerTrace.code(example.GetIrName()) + " 的入口活跃值为 "
                + CompilerTrace.code(analysis.in.get(example).stream().map(CompilerTrace::value).toList().toString())
                + "，出口活跃值为 "
                + CompilerTrace.code(analysis.out.get(example).stream().map(CompilerTrace::value).toList().toString()) + "。";
            var liveEvent = CompilerTrace.event("控制流与活跃变量", function.GetIrName(),
                "`LiveAnalysis` 求出块边界，`RegisterAllocator` 从末条指令向前扫描。", sourceLines,
                "OUT 为后继 IN 的并集，IN = USE ∪ (OUT − DEF)。逆扫时用定义连接冲突边，移除定义，记录跨调用值，再加入候选使用值。\n"
                    + "可按变量分析的标量槽 " + CompilerTrace.names(slots) + "\n" + scan, liveExample, Map.of());
            // 把每条指令倒推时得到的变化放回对应的源码位置。后面看到同一行的多条运算也能分别区分。
            liveSteps.forEach((instr, text) -> liveEvent.step("LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法",
                CompilerTrace.lines(instr), text));
            for (IrValue value : order) {
                // 先查真实分配位置。没登记寄存器还要分清这个值是可以重新计算的地址，还是必须保存到栈里的结果。
                String home = registers.getOrDefault(value, staticAddress(value) ? "按静态地址重算" : "栈槽");
                coloring.append(value.GetIrName()).append("  引用=").append(references.getOrDefault(value, 0))
                    .append("  跨调用=").append(acrossCalls.contains(value) ? "是" : "否")
                    .append("  冲突=").append(CompilerTrace.names(graph.get(value)))
                    .append("  复制偏好=").append(CompilerTrace.names(copies.getOrDefault(value, Set.of())));
                // 比较合并前后的位置，只有确实换过寄存器的值才需要同时记下原位置。
                if (!Objects.equals(beforeMerge.get(value), registers.get(value)))
                    coloring.append("  合并前=").append(beforeMerge.get(value));
                coloring.append("  → ").append(home).append('\n');
            }
            coloring.append("本函数序言和尾声需保护 ").append(savedRegisters);
            StringJoiner protectedValues = new StringJoiner("、");
            String conflict = "";
            // 从需要保存的值中找出跨调用的部分，同时找一对已经分配位置的相邻点，说明为什么它们不能共用寄存器。
            for (IrValue v : materialized) {
                if (acrossCalls.contains(v)) protectedValues.add(CompilerTrace.code(CompilerTrace.value(v))
                    + " 放在 " + CompilerTrace.code(registers.getOrDefault(v, "栈槽")));
                if (!conflict.isEmpty() || !registers.containsKey(v) || fused.contains(v)) continue;
                for (IrValue neighbor : graph.get(v)) if (registers.containsKey(neighbor) && !fused.contains(neighbor)) {
                    conflict = "例如 " + CompilerTrace.code(CompilerTrace.value(v)) + " 与 "
                        + CompilerTrace.code(CompilerTrace.value(neighbor)) + " 有冲突，分别使用 "
                        + CompilerTrace.code(registers.get(v)) + " 和 " + CompilerTrace.code(registers.get(neighbor)) + "。";
                    break;
                }
            }
            String protection = protectedValues.length() == 0 ? "没有需要跨调用保存的寄存器候选值。"
                : "本函数需要保留以下跨调用活跃值。" + protectedValues + "。";
            protection += "分配器优先处理跨调用的值。为一个值选择寄存器时，先排除与它冲突的值已经占用的寄存器。" + conflict;
            var allocationEvent = CompilerTrace.event("寄存器分配与跨调用保护", function.GetIrName(),
                "`RegisterAllocator.color` 排除冲突邻居已占的颜色，尝试复制伙伴的颜色，最后选择空闲寄存器。", sourceLines,
                coloring.toString(), protection, Map.of());
            // 临时值从产生它的指令开始存在，形参从函数入口就已经存在。
            for (IrValue v : order) {
                Set<Integer> refs = CompilerTrace.lines(v instanceof IrParameter ? function : v);
                // 能重算的固定地址不需要常驻寄存器，后面的栈槽判断对它不适用。
                if (staticAddress(v)) {
                    allocationEvent.step("RegisterAllocator.staticAddress", refs, describe(v)
                        + " 可用固定基址和常量位移重算，不单独占用寄存器。");
                    continue;
                }
                // 对照分配前后的寄存器名和使用次数，区分原来就选中这个位置和后来为省掉复制而改到这里的情况。
                String home = registers.getOrDefault(v, "栈槽");
                String initial = beforeMerge.getOrDefault(v, "栈槽");
                int count = references.getOrDefault(v, 0);
                String stats = describe(v) + (count == 0 ? " 的值未被后续指令读取。"
                    : " 在本函数中被 " + count + " 条指令读取。") + conflicts(graph.get(v));
                // 比较并入紧随的跳转后，即使分析表里有它的位置，生成分支时也直接读取原比较的两个输入。
                if (fused.contains(v)) {
                    allocationEvent.step("RegisterAllocator.color", refs, stats + "分配表中"
                        + (initial.equals("栈槽") ? "没有为它选定寄存器" : "为它预选了 " + CompilerTrace.code(initial))
                        + "，但后端会把比较并入分支，不为比较结果单独写入寄存器。");
                    continue;
                }
                allocationEvent.step("RegisterAllocator.color", refs, stats
                    + (acrossCalls.contains(v) ? "该值在调用返回后仍需使用，只能选用保存寄存器。" : "")
                    + (initial.equals("栈槽") ? "没有可用的寄存器，改用栈槽。" : "分配到 " + CompilerTrace.code(initial) + "。"));
                if (!home.equals(initial)) allocationEvent.step("RegisterAllocator.coalesceResults", refs,
                    "把 " + describe(v) + " 从 " + CompilerTrace.code(initial) + " 调整到复制伙伴使用的 "
                        + CompilerTrace.code(home) + "，避免额外搬运。");
            }
            // 按每次调用分别查当时仍然活跃的值。排除能重算的地址后，到最终分配表里确认其余值靠哪个位置保留。
            protectedAt.forEach((call, values) -> {
                StringJoiner homes = new StringJoiner("、");
                for (IrValue v : values) if (!staticAddress(v))
                    homes.add(describe(v) + " 用 " + CompilerTrace.code(registers.getOrDefault(v, "栈槽")));
                String name = call instanceof CallInstr c ? CompilerTrace.value(c.GetTargetFunction())
                    : call.getClass().getSimpleName();
                String args = String.join(", ", (call instanceof CallInstr c ? c.GetParamList() : call.GetUseValueList())
                    .stream().map(CompilerTrace::value).toList());
                allocationEvent.step("RegisterAllocator 构造方法", CompilerTrace.lines(call),
                    "在 " + CompilerTrace.code(name + "(" + args + ")") + " 处，"
                        + (homes.length() == 0 ? "没有需要跨调用保存的寄存器值。" : "下列值在返回后仍需使用。" + homes + "。"));
            });
        }
    }

    /**
     * 参数是一个中间值。先取方便辨认的源码名字，取址结果再加地址标志。
     * 源码名和中间名不同时同时保留两者，区分同一变量产生的不同版本，返回组合后的名称。
     */
    private static String describe(IrValue value) {
        String name = CompilerTrace.value(value);
        if (value instanceof GepInstr) name = "&" + name;
        return CompilerTrace.code(name.equals(value.GetIrName()) ? name : name + " (" + value.GetIrName() + ")");
    }

    /**
     * 参数是冲突图里与当前值直接相连的邻居集合。空集合说明没有直接冲突，数量较少时逐个列出，超过四个则返回总数和前三个名字。
     * 这里只缩短显示内容，分配时仍检查完整集合。
     */
    private static String conflicts(Set<IrValue> neighbors) {
        if (neighbors.isEmpty()) return "冲突图中没有与它相连的值。";
        if (neighbors.size() <= 4) return "与 " + describe(neighbors) + " 冲突。";
        return "与 " + neighbors.size() + " 个值冲突，包括 " + describe(neighbors.stream().limit(3).toList())
            + " 等，完整列表见本条编号。";
    }

    /** 参数是一组中间值。空集合用空集符号表示，否则沿用单个值的命名方式逐项转换，按原遍历顺序拼接返回。 */
    private static String describe(Collection<IrValue> values) {
        return values.isEmpty() ? "∅" : String.join("、", values.stream().map(RegisterAllocator::describe).toList());
    }

    /**
     * 在首次分配完成后重新检查复制双方的位置，尽量让读出的值、写回的值或类型转换结果直接沿用已有寄存器。
     * 参数依次提供处理顺序、冲突关系、复制关系、跨调用值和要调整的分配表。
     * 第一次处理结果时，源值的位置可能尚未确定。
     * 只有新位置不与仍需保留的值冲突，并且满足跨调用保护要求，才允许改分配。形参寄存器也不会在此处被随意借用。
     * 位置相同可以省去纯搬运，缩窄类型时仍须按规定保留有效位。修改的是存放位置，数值转换本身的语义仍要保留。
     */
    private static void coalesceResults(List<IrValue> order, Map<IrValue, Set<IrValue>> graph,
            Map<IrValue, Set<IrValue>> copies, Set<IrValue> acrossCalls, Map<IrValue, String> chosen) {
        for (IrValue value : order) {
            // 扩展和截断也可能在原位置完成。把结果和原操作数配对，具体能不能共用仍由下面的冲突检查决定。
            if (value instanceof ExtendInstr || value instanceof TruncInstr) {
                preferCopy(copies, value, ((Instr) value).GetUseValueList().get(0));
            }
        }
        for (IrValue value : order) {
            // 只移动普通指令的计算结果，形参和局部空间分配对象沿用原来的位置。
            if (!(value instanceof Instr) || value instanceof AllocateInstr) continue;
            String current = chosen.get(value);
            Set<IrValue> partners = copies.get(value);
            // 未分到寄存器、没有复制对象，或已经和某一端共用寄存器时都跳过，避免拆散已经合并好的复制。
            if (current == null || partners == null || partners.stream().anyMatch(v -> current.equals(chosen.get(v)))) continue;
            for (IrValue partner : partners) {
                String color = chosen.get(partner);
                // 没有寄存器的伙伴无法提供位置。这里也不再把结果移到为传参单独安排的参数寄存器。
                if (color == null || ARGUMENTS.contains(color)) continue;
                // 复制源用完就可以丢，结果却可能要留到下次调用返回。遇到这种情况，结果不能跟着源搬到临时寄存器里。
                if (acrossCalls.contains(value) && !SAVED.contains(color)) continue;
                // 还要看所有冲突邻居。只要其中一个占了这个位置，改过去就可能把它的值盖掉。
                if (graph.get(value).stream().anyMatch(v -> color.equals(chosen.get(v)))) continue;
                // 所有检查通过才更新结果的位置。后面处理其他结果时，看到的冲突占用也随之更新。
                chosen.put(value, color);
                break;
            }
        }
    }

    /**
     * 用贪心图着色确定每个中间值存在哪个寄存器。一个值对应一个点，一个物理寄存器对应一种颜色，相邻点不得同色。
     * 前四个参数给出候选顺序、冲突图、复制偏好和跨调用集合，后两个参数给出已固定的位置与额外可选寄存器。
     * 先处理跨调用的值，再优先考虑引用次数多的值。
     * 普通值可用临时寄存器，跨调用值要避开可能被下一次调用改写的位置。
     * 复制双方的位置会优先尝试，最终仍以冲突关系为准。
     * 找不到可用颜色时，当前值不进入返回表，由栈帧提供保存位置。
     * 因此寄存器不足时会多出写栈和读回指令，已经分到寄存器的其他值无需为此重新分配。
     */
    private static Map<IrValue, String> color(List<IrValue> order, Map<IrValue, Set<IrValue>> graph,
            Map<IrValue, Set<IrValue>> copies, Set<IrValue> acrossCalls,
            Map<IrValue, String> fixed, List<String> extraColors) {
        // 先填入已经固定的位置。以后处理相邻的值时，这些寄存器从一开始就算作已被占用。
        Map<IrValue, String> allocation = new LinkedHashMap<>(fixed);
        for (IrValue value : order) {
            // 已固定的形参留在原处。处理下一个值时，只有它真正冲突的邻居才会限制它，其他值仍可共用同一个寄存器。
            if (allocation.containsKey(value)) continue;
            Set<String> occupied = new HashSet<>();
            // 查邻居已经分到了什么位置。还没分配的邻居没有占用任何物理寄存器，等处理它时再反过来避开当前值。
            for (IrValue neighbor : graph.get(value)) occupied.add(allocation.get(neighbor));
            List<String> colors = new ArrayList<>();
            // 调用可能改写临时寄存器，跨调用的值只能从保存寄存器里挑。额外的参数寄存器只在没有调用时才会加入。
            if (!acrossCalls.contains(value)) colors.addAll(TEMPORARY);
            // 先放可用的临时和额外参数寄存器，再放保存寄存器，这样短期使用的值通常不用增加函数入口的备份。
            colors.addAll(extraColors);
            colors.addAll(SAVED);
            List<String> preferred = new ArrayList<>();
            // 如果复制的另一端已经有寄存器，就把它提前到候选列表前面。这个位置仍要符合当前值的保护要求，也不能与邻居冲突。
            for (IrValue copy : copies.getOrDefault(value, Set.of())) {
                String color = allocation.get(copy);
                if (color != null && colors.contains(color) && !preferred.contains(color)) preferred.add(color);
            }
            // 先移除再插到列表开头，避免同一个寄存器试两遍。最终仍然要排除邻居已经占用的位置。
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
     * 比较同一函数的两份分配方案，防止为了多利用几个寄存器，反而增加函数入口、出口和计算过程中的访存或搬运。
     * 参数依次给出函数、原分配、备选分配和复制关系。
     * 备选方案要保住已有的寄存器值，也不能增加实际使用的保存寄存器数量。
     * 栈上传入的形参如果改放寄存器，入口就要提前加载。原先共用位置的复制或类型转换若被拆开，也会多出搬运。
     * 返回真表示通过了这些额外开销的检查，外层才采用备选方案。这里比较的是已知开销，没有穷举所有可能的分配。
     */
    private static boolean preservesAllocation(IrFunction function, Map<IrValue, String> old,
            Map<IrValue, String> proposed, Map<IrValue, Set<IrValue>> copies) {
        // 先比较分到位置的值有哪些，不能只比较数量。即使总数相同，也可能把原本常用的值挤到栈里。
        if (!proposed.keySet().containsAll(old.keySet())) return false;
        // 第五个及以后的参数本来就在栈上，可以等用到时再读。给它新分一个寄存器，反而可能让根本用不到它的路径也在入口多读一次。
        for (int i = 4; i < function.GetParameterList().size(); i++) {
            IrValue parameter = function.GetParameterList().get(i);
            if (!old.containsKey(parameter) && proposed.containsKey(parameter)) return false;
        }
        // 数的是实际用到的不同保存寄存器。每多用一个，入口就多一次备份，出口也要多一次恢复。
        if (SAVED.stream().filter(proposed::containsValue).count() > SAVED.stream().filter(old::containsValue).count()) return false;
        for (var entry : copies.entrySet()) for (IrValue other : entry.getValue()) {
            String before = old.get(entry.getKey());
            // 如果复制两端在旧表中已有相同位置，新表里也要保持同一位置，否则会多出一次数据搬运。
            if (before != null && before.equals(old.get(other)) &&
                !Objects.equals(proposed.get(entry.getKey()), proposed.get(other))) return false;
        }
        for (IrBasicBlock block : function.GetBasicBlocks()) for (Instr instr : block.GetInstrList()) {
            // 位宽转换也可能原地完成。单独核对源和结果，防止换方案后为本来可以原地做的操作引入复制。
            if (instr.GetInstrType() != InstrType.EXTEND && instr.GetInstrType() != InstrType.TRUNC) continue;
            String before = old.get(instr);
            IrValue source = instr.GetUseValueList().get(0);
            if (before != null && before.equals(old.get(source)) && !Objects.equals(proposed.get(instr), proposed.get(source))) return false;
        }
        return true;
    }

    /**
     * 判断传入的取址结果是否能在使用时从固定起点重新算出。若可以，没必要让这个指针长期占着寄存器或溢出槽。
     * 沿常量下标回溯到局部对象、全局对象或字符串，所有位移都能在编译时合并，后端常能直接把偏移写进访存指令。
     * 遇到动态下标或数组形参时，实际地址还有运行时才能确定的部分，需要为相应计算保留位置。
     */
    private static boolean staticAddress(IrValue value) {
        if (!(value instanceof GepInstr)) return false;
        while (value instanceof GepInstr gep && IrSupport.isNumber(gep.GetUseValueList().get(1))) {
            value = gep.GetUseValueList().get(0);
        }
        return value instanceof AllocateInstr || value instanceof IrGlobalValue || value instanceof IrConstantString;
    }

    /**
     * 判断传入的中间值是否需要作为独立的分配对象参与冲突分析。形参和一般计算结果要在使用点之间保留。
     * 普通局部标量的内容可以用寄存器维护，前提是它的地址只用于直接读写。
     * 数组本身仍需要连续存储，不能用单个寄存器代替。
     * 这样区分存储对象和它的内容，可以同时保留合法的内存布局和消除简单变量的多余访存。
     */
    private boolean candidate(IrValue value) {
        return value instanceof IrParameter || (value instanceof Instr &&
            (!(value instanceof AllocateInstr) || slots.contains(value)));
    }

    /**
     * 在第一个参数给出的表中记录后两个值之间的复制偏好，让先分到寄存器的一方为另一方提供优先位置。
     * 读出局部变量和把结果写回变量都可能只是传送同一份数据。双方同址时这些整字搬运可直接省去。
     * 偏好只决定尝试顺序，若别处还需要同时保留两个不同值，冲突关系仍会阻止它们共用寄存器。
     */
    private static void preferCopy(Map<IrValue, Set<IrValue>> copies, IrValue a, IrValue b) {
        copies.computeIfAbsent(a, ignored -> new LinkedHashSet<>()).add(b);
        copies.computeIfAbsent(b, ignored -> new LinkedHashSet<>()).add(a);
    }

    /**
     * 向传入的冲突图加入一对不可共用寄存器的值。后两个参数表示在某个位置必须同时保留的两份内容。
     * 如果让它们占用同一位置，新定义就可能覆盖尚未读完的旧值。
     * 双向登记让后处理的任一端都能避开另一端选中的寄存器。
     */
    private void connect(Map<IrValue, Set<IrValue>> graph, IrValue left, IrValue right) {
        if (left == right || !candidate(left) || !candidate(right)) return;
        graph.computeIfAbsent(left, ignored -> new LinkedHashSet<>()).add(right);
        graph.computeIfAbsent(right, ignored -> new LinkedHashSet<>()).add(left);
    }
}
