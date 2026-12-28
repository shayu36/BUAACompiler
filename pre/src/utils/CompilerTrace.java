package utils;

import frontend.ast.Node;
import frontend.ast.stmt.Stmt;
import frontend.ast.decl.ConstDef;
import frontend.ast.decl.VarDef;
import frontend.ast.func.FuncFormalParamS;
import frontend.ast.func.FuncFormalParam;
import midend.llvm.IrModule;
import midend.llvm.constant.IrConstantString;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 一次编译对应一份追踪。明细先按执行顺序写临时文件，结束时把索引放到最前面。
 * 行号只读 DebugTrace 已收集的节点。优化器复制指令时额外登记来源，不修改 IR 本身。
 */
public final class CompilerTrace {
    // 报告和控制台分别控制。即使关闭控制台调试，换题后也要用新源码更新答题报告。
    // 平时直接使用 Setting 中的开关。自动化测试仍可按单次运行临时覆盖。
    public static final boolean ENABLED = Boolean.parseBoolean(
        System.getProperty("compiler.trace", Boolean.toString(Setting.PRINT_COMPILER_TRACE)));
    private static final Path OUTPUT = Path.of("compiler_trace.md");
    private static CompilerTrace current;

    private final Path temporary;
    private final PrintWriter body;
    private final List<String> source;
    private final TraceAnswers answers = new TraceAnswers();
    private final LineTable lineTable = new LineTable();
    private final VariableAllocationTrace variables = new VariableAllocationTrace();
    private final Map<IrValue, String> identifiers = new IdentityHashMap<>();
    private final Map<IrValue, Origin> derived = new IdentityHashMap<>();
    private final Map<CallInstr, List<String>> originalArguments = new IdentityHashMap<>();
    private final Map<IrValue, Set<Integer>> switchLines = new IdentityHashMap<>();
    private final Map<IrValue, Integer> defaultTargets = new IdentityHashMap<>();
    private final Set<Stmt> defaultOnly = Collections.newSetFromMap(new IdentityHashMap<>());
    private final List<String> sections = new ArrayList<>();
    private final StringBuilder summary = new StringBuilder();
    private int sequence;
    private String phase;

    private record Origin(Set<Integer> lines, String operation) { }

    private CompilerTrace(byte[] bytes) throws IOException {
        source = new String(bytes, StandardCharsets.UTF_8).lines().toList();
        temporary = Files.createTempFile("compiler-trace-", ".md");
        body = new PrintWriter(Files.newBufferedWriter(temporary, StandardCharsets.UTF_8));
    }

    public static boolean active() { return current != null; }

    static void start(byte[] bytes) {
        if (!ENABLED) return;
        try {
            current = new CompilerTrace(bytes);
        } catch (IOException error) {
            System.err.println("无法启动编译追踪 " + error);
        }
    }

    /** 出错的试题也单独写一份状态，避免误读上一次成功编译的报告。 */
    public static void finish(String status) {
        CompilerTrace trace = current;
        if (trace == null) return;
        current = null;
        trace.body.close();
        try {
            if (trace.body.checkError()) throw new IOException("追踪明细写入失败");
            try (BufferedWriter out = Files.newBufferedWriter(OUTPUT, StandardCharsets.UTF_8);
                 BufferedReader in = Files.newBufferedReader(trace.temporary, StandardCharsets.UTF_8)) {
                out.write(trace.header(status));
                in.transferTo(out);
            }
            trace.lineTable.write(trace.source, status, trace.sequence != 0);
            System.err.println("逐行方法表已写入 " + LineTable.OUTPUT.toAbsolutePath());
            System.err.println("后端与优化追踪已写入 " + OUTPUT.toAbsolutePath() + "，共 " + trace.sequence + " 条记录");
        } catch (IOException error) {
            System.err.println("编译追踪写入失败 " + error);
        } finally {
            try { Files.deleteIfExists(trace.temporary); }
            catch (IOException error) { trace.temporary.toFile().deleteOnExit(); }
        }
    }

    public static String names(Collection<? extends IrValue> values) {
        var names = values.stream().map(IrValue::GetIrName);
        // 活跃集合等无序数据按名字显示，操作数、基本块等有序数据保留原次序。
        if (!values.spliterator().hasCharacteristics(Spliterator.ORDERED)) names = names.sorted();
        return names.collect(Collectors.joining(", ", "{", "}"));
    }

    public static Set<Integer> lines(IrValue value) {
        if (!active() || value == null) return Set.of();
        Origin origin = current.derived.get(value);
        if (origin != null) return origin.lines();
        Set<Integer> labels = current.switchLines.get(value);
        if (labels != null) return labels;
        var node = DebugTrace.OriginOf(value);
        return node != null && node.GetTraceLine() > 0 ? Set.of(node.GetTraceLine()) : Set.of();
    }

