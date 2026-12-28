package utils;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import static utils.CompilerTrace.code;

/**
 * 每次编译单独建立一张“源码行 → 编译器方法 → 本次处理结果”表。
 * 分阶段接收结构化记录，直接复用本次源码与来源行号。无需从报告标题或 C 语句反推调用。
 */
public final class LineTable {
    static final Path OUTPUT = Path.of("line-table.md");
    private final Map<Integer, Row> rows = new HashMap<>();

    /** 同一源码行可以对应多个调用点、多个块。列表保留发生顺序，最终位置单独按目标行号收集。 */
    private static final class Row {
        final List<Step> steps = new ArrayList<>();
        final Map<Long, String> machine = new TreeMap<>();
        final Map<Check, Integer> checks = new LinkedHashMap<>();

        String summary(boolean optimization) {
            return steps.stream().filter(s -> s.event.optimization == optimization)
                .map(s -> s.event.topic).distinct().collect(Collectors.joining("、"));
        }
    }

    private record Step(Event event, String method, String detail) { }
    private record Check(String owner, String method, String detail) { }

    /**
     * 一个编号对应 compiler_trace 中的一条记录，可细分为多个实际动作。
     * 同一个函数级事件中的各条指令分别指定来源，避免把整个函数的寄存器或汇编行号分给每一行。
     */
    public final class Event {
        private final boolean optimization;
        private final String link, topic, owner;

        Event(String phase, int sequence, String topic, String function) {
            optimization = "优".equals(phase);
            link = "[" + phase + sequence + "](compiler_trace.md#e" + sequence + ")";
            this.topic = topic;
            owner = function.isEmpty() ? "模块" : code(CompilerTrace.functionName(function));
        }

        /** method 是实际处理方法，refs 是本次操作的来源行，detail 是当时的值、位置与动作。 */
        public void step(String method, Set<Integer> refs, String detail) {
            Step step = new Step(this, method, detail);
            for (int n : refs) row(n).steps.add(step);
        }

        /** 按本次变换的逐行结论登记，跨行内联可以分别查到原函数体和调用处。 */
        public void steps(String method, Map<Integer, String> answers) {
            answers.forEach((line, detail) -> step(method, Set.of(line), detail));
        }
    }

    private Row row(int line) { return rows.computeIfAbsent(line, ignored -> new Row()); }

    /** 多轮扫描可反复得到同一结论。次数按实际抵达该判断的位置累计，和发生改写的次数分开。 */
    void inspect(Set<Integer> lines, String owner, String method, String result) {
        Check check = new Check(owner, method, result);
        for (int n : lines) row(n).checks.merge(check, 1, Integer::sum);
    }

    /** 仅登记经过窥孔、分支简化和延迟槽整理后还存在的目标行。 */
    void machine(Set<Integer> lines, long number, String opcode) {
        for (int n : lines) row(n).machine.put(number, opcode);
    }

    /** 表格中的竖线必须转义，尤其是 C 代码里的逻辑或。换行不能把一条记录拆成两行。 */
    private static String cell(String text) {
        return text.replace("|", "\\|").replace("\r", "").replace("\n", "<br>");
    }

    private static String sourceText(String text) {
        return text.isBlank() ? "（空行）" : code(text.strip());
    }

    private static String noStep(String source, boolean compiled) {
        if (!compiled) return "本次没有进入优化与后端。";
        if (source.isBlank()) return "空行，无独立操作。";
        if (source.stripLeading().startsWith("//")) return "注释，无独立操作。";
        if (Set.of("{", "}").contains(source.strip())) return "语句块边界，无独立指令。";
        return "没有单独绑定到本行的操作。跨行语句可查表达式或语句的起始行。";
    }

    /** 直接用同一批编译事件生成索引和逐行表，编译出错也覆盖旧题。 */
    void write(List<String> source, String status, boolean compiled) throws IOException {
        try (BufferedWriter out = Files.newBufferedWriter(OUTPUT, StandardCharsets.UTF_8)) {
            out.write("# 按源码行查优化与后端方法\n\n**" + status + "** · `testfile.txt` 共 " + source.size() + " 行\n\n");
            if (compiled) {
                out.write("本表只跟踪 **IR 优化和优化后的后端处理**。"
                    + (Setting.OPTIMIZED_OUTPUT ? "本次已开启优化，M 行号对应 `mips.txt`。"
                        : "主输出选用未优化版本，M 行号对应另存的优化后目标代码。")
                    + "点击 L 行号查看过程，点击“优”和“后”的编号可查 [编译追踪](compiler_trace.md) 中的原始记录。\n\n"
                    + "编译器按 `OptimizeManager.optimize` 调度优化，再由 `BackEnd.GenerateMips` 调用 `BackEnd.lowerModule` 生成目标代码。"
                    + "表中按编译顺序列出能定位到本行的变换、分析及翻译。内联副本同时关联原语句和调用点。"
                    + "在活跃集合和冲突图中，`&a[i]` 表示元素地址，`a[i]` 表示元素值。优化方法的总调用次数见 [执行统计](compiler_trace.md#passes)。\n\n");
            }
            out.write("<a id=\"index\"></a>\n\n## 行号速查\n\n|行号|源码|优化操作|优化后的后端处理|\n|---|---|---|---|\n");
            for (int n = 1; n <= source.size(); n++) {
                String text = source.get(n - 1);
                Row row = row(n);
                String changes = row.summary(true), backend = row.summary(false);
                if (changes.isEmpty() && !row.checks.isEmpty()) changes = "参与优化检查";
                if (backend.isEmpty()) backend = changes.isEmpty() ? noStep(text, compiled) : "无独立后端记录";
                out.write("|[L" + n + "](#L" + n + ")|" + cell(sourceText(text)) + "|"
                    + (changes.isEmpty() ? "—" : changes) + "|" + backend + "|\n");
            }
            for (int n = 1; n <= source.size(); n++) {
                String text = source.get(n - 1);
                Row row = row(n);
                out.write("\n<a id=\"L" + n + "\"></a>\n\n## L" + n + "　" + sourceText(text) + "\n\n");
                if (row.steps.isEmpty() && row.checks.isEmpty()) {
                    out.write(noStep(text, compiled) + "\n");
                    continue;
                }
                if (!row.steps.isEmpty()) out.write("|顺序|处理位置|编译器方法|本行具体做了什么|核对|\n|---:|---|---|---|---|\n");
                int index = 0;
                for (Step step : row.steps) {
                    Event e = step.event;
                    out.write("|" + (++index) + "|" + e.owner + " · " + e.topic + "|" + code(step.method)
                        + "|" + cell(step.detail) + "|" + e.link + "|\n");
                }
                if (!row.machine.isEmpty()) {
                    out.write("\n**最终指令位置**　" + row.machine.entrySet().stream()
                        .map(e -> code("M" + e.getKey() + " " + e.getValue())).collect(Collectors.joining("、")) + "。\n");
                } else if (row.summary(false).isEmpty()) {
                    out.write("\n优化后，后端没有单独翻译这一行。\n");
                }
                if (!row.checks.isEmpty()) {
                    out.write("\n**优化检查明细**　次数表示编译器作出相同判断的次数。\n\n"
                        + "|所在函数|编译器方法|本行检查结果|次数|\n|---|---|---|---:|\n");
                    for (var entry : row.checks.entrySet()) {
                        Check c = entry.getKey();
                        out.write("|" + code(c.owner) + "|" + code(c.method) + "|" + cell(c.detail)
                            + "|" + entry.getValue() + "|\n");
                    }
                }
                out.write("\n[返回行号速查](#index)\n");
            }
        }
    }
}
