package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.type.IrBaseType;
import midend.llvm.value.*;
import java.util.*;

/**
 * 循环里用相同实参调用纯函数，每次得到的结果都一样。第一次走到调用点时才算，之后直接读保存的结果。
 * 即使循环一次也没执行，或者每轮都绕过了调用所在的分支，也不会平白多算一次。
 */
public final class LoopInvariantCalls {
    /**
     * 私有构造函数限制创建工具类实例。调用缓存随生成的代码在运行时生效，
     * 分析期间找到的循环和调用点只在当前函数内使用。
     */
    private LoopInvariantCalls() { }

    /**
     * 让传入函数的循环在一次进入期间对同一处不变调用最多求值一次。第二个参数提供函数副作用信息。
     * 每轮传入的值相同，且被调函数的结果只依赖这些输入，后面的迭代就可以直接使用第一次实际调用的返回值。
     * 把第一次计算留在原来的执行路径上，避免循环零次执行或分支从未命中时额外调用函数。
     * 每改写一处都会改变控制流，因此重新建图再寻找下一处。没有合适候选时停止，最多进行十二轮。
     */
    public static void run(IrFunction function, FunctionEffects effects) {
        // 原来的调用仍会被移到新计算块里。记下已经处理的调用对象，下一轮才不会为它再套一层判断。
        Set<CallInstr> cached = new HashSet<>();
        for (int round = 0; round < 12; round++) {
            ControlFlow flow = new ControlFlow(function);
            flow.computeDominators();
            boolean changed = false;
            for (var loop : loops(flow).entrySet()) {
                // 只把循环外进入循环头的边算作入口，循环体跳回来的边不能每轮都清空缓存。
                List<IrBasicBlock> predecessors = flow.predecessors.get(loop.getKey()).stream()
                    .filter(block -> !loop.getValue().contains(block)).toList();
                if (predecessors.size() != 1) continue;
                IrBasicBlock preheader = predecessors.get(0);
                // 唯一前置块还必须只通向循环头，初始化标记才不会插到与这个循环无关的路径上。
                if (flow.successors.get(preheader).size() != 1) continue;
                CallInstr candidate = findCall(loop.getValue(), preheader, flow, effects, cached);
                if (candidate != null) {
                    // 拆块后前驱、后继和支配关系都可能改变。记下处理过的调用，立即结束本轮，避免继续使用旧图。
                    cache(candidate, function, preheader);
                    cached.add(candidate);
                    changed = true;
                    break;
                }
            }
            if (!changed) break;
        }
    }

    /**
     * 从传入的控制流图中找出自然循环，按循环头返回各个循环所覆盖的基本块，
     * 供后面区分循环外的输入和循环内的计算。
     * 若一条边的终点支配起点，说明执行到尾部前一定经过循环头，这条边就能带程序回到下一轮。
     * 从回边起点沿前驱反向收集，遇到循环头停止。
     * 同一个循环头可能有多条回边，把它们覆盖的块合并起来，避免漏掉其他迭代路径。
     */
    private static Map<IrBasicBlock, Set<IrBasicBlock>> loops(ControlFlow flow) {
        Map<IrBasicBlock, Set<IrBasicBlock>> loops = new LinkedHashMap<>();
        for (IrBasicBlock tail : flow.blocks) {
            for (IrBasicBlock header : flow.successors.get(tail)) {
                // 从函数入口到回边起点必经它的目标，才把目标认作循环头，普通向前跳转就不会被收集。
                if (!flow.dominators.get(tail).contains(header)) continue;
                Set<IrBasicBlock> loop = loops.computeIfAbsent(header, ignored -> new LinkedHashSet<>());
                loop.add(header);
                Deque<IrBasicBlock> queue = new ArrayDeque<>();
                queue.add(tail);
                while (!queue.isEmpty()) {
                    IrBasicBlock block = queue.remove();
                    // 第一次加入的块才继续展开前驱，已经搜索过的路径不用再走，环也不会让队列一直增长。
                    if (loop.add(block)) queue.addAll(flow.predecessors.get(block));
                }
            }
        }
        return loops;
    }

    /**
     * 判断循环中是否存在可以重复使用返回值的调用。
     * 前三个参数提供循环范围、前置块和控制流图，后两个提供纯函数信息及已处理的调用。
     * 函数必须通过副作用检查，实参若来自计算，这次定义还要支配前置块，
     * 保证每一轮用到的都是进入循环前就得到的值。
     * 只看调用语句在源码中是否相同无法判断输入是否变化。返回第一个满足条件的调用，找不到就让原循环照常执行。
     */
    private static CallInstr findCall(Set<IrBasicBlock> loop, IrBasicBlock preheader, ControlFlow flow,
                                      FunctionEffects effects, Set<CallInstr> cached) {
        for (IrBasicBlock block : loop) {
            for (Instr instr : block.GetInstrList()) {
                // 只看还没有缓存的实际函数调用。输入输出和可能写外部数据的调用不能因为返回值相同就跳过执行。
                if (!(instr instanceof CallInstr call) || cached.contains(call) ||
                    !effects.isPure(call.GetTargetFunction())) continue;
                boolean invariant = true;
                for (IrValue argument : call.GetParamList()) {
                    // 形参和常量本身不会随迭代重新定义。由指令计算的实参必须在到达前置块时已经确定，因此检查定义块的支配关系。
                    if (argument instanceof Instr definition &&
                        !flow.dominators.get(preheader).contains(definition.GetInBasicBlock())) invariant = false;
                }
                if (invariant) return call;
            }
        }
        return null;
    }

