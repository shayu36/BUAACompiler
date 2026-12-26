package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 当全部自调用结束后只需直接返回时，可将递归改写成循环。首次进入时保存形参，
 * 后续用新实参更新同一组槽，再跳回原入口。
 * 自调用之后若还要进行计算或执行其他路径，当前层的状态仍有用途，此时保留原函数的递归控制流。
 */
public final class TailRecursion {
    /** 每次先完整检查单个函数，再为通过检查的所有尾调用一起生成回边。 */
    private TailRecursion() { }
    /**
     * 找齐函数内所有自调用，核对它们是否紧挨返回且结果原样返回。随后在原入口前增加初始化块，
     * 把原入口当作循环头。
     * 普通返回路径仍然结束函数，原来的尾调用路径改成更新参数后回到循环头。
     */
    public static void run(IrFunction function) {
        if (function.GetBasicBlocks().isEmpty() || function.IsMainFunction()) return;
        List<CallInstr> tails = new ArrayList<>();
        Set<IrValue> slots = IrSupport.scalarSlots(function);
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            List<Instr> list = block.GetInstrList();
            for (int i = 0; i < list.size(); i++) {
                Instr instr = list.get(i);
                // 复用同一栈帧会让局部数组的地址在各轮重合，因此只处理能独立跟踪的局部标量槽。
                if (instr instanceof AllocateInstr && !slots.contains(instr)) return;
                if (!(instr instanceof CallInstr call) || call.GetTargetFunction() != function) continue;
                // 只有自调用紧挨块尾的返回，且返回值原样来自这次调用或两者都无值，才能消去这一层等待返回的过程。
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
                // 新入口只执行一次，保存首次调用的实参。原入口每轮重新读槽，读到的是这一轮的参数。
                IrBuilder.SetCurrentBasicBlock(entry);
                AllocateInstr slot = new AllocateInstr(parameter.GetIrType());
                parameters.add(slot);
                IrBuilder.SetCurrentBasicBlock(header);
                LoadInstr current = new LoadInstr(slot);
                header.GetInstrList().remove(current);
                header.GetInstrList().add(i, current);
                utils.CompilerTrace.derive(slot, "尾递归形参槽", parameter, function);
                utils.CompilerTrace.derive(current, "尾递归读取当前参数", function);
                parameter.ModifyAllUsersToNewValue(current);
                IrBuilder.SetCurrentBasicBlock(entry);
                StoreInstr initial = new StoreInstr(parameter, slot);
                utils.CompilerTrace.derive(initial, "尾递归初始参数", function);
            }
            IrBuilder.SetCurrentBasicBlock(entry);
            JumpInstr first = new JumpInstr(header);
            utils.CompilerTrace.derive(first, "进入尾递归循环", function);
            function.GetBasicBlocks().add(0, entry);
            for (CallInstr call : tails) {
                IrBasicBlock block = call.GetInBasicBlock();
                List<Instr> list = block.GetInstrList();
                // 实参表达式由原调用之前的指令产生。先保留全部实参结果，再移除尾部的调用和返回，
                // 随后逐项更新参数槽，避免新写入的值影响其他实参。
                List<IrValue> arguments = List.copyOf(call.GetParamList());
                IrSupport.detach(list.remove(list.size() - 1));
                IrSupport.detach(list.remove(list.size() - 1));
                IrBuilder.SetCurrentBasicBlock(block);
                for (int i = 0; i < arguments.size(); i++) {
                    StoreInstr store = new StoreInstr(arguments.get(i), parameters.get(i));
                    utils.CompilerTrace.derive(store, "尾递归参数更新", call);
                    if (utils.CompilerTrace.active()) OptimizationTrace.note(call, "第 " + (i + 1) + " 个递归实参 "
                        + arguments.get(i).GetIrName() + " 写入 " + parameters.get(i).GetIrName());
                }
                JumpInstr next = new JumpInstr(header);
                utils.CompilerTrace.derive(next, "尾递归回边", call);
            }
        } finally {
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
