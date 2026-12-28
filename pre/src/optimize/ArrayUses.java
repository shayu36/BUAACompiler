package optimize;

import midend.llvm.instr.*;
import midend.llvm.use.IrUse;
import midend.llvm.value.*;
import java.util.*;

/** 沿数组首地址追踪所有派生指针。全程只读的全局数组可以查初值，全程只写的局部数组则没有人使用写入的内容。 */
final class ArrayUses {
    /**
     * 只读和只写判断都从当前数组的使用关系出发。私有构造函数让这些检查共用静态方法，不保留过期的指针访问记录。
     */
    private ArrayUses() { }

    /**
     * 沿第一个参数给出的数组起点追踪所有派生指针，判断最终的数据访问是否都属于第二个参数指定的读或写。
     * 取得元素地址只是形成指针，需要继续检查这个指针又被谁使用。
     * 地址传给其他函数或作为数据存到别处都会让后续用途难以确定。
     * 返回真表示没有找到其他用途。指定读取时可据此证明只读，指定写入时则可以进一步判断哪些局部存储没有观察者。
     */
    static boolean onlyAccessedBy(IrValue root, Class<? extends Instr> access) {
        Deque<IrValue> pending = new ArrayDeque<>();
        // 把数组根地址作为第一个待检查对象。后面每得到一条新的取址指令，就把它也压进去继续查。
        pending.add(root);
        while (!pending.isEmpty()) {
            IrValue pointer = pending.pop();
            for (IrUse use : pointer.GetUseList()) {
                // 取元素地址还没有读写元素。把得到的新指针也放进待查集合，继续看它最后用在了哪里。
                if (use.GetUser() instanceof GepInstr gep && gep.GetUseValueList().get(0) == pointer) {
                    pending.push(gep);
                } else if (!access.isInstance(use.GetUser())) {
                    // 一旦发现不在允许范围内的使用者，数组就不能再按只读或只写处理。
                    return false;
                // 写入的第一项是数据。若数组指针作为这一项被存出去，别处仍能沿它找到原数组，不能把这次使用算成对数组的单纯写入。
                } else if (use.GetUser() instanceof StoreInstr store && store.GetUseValueList().get(0) == pointer) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 清理传入函数中从未读出内容、地址也没有传出去的局部数组写入。
     * 既检查数组本身，也追踪通过元素地址完成的间接写入。
     * 这些内容随本次函数调用结束而消失，保留写入对外部行为没有贡献。
     * 移除后，相关的下标计算和取址也可能逐步变成无用代码。
     * 产生待写数据的指令可能还服务于其他用途，或本身包含输入输出，因此这里仅删除已证明无用的存储。
     */
    static void removeWriteOnlyStores(IrFunction function) {
        Set<IrValue> writeOnly = new HashSet<>();
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 只检查本次调用独占的局部数组。形参数组和全局数组即使在本函数内没有读，函数外仍可能观察到写入。
                if (instr instanceof AllocateInstr alloc && alloc.GetTargetType().IsArrayType() &&
                    onlyAccessedBy(alloc, StoreInstr.class)) writeOnly.add(alloc);
            }
        }
        if (writeOnly.isEmpty()) return;
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            block.GetInstrList().removeIf(instr -> {
                // 删除判断只针对写操作，取出第二个操作数才能找到实际写到的元素地址。
                if (!(instr instanceof StoreInstr)) return false;
                IrValue address = instr.GetUseValueList().get(1);
                // 逐层去掉下标计算得到最初的数组地址，避免漏掉通过多次取址完成的写入。
                while (address instanceof GepInstr gep) address = gep.GetUseValueList().get(0);
                // 回溯得到的根对象必须在只写集合中。其他数组即使碰巧有相同下标，写入也要保留。
                if (!writeOnly.contains(address)) return false;
                if (utils.CompilerTrace.active()) {
                    OptimizationTrace.note(instr, "只写数组 " + address.GetIrName() + "，移除本处 store");
                    utils.CompilerTrace.inspect(instr, "ArrayUses.removeWriteOnlyStores", "沿元素地址回溯到数组 "
                        + utils.CompilerTrace.code(utils.CompilerTrace.value(address)) + "，它只剩写操作，删除 "
                        + utils.CompilerTrace.code(utils.CompilerTrace.value(instr.GetUseValueList().get(1)) + " = "
                            + utils.CompilerTrace.value(instr.GetUseValueList().get(0))) + "。");
                }
                // 指令移出列表前先从源值和目的地址的使用记录里删掉它，后续分析才能看见哪些定义已经没人用了。
                IrSupport.detach(instr);
                return true;
            });
        }
    }
}
