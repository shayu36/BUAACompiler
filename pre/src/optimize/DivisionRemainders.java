package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/** 同一块里已经算过商时，用商乘回除数，再从被除数里减掉这个乘积，剩下的就是余数。 */
final class DivisionRemainders {
    /** 判断两次运算能否共用商，先要认出各自的两个操作数。 */
    private record Operand(IrValue value, Integer constant) {
        /**
         * 为传入的被除数或除数建立可比较的记录，供后面查找已经算出的商。
         * 常量按数值匹配，变量按定义对象匹配。
         * 这样能认出分别构造的相同常量，也能区分同一变量在更新前后产生的两个值。
         */
        static Operand of(IrValue value) {
            return IrSupport.isNumber(value) ? new Operand(null,IrSupport.number(value)) : new Operand(value,null);
        }
    }
    /** 被除数和除数的位置都要对得上。还要区分有无符号，因为最高位为一时，两种除法算出的商可能不同。 */
    private record Key(boolean signed, Operand dividend, Operand divisor) { }

    /**
     * 在传入函数的同一基本块中复用已算出的三十二位整数商，避免对同一组输入重复执行求商过程。
     * 余数等于被除数减去商与除数的积。
     * 只有被除数、除数和有无符号的解释都相同，且求商出现在取余之前，才能直接套用。
     * 新乘法和减法放在原取余位置，其他使用商的指令不受影响。
     * 无符号数对二的幂取余已有更直接的掩码实现，这里保留原运算。
     */
    static void run(IrFunction function) {
        if (System.getProperty("compiler.divRemReuse","on").equalsIgnoreCase("off")) return;
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            // 每个块重新建表。遍历指令列表的副本，替换当前块中的指令不会影响正在进行的扫描。
            Map<Key,AluInstr> quotients = new HashMap<>();
            for (Instr instr : new ArrayList<>(block.GetInstrList())) {
                // 先筛选三十二位算术运算，再分清当前是在产生可复用的商，还是在寻找商来代替取余。
                if (!(instr instanceof AluInstr alu) || !instr.GetIrType().IsInt32Type()) continue;
                String op = alu.GetOpName();
                boolean divide = op.equals("sdiv") || op.equals("udiv");
                if (!divide && !op.equals("srem") && !op.equals("urem")) continue;
                // 被除数和除数的位置不能交换。遇到明确为零的除数就保留原运算，不利用商余关系改写。
                IrValue dividend = instr.GetUseValueList().get(0), divisor = instr.GetUseValueList().get(1);
                if (IrSupport.isNumber(divisor) && IrSupport.number(divisor) == 0) continue;
                // 无符号数对二的幂取余，保留低几位就够了。留给后端做一次按位与，可以省掉这里的乘法和减法。
                if (op.equals("urem") && IrSupport.isNumber(divisor)) {
                    int d = IrSupport.number(divisor);
                    // 非零的二次幂只有一位为一，与自身减一按位与后为零。无符号取余可以直接交给后端保留低位。
                    if ((d & (d-1)) == 0) continue;
                }
                // 每个块只查自己前面算过的商。程序能执行到这次取余，就一定已经算出了那个商。
                Key key = new Key(op.charAt(0) == 's',Operand.of(dividend),Operand.of(divisor));
                // 遇到除法就记下当前结果。遇到取余才查找，有无符号和两个操作数都相同才能拿来用。
                if (divide) { quotients.put(key,alu); continue; }
                AluInstr quotient = quotients.get(key);
                if (quotient == null) continue;
                // 先在临时块里依次生成乘法和减法。这样能把两条指令一起放回取余的位置，避免追加到块末的跳转之后。
                IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(),function);
                // 临时切换生成位置，把新计算收集到临时块里，防止构造指令时自动追加到原块的终结指令之后。
                IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
                IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
                AluInstr result;
                IrBuilder.SetCurrentFunction(function);
                IrBuilder.SetCurrentBasicBlock(temporary);
                try {
                    // 先把先前求出的商乘回原除数，第二条再从被除数里扣掉这个乘积。减法左右两项的顺序决定余数是否正确。
                    IrValue product = new AluInstr("*",quotient,divisor);
                    result = new AluInstr("-",dividend,product);
                } finally {
                    // 恢复旧的指令生成位置，随后回到原块查找取余当前的下标，避免沿用先前替换造成偏移的旧下标。
                    IrBuilder.SetCurrentFunction(savedFunction);
                    IrBuilder.SetCurrentBasicBlock(savedBlock);
                }
                int index = block.GetInstrList().indexOf(instr);
                OptimizationTrace.replace(instr, result, "复用同块商，减去商与除数的乘积");
                if (utils.CompilerTrace.active()) for (Instr generated : temporary.GetInstrList())
                    utils.CompilerTrace.derive(generated, "商余复用", instr, quotient);
                // 原来用余数的地方现在读减法结果。删掉取余，再把两条新指令的所属块和插入位置都改回当前块。
                instr.ModifyAllUsersToNewValue(result);
                IrSupport.detach(instr);
                block.GetInstrList().remove(index);
                // 临时块只负责收集指令。给新指令换回真实的所属块，按先乘后减的顺序放进刚空出的位置。
                for (Instr generated : temporary.GetInstrList()) generated.SetInBasicBlock(block);
                block.GetInstrList().addAll(index,temporary.GetInstrList());
            }
        }
    }
}
