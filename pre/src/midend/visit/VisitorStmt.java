package midend.visit;

import frontend.ast.block.Block;
import frontend.ast.exp.Cond;
import frontend.ast.exp.Exp;
import frontend.ast.exp.LVal;
import frontend.ast.stmt.CaseStmt;
import frontend.ast.stmt.Stmt;
import midend.llvm.IrBuilder;
import midend.llvm.constant.IrConstantChar;
import midend.llvm.constant.IrConstantInt;
import midend.llvm.constant.IrConstantString;
import midend.llvm.instr.*;
import midend.llvm.instr.io.GetCharInstr;
import midend.llvm.instr.io.GetIntInstr;
import midend.llvm.instr.io.GetStringInstr;
import midend.llvm.instr.io.PrintCharInstr;
import midend.llvm.instr.io.PrintIntInstr;
import midend.llvm.instr.io.PrintStrInstr;
import midend.llvm.type.IrBaseType;
import midend.llvm.type.IrPointerType;
import midend.llvm.type.IrType;
import midend.llvm.value.IrBasicBlock;
import midend.llvm.value.IrFunction;
import midend.llvm.value.IrLoop;
import midend.llvm.value.IrValue;
import midend.symbol.FuncSymbol;
import midend.symbol.SymbolManger;
import utils.DebugTrace;

import java.util.ArrayList;

import static midend.llvm.IrBuilder.LoopStackPeek;
import static midend.llvm.IrBuilder.LoopStackPush;

public class VisitorStmt {
    public static void VisitStmt(Stmt stmt) {
        DebugTrace.Run("IR", stmt, "语句 " + stmt.GetStmtType(), () -> VisitStmtBody(stmt));
    }
    
    private static void VisitStmtBody(Stmt stmt) {
        switch (stmt.GetStmtType()) {
            case BlockStmt -> VisitBlockStmt(stmt);
            case ExpStmt -> VisitExpStmt(stmt);
            case AssignStmt -> VisitAssignStmt(stmt);
            case PrintStmt -> VisitPrintStmt(stmt);
            case ReturnStmt -> VisitReturnStmt(stmt);
            case IfStmt -> VisitIfStmt(stmt);
            case WhileStmt -> VisitWhileStmt(stmt);
            case SwitchStmt -> VisitSwitchStmt(stmt);
            case BreakStmt -> VisitBreakStmt(stmt);
            case ContinueStmt -> VisitContinueStmt(stmt);
            default -> System.err.println("illegal stmt type: " + stmt.GetStmtType());
        }
    }

    private static void VisitBlockStmt(Stmt stmt) {
        SymbolManger.GoToSonSymbolTable();
        VisitorBlock.VisitBlock(stmt.GetBlockStmtBlock());
        SymbolManger.GoToFatherTable();
    }
    
    private static void VisitExpStmt(Stmt stmt) {
        if (stmt.ExpStmtHaveExp()) {
            VisitorExp.VisitExp(stmt.GetExpStmtExp());
        }
    }
    
    private static void VisitAssignStmt(Stmt stmt) {
        IrValue addr = VisitorLVal.VisitLValForAssign(stmt.GetAssignStmtLVal());
        IrValue value = VisitorExp.VisitExp(stmt.GetAssignStmtExp());
        new StoreInstr(value, addr);
    }
    
    private static void VisitReturnStmt(Stmt stmt) {
        if (stmt.ReturnStmtHaveExp()) {
            new ReturnInstr(VisitorExp.VisitExp(stmt.GetReturnStmtExp()));
        } else {
            new ReturnInstr(null);
        }
    }
    
    private static void VisitIfStmt(Stmt stmt) {
        Cond cond = stmt.GetIfStmtCond();
        
        IrBasicBlock ifBlock = IrBuilder.GetNewBasicBlockIr();
        IrBasicBlock elseBlock = (stmt.IfStmtHaveElse()) ? IrBuilder.GetNewBasicBlockIr() : null;
        IrBasicBlock followBlock = IrBuilder.GetNewBasicBlockIr();
        if (stmt.IfStmtHaveElse()) {
            VisitorExp.VisitCond(cond, ifBlock, elseBlock);
        } else {
            VisitorExp.VisitCond(cond, ifBlock, followBlock);
        }
        IrBuilder.SetCurrentBasicBlock(ifBlock);
        VisitorStmt.VisitStmt(stmt.GetIfStmtIfStmt());
        if (!IrBuilder.GetCurrentBasicBlock().LastInstrIsTerminator()) {
            new JumpInstr(followBlock);
        }
        if (stmt.IfStmtHaveElse()) {
            IrBuilder.SetCurrentBasicBlock(elseBlock);
            VisitorStmt.VisitStmt(stmt.GetIfStmtElseStmt());
            if (!IrBuilder.GetCurrentBasicBlock().LastInstrIsTerminator()) {
                new JumpInstr(followBlock);
            }
        }
        IrBuilder.SetCurrentBasicBlock(followBlock);
    }
    
