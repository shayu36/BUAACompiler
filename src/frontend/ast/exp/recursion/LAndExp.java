package frontend.ast.exp.recursion;

import error.Error;
import error.ErrorRecorder;
import error.ErrorType;
import frontend.ast.Node;
import frontend.ast.SyntaxType;
import frontend.ast.exp.ComputeExp;
import frontend.ast.token.TokenNode;
import frontend.lexer.TokenType;

import java.util.ArrayList;

public class LAndExp extends RecursionNode {
    // LAndExp -> EqExp | LAndExp '&&' EqExp
    public LAndExp() {
        super(SyntaxType.LAND_EXP);
    }

    // 重建用：把单个操作数包成 LAndExp（文法左边必须是 LAndExp）
    public LAndExp(Node node) {
        super(SyntaxType.LAND_EXP);
        this.components.add(node);
    }

    // 重建用：把 (左子树, 运算符, 操作数) 组成新 LAndExp
    public LAndExp(Node node1, Node node2, Node node3) {
        super(SyntaxType.LAND_EXP);
        this.components.add(node1);
        this.components.add(node2);
        this.components.add(node3);
    }

    /*
     * 原文法（左递归，不能直接写成递归下降）：
     *     LAndExp → EqExp | LAndExp '&&' EqExp
     * 改写（平铺形式，消掉左递归）：
     *     LAndExp → EqExp { '&&' EqExp }
     * 平铺得到 nodeList = [EqExp, '&&', EqExp, '&&', ...]，
     * 再由 HandleRecursion 重建成左结合树 ((a && b) && c)。
     */
    @Override
    public void Parse() {
        AddNodeList(new EqExp());
        while(GetCurrentTokenType().equals(TokenType.AND)){
            AddNodeList(new TokenNode());
            AddNodeList(new EqExp());
        }
        HandleRecursion(LAndExp::new, LAndExp::new);
    }
    
    @Override
    public String GetExpType() {
        String type = GetOperandType();
        return "INT".equals(type) || "CHAR".equals(type) ? "INT" : type;
    }

    // 用作逻辑运算的操作数时：没有 && 就保留原类型，实际完成 && 后才变成 INT。
    // 例如 'A' && 'B' 合法，但其结果再 && 'C' 就是 INT 与 CHAR 混用。
    public String GetOperandType() {
        if (components.size() == 1) {
            return ((ComputeExp) components.get(0)).GetExpType();
        }
        
        LAndExp left = (LAndExp) components.get(0);
        ComputeExp right = (ComputeExp) components.get(2);
        String leftType = left.GetOperandType();
        String rightType = right.GetExpType();
        
        if ("ERROR".equals(leftType) || "ERROR".equals(rightType)) {
            return "ERROR";
        }

        boolean leftIsBasic = leftType.equals("INT") || leftType.equals("CHAR");
        boolean rightIsBasic = rightType.equals("INT") || rightType.equals("CHAR");
        if (!leftIsBasic || !rightIsBasic || !leftType.equals(rightType)) {
            TokenNode operator = (TokenNode) components.get(1);
            ErrorRecorder.AddError(
                new Error(
                    ErrorType.FUNC_PARAM_TYPE_NOT_MATCH,
                    operator.GetTokenLine()
                )
            );
            return "ERROR";
        }

        return "INT";
    }

    public ArrayList<EqExp> GetEqExpList() {
        ArrayList<EqExp> eqExpList = new ArrayList<>();
        for (int i = 0; i < this.nodeList.size(); i += 2) {
            eqExpList.add((EqExp) this.nodeList.get(i));
        }
        return eqExpList;
    }
}
