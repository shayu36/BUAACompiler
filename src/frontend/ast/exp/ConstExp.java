package frontend.ast.exp;

import error.Error;
import error.ErrorRecorder;
import error.ErrorType;
import frontend.ast.SyntaxType;
import frontend.ast.exp.recursion.AddExp;
import utils.DebugTrace;

public class ConstExp extends ComputeExp {
    // ConstExp -> AddExp
    public ConstExp() {
        super(SyntaxType.CONST_EXP);
    }

    @Override
    public void Parse() {
        AddNode(new AddExp());
    }

    @Override
    public void Compute() {
        // 递归进行计算
        AddExp addExp = (AddExp) this.components.get(0);
        addExp.Compute();
        // 设置相应的属性
        this.isConst = addExp.GetIsConst();
        this.value = addExp.GetValue();
    }
    
    @Override
    public String GetExpType() {
        return ((AddExp) components.get(0)).GetExpType();
    }

    /**
     * 在 Visit() 绑定表达式中的名字后，检查数组长度类型并求值。
     * declarationLine 是数组名所在行，用于记录长度类型错误 e。
     * 长度表达式已有其他错误时，保留已有诊断。出错时用 0 占位，供后续语义分析保留数组维度。
     */
    public int ComputeArrayLength(int declarationLine) {
        String type = GetExpType();
        DebugTrace.Semantic(this, "数组长度类型：期望 INT，实际 " + type);
        if ("ERROR".equals(type)) {
            return 0;
        }
        if (!"INT".equals(type)) {
            ErrorRecorder.AddError(new Error(ErrorType.FUNC_PARAM_TYPE_NOT_MATCH, declarationLine));
            return 0;
        }
        Compute();
        return GetValue();
    }
}
