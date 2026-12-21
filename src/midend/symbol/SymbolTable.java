package midend.symbol;

import error.Error;
import error.ErrorRecorder;
import error.ErrorType;
import utils.DebugTrace;

import java.util.ArrayList;
import java.util.Hashtable;

public class SymbolTable {
    private final ArrayList<Symbol> symbolList;//按照声明顺序收集
    private final Hashtable<String, Symbol> symbolTable;//快速找到某个符号的Symbol
    SymbolTable fatherTable;
    private int scopeId;//作用域序号
    private ArrayList<SymbolTable> sonTables;//子作用域
    private int sonIndex;//游标：IR 阶段按序重入子作用域用
    
    SymbolTable(int scopeId, SymbolTable fatherTable) {
        this.scopeId = scopeId;
        this.fatherTable = fatherTable;
        this.sonTables = new ArrayList<>();
        this.symbolTable = new Hashtable<>();
        this.symbolList = new ArrayList<>();
        this.sonIndex = -1;
    }
    
    public void addSymbol(Symbol symbol, int line) {
        if (symbolTable.containsKey(symbol.GetSymbolName())) {
            ErrorRecorder.AddError(new Error(ErrorType.NAME_REDEFINE,line));
        } else {
            this.symbolList.add(symbol);
            symbolTable.put(symbol.GetSymbolName(), symbol);
            DebugTrace.Declare(symbol, scopeId, line);
        }
    }
    
    public void addSonTable(SymbolTable sonSymbolTable) {
        this.sonTables.add(sonSymbolTable);
    }

    public SymbolTable GetNextSonTable() {
        return this.sonTables.get(++sonIndex);
    }
    
    public SymbolTable getFatherTable() {
        return fatherTable;
    }
    
    public Symbol getSymbolInCurrentScope(String name) {
        return symbolTable.get(name);
    }
    
    public int getScopeId() {
        return scopeId;
    }

    public java.util.List<Symbol> GetDebugSymbols() {
        return java.util.Collections.unmodifiableList(symbolList);
    }

    public java.util.List<SymbolTable> GetDebugChildren() {
        // Do not use GetNextSonTable here: that consumes the IR traversal cursor.
        return java.util.Collections.unmodifiableList(sonTables);
    }
    
    @Override
    public String toString() {
        StringBuilder stringBuilder = new StringBuilder();
        for (Symbol symbol : this.symbolList) {
            stringBuilder.append(this.scopeId + " " + symbol + "\n");
        }
        
        for (SymbolTable sonTable : this.sonTables) {
            stringBuilder.append(sonTable.toString());
        }
        
        return stringBuilder.toString();
    }
}