    /** 记录派生指令关联的原指令、调用点或循环头。一条指令可同时对应多行。 */
    public static void derive(IrValue instruction, String operation, IrValue... inputs) {
        if (!active()) return;
        Set<Integer> refs = new TreeSet<>();
        for (IrValue input : inputs) refs.addAll(lines(input));
        current.derived.put(instruction, new Origin(refs, operation));
        boolean copied = operation.equals("单块内联") || operation.equals("多块内联") || operation.startsWith("展开第 ");
        if (copied && inputs.length > 0 && current.defaultTargets.containsKey(inputs[0]))
            current.defaultTargets.put(instruction, current.defaultTargets.get(inputs[0]));
        if (inputs.length > 0 && (instruction instanceof AllocateInstr || copied)) {
            current.variables.associate(inputs[0], instruction, instruction);
        }
        if (instruction instanceof AllocateInstr && inputs.length > 0) {
            IrValue original = inputs[0];
            if (original instanceof IrGlobalValue || original instanceof IrParameter || original instanceof AllocateInstr)
                current.identifiers.put(instruction, value(original));
            if (original instanceof CallInstr call && operation.equals("内联返回槽"))
                current.identifiers.put(instruction, value(call.GetTargetFunction()) + " 的返回值");
        }
    }

    public static String location(IrValue value) {
        Origin origin = current.derived.get(value);
        String refs = lines(value).stream().map(n -> "L" + n).collect(Collectors.joining("/"));
        if (origin != null) return origin.operation() + (refs.isEmpty() ? "（无直接行号）" : " 关联 " + refs);
        return refs.isEmpty() ? "无直接行号" : refs;
    }

    public static boolean generated(IrValue value) { return active() && current.derived.containsKey(value); }

    public static void section(String phase, String anchor, String title) {
        if (!active()) return;
        current.phase = phase;
        current.sections.add("[" + title + "](#" + anchor + ")");
        current.body.print("\n<a id=\"" + anchor + "\"></a>\n\n## " + title + "\n\n");
    }

    public static void summary(String text) {
        if (active()) current.summary.append(text).append("\n\n");
    }

    public static void write(String text) {
        if (active()) current.body.print(text);
    }

    /** 静态局部变量也在数据段分配。按声明节点查所属函数，同名变量不靠名字或行号区分。 */
    private static Map<Node, String> declarationOwners(IrModule module) {
        Map<Node, String> owners = new IdentityHashMap<>();
        for (IrFunction f : module.GetFunctions()) {
            Node definition = DebugTrace.OriginOf(f);
            if (definition == null) continue;
            Deque<Node> work = new ArrayDeque<>();
            work.push(definition);
            while (!work.isEmpty()) {
                Node node = work.pop();
                if (node instanceof VarDef || node instanceof ConstDef) owners.put(node, value(f));
                else for (Node child : node.GetDebugChildren()) work.push(child);
            }
        }
        return owners;
    }

    /**
     * 原始比较和分支共用 switch 的起始行。用实际比较的常量找对应 case，
     * 将最后一次比较的失败路径关联到 default。没有 case 时只登记入口的直跳。
     */
    private void bindSwitch(Instr instruction) {
        if (!(instruction instanceof BranchInstr || instruction instanceof JumpInstr)
            || !(DebugTrace.OriginOf(instruction) instanceof Stmt stmt)
            || stmt.GetStmtType() != Stmt.StmtType.SwitchStmt) return;
        var labels = stmt.GetSwitchLabels();
        var cases = labels.stream().filter(label -> label.GetTypeString().equals("case")).toList();
        if (instruction instanceof BranchInstr branch && branch.GetCond() instanceof CompareInstr cmp) {
            IrValue test = cmp.GetUseValueList().get(1);
            if (!optimize.IrSupport.isNumber(test)) return;
            int number = optimize.IrSupport.number(test);
            var match = cases.stream().filter(label -> label.GetCaseNumber() == number).findFirst();
            if (match.isEmpty()) return;
            var refs = new TreeSet<>(lines(instruction));
            refs.add(match.get().GetLine());
            switchLines.put(cmp, refs);
            switchLines.put(branch, refs);
            if (match.get() != cases.get(cases.size() - 1)) return;
        } else if (!(instruction instanceof JumpInstr) || !cases.isEmpty() || !defaultOnly.add(stmt)) return;
        for (var label : labels) if (label.GetTypeString().equals("default")) {
            var refs = new TreeSet<>(lines(instruction));
            refs.add(label.GetLine());
            switchLines.put(instruction, refs);
            defaultTargets.put(instruction, label.GetLine());
        }
    }

