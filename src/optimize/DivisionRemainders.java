package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/** 同一块里已经算过商时，用商乘回除数，再从被除数里减掉这个乘积，剩下的就是余数。 */
final class DivisionRemainders {
    /** 判断两次运算能否共用商，先要认出各自的两个操作数。 */
    private record Operand(IrValue value, Integer constant) {
        /** 常量按数值认，分开创建也能匹配。变量看它们是不是同一个定义产生的值。 */
        static Operand of(IrValue value) {
            return IrSupport.isNumber(value) ? new Operand(null,IrSupport.number(value)) : new Operand(value,null);
        }
    }
    /** 被除数和除数的位置都要对得上。还要区分有无符号，因为最高位为一时，两种除法算出的商可能不同。 */
    private record Key(boolean signed, Operand dividend, Operand divisor) { }

    /** 从块头往后记下每一次三十二位除法。走到取余时查这张表，找到对应的商就把取余换成乘法和减法。 */
    static void run(IrFunction function) {
        if (System.getProperty("compiler.divRemReuse","on").equalsIgnoreCase("off")) return;
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            Map<Key,AluInstr> quotients = new HashMap<>();
            for (Instr instr : new ArrayList<>(block.GetInstrList())) {
                if (!(instr instanceof AluInstr alu) || !instr.GetIrType().IsInt32Type()) continue;
                String op = alu.GetOpName();
                boolean divide = op.equals("sdiv") || op.equals("udiv");
                if (!divide && !op.equals("srem") && !op.equals("urem")) continue;
                IrValue dividend = instr.GetUseValueList().get(0), divisor = instr.GetUseValueList().get(1);
                if (IrSupport.isNumber(divisor) && IrSupport.number(divisor) == 0) continue;
                // 无符号数对二的幂取余，保留低几位就够了。留给后端做一次按位与，可以省掉这里的乘法和减法。
                if (op.equals("urem") && IrSupport.isNumber(divisor)) {
                    int d = IrSupport.number(divisor);
                    if ((d & (d-1)) == 0) continue;
                }
                // 每个块只查自己前面算过的商。程序能执行到这次取余，就一定已经算出了那个商。
                Key key = new Key(op.charAt(0) == 's',Operand.of(dividend),Operand.of(divisor));
                if (divide) { quotients.put(key,alu); continue; }
                AluInstr quotient = quotients.get(key);
                if (quotient == null) continue;
                // 先在临时块里依次生成乘法和减法。这样能把两条指令一起放回取余的位置，避免追加到块末的跳转之后。
                IrBasicBlock temporary = new IrBasicBlock(IrBuilder.GetBasicBlockName(),function);
                IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
                IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
                AluInstr result;
                IrBuilder.SetCurrentFunction(function);
                IrBuilder.SetCurrentBasicBlock(temporary);
                try {
                    IrValue product = new AluInstr("*",quotient,divisor);
                    result = new AluInstr("-",dividend,product);
                } finally {
                    IrBuilder.SetCurrentFunction(savedFunction);
                    IrBuilder.SetCurrentBasicBlock(savedBlock);
                }
                int index = block.GetInstrList().indexOf(instr);

                // 原来用余数的地方现在读减法结果。删掉取余，再把两条新指令的所属块和插入位置都改回当前块。
                instr.ModifyAllUsersToNewValue(result);
                IrSupport.detach(instr);
                block.GetInstrList().remove(index);
                for (Instr generated : temporary.GetInstrList()) generated.SetInBasicBlock(block);
                block.GetInstrList().addAll(index,temporary.GetInstrList());
            }
        }
    }
}
