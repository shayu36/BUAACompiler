package utils;

import midend.llvm.IrModule;
import midend.llvm.instr.CallInstr;
import midend.llvm.value.IrFunction;
import java.util.*;

/**
 * 将编译时已经确认的结果组织成三种答题顺序。源码行按执行动作展开，考点按函数举例，
 * 函数按优化、入口、函数体和返回组织。编号只用于回到原始记录核对。
 */
final class TraceAnswers {
    private record Fact(String phase, String topic, String function, Set<Integer> refs, String link, String answer) {
        String where() {
            if (refs.isEmpty() || refs.size() > 4) return "";
            return String.join("、", refs.stream().map(n -> "L" + n).toList()) + " ";
        }
    }

    private final Map<String, List<Fact>> topics = new LinkedHashMap<>();
    private final Map<String, List<Fact>> functions = new LinkedHashMap<>();
    private final Map<Integer, List<Fact>> lines = new HashMap<>();
    private final Map<String, Set<String>> inlined = new LinkedHashMap<>();

    /** 优化器原地修改模块。两次都只保留名字、位置和计数，不让第一次快照跟着变化。 */
    private record Profile(String location, int parameters, int blocks, List<String> calls) {
        String describeCalls() { return calls.isEmpty() ? "无" : String.join("、", calls); }
    }

    private final Map<String, Profile> original = new LinkedHashMap<>();
    private final Map<String, Profile> optimized = new LinkedHashMap<>();
    private boolean capturedAfter;

    void capture(IrModule module, boolean after) {
        Set<IrFunction> defined = new HashSet<>(module.GetFunctions());
        Map<String, Profile> snapshot = after ? optimized : original;
        for (IrFunction f : module.GetFunctions()) {
            String name = CompilerTrace.functionName(f.GetIrName());
            Map<Integer, List<String>> calls = new TreeMap<>();
            for (var block : f.GetBasicBlocks()) for (var instr : block.GetInstrList()) {
                if (!(instr instanceof CallInstr call) || !defined.contains(call.GetTargetFunction())) continue;
                String target = CompilerTrace.functionName(call.GetTargetFunction().GetIrName());
                String kind = call.GetTargetFunction() == f ? "（递归）" : "";
                Set<Integer> refs = CompilerTrace.lines(call);
                int line = refs.stream().min(Integer::compareTo).orElse(Integer.MAX_VALUE);
                calls.computeIfAbsent(line, k -> new ArrayList<>()).add(position(refs) + " " + CompilerTrace.code(target) + kind);
            }
            snapshot.put(name, new Profile(position(CompilerTrace.lines(f)), f.GetParameterList().size(),
                f.GetBasicBlocks().size(), calls.values().stream().flatMap(Collection::stream).toList()));
        }
        if (after) capturedAfter = true;
    }

    private static String position(Set<Integer> lines) {
        return lines.isEmpty() ? "生成位置" : String.join("/", lines.stream().map(n -> "L" + n).toList());
    }

    private void overview(StringBuilder out, int lineCount) {
        out.append("## 本次源码\n\n")
            .append("本次读取 `testfile.txt` 共 ").append(lineCount).append(" 行。");
        if (original.isEmpty()) {
            out.append("尚未进入后端，下面列出本次输入。\n\n");
            return;
        }
        out.append("共定义 ").append(original.size()).append(" 个函数。");
        if (capturedAfter) out.append("优化后保留 ").append(optimized.size()).append(" 个独立函数。");
        out.append("表中只统计本程序定义的函数，输入输出另见考点索引。\n\n")
            .append("|函数定义|形参个数|优化前调用点|优化后调用点|基本块数变化|\n|---|---:|---|---|---|\n");
        List<String> order = new ArrayList<>(functions.keySet());
        original.forEach((name, pre) -> {
            Profile post = optimized.get(name);
            int index = order.indexOf(name);
            String label = CompilerTrace.code(name);
            if (index >= 0) label = "[" + label + "](#function" + (index + 1) + ")";
            out.append('|').append(pre.location).append(' ').append(label).append('|').append(pre.parameters)
                .append('|').append(pre.describeCalls()).append('|')
                .append(post != null ? post.describeCalls() : !capturedAfter ? "尚未生成"
                    : inlined.containsKey(name) ? "已内联，不再独立生成" : "已移除")
                .append('|').append(pre.blocks).append(" → ").append(post != null ? post.blocks : capturedAfter ? "0" : "待定")
                .append("|\n");
        });
        out.append('\n');
    }

    void inlined(String callee, String caller, String result) {
        inlined.computeIfAbsent(callee, k -> new LinkedHashSet<>())
            .add("在 " + CompilerTrace.code(caller) + " 中，" + result);
    }