    /** 返回这条跳转所对应的 default 源码行，其他跳转返回空。 */
    public static Integer defaultLine(Instr instruction) { return current.defaultTargets.get(instruction); }

    /** 在优化器删去声明、参数槽和赋值之前，按对象身份保留它们对应的 C 标识符。 */
    static void bindNames(IrModule module) {
        if (!active()) return;
        current.answers.capture(module, false);
        Map<IrValue, String> ids = current.identifiers;
        Map<Node, String> owners = declarationOwners(module);
        for (IrGlobalValue g : module.GetGlobalValues())
            bindDeclaration(g, owners.getOrDefault(DebugTrace.OriginOf(g), ""));
        for (IrFunction f : module.GetFunctions()) {
            var definition = DebugTrace.OriginOf(f);
            if (definition != null) for (var child : definition.GetDebugChildren()) {
                if (child instanceof FuncFormalParamS params) {
                    var symbols = params.GetFormalParamList();
                    var paramNodes = params.GetDebugChildren().stream().filter(FuncFormalParam.class::isInstance).toList();
                    for (int i = 0; i < Math.min(symbols.size(), f.GetParameterList().size()); i++) {
                        IrParameter parameter = f.GetParameterList().get(i);
                        String name = symbols.get(i).GetSymbolName();
                        ids.put(parameter, name);
                        int line = i < paramNodes.size() ? paramNodes.get(i).GetTraceLine() : definition.GetTraceLine();
                        current.variables.declare(parameter, value(f), name, "形参", line);
                    }
                }
            }
            for (IrBasicBlock block : f.GetBasicBlocks()) for (Instr instr : block.GetInstrList())
                if (instr instanceof AllocateInstr) bindDeclaration(instr, value(f));
            for (IrBasicBlock block : f.GetBasicBlocks()) for (Instr instr : block.GetInstrList()) {
                current.bindSwitch(instr);
                // 调用指令会原地替换实参。提前保存直接读取的局部变量名，不把某个局部名绑定到所有同值的计算上。
                if (instr instanceof CallInstr call) current.originalArguments.put(call, call.GetParamList().stream()
                    .map(arg -> arg instanceof LoadInstr load && load.GetUseValueList().get(0) instanceof AllocateInstr slot
                        ? ids.getOrDefault(slot, "") : "").toList());
                if (instr instanceof LoadInstr) current.variables.associate(instr.GetUseValueList().get(0), instr, instr);
                if (!(instr instanceof StoreInstr)) continue;
                IrValue source = instr.GetUseValueList().get(0), slot = instr.GetUseValueList().get(1);
                if (source instanceof IrParameter && DebugTrace.OriginOf(slot) == definition && ids.containsKey(source))
                    ids.put(slot, ids.get(source));
                if (source instanceof IrParameter && DebugTrace.OriginOf(slot) == definition)
                    current.variables.associate(source, slot, instr);
                // 只给本行直接存入局部变量的计算结果取别名。常量、地址、其他变量的读取不能整体改名。
                if (slot instanceof AllocateInstr && ids.containsKey(slot) && source instanceof Instr
                    && (source instanceof CallInstr || source instanceof AluInstr
                        || source instanceof LoadInstr load && load.GetUseValueList().get(0) instanceof GepInstr)
                    && !Collections.disjoint(lines(instr), lines(source))) ids.putIfAbsent(source, ids.get(slot));
                if (slot instanceof AllocateInstr && source instanceof Instr &&
                    !Collections.disjoint(lines(instr), lines(source))) current.variables.associate(slot, source, instr);
            }
        }
    }

    static void captureOptimized(IrModule module) {
        if (active()) current.answers.capture(module, true);
    }

    private static void bindDeclaration(IrValue value, String owner) {
        var node = DebugTrace.OriginOf(value);
        String name;
        if (node instanceof VarDef v) name = v.GetIdent().GetTokenString();
        else if (node instanceof ConstDef c) name = c.GetIdent().GetTokenString();
        else return;
        current.identifiers.put(value, name);
        String kind = owner.isEmpty() ? "全局数据" : value instanceof IrGlobalValue ? "静态局部变量"
            : value instanceof AllocateInstr a && a.GetTargetType().IsArrayType()
            ? "局部数组" : "局部变量";
        current.variables.declare(value, owner, name, kind, node.GetTraceLine());
    }

