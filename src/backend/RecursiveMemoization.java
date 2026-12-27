package backend;

import midend.llvm.instr.CallInstr;
import midend.llvm.instr.Instr;
import midend.llvm.value.IrBasicBlock;
import midend.llvm.value.IrFunction;
import midend.llvm.value.IrParameter;
import optimize.FunctionEffects;

/**
 * 为重复求解相同子问题的纯递归函数保留最近算出的结果。
 * 每项用十六字节放有效标记、两个参数位置和返回值。命中后可以直接返回，省去这一层及以下的递归。
 */
final class RecursiveMemoization {
    private static final int ENTRIES = 256;
    private final IrFunction function;
    private final String table;

    /** 用函数自己的标签命名结果表，避免两个不同函数碰巧传入相同参数就共用结果。 */
    private RecursiveMemoization(IrFunction function) {
        this.function = function;
        this.table = "__sysy_memo_" + function.GetMipsLabel();
    }

    /**
     * 先确认同一组实参能复用结果，并且一到两个整型参数和整型返回值都放得进表项。
     * 再逐块找同一块里的多次自调用，只有找到这种分支递归才建立结果表。
     */
    static RecursiveMemoization create(IrFunction function, FunctionEffects effects) {
        int parameters = function.GetParameterList().size();
        if (!effects.isPure(function) || !function.GetReturnType().IsInt32Type() ||
            parameters < 1 || parameters > 2) return null;
        for (IrParameter parameter : function.GetParameterList()) {
            if (!parameter.GetIrType().IsInt32Type()) return null;
        }
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            int recursiveCalls = 0;
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof CallInstr call && call.GetTargetFunction() == function) recursiveCalls++;
            }
            if (recursiveCalls >= 2) return new RecursiveMemoization(function);
        }
        return null;
    }

    /** 进入函数先查表。表项有效且实参全部相同，就把已有结果放入返回值寄存器直接返回。未命中才接着建栈执行函数体。 */
    void emitLookup(MipsModule mips) {
        mips.data.append(".align 2\n").append(table).append(": .space ").append(ENTRIES * 16).append('\n');
        address(mips);
        String miss = table + "_miss";
        mips.memory("lw", "$t2", "$t1", 0);
        mips.transfer("beq", "$t2", "$zero", miss);
        // 不同参数可能算出相同的表项位置。还要逐个核对原参数，才能确定这次可以取走旧结果。
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            mips.memory("lw", "$t2", "$t1", 4 + 4 * i);
            mips.transfer("bne", "$t2", "$a" + i, miss);
        }
        mips.memory("lw", "$v0", "$t1", 12);
        mips.transfer("jr", "$ra");
        mips.label(miss);
    }

    /** 下一层递归会改写参数寄存器。先把本层实参存进调用者预留的参数槽，返回时就能找回它们。 */
    void saveArguments(MipsModule mips, MipsFrame frame) {
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            mips.memory("sw", "$a" + i, "$sp", frame.offsetOf(function.GetParameterList().get(i)));
        }
    }

    /** 返回前用本层实参重新定位表项，写入原参数和本次结果。等内容写齐再设置有效标记。 */
    void emitStore(MipsModule mips, MipsFrame frame) {
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            mips.memory("lw", "$a" + i, "$sp", frame.offsetOf(function.GetParameterList().get(i)));
        }
        address(mips);
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            mips.memory("sw", "$a" + i, "$t1", 4 + 4 * i);
        }
        mips.memory("sw", "$v0", "$t1", 12);
        mips.immediate("$t2", 1);
        mips.memory("sw", "$t2", "$t1", 0);
    }

    /**
     * 单参数取低八位选出表项。双参数先把第二个参数左移五位再减去自身，得到它的三十一倍。
     * 将这个结果与第一个参数异或，取低八位选出表项，再乘十六换成相对表头的字节偏移。
     */
    private void address(MipsModule mips) {
        mips.instruction("move", "$t0", "$a0");
        if (function.GetParameterList().size() == 2) {
            mips.instruction("sll", "$t2", "$a1", "5");
            mips.instruction("subu", "$t2", "$t2", "$a1");
            mips.instruction("xor", "$t0", "$t0", "$t2");
        }
        mips.instruction("andi", "$t0", "$t0", Integer.toString(ENTRIES - 1));
        mips.instruction("sll", "$t0", "$t0", "4");
        mips.instruction("la", "$t1", table);
        mips.instruction("addu", "$t1", "$t1", "$t0");
    }
}
