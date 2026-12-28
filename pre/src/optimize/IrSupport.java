package optimize;

import midend.llvm.constant.*;
import midend.llvm.instr.*;
import midend.llvm.type.IrType;
import midend.llvm.value.*;
import java.util.*;

/** 各项变换在这里统一判断常量值、局部变量的读写和指令的副作用，删除指令时也在这里清理它留下的引用。 */
public final class IrSupport {
    /**
     * 集中定义中间值比较、位宽转换和使用关系维护的规则，让各项优化对同一份中间代码作出一致判断。
     * 这些规则只依赖传入的值和指令，无需为每轮优化保存实例状态。
     */
    private IrSupport() { }

    /**
     * 判断一个中间值能否直接作为数值常量参与编译期计算。只有整数常量和字符常量本身提供这种数值。
     * 变量即使已有初值，也要等传播分析证明当前值后才能代入。指针和字符串则不能只凭名字当作整数处理。
     */
    public static boolean isNumber(IrValue value) {
        return value instanceof IrConstantInt || value instanceof IrConstantChar;
    }

    /**
     * 从传入的数值常量取得中间代码里记录的整数，供折叠、比较和偏移计算使用。
     * 这里按原有数字表示取值。窄类型若要参与有符号计算，还要按它的实际位宽解释最高位。
     */
    public static int number(IrValue value) {
        return Integer.parseInt(value.GetIrName());
    }

    /**
     * 判断两个中间值能否在不同路径汇合时视为同一个值。相同的定义对象直接匹配，独立创建的常量则比较类型和数值。
     * 这使两条分支分别写入的相同常量仍能向后传播。只凭源码变量名或相同的数字无法保证两份内容的定义和位宽一致。
     */
    static boolean same(IrValue left, IrValue right) {
        return left == right || (isNumber(left) && isNumber(right) &&
            left.GetIrType().equals(right.GetIrType()) && number(left) == number(right));
    }

    /**
     * 按传入常量原有的位宽解释符号，得到与运行时符号扩展一致的三十二位整数。
     * 八位数的最高位决定正负，一位数的唯一一位就是符号位，全一扩展后得到负一。
     * 有符号比较、除法和下标换算都依赖这一解释，直接拿未扩展的窄位模式计算可能改变大小关系或偏移方向。
     */
    public static int signedNumber(IrValue value) {
        int n = number(value);
        if (value.GetIrType().IsInt8Type()) return (byte) n;
        // 只取最低位再求相反数，零仍为零，一变成全一，正好模拟从一位到整字的符号扩展。
        if (value.GetIrType().IsInt1Type()) return -(n & 1);
        return n;
    }

    /**
     * 把第一个参数中的计算结果转换为第二个参数指定类型的常量，使编译时计算也遵循目标类型的位宽。
     * 字符保留低八位，布尔值保留最低一位。
     * 这样后续折叠只能看到原指令真正能存下的部分，舍弃的高位不会再次影响结果。
     */
    public static IrConstantInt constant(int value, IrType type) {
        if (type.IsInt8Type()) value &= 255;
        if (type.IsInt1Type()) value &= 1;
        return new IrConstantInt(value, type);
    }

    /**
     * 清除即将移除的指令在各输入值上的使用记录，避免已删除的代码仍被当作有效使用者。
     * 使用关系还会影响死代码判断、数组地址是否外传以及比较能否并入分支，因此仅从基本块列表移除指令并不充分。
     * 这里处理的是旧指令对输入的依赖。若它的结果还被使用，改写处还要把那些使用者转向替代值。
     */
    public static void detach(Instr instr) {
        for (IrValue value : instr.GetUseValueList()) {
            if (value != null) value.DeleteUser(instr);
        }
    }

    /**
     * 识别函数中可以独立追踪内容的局部标量，返回其存储位置集合。
     * 它是值传播、活跃分析和寄存器分配共同使用的依据。
     * 从非数组的局部分配出发，只保留地址始终用作直接读取来源或写入目标的位置。
     * 地址一旦作为数据传出，就可能有另一条指针路径修改同一份内容。
     * 排除这类位置后，记录直接写入就能掌握变量的变化。
     */
    public static Set<IrValue> scalarSlots(IrFunction function) {
        Set<IrValue> slots = new LinkedHashSet<>();
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 一个数组有多个能分别读写的元素，不能把对某个下标的赋值当成对整个对象的赋值，所以先排除数组。
                if (instr instanceof AllocateInstr allocation && !allocation.GetTargetType().IsArrayType()) {
                    slots.add(instr);
                }
            }
        }
        // 第二遍看全函数里的每个操作数。分配和使用可能在不同块里，所以要先收集完整的候选集合。
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                List<IrValue> args = instr.GetUseValueList();
                for (int i = 0; i < args.size(); i++) {
                    // 读取的第一个操作数、写入的第二个操作数才是访存地址。若地址本身被保存或传出，其他指针也可能改动这个变量。
                    boolean memoryPointer = (instr instanceof LoadInstr && i == 0) ||
                        (instr instanceof StoreInstr && i == 1);
                    // 地址被拿去传参、计算其他指针或当数据存起来，都可能让别处通过另一个名字访问它，从候选集合中去掉。
                    if (!memoryPointer) slots.remove(args.get(i));
                }
            }
        }
        return slots;
    }

    /**
     * 判断传入指令是否形成调用位置，包括普通函数调用和输入输出。两者都可能使用约定的参数寄存器或临时寄存器。
     * 统一识别使分配器能保护跨调用的值，也避免把含有输入输出的函数当成可以随意借用参数寄存器的叶函数。
     */
    public static boolean isCall(Instr instr) {
        return instr.GetInstrType() == InstrType.CALL || instr.GetInstrType() == InstrType.IO;
    }

    /**
     * 判断传入指令是否属于只依赖操作数的计算，为表达式查重和循环外提筛选候选。
     * 算术、比较、取址和位宽转换在输入相同时可以得到相同结果。取址计算位置，读取却还依赖该位置当时的内容。
     * 因此读取需要另外证明内存未变化，除法等运算提前执行时也要单独检查安全性。
     */
    public static boolean isPure(Instr instr) {
        return switch (instr.GetInstrType()) {
            case ALU, CMP, GEP, EXTEND, TRUNC -> true;
            default -> false;
        };
    }
}