    void add(String phase, String topic, String function, Set<Integer> refs, String link, String answer,
             Map<Integer, String> byLine) {
        Fact fact = new Fact(phase, topic, function, refs, link, answer);
        topics.computeIfAbsent(topic, k -> new ArrayList<>()).add(fact);
        if (!function.isEmpty()) functions.computeIfAbsent(function, k -> new ArrayList<>()).add(fact);
        for (int line : refs) {
            String text = byLine == null ? answer : byLine.get(line);
            if (text == null || text.isBlank()) continue;
            lines.computeIfAbsent(line, k -> new ArrayList<>()).add(
                new Fact(phase, topic, function, Set.of(line), link, text));
        }
    }

    private static List<Fact> phase(List<Fact> facts, String phase) {
        return facts.stream().filter(f -> f.phase.equals(phase)).toList();
    }

    private static String stage(String phase) {
        return switch (phase) {
            case "前" -> "优化前";
            case "后" -> "优化后";
            default -> "优化过程";
        };
    }

    private static void group(StringBuilder out, String label, List<Fact> facts) {
        if (facts.isEmpty()) return;
        out.append("- **").append(label).append("**　");
        Set<String> seen = new LinkedHashSet<>();
        for (Fact fact : facts) {
            if (seen.add(fact.answer)) out.append(fact.answer).append(' ').append(fact.link).append(' ');
        }
        out.setLength(out.length() - 1);
        out.append('\n');
    }

    private void line(StringBuilder out, int number, String code, boolean compiled) {
        out.append("**L").append(number).append("** ").append(code.isEmpty() ? "（空行）" : CompilerTrace.code(code)).append("\n\n");
        if (!compiled) return;
        List<Fact> facts = lines.getOrDefault(number, List.of());
        if (facts.isEmpty()) {
            String note;
            if (code.isBlank() || code.startsWith("//")) note = "此行不产生可执行指令。";
            else if (code.equals("}") || code.equals("{"))
                note = "花括号划定语句块，本行没有单独的机器指令。";
            else note = "本行没有单独绑定的后端操作。跨行表达式的记录通常归到语句或子表达式的起始行。";
            out.append(note).append("\n\n");
            return;
        }
        var before = phase(facts, "前");
        var changes = phase(facts, "优");
        var after = phase(facts, "后");
        if (!Setting.OPTIMIZED_OUTPUT || after.isEmpty() && changes.isEmpty()) group(out, "优化前", before);
        boolean loop = changes.stream().anyMatch(f -> f.topic.equals("仿射循环化简"));
        var key = changes.stream().filter(f -> switch (f.topic) {
            case "仿射循环化简", "小循环展开", "单块函数内联", "多块函数内联", "删除不可达函数",
                 "常量实参调用求值", "循环不变式外提", "尾递归消除", "循环不变调用缓存" -> true;
            default -> loop && f.topic.equals("常量折叠与公共子表达式");
        }).toList();
        var extra = key.isEmpty() ? List.<Fact>of() : changes.stream().filter(f -> !key.contains(f)).toList();
        group(out, "优化过程", key.isEmpty() ? changes : key);
        group(out, "优化后", after);
        if (!extra.isEmpty()) {
            out.append("\n<details><summary>本行其余传播、折叠和清理步骤</summary>\n\n");
            for (Fact f : extra) group(out, f.topic, List.of(f));
            out.append("\n</details>\n\n");
        }
        if (after.isEmpty() && !changes.isEmpty() && !before.isEmpty())
            out.append(loop ? "- **优化后**　本行已没有独立的循环指令。原始循环见 " : "- **优化后**　本行没有独立的翻译记录。原先的操作见 ")
                .append(before.get(0).link).append("。\n");
        out.append('\n');
    }

    /** 同一考点优先展示优化后实际保留的操作。将重复命中的其他位置折叠，仍可逐条查阅。 */
    private static void topic(StringBuilder out, String topic, List<Fact> facts) {
        out.append("### ").append(topic).append("\n\n");
        Map<String, List<Fact>> owners = new LinkedHashMap<>();
        for (Fact f : facts) owners.computeIfAbsent(f.function, k -> new ArrayList<>()).add(f);
        for (var owner : owners.entrySet()) {
            var all = owner.getValue();
            var selected = phase(all, "后");
            if (selected.isEmpty()) selected = phase(all, "优");
            if (selected.isEmpty()) selected = all;
            Map<String, Fact> examples = new LinkedHashMap<>();
            for (Fact fact : selected) examples.putIfAbsent(fact.answer, fact);
            int pos = 0;
            for (Fact fact : examples.values()) {
                if (pos++ == 2) out.append("\n<details><summary>其余 ").append(examples.size() - 2)
                    .append(" 处不同的处理</summary>\n\n");
                out.append("- ");
                if (!fact.function.isEmpty()) out.append(CompilerTrace.code(fact.function)).append(" · ");
                out.append(fact.where()).append("（").append(stage(fact.phase)).append("）")
                    .append(fact.answer).append(' ').append(fact.link).append('\n');
            }
            if (pos > 2) out.append("\n</details>\n\n");
        }
        out.append('\n');
    }

