package utils;

import error.Error;
import error.ErrorRecorder;
import frontend.ast.Node;
import frontend.ast.block.Block;
import frontend.ast.exp.ComputeExp;
import frontend.ast.exp.recursion.RecursionNode;
import frontend.ast.stmt.Stmt;
import frontend.ast.token.BasicTokenNode;
import frontend.lexer.Token;
import midend.llvm.IrModule;
import midend.llvm.instr.Instr;
import midend.llvm.value.IrBasicBlock;
import midend.llvm.value.IrFunction;
import midend.llvm.value.IrValue;
import midend.symbol.FuncSymbol;
import midend.symbol.Symbol;
import midend.symbol.SymbolTable;
import midend.symbol.ValueSymbol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** Console-only stage results; IR preserves basic-block order with source annotations. */
public final class ConsoleView {
    private static List<String> source = List.of();
    private static final Set<String> STRUCTURAL = Set.of("CompUnit", "Decl", "VarDecl", "ConstDecl",
        "Block", "BlockItem", "FuncFormalParamS", "FuncRealParamS");
    private static final Set<String> SIMPLE_WRAPPERS = Set.of("Exp", "ConstExp", "Cond", "Number",
        "UnaryOp", "PrimaryExp", "UnaryExp", "InitVal", "ConstInitVal");

    private ConsoleView() { }

    public static void LoadSource() {
        if (!DebugTrace.Enabled()) return;
        try {
            source = Files.readAllLines(Path.of("testfile.txt"), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            System.err.println("无法读取调试视图的源码：" + failure.getMessage());
        }
    }

    public static void PrintTokens(List<Token> tokens) {
        if (!DebugTrace.Show("LEX")) return;
        Map<Integer, List<String>> byLine = new TreeMap<>();
        for (Token token : tokens) {
            Add(byLine, token.GetLineNumber(), token.GetStringValue() + "〔" + token.GetTokenType() + "〕");
        }
        Map<Integer, List<String>> rows = new TreeMap<>();
        byLine.forEach((line, values) -> Add(rows, line, String.join(" ", values)));
        PrintSource("词法结果 · 每个词后标注 token 类别", rows);
    }

    public static void PrintSyntax(Node root) {
        if (!DebugTrace.Show("PARSE")) return;
        Map<Integer, List<String>> rows = new TreeMap<>();
        CollectSyntax(root, false, rows);
        DebugTrace.Recoveries().forEach((line, notes) -> notes.forEach(note -> Add(rows, line, "恢复：" + note)));
        PrintSource("语法结构 · 括号体现实际 AST 的结合顺序", rows);
    }

    private static void CollectSyntax(Node node, boolean covered, Map<Integer, List<String>> rows) {
        String name = node.getClass().getSimpleName();
        boolean key = name.equals("FuncDef") || name.equals("MainFuncDef") || name.equals("VarDef") ||
            name.equals("ConstDef") || name.equals("FuncFormalParam") || name.equals("CaseStmt") ||
            (node instanceof Stmt stmt && stmt.GetStmtType() != Stmt.StmtType.BlockStmt);
        boolean unknown = !(node instanceof BasicTokenNode) && !(node instanceof ComputeExp) &&
            !(node instanceof Block) && !(node instanceof Stmt) && !STRUCTURAL.contains(name) &&
            !SIMPLE_WRAPPERS.contains(name) && !key;
        if (key || (unknown && !covered)) {
            String label = node instanceof Stmt stmt ?
                (stmt.GetStmtType() == null ? "Stmt（未设置语句类型）" : stmt.GetStmtType().name()) : name;
            String description = switch (label) {
                case "VarDef" -> "变量声明";
                case "ConstDef" -> "常量声明";
                case "FuncDef", "MainFuncDef" -> "函数定义";
                case "FuncFormalParam" -> "形参";
                case "AssignStmt" -> "赋值";
                case "ExpStmt" -> "表达式语句";
                case "IfStmt" -> "条件分支";
                case "WhileStmt" -> "循环";
                case "ReturnStmt" -> "返回";
                case "PrintStmt" -> "输出";
                default -> "语法节点";
            };
            Add(rows, node.GetTraceLine(), description + " " + label + " → " + Header(node));
        }
        for (Node child : node.GetDebugChildren()) CollectSyntax(child, covered || key, rows);
    }

    private static String Header(Node node) {
        List<String> parts = new ArrayList<>();
        for (Node child : node.GetDebugChildren()) {
            if (child instanceof Block || child instanceof Stmt) parts.add("{…}");
            else parts.add(Compact(child));
        }
        return String.join(" ", parts);
    }

    private static String Compact(Node node) {
        if (node instanceof BasicTokenNode token) return token.GetTokenString();
        List<Node> children = node.GetDebugChildren();
        String name = node.getClass().getSimpleName();
        if (node instanceof RecursionNode) {
            if (children.size() == 1) return Compact(children.get(0));
            return "(" + children.stream().map(ConsoleView::Compact).collect(Collectors.joining(" ")) + ")";
        }
        if (children.size() == 1 && (SIMPLE_WRAPPERS.contains(name) || name.equals("LVal")))
            return Compact(children.get(0));
        String content = children.stream().map(ConsoleView::Compact).collect(Collectors.joining(" "));
        if (name.equals("PrimaryExp") || name.equals("LVal") || name.equals("FuncRealParamS")) return content;
        if (name.equals("UnaryExp")) return "(" + content + ")";
        return name + "(" + content + ")";
    }

    public static void PrintSemantics() {
        if (!DebugTrace.Show("SEM") && !DebugTrace.Show("ERROR")) return;
        Map<Integer, List<String>> rows = new TreeMap<>();
        if (DebugTrace.Show("SEM")) DebugTrace.Semantics().forEach((line, notes) -> notes.forEach(note -> Add(rows, line, note)));
        for (Error error : ErrorRecorder.GetErrorList()) {
            Add(rows, error.GetLineNumber(), "错误 " + error.GetErrorType() + "：" + ErrorDescription(error));
        }
        PrintSource(DebugTrace.Show("SEM") ? "语义结果 · L 是声明行，S 是作用域" : "错误结果", rows);
    }

    private static String ErrorDescription(Error error) {
        return switch (error.GetErrorType()) {
            case ILLEGAL_SYMBOL -> "非法符号";
            case NAME_REDEFINE -> "同一作用域重复声明";
            case NAME_UNDEFINED -> "名称未定义";
            case FUNC_PARAM_NUM_NOT_MATCH -> "函数参数数量不匹配";
            case FUNC_PARAM_TYPE_NOT_MATCH -> "类型不匹配";
            case RETURN_NOT_MATCH -> "返回值与函数类型不匹配";
            case MISS_RETURN -> "缺少要求的 return";
            case CHANGE_CONST_VALUE -> "尝试修改常量";
            case MISS_SEMICN -> "缺少分号";
            case MISS_RPARENT -> "缺少右圆括号";
            case MISS_RBRACK -> "缺少右方括号";
            case PRINTF_NOT_MATCH -> "printf 占位符与参数数量不匹配";
            case BREAK_OR_CONTINUE_IN_NOT_LOOP -> "break / continue 不在允许的位置";
            case CASE_DEFAULT_REDEFINE -> "case / default 重复";
            default -> error.GetErrorType().name();
        };
    }

    public static void PrintSymbols(SymbolTable root) {
        if (!DebugTrace.Show("SYMBOL")) return;
        System.err.println("\n=== 符号表 · 按父子作用域排列 ===");
        PrintTable(root, 0);
    }

    private static void PrintTable(SymbolTable table, int depth) {
        String indent = "  ".repeat(depth);
        System.err.println(indent + "S" + table.getScopeId() +
            (table.getFatherTable() == null ? "（全局）" : "（父 S" + table.getFatherTable().getScopeId() + "）"));
        for (Symbol symbol : table.GetDebugSymbols()) {
            DebugTrace.Declaration declaration = DebugTrace.DeclarationOf(symbol);
            String extra = "";
            if (symbol instanceof ValueSymbol value) {
                extra = value.getDimension() == 0 ? "" : "，数组长度=" + value.GetDepthList();
                if (symbol.GetSymbolType().IsConst()) extra += "，只读";
            } else if (symbol instanceof FuncSymbol func) {
                extra = "，形参=(" + func.GetFormalParamList().stream()
                    .map(param -> param.GetSymbolName() + ":" + param.GetSymbolType()).collect(Collectors.joining(", ")) + ")";
            }
            System.err.println(indent + "  " + symbol.GetSymbolName() + " : " + symbol.GetSymbolType() +
                "，声明 " + (declaration == null ? "未知" : "L" + declaration.line()) + extra);
        }
        for (SymbolTable child : table.GetDebugChildren()) PrintTable(child, depth + 1);
    }

    public static void PrintIr(IrModule module) {
        if (!DebugTrace.Show("IR")) return;
        System.err.println("\n=== 未优化 IR · 按函数/基本块内顺序排列，L 为来源源码行 ===");
        for (IrValue value : module.GetGlobalValues()) PrintIrValue(value, "全局：" + value, "");
        module.GetStringConstants().stream().sorted(Comparator.comparing(IrValue::GetIrName))
            .forEach(value -> PrintIrValue(value, "字符串：" + value, ""));
        for (IrFunction function : module.GetFunctions()) {
            PrintIrValue(function, "函数 " + function.GetIrName() + "，返回 " + function.GetReturnType(), "");
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                System.err.println("  " + function.GetIrName() + "/" + block.GetIrName() + ":");
                // 来源行只作标注，不能用于重排循环回跳等指令。
                for (Instr instr : block.GetInstrList()) {
                    PrintIrValue(instr, instr.toString(), "    ");
                }
            }
        }
    }

