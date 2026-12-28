import error.ErrorRecorder;
import frontend.FrontEnd;
import midend.MidEnd;
import utils.IOhandler;
import utils.DebugTrace;
import utils.ConsoleView;
import utils.CompilerTrace;

import java.io.IOException;

public class Compiler {
    public static void main(String[] args) throws IOException {
        
        DebugTrace.Phase("START", "");
        String status = "编译中断，以下仅包含本次输入和中断前已执行的步骤";
        try {
            Compile();
            status = ErrorRecorder.HaveNoError() ? "本次编译完成"
                : "源程序有错误，跳过 IR 优化和后端生成。错误位置 " + ErrorRecorder.GetErrorList();
        } catch (RuntimeException | IOException failure) {
            DebugTrace.Failure(failure, "编译入口");
            throw failure;
        } finally {
            CompilerTrace.finish(status);
        }
    }

    private static void Compile() throws IOException {
        IOhandler.setIO();
        ConsoleView.LoadSource();
        FrontEnd.SetInput();
        DebugTrace.Phase("LEX", "开始词法分析");
        FrontEnd.GenerateTokenList();
        ConsoleView.PrintTokens(FrontEnd.GetTokenList());
        DebugTrace.Phase("PARSE", "词法结束，开始解析");
        FrontEnd.GenerateAstTree();
        ConsoleView.PrintSyntax(FrontEnd.GetAstTree());
        IOhandler.PrintTokenList();
        IOhandler.PrintAstTree();
        DebugTrace.Phase("SEM", "解析结束，开始语义分析与符号绑定");
        MidEnd.GenerateSymbolTable();
        IOhandler.PrintSymbolTable();
        ConsoleView.PrintSemantics();
        ConsoleView.PrintSymbols(MidEnd.GetrootSymbolTable());

        if (ErrorRecorder.HaveNoError()) {
            DebugTrace.Phase("IR", "语义分析结束，开始生成未优化 IR；下面记录编译过程，不是目标程序运行过程");
            MidEnd.GenerateIr();
            ConsoleView.PrintIr(MidEnd.GetIrModule());
        } else {
            DebugTrace.Phase("STOP", "记录到 " + ErrorRecorder.GetErrorList().size() + " 行错误，跳过 IR 和后续生成");
        }
        IOhandler.PrintErrorMessage();
        if (ErrorRecorder.HaveNoError()) {
            DebugTrace.Phase("OUTPUT", "IR 构建结束，开始优化和生成输出");
            IOhandler.PrintOptimizedOutputs();
        }
        DebugTrace.Phase("END", "编译流程结束，错误行数=" + ErrorRecorder.GetErrorList().size());
    }
}
