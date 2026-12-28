package backend;

import java.math.BigInteger;

/** 编译时先看乘数或除数的二进制形式，再决定运行时是移位、加减，还是用乘积的高位求商。 */
final class ConstantArithmetic {
    /**
     * 集中提供常量乘法、除法和取余的指令选择规则。
     * 算法只依赖这次计算的输入，私有构造函数避免建立无用的实例状态。
     */
    private ConstantArithmetic() { }

    /**
     * 把零号临时寄存器中的数乘以第二个参数给定的常量，
     * 生成的指令写入第一个参数提供的汇编模块，结果仍在原寄存器中。
     * 求余时这个数已经是商。把商乘回原除数，就能从被除数中扣去整除的部分，留下余数。
     * 乘数绝对值是二的幂时可以左移并按符号取正负，接近二的幂时尝试移位配合加减，其他情况才装入常量做普通乘法。
     */
    static void multiply(MipsModule mips, int value) {
        // 乘零直接清空结果并结束，避免后面把零也当成只有一个有效位的乘数。
        if (value == 0) { mips.instruction("move", "$t0", "$zero"); return; }
        // 先扩成更宽的整数再求绝对值，最小负数的正数形式也装得下。清掉最低的一位后为零，就只需要一次移位。
        long magnitude = Math.abs((long) value);
        if ((magnitude & (magnitude - 1)) == 0) {
            int shift = Long.numberOfTrailingZeros(magnitude);
            if (shift != 0) mips.instruction("sll", "$t0", "$t0", Integer.toString(shift));
            // 先按绝对值求积，负乘数再用零减去这个积。乘数为负一时前面不用移位，只做这步取负。
            if (value < 0) mips.instruction("subu", "$t0", "$zero", "$t0");
        } else if (!multiplySmall(mips, "$t0", "$t0", value)) {
            // 移位与一次加减也表示不了这个乘数时，单独装入常量，再与当前的商相乘。
            mips.immediate("$t1", value);
            mips.instruction("mul", "$t0", "$t0", "$t1");
        }
    }

    /**
     * 把固定乘数分解成一次左移与一次加减，减少为普通乘法准备常量的开销。
     * 参数依次是汇编模块、源寄存器、目标寄存器和乘数。
     * 可识别的形式是二的幂加一、二的幂减一和一减二的幂。最后一种要用原数减移位结果，减法次序决定符号。
     * 移位结果单独暂存，让源和目标即使共用寄存器也能读到原数。成功生成整套运算才返回真，否则交给普通乘法。
     */
    static boolean multiplySmall(MipsModule mips, String source, String result, int value) {
        // 零和正负一都有更直接的实现，不需要在这里尝试移位组合。
        if (System.getProperty("compiler.smallMultiply", "on").equalsIgnoreCase("off") ||
            value == 0 || value == 1 || value == -1) return false;
        // 枚举三十二位运算允许的非零移位量，用宽整数表示对应的二次幂，避免最高位提前变成符号位。
        for (int shift = 1; shift <= 31; shift++) {
            long power = 1L << shift;
            String operation;
            boolean reversed = false;
            // 最后一种乘数是一减二的幂，减法必须用原数减移位结果，不能把两个操作数放反。
            if (value == (int)(power + 1)) operation = "addu";
            else if (value == (int)(power - 1)) operation = "subu";
            else if (value == (int)(1 - power)) { operation = "subu"; reversed = true; }
            else continue;
            // 先把移位结果放进临时寄存器。即使源和目标共用一个寄存器，下一条加减仍然能读到原数。
            mips.instruction("sll", "$t1", source, Integer.toString(shift));
            // 加法两边顺序无关。若乘数是一减二的幂，必须从原数中减去移位结果，所以这里同时调换两个来源。
            mips.instruction(operation, result, reversed ? source : "$t1", reversed ? "$t1" : source);
            return true;
        }
        return false;
    }

