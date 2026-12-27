package optimize;

import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.type.IrType;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/**
 * 纯函数的返回值由实参决定。实参都是常量时，编译器可以沿着函数体把结果算出来。
 * 某个实参还不知道具体数值时，也可能有一条更早的调用已经用同一组实参算过了。
 */
public final class ConstantCallEvaluation {
    /** 递归过程中会反复遇到同一个函数。把实参按位置一起记下来，才能分清每次要算的是哪一组值。 */
    private record Invocation(IrFunction function, List<Integer> arguments) { }
    /** 常量还要记住类型。同一个数在不同位宽下参与运算，得到的结果可能不同。 */
    private record Literal(IrType type, int bits) { }

    /** 两处写出的相同常量可能是两个对象，所以比较类型和数值。变量则看它们是否来自同一个定义。 */
    private static Object operandKey(IrValue operand) {
        return isNumber(operand) ? new Literal(operand.GetIrType(), number(operand)) : operand;
    }
    private final Map<Invocation, Integer> memo = new HashMap<>();
    private final Set<Invocation> active = new HashSet<>();
    private final FunctionEffects effects;
    private int remaining = 250_000;

    /** 先找出纯函数。把调用换成一个数以后，这次调用就不会真正执行，函数里的外部读写也会随之消失。 */
    public ConstantCallEvaluation(IrModule module) {
        effects = new FunctionEffects(module);
    }

    /**
     * 先试着把这次调用算成常量。算不出来就找目标函数和实参都相同的旧调用，
     * 再看从入口走到这里是否一定经过它。两种办法都不行就保留这次调用。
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
                            // 同一块里的旧调用已经排在前面。跨块时，只有旧调用所在块支配当前块，才不会有路径绕过它。
                            if (flow.dominators.get(block).contains(previous.GetInBasicBlock())) {
                                replacement = previous;
                                break;
                            }
                        }
                    }
                    if (replacement != null) {
                        call.ModifyAllUsersToNewValue(replacement);
                        detach(call);
                        iterator.remove();
                    } else candidates.add(call);
                }
            }
        }
    }

    /**
     * 每次进入一层递归，先查这组实参有没有算完。算完的直接取结果，正在算的另记在集合里。
     * 退出这一层时移除标记，即使中途放弃求值也不会影响下一次尝试。
     */
    private Integer evaluate(Invocation invocation, int depth) {
        if (memo.containsKey(invocation)) return memo.get(invocation);
        // 同一组实参还没返回就再次出现，继续算下去可能没完没了。指令数、递归深度和缓存容量也各有上限。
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
     * 每次调用单独建一张表，先填入形参的值，再从入口逐条执行。写内存时更新表，读内存时取出上次写入的值。
     * 走到分支只执行条件选中的那条路，遇到另一次调用就用它的实参另算一层。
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
                // 先按结果类型截掉多余的高位再记入表中。下一条指令读到的值就和实际执行时一样宽。
                values.put(instr, number(constant(result, instr.GetIrType())));
            }
            if (next == null) return null;
            block = next;
        }
        return null;
    }

    /** 常量本身就带着数值。其他值要从本次调用的表里找，找不到就说明这一步还算不出来。 */
    private Integer value(IrValue value, Map<IrValue, Integer> values) {
        return isNumber(value) ? number(value) : values.get(value);
    }

    /**
     * 同一串二进制位可以表示不同的数。有符号运算先按原位宽还原正负，无符号运算保留原来的位。
     * 比较得到零或一。除数为零时放弃这次求值，保留原调用。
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
