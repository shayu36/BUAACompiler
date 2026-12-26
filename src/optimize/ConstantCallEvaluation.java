package optimize;

import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.type.IrType;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/**
 * 对纯函数尝试两种化简。实参全是常量时，在编译器里沿中间代码模拟执行。
 * 其余情况下若同样的调用一定已经执行过，就复用上一次的结果。
 */
public final class ConstantCallEvaluation {
    /** 把目标函数与按顺序排列的实参数值合成一次调用的标识，供递归模拟查找已算出的结果。 */
    private record Invocation(IrFunction function, List<Integer> arguments) { }
    /** 常量比较时同时保留类型与数值，避免把位宽不同的相同数字混作同一个实参。 */
    private record Literal(IrType type, int bits) { }

    /**
     * 常量按类型和值配对，变量和函数保留原来的对象。这样既能匹配两次单独创建的相等常量，
     * 又能区分不同的变量定义。
     */
    private static Object operandKey(IrValue operand) {
        return isNumber(operand) ? new Literal(operand.GetIrType(), number(operand)) : operand;
    }
    private final Map<Invocation, Integer> memo = new HashMap<>();
    private final Set<Invocation> active = new HashSet<>();
    private final FunctionEffects effects;
    private int remaining = 250_000;

    /**
     * 先根据当前模块的读写和调用关系筛出纯函数。
     * 模拟过程不会替代需要真实输入输出或改写外部状态的调用。
     */
    public ConstantCallEvaluation(IrModule module) {
        effects = new FunctionEffects(module);
    }

