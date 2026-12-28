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

    /**
     * 为传入的实参构造调用查重时使用的标识。两个独立创建的常量只要类型和位模式一致，就表示相同输入。
     * 非常量保留原定义对象。不同定义即使来自同一个源码变量，执行到调用点时也可能已有不同的值。
     */
    private static Object operandKey(IrValue operand) {
        return isNumber(operand) ? new Literal(operand.GetIrType(), number(operand)) : operand;
    }
    private final Map<Invocation, Integer> memo = new HashMap<>();
    private final Set<Invocation> active = new HashSet<>();
    private final FunctionEffects effects;
    private int remaining = 250_000;

    /**
     * 为传入模块建立纯函数分析和编译期求值环境。
     * 只有先确认函数不会依赖或改变外部状态，才能考虑用已有结果代替实际调用。
     * 求值过程中要区分已经算完的输入和仍在递归中的输入。前者可以直接复用，后者再次出现时需要停止这条求值路径。
     * 本轮的结果缓存和计算额度由整个模块共享，减少相同调用反复解释的开销。
     */
    public ConstantCallEvaluation(IrModule module) {
        effects = new FunctionEffects(module);
    }

    /**
     * 在传入模块中消除能提前算出结果或能直接复用已有结果的纯函数调用，减少运行时的传参、跳转和现场维护。
     * 全部实参已知时，在编译期间解释执行函数体，得到结果就用对应类型的常量替换调用。
     * 即使实参含变量，也可能已有相同目标和相同实参的调用。
     * 只有原调用所在块支配本次调用，才保证当前路径已有结果可用。
     * 两种办法都不成立时保留调用。这样既不会凭空产生返回值，也能让这次调用成为后面相同计算的候选。
     */
    public void run(IrModule module) {
        for (IrFunction function : module.GetFunctions()) {
            // 在每个调用者内部重新建立支配关系和可复用的调用表。另一个函数里的临时结果不能直接拿到当前函数使用。
            ControlFlow flow = new ControlFlow(function);
            flow.computeDominators();
            Map<List<Object>, List<CallInstr>> available = new HashMap<>();
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                for (Iterator<Instr> iterator = block.GetInstrList().iterator(); iterator.hasNext();) {
                    Instr instr = iterator.next();
                    // 执行有外部影响的函数即使得到相同返回值，也可能改写内存或产生输出，因此只检查已确认的纯函数。
                    if (!(instr instanceof CallInstr call) || !effects.isPure(call.GetTargetFunction())) continue;
                    IrValue replacement = null;
                    if (call.GetParamList().stream().allMatch(IrSupport::isNumber)) {
                        // 按实参原顺序取出整数，从递归深度零开始求值。同一个函数交换两个参数后，结果可能不同。
                        List<Integer> args = call.GetParamList().stream().map(IrSupport::number).toList();
                        Integer result = evaluate(new Invocation(call.GetTargetFunction(), args), 0);
                        // 求值成功还要按原调用返回类型构造常量，让后续指令看到和原来一样宽的结果。
                        if (result != null) replacement = constant(result, call.GetIrType());
                    }
                    // 把目标函数和有序实参都纳入查重依据。同一组输入可能在不同分支计算过，所以每个键下保留多个旧调用。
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
                    // 找到替代结果才撤掉实际调用。先转移返回值的用途，再解除调用对函数和实参的引用，最后从块内移除。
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
     * 管理一次编译期调用求值。第一个参数由目标函数和具体输入组成，第二个参数表示当前调用深度。
     * 已完成的相同调用直接返回缓存结果。递归中遇到尚未完成的同一组输入，继续展开可能永远得不到结果。
     * 因此还要限制递归深度、缓存规模和解释执行的总步数。
     * 返回空值表示无法在本轮确定结果，原程序仍可以在运行时执行该调用。
     */
    private Integer evaluate(Invocation invocation, int depth) {
        // 先查已完成的结果，这样复用旧结果不会消耗新的模拟指令数，也不用再进入一层函数体。
        if (memo.containsKey(invocation)) return memo.get(invocation);
        // 同一组实参还没返回就再次出现，继续算下去可能没完没了。指令数、递归深度和缓存容量也各有上限。
        if (remaining <= 0 || depth >= 96 || memo.size() >= 8192 || !active.add(invocation)) return null;
        try {
            // 只缓存成功算出的整数。中途遇到未知值或用完额度时，不能把空结果当作这个函数对该输入的取值。
            Integer result = interpret(invocation, depth);
            if (result != null) memo.put(invocation, result);
            return result;
        } finally {
            // 本层无论正常返回还是放弃求值，都不再处于计算过程中。清掉这组输入的标记，避免影响后续独立的尝试。
            active.remove(invocation);
        }
    }

    /**
     * 在编译器内部模拟一次带有确定实参的函数调用。参数给出目标函数、实际输入和递归深度，返回可确定的整数结果。
     * 每一层独立维护形参、局部变量和中间计算的值表，用读写更新本层状态。
     * 条件分支只沿当前输入实际选择的路径继续。
     * 遇到嵌套调用就根据当前值准备下一层输入，取得返回值后接着执行本层。
     * 这样同一个函数的递归调用也不会覆盖外层局部量。
     * 条件未知、遇到不支持的指令或额度耗尽时返回空值。只有确实走到可求值的返回点才用结果替换调用。
     */
    private Integer interpret(Invocation invocation, int depth) {
        Map<IrValue, Integer> values = new HashMap<>();
        // 形参本身就是后面指令引用的对象，先把各实参的数值按位置登记在对应形参名下。
        for (int i = 0; i < invocation.arguments.size(); i++) {
            values.put(invocation.function.GetParameterList().get(i), invocation.arguments.get(i));
        }
        // 从入口开始。每次进入一个块都先清空下一块的选择，必须由本块自己的跳转决定下一步去向。
        IrBasicBlock block = invocation.function.GetBasicBlocks().get(0);
        while (remaining > 0) {
            IrBasicBlock next = null;
            for (Instr instr : block.GetInstrList()) {
                // 每解释一条指令扣掉一次额度，递归各层共用这个计数，避免一个循环或递归调用让编译一直算下去。
                if (--remaining < 0) return null;
                List<IrValue> operands = instr.GetUseValueList();
                // 返回立即结束这一层。直接跳转只结束当前块，记下目标，再由外层循环进入它。
                if (instr instanceof ReturnInstr ret) return value(ret.GetReturnValue(), values);
                if (instr instanceof JumpInstr jump) { next = jump.GetTargetBlock(); break; }
                if (instr instanceof BranchInstr branch) {
                    // 条件不确定就无法选路，直接放弃。条件明确时只走实际命中的分支，不会执行另一边的指令。
                    Integer condition = value(branch.GetCond(), values);
                    if (condition == null) return null;
                    next = condition != 0 ? branch.GetTrueBlock() : branch.GetFalseBlock();
                    break;
                }
                // 分配指令只建立局部位置，第一次写入才有已知内容。写入先求右侧数据，随后更新第二个操作数代表的槽。
                if (instr instanceof AllocateInstr) continue;
                if (instr instanceof StoreInstr) {
                    Integer stored = value(operands.get(0), values);
                    if (stored == null) return null;
                    values.put(operands.get(1), stored);
                    continue;
                }
                Integer result;
                // 读取复用槽里最近写入的数。没有记录时得到空值，不能把尚未确定的局部值当成零。
                if (instr instanceof LoadInstr) result = values.get(operands.get(0));
                else if (instr instanceof CallInstr call) {
                    // 嵌套调用要先在本层逐个求出实参。全部有值才固定成新的实参列表，并把深度加一交给下一层。
                    List<Integer> args = new ArrayList<>();
                    for (IrValue argument : call.GetParamList()) {
                        Integer number = value(argument, values);
                        if (number == null) return null;
                        args.add(number);
                    }
                    result = evaluate(new Invocation(call.GetTargetFunction(), List.copyOf(args)), depth + 1);
                } else {
                    // 普通计算也先按原位置查齐输入，缺少任意一个就无法模拟这条指令，不能用不完整的数据继续。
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
            // 块内没有返回也没有选出后继时，无法再沿确定的路径前进。否则从新块第一条指令继续。
            if (next == null) return null;
            block = next;
        }
        return null;
    }

    /**
     * 为编译期模拟提供当前操作数的实际数值。第一个参数是需要读取的值，第二个参数保存本层调用中已确定的内容。
     * 常量直接取数，形参和中间定义按对象查表。用空值区分尚未得知的结果与合法的整数零，避免凭猜测决定条件分支。
     */
    private Integer value(IrValue value, Map<IrValue, Integer> values) {
        return isNumber(value) ? number(value) : values.get(value);
    }

    /**
     * 根据传入指令和按原顺序排好的实参数值，模拟一步整数运算、比较或类型转换。
     * 有符号运算按操作数本来的位宽恢复符号，无符号运算按位模式计算，
     * 比较返回零或一。最终结果还会由外层按目标位宽截断。
     * 遇到不能解释的运算或除数为零时返回空值，停止当前调用的编译期求值，避免用不确定的结果替换原程序。
     */
    private Integer evaluateInstruction(Instr instr, List<Integer> args) {
        // 扩展和截断只有一个输入，先取出原位模式。统一写入值表时再保留目标位数，不去访问不存在的第二个操作数。
        if (instr instanceof ExtendInstr || instr instanceof TruncInstr) return args.get(0);
        int a = args.get(0), b = args.get(1);
        // 保留原始位模式的同时，按两个输入各自的原类型构造带符号值。除余和大小比较根据操作名选用对应的一组。
        int signedA = signedNumber(constant(a, instr.GetUseValueList().get(0).GetIrType()));
        int signedB = signedNumber(constant(b, instr.GetUseValueList().get(1).GetIrType()));
        if (instr instanceof AluInstr alu) {
            return switch (alu.GetOpName()) {
                case "add" -> a + b; case "sub" -> a - b; case "mul" -> a * b;
                // 带符号除余根据还原后的整数判断零。无符号除余用原位模式，最高位也参与数值大小的计算。
                case "sdiv" -> signedB == 0 ? null : signedA / signedB;
                case "srem" -> signedB == 0 ? null : signedA % signedB;
                case "udiv" -> b == 0 ? null : Integer.divideUnsigned(a, b);
                case "urem" -> b == 0 ? null : Integer.remainderUnsigned(a, b);
                default -> null;
            };
        }
        if (instr instanceof CompareInstr compare) {
            // 先得到无符号数的大小关系，比较结果的负、零、正分别对应小于、等于、大于。带符号的关系使用前面还原的两个数。
            int unsigned = Integer.compareUnsigned(a, b);
            boolean result = switch (compare.GetCompareOp()) {
                case EQ -> a == b; case NE -> a != b;
                case SLT -> signedA < signedB; case SLE -> signedA <= signedB;
                case SGT -> signedA > signedB; case SGE -> signedA >= signedB;
                case ULT -> unsigned < 0; case ULE -> unsigned <= 0;
                case UGT -> unsigned > 0; case UGE -> unsigned >= 0;
            };
            // 比较的真假统一换成一或零，这样下一步遇到条件分支可以直接按数值选路。
            return result ? 1 : 0;
        }
        return null;
    }
}
