package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 如果递归调用一返回，本层就把同一个结果交给上一层，那么本层已经没有剩下的计算了。
 * 把下次调用的实参写进参数槽，再跳回函数体开头，就能在同一层栈帧里继续执行。
 */
public final class TailRecursion {
    /**
     * 尾调用位置和形参槽都属于正在改写的函数。每次独立收集，私有构造函数使转换过程无需维护跨函数的实例状态。
     */
    private TailRecursion() { }
    /**
     * 消除传入函数末尾的直接自调用，使不同递归层能够复用同一个栈帧，避免递归深度带来的重复建帧和返回。
     * 如果每个自调用之后都直接返回本次调用的结果，
     * 或无值调用后立即返回，本层就没有等待下一层结束才能完成的工作。
     * 函数新增的入口只负责保存首次实参。原入口作为循环头，
     * 每轮从形参位置取得当前值，尾调用处则写入下一组已求出的实参并跳回。
     * 普通返回点仍负责结束函数。如果递归返回后还要参与计算，就必须保留本层未完成的工作，当前转换不适用。
     * 生成的汇编中，这类自调用会变成函数内部的回跳，参数更新仍然保留，递归层层返回的过程可以省去。
     */
    public static void run(IrFunction function) {
        // 没有函数体就找不到循环头，主函数也不参加这里的自调用改写。先收集候选，检查全部通过之前不动任何块。
        if (function.GetBasicBlocks().isEmpty() || function.IsMainFunction()) return;
        List<CallInstr> tails = new ArrayList<>();
        Set<IrValue> slots = IrSupport.scalarSlots(function);
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            List<Instr> list = block.GetInstrList();
            for (int i = 0; i < list.size(); i++) {
                Instr instr = list.get(i);
                // 各轮会共用一份局部空间。若递归时还要用到上一层数组的地址，两层数据就可能互相覆盖，所以这里只保留能独立追踪的标量槽。
                if (instr instanceof AllocateInstr && !slots.contains(instr)) return;
                // 只检查目标就是当前函数的调用。普通调用保留原来的跳转和返回过程。
                if (!(instr instanceof CallInstr call) || call.GetTargetFunction() != function) continue;
                // 自调用后面必须紧跟块尾的返回。返回值要么原样来自这次调用，要么两边都没有值，否则本层还有事情要做。
                if (i != list.size() - 2 || !(list.get(i + 1) instanceof ReturnInstr ret) ||
                    (ret.GetReturnValue() != call && !(ret.GetReturnValue() == null && call.GetIrType().IsVoidType()))) return;
                tails.add(call);
            }
        }
        // 没有可改写的位置就不用创建额外的参数槽。否则先保存原来的指令生成位置。
        if (tails.isEmpty()) return;
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        // 原入口保留所有计算。另建入口只负责初次赋值，回边要绕过它，避免每轮都恢复为首次传入的参数。
        IrBasicBlock header = function.GetBasicBlocks().get(0);
        IrBasicBlock entry = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        List<AllocateInstr> parameters = new ArrayList<>();
        IrBuilder.SetCurrentFunction(function);
        try {
            for (int i = 0; i < function.GetParameterList().size(); i++) {
                IrValue parameter = function.GetParameterList().get(i);
                // 新入口只执行一次，把首次传入的值存好。读参数的指令放在原入口，每次跳回来都能读到刚更新的参数。
                IrBuilder.SetCurrentBasicBlock(entry);
                // 按每个形参原来的类型分配槽，按位置保存下来，下一次递归的第几个实参就写回第几个槽。
                AllocateInstr slot = new AllocateInstr(parameter.GetIrType());
                parameters.add(slot);
                IrBuilder.SetCurrentBasicBlock(header);
                LoadInstr current = new LoadInstr(slot);
                // 新建读取默认追加在块尾，把它移动到原入口最前面。这样原来引用形参的计算都会在读出新值之后执行。
                header.GetInstrList().remove(current);
                header.GetInstrList().add(i, current);
                utils.CompilerTrace.derive(slot, "尾递归形参槽", parameter, function);
                utils.CompilerTrace.derive(current, "尾递归读取当前参数", function);
                // 先把函数体里原来用形参的地方换成读槽的结果，再插入保存初值的指令。这样首次写入仍取自真正传进来的参数。
                parameter.ModifyAllUsersToNewValue(current);
                IrBuilder.SetCurrentBasicBlock(entry);
                StoreInstr initial = new StoreInstr(parameter, slot);
                utils.CompilerTrace.derive(initial, "尾递归初始参数", function);
            }
            // 初值全部准备好才跳到循环头。把新块排到函数列表第一位，让真正的外部调用从初始化开始。
            IrBuilder.SetCurrentBasicBlock(entry);
            JumpInstr first = new JumpInstr(header);
            utils.CompilerTrace.derive(first, "进入尾递归循环", function);
            function.GetBasicBlocks().add(0, entry);
            for (CallInstr call : tails) {
                IrBasicBlock block = call.GetInBasicBlock();
                List<Instr> list = block.GetInstrList();
                // 各个实参在到达调用点时已经算好。先记下所有结果再移除调用和返回，随后逐一写回。
                // 即使两个参数要互换，也不会因为先写了其中一个而丢掉它的旧值。
                List<IrValue> arguments = List.copyOf(call.GetParamList());
                // 顺序从后往前，先移除块尾的返回，再移除紧挨它的递归调用。实参的计算已经排在前面，仍然保留。
                IrSupport.detach(list.remove(list.size() - 1));
                IrSupport.detach(list.remove(list.size() - 1));
                IrBuilder.SetCurrentBasicBlock(block);
                for (int i = 0; i < arguments.size(); i++) {
                    // 各个新实参来自改写前已经算好的结果，逐个写入对应槽。下一次进入循环头时再统一读出这一组值。
                    StoreInstr store = new StoreInstr(arguments.get(i), parameters.get(i));
                    utils.CompilerTrace.derive(store, "尾递归参数更新", call);
                    if (utils.CompilerTrace.active()) OptimizationTrace.note(call, "第 " + (i + 1) + " 个递归实参 "
                        + arguments.get(i).GetIrName() + " 写入 " + parameters.get(i).GetIrName());
                }
                // 最后补回边。没有递归调用的普通返回路径保持原样，仍可结束整个函数。
                JumpInstr next = new JumpInstr(header);
                utils.CompilerTrace.derive(next, "尾递归回边", call);
            }
        } finally {
            // 恢复原来的指令插入位置，避免之后的变换把代码误接在刚生成的回边后面。
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
