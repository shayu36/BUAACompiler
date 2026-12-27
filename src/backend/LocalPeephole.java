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

    /** 从头到尾检查每条指令，把保留或替换的行依次写进新缓冲区，最后用它替换原代码段。 */
    static void run(StringBuilder text) {
        LocalPeephole pass = new LocalPeephole();
        StringBuilder result = new StringBuilder(text.length());
        String[] lines = text.toString().split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String replacement = pass.rewrite(line);

            if (replacement != null) result.append(replacement).append('\n');
        }

        text.setLength(0);
        text.append(result);
    }

    /** 零寄存器的值始终已知。其他寄存器首次读取时给一个独立标记，下次读取仍用它，直到有人写入新值。 */
    private Object value(String register) {
        if (register.equals("$zero")) return new Constant(0);
        return registers.computeIfAbsent(register, ignored -> new Object());
    }

    /** 写寄存器就更新它的值标记。栈顶或全局基址一变，同样的偏移就可能指向别处，旧的内存记录也要清空。 */
    private void define(String register, Object value) {
        if (register.equals("$zero")) return;
        if (register.equals("$sp") || register.equals("$gp")) memory.clear();
        registers.put(register, value);
    }

    /** 找出哪个寄存器还保留着待读的值。有现成的副本就能用搬运代替访存，值为零时直接用零寄存器。 */
    private String holder(Object value) {
        if (value.equals(new Constant(0))) return "$zero";
        for (var entry : registers.entrySet()) {
            if (!entry.getKey().equals("$sp") && !entry.getKey().equals("$gp") &&
                entry.getValue().equals(value)) return entry.getKey();
        }
        return null;
    }

    /** 按地址记住最近一次读写的值。记满一百二十八项就重新收集，限制连续直线代码占用的记录空间。 */
    private void remember(String address, Object value) {
        if (memory.size() >= 128) memory.clear();
        memory.put(address, value);
    }

    /** 常量去掉前导零后就能算出有效位数。未知值有位宽记录就沿用，否则按三十二位处理。 */
    private static int width(Object value) {
        if (value instanceof Constant constant) return 32 - Integer.numberOfLeadingZeros(constant.bits());
        return value instanceof Bounded bounded ? bounded.bits() : 32;
    }

    /**
     * 先拆出操作码和操作数，再判断这条指令会改变哪些值。
     * 能证明结果已经存在时省去这条指令，能从寄存器取到同一值时改成搬运。
     */
    private String rewrite(String original) {
        String code = original.split("#", 2)[0].trim();
        if (code.isEmpty() || code.equals("nop")) return original;
        int split = code.indexOf(' ');
        String op = split < 0 ? code : code.substring(0, split);
        String[] args = split < 0 ? new String[0] : code.substring(split + 1).trim().split("\\s*,\\s*");
        if (op.equals("li") && args.length == 2 && REGISTER.matcher(args[0]).matches()) {
            try {
                Object constant = new Constant((int) Long.decode(args[1]).longValue());
                // 目标寄存器已经装着同一个常量，再装一次也不会改变结果。
                if (value(args[0]).equals(constant)) return null;
                define(args[0], constant);
                return original;
            } catch (NumberFormatException ignored) { }
        }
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
                int mask = Integer.decode(args[2]);
                if (mask >= 0 && mask <= 65535) {
                    Object source = value(args[1]);
                    // 掩码若保留了源值所有可能为一的位，按位与就等于复制原值。目标已经有这个值时连复制也能省。
                    long possibleBits = (1L << width(source)) - 1;
                    if ((mask & possibleBits) == possibleBits) {
                        if (value(args[0]).equals(source)) return null;
                        define(args[0], source);
                        return "    move " + args[0] + ", " + args[1];
                    }
                    define(args[0], mask == 0 ? new Constant(0) :
                        new Bounded(new Object(), 32 - Integer.numberOfLeadingZeros(mask)));
                    return original;
                }
            } catch (NumberFormatException ignored) { }
        }
        if (op.equals("sw") && args.length == 2 && REGISTER.matcher(args[0]).matches()) {
            Object source = value(args[0]);
            boolean home = HOME.matcher(args[1]).matches();
            // 这个地址已存着相同的值就不用再写。否则新指针可能和旧地址指向同一处，先让旧记录失效，再记住本次能确定的写入。
            if (home && source.equals(memory.get(args[1]))) return null;
            memory.clear();
            if (home) remember(args[1], source);
            return original;
        }
        if (op.equals("lw") && args.length == 2 && REGISTER.matcher(args[0]).matches() &&
            !args[0].equals("$sp") && !args[0].equals("$gp")) {
            boolean home = HOME.matcher(args[1]).matches();
            Object known = home ? memory.get(args[1]) : null;
            // 先看目标自己是否已经有这个值，再找别的寄存器有没有副本。两处都找不到才真正读内存。
            if (known != null) {
                if (value(args[0]).equals(known)) return null;
                String source = holder(known);
                if (source != null) {
                    define(args[0], known);
                    return "    move " + args[0] + ", " + source;
                }
            }
            Object loaded = known != null ? known : new Object();
            define(args[0], loaded);
            if (home && !args[0].equals("$zero")) remember(args[1], loaded);
            return original;
        }
        if (DEFINES_FIRST.contains(op) && args.length > 0 && REGISTER.matcher(args[0]).matches()) {
            // 根据结果类型记下可能为一的低位。比较结果只有一位，补零读取的字节和半字最多分别占八位和十六位。
            int bits = switch (op) {
                case "lbu" -> 8;
                case "lhu" -> 16;
                case "slt", "sltu", "slti", "sltiu", "seq", "sne" -> 1;
                default -> 32;
            };
            define(args[0], bits == 32 ? new Object() : new Bounded(new Object(), bits));
            return original;
        }
        // 到标签处可能有别的路径汇入，调用也可能改写原值。碰到这些边界或无法判断效果的指令，清空记录重新分析。
        registers.clear();
        memory.clear();
        return original;
    }
}
