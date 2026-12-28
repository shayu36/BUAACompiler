package utils;

import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import java.util.regex.*;
import java.util.stream.Collectors;

import static utils.CompilerTrace.code;

/** 每个函数保留一张实际的冲突图。只读分配器的结果，发码后再补上栈偏移和工作寄存器。 */
public final class RegisterReport {
    private static final Pattern SCRATCH = Pattern.compile("\\$t[0-3]\\b");
    private final List<IrValue> order;
    private final Map<IrValue, Set<IrValue>> graph;
    private final Map<IrValue, Integer> rank = new IdentityHashMap<>();
    private final Map<IrValue, String> registers, before, descriptions = new IdentityHashMap<>();
    private final Map<IrValue, Integer> reads;
    private final Set<IrValue> across;
    private final Set<CompareInstr> fused;
    private final Set<IrValue> fixedAddresses;
    private final String strategy;
    private final StringBuilder scratch = new StringBuilder();

    /** 参数依次为候选优先级、原图、读取次数、跨调用集合、复制合并前后的位置、并入分支的比较、静态地址和方案选择记录。 */
    public RegisterReport(List<IrValue> order, Map<IrValue, Set<IrValue>> graph,
                          Map<IrValue, Integer> reads, Set<IrValue> across,
                          Map<IrValue, String> before, Map<IrValue, String> registers,
                          Set<CompareInstr> fused, Set<IrValue> fixedAddresses, String strategy) {
        this.order = order;
        this.graph = graph;
        this.reads = reads;
        this.across = across;
        this.before = before;
        this.registers = registers;
        // 后端开始翻译下一函数时会清空原集合。
        this.fused = new HashSet<>(fused);
        this.strategy = strategy;
        this.fixedAddresses = fixedAddresses;
        for (IrValue v : order) {
            rank.put(v, rank.size() + 1);
            String kind = v instanceof IrParameter ? "形参" : v instanceof AllocateInstr ? "变量槽"
                : v instanceof LoadInstr ? "读取" : v instanceof GepInstr ? "取地址"
                : v instanceof CallInstr ? "调用结果" : v instanceof CompareInstr ? "比较"
                : v instanceof ExtendInstr ? "扩展" : v instanceof TruncInstr ? "截断"
                : v instanceof AluInstr ? "算术" : v instanceof Instr i ? i.GetInstrType().toString() : "值";
            String at = v instanceof IrParameter ? "函数入口" : CompilerTrace.location(v);
            if (v instanceof Instr i) at += " · " + i.GetInBasicBlock().GetIrName();
            descriptions.put(v, cell(at) + "<br>" + kind + " " + code(cell(CompilerTrace.expression(v))));
        }
    }

    private static String cell(String s) {
        return s.replace("|", "\\|").replace('\n', ' ').replace('\r', ' ');
    }

    /** 分支融合时比较可能有预选颜色，但发码不会为比较单独写回。 */
    String register(IrValue v) {
        return fused.contains(v) ? null : registers.get(v);
    }

    /** 只记录整理后的用户基本块。根据最终操作数区分工作寄存器的读、写和原地更新。 */
    void scratch(Instr instr, String block, long number, String assembly) {
        String line = assembly.strip();
        Matcher match = SCRATCH.matcher(line);
        if (!match.find()) return;
        String[] parts = line.split("\\s+", 2);
        String op = parts[0];
        String first = parts[1].split(",", 2)[0].trim();
        boolean writes = !op.startsWith("b") && !Set.of("sw", "sb", "sh", "div", "divu",
            "mult", "multu", "jr", "j", "jal").contains(op);
        Set<String> usage = new LinkedHashSet<>();
        do {
            String reg = match.group();
            usage.add((writes && reg.equals(first) && match.start() == line.indexOf(first) ? "写 " : "读 ") + code(reg));
        } while (match.find());
        String action = switch (op) {
            case "sll", "srl", "sra" -> "移位";
            case "beq", "bne", "bgtz", "bltz", "bgez", "blez" -> "判断跳转";
            case "slt", "sltu", "slti", "sltiu", "seq", "sne" -> "比较";
            case "lw", "lbu" -> "取数";
            case "sw", "sb" -> "写内存";
            case "li" -> "装立即数";
            case "la" -> "装地址";
            case "move" -> "传值";
            case "andi", "and" -> "取掩码";
            case "mfhi" -> "取高位或余数";
            case "mflo" -> "取低位或商";
            default -> "运算";
        };
        scratch.append("| M").append(number).append(" | ").append(cell(CompilerTrace.location(instr)))
            .append(" · ").append(code(block)).append(" | ").append(String.join("、", usage))
            .append(" | ").append(action).append(" ").append(code(op)).append(" | ")
            .append(code(cell(instr.toString().strip()))).append(" |\n");
    }

