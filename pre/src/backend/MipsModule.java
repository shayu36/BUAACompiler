package backend;

/** 数据定义和可执行指令分别写进两个缓冲区。写指令时顺便统计改写返回地址的调用，函数出口会用到这个计数。 */
final class MipsModule {
    final StringBuilder data = new StringBuilder(".data\n");
    final StringBuilder text = new StringBuilder(".text\n");
    int callCount;

    /**
     * 在代码段的当前位置为参数指定的基本块、函数或局部跳转目标命名。
     * 跳转以标签定位，实际从标签后的指令继续执行。改变基本块的输出顺序时仍可沿用原来的目标名字。
     */
    void label(String name) {
        text.append(name).append(":\n");
    }

    /**
     * 把操作码和依次给出的操作数拼成一行汇编，并统一识别会改变返回地址的调用。
     * 统计实际发出的带链接跳转，可以同时覆盖普通函数和运行库调用。
     * 仅看源程序中有没有函数名无法判断是否要备份返回地址。
     * 函数体生成前后计数相同，说明这段代码没有发出此类调用，入口和出口就有机会省掉返回地址的存取。
     */
    void instruction(String operation, String... operands) {
        if (operation.equals("jal") || operation.equals("jalr")) callCount++;
        text.append("    ").append(operation);
        // 有操作数才补空格和逗号。没有操作数的指令只写操作码，下面同样以换行结束。
        if (operands.length > 0) {
            text.append(' ').append(String.join(", ", operands));
        }
        text.append('\n');
    }

    /**
     * 生成一条控制转移指令并为延迟槽留出安全位置。第一个参数是跳转操作，其余参数给出判断寄存器或目标。
     * 启用延迟槽时，紧随跳转的指令仍会执行。先放空操作，避免把另一条路径上的计算提前执行。
     * 分支化简依靠这种固定排列识别可缩短的跳转组合，最后再按目标运行环境决定是否保留空操作。
     */
    void transfer(String operation, String... operands) {
        instruction(operation, operands);
        instruction("nop");
    }

    /**
     * 将第二个参数给出的完整整数放入第一个参数指定的寄存器，供无法直接携带这个常量的指令使用。
     * 这里输出装入立即数的伪指令。汇编器根据数值范围决定是否需要分开构造高位和低位，
     * 因此一行汇编可能对应多条机器指令。
     */
    void immediate(String register, int value) {
        instruction("li", register, Integer.toString(value));
    }

    /**
     * 生成基值加常量的计算，既能调整栈顶和形成地址，也能完成普通整数的常量加减。
     * 前两个参数是接收结果和提供基值的寄存器，第三个是带符号的增量。增量能放入有符号十六位时一条指令就够。
     * 大增量先借专用临时寄存器装入，再做寄存器加法。用于取址时这里只形成地址，对象的内容还留在内存里。
     */
    void addOffset(String target, String base, int offset) {
        if (offset >= Short.MIN_VALUE && offset <= Short.MAX_VALUE) {
            instruction("addiu", target, base, Integer.toString(offset));
        } else {
            // 这里专用的临时寄存器不参与普通值分配，所以展开大偏移时不会盖掉仍需保留的变量。
            immediate("$t3", offset);
            instruction("addu", target, base, "$t3");
        }
    }

    /**
     * 把一次内存访问转换为目标机能够编码的寻址形式。参数依次是读写操作、数据寄存器、基址寄存器和字节偏移。
     * 偏移较小时一条指令同时完成地址相加和读写。栈帧或数组较大时，偏移可能超过有符号十六位。
     * 此时先用临时寄存器算出完整地址，再以零偏移访问。多出来的是地址计算，实际读写次数和宽度都不变。
     */
    void memory(String operation, String register, String base, int offset) {
        if (offset < Short.MIN_VALUE || offset > Short.MAX_VALUE) {
            addOffset("$t3", base, offset);
            // 偏移已经包含在新基址里。最后的访存若仍带旧偏移，就会把同一段距离加两遍。
            base = "$t3";
            offset = 0;
        }
        instruction(operation, register, offset + "(" + base + ")");
    }

    /**
     * 把分别收集的静态数据和可执行指令合成完整程序，返回可交给汇编器的文本。
     * 函数翻译途中才发现需要的缓冲区也能追加到数据段，最终仍然是数据集中在前，各函数与运行库集中在后。
     */
    @Override
    public String toString() {
        return data.toString() + "\n" + text;
    }
}
