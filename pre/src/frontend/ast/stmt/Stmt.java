package frontend.ast.stmt;

import error.Error;
import error.ErrorRecorder;
import error.ErrorType;
import frontend.ast.Node;
import frontend.ast.SyntaxType;
import frontend.ast.block.Block;
import frontend.ast.exp.Cond;
import frontend.ast.exp.Exp;
import frontend.ast.exp.LVal;
import frontend.ast.token.StringConst;
import frontend.ast.token.TokenNode;
import frontend.lexer.TokenType;
import midend.symbol.Symbol;
import midend.symbol.SymbolManger;
import midend.symbol.SymbolType;
import utils.DebugTrace;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

public class Stmt extends Node {
    // Stmt -> LVal '=' Exp ';'
    //      | [ Exp ] ';'
    //      | Block
    //      | 'if' '(' Cond ')' Stmt [ 'else' Stmt ]
    //      | 'while' '(' Cond ')' Stmt
    //      | 'switch' '(' Exp ')' '{' { CaseStmt } '}'
    //      | 'break' ';'
    //      | 'continue' ';'
    //      | 'return' [ Exp ] ';'
    //      | 'printf' '(' StringConst { ',' Exp } ')' ';'
    private final Map<Integer, Integer> caseNumberList = new HashMap<>();
    private StmtType stmtType;
    private Cond ifCondition;
    private Stmt thenBranch;
    private Stmt elseBranch;
    private int defaultCount = 0;
    
    public Stmt() {
        super(SyntaxType.STMT);
    }
    
    @Override
    public void Parse() {
        switch (GetCurrentTokenType()) {
            case LBRACE -> this.ParseBlockStmt();
            case IFTK -> this.ParseIfStmt();
            case WHILETK -> this.ParseWhileStmt();
            case SWITCHTK -> this.ParseSwitchStmt();
            case BREAKTK -> this.ParseBreakStmt();
            case CONTINUETK -> this.ParseContinueStmt();
            case RETURNTK -> this.ParseReturnStmt();
            case PRINTFTK -> this.ParsePrintStmt();
            case SEMICN -> this.ParseExpStmt();
            default -> {
                boolean isAssignment = Speculate(() -> {
                    new Exp().ParseWithTrace();
                    return GetCurrentTokenType() == TokenType.ASSIGN;
                });
                if (isAssignment) {
                    this.AssignStmt();
                } else {
                    this.ParseExpStmt();
                }
            }
        }
    }

    // Block
    private void ParseBlockStmt() {
        this.stmtType = StmtType.BlockStmt;
        AddNode(new Block());
    }
    
    private void ParseIfStmt() {
        // 'if' '(' Cond ')' Stmt [ 'else' Stmt ]
        this.stmtType = StmtType.IfStmt;
        AddNode(new TokenNode());//if
        AddNode(new TokenNode());//(
        this.ifCondition = new Cond();
        AddNode(this.ifCondition);
        if (GetCurrentTokenType().equals(TokenType.RPARENT)) {
            AddNode(new TokenNode());//)
        } else {
            AddMissRParentError();
        }
        this.thenBranch = new Stmt();
        AddNode(this.thenBranch);
        if (GetCurrentTokenType().equals(TokenType.ELSETK)) {
            AddNode(new TokenNode());//else
            this.elseBranch = new Stmt();
            AddNode(this.elseBranch);
        }
    }
    
    private void ParseWhileStmt() {
        // 'while' '(' Cond ')' Stmt
        this.stmtType = StmtType.WhileStmt;
        AddNode(new TokenNode());//while
        AddNode(new TokenNode());//(
        AddNode(new Cond());
        if (GetCurrentTokenType().equals(TokenType.RPARENT)) {
            AddNode(new TokenNode());//)
        } else {
            AddMissRParentError();
        }
        AddNode(new Stmt());
    }
    
    private void ParseSwitchStmt() {
        // 'switch' '(' Exp ')' '{' { CaseStmt } '}'
        this.stmtType = StmtType.SwitchStmt;
        AddNode(new TokenNode());//switch
        AddNode(new TokenNode());//(
        AddNode(new Exp());
        if (GetCurrentTokenType().equals(TokenType.RPARENT)) {
            AddNode(new TokenNode());//)
        } else {
            AddMissRParentError();
        }
        AddNode(new TokenNode());//{
        while (!GetCurrentTokenType().equals(TokenType.RBRACE)) {
            AddNode(new CaseStmt());
        }
        AddNode(new TokenNode());//}
    }
    
    // 'break' ';'
    private void ParseBreakStmt() {
        this.stmtType = StmtType.BreakStmt;
        AddNode(new TokenNode());//break
        if (GetCurrentTokenType().equals(TokenType.SEMICN)) {
            AddNode(new TokenNode());//;
        } else {
            AddMissSemicnError();
        }
    }
    
