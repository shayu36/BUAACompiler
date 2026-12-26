package optimize;

import midend.llvm.constant.*;
import midend.llvm.instr.*;
import midend.llvm.type.IrType;
import midend.llvm.value.*;
import java.util.*;

/**
 * 把各项优化共用的判断集中在这里。常量如何解释、哪些局部变量可单独跟踪、删指令时怎样清理引用，
 * 都直接影响后续分析。
 */
public final class IrSupport {
    /** 常量解释和指令分类只依赖正在检查的对象，无需维护每个函数的状态。 */
    private IrSupport() { }

    /** 用常量节点的实际种类识别整数和字符，避免把变量的编号误当成数值。 */
    public static boolean isNumber(IrValue value) {
        return value instanceof IrConstantInt || value instanceof IrConstantChar;
    }

    /** 将常量在中间代码里的十进制表示还原成整数，保留原先的数值表示。 */
    public static int number(IrValue value) {
        return Integer.parseInt(value.GetIrName());
    }

    /**
     * 先比较对象身份，再比较常量的类型和值。独立创建的常量只要位宽和数值一致，
     * 就能在路径汇合时继续传递同一已知值。
     */
    static boolean same(IrValue left, IrValue right) {
        return left == right || (isNumber(left) && isNumber(right) &&
            left.GetIrType().equals(right.GetIrType()) && number(left) == number(right));
    }

    /**
     * 先按常量的原位宽确定符号位。八位值通过窄化再扩展保留符号，一位值将最低位取负，
     * 三十二位值沿用原位模式。
     */
    public static int signedNumber(IrValue value) {
        int n = number(value);
        if (value.GetIrType().IsInt8Type()) return (byte) n;
        if (value.GetIrType().IsInt1Type()) return -(n & 1);
        return n;
    }

    /** 构造折叠后的常量时先按目标位宽截取。八位结果只留低八位，一位结果只留最低位。 */
    public static IrConstantInt constant(int value, IrType type) {
        if (type.IsInt8Type()) value &= 255;
        if (type.IsInt1Type()) value &= 1;
        return new IrConstantInt(value, type);
    }

    /**
     * 删除一条指令前，逐个找到它的操作数，从每个操作数的使用者列表里移除这条指令。
     * 后续才能判断上游计算是否也已无用。
     */
    public static void detach(Instr instr) {
        for (IrValue value : instr.GetUseValueList()) {
            if (value != null) value.DeleteUser(instr);
        }
    }

    /**
     * 先收集非数组局部对象，再检查地址出现的位置。只在读写指令中充当目标地址时，
     * 可以像普通变量一样追踪它的当前值。
     * 地址一旦被传给函数或作为数据存到别处，就可能经另一条指针被修改，第二遍扫描将它移出集合。
     */
    public static Set<IrValue> scalarSlots(IrFunction function) {
        Set<IrValue> slots = new LinkedHashSet<>();
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof AllocateInstr allocation && !allocation.GetTargetType().IsArrayType()) {
                    slots.add(instr);
                }
            }
        }
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                List<IrValue> args = instr.GetUseValueList();
                for (int i = 0; i < args.size(); i++) {
                    // 读取的第一个操作数和写入的第二个操作数都表示访存地址。出现在其他位置时，地址可能被保存或传出，
                    // 不能再只靠直接读写推断内容。
                    boolean memoryPointer = (instr instanceof LoadInstr && i == 0) ||
                        (instr instanceof StoreInstr && i == 1);
                    if (!memoryPointer) slots.remove(args.get(i));
                }
            }
        }
        return slots;
    }

    /**
     * 将普通调用和输入输出都视为可能改写临时寄存器的边界。即使最终生成直接系统调用，
     * 分配时也先按这个规则保护值。
     */
    public static boolean isCall(Instr instr) {
        return instr.GetInstrType() == InstrType.CALL || instr.GetInstrType() == InstrType.IO;
    }

    /** 将算术、比较、地址计算和位宽转换归为只计算结果的指令。这些结果没人再读时可以直接删去。 */
    public static boolean isPure(Instr instr) {
        return switch (instr.GetInstrType()) {
            case ALU, CMP, GEP, EXTEND, TRUNC -> true;
            default -> false;
        };
    }
}