    private void function(StringBuilder out, String name, List<Fact> facts) {
        out.append("### ").append(CompilerTrace.code(name)).append("\n\n");
        var before = phase(facts, "前");
        var changes = phase(facts, "优");
        var after = phase(facts, "后");
        for (String call : inlined.getOrDefault(name, Set.of())) out.append(call).append('\n');
        if (after.isEmpty()) {
            if (changes.stream().anyMatch(f -> f.topic.equals("删除不可达函数")))
                out.append("从 main 出发已无法沿调用关系到达本函数，优化后不再生成独立的入口和栈帧。\n\n");
            else out.append("本轮没有记录到该函数的优化后翻译。\n\n");
        } else {
            long original = before.stream().filter(f -> f.topic.equals("函数调用与实参传递")).count();
            long remaining = after.stream().filter(f -> f.topic.equals("函数调用与实参传递")).count();
            out.append("优化后保留该函数。");
            if (original != 0 || remaining != 0) {
                out.append("普通函数调用点由 ").append(original).append(" 处变为 ").append(remaining).append(" 处。");
                Profile profile = optimized.get(name);
                if (profile != null && !profile.calls.isEmpty())
                    out.append("按源码行查看，保留的调用包括 ").append(profile.describeCalls()).append("。");
            }
            out.append("\n\n");
        }
        // 按变换类型选取首次命中的具体结果。全部变换仍可在考点和源码行部分查阅。
        Map<String, List<Fact>> first = new LinkedHashMap<>();
        for (Fact f : changes) {
            if (f.topic.equals("删除不可达函数")) continue;
            List<Fact> examples = first.computeIfAbsent(f.topic, k -> new ArrayList<>());
            if (examples.isEmpty() || f.topic.equals("常量折叠与公共子表达式")
                || f.topic.contains("内联") || f.topic.contains("循环")) examples.add(f);
        }
        first.forEach((topic, examples) -> group(out, topic, examples));
        if (after.isEmpty()) out.append("\n<details><summary>对照优化前的独立函数实现</summary>\n\n");
        List<Fact> chosen = after.isEmpty() ? before : after;
        Map<String, List<Fact>> byTopic = new LinkedHashMap<>();
        for (Fact f : chosen) byTopic.computeIfAbsent(f.topic, k -> new ArrayList<>()).add(f);
        for (String topic : List.of("栈帧与形参接收", "控制流与活跃变量", "寄存器分配与跨调用保护", "局部变量与栈槽",
                "数组寻址", "访存与标量读写", "算术与强度削弱", "类型转换", "比较与分支融合", "分支跳转与块布局",
                "函数调用与实参传递", "输入输出", "返回值与跳转", "函数尾声与寄存器恢复")) {
            List<Fact> items = byTopic.get(topic);
            if (items == null) continue;
            boolean calls = topic.equals("函数调用与实参传递") || topic.equals("返回值与跳转");
            String label = (after.isEmpty() ? "原函数的" : "") + topic;
            group(out, label, calls ? items : items.subList(0, Math.min(2, items.size())));
        }
        if (after.isEmpty()) out.append("\n</details>\n");
        out.append('\n');
    }

    private static void directory(StringBuilder out, String prefix, Map<String, List<Fact>> entries) {
        StringJoiner links = new StringJoiner(" · ");
        int index = 0;
        for (String name : entries.keySet()) links.add("[" + name + "](#" + prefix + ++index + ")");
        out.append(links).append("\n\n");
    }

    void render(StringBuilder out, List<String> source, boolean compiled, VariableAllocationTrace variables) {
        overview(out, source.size());
        variables.render(out);
        out.append("<a id=\"source\"></a>\n\n## 源码行索引\n\n");
        for (int i = 0; i < source.size(); i++) line(out, i + 1, source.get(i).strip(), compiled);
        if (!compiled) return;
        out.append("<a id=\"topics\"></a>\n\n## 考点索引\n\n");
        directory(out, "topic", topics);
        int index = 0;
        for (var entry : topics.entrySet()) {
            out.append("<a id=\"topic").append(++index).append("\"></a>\n\n");
            topic(out, entry.getKey(), entry.getValue());
        }
        out.append("<a id=\"functions\"></a>\n\n## 函数索引\n\n");
        directory(out, "function", functions);
        index = 0;
        for (var entry : functions.entrySet()) {
            out.append("<a id=\"function").append(++index).append("\"></a>\n\n");
            function(out, entry.getKey(), entry.getValue());
        }
    }
}