    /** 只沿已经发生的优化传播变量与计算值的对应关系。 */
    public static void variableReplacement(IrValue from, IrValue to) {
        current.variables.associate(from, to, from);
    }

    /** 将新插入的读取与被读取的源码对象关联。 */
    public static void variableRead(LoadInstr load) {
        current.variables.associate(load.GetUseValueList().get(0), load, load);
    }

    public static void registerGraph(IrFunction function, RegisterReport report) {
        current.variables.reports.put(functionName(function.GetIrName()), report);
    }

    /** 行号和寄存器用途只取自最终版汇编，避免记录已被窥孔优化删掉的读写。 */
    public static void workingRegisters(String function, String block, Instr instr, long number, String line) {
        RegisterReport report = current.variables.reports.get(functionName(function));
        if (report != null) report.scratch(instr, block, number, line);
    }

    public static void variableLayoutStarted() { current.variables.layoutStarted(); }

    public static void variablePlacement(String function, IrValue value, String place, String savedAt) {
        current.variables.place(functionName(function), value, place, savedAt);
    }

    public static void variableLiveAcross(IrValue value, Instr call) {
        String target = call instanceof CallInstr c ? code(CompilerTrace.value(c.GetTargetFunction())) : "输入输出";
        current.variables.liveAcross(value, target, lines(call));
    }

    public static String functionName(String name) {
        return name.startsWith("@f_") ? name.substring(3) : name.startsWith("@") ? name.substring(1) : name;
    }

    /**
     * 将 call 的原实参名与优化后的实际值按位置配对。局部变量可能在传播后变成更早读出的全局值，
     * 此时同时保留变量名和发生读取的源码行。同一行两次调用得到同名结果时，再用值编号区分。
     * 对同一个值传两次，两个位置仍使用同一名称。
     */
    public static List<String> argumentNames(CallInstr call) {
        List<IrValue> args = call.GetParamList();
        List<String> original = current.originalArguments.getOrDefault(call, List.of());
        List<String> names = new ArrayList<>(args.size());
        Map<String, IrValue> first = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (int i = 0; i < args.size(); i++) {
            IrValue arg = args.get(i);
            String name = value(arg);
            String local = i < original.size() ? original.get(i) : "";
            if (!local.isEmpty() && !local.equals(name)) {
                String from = arg instanceof LoadInstr && !lines(arg).isEmpty()
                    ? location(arg) + " 读取的 " : "当前值为 ";
                name = local + "（" + from + name + "）";
            }
            IrValue previous = first.putIfAbsent(name, arg);
            if (previous != null && previous != arg) ambiguous.add(name);
            names.add(name);
        }
        for (int i = 0; i < args.size(); i++) {
            if (ambiguous.contains(names.get(i)) && args.get(i) instanceof Instr instr) {
                String at = lines(instr).isEmpty() ? "" : location(instr) + "，";
                names.set(i, names.get(i) + "（" + at + "值编号 " + instr.GetIrName() + "）");
            }
        }
        return names;
    }

    /** 显示当前操作数所代表的值。计算表达式受深度限制，避免把整棵计算树反复展开。 */
    public static String value(IrValue v) { return expression(v, 0, true); }
    public static String expression(IrValue v) { return expression(v, 0, false); }

    private static String expression(IrValue v, int depth, boolean allowAlias) {
        if (v == null) return "空值";
        if (v instanceof IrFunction) return functionName(v.GetIrName());
        if (v instanceof IrConstantString s) return "\"" + s.GetStringValue().replace("\n", "\\n") + "\"";
        if (active() && (allowAlias || v instanceof AllocateInstr || !(v instanceof Instr))) {
            String id = current.identifiers.get(v);
            if (id != null) return id;
        }
        if (depth >= 7 || !(v instanceof Instr instr)) return v.GetIrName();
        var args = instr.GetUseValueList();
        if (v instanceof CallInstr call)
            return functionName(call.GetTargetFunction().GetIrName()) + (args.size() == 1 ? "()" : "(…)");
        if (args.isEmpty()) return v.GetIrName();
        String a = expression(args.get(0), depth + 1, true);
        if (v instanceof LoadInstr || v instanceof ExtendInstr || v instanceof TruncInstr) return a;
        if (args.size() < 2) return v.GetIrName();
        String b = expression(args.get(1), depth + 1, true);
        if (v instanceof GepInstr) {
            if (args.get(0) instanceof IrConstantString && b.equals("0")) return a;
            // 下标的方括号已经限定了运算范围，去掉这里多包的一对括号。
            if (b.startsWith("(") && b.endsWith(")")) b = b.substring(1, b.length() - 1);
            return a + "[" + b + "]";
        }
        String op;
        if (v instanceof AluInstr alu) op = switch (alu.GetOpName()) {
            case "add" -> "+"; case "sub" -> "-"; case "mul" -> "*";
            case "sdiv", "udiv" -> "/"; case "srem", "urem" -> "%";
            default -> alu.GetOpName();
        };
        else if (v instanceof CompareInstr cmp) op = switch (cmp.GetCompareOp()) {
            case EQ -> "=="; case NE -> "!="; case SLT, ULT -> "<"; case SLE, ULE -> "<=";
            case SGE, UGE -> ">="; case SGT, UGT -> ">";
        };
        else return v.GetIrName();
        String result = a + " " + op + " " + b;
        return depth == 0 ? result : "(" + result + ")";
    }

