package backend;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 逐行跟踪一段连续指令里每个寄存器和固定内存位置保存的值。
 * 两个位置的标记相同，说明它们现在装着同一个值，可以据此省去重复装载或搬运。
 */
final class LocalPeephole {
    private static final Pattern REGISTER = Pattern.compile("\\$(zero|v[01]|a[0-3]|t[0-9]|s[0-7]|sp|gp|ra)");
    private static final Pattern HOME = Pattern.compile("-?\\d+\\(\\$(sp|gp)\\)");
    private static final Set<String> DEFINES_FIRST = Set.of(
        "addu", "addiu", "subu", "mul", "slt", "sltu", "slti", "sltiu", "seq", "sne",
        "sll", "srl", "sra", "sllv", "srlv", "srav", "and", "andi", "or", "ori",
        "xor", "xori", "nor", "lui", "la", "mfhi", "mflo", "lbu", "lb", "lh", "lhu");
    /** 常量用完整的三十二位内容比较。两次分别装入相同的数，也能认出值相同。 */
    private record Constant(int bits) { }
    /** 位宽只说明哪些高位一定为零。给每个未知值另留一个标记，避免把两个不同的字节误当成同一个值。 */
    private record Bounded(Object identity, int bits) { }
    private final Map<String, Object> registers = new LinkedHashMap<>();
    private final Map<String, Object> memory = new HashMap<>();

