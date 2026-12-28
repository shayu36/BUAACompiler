package utils;

import midend.llvm.value.IrValue;
import midend.llvm.value.IrParameter;
import optimize.IrSupport;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.StringJoiner;
import java.util.Set;

import static utils.CompilerTrace.code;

/** 将源码声明、优化后仍存在的值和后端选定的位置关联起来。 */
final class VariableAllocationTrace {
    private static final class Variable {
        final String owner, name, kind;
        final int line;
        final IrValue declaredValue;
        final Set<String> savedRegs = new LinkedHashSet<>(), temps = new LinkedHashSet<>(), args = new LinkedHashSet<>();
        final Set<String> locations = new LinkedHashSet<>();
        final Set<String> constants = new LinkedHashSet<>();
        final Set<String> calls = new LinkedHashSet<>();
        final Set<String> saves = new LinkedHashSet<>();

        String label() {
            return (owner.isEmpty() ? "全局" : owner) + "." + name + (line > 0 ? " L" + line : "");
        }

        Variable(IrValue declaredValue, String owner, String name, String kind, int line) {
            this.declaredValue = declaredValue;
            this.owner = owner;
            this.name = name;
            this.kind = kind;
            this.line = line;
        }
    }

    private final List<Variable> declarations = new ArrayList<>();
    private final Map<IrValue, Set<Variable>> origins = new IdentityHashMap<>();
    private boolean hasLayout;

    final Map<String, RegisterReport> reports = new LinkedHashMap<>();
    final Map<IrValue, String> saved = new IdentityHashMap<>(), places = new IdentityHashMap<>();
    final Map<IrValue, Set<String>> live = new IdentityHashMap<>();

    /** 声明行和原函数名一起区分重名变量。保留传播和内联带来的多个来源。 */
    String declarationsOf(IrValue v) {
        StringJoiner names = new StringJoiner("、");
        for (Variable var : origins.getOrDefault(v, Set.of()))
            names.add(var.label());
        return names.toString();
    }

    String label(IrValue value) {
        String declaration = declarationsOf(value);
        return code((declaration.isEmpty() ? "" : declaration + " ") + value.GetIrName());
    }

    /** 一个变量可能对应多个 IR 值。仅在原图中找到真实冲突边时才画声明之间的连线。 */
    void declarationGraph(StringBuilder out, RegisterReport report, List<IrValue> order,
                          Map<IrValue, Set<IrValue>> graph) {
        Map<Variable, Set<String>> homes = new LinkedHashMap<>();
        for (IrValue v : order) for (Variable owner : origins.getOrDefault(v, Set.of()))
            homes.computeIfAbsent(owner, key -> new LinkedHashSet<>()).add(report.display(v));
        if (homes.isEmpty()) {
            out.append("本函数没有能关联到声明的图结点，直接查看下方中间值冲突图。\n\n");
            return;
        }
        Map<Variable, Integer> indices = new LinkedHashMap<>();
        homes.keySet().stream().sorted(Comparator.comparingInt(v -> v.line))
            .forEach(v -> indices.put(v, indices.size() + 1));
        record Edge(Variable left, Variable right) { }
        Map<Edge, String> evidence = new LinkedHashMap<>();
        for (IrValue v : order) for (Variable x : origins.getOrDefault(v, Set.of()))
            for (IrValue w : graph.get(v)) for (Variable y : origins.getOrDefault(w, Set.of())) {
                if (indices.get(x) >= indices.get(y)) continue;
                evidence.computeIfAbsent(new Edge(x, y), key ->
                    code(v.GetIrName() + " " + report.display(v)) + " — " + code(w.GetIrName() + " " + report.display(w)));
            }
        out.append("**按源码声明汇总的变量冲突图**　").append(homes.size()).append(" 个声明，")
            .append(evidence.size()).append(" 对声明存在冲突。两变量只要有一对关联值冲突就连线。")
            .append("同一变量的其他值仍可能复用不同阶段的寄存器。常量和数组对象只有在原图中存在关联结点时才列出。\n\n");
        if (homes.size() <= 60 && evidence.size() <= 400) {
            out.append("```mermaid\nflowchart LR\n");
            indices.forEach((v, i) -> out.append("    d").append(i).append("[\"").append(v.label())
                .append(" · ").append(String.join(", ", homes.get(v))).append("\"]\n"));
            for (Edge e : evidence.keySet())
                out.append("    d").append(indices.get(e.left())).append(" --- d").append(indices.get(e.right())).append('\n');
            out.append("```\n\n");
        } else out.append("声明较多，按边表列出冲突关系。\n\n");
        if (evidence.isEmpty()) out.append("这些声明的关联值之间没有冲突边。\n\n");
        else {
            out.append("| 源码变量一 | 源码变量二 | 原图中的一条冲突边与两个值的位置 |\n|---|---|---|\n");
            evidence.forEach((e, pair) -> out.append("| ").append(code(e.left().label())).append(" | ")
                .append(code(e.right().label())).append(" | ").append(pair).append(" |\n"));
            out.append('\n');
        }
    }

