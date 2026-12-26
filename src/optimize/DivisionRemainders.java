package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;

/**
 * 在同一块里找先求商、后求余的组合。若两者操作数相同，用被除数减去商乘除数得到余数，
 * 省去第二次除法。
 */
final class DivisionRemainders {
    /** 用数值描述常量，用定义它的对象描述变量。这样可以识别分开创建的相等常量。 */
    private record Operand(IrValue value, Integer constant) {
        /** 读取常量的整数值作为比较依据，其他操作数直接记录原来的值对象。 */
        static Operand of(IrValue value) {
            return IrSupport.isNumber(value) ? new Operand(null,IrSupport.number(value)) : new Operand(value,null);
        }
    }
    /** 同时比较是否有符号、被除数和除数。相同的位模式按不同符号解释可能得到不同的商。 */
    private record Key(boolean signed, Operand dividend, Operand divisor) { }

    /**
     * 顺着每个基本块登记已经出现过的三十二位除法。遇到匹配的取余时，新建乘法和减法，
     * 替换取余的全部用途，并把新指令放回原位置。
     */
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
                // 无符号数对二的幂取余只需要掩码。保留这种取余给后端处理，避免引入乘减两步。
                if (op.equals("urem") && IrSupport.isNumber(divisor)) {
                    int d = IrSupport.number(divisor);
                    if ((d & (d-1)) == 0) continue;
                }
                // 用有无符号、被除数和除数组成查找键。只记录当前块中已经产生的商，
                // 确保替换后的乘法在每条执行路径上都取得到商。
                Key key = new Key(op.charAt(0) == 's',Operand.of(dividend),Operand.of(divisor));
                if (divide) { quotients.put(key,alu); continue; }
                AluInstr quotient = quotients.get(key);
                if (quotient == null) continue;
                // 在临时块里按计算顺序生成两条指令，再整体插回。这样不会把新指令误接到当前块的终结指令之后。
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
                OptimizationTrace.replace(instr, result, "复用同块商，减去商与除数的乘积");
                if (utils.CompilerTrace.active()) for (Instr generated : temporary.GetInstrList())
                    utils.CompilerTrace.derive(generated, "商余复用", instr, quotient);
                // 使用者改读减法的结果，原取余指令被删除。把临时块的指令改属原块，
                // 再按原位插入以保持先乘后减的顺序。
                instr.ModifyAllUsersToNewValue(result);
                IrSupport.detach(instr);
                block.GetInstrList().remove(index);
                for (Instr generated : temporary.GetInstrList()) generated.SetInBasicBlock(block);
                block.GetInstrList().addAll(index,temporary.GetInstrList());
            }
        }
    }
}