    // 'continue' ';'
    private void ParseContinueStmt() {
        this.stmtType = StmtType.ContinueStmt;
        AddNode(new TokenNode());//continue
        if (GetCurrentTokenType().equals(TokenType.SEMICN)) {
            AddNode(new TokenNode());//;
        } else {
            AddMissSemicnError();
        }
    }
    
    private void ParseReturnStmt() {
        // 'return' [Exp] ';'
        this.stmtType = StmtType.ReturnStmt;
        TokenNode returnToken = new TokenNode();
        AddNode(returnToken);//return
        if (CanStartExp()) {
            AddNode(new Exp());
        }
        if (GetCurrentTokenType().equals(TokenType.SEMICN)) {
            AddNode(new TokenNode());//;
        } else {
            AddMissSemicnError();
        }
    }
    
    private void ParsePrintStmt() {
        // 'printf' '(' StringConst { ',' Exp } ')' ';'
        this.stmtType = StmtType.PrintStmt;
        AddNode(new TokenNode());//printf
        AddNode(new TokenNode());//(
        AddNode(new StringConst());
        while (GetCurrentTokenType().equals(TokenType.COMMA)) {
            AddNode(new TokenNode());//,
            AddNode(new Exp());
        }
        if (GetCurrentTokenType().equals(TokenType.RPARENT)) {
            AddNode(new TokenNode());//)
        } else {
            AddMissRParentError();
        }
        if (GetCurrentTokenType().equals(TokenType.SEMICN)) {
            AddNode(new TokenNode());//;
        } else {
            AddMissSemicnError();
        }
    }
    
    private void ParseExpStmt() {
        this.stmtType = StmtType.ExpStmt;
        if (CanStartExp()) {
            AddNode(new Exp());
        }
        if (GetCurrentTokenType().equals(TokenType.SEMICN)) {
            AddNode(new TokenNode());
        } else {
            AddMissSemicnError();
        }
    }
    
    private void AssignStmt() {
        this.stmtType = StmtType.AssignStmt;
        AddNode(new LVal());
        AddNode(new TokenNode());
        AddNode(new Exp());
        if (GetCurrentTokenType().equals(TokenType.SEMICN)) {
            AddNode(new TokenNode());
        } else {
            AddMissSemicnError();
        }
    }
    
    @Override
    public void Visit() {
        DebugTrace.Run("SEM", this, "语句 " + stmtType, this::VisitBody);
    }
    
