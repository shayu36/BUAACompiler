package backend;

import java.util.EnumSet;

/** 每个输入输出调用点先准备参数。能直接执行的系统调用当场生成，其余调用共用后面补入的辅助函数。 */
final class MipsRuntime {
    /** 分开记录整数、字符和字符串的读写，最后只补入实际用到的辅助函数。 */
    enum Builtin {
        GET_CHAR("get_char"), GET_INT("get_int"), GET_STRING("get_string"),
        PUT_CHAR("put_char"), PUT_INT("put_int"), PUT_STRING("put_string");

        final String label;

        /**
         * 为一种内置功能建立固定的运行库入口。参数是操作的短名称，统一的前缀把辅助例程与用户函数区分开。
         * 各调用点和最终生成的函数体共享这个标签，重复使用同一功能只需要一份实现。
         */
        Builtin(String name) {
            label = "__sysy_" + name;
        }

        /**
         * 从传入的函数名识别运行库操作，使按名称发出的调用与专用输入输出指令采用相同的实现。
         * 两个字符串输出名称对应同一个操作。
         * 识别成功后可以使用专门的传参和系统服务，无法识别时返回空值，交给普通调用流程。
         */
        static Builtin forFunction(String name) {
            return switch (name) {
                case "@get_char" -> GET_CHAR;
                case "@get_int" -> GET_INT;
                case "@get_string" -> GET_STRING;
                case "@put_char" -> PUT_CHAR;
                case "@put_int" -> PUT_INT;
                case "@put_string", "@put_str" -> PUT_STRING;
                default -> null;
            };
        }
    }

    private final EnumSet<Builtin> used = EnumSet.noneOf(Builtin.class);

    /**
     * 为参数指定的内置操作生成一次调用，汇编写入第一个参数提供的模块。所需数据此时已在约定的参数寄存器中。
     * 整数输出可直接交给系统执行。其他操作通过带返回地址的跳转进入共享辅助函数，同时登记稍后要补入的函数体。
     * 同一项功能即使在多处调用，也只扩大一次运行库的代码体积，各处返回到自己的调用点继续执行。
     */
    void call(MipsModule mips, Builtin builtin) {
        if (builtin == Builtin.PUT_INT) {
            // 整数已经放在第一个参数寄存器，只需把服务号写到返回值寄存器，随后由系统完成输出。
            mips.immediate("$v0", 1);
            mips.instruction("syscall");
        } else {
            // 同一功能可以有许多调用点。集合只登记一次函数体，但每次调用都要生成自己的跳转和返回地址。
            used.add(builtin);
            mips.transfer("jal", builtin.label);
        }
    }

