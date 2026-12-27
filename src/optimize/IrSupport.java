package optimize;

import midend.llvm.constant.*;
import midend.llvm.instr.*;
import midend.llvm.type.IrType;
import midend.llvm.value.*;
import java.util.*;

/** 各项变换在这里统一判断常量值、局部变量的读写和指令的副作用，删除指令时也在这里清理它留下的引用。 */
public final class IrSupport {
    private IrSupport() { }

    /** 看对象是否为整数或字符常量。普通中间值的名字即使带有编号，也不能当成常量参与折叠。 */
    public static boolean isNumber(IrValue value) {
        return value instanceof IrConstantInt || value instanceof IrConstantChar;
    }

    /** 把数值常量保存的十进制文本读成整数。 */
    public static int number(IrValue value) {
        return Integer.parseInt(value.GetIrName());
    }

    /** 两条路径传来同一个对象时可以沿用这个值。分别创建的常量，只要类型和数值都相同，也视为同一个值。 */
    static boolean same(IrValue left, IrValue right) {
        return left == right || (isNumber(left) && isNumber(right) &&
            left.GetIrType().equals(right.GetIrType()) && number(left) == number(right));
    }

    /** 按原位宽找符号位。八位数先转为有符号字节，一位数把最低位取负得到零或负一，三十二位数沿用原值。 */
    public static int signedNumber(IrValue value) {
        int n = number(value);
        if (value.GetIrType().IsInt8Type()) return (byte) n;
        if (value.GetIrType().IsInt1Type()) return -(n & 1);
        return n;
    }

    /** 先按目标位宽截取，再构造计算结果。八位类型保留低八位，一位类型只保留最低位。 */
    public static IrConstantInt constant(int value, IrType type) {
        if (type.IsInt8Type()) value &= 255;
        if (type.IsInt1Type()) value &= 1;
        return new IrConstantInt(value, type);
    }

    /** 删除指令之前，从每个操作数的使用者列表里去掉它。这样上游计算失去最后一个使用者时，下一轮就能继续清理。 */
    public static void detach(Instr instr) {
        for (IrValue value : instr.GetUseValueList()) {
            if (value != null) value.DeleteUser(instr);
        }
    }

    /** 先找出局部标量，再逐个检查它的地址用在了哪里。只有所有读写都通过已知位置完成，才能单独跟踪这个变量的值。 */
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
                    // 读取的第一个操作数、写入的第二个操作数才是访存地址。若地址本身被保存或传出，其他指针也可能改动这个变量。
                    boolean memoryPointer = (instr instanceof LoadInstr && i == 0) ||
                        (instr instanceof StoreInstr && i == 1);
                    if (!memoryPointer) slots.remove(args.get(i));
                }
            }
        }
        return slots;
    }

    /** 分析跨调用存活的值时，普通调用和输入输出都算作临时寄存器可能被覆盖的位置。 */
    public static boolean isCall(Instr instr) {
        return instr.GetInstrType() == InstrType.CALL || instr.GetInstrType() == InstrType.IO;
    }

    /** 算术、比较、取址和位宽转换只产生计算结果。没有人再使用结果时，可以连同这次计算一起删掉。 */
    public static boolean isPure(Instr instr) {
        return switch (instr.GetInstrType()) {
            case ALU, CMP, GEP, EXTEND, TRUNC -> true;
            default -> false;
        };
    }
}