    private static void PrintIrValue(IrValue value, String text, String indent) {
        Node origin = DebugTrace.OriginOf(value);
        int line = origin == null ? 0 : origin.GetTraceLine();
        if (line > 0 && !DebugTrace.ShowLine(line)) return;
        String location = line > 0 ? "L" + line : "无源码行";
        System.err.println(indent + "[" + location + "] " + text);
    }

    private static void Add(Map<Integer, List<String>> rows, int line, String text) {
        rows.computeIfAbsent(line, key -> new ArrayList<>()).add(text);
    }

    private static void PrintSource(String title, Map<Integer, List<String>> rows) {
        System.err.println("\n=== " + title + " ===");
        int width = Math.max(2, Integer.toString(source.size()).length());
        for (int i = 0; i < source.size(); i++) {
            int line = i + 1;
            if (!DebugTrace.ShowLine(line)) continue;
            String code = source.get(i);
            System.err.printf("%" + width + "d | %s%n", line, code);
            int indentEnd = 0;
            while (indentEnd < code.length() && Character.isWhitespace(code.charAt(indentEnd))) indentEnd++;
            String indent = code.substring(0, indentEnd);
            for (String note : rows.getOrDefault(line, List.of()))
                System.err.println(" ".repeat(width) + " | " + indent + "↳ " + note);
        }
        rows.forEach((line, notes) -> {
            if (line <= 0 || line > source.size()) {
                System.err.println("   | 编译器补充 / 无源码行映射");
                for (String note : notes) System.err.println("   |   " + note);
            }
        });
    }
}
