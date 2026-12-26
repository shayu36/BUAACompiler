package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.use.IrUse;
import midend.llvm.value.*;
import java.util.*;

/**
 * 把带条件分支的短函数展开到调用处。每个原基本块都有副本，所有返回路径汇合到同一个新块，
 * 再继续执行调用之后的代码。
 */
public final class ControlFlowInline {
    /** 每次内联都为当前调用点单独构造新基本块和新指令，其他调用点的跳转目标不受影响。 */
    private ControlFlowInline() { }
    /**
     * 先收集一个函数里的原调用点，再逐个计算内联代价。每个调用者用 240 条指令的预算控制复制量，
     * 避免边插块边重复处理新内容。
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
     * 用支配关系判断是否存在回边，再统计整段指令数。这里选择两到八个基本块、
     * 至多六十条指令的无循环叶函数，并排除局部数组分配。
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
     * 在调用点拆开原块，前半段改为跳到被调函数的入口副本，后半段放进汇合块。
     * 各条返回路径先把自己的结果写入同一个局部槽，再跳到汇合块。汇合后读一次这个槽，
     * 就得到原来调用的返回值。
     */
    private static void inline(CallInstr call, IrFunction caller) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBasicBlock origin = call.GetInBasicBlock();
        IrFunction callee = call.GetTargetFunction();
        Map<IrValue,IrValue> values = new HashMap<>();
        List<IrBasicBlock> clones = new ArrayList<>();
        // 先给所有块分配新身份。这样即使条件分支指向尚未复制指令的块，也能找到正确的目标。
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
            // 有返回值时在调用者入口建立统一的结果槽。各条返回路径只负责写入本路径的值，
            // 汇合处通过同一地址读取实际到达的结果。
            AllocateInstr result = call.DefValue() ? new AllocateInstr(call.GetIrType()) : null;
            if (result != null) {
                IrBasicBlock entry = caller.GetBasicBlocks().get(0);
                utils.CompilerTrace.derive(result, "内联返回槽", call);
                result.SetInBasicBlock(entry);
                entry.GetInstrList().add(0, result);
            }
            List<Instr> patch = new ArrayList<>();
            for (IrBasicBlock block : callee.GetBasicBlocks()) {
                IrBuilder.SetCurrentBasicBlock((IrBasicBlock) values.get(block));
                for (Instr instr : block.GetInstrList()) {
                    Instr copy;
                    // 原来的返回只应结束这一小段内联代码。改写成跳往汇合块，避免把整个调用者提前返回。
                    if (instr instanceof ReturnInstr ret) {
                        if (result != null) {
                            StoreInstr store = new StoreInstr(ret.GetReturnValue(), result);
                            utils.CompilerTrace.derive(store, "内联写返回值", ret, call);
                            patch.add(store);
                        }
                        JumpInstr jump = new JumpInstr(continuation);
                        utils.CompilerTrace.derive(jump, "内联返回汇合", ret, call);
                        continue;
                    } else if (instr instanceof BranchInstr branch) {
                        copy = new BranchInstr(branch.GetCond(), branch.GetTrueBlock(), branch.GetFalseBlock());
                    } else if (instr instanceof JumpInstr jump) copy = new JumpInstr(jump.GetTargetBlock());
                    else copy = SmallFunctionInline.copy(instr, Map.of());
                    utils.CompilerTrace.derive(copy, "多块内联", instr, call);
                    values.put(instr, copy);
                    patch.add(copy);
                }
            }
            // 所有定义都已经复制好，再统一修补跳转目标和数据引用，同时从旧值删除使用者，给新值补上使用者。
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
            // 暂存原调用之后的指令，等汇合块读出返回值后再接回去。原调用位置换成通往副本入口的跳转。
            List<Instr> suffix = new ArrayList<>(origin.GetInstrList().subList(index + 1, origin.GetInstrList().size()));
            origin.GetInstrList().subList(index, origin.GetInstrList().size()).clear();
            IrBuilder.SetCurrentBasicBlock(continuation);
            OptimizationTrace.inline(call);
            if (result != null) {
                LoadInstr returned = new LoadInstr(result);
                utils.CompilerTrace.derive(returned, "读取内联返回槽", call);
                OptimizationTrace.replace(call, returned, "内联返回值");
                call.ModifyAllUsersToNewValue(returned);
            }
            for (Instr instr : suffix) continuation.AddInstr(instr);
            IrSupport.detach(call);
            IrBuilder.SetCurrentBasicBlock(origin);
            // 原调用位置直接跳到入口副本。所有副本结束后汇入同一个继续执行块，原调用后面的指令只保留一份。
            JumpInstr enter = new JumpInstr(clones.get(0));
            utils.CompilerTrace.derive(enter, "内联入口", call);
            clones.add(continuation);
            caller.GetBasicBlocks().addAll(caller.GetBasicBlocks().indexOf(origin) + 1, clones);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
