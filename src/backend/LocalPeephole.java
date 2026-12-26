package backend;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 顺序模拟直线代码中寄存器和固定内存位置的内容。复制操作沿用源值的标记，产生新值的运算更新标记，
 * 未知的控制流和内存影响会使记录失效。
 * 同一值已经在目标位置时删除重复指令，已有寄存器持有待取的值时用搬运代替读取。
 */
final class LocalPeephole {
    private static final Pattern REGISTER = Pattern.compile("\\$(zero|v[01]|a[0-3]|t[0-9]|s[0-7]|sp|gp|ra)");
    private static final Pattern HOME = Pattern.compile("-?\\d+\\(\\$(sp|gp)\\)");
    private static final Set<String> DEFINES_FIRST = Set.of(
        "addu", "addiu", "subu", "mul", "slt", "sltu", "slti", "sltiu", "seq", "sne",
        "sll", "srl", "sra", "sllv", "srlv", "srav", "and", "andi", "or", "ori",
        "xor", "xori", "nor", "lui", "la", "mfhi", "mflo", "lbu", "lb", "lh", "lhu");
    /** 已知常量按完整的位模式比较。两次独立装入同一个数时，可以识别它们相等。 */
    private record Constant(int bits) { }
    /** 记录未知值的身份和可能用到的低位数。两次不同的字节读取虽然都只占八位，内容未必相同。 */
    private record Bounded(Object identity, int bits) { }
    private final Map<String, Object> registers = new LinkedHashMap<>();
    private final Map<String, Object> memory = new HashMap<>();

    /** 按原顺序逐行判断保留、改写还是删除，将留下的指令拼回代码段。开启追踪时同步更新这些行的来源。 */
    static void run(StringBuilder text, BackendTrace trace) {
        LocalPeephole pass = new LocalPeephole();
        StringBuilder result = new StringBuilder(text.length());
        String[] lines = text.toString().split("\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String replacement = pass.rewrite(line);
            if (trace != null && !line.equals(replacement)) {
                trace.edit(i, line, replacement, false);
                if (replacement == null) lines[i] = null;
            }
            if (replacement != null) result.append(replacement).append('\n');
        }
        if (trace != null) trace.cleanup("LocalPeephole.run", lines, false);
        text.setLength(0);
        text.append(result);
    }

    /** 零寄存器始终代表常量零。第一次读到内容未知的寄存器时创建唯一标记，再读时复用它，直到发生改写。 */
    private Object value(String register) {
        if (register.equals("$zero")) return new Constant(0);
        return registers.computeIfAbsent(register, ignored -> new Object());
    }

    /** 更新寄存器当前持有的值。若栈顶或全局基址变动，相同的偏移可能指向新地址，原有内存记录全部失效。 */
    private void define(String register, Object value) {
        if (register.equals("$zero")) return;
        if (register.equals("$sp") || register.equals("$gp")) memory.clear();
        registers.put(register, value);
    }

    /**
     * 要找的值是零就直接取零寄存器。否则逐个比较寄存器的值标记，
     * 找到仍然保留该值的普通寄存器作为搬运来源。
     */
    private String holder(Object value) {
        if (value.equals(new Constant(0))) return "$zero";
        for (var entry : registers.entrySet()) {
            if (!entry.getKey().equals("$sp") && !entry.getKey().equals("$gp") &&
                entry.getValue().equals(value)) return entry.getKey();
        }
        return null;
    }

    /** 用固定地址记住最近读写的值。记录达到 128 项时重新开始收集，避免长直线代码积累过多条目。 */
    private void remember(String address, Object value) {
        if (memory.size() >= 128) memory.clear();
        memory.put(address, value);
    }

    /** 已知常量通过前导零数求出所需位数。已知范围的值沿用记录的位宽，其余按完整三十二位处理。 */
    private static int width(Object value) {
        if (value instanceof Constant constant) return 32 - Integer.numberOfLeadingZeros(constant.bits());
        return value instanceof Bounded bounded ? bounded.bits() : 32;
    }

    /**
     * 拆出操作码和操作数，按指令效果模拟本行执行后寄存器和内存中的值。依据执行前后的值是否相同，
     * 决定保留、替换或删除本行。
     * 即使省去原指令，表里仍要准确表示保留的汇编执行后的状态，后面的判断才成立。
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
                // 目标寄存器已经是同一常量，重复装载不改变任何值，直接去掉。
                if (value(args[0]).equals(constant)) return null;
                define(args[0], constant);
                return original;
            } catch (NumberFormatException ignored) { }
        }
        if (op.equals("move") && args.length == 2 && REGISTER.matcher(args[0]).matches() &&
            REGISTER.matcher(args[1]).matches()) {
            Object source = value(args[1]);
            if (value(args[0]).equals(source)) return null;
            // 复制后两个寄存器指向同一值标记。后续单独覆盖其中一个，只会改写它自己的记录。
            define(args[0], source);
            return original;
        }
        if (op.equals("andi") && args.length == 3 && REGISTER.matcher(args[0]).matches() &&
            REGISTER.matcher(args[1]).matches()) {
            try {
                int mask = Integer.decode(args[2]);
                if (mask >= 0 && mask <= 65535) {
                    Object source = value(args[1]);
                    // 若掩码覆盖了源值所有可能为一的位，按位与就不会改变源值。目标内容相同时省去运算，否则改成复制。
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
            // 相同地址已有相同值时省去重复写入。其他写入可能经不同指针覆盖旧地址，
            // 清空记录后只记本次能定位的字。
            if (home && source.equals(memory.get(args[1]))) return null;
            memory.clear();
            if (home) remember(args[1], source);
            return original;
        }
        if (op.equals("lw") && args.length == 2 && REGISTER.matcher(args[0]).matches() &&
            !args[0].equals("$sp") && !args[0].equals("$gp")) {
            boolean home = HOME.matcher(args[1]).matches();
            Object known = home ? memory.get(args[1]) : null;
            // 再次读同一地址，先检查目标寄存器本身，再找其他仍持有该值的寄存器。两者都没有才保留读内存。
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
            // 按产生结果的指令推断哪些高位一定是零。比较结果只有一位，
            // 无符号字节和半字分别最多占八位和十六位。
            int bits = switch (op) {
                case "lbu" -> 8;
                case "lhu" -> 16;
                case "slt", "sltu", "slti", "sltiu", "seq", "sne" -> 1;
                default -> 32;
            };
            define(args[0], bits == 32 ? new Object() : new Bounded(new Object(), bits));
            return original;
        }
        // 遇到标签、跳转、调用或其他不能推断效果的指令就清空记录，避免把某条路径的值带过汇合点。
        registers.clear();
        memory.clear();
        return original;
    }
}