    private static void VisitWhileStmt(Stmt stmt) {
        Cond cond = stmt.GetWhileStmtCond();
        IrBasicBlock condBlock = IrBuilder.GetNewBasicBlockIr();
        IrBasicBlock whileBlock = IrBuilder.GetNewBasicBlockIr();
        IrBasicBlock followBlock = IrBuilder.GetNewBasicBlockIr();
        IrBuilder.LoopStackPush(new IrLoop(condBlock, whileBlock, followBlock));
        
        new JumpInstr(condBlock);
        
        IrBuilder.SetCurrentBasicBlock(condBlock);
        VisitorExp.VisitCond(cond, whileBlock, followBlock);
        IrBuilder.SetCurrentBasicBlock(whileBlock);
        VisitorStmt.VisitStmt(stmt.GetWhileStmtStmt());
        if (!IrBuilder.GetCurrentBasicBlock().LastInstrIsTerminator()) {
            new JumpInstr(condBlock);
        }
        IrBuilder.SetCurrentBasicBlock(followBlock);
        IrBuilder.LoopStackPop();
    }
    
    
    private static void VisitSwitchStmt(Stmt stmt) {
        ArrayList<CaseStmt> labels = stmt.GetSwitchLabels();
        ArrayList<Integer> caseIndexes = new ArrayList<>();
        ArrayList<IrBasicBlock> bodies = new ArrayList<>();
        IrBasicBlock defaultBlock = null;
        for (int i = 0; i < labels.size(); i++) {
            IrBasicBlock body = IrBuilder.GetNewBasicBlockIr();
            bodies.add(body);
            if (labels.get(i).GetTypeString().equals("case")) {
                caseIndexes.add(i);
            } else {
                defaultBlock = body;
            }
        }
        ArrayList<IrBasicBlock> cmps = new ArrayList<>();
        for (int i = 0; i < caseIndexes.size() - 1; i++) {
            cmps.add(IrBuilder.GetNewBasicBlockIr());
        }
        IrBasicBlock followBlock = IrBuilder.GetNewBasicBlockIr();
        IrBuilder.LoopStackPush(new IrLoop(null, null, followBlock));
        
        // 选择表达式只求值一次；所有 case 都不匹配时才进入 default。
        IrValue expValue = VisitorExp.VisitExp(stmt.GetSwitchStmtExp());
        IrBasicBlock noMatchBlock = defaultBlock != null ? defaultBlock : followBlock;
        if (caseIndexes.isEmpty()) {
            new JumpInstr(noMatchBlock);
        }
        for (int i = 0; i < caseIndexes.size(); i++) {
            if (i > 0) {
                IrBuilder.SetCurrentBasicBlock(cmps.get(i - 1));
            }
            int labelIndex = caseIndexes.get(i);
            CompareInstr compareInstr = new CompareInstr("==", expValue,
                expValue.GetIrType().IsInt8Type() ?
                    new IrConstantChar(labels.get(labelIndex).GetCaseNumber()) :
                    new IrConstantInt(labels.get(labelIndex).GetCaseNumber()));
            new BranchInstr(compareInstr, bodies.get(labelIndex),
                i < caseIndexes.size() - 1 ? cmps.get(i) : noMatchBlock);
        }
        // 标签体按源码顺序生成，未终止时贯穿到下一个标签（包括 default）。
        for (int i = 0; i < labels.size(); i++) {
            IrBuilder.SetCurrentBasicBlock(bodies.get(i));
            for (Stmt bodyStmt : labels.get(i).GetStmtList()) {
                VisitStmt(bodyStmt);
            }
            if (!IrBuilder.GetCurrentBasicBlock().LastInstrIsTerminator()) {
                new JumpInstr(i < labels.size() - 1 ? bodies.get(i + 1) : followBlock);
            }
        }
        // 收尾
        IrBuilder.SetCurrentBasicBlock(followBlock);
        IrBuilder.LoopStackPop();
    }
    
    private static void VisitBreakStmt(Stmt stmt) {
        new JumpInstr(IrBuilder.LoopStackPeek().GetFollowBlock());
    }
    
    private static void VisitContinueStmt(Stmt stmt) {
        new JumpInstr(IrBuilder.GetCondBlockFromLoopStack());
    }
    
