package utils;

import frontend.ast.Node;
import frontend.lexer.Token;
import frontend.lexer.TokenStream;
import midend.llvm.instr.Instr;
import midend.llvm.value.IrValue;
import midend.symbol.Symbol;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

/** Collect source associations without printing traversal events or evaluating AST expressions. */
public final class DebugTrace {
    private static final boolean ENABLED = Boolean.parseBoolean(
        System.getProperty("compiler.debug", Boolean.toString(Setting.DEBUG)));
    private static final String FILTER = System.getProperty("compiler.debug.stage", Setting.DEBUG_STAGE)
        .toUpperCase(Locale.ROOT);
    private static final int LINE = Integer.getInteger("compiler.debug.line", Setting.DEBUG_LINE);
    private static final ArrayDeque<Node> context = new ArrayDeque<>();
    private static final IdentityHashMap<Symbol, Declaration> declarations = new IdentityHashMap<>();
    private static final IdentityHashMap<IrValue, Node> origins = new IdentityHashMap<>();
    private static final Map<Integer, LinkedHashSet<String>> semantics = new TreeMap<>();
    private static final Map<Integer, LinkedHashSet<String>> recoveries = new TreeMap<>();
    private static String phase = "START";
    private static TokenStream parsingStream;
    private static Throwable lastFailure;

    public record Declaration(int scope, int line) { }

    private DebugTrace() { }

    public static boolean Enabled() { return ENABLED; }

    public static boolean Show(String stage) {
        return ENABLED && (FILTER.equals("ALL") || FILTER.equals(stage));
    }

    public static boolean ShowLine(int line) { return LINE == 0 || LINE == line; }

    public static void Phase(String name, String message) {
        phase = name;
        if (ENABLED && (name.equals("STOP") || name.equals("END"))) System.err.println("\n" + message);
    }

    public static String TokenText(Token token) {
        return token.GetTokenType() + "(" + token.GetStringValue()
            .replace("\n", "\\n").replace("\r", "\\r") + ")@L" + token.GetLineNumber();
    }

    public static void Parse(Node node, TokenStream stream, Runnable work) {
        if (!ENABLED) { work.run(); return; }
        parsingStream = stream;
        context.push(node);
        try {
            work.run();
        } catch (RuntimeException | Error failure) {
            Failure(failure, "解析 " + node.getClass().getSimpleName() + "，当前=" + TokenText(stream.Peek(0)));
            throw failure;
        } finally {
            context.pop();
        }
    }

    public static void Run(String stage, Node node, String action, Runnable work) {
        Evaluate(node, action, () -> { work.run(); return null; });
    }

    public static IrValue Value(Node node, String action, Supplier<IrValue> work) {
        return Evaluate(node, action, work);
    }

    private static <T> T Evaluate(Node node, String action, Supplier<T> work) {
        if (!ENABLED && !(CompilerTrace.ENABLED && phase.equals("IR"))) return work.get();
        context.push(node);
        try {
            return work.get();
        } catch (RuntimeException | Error failure) {
            Failure(failure, action + "，源码 L" + node.GetTraceLine());
            throw failure;
        } finally {
            context.pop();
        }
    }

    public static void Declare(Symbol symbol, int scope, int line) {
        if (!ENABLED) return;
        declarations.put(symbol, new Declaration(scope, line));
        Note(semantics, line, "声明 " + symbol.GetSymbolName() + " : " + symbol.GetSymbolType() + "，作用域 S" + scope);
    }

    public static void Binding(Node node, Symbol symbol, int scope) {
        if (!ENABLED) return;
        Declaration declaration = declarations.get(symbol);
        Semantic(node, symbol == null ? "未找到声明：" + node.GetSimpleName() :
            symbol.GetSymbolName() + " : " + symbol.GetSymbolType() + " → " +
                (declaration == null ? "内置声明" : "L" + declaration.line() + "/S" + declaration.scope()) +
                "（本处 S" + scope + "）");
    }

    public static void Semantic(Node node, String message) {
        if (ENABLED) Note(semantics, node.GetTraceLine(), message);
    }

    public static void Recovery(int line, String expected, Token actual) {
        if (ENABLED && parsingStream != null && !parsingStream.IsSpeculating())
            Note(recoveries, line, "缺少 " + expected + "；遇到 " + TokenText(actual) + "，保留该 token 继续解析");
    }

    private static void Note(Map<Integer, LinkedHashSet<String>> notes, int line, String message) {
        notes.computeIfAbsent(line, key -> new LinkedHashSet<>()).add(message);
    }

    public static Map<Integer, LinkedHashSet<String>> Semantics() { return semantics; }
    public static Map<Integer, LinkedHashSet<String>> Recoveries() { return recoveries; }
    public static Declaration DeclarationOf(Symbol symbol) { return declarations.get(symbol); }

    public static void Origin(IrValue value) {
        if ((ENABLED || CompilerTrace.ENABLED) && phase.equals("IR") && !context.isEmpty())
            origins.putIfAbsent(value, context.peek());
    }

    public static Node OriginOf(IrValue value) { return origins.get(value); }

    public static void Failure(Throwable failure, String where) {
        if (ENABLED && lastFailure != failure) {
            System.err.println("\n编译中断 [" + phase + "] " + where + "：" + failure);
            lastFailure = failure;
        }
    }

    // Instr's constructor has not initialized operands yet. Capture only its source node;
    // ConsoleView renders the complete instruction after IR generation has finished.
    public static void Instruction(Instr instr) {
        Origin(instr);
    }
}
