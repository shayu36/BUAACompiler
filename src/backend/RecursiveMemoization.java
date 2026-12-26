package backend;

import midend.llvm.instr.CallInstr;
import midend.llvm.instr.Instr;
import midend.llvm.value.IrBasicBlock;
import midend.llvm.value.IrFunction;
import midend.llvm.value.IrParameter;
import optimize.FunctionEffects;

/**
 * 为会重复求解相同子问题的纯递归函数生成结果表。每个表项占 16 字节，依次存有效标志、
 * 两个参数位置和返回值。
 * 不同参数可能算到同一项，命中之前还要逐个比对原始参数。冲突只会替换旧记录。
 */
final class RecursiveMemoization {
    private static final int ENTRIES = 256;
    private final IrFunction function;
    private final String table;

    /** 由目标标签派生当前函数的表名，使参数相同的不同函数仍然使用各自的结果表。 */
    private RecursiveMemoization(IrFunction function) {
        this.function = function;
        this.table = "__sysy_memo_" + function.GetMipsLabel();
    }

    /**
     * 先用副作用分析确认同一组实参可以复用结果，再检查整数参数和返回值能否装进固定表项。
     * 逐个基本块单独统计指向当前函数的调用。某块有两处及以上自调用时，为该函数生成缓存，
     * 减少分支递归重复计算相同子问题的次数。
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

    /**
     * 在分配栈帧前计算表项地址，先检查有效标志再核对各参数。
     * 完全匹配就读取偏移 12 的返回值并直接跳回，否则落入正常函数入口。
     */
    void emitLookup(MipsModule mips) {
        mips.data.append(".align 2\n").append(table).append(": .space ").append(ENTRIES * 16).append('\n');
        address(mips);
        String miss = table + "_miss";
        mips.memory("lw", "$t2", "$t1", 0);
        mips.transfer("beq", "$t2", "$zero", miss);
        // 表项位置相同只说明哈希结果相同。逐个核实原参数后才取出返回值，
        // 避免不同参数映射到同一项时误命中。
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            mips.memory("lw", "$t2", "$t1", 4 + 4 * i);
            mips.transfer("bne", "$t2", "$a" + i, miss);
        }
        mips.memory("lw", "$v0", "$t1", 12);
        mips.transfer("jr", "$ra");
        mips.label(miss);
    }

    /**
     * 未命中时把原始参数写到本次调用的传参槽里。后续递归会改写参数寄存器，
     * 退出前可从这里取回本层的键。
     */
    void saveArguments(MipsModule mips, MipsFrame frame) {
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            mips.memory("sw", "$a" + i, "$sp", frame.offsetOf(function.GetParameterList().get(i)));
        }
    }

    /** 返回前重新读出原参数并定位表项，依次写回完整参数和刚算好的返回值，最后将有效标志置一。 */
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
     * 单参数取低八位选取 256 个表项之一。双参数先将第二项左移五位再减去自身，
     * 得到它的 31 倍，与第一项异或后取低八位。
     * 表项编号左移四位换算成字节偏移，再加上表首地址。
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