    private static void VisitPrintStmt(Stmt stmt) {
        String formatString = stmt.GetPrintStmtStringConst().GetTokenString();
        ArrayList<Exp> expList = stmt.GetPrintStmtExpList();
        // 先翻译所有实参
        ArrayList<IrValue> argList = new ArrayList<>();
        for (Exp exp : expList) {
            argList.add(VisitorExp.VisitExp(exp));
        }
        
        int expIndex = 0;
        StringBuilder segment = new StringBuilder();
        // 格式串含引号：从 1 遍历到 length-2
        for (int i = 1; i < formatString.length() - 1; i++) {
            char ch = formatString.charAt(i);
            if (ch == '%') {
                // 落地累积的普通字符段
                if (segment.length() > 0) {
                    IrConstantString irConstantString =
                        IrBuilder.GetNewIrConstantString(segment.toString());
                    new PrintStrInstr(new GepInstr(irConstantString, new IrConstantInt(0)));
                    segment.setLength(0);
                }
                i++;
                char spec = formatString.charAt(i);
                IrValue arg = argList.get(expIndex++);
                switch (spec) {
                    case 'd' -> new PrintIntInstr(arg);
                    case 'c' -> new PrintCharInstr(arg);
                    case 's' -> new PrintStrInstr(arg);
                }
            } else if (ch == '\\') {
                // \n 转义：保留原始两字符，交给 IrConstantString 转成 \0A
                segment.append("\\n");
                i++;
            } else {
                segment.append(ch);
            }
        }
        // 剩余普通字符段落一次地
        if (segment.length() > 0) {
            IrConstantString irConstantString =
                IrBuilder.GetNewIrConstantString(segment.toString());
            new PrintStrInstr(new GepInstr(irConstantString, new IrConstantInt(0)));
        }
    }
}

