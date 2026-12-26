package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.type.IrBaseType;
import midend.llvm.value.*;
import java.util.*;

/**
 * 对循环内实参不变的纯函数，把结果保存到局部槽。第一次真正走到调用点才计算，
 * 后续到达时直接读缓存。
 * 如果循环执行零次，或者包含调用的分支一直没走到，就不会多执行一次函数。
 */
public final class LoopInvariantCalls {
    /** 候选调用和对应的缓存位置都跟随当前函数建立，进入另一个函数时重新分析。 */
    private LoopInvariantCalls() { }

    /**
     * 通过回边找循环，选择只有一个外部入口的循环，找出尚未缓存的纯调用。
     * 每改写一处就重建控制流和支配信息，最多进行十二轮。
     */
    public static void run(IrFunction function, FunctionEffects effects) {
        Set<CallInstr> cached = new HashSet<>();
        for (int round = 0; round < 12; round++) {
            ControlFlow flow = new ControlFlow(function);
            flow.computeDominators();
            boolean changed = false;
            for (var loop : loops(flow).entrySet()) {
                List<IrBasicBlock> predecessors = flow.predecessors.get(loop.getKey()).stream()
                    .filter(block -> !loop.getValue().contains(block)).toList();
                if (predecessors.size() != 1) continue;
                IrBasicBlock preheader = predecessors.get(0);
                if (flow.successors.get(preheader).size() != 1) continue;
                CallInstr candidate = findCall(loop.getValue(), preheader, flow, effects, cached);
                if (candidate != null) {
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
     * 找出终点支配起点的回边。把循环头先放进集合，再从回边起点沿前驱往回找，遇到已收集的块就停止。
     * 多个回边按循环头合并。
     */
    private static Map<IrBasicBlock, Set<IrBasicBlock>> loops(ControlFlow flow) {
        Map<IrBasicBlock, Set<IrBasicBlock>> loops = new LinkedHashMap<>();
        for (IrBasicBlock tail : flow.blocks) {
            for (IrBasicBlock header : flow.successors.get(tail)) {
                if (!flow.dominators.get(tail).contains(header)) continue;
                Set<IrBasicBlock> loop = loops.computeIfAbsent(header, ignored -> new LinkedHashSet<>());
                loop.add(header);
                Deque<IrBasicBlock> queue = new ArrayDeque<>();
                queue.add(tail);
                while (!queue.isEmpty()) {
                    IrBasicBlock block = queue.remove();
                    if (loop.add(block)) queue.addAll(flow.predecessors.get(block));
                }
            }
        }
        return loops;
    }

    /**
     * 逐个检查纯调用的实参。若参数由指令算出，它的定义块必须支配循环前置块，
     * 这样每轮调用看到的参数值才一样。
     */
    private static CallInstr findCall(Set<IrBasicBlock> loop, IrBasicBlock preheader, ControlFlow flow,
                                      FunctionEffects effects, Set<CallInstr> cached) {
        for (IrBasicBlock block : loop) {
            for (Instr instr : block.GetInstrList()) {
                if (!(instr instanceof CallInstr call) || cached.contains(call) ||
                    !effects.isPure(call.GetTargetFunction())) continue;
                boolean invariant = true;
                for (IrValue argument : call.GetParamList()) {
                    if (argument instanceof Instr definition &&
                        !flow.dominators.get(preheader).contains(definition.GetInBasicBlock())) invariant = false;
                }
                if (invariant) return call;
            }
        }
        return null;
    }

    /**
     * 将原调用点拆成检查、计算和继续执行三部分。先判断结果是否已经存在，
     * 未命中就执行原调用并写回结果和标志，命中则跳过计算。
     * 两条路径都在继续执行的块里读取缓存，再接上原来调用之后的指令。
     */
    private static void cache(CallInstr call, IrFunction function, IrBasicBlock preheader) {
        IrBasicBlock original = call.GetInBasicBlock();
        IrBasicBlock compute = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        IrBasicBlock continuation = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(temporary);
        try {
            AllocateInstr flag = new AllocateInstr(IrBaseType.INT32);
            AllocateInstr result = new AllocateInstr(call.GetIrType());
            IrBasicBlock entry = function.GetBasicBlocks().get(0);
            entry.AddInstrBeforeTerminator(flag);
            entry.AddInstrBeforeTerminator(result);
            // 存储空间在函数入口分配，有效标志却在每次从循环外进入时清零。
            // 这样内层循环重新开始时不会沿用上次的结果。
            StoreInstr initialize = new StoreInstr(IrSupport.constant(0, IrBaseType.INT32), flag);
            preheader.AddInstrBeforeTerminator(initialize);

            int callIndex = original.GetInstrList().indexOf(call);
            List<Instr> suffix = new ArrayList<>(original.GetInstrList().subList(callIndex + 1, original.GetInstrList().size()));
            original.GetInstrList().subList(callIndex, original.GetInstrList().size()).clear();
            IrBuilder.SetCurrentBasicBlock(continuation);
            LoadInstr cachedValue = new LoadInstr(result);
            if (utils.CompilerTrace.active()) OptimizationTrace.note(call, "循环前置块 " + preheader.GetIrName()
                + " 清标志 " + flag.GetIrName() + "，首次到 " + compute.GetIrName() + " 计算，之后到 "
                + continuation.GetIrName() + " 读取 " + result.GetIrName());
            // 先把原使用者改成读取缓存，后面才插入写缓存的指令。写入的数据仍来自真实调用，
            // 避免将尚未写入的缓存值当作数据来源。
            call.ModifyAllUsersToNewValue(cachedValue);
            for (Instr instr : suffix) continuation.AddInstr(instr);

            // 原位置只负责检查标志。已经保存结果的路径直接转到继续执行块，
            // 尚未计算的路径才进入包含原调用的计算块。
            IrBuilder.SetCurrentBasicBlock(original);
            LoadInstr initialized = new LoadInstr(flag);
            CompareInstr ready = new CompareInstr("!=", initialized, IrSupport.constant(0, IrBaseType.INT32));
            // 已算过就直接到汇合块。第一次则先调用，再写结果，最后把有效标志置一。
            BranchInstr check = new BranchInstr(ready, continuation, compute);
            IrBuilder.SetCurrentBasicBlock(compute);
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
            int index = function.GetBasicBlocks().indexOf(original) + 1;
            function.GetBasicBlocks().add(index, compute);
            function.GetBasicBlocks().add(index + 1, continuation);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
