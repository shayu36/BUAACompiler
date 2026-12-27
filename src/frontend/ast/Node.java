package frontend.ast;

import error.Error;
import error.ErrorRecorder;
import error.ErrorType;
import frontend.lexer.Token;
import frontend.lexer.TokenStream;
import frontend.lexer.TokenType;

import java.util.ArrayList;
import java.util.function.Supplier;

public abstract class Node {
    private static TokenStream tokenStream;
    protected final SyntaxType syntaxType;
    protected final ArrayList<Node> components;
    protected boolean printSelf;
    
    public Node(SyntaxType syntaxType) {
        this.syntaxType = syntaxType;
        this.components = new ArrayList<Node>();
        this.printSelf = true;
    }
    
    public static void SetTokenStream(TokenStream tokenStream) {
        Node.tokenStream = tokenStream;
    }
    
    protected void AddNode(Node node) {
        node.Parse();
        this.components.add(node);
    }

    public abstract void Parse();
    
    public void Visit() {
        this.components.forEach(Node::Visit);
    }
    
    public TokenType GetCurrentTokenType() {
        return Node.tokenStream.Peek(0).GetTokenType();
    }
    
    public Token GetCurrentToken() {
        return Node.tokenStream.Peek(0);
    }
    
    public String GetSimpleName() {
        StringBuilder sb = new StringBuilder();
        for (Node component : this.components) {
            sb.append(component.GetSimpleName());
        }
        return sb.toString();
    }
    
    protected boolean CanStartExp() {
        return switch (GetCurrentTokenType()) {
            case IDENFR, INTCON, CHARCON, PLUS, MINU, NOT, LPARENT -> true;
            default -> false;
        };
    }
    
    public void Read() {
        Node.tokenStream.Read();
    }
    
    protected Token Peek(int peekStep) {
        return tokenStream.Peek(peekStep);
    }
    
    protected <T> T Speculate(Supplier<T> probe) {
        TokenStream stream = tokenStream;
        stream.SetBackPoint();
        try {
            return ErrorRecorder.WithoutRecording(probe);
        } finally {
            stream.GoToBackPoint();
        }
    }
    
    protected void AddMissSemicnError() {
        int line = Peek(-1).GetLineNumber();
        ErrorRecorder.AddError(new Error(ErrorType.MISS_SEMICN, line));
    }
    
    protected void AddMissRParentError() {
        int line = Peek(-1).GetLineNumber();
        ErrorRecorder.AddError(new Error(ErrorType.MISS_RPARENT, line));
    }
    
    protected void AddMissRBrackError() {
        int line = Peek(-1).GetLineNumber();
        ErrorRecorder.AddError(new Error(ErrorType.MISS_RBRACK, line));
    }
    
    @Override
    public String toString() {
        StringBuilder stringBuilder = new StringBuilder();
        for (Node node : this.components) {
            stringBuilder.append(node);
            stringBuilder.append("\n");
        }
        
        if (printSelf) {
            stringBuilder.append("<" + this.syntaxType + ">");
        } else {
            if (!stringBuilder.isEmpty() &&
                stringBuilder.charAt(stringBuilder.length() - 1) == '\n') {
                stringBuilder.setLength(stringBuilder.length() - 1);
            }
        }
        
        return stringBuilder.toString();
    }
    
}
