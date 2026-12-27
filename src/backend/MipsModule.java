package backend;

/** 数据定义和可执行指令分别写进两个缓冲区。写指令时顺便统计改写返回地址的调用，函数出口会用到这个计数。 */
final class MipsModule {
    final StringBuilder data = new StringBuilder(".data\n");
    final StringBuilder text = new StringBuilder(".text\n");
    int callCount;

    /** 给当前位置起一个名字。跳到这个标签时，从它后面的指令开始执行。 */
    void label(String name) {
        text.append(name).append(":\n");
    }

    /** 把操作码和各个操作数拼成一行。普通跳转只改变执行位置，带链接的跳转还会写入返回地址，所以只给后者计数。 */
    void instruction(String operation, String... operands) {
        if (operation.equals("jal") || operation.equals("jalr")) callCount++;
        text.append("    ").append(operation);
        if (operands.length > 0) {
            text.append(' ').append(String.join(", ", operands));
        }
        text.append('\n');
    }

    /** 每发出一条跳转，就在后面放一条空操作占住延迟槽。先保留这个排列供分支化简识别，最后再按延迟分支设置清理。 */
    void transfer(String operation, String... operands) {
        instruction(operation, operands);
        instruction("nop");
    }

    /** 把常量写成装入寄存器的伪指令，具体需要几条机器指令由汇编器决定。 */
    void immediate(String register, int value) {
        instruction("li", register, Integer.toString(value));
    }

    /** 把字节偏移加到基址上。偏移在有符号十六位范围内时一条指令就够，超出范围就先装入临时寄存器再相加。 */
    void addOffset(String target, String base, int offset) {
        if (offset >= Short.MIN_VALUE && offset <= Short.MAX_VALUE) {
            instruction("addiu", target, base, Integer.toString(offset));
        } else {
            immediate("$t3", offset);
            instruction("addu", target, base, "$t3");
        }
    }

    /** 读写地址由基址寄存器的值加偏移得到。指令装不下大偏移时，先算出完整地址，最后用零偏移访问。 */
    void memory(String operation, String register, String base, int offset) {
        if (offset < Short.MIN_VALUE || offset > Short.MAX_VALUE) {
            addOffset("$t3", base, offset);
            base = "$t3";
            offset = 0;
        }
        instruction(operation, register, offset + "(" + base + ")");
    }

    /** 全部生成完再把数据段放在代码段前面，中间空一行。 */
    @Override
    public String toString() {
        return data.toString() + "\n" + text;
    }
}