    String display(IrValue v) {
        String r = register(v);
        if (r != null) return r;
        if (fused.contains(v)) return "并入分支";
        return fixedAddresses.contains(v) ? "静态地址" : "栈槽";
    }

    private static String id(IrValue v) { return code(v.GetIrName()); }

    /** 无向边只输出一次。标签保留 IR 编号，同名局部变量也能区分。 */
    private void diagram(StringBuilder out, List<IrValue> nodes, VariableAllocationTrace vars) {
        Set<IrValue> visible = new HashSet<>(nodes);
        out.append("```mermaid\nflowchart LR\n");
        for (IrValue v : nodes) {
            String name = vars.declarationsOf(v);
            out.append("    n").append(rank.get(v)).append("[\"")
                .append(name.isEmpty() ? "" : name.replace("\"", "") + " · ")
                .append(v.GetIrName()).append(" · ").append(display(v)).append("\"]\n");
        }
        for (IrValue v : nodes) for (IrValue w : graph.get(v))
            if (visible.contains(w) && rank.get(v) < rank.get(w))
                out.append("    n").append(rank.get(v)).append(" --- n").append(rank.get(w)).append('\n');
        out.append("```\n\n");
    }

    /** 分寄存器类别列值，保留块内临时计算和没有独立寄存器的候选。 */
    private void allocations(StringBuilder out, VariableAllocationTrace vars, String title, List<IrValue> values) {
        out.append("#### ").append(title).append("\n\n");
        if (values.isEmpty()) {
            out.append("本函数没有这一类分配。\n\n");
            return;
        }
        out.append("| 最终位置 | IR 值 | 关联源码声明 | 来源与计算 | 跨调用位置 | 复制合并或保存位置 |\n")
            .append("|---|---|---|---|---|---|\n");
        for (IrValue v : values) {
            String home = display(v), old = before.get(v);
            String note = vars.saved.getOrDefault(v, "—");
            if (fused.contains(v)) note = (registers.containsKey(v) ? "预选 " + code(registers.get(v)) + "，" : "") + "比较不单独写回";
            else if (old != null && !old.equals(home)) note = "由 " + code(old) + " 合并到 " + code(home) + ("—".equals(note) ? "" : "<br>" + note);
            String storage = register(v) == null && !fused.contains(v) ? vars.places.get(v) : null;
            String decl = vars.declarationsOf(v);
            out.append("| ").append(code(home)).append(storage == null ? "" : "<br>" + storage)
                .append(" | ").append(id(v)).append(" | ").append(decl.isEmpty() ? "中间值" : code(decl))
                .append(" | ").append(descriptions.get(v)).append(" | ")
                .append(across.contains(v) ? String.join("、", vars.live.getOrDefault(v, Set.of("是"))) : "否")
                .append(" | ").append(note).append(" |\n");
        }
        out.append('\n');
    }

