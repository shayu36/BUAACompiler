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
import java.util.Set;

import static utils.CompilerTrace.code;

/** 将源码声明、优化后仍存在的值和后端选定的位置关联起来。 */
final class VariableAllocationTrace {
    private static final class Variable {
        final String owner, name, kind;
        final int line;
        final IrValue declaredValue;
        final Set<String> locations = new LinkedHashSet<>();
        final Set<String> constants = new LinkedHashSet<>();
        final Set<String> calls = new LinkedHashSet<>();
        final Set<String> saves = new LinkedHashSet<>();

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

    void layoutStarted() { hasLayout = true; }

    void place(String function, IrValue value, String placement, String savedAt) {
        for (Variable variable : origins.getOrDefault(value, Set.of())) {
            String prefix = function.isEmpty() || function.equals(variable.owner) ? "" : code(function) + " 内 ";
            if (value instanceof IrParameter && value != variable.declaredValue)
                variable.locations.add(prefix + "复用 " + code(CompilerTrace.value(value)) + " 的入口值（" + placement + "）");
            else variable.locations.add(prefix + placement);
            if (savedAt != null) variable.saves.add(prefix + savedAt);
        }
    }

    void liveAcross(IrValue liveValue, String target, Set<Integer> refs) {
        String label = position(refs) + " " + target;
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
        if (!available()) return;
        out.append("<a id=\"variables\"></a>\n\n## 源码变量与寄存器分配\n\n")
            .append("下表取自本次优化后的寄存器分配和栈帧。一个变量在不同阶段或不同内联位置可有多个值，每项分别列出。")
            .append("入口保存的是调用者原来留在保存寄存器里的值，变量自身在函数体内使用该寄存器。")
            .append("`偏移($sp)` 均相对于所在函数建立栈帧之后的栈顶。跨调用列包含分配器按调用处理的输入输出。\n\n")
            .append("| 声明所在函数 | 源码变量 | 声明行 | 类别 | 实际分配与位置 | 跨调用存活 | 入口保存与返回恢复 |\n")
            .append("|---|---|---|---|---|---|---|\n");
        for (Variable variable : declarations.stream().sorted(Comparator.comparingInt(v -> v.line)).toList()) {
            String empty = variable.constants.isEmpty() ? "优化后无可对应的独立位置"
                : "对应的常量记录 " + String.join("、", variable.constants);
            out.append("| ").append(variable.owner.isEmpty() ? "全局" : code(variable.owner))
                .append(" | ").append(code(variable.name)).append(" | ")
                .append(variable.line > 0 ? "L" + variable.line : "未知").append(" | ").append(variable.kind)
                .append(" | ").append(cell(variable.locations, empty)).append(" | ")
                .append(cell(variable.calls, "—")).append(" | ").append(cell(variable.saves, "—")).append(" |\n");
        }
        out.append('\n');
    }
}
