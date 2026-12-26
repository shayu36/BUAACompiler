package backend;

import java.util.EnumSet;

/**
 * 为输入输出生成辅助汇编。整数输出可以直接发系统调用，其余按实际出现的功能补充字节读取、
 * 整行解析和原始字节输出代码。
 */
final class MipsRuntime {
    /** 把整数、字符和字符串的输入与输出分为六种，记录哪些辅助例程最终要写进汇编。 */
    enum Builtin {
        GET_CHAR("get_char"), GET_INT("get_int"), GET_STRING("get_string"),
        PUT_CHAR("put_char"), PUT_INT("put_int"), PUT_STRING("put_string");

        final String label;

        /** 在库函数名前加内部前缀，生成调用点和例程入口共同使用的标签。 */
        Builtin(String name) {
            label = "__sysy_" + name;
        }

        /**
         * 将中间代码里的函数名映射到相应的输入输出功能，字符串输出的两个名字共用同一实现。
         * 其余名字走普通函数传参流程。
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

    /** 输出整数直接设系统调用号为 1。其他功能在使用集合里登记一次，每个调用点都发出带链接跳转。 */
    void call(MipsModule mips, Builtin builtin) {
        if (builtin == Builtin.PUT_INT) {
            mips.immediate("$v0", 1);
            mips.instruction("syscall");
        } else {
            used.add(builtin);
            mips.transfer("jal", builtin.label);
        }
    }

    /**
     * 根据已登记的输入输出种类拼接辅助例程。各输入例程共用单字节读取和预读缓冲，
     * 整数与字符串在此基础上分别完成数值累积和行处理。
     * 输出例程按实际字节数写数据。每种辅助例程只生成一份，多个使用位置跳到同一入口。
     */
    void emit(MipsModule mips) {
        if (used.contains(Builtin.GET_CHAR) || used.contains(Builtin.GET_INT) ||
            used.contains(Builtin.GET_STRING)) {
            // 先检查有没有上次预读留下的字节。有就取走并清空标记，
            // 否则用系统调用号 14 从标准输入读一个字节，读不到时返回负一。
            mips.data.append("""
                .align 2
                __sysy_pending_byte: .word -1
                __sysy_input_byte: .space 1
                """);
            // 预读槽以负一表示空。取走一个有效字节后立即把槽复位，下次读取就会继续访问标准输入。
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
            // 读整数先另存返回地址，以便反复调用读字节例程。跳过前导空白，记录正负号，
            // 每读一位就把累计值乘 10 再加本位。
            // 读到非数字后继续消耗本行，最后乘回符号。计数器把本轮最多读取的字节数限定为 511。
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
            // 字符串按字节写入并给末尾的零留一格。空间用完后仍继续读到行尾，有两格余量时才补换行和结束零。
            // 遇到回车会再读一个字节判断是否紧跟换行。若读到的是下一行的首字节，就暂存给下次输入。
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
            // 字符输出先把低八位写到单字节缓冲区，再通过系统调用号 15 向标准输出写一个字节，
            // 保留原始编码。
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
            // 字符串输出保留首地址，再另用指针向后找结束零。两个地址之差就是要写出的字节数，末尾的零不输出。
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