    /**
     * 在生成的汇编中消除局部冗余，尤其是寄存器分配和指令展开后才显现的重复装数、搬运和栈槽读写。
     * 第一个参数提供完整代码段。沿一段连续执行的代码同时跟踪寄存器和固定地址里存放的内容，能证明结果已存在就复用。
     * 遇到可能从其他路径进入的标签或作用不明的指令时放弃已有记录，避免把上一条路径上的结论带到另一条路径。
     */
    static void run(StringBuilder text, BackendTrace trace) {
        LocalPeephole pass = new LocalPeephole();
        StringBuilder result = new StringBuilder(text.length());
        String[] lines = text.toString().split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            // 返回原行就保留，返回另一条指令就换掉，返回空值就删掉。三种情况都会先更新后面要用的值记录。
            String replacement = pass.rewrite(line);
            if (trace != null && !line.equals(replacement)) {
                trace.edit(i, line, replacement, false);
                // 先给删掉的行留下空位，最后统一压紧，这样按原行号查找时仍能对上位置。
                if (replacement == null) lines[i] = null;
            }
            if (replacement != null) result.append(replacement).append('\n');
        }
        if (trace != null) trace.cleanup("LocalPeephole.run", lines, false);
        // 所有判断都结束后才能清空原文，避免正在检查的后半段随前面的删除一起移位。
        text.setLength(0);
        text.append(result);
    }

    /**
     * 取得传入寄存器当前内容的标记，供后续判断两个位置是否持有同一份值。
     * 复制指令会让两个寄存器共享标记，其中一个后来被改写时另一个仍保留旧标记。
     * 这样即使不知道具体数值也能识别重复搬运。
     */
    private Object value(String register) {
        if (register.equals("$zero")) return new Constant(0);
        return registers.computeIfAbsent(register, ignored -> new Object());
    }

    /**
     * 更新目标寄存器和内容标记之间的对应关系，两个参数依次表示写到哪里和写入什么。
     * 普通改写只替换这个寄存器的旧记录。栈顶或全局基址一变，
     * 原来的相对地址就可能指向别处，需要同时清除内存记录。
     * 零寄存器的内容恒定，任何写入都不会改变它代表的值。
     */
    private void define(String register, Object value) {
        if (register.equals("$zero")) return;
        if (register.equals("$sp") || register.equals("$gp")) memory.clear();
        registers.put(register, value);
    }

    /**
     * 根据传入的内容标记查找仍保存该值的寄存器，为消除重复读取提供可直接复用的数据来源。
     * 零值始终可以从零寄存器取得。普通副本只在可用的数据寄存器中寻找，返回空值表示仍应从内存读取。
     * 因此先前执行过一次写入还不够，必须确认写入的那份内容现在仍能从某个寄存器取得。
     */
    private String holder(Object value) {
        if (value.equals(new Constant(0))) return "$zero";
        for (var entry : registers.entrySet()) {
            if (!entry.getKey().equals("$sp") && !entry.getKey().equals("$gp") &&
                entry.getValue().equals(value)) return entry.getKey();
        }
        return null;
    }

    /**
     * 记录固定地址最近一次已知的内容，两个参数分别是地址和内容标记。以后读到同一位置时可以据此寻找寄存器副本。
     * 记录只用于减少访问，不承担保存运行时数据的职责。
     * 达到容量上限时清表，丢失的只是复用机会，后续仍能正常从内存取值。
     */
    private void remember(String address, Object value) {
        if (memory.size() >= 128) memory.clear();
        memory.put(address, value);
    }

    /**
     * 推断传入值可能占用的低位数，判断后面的掩码会不会真正删掉有效位。
     * 无符号字节读取和比较结果都有已知位宽。
     * 若掩码已覆盖全部可能为一的位置，按位与可以简化为复制，甚至完全省略。
     * 无法证明位宽更小时按三十二位处理，保留可能改变结果的掩码。
     */
    private static int width(Object value) {
        if (value instanceof Constant constant) return 32 - Integer.numberOfLeadingZeros(constant.bits());
        return value instanceof Bounded bounded ? bounded.bits() : 32;
    }

    /**
     * 判断传入的这一行汇编对寄存器或内存是否有新的作用，并把执行后的已知内容留给下一行使用。
     * 目标寄存器已含相同值时可删去重复装数或搬运。固定位置的内容仍有副本时，重复读取可以改成寄存器复制。
     * 写入可能改变其他地址所指的内容，无法排除重叠时就丢弃旧的内存记录。
     * 遇到无法可靠分析的指令则保留原行并清空已知状态。
     * 返回空值表示删除，返回新文本表示替换。每一次化简都以保留后续指令能看到的内容为依据。
     */
    private String rewrite(String original) {
        // 只拿注释前面的部分做匹配，原行单独保留。空行和空操作不会改变任何值，可以直接跳过。
        String code = original.split("#", 2)[0].trim();
        if (code.isEmpty() || code.equals("nop")) return original;
        // 用第一个空格分开操作码和参数区，再按逗号切分各个操作数，去掉逗号两边多余的空格。
        int split = code.indexOf(' ');
        String op = split < 0 ? code : code.substring(0, split);
        String[] args = split < 0 ? new String[0] : code.substring(split + 1).trim().split("\\s*,\\s*");
        if (op.equals("li") && args.length == 2 && REGISTER.matcher(args[0]).matches()) {
            try {
                // 先按整数常量的写法解出数，再取低三十二位。两种文本只要写入相同的位模式，就可以认作同一内容。
                Object constant = new Constant((int) Long.decode(args[1]).longValue());
                // 目标寄存器已经装着同一个常量，再装一次也不会改变结果。
                if (value(args[0]).equals(constant)) return null;
                define(args[0], constant);
                return original;
            } catch (NumberFormatException ignored) { }
        }
        // 复制的两端都得是已知格式的寄存器。若原来已经装着同一内容，省掉搬运也不会改变以后的读取结果。
        if (op.equals("move") && args.length == 2 && REGISTER.matcher(args[0]).matches() &&
            REGISTER.matcher(args[1]).matches()) {
            Object source = value(args[1]);
            if (value(args[0]).equals(source)) return null;
            // 复制让两个寄存器暂时共用一个值标记。以后写入其中一个，另一个仍保留原值。
            define(args[0], source);
            return original;
        }
        if (op.equals("andi") && args.length == 3 && REGISTER.matcher(args[0]).matches() &&
            REGISTER.matcher(args[1]).matches()) {
            try {
                // 先还原按位与的立即数。只有能按无符号十六位解释时，才按下面的掩码规则更新记录。
                int mask = Integer.decode(args[2]);
                if (mask >= 0 && mask <= 65535) {
                    Object source = value(args[1]);
                    // 掩码若保留了源值所有可能为一的位，按位与就等于复制原值。目标已经有这个值时连复制也能省。
                    long possibleBits = (1L << width(source)) - 1;
                    // 掩码如果覆盖了源值所有可能为一的位，结果必然和源值相同。目的地已经有它就删掉，否则改成复制。
                    if ((mask & possibleBits) == possibleBits) {
                        if (value(args[0]).equals(source)) return null;
                        define(args[0], source);
                        return "    move " + args[0] + ", " + args[1];
                    }
                    // 掩码为零时结果必然为零。其余情况虽然算不出具体值，也能从掩码最高的一位知道结果最多占几位。
                    define(args[0], mask == 0 ? new Constant(0) :
                        new Bounded(new Object(), 32 - Integer.numberOfLeadingZeros(mask)));
                    return original;
                }
            } catch (NumberFormatException ignored) { }
        }
        if (op.equals("sw") && args.length == 2 && REGISTER.matcher(args[0]).matches()) {
            Object source = value(args[0]);
            // 只直接追踪栈顶或全局基址加固定偏移的位置。其他指针也可能指向这些位置，却无法单靠文本判断相等。
            boolean home = HOME.matcher(args[1]).matches();
            // 这个地址已存着相同的值就不用再写。否则新指针可能和旧地址指向同一处，先让旧记录失效，再记住本次能确定的写入。
            if (home && source.equals(memory.get(args[1]))) return null;
            // 确实要写内存时，先让可能被覆盖的旧记录全部失效，再给能确定的位置登记刚写入的值。
            memory.clear();
            if (home) remember(args[1], source);
            return original;
        }
        if (op.equals("lw") && args.length == 2 && REGISTER.matcher(args[0]).matches() &&
            !args[0].equals("$sp") && !args[0].equals("$gp")) {
            // 即使两条指令地址写法相同，也只有固定位置才能查表。装入会改变基址本身的情况已经在上面排除。
            boolean home = HOME.matcher(args[1]).matches();
            Object known = home ? memory.get(args[1]) : null;
            // 先看目标自己是否已经有这个值，再找别的寄存器有没有副本。两处都找不到才真正读内存。
            if (known != null) {
                if (value(args[0]).equals(known)) return null;
                // 目标寄存器里没有这个值，就查其他寄存器。如果还有一份副本，用一次寄存器复制代替读内存。
                String source = holder(known);
                if (source != null) {
                    define(args[0], known);
                    return "    move " + args[0] + ", " + source;
                }
            }
            // 没有可用副本就保留真实读取。给这次结果和对应的内存位置登记同一个标记，下一次读取就能认出它。
            Object loaded = known != null ? known : new Object();
            define(args[0], loaded);
            if (home && !args[0].equals("$zero")) remember(args[1], loaded);
            return original;
        }
        // 已知这类指令写第一个操作数，其他寄存器里的旧值仍有效。根据结果能占几位，给目的寄存器换一个新标记。
        if (DEFINES_FIRST.contains(op) && args.length > 0 && REGISTER.matcher(args[0]).matches()) {
            // 根据结果类型记下可能为一的低位。比较结果只有一位，补零读取的字节和半字最多分别占八位和十六位。
            int bits = switch (op) {
                case "lbu" -> 8;
                case "lhu" -> 16;
                case "slt", "sltu", "slti", "sltiu", "seq", "sne" -> 1;
                default -> 32;
            };
            // 一位比较结果、补零读取的字节和半字都有明确上界，后面可以据此判断再次截断是否多余。
            define(args[0], bits == 32 ? new Object() : new Bounded(new Object(), bits));
            return original;
        }
        // 到标签处可能有别的路径汇入，调用也可能改写原值。碰到这些边界或无法判断效果的指令，清空记录重新分析。
        registers.clear();
        memory.clear();
        return original;
    }
}