    private void VisitBody() {
        if (stmtType == StmtType.AssignStmt) {
            LVal lval = (LVal) components.get(0);
            Exp exp = (Exp) components.get(2);
            lval.Visit();
            exp.Visit();
            String rightType = exp.GetExpType();
            Symbol symbol = lval.GetBoundSymbol();
            if (symbol == null) {
                return;
            }
            String leftType = lval.GetExpType();
            SymbolType symbolType = symbol.GetSymbolType();
            DebugTrace.Semantic(this, "赋值检查，声明类型=" + symbolType + "，右侧类型=" + rightType +
                "，左值可修改=" + !symbolType.IsConst());
            int line = lval.GetIdent().GetTokenLine();
            if (symbolType.IsConst()) {
                ErrorRecorder.AddError(new Error(
                    ErrorType.CHANGE_CONST_VALUE,
                    line
                ));
            } else if (!"ERROR".equals(leftType) && !"ERROR".equals(rightType) &&
                !leftType.equals(rightType)) {
                ErrorRecorder.AddError(new Error(
                    ErrorType.FUNC_PARAM_TYPE_NOT_MATCH,
                    line
                ));
            }
        } else if (stmtType == StmtType.ExpStmt) {
            if (!components.isEmpty() && components.get(0) instanceof Exp exp) {
                exp.Visit();
                exp.GetExpType();//目的是检查是否存在类型不匹配的问题
            }
        } else if (stmtType == StmtType.BlockStmt) {
            SymbolManger.CreateSonSymbolTable();
            for (Node component : components) {
                component.Visit();
            }
            SymbolManger.GoToFatherTable();
        } else if (stmtType == StmtType.IfStmt) {
            for (Node component : components) {
                component.Visit();
            }
            //Cond必须是int类型
            CheckConditionType(
                GetIfStmtCond(),
                ((TokenNode) components.get(0)).GetTokenLine()
            );
        } else if (stmtType == StmtType.WhileStmt) {
            SymbolManger.EnterWhileBlock();
            for (Node component : components) {
                component.Visit();
            }
            CheckConditionType(
                (Cond) components.get(2),
                ((TokenNode) components.get(0)).GetTokenLine()
            );
            SymbolManger.LeaveWhileBlock();
        } else if (stmtType == StmtType.SwitchStmt) {
            SymbolManger.EnterSwitchBlock();
            // switchType 等循环里 Exp 完成符号绑定后再取，
            // 否则变量表达式取到 "ERROR"，类型检查永远不触发
            String switchType = "ERROR";
            for (Node component : components) {
                if (component instanceof CaseStmt caseStmt) {
                    if (caseStmt.GetTypeString().equals("case")) {
                        //switch 是 INT，case 必须是 INT
                        //switch 是 CHAR，case 必须是 CHAR
                        //switch 是 ERROR，不重复报告 e
                        //switch 是数组或 VOID_FUNC，报告 e
                        boolean switchIsBasic = "INT".equals(switchType) ||
                            "CHAR".equals(switchType);
                        boolean caseTypeMismatch = switchIsBasic &&
                            (("INT".equals(switchType)) != caseStmt.NumberisInt());
                        if ((!switchIsBasic && !"ERROR".equals(switchType)) ||
                            caseTypeMismatch) {
                            ErrorRecorder.AddError(new Error(
                                ErrorType.FUNC_PARAM_TYPE_NOT_MATCH,
                                caseStmt.GetLine()
                            ));
                        }
                        int caseNumber = caseStmt.GetCaseNumber();
                        if (caseNumberList.containsKey(caseNumber)) {
                            ErrorRecorder.AddError(new Error(
                                ErrorType.CASE_DEFAULT_REDEFINE, caseStmt.GetLine()
                            ));
                        } else {
                            caseNumberList.put(caseNumber, caseStmt.GetLine());
                        }
                    } else {
                        if (defaultCount == 1) {
                            ErrorRecorder.AddError(new Error(
                                ErrorType.CASE_DEFAULT_REDEFINE, caseStmt.GetLine()
                            ));
                        } else {
                            defaultCount++;
                        }
                    }
                    caseStmt.Visit();
                } else {
                    if (component instanceof Exp exp) {
                        exp.Visit();
                        switchType = exp.GetExpType();
                    } else {
                        component.Visit();
                    }
                }
            }
            SymbolManger.LeaveSwitchBlock();
        } else if (stmtType == StmtType.BreakStmt) {
            if (!SymbolManger.GetIsinWhile() && !SymbolManger.GetIsinSwitch()) {
                TokenNode tokenNode = (TokenNode) components.get(0);//break
                ErrorRecorder.AddError(new Error(
                    ErrorType.BREAK_OR_CONTINUE_IN_NOT_LOOP,
                    tokenNode.GetTokenLine()
                ));
            }
        } else if (stmtType == StmtType.ContinueStmt) {
            if (!SymbolManger.GetIsinWhile()) {
                TokenNode tokenNode = (TokenNode) components.get(0);
                ErrorRecorder.AddError(new Error(
                    ErrorType.BREAK_OR_CONTINUE_IN_NOT_LOOP,
                    tokenNode.GetTokenLine()
                ));
            }
        } else if (stmtType == StmtType.ReturnStmt) {
            for (Node component : components) {
                component.Visit();
            }
            TokenNode returnToken = (TokenNode) components.get(0);
            //return Exp;的情况
            if (ReturnStmtHaveExp()) {
                Exp returnExp = GetReturnStmtExp();
                String functionType = SymbolManger.GetFuncType();//当前函数的返回类型
                //return void报错
                if (functionType.equals("void")) {
                    ErrorRecorder.AddError(new Error(
                        ErrorType.RETURN_NOT_MATCH,
                        returnToken.GetTokenLine()
                    ));
                }  //return 不匹配报错
                else {
                    String expectedType = functionType.equals("int") ? "INT" : "CHAR";
                    String actualType = returnExp.GetExpType();
                    DebugTrace.Semantic(this, "返回类型：期望 " + expectedType + "，实际 " + actualType);
                    if (!expectedType.equals(actualType) && !"ERROR".equals(actualType)) {
                        ErrorRecorder.AddError(new Error(
                            ErrorType.FUNC_PARAM_TYPE_NOT_MATCH,
                            returnToken.GetTokenLine()
                        ));
                    }
                }
            }
            //return ;的情况
            else if (!SymbolManger.GetFuncType().equals("void")) {
                ErrorRecorder.AddError(new Error(
                    ErrorType.FUNC_PARAM_TYPE_NOT_MATCH,
                    returnToken.GetTokenLine()
                ));
            }
        } else if (stmtType == StmtType.PrintStmt) {
            String formatString = ((StringConst) (components.get(2))).GetTokenString();
            ArrayList<String> typeList = new ArrayList<>();
            for (int i = 0; i + 1 < formatString.length(); i++) {
                if (formatString.charAt(i) == '%' && formatString.charAt(i + 1) == 'd') {
                    typeList.add("INT");
                    i++;
                } else if (formatString.charAt(i) == '%' && formatString.charAt(i + 1) == 'c') {
                    typeList.add("CHAR");
                    i++;
                } else if (formatString.charAt(i) == '%' && formatString.charAt(i + 1) == 's') {
                    typeList.add("CHAR_ARRAY");
                    i++;
                }
            }
            
            int realParameterCount = 0;
            for (Node component : components) {
                if (component instanceof Exp exp) {
                    exp.Visit();
                    String expType = exp.GetExpType();
                    if (realParameterCount < typeList.size()) {
                        DebugTrace.Semantic(exp, "printf 参数 " + (realParameterCount + 1) +
                            "：期望 " + typeList.get(realParameterCount) + "，实际 " + expType);
                    }
                    if (realParameterCount < typeList.size() &&
                        !"ERROR".equals(expType) &&
                        !expType.equals(typeList.get(realParameterCount))) {
                        TokenNode printToken = (TokenNode) components.get(0);
                        ErrorRecorder.AddError(new Error(
                            ErrorType.FUNC_PARAM_TYPE_NOT_MATCH,
                            printToken.GetTokenLine()
                        ));
                    }
                    realParameterCount++;
                }
            }
            if (realParameterCount != typeList.size()) {
                TokenNode printToken = (TokenNode) components.get(0);
                ErrorRecorder.AddError(new Error(
                    ErrorType.PRINTF_NOT_MATCH,
                    printToken.GetTokenLine()
                ));
            }
        } else {
            for (Node component : components) {
                component.Visit();
            }
        }
    }
    