    /**
     * 为有符号整数除以已知非零常量生成求商或求余的指令。
     * 参数给出汇编模块、除数和是否取余，输入与最终结果都在零号临时寄存器中。
     * 除数的绝对值为二的幂时可以用算术右移。负数右移向下取整，
     * 而整数除法向零取整，所以先给负数加上除数绝对值减一。
     * 其他除数在编译时选定整数乘数和移位量，运行时取乘积的高三十二位，再按放大倍数和符号修正商。
     * 除数为负还要翻转商的符号。求余时预先保留原被除数，用它减去商与原除数的积，所得余数遵循被除数的符号。
     * 这样，同一个求商过程既能直接提供除法结果，也能参与取余，无需另外执行一次硬件除法。
     */
    static void divide(MipsModule mips, int divisor, boolean remainder) {
        // 求商会覆盖被除数。只有还要求余数时才先备份，最后用原被除数减去商与除数的积。
        if (remainder) mips.instruction("move", "$t2", "$t0");
        long magnitude = Math.abs((long) divisor);
        // 除数绝对值为一时大小不变，除以负一才需要取相反数。求余仍要继续走到函数末尾。
        if (magnitude == 1) {
            if (divisor < 0) mips.instruction("subu", "$t0", "$zero", "$t0");
        } else if ((magnitude & (magnitude - 1)) == 0) {
            // 二的幂末尾有几个零，商就要右移几位。下面先修正负数的取整方向。
            int shift = Long.numberOfTrailingZeros(magnitude);
            // 负数算术右移会向下取整，整数除法却要向零取整。先把符号位扩展到整个字，再逻辑右移取出偏置。
            // 非负数得到零，负数得到除数绝对值减一。加上偏置再右移，负数的商也能向零截断。
            mips.instruction("sra", "$t1", "$t0", "31");
            // 只保留符号掩码最低的若干位。负数原来全是一，留下的数恰好比除数绝对值小一。
            mips.instruction("srl", "$t1", "$t1", Integer.toString(32 - shift));
            mips.instruction("addu", "$t0", "$t0", "$t1");
            // 加过偏置再算术右移，负数不能整除时也向零截断。若除数为负，最后再翻转商的符号。
            mips.instruction("sra", "$t0", "$t0", Integer.toString(shift));
            if (divisor < 0) mips.instruction("subu", "$t0", "$zero", "$t0");
        } else {
            // 把倒数放大成整数，算出可选乘数的上下界。分子先用大整数表示，避免左移时丢掉高位。
            // 除数绝对值减一的有效位数，就是把一左移到不小于除数绝对值所需的最少位数。
            int shift = 64 - Long.numberOfLeadingZeros(magnitude - 1);
            BigInteger numerator = BigInteger.ONE.shiftLeft(32 + shift);
            BigInteger denominator = BigInteger.valueOf(magnitude);
            // 用放大的分子和加入误差余量的分子分别除以同一个分母，得到整数乘数的下界和上界。这段计算在编译时完成。
            long low = numerator.divide(denominator).longValueExact();
            long high = numerator.add(BigInteger.ONE.shiftLeft(shift + 1)).divide(denominator).longValueExact();
            // 每把乘数减半一次，就少右移一位。再减半会使上下界重合，或已经不必右移时，保留当前上界作为乘数。
            while (shift > 0 && (low >> 1) < (high >> 1)) {
                low >>= 1;
                high >>= 1;
                shift--;
            }
            // 运行时只需乘这个预先算好的数，取乘积的高三十二位，相当于已经去掉了放大时的三十二位。
            mips.immediate("$t1", (int) high);
            // 这里做的是有符号乘法，高位寄存器保存乘积的高半段。取出的值还要根据乘数的符号位和剩余移位量修正。
            mips.instruction("mult", "$t0", "$t1");
            mips.instruction("mfhi", "$t1");
            // 乘数最高位为一时，有符号乘法会把它当成负数。乘积高位因此少了一个被除数，这里把它加回来。
            if (high >= (1L << 31)) mips.instruction("addu", "$t1", "$t1", "$t0");
            // 取高半段只抵消了放大时的三十二位，额外放大的位数仍要用算术右移去掉。
            if (shift > 0) mips.instruction("sra", "$t1", "$t1", Integer.toString(shift));
            // 逻辑右移三十一位只留下原被除数的符号位。被除数为负时给商补一，修正取整方向。
            mips.instruction("srl", "$t0", "$t0", "31");
            mips.instruction("addu", "$t0", "$t1", "$t0");
            if (divisor < 0) mips.instruction("subu", "$t0", "$zero", "$t0");
        }
        // 只求商时到这里就完成了。求余才把商乘回带符号的原除数，再用二号临时寄存器备份的原数减去乘积。
        if (remainder) {
            multiply(mips, divisor);
            mips.instruction("subu", "$t0", "$t2", "$t0");
        }
    }
}
