package frontend.ast.exp;

import error.Error;
import error.ErrorRecorder;
import error.ErrorType;
import frontend.ast.SyntaxType;
import frontend.ast.token.Ident;
import frontend.ast.token.TokenNode;
import frontend.lexer.TokenType;
import midend.symbol.FuncSymbol;
import midend.symbol.Symbol;
import midend.symbol.SymbolManger;
import midend.symbol.SymbolType;
import midend.symbol.ValueSymbol;
import utils.DebugTrace;

import java.util.ArrayList;

public class LVal extends ComputeExp {
    // LVal -> Ident [ '[' Exp ']' ]
    // Keep the declaration visible at this use, before later declarations enter the table.
    private Symbol boundSymbol;
    private boolean invalidIndex;

    public LVal() {
        super(SyntaxType.LVAL_EXP);
    }

    public Symbol GetBoundSymbol() {
        return this.boundSymbol;
    }
    
    @Override
    public void Parse() {
        // Ident
        AddNode(new Ident());
        // [ Exp ]
        if (GetCurrentTokenType().equals(TokenType.LBRACK)) {
            AddNode(new TokenNode());//[
            AddNode(new Exp());
            if (GetCurrentTokenType().equals(TokenType.RBRACK)) {
                AddNode(new TokenNode());//]
            } else {
                AddMissRBrackError();
            }
        }
    }
    
    @Override
    public void Visit() {
        super.Visit();
        this.invalidIndex = false;
        
        Ident ident = GetIdent();
        String name = ident.GetTokenString();
        this.boundSymbol = SymbolManger.GetSymbol(name);
        Symbol symbol = this.boundSymbol;
        DebugTrace.Binding(this, symbol, SymbolManger.GetCurrentScopeId());
        if (symbol == null) {
            ErrorRecorder.AddError(new Error(ErrorType.NAME_UNDEFINED, ident.GetTokenLine()));
            return;
        }
        
        Exp index = GetExp();
        if (index == null) {
            if (symbol instanceof FuncSymbol) {
                ErrorRecorder.AddError(new Error(ErrorType.FUNC_PARAM_TYPE_NOT_MATCH, ident.GetTokenLine()));
            }
            return;
        }
        
        SymbolType symbolType = symbol.GetSymbolType();
        boolean isArray = switch (symbolType) {
            case INT_ARRAY, CONST_INT_ARRAY, STATIC_INT_ARRAY,
                 CHAR_ARRAY, CONST_CHAR_ARRAY, STATIC_CHAR_ARRAY -> true;
            default -> false;
        };
        if (!isArray) {
            this.invalidIndex = true;
            ErrorRecorder.AddError(new Error(
                ErrorType.FUNC_PARAM_TYPE_NOT_MATCH,
                ident.GetTokenLine()
            ));
            return;
        }
        
        String indexType = index.GetExpType();
        this.invalidIndex = !"INT".equals(indexType);
        if (this.invalidIndex && !"ERROR".equals(indexType)) {
            ErrorRecorder.AddError(new Error(
                ErrorType.FUNC_PARAM_TYPE_NOT_MATCH,
                ident.GetTokenLine()
            ));
        }
    }
    
    @Override
    public void Compute() {
        Symbol symbol = this.boundSymbol;

        if (!this.invalidIndex && symbol instanceof ValueSymbol valueSymbol && valueSymbol.IsConst()) {
            // 普通常量
            if (this.components.size() == 1) {
                this.isConst = true;
                this.value = valueSymbol.GetInitValueList().get(0);
            }
            // 常量数组元素（下标是常量，语义保证）
            else {
                Exp exp = (Exp) this.components.get(2);
                exp.Compute();
                if (exp.GetIsConst()) {
                    this.isConst = true;
                    int index = exp.GetValue();
                    ArrayList<Integer> initList = valueSymbol.GetInitValueList();
                    this.value = index >= initList.size() ? 0 : initList.get(index);
                }
            }
        }
        // 非常量符号：isConst 保持 false
    }
    
    public Ident GetIdent() {
        return (Ident) this.components.get(0);
    }
    
    public Exp GetExp() {
        return this.components.size() > 1 ? (Exp) this.components.get(2) : null;
    }
    
    @Override
    public String GetExpType() {
        Symbol symbol = this.boundSymbol;
        if (symbol == null || this.invalidIndex) {
            return "ERROR";
        }
        
        boolean isArrayElement = components.size() > 1;
        switch (symbol.GetSymbolType()) {
            case INT, CONST_INT, STATIC_INT:
                return isArrayElement ? "ERROR" : "INT";
            case CHAR, CONST_CHAR, STATIC_CHAR:
                return isArrayElement ? "ERROR" : "CHAR";
            case INT_ARRAY, CONST_INT_ARRAY, STATIC_INT_ARRAY:
                return isArrayElement ? "INT" : "INT_ARRAY";
            case CHAR_ARRAY, CONST_CHAR_ARRAY, STATIC_CHAR_ARRAY:
                return isArrayElement ? "CHAR" : "CHAR_ARRAY";
            default:
                return "ERROR";
        }
    }
}
