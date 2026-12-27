package optimize;

import midend.llvm.instr.*;
import midend.llvm.use.IrUse;
import midend.llvm.value.*;
import java.util.*;

/** 沿数组首地址追踪所有派生指针。全程只读的全局数组可以查初值，全程只写的局部数组则没有人使用写入的内容。 */
final class ArrayUses {
    private ArrayUses() { }

    /** 从根地址出发，逐个取出待检查的指针。只有每条使用路径最终都符合指定的读写方式，整个数组才通过检查。 */
    static boolean onlyAccessedBy(IrValue root, Class<? extends Instr> access) {
        Deque<IrValue> pending = new ArrayDeque<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            IrValue pointer = pending.pop();
            for (IrUse use : pointer.GetUseList()) {
                // 取元素地址还没有读写元素。把得到的新指针也放进待查集合，继续看它最后用在了哪里。
                if (use.GetUser() instanceof GepInstr gep && gep.GetUseValueList().get(0) == pointer) {
                    pending.push(gep);
                } else if (!access.isInstance(use.GetUser())) {
                    return false;
                // 写入的第一个操作数是被存起来的数据。把指针本身存出去后，别处仍能沿它找到原数组，不能判成只写。
                } else if (use.GetUser() instanceof StoreInstr store && store.GetUseValueList().get(0) == pointer) {
                    return false;
                }
            }
        }
        return true;
    }

    /** 先找出局部数组中只剩写入的那些，再从每条写入的目标地址往回找数组。确认属于这批数组才删除写入并解除引用。 */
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
                // 逐层去掉下标计算得到最初的数组地址，避免漏掉通过多次取址完成的写入。
                while (address instanceof GepInstr gep) address = gep.GetUseValueList().get(0);
                if (!writeOnly.contains(address)) return false;

                IrSupport.detach(instr);
                return true;
            });
        }
    }
}
