package utils;
import backend.BackEnd;
import error.Error;
import error.ErrorRecorder;
import frontend.FrontEnd;
import frontend.lexer.Token;
import midend.MidEnd;
import midend.llvm.IrModule;
import optimize.OptimizeManager;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;

public class IOhandler {
    private static PushbackInputStream input = null;
    private static FileOutputStream lexerOutputFile = null;
    private static FileOutputStream parserOutputFile = null;
    private static FileOutputStream symbolOutputFile = null;
    private static FileOutputStream llvmInitOutputFile = null;
    private static FileOutputStream llvmPhiOutputFile = null;
    private static FileOutputStream llvmOutputFile = null;
    private static FileOutputStream errorFile = null;
    private static final Path MIPS_OUTPUT = Path.of("mips.txt");

    public static void setIO() throws IOException {
        input = new PushbackInputStream(new FileInputStream("testfile.txt"), 16);
        if (Setting.PRINT_MIPS) {
            Files.deleteIfExists(MIPS_OUTPUT);
        }
        for (String stage : new String[]{"前", "后"}) {
            for (String kind : new String[]{"中间", "目标"}) Files.deleteIfExists(artifactPath(stage, kind));
        }
        if (Setting.PRINT_LEXER) {
            IOhandler.lexerOutputFile = new FileOutputStream("lexer.txt");
        }
        if (Setting.PRINT_PARSER) {
            IOhandler.parserOutputFile = new FileOutputStream("parser.txt");
        }
        if (Setting.PRINT_SYMBOL) {
            IOhandler.symbolOutputFile = new FileOutputStream("symbol.txt");
        }
        if (Setting.PRINT_ERROR) {
            IOhandler.errorFile = new FileOutputStream("error.txt");
        }
        if (Setting.PRINT_LLVM) {
            IOhandler.llvmOutputFile = new FileOutputStream("llvm_ir.txt");
        }
    }

    public static PushbackInputStream GetInput() {
        return input;
    }

    // 文件和控制台共用本次编译生成的文本，分区标题只在控制台显示。
    private static void printResult(FileOutputStream file, boolean console, String title, String text)
        throws IOException {
        if (file != null) {
            file.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (console) {
            System.out.println("========== " + title + " ==========");
            System.out.print(text);
            if (!text.endsWith("\n")) {
                System.out.println();
            }
            System.out.println();
        }
    }

    public static void PrintTokenList() throws IOException {
        boolean console = Setting.CONSOLE && Setting.CONSOLE_LEXER;
        if (lexerOutputFile == null && !console) {
            return;
        }
        StringBuilder text = new StringBuilder();
        for (Token token : FrontEnd.GetTokenList()) {
            text.append(token.GetTokenType()).append(' ').append(token.GetStringValue()).append('\n');
        }
        printResult(lexerOutputFile, console, "词法分析 (lexer.txt)", text.toString());
    }

    public static void PrintAstTree() throws IOException {
        boolean console = Setting.CONSOLE && Setting.CONSOLE_PARSER;
        if (parserOutputFile == null && !console) {
            return;
        }
        printResult(parserOutputFile, console, "语法分析 (parser.txt)", FrontEnd.GetAstTree().toString());
    }

    public static void PrintSymbolTable() throws IOException {
        boolean console = Setting.CONSOLE && Setting.CONSOLE_SYMBOL;
        if (symbolOutputFile == null && !console) {
            return;
        }
        printResult(symbolOutputFile, console, "符号表 (symbol.txt)", MidEnd.GetrootSymbolTable().toString());
    }

    public static void PrintLlvm() throws IOException {
        if (!Setting.PRINT_LLVM) {
            return;
        }
        IrModule irModule = MidEnd.GetIrModule();
        llvmOutputFile.write(irModule.toString().getBytes(StandardCharsets.UTF_8));
    }

    public static void PrintMips() throws IOException {
        if (Setting.PRINT_MIPS) {
            Files.writeString(MIPS_OUTPUT, BackEnd.GenerateMips(MidEnd.GetIrModule()),
                StandardCharsets.UTF_8);
        }
    }

    private static Path artifactPath(String stage, String kind) {
        try {
            return Path.of(Setting.ARTIFACT_PREFIX + "_优化" + stage + kind + "代码.txt");
        } catch (InvalidPathException exception) {
            // Linux's C locale can use ASCII for filenames even with UTF-8 file contents.
            String prefix = kind.equals("中间") ? "llvm_ir" : "mips";
            String suffix = stage.equals("前") ? "before" : "after";
            return Path.of(prefix + "_" + suffix + ".txt");
        }
    }

    public static void PrintOptimizedOutputs() throws IOException {
        IrModule module = MidEnd.GetIrModule();
        String beforeIr = module.toString();
        String beforeMips = Setting.PRINT_MIPS ? BackEnd.GenerateMips(module, false) : "";
        OptimizeManager.optimize(module);
        String afterIr = module.toString();
        String afterMips = Setting.PRINT_MIPS ? BackEnd.GenerateMips(module, true) : "";
        Files.writeString(artifactPath("前", "中间"), beforeIr, StandardCharsets.UTF_8);
        Files.writeString(artifactPath("后", "中间"), afterIr, StandardCharsets.UTF_8);
        String irTitle = Setting.OPTIMIZED_OUTPUT ? "LLVM IR · 优化后" : "LLVM IR · 优化前";
        printResult(llvmOutputFile, Setting.CONSOLE && Setting.CONSOLE_IR,
            irTitle + " (llvm_ir.txt)", Setting.OPTIMIZED_OUTPUT ? afterIr : beforeIr);
        if (Setting.PRINT_MIPS) {
            Files.writeString(artifactPath("前", "目标"), beforeMips, StandardCharsets.UTF_8);
            Files.writeString(artifactPath("后", "目标"), afterMips, StandardCharsets.UTF_8);
            Files.writeString(MIPS_OUTPUT, Setting.OPTIMIZED_OUTPUT ? afterMips : beforeMips, StandardCharsets.UTF_8);
        }
    }

    public static void PrintErrorMessage() throws IOException {
        if (!Setting.PRINT_ERROR) {
            return;
        }
        ArrayList<Error> errorList = ErrorRecorder.GetErrorList();
        for (Error error : errorList) {
            errorFile.write((error + "\n").getBytes(StandardCharsets.UTF_8));
        }
    }
}