    /**
     * 为指定调用生成按需计算的缓存。另两个参数给出所属函数与循环前置块，分别用于安排缓存空间和确定何时重置。
     * 前置块只清除有效标记。原调用点先检查标记，首次到达时执行调用并保存结果，后续到达时直接取出已有结果。
     * 单独设置标记可以区分还没计算和真实返回值为零。两条路径最后汇合，原来依赖调用结果的语句都从同一位置读取。
     * 重新从循环外进入时会再次清除标记，避免把上一趟循环在不同输入下得到的结果带过来。
     */
    private static void cache(CallInstr call, IrFunction function, IrBasicBlock preheader) {
        IrBasicBlock original = call.GetInBasicBlock();
        // 计算块和继续执行块会成为函数的一部分。临时块只收集要安装到函数入口和前置块的指令。
        IrBasicBlock compute = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        IrBasicBlock continuation = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(temporary);
        try {
            // 标记是整数，结果槽沿用调用的返回类型。二者放在函数入口，后面所有分支都能访问同一组槽。
            AllocateInstr flag = new AllocateInstr(IrBaseType.INT32);
            AllocateInstr result = new AllocateInstr(call.GetIrType());
            IrBasicBlock entry = function.GetBasicBlocks().get(0);
            entry.AddInstrBeforeTerminator(flag);
            entry.AddInstrBeforeTerminator(result);
            // 函数入口只分配空间。每次从循环外进来才清零标记，这样下一轮还能复用，整个循环重新开始时又会重新计算。
            StoreInstr initialize = new StoreInstr(IrSupport.constant(0, IrBaseType.INT32), flag);
            preheader.AddInstrBeforeTerminator(initialize);

            // 保存原调用后面的指令，再把调用连同后半段从原块切走。后半段要等两条路径汇合后再执行。
            int callIndex = original.GetInstrList().indexOf(call);
            List<Instr> suffix = new ArrayList<>(original.GetInstrList().subList(callIndex + 1, original.GetInstrList().size()));
            original.GetInstrList().subList(callIndex, original.GetInstrList().size()).clear();
            IrBuilder.SetCurrentBasicBlock(continuation);
            // 在汇合点统一读结果槽。第一次走到这里时计算块刚写过，之后直接过来时保留的是前一次结果。
            LoadInstr cachedValue = new LoadInstr(result);
            if (utils.CompilerTrace.active()) OptimizationTrace.note(call, "循环前置块 " + preheader.GetIrName()
                + " 清标志 " + flag.GetIrName() + "，首次到 " + compute.GetIrName() + " 计算，之后到 "
                + continuation.GetIrName() + " 读取 " + result.GetIrName());
            // 先改掉原来读取调用结果的地方，再补上写缓存的指令。顺序反过来，连写入的数据也会变成从缓存里读出来的旧值。
            call.ModifyAllUsersToNewValue(cachedValue);
            for (Instr instr : suffix) continuation.AddInstr(instr);

            // 原调用所在的块现在只读标记，据此决定要不要执行这次调用。
            IrBuilder.SetCurrentBasicBlock(original);
            // 读标记并和零比较，非零说明已经写过结果。第一次从前置块进来时标记为零，必然选择计算块。
            LoadInstr initialized = new LoadInstr(flag);
            CompareInstr ready = new CompareInstr("!=", initialized, IrSupport.constant(0, IrBaseType.INT32));
            // 标记为一就跳过计算。第一次走到这里先执行调用，再存返回值，最后把标记置一。
            BranchInstr check = new BranchInstr(ready, continuation, compute);
            IrBuilder.SetCurrentBasicBlock(compute);
            // 这里移动的是原调用本身。先执行它，再把返回值写入结果槽，最后置一并跳到公共的读取位置。
            compute.AddInstr(call);
            new StoreInstr(call, result);
            new StoreInstr(IrSupport.constant(1, IrBaseType.INT32), flag);
            new JumpInstr(continuation);
            if (utils.CompilerTrace.active()) {
                for (Instr item : List.of(flag, result, initialize, cachedValue, initialized, ready, check))
                    utils.CompilerTrace.derive(item, "循环不变调用缓存", call);
                for (Instr item : compute.GetInstrList()) if (item != call)
                    utils.CompilerTrace.derive(item, "写入调用缓存", call);
            }
            // 在原块后依次排入计算块和汇合块。分支目标已经指向这些对象，恢复生成位置后其他代码不会误入新块。
            int index = function.GetBasicBlocks().indexOf(original) + 1;
            function.GetBasicBlocks().add(index, compute);
            function.GetBasicBlocks().add(index + 1, continuation);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