    private void CheckConditionType(Cond cond, int line) {
        String conditionType = cond.GetExpType();
        DebugTrace.Semantic(cond, "条件类型：期望 INT，实际 " + conditionType);
        if (!"INT".equals(conditionType) && !"ERROR".equals(conditionType)) {
            ErrorRecorder.AddError(new Error(
                ErrorType.FUNC_PARAM_TYPE_NOT_MATCH,
                line
            ));
        }
    }
    
    public StmtType GetStmtType() {
        return this.stmtType;
    }
    
    // ===== VisitorStmt 用的 getter =====
    
    public Block GetBlockStmtBlock() {
        return (Block) this.components.get(0);
    }
    
    public Cond GetIfStmtCond() {
        return this.ifCondition;
    }
    
    public Stmt GetIfStmtIfStmt() {
        return this.thenBranch;
    }
    
    public boolean IfStmtHaveElse() {
        return this.elseBranch != null;
    }
    
    public Stmt GetIfStmtElseStmt() {
        return this.elseBranch;
    }
    
    public Cond GetWhileStmtCond() {
        return (Cond) this.components.get(2);
    }
    
    public Stmt GetWhileStmtStmt() {
        return (Stmt) this.components.get(4);
    }
    
    public Exp GetSwitchStmtExp() {
        return (Exp) this.components.get(2);
    }
    
    // case 和 default 共用源码顺序，贯穿执行与作用域遍历都必须保留此顺序。
    public ArrayList<CaseStmt> GetSwitchLabels() {
        ArrayList<CaseStmt> labels = new ArrayList<>();
        for (Node component : this.components) {
            if (component instanceof CaseStmt caseStmt) {
                labels.add(caseStmt);
            }
        }
        return labels;
    }
    
    public CaseStmt GetDefaultStmt() {
        for (Node component : this.components) {
            if (component instanceof CaseStmt caseStmt && caseStmt.GetTypeString().equals("default")) {
                return caseStmt;
            }
        }
        return null;
    }
    
    public boolean HaveDefault() {
        return GetDefaultStmt() != null;
    }
    
    public LVal GetAssignStmtLVal() {
        return (LVal) this.components.get(0);
    }

    public Exp GetAssignStmtExp() {
        return (Exp) this.components.get(2);
    }
    
    public boolean ReturnStmtHaveExp() {
        return this.components.size() > 1 && this.components.get(1) instanceof Exp;
    }
    
    public Exp GetReturnStmtExp() {
        return (Exp) this.components.get(1);
    }
    
    public boolean ExpStmtHaveExp() {
        return this.components.get(0) instanceof Exp;
    }
    
    public Exp GetExpStmtExp() {
        return (Exp) this.components.get(0);
    }
    
    public StringConst GetPrintStmtStringConst() {
        return (StringConst) this.components.get(2);
    }
    
    public ArrayList<Exp> GetPrintStmtExpList() {
        ArrayList<Exp> expList = new ArrayList<>();
        for (Node component : this.components) {
            if (component instanceof Exp exp) {
                expList.add(exp);
            }
        }
        return expList;
    }
    
    public enum StmtType {
        BlockStmt,
        IfStmt,
        WhileStmt,
        SwitchStmt,
        AssignStmt,
        ReturnStmt,
        ExpStmt,
        BreakStmt,
        ContinueStmt,
        PrintStmt,
    }
}
