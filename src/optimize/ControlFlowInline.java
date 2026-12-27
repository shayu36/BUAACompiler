package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.use.IrUse;
import midend.llvm.value.*;
import java.util.*;

/**
 * 带分支的函数可能从好几个地方返回。把函数体搬到调用处时，给每个基本块建一份副本，
 * 让各个返回点都跳到同一个汇合块，从那里接着执行调用之后的代码。
 */
public final class ControlFlowInline {
    private ControlFlowInline() { }
    /**
     * 先记下原有的调用点，再逐个展开。这样复制进来的基本块不会干扰本轮遍历。
     * 同一个调用者最多用二百四十条指令的预算，展开一次就扣掉相应的指令数。
     */
    public static void run(IrModule module) {
        for (IrFunction caller : module.GetFunctions()) {
            int budget = 240;
            List<CallInstr> calls = new ArrayList<>();
            for (IrBasicBlock b : caller.GetBasicBlocks()) for (Instr i : b.GetInstrList())
                if (i instanceof CallInstr call) calls.add(call);
            for (CallInstr call : calls) {
                IrFunction callee = call.GetTargetFunction();
                int size = size(callee);
                if (callee == caller || size < 0 || size > budget) continue;
                inline(call, caller);
                budget -= size;
            }
        }
    }
    /**
     * 如果跳转目标支配当前块，这条边就能回到已经经过的块，说明函数里有循环。
     * 这里只展开没有循环、其他调用和局部数组的短函数，要求有二到八个块，指令总数不超过六十条。
     */
    private static int size(IrFunction function) {
        if (function.GetBasicBlocks().size() < 2 || function.GetBasicBlocks().size() > 8) return -1;
        ControlFlow flow = new ControlFlow(function);
        flow.computeDominators();
        for (IrBasicBlock block : flow.blocks) for (IrBasicBlock next : flow.successors.get(block))
            if (flow.dominators.get(block).contains(next)) return -1;
        int size = 0;
        for (IrBasicBlock block : function.GetBasicBlocks()) for (Instr instr : block.GetInstrList()) {
            if (++size > 60 || IrSupport.isCall(instr)) return -1;
            if (instr instanceof AllocateInstr alloc && alloc.GetTargetType().IsArrayType()) return -1;
        }
        return size;
    }
    /**
     * 沿调用指令把原块分成两段。前段跳进复制出来的函数体，后段移到汇合块。
     * 不同路径算出的返回值都写到同一个位置，汇合后读到的就是实际走过的那条路径留下的值。
     */
    private static void inline(CallInstr call, IrFunction caller) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBasicBlock origin = call.GetInBasicBlock();
        IrFunction callee = call.GetTargetFunction();
        Map<IrValue,IrValue> values = new HashMap<>();
        List<IrBasicBlock> clones = new ArrayList<>();
        // 分支可能跳到后面才会复制的块。先把所有新块建好，复制跳转指令时就有了对应的目标。
        for (IrBasicBlock block : callee.GetBasicBlocks()) {
            IrBasicBlock copy = new IrBasicBlock(IrBuilder.GetBasicBlockName(), caller);
            clones.add(copy);
            values.put(block, copy);
        }
        for (int i = 0; i < call.GetParamList().size(); i++) values.put(callee.GetParameterList().get(i), call.GetParamList().get(i));
        IrBasicBlock continuation = new IrBasicBlock(IrBuilder.GetBasicBlockName(), caller);
        IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(), caller);
        IrBuilder.SetCurrentFunction(caller);
        IrBuilder.SetCurrentBasicBlock(temporary);
        try {
            // 调用有返回值时，在调用者的入口分配一处空间。各个返回点共用它，汇合后只需读取一次。
            AllocateInstr result = call.DefValue() ? new AllocateInstr(call.GetIrType()) : null;
            if (result != null) {
                IrBasicBlock entry = caller.GetBasicBlocks().get(0);

                result.SetInBasicBlock(entry);
                entry.GetInstrList().add(0, result);
            }
            List<Instr> patch = new ArrayList<>();
            for (IrBasicBlock block : callee.GetBasicBlocks()) {
                IrBuilder.SetCurrentBasicBlock((IrBasicBlock) values.get(block));
                for (Instr instr : block.GetInstrList()) {
                    Instr copy;
                    // 这里要结束的是刚复制进来的那段代码。保留返回指令会连调用者一起退出，所以改成跳到汇合块。
                    if (instr instanceof ReturnInstr ret) {
                        if (result != null) {
                            StoreInstr store = new StoreInstr(ret.GetReturnValue(), result);

                            patch.add(store);
                        }
                        JumpInstr jump = new JumpInstr(continuation);

                        continue;
                    } else if (instr instanceof BranchInstr branch) {
                        copy = new BranchInstr(branch.GetCond(), branch.GetTrueBlock(), branch.GetFalseBlock());
                    } else if (instr instanceof JumpInstr jump) copy = new JumpInstr(jump.GetTargetBlock());
                    else copy = SmallFunctionInline.copy(instr, Map.of());

                    values.put(instr, copy);
                    patch.add(copy);
                }
            }
            // 等所有新定义都齐了，再把指令引用的值和跳转目标换成对应副本。新旧值各自的使用记录也要一起更新。
            for (Instr instr : patch) {
                List<IrValue> operands = instr.GetUseValueList();
                for (int i = 0; i < operands.size(); i++) {
                    IrValue old = operands.get(i), replacement = values.get(old);
                    if (replacement != null && replacement != old) {
                        old.DeleteUser(instr);
                        operands.set(i, replacement);
                        replacement.AddUse(new IrUse(instr, replacement));
                    }
                }
            }
            int index = origin.GetInstrList().indexOf(call);
            // 先取出原调用后面的指令。汇合块要先读出返回值，后续指令才能用这个值继续计算。
            List<Instr> suffix = new ArrayList<>(origin.GetInstrList().subList(index + 1, origin.GetInstrList().size()));
            origin.GetInstrList().subList(index, origin.GetInstrList().size()).clear();
            IrBuilder.SetCurrentBasicBlock(continuation);

            if (result != null) {
                LoadInstr returned = new LoadInstr(result);

                call.ModifyAllUsersToNewValue(returned);
            }
            for (Instr instr : suffix) continuation.AddInstr(instr);
            IrSupport.detach(call);
            IrBuilder.SetCurrentBasicBlock(origin);
            // 原来发起调用的位置改成跳进副本的入口。无论副本里有几个返回点，后续代码都只保留一份。
            JumpInstr enter = new JumpInstr(clones.get(0));

            clones.add(continuation);
            caller.GetBasicBlocks().addAll(caller.GetBasicBlocks().indexOf(origin) + 1, clones);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