    void renderGraphs(StringBuilder out) {
        if (reports.isEmpty()) return;
        out.append("<a id=\"conflicts\"></a>\n\n## 变量冲突图与寄存器分配策略\n\n")
            .append("**本编译器在整个函数上统一着色。** 全局寄存器分配的范围覆盖同一函数的所有基本块。")
            .append("下面把保存寄存器、参与着色的临时寄存器和逐条发码的工作寄存器分开列。全局变量的存储标签与寄存器名分开记录。\n\n");
        int index = 0;
        for (String f : reports.keySet())
            out.append("[").append(code(f)).append(" 的冲突图与寄存器](#graph-").append(++index).append(")　");
        out.append("\n\n1. **求活跃集合**　先统计每个块中先读后定的 USE 和全部定义 DEF。OUT 取各后继 IN 的并集，按 ")
            .append(code("IN = USE ∪ (OUT − DEF)")).append(" 逆序迭代到稳定。标量槽写入算定义，读取算使用。\n")
            .append("2. **建立冲突图**　从各块 OUT 逆扫。把本条定义与仍活跃的其他候选值连无向边，去掉本条定义，")
            .append("遇到调用或输入输出就记录此时仍活跃的值，最后加入本条使用。入口同时活跃的值两两连边。")
            .append("启用复制优化时，满足条件的 i32 读写可跳过与等值复制源的本次连边。没有边表示允许共用，最终还要看选择结果。\n")
            .append("3. **按优先级选寄存器**　先处理跨调用值，再按读取指令数降序、IR 名升序。")
            .append("非跨调用值的常规顺序为临时寄存器、可用的额外参数寄存器、保存寄存器。排除已分配邻居占用的颜色，在可选范围内优先尝试复制伙伴的寄存器。")
            .append("固定地址可重算，无法着色的普通值使用栈槽。比较与分支融合后不再单独写回比较结果。\n")
            .append("4. **检查可选方案**　无调用和输入输出的函数可以尝试固定前四个形参并开放参数寄存器。")
            .append("若原有分配丢失、保存寄存器增加、额外搬入第 5 个及以后的形参或破坏已有复制合并，就保留原方案。")
            .append("开启复制优化时再尝试让读写、扩展、截断和源共用寄存器。\n\n")
            .append("| 类别 | 用途与限制 |\n|---|---|\n")
            .append("| 全局分配中的保存寄存器 `$s0` 至 `$s7` | 跨调用仍要保留的普通值只能从这组寄存器中选择，其他值也可以使用。入口保存旧内容，返回前恢复。 |\n")
            .append("| 临时寄存器 `$t4` 至 `$t9` | 也参加函数级着色，供不跨调用的值使用。不同基本块的值也可分到这些寄存器。 |\n")
            .append("| 参数寄存器 `$a0` 至 `$a3` | 优化后前四个参数的传入位置。只有被分配器选作值的存放位置才列入参数寄存器分配表。 |\n")
            .append("| 工作寄存器 `$t0` 至 `$t3` | 指令选择时直接借用，包含取数、比较、乘除、地址计算等，不参加图着色。M 行号指优化后目标文件中可定位到用户 IR 的最终指令。 |\n\n")
            .append("每个结点对应一个 IR 值。变量槽、某次读取和某次赋值的右侧结果可以各有编号。声明后缀 L 指声明行，来源列指本次运算。")
            .append("分配结果按复制合并后的映射统计，后续窥孔优化还可能消去同寄存器的搬运。图较密时先看声明汇总图或完整邻接表。\n\n");
        index = 0;
        for (var entry : reports.entrySet())
            entry.getValue().render(out, this, entry.getKey(), ++index);
    }


    void declare(IrValue value, String owner, String name, String kind, int line) {
        Variable variable = new Variable(value, owner, name, kind, line);
        declarations.add(variable);
        origins.computeIfAbsent(value, key -> new LinkedHashSet<>()).add(variable);
    }

    /** 绑定复制、加载或替换产生的值。常量绑定到发生该操作的位置。 */
    void associate(IrValue from, IrValue to, IrValue site) {
        Set<Variable> variables = origins.get(from);
        if (variables == null || from == to) return;
        if (IrSupport.isNumber(to)) {
            String at = position(CompilerTrace.lines(site));
            for (Variable variable : variables)
                variable.constants.add(at + " " + code(to.GetIrName()));
        } else {
            origins.computeIfAbsent(to, key -> new LinkedHashSet<>()).addAll(variables);
        }
    }

