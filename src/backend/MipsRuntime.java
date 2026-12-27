package backend;

import java.util.EnumSet;

/** 每个输入输出调用点先准备参数。能直接执行的系统调用当场生成，其余调用共用后面补入的辅助函数。 */
final class MipsRuntime {
    /** 分开记录整数、字符和字符串的读写，最后只补入实际用到的辅助函数。 */
    enum Builtin {
        GET_CHAR("get_char"), GET_INT("get_int"), GET_STRING("get_string"),
        PUT_CHAR("put_char"), PUT_INT("put_int"), PUT_STRING("put_string");

        final String label;

        /** 给辅助函数名加上内部前缀，调用点和函数入口就有了同一个跳转目标。 */
        Builtin(String name) {
            label = "__sysy_" + name;
        }

        /** 根据函数名识别内置操作。两种字符串输出名称共用同一套处理，其他普通函数继续按一般调用传参。 */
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

    /** 整数输出直接用一号系统调用。其余到这里的操作先登记所需功能，再生成跳往对应辅助函数的调用。 */
    void call(MipsModule mips, Builtin builtin) {
        if (builtin == Builtin.PUT_INT) {
            mips.immediate("$v0", 1);
            mips.instruction("syscall");
        } else {
            used.add(builtin);
            mips.transfer("jal", builtin.label);
        }
    }

    /** 根据调用点登记的功能补齐辅助代码。读整数和读字符串都要逐字节取输入，因此共用同一段读字节的代码。 */
    void emit(MipsModule mips) {
        if (used.contains(Builtin.GET_CHAR) || used.contains(Builtin.GET_INT) ||
            used.contains(Builtin.GET_STRING)) {
            // 提前读到下一行的第一个字节时，先存在预读槽里。用负一表示槽中没有待取的字节。
            mips.data.append("""
                .align 2
                __sysy_pending_byte: .word -1
                __sysy_input_byte: .space 1
                """);
            // 优先取预读槽里的字节，取完马上把槽清空。槽为空时才从标准输入读一个字节，读不到就返回负一。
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
            // 读整数要反复调用读字节的代码，先另存本次的返回地址。跳过前导空白，单独记住正负号。
            // 每读一位就把累计值乘十再加上这一位。数字结束后继续读到行尾，最后乘回符号。每轮最多读五百一十一个字节。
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
            // 每写入一个字节就推进指针并减少剩余容量，始终给结束零留一格。写满后继续读完当前行。
            // 遇到回车再读一次。如果下一字节不是换行，就留给下次输入。结尾还剩两格时才同时写入换行和结束零。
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
            // 先把字符的低八位写进缓冲区，再让系统调用向标准输出写一个字节。这样原来的字节编码可以完整保留。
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
            // 保留字符串首地址，用另一个指针走到结束零。两个地址相减就是实际输出的字节数，刚好不包括末尾的零。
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
