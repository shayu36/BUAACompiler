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
    private TailRecursion() { }
    /**
     * 先检查所有调用自己的位置，确认每一处都能改成跳转，才开始改函数。
     * 新入口负责保存初始参数，原入口变成循环头。递归分支负责更新参数并跳回去，普通返回仍然退出函数。
     */
    public static void run(IrFunction function) {
        if (function.GetBasicBlocks().isEmpty() || function.IsMainFunction()) return;
        List<CallInstr> tails = new ArrayList<>();
        Set<IrValue> slots = IrSupport.scalarSlots(function);
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            List<Instr> list = block.GetInstrList();
            for (int i = 0; i < list.size(); i++) {
                Instr instr = list.get(i);
                // 各轮会共用一份局部空间。若递归时还要用到上一层数组的地址，两层数据就可能互相覆盖，所以这里只保留能独立追踪的标量槽。
                if (instr instanceof AllocateInstr && !slots.contains(instr)) return;
                if (!(instr instanceof CallInstr call) || call.GetTargetFunction() != function) continue;
                // 自调用后面必须紧跟块尾的返回。返回值要么原样来自这次调用，要么两边都没有值，否则本层还有事情要做。
                if (i != list.size() - 2 || !(list.get(i + 1) instanceof ReturnInstr ret) ||
                    (ret.GetReturnValue() != call && !(ret.GetReturnValue() == null && call.GetIrType().IsVoidType()))) return;
                tails.add(call);
            }
        }
        if (tails.isEmpty()) return;
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        IrBasicBlock header = function.GetBasicBlocks().get(0);
        IrBasicBlock entry = new IrBasicBlock(IrBuilder.GetBasicBlockName(), function);
        List<AllocateInstr> parameters = new ArrayList<>();
        IrBuilder.SetCurrentFunction(function);
        try {
            for (int i = 0; i < function.GetParameterList().size(); i++) {
                IrValue parameter = function.GetParameterList().get(i);
                // 新入口只执行一次，把首次传入的值存好。读参数的指令放在原入口，每次跳回来都能读到刚更新的参数。
                IrBuilder.SetCurrentBasicBlock(entry);
                AllocateInstr slot = new AllocateInstr(parameter.GetIrType());
                parameters.add(slot);
                IrBuilder.SetCurrentBasicBlock(header);
                LoadInstr current = new LoadInstr(slot);
                header.GetInstrList().remove(current);
                header.GetInstrList().add(i, current);

                // 先把函数体里原来用形参的地方换成读槽的结果，再插入保存初值的指令。这样首次写入仍取自真正传进来的参数。
                parameter.ModifyAllUsersToNewValue(current);
                IrBuilder.SetCurrentBasicBlock(entry);
                StoreInstr initial = new StoreInstr(parameter, slot);
            }
            IrBuilder.SetCurrentBasicBlock(entry);
            JumpInstr first = new JumpInstr(header);

            function.GetBasicBlocks().add(0, entry);
            for (CallInstr call : tails) {
                IrBasicBlock block = call.GetInBasicBlock();
                List<Instr> list = block.GetInstrList();
                // 各个实参在到达调用点时已经算好。先记下所有结果再移除调用和返回，随后逐一写回。
                // 即使两个参数要互换，也不会因为先写了其中一个而丢掉它的旧值。
                List<IrValue> arguments = List.copyOf(call.GetParamList());
                IrSupport.detach(list.remove(list.size() - 1));
                IrSupport.detach(list.remove(list.size() - 1));
                IrBuilder.SetCurrentBasicBlock(block);
                for (int i = 0; i < arguments.size(); i++) {
                    StoreInstr store = new StoreInstr(arguments.get(i), parameters.get(i));
                }
                JumpInstr next = new JumpInstr(header);
            }
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