    /** 形参在内联后由调用处的实参提供。登记替换关系，避免将实参的寄存器误当成独立的形参位置。 */
    void inlineParam(IrValue parameter, String caller, Set<Integer> lines, String actual) {
        for (Variable variable : origins.getOrDefault(parameter, Set.of()))
            if (variable.declaredValue == parameter) variable.locations.add("内联到 " + code(caller) + " 的 "
                + position(lines) + "，直接使用实参 " + code(actual));
    }

    void layoutStarted() { hasLayout = true; }

    void place(String function, IrValue value, String placement, String savedAt) {
        places.put(value, placement);
        if (savedAt != null) saved.put(value, savedAt);
        RegisterReport report = reports.get(function);
        String reg = report == null ? null : report.register(value);
        for (Variable variable : origins.getOrDefault(value, Set.of())) {
            if (reg != null) {
                String definition = code(reg) + " ← " + code(value.GetIrName());
                if (!function.equals(variable.owner)) definition = code(function) + " " + definition;
                if (reg.startsWith("$s")) variable.savedRegs.add(definition);
                else if (reg.startsWith("$t")) variable.temps.add(definition);
                else variable.args.add(definition);
            }
            String prefix = function.isEmpty() || function.equals(variable.owner) ? "" : "在 " + code(function) + " 中，";
            if (value instanceof IrParameter && value != variable.declaredValue)
                variable.locations.add(prefix + "复用 " + code(CompilerTrace.value(value)) + " 的入口值（" + placement + "）");
            else variable.locations.add(prefix + placement);
            if (savedAt != null) variable.saves.add(prefix + savedAt);
        }
    }

    void liveAcross(IrValue liveValue, String target, Set<Integer> refs) {
        String label = position(refs) + " " + target;
        live.computeIfAbsent(liveValue, key -> new LinkedHashSet<>()).add(label);
        for (Variable variable : origins.getOrDefault(liveValue, Set.of()))
            variable.calls.add(label);
    }

    boolean available() { return hasLayout && !declarations.isEmpty(); }

    private static String position(Collection<Integer> refs) {
        List<String> labels = refs.stream().sorted().map(line -> "L" + line).toList();
        return labels.isEmpty() ? "生成位置" : String.join("/", labels);
    }

    private static String cell(Set<String> items, String empty) {
        return items.isEmpty() ? empty : String.join("<br>", items);
    }

    void render(StringBuilder out) {
        if (!available()) {
            renderGraphs(out);
            return;
        }
        out.append("<a id=\"variables\"></a>\n\n## 源码变量与寄存器分配\n\n")
            .append("下表取自本次优化后的寄存器分配和栈帧。一个变量在不同阶段或不同内联位置可有多个值，每项分别列出。")
            .append("入口保存的是调用者原来留在保存寄存器里的值，变量自身在函数体内使用该寄存器。")
            .append("`偏移($sp)` 均相对于所在函数建立栈帧之后的栈顶。跨调用列包含分配器按调用处理的输入输出。\n\n")
            .append("寄存器右侧列出具体的 IR 值编号。详细冲突边、中间结果和发码工作寄存器见[冲突图与分配策略](#conflicts)。\n\n")
            .append("| 声明所在函数 | 源码变量 | 声明行 | 类别 | 全局寄存器（保存） | 临时寄存器（着色） | 参数寄存器 | 实际分配与位置 | 跨调用存活 | 入口保存与返回恢复 |\n")
            .append("|---|---|---|---|---|---|---|---|---|---|\n");
        for (Variable variable : declarations.stream().sorted(Comparator.comparingInt(v -> v.line)).toList()) {
            String empty = variable.constants.isEmpty() ? "优化后未记录到独立的寄存器或存储位置"
                : "对应的常量记录 " + String.join("、", variable.constants);
            out.append("| ").append(variable.owner.isEmpty() ? "全局" : code(variable.owner))
                .append(" | ").append(code(variable.name)).append(" | ")
                .append(variable.line > 0 ? "L" + variable.line : "未知").append(" | ").append(variable.kind)
                .append(" | ").append(cell(variable.savedRegs, "—")).append(" | ").append(cell(variable.temps, "—"))
                .append(" | ").append(cell(variable.args, "—"))
                .append(" | ").append(cell(variable.locations, empty)).append(" | ")
                .append(cell(variable.calls, "—")).append(" | ").append(cell(variable.saves, "—")).append(" |\n");
        }
        out.append('\n');
        renderGraphs(out);
    }
}
