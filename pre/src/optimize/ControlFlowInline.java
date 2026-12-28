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
    /**
     * 多块内联通过静态入口处理。私有构造函数避免建立共享的副本状态，
     * 每个调用点分别创建基本块、返回位置和跳转目标。
     */
    private ControlFlowInline() { }
    /**
     * 在传入模块中展开带分支的短函数，使被调函数内部的判断和调用者的实参能够一起化简。
     * 分支和出口都要复制，多个调用点重复展开会扩大函数体。
     * 因此先收集本轮原有的调用点，再按每个调用者二百四十条指令的额度选择。
     * 内联后真正走哪条路径仍由原条件决定。当实参足以确定条件时，后续控制流化简就可以去掉不再执行的路径。
     */
    public static void run(IrModule module) {
        for (IrFunction caller : module.GetFunctions()) {
            int budget = 240;
            List<CallInstr> calls = new ArrayList<>();
            // 把收集与改写分开。内联一次会拆分调用者的块，后面的调用点即使被移动，仍能通过原指令对象找到新位置。
            for (IrBasicBlock b : caller.GetBasicBlocks()) for (Instr i : b.GetInstrList())
                if (i instanceof CallInstr call) calls.add(call);
            for (CallInstr call : calls) {
                IrFunction callee = call.GetTargetFunction();
                // 负数表示结构不合适。其余情况还要排除自调用，并检查整段能否放入剩余额度，真正展开才扣减。
                int size = size(callee);
                if (callee == caller || size < 0 || size > budget) continue;
                inline(call, caller);
                budget -= size;
            }
        }
    }
    /**
     * 估计传入函数的复制规模，并检查它能否按当前的多块内联方式展开。合格时返回总指令数，否则返回负一。
     * 候选包含二到八个基本块且至多六十条指令。利用支配关系检查回边，避免把循环复制到每个调用点。
     * 带有其他调用、输入输出或局部数组的函数也被排除，减少嵌套展开和额外存储开销。
     */
    private static int size(IrFunction function) {
        if (function.GetBasicBlocks().size() < 2 || function.GetBasicBlocks().size() > 8) return -1;
        // 从各块的后继检查有没有边跳回本块必经的前驱。如果目标支配起点，就发现回边，不再把它当作无循环函数。
        ControlFlow flow = new ControlFlow(function);
        flow.computeDominators();
        for (IrBasicBlock block : flow.blocks) for (IrBasicBlock next : flow.successors.get(block))
            if (flow.dominators.get(block).contains(next)) return -1;
        int size = 0;
        for (IrBasicBlock block : function.GetBasicBlocks()) for (Instr instr : block.GetInstrList()) {
            // 逐条累加可以在超过上限时立即结束。包含输入输出的调用也按调用处理，避免复制后还要继续处理新的调用点。
            if (++size > 60 || IrSupport.isCall(instr)) return -1;
            if (instr instanceof AllocateInstr alloc && alloc.GetTargetType().IsArrayType()) return -1;
        }
        return size;
    }
    /**
     * 把第一个参数指定的调用展开为第二个参数所指函数中的一组基本块，保留被调函数内部原有的分支结构。
     * 在调用处拆开原块。前半段进入函数副本，
     * 原来调用之后的语句集中放进继续执行的汇合块，所有返回路径都回到这里。
     * 为原基本块和中间定义建立副本映射，保证分支只跳向本次副本中的目标，计算只使用本次实参和相应的新定义。
     * 有返回值时，每条返回路径把自己的结果写入同一个局部位置，
     * 汇合后读取一次。这样多处返回也能为原调用提供唯一的结果。
     */
    private static void inline(CallInstr call, IrFunction caller) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        // 从调用指令重新读取当前所属块。之前在同一个块中的其他调用已经展开时，这个位置可能已经变了。
        IrBasicBlock origin = call.GetInBasicBlock();
        IrFunction callee = call.GetTargetFunction();
        // 对应表把旧的块、形参和指令分别映射到新块、实际参数和复制出来的结果。列表另行保留副本的排列顺序。
        Map<IrValue,IrValue> values = new HashMap<>();
        List<IrBasicBlock> clones = new ArrayList<>();
        // 分支可能跳到后面才会复制的块。先把所有新块建好，复制跳转指令时就有了对应的目标。
        for (IrBasicBlock block : callee.GetBasicBlocks()) {
            IrBasicBlock copy = new IrBasicBlock(IrBuilder.GetBasicBlockName(), caller);
            clones.add(copy);
            values.put(block, copy);
        }
        // 用实参填好形参对应关系。汇合块以后接收所有返回路径，临时块只收集准备放到调用者入口的分配指令。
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
                utils.CompilerTrace.derive(result, "内联返回槽", call);
                // 这块返回值空间必须在任何一条分支写入之前存在，因此把分配挪到调用者的入口开头。
                result.SetInBasicBlock(entry);
                entry.GetInstrList().add(0, result);
            }
            // 复制时还可能遇到尚未建立的新定义。先把需要检查操作数的指令收集起来，等全部复制完成再处理。
            List<Instr> patch = new ArrayList<>();
            for (IrBasicBlock block : callee.GetBasicBlocks()) {
                IrBuilder.SetCurrentBasicBlock((IrBasicBlock) values.get(block));
                for (Instr instr : block.GetInstrList()) {
                    Instr copy;
                    // 这里要结束的是刚复制进来的那段代码。保留返回指令会连调用者一起退出，所以改成跳到汇合块。
                    if (instr instanceof ReturnInstr ret) {
                        if (result != null) {
                            // 有返回值的路径先写公共槽。写入的数据暂时仍指向原函数里的值，随后连同其他数据引用一起修正。
                            StoreInstr store = new StoreInstr(ret.GetReturnValue(), result);
                            utils.CompilerTrace.derive(store, "内联写返回值", ret, call);
                            patch.add(store);
                        }
                        // 这里直接跳到新建的汇合块，目标已经正确。无返回值的路径也需要这一跳，不能落入其他分支的副本。
                        JumpInstr jump = new JumpInstr(continuation);
                        utils.CompilerTrace.derive(jump, "内联返回汇合", ret, call);
                        continue;
                    } else if (instr instanceof BranchInstr branch) {
                        // 保留原条件和两条原目标作为临时引用。普通跳转也暂用旧目标，其他计算沿用单块复制的指令构造过程。
                        copy = new BranchInstr(branch.GetCond(), branch.GetTrueBlock(), branch.GetFalseBlock());
                    } else if (instr instanceof JumpInstr jump) copy = new JumpInstr(jump.GetTargetBlock());
                    else copy = SmallFunctionInline.copy(instr, Map.of());
                    utils.CompilerTrace.derive(copy, "多块内联", instr, call);
                    // 记下旧指令对应的新结果，后面统一修补前向引用和跨块引用时才能找到它。
                    values.put(instr, copy);
                    patch.add(copy);
                }
            }
            // 等所有新定义都齐了，再把指令引用的值和跳转目标换成对应副本。新旧值各自的使用记录也要一起更新。
            for (Instr instr : patch) {
                List<IrValue> operands = instr.GetUseValueList();
                for (int i = 0; i < operands.size(); i++) {
                    // 每个操作数既可能是数据也可能是跳转目标。只有对应表里存在不同的新对象时才更换，外部常量直接沿用。
                    IrValue old = operands.get(i), replacement = values.get(old);
                    if (replacement != null && replacement != old) {
                        // 改掉操作数列表只更新了使用者这一端。还要在旧值处撤销这次使用，并在新值处增加反向记录。
                        old.DeleteUser(instr);
                        operands.set(i, replacement);
                        replacement.AddUse(new IrUse(instr, replacement));
                    }
                }
            }
            int index = origin.GetInstrList().indexOf(call);
            // 先取出原调用后面的指令。汇合块要先读出返回值，后续指令才能用这个值继续计算。
            List<Instr> suffix = new ArrayList<>(origin.GetInstrList().subList(index + 1, origin.GetInstrList().size()));
            // 先把调用本身和后半段从原块切掉，原块现在只剩调用前必须先运行的指令。
            origin.GetInstrList().subList(index, origin.GetInstrList().size()).clear();
            IrBuilder.SetCurrentBasicBlock(continuation);
            OptimizationTrace.inline(call);
            if (result != null) {
                // 汇合后的第一步读取这条路径实际写入的返回值，再把调用结果的全部使用者接到这次读取上。
                LoadInstr returned = new LoadInstr(result);
                utils.CompilerTrace.derive(returned, "读取内联返回槽", call);
                OptimizationTrace.replace(call, returned, "内联返回值");
                call.ModifyAllUsersToNewValue(returned);
            }
            // 接回原调用后面的指令，解除原调用对实参的引用，再切回前半段放置通往副本入口的跳转。
            for (Instr instr : suffix) continuation.AddInstr(instr);
            IrSupport.detach(call);
            IrBuilder.SetCurrentBasicBlock(origin);
            // 原来发起调用的位置改成跳进副本的入口。无论副本里有几个返回点，后续代码都只保留一份。
            JumpInstr enter = new JumpInstr(clones.get(0));
            utils.CompilerTrace.derive(enter, "内联入口", call);
            // 在副本之后排入汇合块，再将整组块插到原块之后。最后恢复先前的函数和指令插入位置。
            clones.add(continuation);
            caller.GetBasicBlocks().addAll(caller.GetBasicBlocks().indexOf(origin) + 1, clones);
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