    void render(StringBuilder out, VariableAllocationTrace vars, String function, int index) {
        long edges = graph.values().stream().mapToLong(Set::size).sum() / 2;
        out.append("<a id=\"graph-").append(index).append("\"></a>\n\n### ").append(code(function))
            .append(" 的冲突图与分配结果\n\n**").append(order.size()).append(" 个结点，")
            .append(edges).append(" 条无向边。** ").append(strategy.strip().replace("\n", " ")).append("\n\n");
        List<IrValue> saved = new ArrayList<>(), temps = new ArrayList<>(), args = new ArrayList<>(), other = new ArrayList<>();
        for (IrValue v : order) {
            String r = register(v);
            if (r == null) other.add(v);
            else if (r.startsWith("$s")) saved.add(v);
            else if (r.startsWith("$t")) temps.add(v);
            else args.add(v);
        }
        out.append("本函数的独立分配中，").append(saved.size()).append(" 个值使用保存寄存器，")
            .append(temps.size()).append(" 个值使用临时寄存器，").append(args.size())
            .append(" 个值使用参数寄存器。其余 ").append(other.size()).append(" 个结点见下方单列说明。\n\n");
        if (!order.isEmpty()) {
            example(out, vars);
            vars.declarationGraph(out, this, order, graph);
            if (order.size() <= 60 && edges <= 400) {
                out.append("**完整变量冲突图**　连线表示两个结点不能共用同一寄存器。\n\n");
                diagram(out, order, vars);
            } else out.append("完整图较大，以下用邻接表逐点给出全部冲突边。\n\n");
            out.append("**完整邻接表**　顺序为分配器的候选优先级。度数等于同行邻居数，所有度数之和等于边数的两倍。\n\n")
                .append("| 次序 | 结点 | 关联声明 | 读取次数 | 度数 | 冲突邻居 | 分配结果 |\n|---|---|---|---|---|---|---|\n");
            for (IrValue v : order) {
                String neighbors = graph.get(v).stream().map(IrValue::GetIrName).collect(Collectors.joining(", "));
                String label = vars.declarationsOf(v);
                out.append("| ").append(rank.get(v)).append(" | ").append(id(v)).append(" | ")
                    .append(label.isEmpty() ? "中间值" : code(label)).append(" | ").append(reads.getOrDefault(v, 0))
                    .append(" | ").append(graph.get(v).size()).append(" | ").append(neighbors.isEmpty() ? "无" : code(neighbors))
                    .append(" | ").append(code(display(v))).append(" |\n");
            }
            out.append('\n');
        }
        allocations(out, vars, "全局寄存器分配（保存寄存器 `$s0` 至 `$s7`）", saved);
        allocations(out, vars, "临时寄存器分配（参与着色的 `$t4` 至 `$t9`）", temps);
        allocations(out, vars, "参数寄存器分配（参与着色的 `$a0` 至 `$a3`）", args);
        allocations(out, vars, "栈槽、静态地址和并入分支的比较", other);
        out.append("#### 发码临时寄存器（`$t0` 至 `$t3`）\n\n");
        if (scratch.isEmpty()) out.append("本函数可定位到 IR 的最终指令没有使用这些工作寄存器。\n\n");
        else out.append("| 优化后汇编行 | 源码与块 | 工作寄存器 | 动作 | 对应 IR 操作 |\n|---|---|---|---|---|\n")
                .append(scratch).append('\n');
        out.append("[回到寄存器分配策略与函数目录](#conflicts)\n\n");
    }

    private void example(StringBuilder out, VariableAllocationTrace vars) {
        List<IrValue> colored = order.stream().filter(v -> register(v) != null)
            .sorted(Comparator.comparingInt(v -> vars.declarationsOf(v).isEmpty() ? 1 : 0)).toList();
        for (IrValue v : colored) {
            IrValue w = graph.get(v).stream().filter(x -> register(x) != null)
                .min(Comparator.comparingInt(x -> vars.declarationsOf(x).isEmpty() ? 1 : 0)).orElse(null);
            if (w == null) continue;
            out.append("**本题冲突示例**　").append(vars.label(v)).append(" 与 ").append(vars.label(w))
                .append(" 在图中相邻，分别分配到 ").append(code(register(v))).append(" 和 ").append(code(register(w))).append("。\n\n");
            break;
        }
        Map<String, IrValue> previous = new HashMap<>();
        for (IrValue v : colored) {
            String reg = register(v);
            IrValue w = previous.putIfAbsent(reg, v);
            if (w == null || graph.get(v).contains(w)) continue;
            out.append("**本题复用示例**　").append(vars.label(w)).append(" 与 ").append(vars.label(v))
                .append(" 之间没有冲突边，分配器给二者都选了 ").append(code(reg)).append("。\n\n");
            break;
        }
    }
}
