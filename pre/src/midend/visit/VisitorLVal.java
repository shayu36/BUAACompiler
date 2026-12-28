package midend.visit;

import frontend.ast.exp.Exp;
import frontend.ast.exp.LVal;
import frontend.ast.token.Ident;
import midend.llvm.constant.IrConstantInt;
import midend.llvm.instr.GepInstr;
import midend.llvm.instr.LoadInstr;
import midend.llvm.type.IrPointerType;
import midend.llvm.value.IrValue;
import midend.symbol.Symbol;
import midend.symbol.SymbolManger;
import midend.symbol.ValueSymbol;
import utils.DebugTrace;

import java.util.ArrayList;

public class VisitorLVal {
    public static IrValue VisitLVal(LVal lval, boolean beAssigned) {
        return beAssigned ? VisitLValForAssign(lval) : VisitLValForValue(lval);
    }
    
    //返回地址
    public static IrValue VisitLValForAssign(LVal lval) {
        return DebugTrace.Value(lval, "取写入地址 " + lval.GetIdent().GetTokenString(), () -> VisitLValForAssignBody(lval));
    }

    private static IrValue VisitLValForAssignBody(LVal lval) {
        ValueSymbol symbol = (ValueSymbol) lval.GetBoundSymbol();
        int dimension = symbol.getDimension();
        if (dimension == 0) {
            return symbol.GetIrValue();
        } else {
            IrValue pointer = symbol.GetIrValue();
            return new GepInstr(pointer, VisitorExp.VisitExp(lval.GetExp()));
        }
    }
    
    //返回值
    public static IrValue VisitLValForValue(LVal lval) {
        return DebugTrace.Value(lval, "读取 " + lval.GetIdent().GetTokenString(), () -> VisitLValForValueBody(lval));
    }

    private static IrValue VisitLValForValueBody(LVal lval) {
        ValueSymbol symbol = (ValueSymbol) lval.GetBoundSymbol();
        int dimension = symbol.getDimension();
        if (dimension == 0) {
            return new LoadInstr(symbol.GetIrValue());
        } else {
            IrValue pointer = symbol.GetIrValue();
            //没带参数 是指针
            if (lval.GetExp() == null) {
                return new GepInstr(pointer, new IrConstantInt(0));
            }
            //带参数 是a[i]
            else {
                IrValue addr = new GepInstr(pointer, VisitorExp.VisitExp(lval.GetExp()));
                return new LoadInstr(addr);
            }
        }
        
    }
}
