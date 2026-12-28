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

    /**
     * 为传入的递归函数建立独立的结果缓存标识，表名由函数的汇编标签派生。
     * 同一函数的各层递归共享这张表，不同函数即使实参完全相同也不会混用返回结果。
     */
    private RecursiveMemoization(IrFunction function) {
        this.function = function;
        this.table = "__sysy_memo_" + function.GetMipsLabel();
    }

    /**
     * 判断一个递归函数是否适合用已算出的返回值代替重复调用。
     * 第一个参数是候选函数，第二个参数提供副作用分析结果。
     * 只有结果由参数决定、跳过计算不会漏掉外部作用的函数才适合缓存。
     * 当前表项容纳一个或两个整型参数和一个整型结果。
     * 在同一基本块发现至少两次自调用才启用，以便复用不同递归分支中输入相同的子问题。
     * 满足条件时返回该函数的缓存方案。
     */
    static RecursiveMemoization create(IrFunction function, FunctionEffects effects) {
        int parameters = function.GetParameterList().size();
        if (!effects.isPure(function) || !function.GetReturnType().IsInt32Type() ||
            parameters < 1 || parameters > 2) return null;
        // 参数数量合适还不够，下面每项都按一个整字保存和比较，所以还要逐个确认形参类型。
        for (IrParameter parameter : function.GetParameterList()) {
            if (!parameter.GetIrType().IsInt32Type()) return null;
        }
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            // 每进入一个块就重新计数。这样两个互斥分支各自的一次递归不会被当成同一路径上的两次递归。
            int recursiveCalls = 0;
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof CallInstr call && call.GetTargetFunction() == function) recursiveCalls++;
            }
            if (recursiveCalls >= 2) return new RecursiveMemoization(function);
        }
        return null;
    }

    /**
     * 在传入模块中为函数生成入口查表逻辑。每次调用先根据实参定位候选表项，再检查有效标记和全部原始参数。
     * 下标相同只表示可能命中。只有整组输入一致时，才能把表中的结果交给返回值寄存器并直接返回。
     * 查表安排在建立栈帧之前，命中时既省下递归计算，也省下建帧和恢复现场。未命中则照常进入函数体。
     */
    void emitLookup(MipsModule mips) {
        // 每项四个字，依次放有效标志、两个实参位置和返回值。即使只有一个实参，表项大小仍保持十六字节。
        mips.data.append(".align 2\n").append(table).append(": .space ").append(ENTRIES * 16).append('\n');
        address(mips);
        String miss = table + "_miss";
        // 第一项为零表示这里还没有可用结果，直接跳到未命中的入口，不再检查其余内容。
        mips.memory("lw", "$t2", "$t1", 0);
        mips.transfer("beq", "$t2", "$zero", miss);
        // 不同参数可能算出相同的表项位置。还要逐个核对原参数，才能确定这次可以取走旧结果。
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            // 从起点后一个字开始依次读参数。只要有一项不同，就说明相同的表下标对应了另一组输入。
            mips.memory("lw", "$t2", "$t1", 4 + 4 * i);
            mips.transfer("bne", "$t2", "$a" + i, miss);
        }
        // 最后一个字是这组实参对应的返回值，读到返回值寄存器就可以沿原返回地址离开。
        mips.memory("lw", "$v0", "$t1", 12);
        mips.transfer("jr", "$ra");
        mips.label(miss);
    }

    /**
     * 为本层递归保留进入函数时的整组实参，参数分别给出汇编模块和本层栈帧布局。
     * 更深一层调用会重新使用参数寄存器。
     * 本层把原值写进调用者预留的形参位置，返回时才能把计算结果与正确的输入配对。
     * 各层的参数备份跟随栈帧分开保存，只有已经求出的结果进入共享缓存。
     */
    void saveArguments(MipsModule mips, MipsFrame frame) {
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            mips.memory("sw", "$a" + i, "$sp", frame.offsetOf(function.GetParameterList().get(i)));
        }
    }

    /**
     * 在统一出口登记本次调用的输入和最终结果。第一个参数接收汇编，第二个参数提供本层入口实参的备份位置。
     * 递归期间其他调用可能使用过同一表项，所以根据本层原始实参重新定位，写入参数和返回值后再设置有效标记。
     * 后来的结果可以替换旧记录，后续查表仍会核对全部参数。发生冲突时可能多算一次，但不会误用不同输入的答案。
     */
    void emitStore(MipsModule mips, MipsFrame frame) {
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            mips.memory("lw", "$a" + i, "$sp", frame.offsetOf(function.GetParameterList().get(i)));
        }
        address(mips);
        // 新的一组输入可能和旧输入落在同一项。先覆盖保存的实参，再写入这组参数对应的返回值。
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            mips.memory("sw", "$a" + i, "$t1", 4 + 4 * i);
        }
        mips.memory("sw", "$v0", "$t1", 12);
        // 返回值已经放在最后一个字。把一写到表项开头，后续查表就能按有效记录继续比较实参。
        mips.immediate("$t2", 1);
        mips.memory("sw", "$t2", "$t1", 0);
    }

    /**
     * 把当前实参映射到固定大小的缓存表，在传入模块中生成定位候选表项的地址计算。
     * 两个参数时先混合两者的值，再取低八位选出二百五十六项中的一项。每项占十六字节，下标左移四位就是表内位移。
     * 这种映射让查表和写回都只访问一个候选位置。表项保存完整参数，负责区分映射到同一位置的不同输入。
     */
    private void address(MipsModule mips) {
        mips.instruction("move", "$t0", "$a0");
        if (function.GetParameterList().size() == 2) {
            // 第二个实参左移五位得到三十二倍，再减一次自身得到三十一倍。与第一个实参按位异或，让两项都影响下标。
            mips.instruction("sll", "$t2", "$a1", "5");
            mips.instruction("subu", "$t2", "$t2", "$a1");
            mips.instruction("xor", "$t0", "$t0", "$t2");
        }
        // 表有二百五十六项，保留低八位就能把下标限制在表内。再左移四位，把项数换成每项十六字节的相对偏移。
        mips.instruction("andi", "$t0", "$t0", Integer.toString(ENTRIES - 1));
        mips.instruction("sll", "$t0", "$t0", "4");
        // 先装入本函数的表首地址，再加刚算出的字节偏移。后面用固定偏移就能分别访问标志、实参和结果。
        mips.instruction("la", "$t1", table);
        mips.instruction("addu", "$t1", "$t1", "$t0");
    }
}
