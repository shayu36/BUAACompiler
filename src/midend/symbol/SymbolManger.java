package midend.symbol;

import midend.llvm.type.IrBaseType;
import midend.llvm.value.IrFunction;

import java.util.ArrayList;
import java.util.List;

public class SymbolManger {
    private static SymbolTable rootSymbolTable;
    private static SymbolTable currentSymbolTable;
    private static int depth;
    private static int whileDepth;
    private static int switchDepth;
    private static String funcReturnType = "";
    private static Boolean inWhile;
    private static Boolean inSwitch;
    
    // 初始化全局作用域
    public static void Init() {
        depth = 1;
        whileDepth = 0;
        switchDepth = 0;
        rootSymbolTable = new SymbolTable(1, null);
        currentSymbolTable = rootSymbolTable;
        inWhile = false;
        inSwitch = false;
    }
    
    // 进入一个新的子作用域
    public static void CreateSonSymbolTable() {
        SymbolTable sonSymbolTable = new SymbolTable(++depth, currentSymbolTable);
        currentSymbolTable.addSonTable(sonSymbolTable);
        currentSymbolTable = sonSymbolTable;
    }
    
    public static void GoToFatherTable() {
        currentSymbolTable = currentSymbolTable.getFatherTable();
    }
    
    public static void GoToSonSymbolTable() {
        currentSymbolTable = currentSymbolTable.GetNextSonTable();
    }
    
    public static void GoBackToRootSymbolTable() {
        currentSymbolTable = rootSymbolTable;
    }

    public static int GetCurrentScopeId() { return currentSymbolTable.getScopeId(); }
    
    public static boolean IsGlobal() {
        return currentSymbolTable == rootSymbolTable;
    }
    
    public static void AddSymbol(Symbol symbol, int line) {
        currentSymbolTable.addSymbol(symbol, line);
    }
    
    public static Symbol GetSymbol(String name) {
        Symbol symbol = GetSymbolInCurrentScope(name);
        if (symbol == null) {
            symbol = GetSymbolFromFather(name);
        }
        if (symbol != null) {
            return symbol;
        }
        return GetIOFunction(name);
    }
    
    private static FuncSymbol GetIOFunction(String name) {
        // 内置函数也保存正式的形参类型，顺序与调用时的实参一一对应。
        return switch (name) {
            case "get_int" -> CreateIOFunction(name, SymbolType.INT_FUNC, IrBaseType.INT32);
            case "get_char" -> CreateIOFunction(name, SymbolType.CHAR_FUNC, IrBaseType.INT8);
            case "get_string" -> CreateIOFunction(name, SymbolType.VOID_FUNC, IrBaseType.VOID,
                new Symbol("buffer", SymbolType.CHAR_ARRAY), new Symbol("max_len", SymbolType.INT));
            case "put_int" -> CreateIOFunction(name, SymbolType.VOID_FUNC, IrBaseType.VOID,
                new Symbol("value", SymbolType.INT));
            case "put_char" -> CreateIOFunction(name, SymbolType.VOID_FUNC, IrBaseType.VOID,
                new Symbol("value", SymbolType.CHAR));
            case "put_string", "put_str" -> CreateIOFunction(name, SymbolType.VOID_FUNC, IrBaseType.VOID,
                new Symbol("str", SymbolType.CHAR_ARRAY));
            default -> null;
        };
    }

    /**
     * 建立内置函数的语义签名和 IR 调用目标。
     * name 是函数名，functionType 是语义返回类型，irReturnType 是相应的 IR 返回类型，
     * formalParams 是按函数原型顺序排列的形参。形参只用于签名检查。
     */
    private static FuncSymbol CreateIOFunction(String name, SymbolType functionType,
                                               IrBaseType irReturnType, Symbol... formalParams) {
        FuncSymbol symbol = new FuncSymbol(name, functionType, new ArrayList<>(List.of(formalParams)));
        // 构造调用目标，模块中的运行库声明仍由 IrModule 统一维护。
        symbol.SetIrValue(new IrFunction("@" + name, irReturnType));
        return symbol;
    }
    
    public static Symbol GetSymbolInCurrentScope(String name) {
        return currentSymbolTable.getSymbolInCurrentScope(name);
    }
    
    public static Symbol GetSymbolFromFather(String name) {
        SymbolTable table = currentSymbolTable.getFatherTable();
        
        while (table != null) {
            Symbol symbol = table.getSymbolInCurrentScope(name);
            
            if (symbol != null) {
                return symbol;
            }
            
            table = table.getFatherTable();
        }
        
        return null;
    }
    
    public static SymbolTable GetrootSymbolTable() {
        return rootSymbolTable;
    }
    
    public static void EnterFunc(String type) {
        funcReturnType = type;
    }
    
    public static void LeaveFunc() {
        funcReturnType = "";
    }
    
    public static String GetFuncType() {
        return funcReturnType;
    }
    
    public static void EnterWhileBlock() {
        whileDepth++;
    }
    
    public static void LeaveWhileBlock() {
        whileDepth--;
    }
    
    public static void EnterSwitchBlock() {
        switchDepth++;
    }
    
    public static void LeaveSwitchBlock() {
        switchDepth--;
    }
    
    public static boolean GetIsinWhile() {
        return whileDepth > 0;
    }
    
    public static boolean GetIsinSwitch() {
        return switchDepth > 0;
    }
}
