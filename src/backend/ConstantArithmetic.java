package backend;

import java.math.BigInteger;

/** 编译时先看乘数或除数的二进制形式，再决定运行时是移位、加减，还是用乘积的高位求商。 */
final class ConstantArithmetic {
    private ConstantArithmetic() { }

    /** 求余数时要把商乘回除数。乘零直接清零，乘二的幂用左移，负乘数再取相反数，其余乘数先试移位和加减的组合。 */
    static void multiply(MipsModule mips, int value) {
        if (value == 0) { mips.instruction("move", "$t0", "$zero"); return; }
        long magnitude = Math.abs((long) value);
        if ((magnitude & (magnitude - 1)) == 0) {
            int shift = Long.numberOfTrailingZeros(magnitude);
            if (shift != 0) mips.instruction("sll", "$t0", "$t0", Integer.toString(shift));
            if (value < 0) mips.instruction("subu", "$t0", "$zero", "$t0");
        } else if (!multiplySmall(mips, "$t0", "$t0", value)) {
            mips.immediate("$t1", value);
            mips.instruction("mul", "$t0", "$t0", "$t1");
        }
    }

    /** 左移若干位相当于乘以二的幂。乘数如果只差一，就在移位结果上加减一次原数。 */
    static boolean multiplySmall(MipsModule mips, String source, String result, int value) {
        if (System.getProperty("compiler.smallMultiply", "on").equalsIgnoreCase("off") ||
            value == 0 || value == 1 || value == -1) return false;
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
            mips.instruction(operation, result, reversed ? source : "$t1", reversed ? "$t1" : source);
            return true;
        }
        return false;
    }

    /**
     * 根据除数的绝对值选择整数除法。除以一直接保留原数，除以二的幂用带修正的右移，其余情况用乘法高位求商。
     * 先按正除数得到商，除数为负时再把商取反。
     */
    static void divide(MipsModule mips, int divisor, boolean remainder) {
        // 求商会覆盖被除数。只有还要求余数时才先备份，最后用原被除数减去商与除数的积。
        if (remainder) mips.instruction("move", "$t2", "$t0");
        long magnitude = Math.abs((long) divisor);
        if (magnitude == 1) {
            if (divisor < 0) mips.instruction("subu", "$t0", "$zero", "$t0");
        } else if ((magnitude & (magnitude - 1)) == 0) {
            int shift = Long.numberOfTrailingZeros(magnitude);
            // 负数算术右移会向下取整，整数除法却要向零取整。先把符号位扩展到整个字，再逻辑右移取出偏置。
            // 非负数得到零，负数得到除数绝对值减一。加上偏置再右移，负数的商也能向零截断。
            mips.instruction("sra", "$t1", "$t0", "31");
            mips.instruction("srl", "$t1", "$t1", Integer.toString(32 - shift));
            mips.instruction("addu", "$t0", "$t0", "$t1");
            mips.instruction("sra", "$t0", "$t0", Integer.toString(shift));
            if (divisor < 0) mips.instruction("subu", "$t0", "$zero", "$t0");
        } else {
            // 把倒数放大成整数，算出可选乘数的上下界。分子先用大整数表示，避免左移时丢掉高位。
            int shift = 64 - Long.numberOfLeadingZeros(magnitude - 1);
            BigInteger numerator = BigInteger.ONE.shiftLeft(32 + shift);
            BigInteger denominator = BigInteger.valueOf(magnitude);
            long low = numerator.divide(denominator).longValueExact();
            long high = numerator.add(BigInteger.ONE.shiftLeft(shift + 1)).divide(denominator).longValueExact();
            // 每把乘数减半一次，就少右移一位。上下界再减半就会重合时停下，选当前上界作为乘数。
            while (shift > 0 && (low >> 1) < (high >> 1)) {
                low >>= 1;
                high >>= 1;
                shift--;
            }
            // 运行时只需乘这个预先算好的数，取乘积的高三十二位，相当于已经去掉了放大时的三十二位。
            mips.immediate("$t1", (int) high);
            mips.instruction("mult", "$t0", "$t1");
            mips.instruction("mfhi", "$t1");
            // 乘数最高位为一时，有符号乘法会把它当成负数。乘积高位因此少了一个被除数，这里把它加回来。
            if (high >= (1L << 31)) mips.instruction("addu", "$t1", "$t1", "$t0");
            if (shift > 0) mips.instruction("sra", "$t1", "$t1", Integer.toString(shift));
            // 逻辑右移三十一位只留下原被除数的符号位。被除数为负时给商补一，修正取整方向。
            mips.instruction("srl", "$t0", "$t0", "31");
            mips.instruction("addu", "$t0", "$t1", "$t0");
            if (divisor < 0) mips.instruction("subu", "$t0", "$zero", "$t0");
        }
        if (remainder) {
            multiply(mips, divisor);
            mips.instruction("subu", "$t0", "$t2", "$t0");
        }
    }
}
