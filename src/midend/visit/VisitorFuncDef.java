package midend.visit;

import frontend.ast.block.Block;
import frontend.ast.func.FuncDef;
import frontend.ast.func.FuncFormalParam;
import frontend.ast.func.MainFuncDef;
import midend.llvm.IrBuilder;
import midend.llvm.instr.AllocateInstr;
import midend.llvm.instr.StoreInstr;
import midend.llvm.type.IrBaseType;
import midend.llvm.type.IrPointerType;
import midend.llvm.type.IrType;
import midend.llvm.value.IrFunction;
import midend.llvm.value.IrParameter;
import midend.symbol.*;
import utils.DebugTrace;

import java.util.ArrayList;

public class VisitorFuncDef {
    public static void VisitFuncDef(FuncDef funcDef) {
        DebugTrace.Run("IR", funcDef, "函数 " + funcDef.GetIdent().GetTokenString(), () -> VisitFuncDefBody(funcDef));
    }

    private static void VisitFuncDefBody(FuncDef funcDef) {
        FuncSymbol funcSymbol = (FuncSymbol) SymbolManger.GetSymbol(funcDef.GetIdent().GetTokenString());
        IrFunction irFunction = IrBuilder.GetNewFunctionIr(funcDef.GetIdent().GetTokenString(), GetIrType(funcSymbol.GetSymbolType()));
        funcSymbol.setIrValue(irFunction);
        SymbolManger.GoToSonSymbolTable();
        //加入形参Ir
        ArrayList<Symbol> paramSymbolList = funcSymbol.GetFormalParamList();
        ArrayList<IrParameter> irParameterList = new ArrayList<>();
        for (Symbol symbol : paramSymbolList) {
            IrParameter irParameter = new IrParameter(GetIrType(symbol.GetSymbolType()), IrBuilder.GetLocalVarName());
            irFunction.AddParameter(irParameter);
            irParameterList.add(irParameter);
        }
        for (int i = 0; i < irParameterList.size(); i++) {
            IrParameter irParameter = irParameterList.get(i);
            Symbol symbol = paramSymbolList.get(i);

            // 2026 方案2：数组形参不 alloca——参数本身就是传入的首地址（i32*/i8*）
            if (symbol.GetSymbolType().equals(SymbolType.INT_ARRAY) ||
                symbol.GetSymbolType().equals(SymbolType.CHAR_ARRAY)) {
                ((ValueSymbol) symbol).setIrValue(irParameter);
            } else {
                AllocateInstr allocateInstr = new AllocateInstr(irParameter.GetIrType(), false);
                IrBuilder.AddInstrToEntryBlock(allocateInstr);
                StoreInstr storeInstr = new StoreInstr(irParameter, allocateInstr);
                ((ValueSymbol) symbol).setIrValue(allocateInstr);
            }
        }
        
        // 创建Block的IR
        Block block = funcDef.GetBlock();
        VisitorBlock.VisitBlock(block);
        
        // 检查最后的return
        irFunction.CheckHaveReturn();
        
        SymbolManger.GoToFatherTable();
    }
    
    public static void VisitMainFuncDef(MainFuncDef mainFuncDef) {
        DebugTrace.Run("IR", mainFuncDef, "主函数", () -> VisitMainFuncDefBody(mainFuncDef));
    }

    private static void VisitMainFuncDefBody(MainFuncDef mainFuncDef) {
        IrFunction irFunction=IrBuilder.GetNewFunctionIr("main",IrBaseType.INT32);
        SymbolManger.GoToSonSymbolTable();
        // 创建Block的IR
        Block block = mainFuncDef.GetBlock();
        VisitorBlock.VisitBlock(block);
        
        SymbolManger.GoToFatherTable();
    }
    
    private static IrType GetIrType(SymbolType symbolType) {
        return switch (symbolType) {
            case VOID_FUNC -> IrBaseType.VOID;
            case INT_FUNC, INT -> IrBaseType.INT32;
            case CHAR_FUNC, CHAR -> IrBaseType.INT8;
            case INT_ARRAY -> new IrPointerType(IrBaseType.INT32);
            case CHAR_ARRAY -> new IrPointerType(IrBaseType.INT8);
            default -> throw new RuntimeException("illegal func return type");
        };
    }
}
