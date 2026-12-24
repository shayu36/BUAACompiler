package optimize;

import midend.llvm.instr.*;
import midend.llvm.use.IrUse;
import midend.llvm.value.*;
import java.util.*;

/** Follow derived addresses. A call, pointer store or unknown consumer is an escape. */
final class ArrayUses {
    private ArrayUses() { }

    static boolean onlyAccessedBy(IrValue root, Class<? extends Instr> access) {
        Deque<IrValue> pending = new ArrayDeque<>();
        pending.add(root);
        while (!pending.isEmpty()) {
            IrValue pointer = pending.pop();
            for (IrUse use : pointer.GetUseList()) {
                if (use.GetUser() instanceof GepInstr gep && gep.GetUseValueList().get(0) == pointer) {
                    pending.push(gep);
                } else if (!access.isInstance(use.GetUser())) {
                    return false;
                } else if (use.GetUser() instanceof StoreInstr store && store.GetUseValueList().get(0) == pointer) {
                    return false;
                }
            }
        }
        return true;
    }

    static void removeWriteOnlyStores(IrFunction function) {
        Set<IrValue> writeOnly = new HashSet<>();
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof AllocateInstr alloc && alloc.GetTargetType().IsArrayType() &&
                    onlyAccessedBy(alloc, StoreInstr.class)) writeOnly.add(alloc);
            }
        }
        if (writeOnly.isEmpty()) return;
        // Drop only the store. DCE will retain calls and I/O producing its operands.
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            block.GetInstrList().removeIf(instr -> {
                if (!(instr instanceof StoreInstr)) return false;
                IrValue address = instr.GetUseValueList().get(1);
                while (address instanceof GepInstr gep) address = gep.GetUseValueList().get(0);
                if (!writeOnly.contains(address)) return false;
                IrSupport.detach(instr);
                return true;
            });
        }
    }
}
