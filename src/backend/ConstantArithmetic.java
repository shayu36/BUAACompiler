package backend;

import java.math.BigInteger;

/**
 * 在编译时分析固定乘数或除数，把运行时运算改写为移位、加减或取乘积高位。取余还要保留原被除数，
 * 最后减去商与除数的积。
 */
final class ConstantArithmetic {
    /** 常量算术只在翻译当前指令时选择方案，所有计算结果写入本次汇编缓冲区，工具类本身不保存运算状态。 */
    private ConstantArithmetic() { }

    /**
     * 将当前结果乘回常数。乘零直接清零，乘二的幂左移相应位数，乘数为负再取负，
     * 其余先尝试用移位加减组合。
     */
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

    /**
     * 枚举移位量，检查乘数能否写成二的幂加一、减一或一减二的幂。分别对应移位后加原数、
     * 移位后减原数和原数减移位结果。
     * 移位结果暂存在独立寄存器中。即使最终结果与原数共用位置，第二条指令也仍能正确读取原数。
     */
    static boolean multiplySmall(MipsModule mips, String source, String result, int value) {
        if (System.getProperty("compiler.smallMultiply", "on").equalsIgnoreCase("off") ||
            value == 0 || value == 1 || value == -1) return false;
        for (int shift = 1; shift <= 31; shift++) {
            long power = 1L << shift;
            String operation;
            boolean reversed = false;
            if (value == (int)(power + 1)) operation = "addu";
            else if (value == (int)(power - 1)) operation = "subu";
            else if (value == (int)(1 - power)) { operation = "subu"; reversed = true; }
            else continue;
            mips.instruction("sll", "$t1", source, Integer.toString(shift));
            mips.instruction(operation, result, reversed ? source : "$t1", reversed ? "$t1" : source);
            return true;
        }
        return false;
    }

    /**
     * 在编译时根据有符号除数的绝对值选择求商过程。除以一或负一直接得到商，二的幂采用带偏置的移位，
     * 其他常数用预先计算的乘数和移位量求商。
     * 求余与求商共用前半段。先保存被除数，再从被除数中减去商与原除数的乘积。
     */
    static void divide(MipsModule mips, int divisor, boolean remainder) {
        // 求商会覆盖原被除数。要求余数时先备份，最后计算原被除数减去商乘除数。
        if (remainder) mips.instruction("move", "$t2", "$t0");
        long magnitude = Math.abs((long) divisor);
        if (magnitude == 1) {
            if (divisor < 0) mips.instruction("subu", "$t0", "$zero", "$t0");
        } else if ((magnitude & (magnitude - 1)) == 0) {
            int shift = Long.numberOfTrailingZeros(magnitude);
            // 算术右移得到全零或全一的符号掩码，再逻辑右移得到偏置。非负数加零，负数加除数绝对值减一，
            // 使之后的算术右移按向零截断求商。
            mips.instruction("sra", "$t1", "$t0", "31");
            mips.instruction("srl", "$t1", "$t1", Integer.toString(32 - shift));
            mips.instruction("addu", "$t0", "$t0", "$t1");
            mips.instruction("sra", "$t0", "$t0", Integer.toString(shift));
            if (divisor < 0) mips.instruction("subu", "$t0", "$zero", "$t0");
        } else {
            // 用足够宽的整数计算放大后的倒数上下界，避免编译期间计算乘数时溢出。
            int shift = 64 - Long.numberOfLeadingZeros(magnitude - 1);
            BigInteger numerator = BigInteger.ONE.shiftLeft(32 + shift);
            BigInteger denominator = BigInteger.valueOf(magnitude);
            long low = numerator.divide(denominator).longValueExact();
            long high = numerator.add(BigInteger.ONE.shiftLeft(shift + 1)).divide(denominator).longValueExact();
            // 只要上下界同时减半后仍可区分，就缩小乘数和移位量。最终取上界生成乘法。
            while (shift > 0 && (low >> 1) < (high >> 1)) {
                low >>= 1;
                high >>= 1;
                shift--;
            }
            mips.immediate("$t1", (int) high);
            mips.instruction("mult", "$t0", "$t1");
            mips.instruction("mfhi", "$t1");
            // 若乘数按有符号三十二位解释会变成负数，乘积高位会少一个被除数，在这里补回。
            if (high >= (1L << 31)) mips.instruction("addu", "$t1", "$t1", "$t0");
            if (shift > 0) mips.instruction("sra", "$t1", "$t1", Integer.toString(shift));
            // 逻辑右移 31 位取原被除数的符号位，被除数为负时补一使商向零截断。除数为负时最后再取反。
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
