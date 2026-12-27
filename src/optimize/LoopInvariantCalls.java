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
    private LoopInvariantCalls() { }

    /**
     * 沿回边找循环，挑出能在唯一的循环外入口清空标记的调用点。
     * 改写一次就会增加分支和基本块，所以下一轮重新计算控制流和支配关系，最多做十二轮。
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
     * 回边的终点支配起点，这个终点就是循环头。先标记循环头，再从回边起点沿前驱往回找。
     * 这样回溯到循环头就会停下，多条回到同一循环头的边找到的块归到一起。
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
     * 逐个看纯函数的实参是在哪里算出来的。如果定义所在块支配循环前置块，进入循环前这个值就已经确定，
     * 每一轮用的都是同一个值。只要有一个参数可能随迭代变化，就不能沿用上次的结果。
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
     * 在原调用处先检查有没有存过结果。存过就直接去读，没存过才进入新块执行调用。
     * 两条路径最后都从同一处读出结果，再执行原来跟在调用后面的指令。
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
            // 函数入口只分配空间。每次从循环外进来才清零标记，这样下一轮还能复用，整个循环重新开始时又会重新计算。
            StoreInstr initialize = new StoreInstr(IrSupport.constant(0, IrBaseType.INT32), flag);
            preheader.AddInstrBeforeTerminator(initialize);

            int callIndex = original.GetInstrList().indexOf(call);
            List<Instr> suffix = new ArrayList<>(original.GetInstrList().subList(callIndex + 1, original.GetInstrList().size()));
            original.GetInstrList().subList(callIndex, original.GetInstrList().size()).clear();
            IrBuilder.SetCurrentBasicBlock(continuation);
            LoadInstr cachedValue = new LoadInstr(result);

            // 先改掉原来读取调用结果的地方，再补上写缓存的指令。顺序反过来，连写入的数据也会变成从缓存里读出来的旧值。
            call.ModifyAllUsersToNewValue(cachedValue);
            for (Instr instr : suffix) continuation.AddInstr(instr);

            // 原调用所在的块现在只读标记，据此决定要不要执行这次调用。
            IrBuilder.SetCurrentBasicBlock(original);
            LoadInstr initialized = new LoadInstr(flag);
            CompareInstr ready = new CompareInstr("!=", initialized, IrSupport.constant(0, IrBaseType.INT32));
            // 标记为一就跳过计算。第一次走到这里先执行调用，再存返回值，最后把标记置一。
            BranchInstr check = new BranchInstr(ready, continuation, compute);
            IrBuilder.SetCurrentBasicBlock(compute);
            compute.AddInstr(call);
            new StoreInstr(call, result);
            new StoreInstr(IrSupport.constant(1, IrBaseType.INT32), flag);
            new JumpInstr(continuation);

            int index = function.GetBasicBlocks().indexOf(original) + 1;
            function.GetBasicBlocks().add(index, compute);
            function.GetBasicBlocks().add(index + 1, continuation);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