/* IR_VALUE_NOTES_BEGIN
 * IrValue 学习速查：各种 IR 对象代表什么，得到的是数值还是地址，以及如何取值
 *
 * 一、先区分“Java 对象”和“目标程序运行时的值”
 * IrValue 是 IR 值的统一表示，不等于 Java 的 int，也不一定是一个地址。
 * new AluInstr(...) 得到的是描述运算结果的 Java 对象，通常不是立刻算出的整数。
 * 指令通常形如 %v = 某个操作；这个指令对象也代表等号左侧的结果 %v。
 * 指令继承了 IrValue，不代表每条指令都有可供计算使用的结果。
 * 例如 StoreInstr 的类型是 void，DefValue() 为 false，不能把它作为加法操作数。
 *
 * 二、常见对象及结果类型（以下按本项目当前实现）
 *
 * 1. new IrConstantInt(3)
 *    表示整数常量 3，通常为 i32；它是数值，不是地址。
 *    已经确定对象为 IrConstantInt 时，可以调用 GetValue() 取得 Java int。
 *
 * 2. new IrConstantChar('A')
 *    表示字符常量对应的数值，类型为 i8；它是数值，不是地址。
 *    GetValue() 返回字符编码对应的 Java int。
 *
 * 3. new AllocateInstr(T)
 *    结果类型为 T*，表示为一个 T 对象分配的存储地址。
 *    alloca i32 得到 i32*；alloca i8 得到 i8*。
 *    alloca [N x i32] 得到 [N x i32]*，表示整个数组的存储地址。
 *    GetIrType() 返回指针类型 T*；GetTargetType() 返回存储对象的类型 T。
 *    分配空间本身不会给变量写入初值；初始化还需要 StoreInstr。
 *
 * 4. IrGlobalValue
 *    在本项目声明变量时以指针类型创建，表示全局变量或 static 变量的地址。
 *    GetInitializer() 取得的是声明时的初始化描述，不是变量运行时的最新值。
 *
 * 5. new GepInstr(pointer, index)
 *    结果仍然是地址，用来定位数组元素；它不会读取该元素的内容。
 *    本项目中，[N x i32]* 或 i32* 配合下标得到 i32*；char 数组对应 i8*。
 *    下标是元素下标，不需要调用者先手工乘元素字节数。
 *    读取 a[i]：先 gep 得到地址，再 load 得到数值。
 *    写入 a[i]：先 gep 得到地址，再 store 将数值写进去。
 *
 * 6. new LoadInstr(address)
 *    从地址中读取内容。传入 T*，结果类型为 T。
 *    例如传入 i32* 得到 i32 数值；传入 i8* 得到 i8 数值。
 *    一般的 load 是否得到地址，取决于 T 本身是否又是指针类型。
 *
 * 7. new StoreInstr(value, address)
 *    将 value 写入 address 指向的位置，参数顺序是“值在前、地址在后”。
 *    指令类型为 void，没有供后续表达式使用的计算结果。
 *    需要保证 value 的类型与 address 指向的类型匹配。
 *    StoreInstr 本身不会自动补 zext/trunc，也不会自动修改符号绑定。
 *
 * 8. new AluInstr("+", left, right) 等
 *    表示算术结果，是数值，不是写回地址；构造器使用左操作数的类型作为结果类型。
 *    合法的左右操作数应当类型匹配，普通 int 运算是 i32，char 运算是 i8。
 *    它只产生结果；想把结果赋给变量，还要另行生成 store。
 *
 * 9. new CompareInstr("!=", left, right)
 *    比较结果为 i1（0 或 1），不是操作数的 i32/i8，也不是地址。
 *    两个操作数类型须一致；根据 load 结果类型选择零常量，不能用变量的 T* 地址类型判断。
 *    BranchInstr 使用 i1 条件；若比较结果要作为语言中的 int 表达式，
 *    可以用 new ExtendInstr(compare, IrBaseType.INT32) 将它扩展为 i32。
 *    把任意整数变成条件应比较是否非零，不能简单截取最低一位。
 *
 * 10. new ExtendInstr(value, targetType) / new TruncInstr(value, targetType)
 *     得到目标类型的数值，不是地址，也不会修改原来的 value。
 *     本项目 ExtendInstr 生成 zext，TruncInstr 生成 trunc。
 *     例如 i8 -> i32 使用扩展，i32 -> i8 使用截断。
 *     是否允许转换仍由语义规则决定；有转换指令不代表源码允许隐式转换。
 *
 * 11. new CallInstr(function, arguments)
 *     表示一次调用；结果类型由函数返回类型决定。
 *     返回 int 时是 i32，返回 char 时是 i8；返回 void 时没有可用的结果值。
 *     IrFunction 表示被调用的函数本身，CallInstr 才表示这次调用及其结果。
 *
 * 12. GetIntInstr / GetCharInstr / GetStringInstr
 *     前两个分别得到运行时输入的 i32/i8 数值，不是变量的写入地址。
 *     GetStringInstr 接收缓冲区地址并写入内容，类型为 void。
 *     PrintIntInstr、PrintCharInstr、PrintStrInstr 等输出指令也没有计算结果。
 *
 * 13. IrParameter
 *     表示传入函数的参数，其含义取决于类型：i32/i8 是数值，i32* 或 i8* 是地址。
 *     本项目标量形参进入函数后会保存到 alloca 槽中；
 *     数组形参直接把传入的指针保存到 ValueSymbol，不再额外 alloca。
 *
 * 14. IrConstantString
 *     本项目将它表示为全局字符串数组的地址，类型为 [N x i8]*。
 *     通过 GepInstr(string, 0) 得到首字符地址 i8*，用于字符串传参或输出。
 *
 * 15. BranchInstr / JumpInstr / ReturnInstr
 *     它们控制执行流，类型为 void，没有可供算术运算使用的结果。
 *     ReturnInstr 的参数是要返回的值；ReturnInstr 对象本身不是这个值。
 *
 * 三、符号中的 irValue 为什么经常保存地址
 * ValueSymbol.SetIrValue(...) 本身只保存对象，没有强制“必须是地址”的检查。
 * ValueSymbol.GetIrType() 返回所绑定对象的类型；绑定变量地址时得到 T*。
 * 本项目约定：普通局部变量保存 AllocateInstr，全局/static 变量保存 IrGlobalValue，
 * 数组形参保存指针类型的 IrParameter，因此变量符号通常关联其存储位置。
 * 变量赋值时只向这个地址 store，不要把符号的 irValue 换成一次计算得到的数值。
 * FuncSymbol.SetIrValue(...) 保存的是 IrFunction，不是变量地址，也不是调用结果。
 *
 * 四、在 Visitor 中怎样选择地址和值
 * VisitorLVal.VisitLValForAssign(lval)：取得可写入的地址，供 store 使用。
 * VisitorLVal.VisitLValForValue(lval)：标量和数组元素取得 load 后的数值；
 *                                     未带下标的数组名取得首元素地址，供数组传参。
 * VisitLVal(lval, true) 选择地址路径；VisitLVal(lval, false) 选择取值路径。
 * VisitorExp.VisitExp(exp) 通常产生表达式的数值；数组实参也可能产生指针。
 * 所以不能仅根据方法返回类型写着 IrValue，就断定它一定是数值或地址。
 *
 * 五、声明条件的通用写法：if (int a = b) / while (int a = b)
 * 适用于已通过语义检查的 int/char 标量及单个初始化表达式，初值类型与声明类型一致。
 * 语义阶段建立作用域、创建头部变量符号并绑定引用；IR 阶段进入对应的已有作用域。
 * 主体的花括号仍按原规则建立子作用域；下方的进入/退出包住整条语句。
 *
 * SymbolManger.GoToSonSymbolTable();
 *
 * // 获取头部变量的符号
 * // 生成声明条件
 * // 生成 if 的两个分支，或者 while 的循环体
 *
 * SymbolManger.GoToFatherTable();
 *
 * 以下是学习模板，只放在注释中；返回的 i1 可以直接交给 BranchInstr，无须构造 Cond AST。
 *
 * private static IrValue VisitDeclCondition(
 *     ValueSymbol symbol,
 *     IrType valueType,
 *     Exp initExp
 * ) {
 *     // ① 空间放在函数入口：每次函数调用分配一次
 *     AllocateInstr address = new AllocateInstr(valueType, false);
 *     IrBuilder.AddInstrToEntryBlock(address);
 *
 *     // ② 符号绑定变量地址
 *     symbol.SetIrValue(address);
 *
 *     // ③ 在当前基本块计算初始化式，并写入变量
 *     IrValue initValue = VisitorExp.VisitExp(initExp);
 *     new StoreInstr(initValue, address);
 *
 *     // ④ 从地址读取变量值
 *     IrValue value = new LoadInstr(address);
 *
 *     // ⑤ 与同类型的零比较，返回 i1
 *     IrValue zero = value.GetIrType().IsInt8Type()
 *         ? new IrConstantChar(0)
 *         : new IrConstantInt(0);
 *
 *     return new CompareInstr("!=", value, zero);
 * }
 *
 * 调用位置：if 每次执行到该语句时，在分支之前初始化、判零；
 *           while 先切换到 condBlock，再调用模板，使每次检查条件都重新初始化。
 * 模板只把 alloca 放入入口块；初始化、store、load、比较仍留在当前基本块。
 * if 的变量在整条 if/else 中有效；while 的变量在整条 while 中有效，语句结束后退出作用域。
 * while 的 continue 返回 condBlock，break 跳向 followBlock；正常循环体结束也返回 condBlock。
 *
 * 对已初始化变量做“读取、计算、写回”时，沿用它的 address：
 * IrValue oldValue = new LoadInstr(address);
 * IrValue result = new AluInstr("+", oldValue, new IrConstantInt(1));
 * new StoreInstr(result, address);             // 这里以 int 变量为例
 * 若语义只要求返回加一结果而不修改变量，就省略最后的 store。
 * address 与 result 都是 IrValue，前者表示存储地址，后者表示算术结果。
 *
 * 六、GetIrType、GetIrName 与 GetValue 的区别
 * value.GetIrType()：取得类型对象，例如 i32、i8、i1、i32*。
 * value.GetIrName()：取得 IR 操作数名字，例如 %v_3、@g_0 或常量文本 "3"。
 *                    这不是读取程序运行时的数值，不能把 %v_3 当整数解析。
 * IrValue 基类没有通用的 GetValue()；已知整数/字符常量子类才有对应方法。
 * LoadInstr、AluInstr、CallInstr 的一般结果在目标程序运行时才能确定。
 * 拿到一个运行时结果，也不能直接用它作为 Java for 循环的次数。
 *
 * 如果题目保证某个 AST 表达式在编译期为常量，可以：
 *     exp.Compute();
 *     // 确认 exp.GetIsConst() 为 true 后，再读取：
 *     int number = exp.GetValue();
 * 这条路径是在 AST 上做常量计算，与获取某个 IrValue 的运行时结果不同。
 *
 * 七、autoAdd 只影响指令插入位置，不影响结果是地址还是数值
 * new AllocateInstr(T) / new AllocateInstr(T, true) 会自动插入当前基本块。
 * new AllocateInstr(T, false) 只构造对象，之后必须显式加入目标基本块。
 * 若要放到函数入口块：先 false，再 IrBuilder.AddInstrToEntryBlock(address)。
 * 不要先自动加入当前块，又把同一条指令重复加入入口块。
 * 无论插到哪里，AllocateInstr 表示的结果都是 T* 地址。
 *
 * 本段是需要跨版本回退保留的学习注释。
 * src 外副本：docs/ir-value-notes.txt；回退维护要求：项目根目录 AGENTS.md。
 * IR_VALUE_NOTES_END
 */