    /**
     * 在所有调用点确定后，向传入的汇编模块补齐实际需要的运行库及缓冲区。各调用点共享同一套输入状态和输出实现。
     * 整数和字符串输入都建立在按字节读入的基础上。预读槽保留多读的一个字节，使下一次输入可以接着读而不丢字符。
     * 读取整数要把数字字符转换成数值，读取字符串还要限制写入长度并留出结束零的位置。
     * 字符和字符串输出都按字节写出，前者长度固定为一，后者从起点扫描到结束零确定长度，结束零本身不输出。
     */
    void emit(MipsModule mips) {
        if (used.contains(Builtin.GET_CHAR) || used.contains(Builtin.GET_INT) ||
            used.contains(Builtin.GET_STRING)) {
            // 预读槽用一个整字存着，可以同时表示所有非负字节和表示空槽的负一。另留一个字节接收系统读入的原始数据。
            mips.data.append("""
                .align 2
                __sysy_pending_byte: .word -1
                __sysy_input_byte: .space 1
                """);
            // 先把预读槽装进返回值寄存器。非负说明已有字符，把槽重置为负一后就能直接返回。
            // 空槽才走标准输入。十四号服务接收文件号零、单字节缓冲区地址和长度一，返回实际读到的字节数。
            // 读到的数量大于零就按无符号字节加载，最高位为一的字符也不会被当成负数。读不到则返回负一。
            mips.text.append("""
                __sysy_get_char:
                    lw $v0, __sysy_pending_byte
                    bltz $v0, __sysy_read_stdin
                    nop
                    li $a0, -1
                    sw $a0, __sysy_pending_byte
                    jr $ra
                    nop
                __sysy_read_stdin:
                    li $v0, 14
                    move $a0, $zero
                    la $a1, __sysy_input_byte
                    li $a2, 1
                    syscall
                    blez $v0, __sysy_input_eof
                    nop
                    lbu $v0, __sysy_input_byte
                    jr $ra
                    nop
                __sysy_input_eof:
                    li $v0, -1
                    jr $ra
                    nop
                """);
        }
        if (used.contains(Builtin.GET_INT)) {
            // 读整数需要多次调用读字节入口，先把外层返回地址备份到八号临时寄存器。累计值从零开始，符号初始为正。
            // 每次取字节先扣除一次读取额度，最多取五百一十一个。换行或输入结束就收尾，其余前导空白跳过。
            // 读到负号把符号改成负一，正负号都要向后再取一个字符。没有符号时用当前字符直接进入数字判断。
            // 字符编码减去数字零的编码，再按无符号数判断是否小于十。这样小于零的差值也会被排除。
            // 是数字就把累计值乘十并加上新的一位，否则继续消耗本行剩余字符。最后乘回符号，沿备份的返回地址离开。
            // 内部取字节时直接跳到共用入口，让它沿已有的返回地址回到读整数的循环。额度耗尽时直接返回负一。
            mips.text.append("""
                __sysy_get_int:
                    move $t8, $ra
                    move $t4, $zero
                    li $t5, 1
                    li $t6, 10
                    li $t2, 511
                __sysy_int_skip_space:
                    jal __sysy_int_read_byte
                    nop
                    blez $v0, __sysy_int_done
                    nop
                    beq $v0, $t6, __sysy_int_done
                    nop
                    slti $t7, $v0, 33
                    bne $t7, $zero, __sysy_int_skip_space
                    nop
                    li $t7, 45
                    bne $v0, $t7, __sysy_int_plus
                    nop
                    li $t5, -1
                    j __sysy_int_next
                    nop
                __sysy_int_plus:
                    li $t7, 43
                    bne $v0, $t7, __sysy_int_digit
                    nop
                __sysy_int_next:
                    jal __sysy_int_read_byte
                    nop
                __sysy_int_digit:
                    addiu $t7, $v0, -48
                    sltiu $t9, $t7, 10
                    beq $t9, $zero, __sysy_int_consume_line
                    nop
                    mul $t4, $t4, $t6
                    addu $t4, $t4, $t7
                    j __sysy_int_next
                    nop
                __sysy_int_consume_line:
                    bltz $v0, __sysy_int_done
                    nop
                    beq $v0, $t6, __sysy_int_done
                    nop
                    jal __sysy_int_read_byte
                    nop
                    j __sysy_int_consume_line
                    nop
                __sysy_int_done:
                    mul $v0, $t4, $t5
                    jr $t8
                    nop
                __sysy_int_read_byte:
                    beq $t2, $zero, __sysy_int_buffer_end
                    nop
                    addiu $t2, $t2, -1
                    j __sysy_get_char
                    nop
                __sysy_int_buffer_end:
                    li $v0, -1
                    jr $ra
                    nop
                """);
        }
        if (used.contains(Builtin.GET_STRING)) {
            // 先备份调用者的返回地址，再从前两个参数寄存器取出写指针和容量。容量不大于零就直接返回，不消耗输入。
            // 逐字节读到换行或输入结束时收尾。遇到回车要多读一个字节，如果不是换行，就把它留给下一次读取。
            // 写入普通字符后指针前进一格，剩余容量减一。只剩一格时仍读完这一行，避免剩余字符混进下次输入。
            // 末尾至少有两格才追加换行，最后一格始终留给零字节。写完沿先前保存的地址返回。
            mips.text.append("""
                __sysy_get_string:
                    move $t8, $ra
                    move $t4, $a0
                    move $t5, $a1
                    blez $t5, __sysy_string_done
                    nop
                    li $t6, 10
                __sysy_string_read:
                    jal __sysy_get_char
                    nop
                    bltz $v0, __sysy_string_finish
                    nop
                    beq $v0, $t6, __sysy_string_finish
                    nop
                    li $t7, 13
                    beq $v0, $t7, __sysy_string_cr
                    nop
                    slti $t7, $t5, 2
                    bne $t7, $zero, __sysy_string_read
                    nop
                    sb $v0, 0($t4)
                    addiu $t4, $t4, 1
                    addiu $t5, $t5, -1
                    j __sysy_string_read
                    nop
                __sysy_string_cr:
                    jal __sysy_get_char
                    nop
                    beq $v0, $t6, __sysy_string_finish
                    nop
                    sw $v0, __sysy_pending_byte
                __sysy_string_finish:
                    blez $t5, __sysy_string_done
                    nop
                    slti $t7, $t5, 2
                    bne $t7, $zero, __sysy_string_terminate
                    nop
                    sb $t6, 0($t4)
                    addiu $t4, $t4, 1
                __sysy_string_terminate:
                    sb $zero, 0($t4)
                __sysy_string_done:
                    jr $t8
                    nop
                """);
        }
        if (used.contains(Builtin.PUT_CHAR)) {
            // 先把第一个参数的低八位存到单字节缓冲区，再把缓冲区地址和长度一放进后两个参数寄存器。
            // 此时原字符已经保存在内存里，第一个参数寄存器可以改装标准输出文件号一。十五号服务按指定长度写出这个字节。
            mips.data.append("__sysy_output_byte: .space 1\n");
            mips.text.append("""
                __sysy_put_char:
                    sb $a0, __sysy_output_byte
                    la $a1, __sysy_output_byte
                    li $a2, 1
                    li $a0, 1
                    li $v0, 15
                    syscall
                    jr $ra
                    nop
                """);
        }
        if (used.contains(Builtin.PUT_STRING)) {
            // 把首地址留在第二个参数寄存器，另用一个指针逐字节向后找结束零。只有扫描指针前进，首地址始终不变。
            // 两个地址相减得到不含结束零的长度。把长度、首地址和标准输出文件号交给十五号服务，整段一次写出。
            mips.text.append("""
                __sysy_put_string:
                    move $a1, $a0
                    move $t4, $a0
                __sysy_put_string_length:
                    lbu $t5, 0($t4)
                    beq $t5, $zero, __sysy_put_string_write
                    nop
                    addiu $t4, $t4, 1
                    j __sysy_put_string_length
                    nop
                __sysy_put_string_write:
                    subu $a2, $t4, $a1
                    li $a0, 1
                    li $v0, 15
                    syscall
                    jr $ra
                    nop
                """);
        }
    }
}
