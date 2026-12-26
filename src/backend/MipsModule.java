package backend;

/**
 * 分别积累数据段和代码段，逐行生成标签、指令和操作数。额外统计真正改写返回地址的调用，
 * 供函数出口决定是否恢复返回地址。
 */
final class MipsModule {
    final StringBuilder data = new StringBuilder(".data\n");
    final StringBuilder text = new StringBuilder(".text\n");
    int callCount;

    /** 在代码段单独写一行标签，为函数入口、基本块或临时跳转目标标出位置。 */
    void label(String name) {
        text.append(name).append(":\n");
    }

    /**
     * 将操作码和用逗号分隔的操作数拼成一行。只有直接或间接的带链接跳转才增加调用计数，
     * 函数翻译结束时据此判断是否要保护返回地址。
     */
    void instruction(String operation, String... operands) {
        if (operation.equals("jal") || operation.equals("jalr")) callCount++;
        text.append("    ").append(operation);
        if (operands.length > 0) {
            text.append(' ').append(String.join(", ", operands));
        }
        text.append('\n');
    }

    /**
     * 先发出跳转，再放一条空操作作为延迟槽。分支整理依赖这个排列，
     * 关闭延迟分支的优化版最后会统一去掉它。
     */
    void transfer(String operation, String... operands) {
        instruction(operation, operands);
        instruction("nop");
    }

    /** 把整数写成十进制立即数，生成一条装立即数的伪指令，实际机器指令由汇编器展开。 */
    void immediate(String register, int value) {
        instruction("li", register, Integer.toString(value));
    }

    /** 偏移能装进有符号十六位时只做一次立即数加法。偏移更大时先装进专用临时寄存器，再和基址相加。 */
    void addOffset(String target, String base, int offset) {
        if (offset >= Short.MIN_VALUE && offset <= Short.MAX_VALUE) {
            instruction("addiu", target, base, Integer.toString(offset));
        } else {
            immediate("$t3", offset);
            instruction("addu", target, base, "$t3");
        }
    }

    /**
     * 把指令、数据寄存器、地址偏移和基址排成一次访存。偏移超出有符号十六位范围时，
     * 先在临时寄存器算出完整地址，再把指令中的偏移归零。
     */
    void memory(String operation, String register, String base, int offset) {
        if (offset < Short.MIN_VALUE || offset > Short.MAX_VALUE) {
            addOffset("$t3", base, offset);
            base = "$t3";
            offset = 0;
        }
        instruction(operation, register, offset + "(" + base + ")");
    }

    /** 将数据段放在代码段之前，中间插入空行。最终汇编行号还要算上这些数据行和空行。 */
    @Override
    public String toString() {
        return data.toString() + "\n" + text;
    }
}