    /**
     * 先按函数计算支配关系。纯调用的实参全为常量时，模拟执行函数体并用求出的常量替换调用。
     * 还得不到确定数值时，按调用目标与实参寻找已经执行过的相同调用。若旧调用支配当前位置，
     * 就复用旧结果并移除本次调用。
     */
    public void run(IrModule module) {
        for (IrFunction function : module.GetFunctions()) {
            ControlFlow flow = new ControlFlow(function);
            flow.computeDominators();
            Map<List<Object>, List<CallInstr>> available = new HashMap<>();
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                for (Iterator<Instr> iterator = block.GetInstrList().iterator(); iterator.hasNext();) {
                    Instr instr = iterator.next();
                    if (!(instr instanceof CallInstr call) || !effects.isPure(call.GetTargetFunction())) continue;
                    IrValue replacement = null;
                    if (call.GetParamList().stream().allMatch(IrSupport::isNumber)) {
                        List<Integer> args = call.GetParamList().stream().map(IrSupport::number).toList();
                        Integer result = evaluate(new Invocation(call.GetTargetFunction(), args), 0);
                        if (result != null) replacement = constant(result, call.GetIrType());
                    }
                    List<Object> key = call.GetUseValueList().stream()
                        .map(ConstantCallEvaluation::operandKey).toList();
                    List<CallInstr> candidates = available.computeIfAbsent(key, ignored -> new ArrayList<>());
                    if (replacement == null) {
                        for (CallInstr previous : candidates) {
                            // 旧调用所在块支配当前块时，所有到达这里的路径都已经执行过它，结果才可直接拿来用。
                            if (flow.dominators.get(block).contains(previous.GetInBasicBlock())) {
                                replacement = previous;
                                break;
                            }
                        }
                    }
                    if (replacement != null) {
                        OptimizationTrace.replace(call, replacement, "编译期模拟调用得到返回值");
                        call.ModifyAllUsersToNewValue(replacement);
                        detach(call);
                        iterator.remove();
                    } else candidates.add(call);
                }
            }
        }
    }

    /**
     * 用函数和实参查缓存，已算过就直接取值。另用集合记录尚未返回的调用，
     * 同一组参数再次进入时停止模拟。
     * 指令预算、递归深度和缓存大小共同限制编译耗时。未求出确定结果时仍可保留运行时调用。
     */
    private Integer evaluate(Invocation invocation, int depth) {
        if (memo.containsKey(invocation)) return memo.get(invocation);
        // 已完成的调用直接复用结果。尚在求值的同一组参数再次出现时终止递归尝试，
        // 避免在编译期间反复求解同一个未结束的调用。
        if (remaining <= 0 || depth >= 96 || memo.size() >= 8192 || !active.add(invocation)) return null;
        try {
            Integer result = interpret(invocation, depth);
            if (result != null) memo.put(invocation, result);
            return result;
        } finally {
            active.remove(invocation);
        }
    }

    /**
     * 为一次模拟建立独立的值表，先把实参数值填入对应形参。从入口逐条解释，写入更新局部槽，
     * 读取查询旧值，条件分支只走满足条件的路径。
     * 遇到嵌套调用时用新的实参继续模拟，遇到返回则把当前路径产生的数值交回上一层。
     */
    private Integer interpret(Invocation invocation, int depth) {
        Map<IrValue, Integer> values = new HashMap<>();
        for (int i = 0; i < invocation.arguments.size(); i++) {
            values.put(invocation.function.GetParameterList().get(i), invocation.arguments.get(i));
        }
        IrBasicBlock block = invocation.function.GetBasicBlocks().get(0);
        while (remaining > 0) {
            IrBasicBlock next = null;
            for (Instr instr : block.GetInstrList()) {
                if (--remaining < 0) return null;
                List<IrValue> operands = instr.GetUseValueList();
                if (instr instanceof ReturnInstr ret) return value(ret.GetReturnValue(), values);
                if (instr instanceof JumpInstr jump) { next = jump.GetTargetBlock(); break; }
                if (instr instanceof BranchInstr branch) {
                    Integer condition = value(branch.GetCond(), values);
                    if (condition == null) return null;
                    next = condition != 0 ? branch.GetTrueBlock() : branch.GetFalseBlock();
                    break;
                }
                if (instr instanceof AllocateInstr) continue;
                if (instr instanceof StoreInstr) {
                    Integer stored = value(operands.get(0), values);
                    if (stored == null) return null;
                    values.put(operands.get(1), stored);
                    continue;
                }
                Integer result;
                if (instr instanceof LoadInstr) result = values.get(operands.get(0));
                else if (instr instanceof CallInstr call) {
                    List<Integer> args = new ArrayList<>();
                    for (IrValue argument : call.GetParamList()) {
                        Integer number = value(argument, values);
                        if (number == null) return null;
                        args.add(number);
                    }
                    result = evaluate(new Invocation(call.GetTargetFunction(), List.copyOf(args)), depth + 1);
                } else {
                    List<Integer> args = new ArrayList<>();
                    for (IrValue argument : operands) {
                        Integer number = value(argument, values);
                        if (number == null) return null;
                        args.add(number);
                    }
                    result = evaluateInstruction(instr, args);
                }
                if (result == null) return null;
                // 每算完一条产生数值的指令都按结果位宽截取，再写入当前调用的值表。
                // 后续计算因此读到符合原类型的位模式。
                values.put(instr, number(constant(result, instr.GetIrType())));
            }
            if (next == null) return null;
            block = next;
        }
        return null;
    }

    /** 字面量直接取数，形参、局部槽和中间结果从当前调用的值表读取。查不到值时，上层停止这次常量求值。 */
    private Integer value(IrValue value, Map<IrValue, Integer> values) {
        return isNumber(value) ? number(value) : values.get(value);
    }

    /**
     * 根据运算种类模拟算术和比较。先依据操作数位宽还原有符号值，无符号除余和比较则用原位模式。
     * 比较统一得到零或一，零除数让这次求值停止。
     */
    private Integer evaluateInstruction(Instr instr, List<Integer> args) {
        if (instr instanceof ExtendInstr || instr instanceof TruncInstr) return args.get(0);
        int a = args.get(0), b = args.get(1);
        int signedA = signedNumber(constant(a, instr.GetUseValueList().get(0).GetIrType()));
        int signedB = signedNumber(constant(b, instr.GetUseValueList().get(1).GetIrType()));
        if (instr instanceof AluInstr alu) {
            return switch (alu.GetOpName()) {
                case "add" -> a + b; case "sub" -> a - b; case "mul" -> a * b;
                case "sdiv" -> signedB == 0 ? null : signedA / signedB;
                case "srem" -> signedB == 0 ? null : signedA % signedB;
                case "udiv" -> b == 0 ? null : Integer.divideUnsigned(a, b);
                case "urem" -> b == 0 ? null : Integer.remainderUnsigned(a, b);
                default -> null;
            };
        }
        if (instr instanceof CompareInstr compare) {
            int unsigned = Integer.compareUnsigned(a, b);
            boolean result = switch (compare.GetCompareOp()) {
                case EQ -> a == b; case NE -> a != b;
                case SLT -> signedA < signedB; case SLE -> signedA <= signedB;
                case SGT -> signedA > signedB; case SGE -> signedA >= signedB;
                case ULT -> unsigned < 0; case ULE -> unsigned <= 0;
                case UGT -> unsigned > 0; case UGE -> unsigned >= 0;
            };
            return result ? 1 : 0;
        }
        return null;
    }
}
