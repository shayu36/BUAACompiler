import error.ErrorRecorder;
import frontend.FrontEnd;
import midend.MidEnd;
import utils.IOhandler;

import java.io.IOException;

public class Compiler {
    public static void main(String[] args) throws IOException {
        IOhandler.setIO();
        FrontEnd.SetInput();
        FrontEnd.GenerateTokenList();
        IOhandler.PrintTokenList();
        FrontEnd.GenerateAstTree();
        IOhandler.PrintAstTree();

        MidEnd.GenerateSymbolTable();
        IOhandler.PrintSymbolTable();

        if (ErrorRecorder.HaveNoError()) {
            MidEnd.GenerateIr();
        }
        IOhandler.PrintErrorMessage();
        if (ErrorRecorder.HaveNoError()) {
            IOhandler.PrintOptimizedOutputs();
        }
    }
}