    public static String code(String text) { return "`" + text.replace("`", "ˋ") + "`"; }

    /** 内联发生在调用者中，被调函数的答题段也需要保留调用者和替换结果。 */
    public static void inlined(CallInstr call, IrFunction caller, String result) {
        if (!active()) return;
        IrFunction callee = call.GetTargetFunction();
        current.answers.inlined(value(callee), result);
        var actual = call.GetParamList();
        for (int i = 0; i < actual.size(); i++)
            current.variables.inlineParam(callee.GetParameterList().get(i), value(caller), lines(call), value(actual.get(i)));
    }

    /** 记录优化器确实检查过的指令。只有扫描而没有改写时也能查到当时的判定。 */
    public static void inspect(Instr instr, String method, String result) {
        if (active()) current.lineTable.inspect(lines(instr),
            value(instr.GetInBasicBlock().GetIrFunction()), method, result);
    }

    /** 后端在最终排版完成后按指令来源登记目标行号。 */
    public static void targetLine(IrValue instruction, long number, String opcode) {
        if (active()) current.lineTable.machine(lines(instruction), number, opcode);
    }

    public static LineTable.Event event(String topic, String function, String title, Set<Integer> refs,
                                        String details, String answer) {
        return event(topic, function, title, refs, details, answer, null);
    }

    /** 逐行结论和整项结论分开保存，避免将一次跨行变换的所有结论复制到每一行。 */
    public static LineTable.Event event(String topic, String function, String title, Set<Integer> refs,
                                        String details, String answer, Map<Integer, String> byLine) {
        if (!active()) return null;
        CompilerTrace t = current;
        String number = t.phase + ++t.sequence;
        String link = "[" + number + "](#e" + t.sequence + ")";
        t.answers.add(t.phase, topic, functionName(function), refs, link, answer, byLine);
        String where = refs.stream().map(n -> "L" + n).collect(Collectors.joining(" "));
        t.body.print("<a id=\"e" + t.sequence + "\"></a>\n\n### " + number + " · " + topic
            + (function.isEmpty() ? "" : " · `" + function + "`")
            + (where.isEmpty() ? "" : " · " + where) + "\n\n" + title
            + "\n\n````text\n" + details.stripTrailing() + "\n````\n\n");
        // 只有优化阶段与优化后端向逐行表补充方法及动作。基础版保留在原报告中。
        return t.lineTable.new Event(t.phase, t.sequence, topic, function);
    }

    private String header(String status) {
        StringBuilder out = new StringBuilder("# 后端与代码优化追踪 · testfile.txt\n\n");
        out.append("**").append(status).append("**\n\n");
        if (sequence != 0) {
            out.append("`llvm_ir.txt` 和 `mips.txt` 当前选用**优化")
                .append(Setting.OPTIMIZED_OUTPUT ? "后" : "前").append("**版本。以下分别说明优化过程和两版代码的差别。\n\n")
                .append("[按行查编译器方法](line-table.md) · ")
                .append(variables.available() ? "[查变量与寄存器](#variables) · " : "")
                .append(variables.reports.isEmpty() ? "" : "[冲突图与寄存器策略](#conflicts) · ")
                .append("[按源码行查](#source) · [按考点查](#topics) · [按函数查](#functions) · [优化执行统计](#passes)\n\n")
                .append(String.join(" · ", sections)).append("\n\n")
                .append("点击答案旁的编号可核对具体指令。**前** 表示原始代码的翻译，**优** 表示优化变换，**后** 表示优化后的翻译。")
                .append("行号取自语句或表达式的起始位置。内联与展开会关联多个来源，输入值和运行时分支仍取决于题设。\n\n");
        }
        answers.render(out, source, sequence != 0, variables);
        if (sequence != 0) out.append("\n<a id=\"passes\"></a>\n\n## 优化执行统计\n\n").append(summary);
        return out.toString();
    }
}
