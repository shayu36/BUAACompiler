package frontend.ast.exp.recursion;

import error.Error;
import error.ErrorRecorder;
import error.ErrorType;
import frontend.ast.Node;
import frontend.ast.SyntaxType;
import frontend.ast.token.TokenNode;
import frontend.lexer.TokenType;

import java.util.ArrayList;

public class LOrExp extends RecursionNode {
    // LOrExp -> LAndExp | LOrExp '||' LAndExp
    public LOrExp() {
        super(SyntaxType.LOR_EXP);
    }
    
    // 重建用：把单个操作数包成 LOrExp（文法左边必须是 LOrExp）
    public LOrExp(Node node) {
        super(SyntaxType.LOR_EXP);
        this.components.add(node);
    }
    
    // 重建用：把 (左子树, 运算符, 操作数) 组成新 LOrExp
    public LOrExp(Node node1, Node node2, Node node3) {
        super(SyntaxType.LOR_EXP);
        this.components.add(node1);
        this.components.add(node2);
        this.components.add(node3);
    }
    
    /*
     * 原文法（左递归，不能直接写成递归下降）：
     *     LOrExp → LAndExp | LOrExp '||' LAndExp
     * 改写（平铺形式，消掉左递归）：
     *     LOrExp → LAndExp { '||' LAndExp }
     * 平铺得到 nodeList = [LAndExp, '||', LAndExp, '||', ...]，
     * 再由 HandleRecursion 重建成左结合树 ((a || b) || c)。
     */
    @Override
    public void Parse() {
        // LAndExp
        AddNodeList(new LAndExp());
        while (GetCurrentTokenType().equals(TokenType.OR)) {
            // ||
            AddNodeList(new TokenNode());
            // LAndExp
            AddNodeList(new LAndExp());
        }
        HandleRecursion(LOrExp::new, LOrExp::new);
    }
    
    @Override
    public String GetExpType() {
        String type = GetOperandType();
        return "INT".equals(type) || "CHAR".equals(type) ? "INT" : type;
    }

    // 穿过没有逻辑运算符的包装节点，取得操作数原类型；实际 && 或 || 的结果为 INT。
    // 不能直接调用子节点 GetExpType()，否则单个 CHAR 会提前被视为 INT。
    public String GetOperandType() {
        if (components.size() == 1) {
            return ((LAndExp) components.get(0)).GetOperandType();
        }
        
        LOrExp left = (LOrExp) components.get(0);
        LAndExp right = (LAndExp) components.get(2);
        String leftType = left.GetOperandType();
        String rightType = right.GetOperandType();
        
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

    public ArrayList<LAndExp> GetLAndExpList() {
        ArrayList<LAndExp> landExpList = new ArrayList<>();
        for (int i = 0; i < this.nodeList.size(); i += 2) {
            landExpList.add((LAndExp) this.nodeList.get(i));
        }
        return landExpList;
    }
}
