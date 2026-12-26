package optimize;

import midend.llvm.instr.*;
import midend.llvm.use.IrUse;
import midend.llvm.value.*;
import java.util.*;

/**
 * 沿数组首地址追踪所有派生地址。最终全是读取时可尝试传播全局初值，
 * 最终全是写入时可删除无人观察的局部数组写入。
 */
final class ArrayUses {
    /** 每次从一个数组根对象开始重新遍历使用关系，待检查的指针只在本次遍历中保存。 */
    private ArrayUses() { }

    /**
     * 用工作队列逐个检查指针的使用者。取元素地址就继续跟踪新指针，
     * 直到每条路径最终都落到指定的读取或写入操作。
     */
    static boolean onlyAccessedBy(IrValue root, Class<? extends Instr> access) {
        Deque<IrValue> pending = new ArrayDeque<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            IrValue pointer = pending.pop();
            for (IrUse use : pointer.GetUseList()) {
                // 指针作为取址的基址时，原数组还可能经派生指针被读写。把新指针加入工作队列，
                // 沿使用关系一直追到最终操作。
                if (use.GetUser() instanceof GepInstr gep && gep.GetUseValueList().get(0) == pointer) {
                    pending.push(gep);
                } else if (!access.isInstance(use.GetUser())) {
                    return false;
                // 写入指令的第一个操作数是被保存的数据。若把指针本身存了出去，其他地方就可能通过它访问数组。
                } else if (use.GetUser() instanceof StoreInstr store && store.GetUseValueList().get(0) == pointer) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 第一遍找出只被写入的局部数组。第二遍从每条写入沿元素地址回溯，根对象属于这些数组就删除写入，
     * 并解除相关引用。
     */
    static void removeWriteOnlyStores(IrFunction function) {
        Set<IrValue> writeOnly = new HashSet<>();
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof AllocateInstr alloc && alloc.GetTargetType().IsArrayType() &&
                    onlyAccessedBy(alloc, StoreInstr.class)) writeOnly.add(alloc);
            }
        }
        if (writeOnly.isEmpty()) return;
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            block.GetInstrList().removeIf(instr -> {
                if (!(instr instanceof StoreInstr)) return false;
                IrValue address = instr.GetUseValueList().get(1);
                while (address instanceof GepInstr gep) address = gep.GetUseValueList().get(0);
                if (!writeOnly.contains(address)) return false;
                if (utils.CompilerTrace.active()) OptimizationTrace.note(instr, "只写数组 " + address.GetIrName() + "，移除本处 store");
                IrSupport.detach(instr);
                return true;
            });
        }
    }
}
