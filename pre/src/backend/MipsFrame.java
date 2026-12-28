package backend;

import midend.llvm.constant.IrConstantChar;
import midend.llvm.constant.IrConstantInt;
import midend.llvm.constant.IrConstantString;
import midend.llvm.instr.AllocateInstr;
import midend.llvm.instr.CallInstr;
import midend.llvm.instr.GepInstr;
import midend.llvm.instr.Instr;
import midend.llvm.type.IrArrayType;
import midend.llvm.type.IrType;
import midend.llvm.value.IrBasicBlock;
import midend.llvm.value.IrFunction;
import midend.llvm.value.IrGlobalValue;
import midend.llvm.value.IrValue;

import java.util.HashMap;
import java.util.Map;
import optimize.RegisterAllocator;

/**
 * 先算出一个函数要占多少栈空间，以及每个对象离新栈顶有多远。
 * 同一函数每次调用都会得到自己的栈帧。栈顶会变，按这张表找到的仍是本次调用的对象。
 */
final class MipsFrame {
    static final int WORD_BYTES = 4;

    /** 标签为空时从当前栈顶算偏移，有标签时从标签所在的地址算偏移。偏移的单位都是字节。 */
    record Address(String label, int offset) {
    }

    private final Map<IrValue, Integer> offsets = new HashMap<>();
    final int size;
    final int returnAddress;
    final Map<String, Integer> savedOffsets = new java.util.LinkedHashMap<>();

    /**
     * 为传入函数确定一次调用所需的全部栈空间。
     * 第二个参数给出寄存器分配结果，决定哪些中间值要落栈、哪些保存寄存器需要备份。
     * 栈从高地址向低地址增长。建帧后由当前栈顶向高地址依次安排传出参数区、局部对象、溢出值、保存寄存器的旧值和返回地址。
     * 同一函数的各个调用点可以复用传出区，按普通调用中最大的实参数量预留即可，同时保留前四个参数的位置。
     * 按八字节对齐得到帧长。形参序号从零开始，相对新栈顶的偏移等于本帧长度加上序号乘四。
     * 前四项预留的空间也能接收需要暂存的寄存器形参。返回地址即使最终不必写入，预留位置仍计入帧长。
     * 每层递归沿用相同的相对布局，却有不同的栈顶，因此各层的局部对象、溢出值和返回地址互不覆盖。
     */
    MipsFrame(IrFunction function, RegisterAllocator allocator) {
        // 同一个函数的各次调用可以轮流使用同一块传参空间。找出实参最多的一次，就知道要留多少个字。
        int outgoingWords = 0;
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 只统计按普通传参约定发出的调用。内置操作直接使用指定的参数寄存器，不占这里的传出区。
                if (instr instanceof CallInstr call &&
                    MipsRuntime.Builtin.forFunction(call.GetTargetFunction().GetIrName()) == null) {
                    outgoingWords = Math.max(outgoingWords, call.GetParamList().size());
                }
            }
        }
        // 参数每个占一个字。前四个即使从寄存器传入，被调函数也可能需要先把它们存回栈里，所以至少留四个字。
        // 把项数乘字长换成字节数，得到传出区结束位置。后面的局部对象从这里开始，不会被下一次传参覆盖。
        int offset = (allocator == null ? outgoingWords : Math.max(4, outgoingWords)) * WORD_BYTES;
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 先把真正占用内存的对象安排好。后面判断某条取址指令能不能直接算出偏移时，要查这里登记的起点。
                if (instr instanceof AllocateInstr allocation) {
                    // 先记对象起点，再把它占用的空间补齐到整字。数组按全部元素的总大小一次分配，下一个对象从数组末尾之后开始。
                    offsets.put(allocation, offset);
                    offset += align(Math.max(1, sizeOf(allocation.GetTargetType())), WORD_BYTES);
                }
            }
        }
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 同时满足三条才给结果留位置。指令确实产出值、地址不能随时重算、分配表里也没有寄存器接收它。
                // 写回和重载都按整字进行，所以即使中间结果只有一个字节，偏移也向后推进四个字节。
                if (instr.DefValue() && constantAddress(instr) == null &&
                    (allocator == null || !allocator.registers.containsKey(instr))) {
                    offsets.put(instr, offset);
                    offset += WORD_BYTES;
                }
            }
        }
        if (allocator != null) {
            // 只给本函数实际使用的保存寄存器留备份位置。入口存下调用者的旧值，出口再从同一位置取回。
            for (String register : allocator.savedRegisters) {
                // 备份的是进入本函数时寄存器里的旧内容。一个寄存器即使先后装过许多中间值，也只需一处备份。
                savedOffsets.put(register, offset);
                offset += WORD_BYTES;
            }
        }
        // 返回地址单独占一个字。先把它的起点记下来，再把它和帧尾补齐的空间一起算入总长度。
        returnAddress = offset;
        size = align(offset + WORD_BYTES, 8);
        // 从本层栈顶先跨过整个栈帧，就回到上一层的传出区起点。再按原序号逐字向上找，前四个参数也计入序号。
        // 这些槽都由调用者预留，记录它们的位置不会再扩大本层栈帧。
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            offsets.put(function.GetParameterList().get(i), size + i * WORD_BYTES);
        }
    }

    /**
     * 把一个中间值映射到它在当前调用中使用的栈位置，返回相对当前栈顶的字节偏移。
     * 局部对象查到对象起点，溢出的中间值查到保存槽，传入形参查到上一帧预留的参数位置。
     * 偏移在建立布局时统一确定。写入和读回用同一个值查询，形参也无需在读取时再次补加帧长。
     */
    int offsetOf(IrValue value) {
        Integer offset = offsets.get(value);
        // 零偏移可以是合法位置。只有表里根本没有这一项才说明取数方式和栈帧安排对不上。
        if (offset == null) {
            throw new IllegalStateException("Missing stack slot for " + value.GetIrName());
        }
        return offset;
    }

    /**
     * 判断传入的指针能否在编译期间表示成固定起点加字节偏移，便于后端直接寻址，省去一份指针结果。
     * 局部对象以本帧栈顶为起点，全局对象和字符串以标签为起点。
     * 沿连续的常量下标回溯，每一层按自己的元素宽度累计位移。
     * 返回的地址中标签为空表示从栈顶计算，整个返回值为空才表示无法静态确定。
     * 数组形参的起点由调用者传入，即使下标固定，也必须先从实际参数取得基址。
     */
    Address constantAddress(IrValue value) {
        // 局部对象分配空间时已记下起点。即使运行时栈顶还未知，相对栈顶的偏移已经确定了。
        if (value instanceof AllocateInstr) {
            return new Address(null, offsetOf(value));
        }
        // 全局对象和常量串都有独立标签。指针正指向对象的第一个字节，所以对象内部的偏移从零开始。
        if (value instanceof IrGlobalValue || value instanceof IrConstantString) {
            return new Address(value.GetMipsLabel(), 0);
        }
        // 先沿指针往回找根对象。每一层下标都已知时，再逐层把这一层的字节位移加到基址上。
        if (value instanceof GepInstr gep) {
            IrValue pointer = gep.GetUseValueList().get(0);
            IrValue index = gep.GetUseValueList().get(1);
            if (index instanceof IrConstantInt || index instanceof IrConstantChar) {
                // 先递归算出前一层指针的位置，再追加本层位移。只要前面有一层下标未知，就没有完整的固定偏移。
                Address base = constantAddress(pointer);
                if (base != null) {
                    int signedIndex = integerConstant(index);
                    // 八位下标的最高位是符号位。先按有符号字节还原正负，再乘元素大小。
                    if (index.GetIrType().IsInt8Type()) {
                        signedIndex = (byte) signedIndex;
                    }
                    // 这里只跨过下标指定的元素个数，所以乘的是单个元素的宽度。
                    int displacement = signedIndex * sizeOf(GepInstr.GetTargetType(pointer));
                    // 保留最初的标签，把每层位移累加到同一个字节偏移里，后续访存直接用合并后的地址。
                    return new Address(base.label(), base.offset() + displacement);
                }
            }
        }
        return null;
    }

    /**
     * 计算传入类型在内存中占用的字节数，供局部对象分配、全局布局和数组下标换算共同使用。
     * 字符与布尔值占一个字节，整数与指针占一个字。数组按元素数乘元素宽度计算，嵌套数组的一步可能跨过完整一行。
     * 对象末尾为下一个对象对齐而补的空隙不属于元素，计算下标时不能把这部分算入步长。
     */
    static int sizeOf(IrType type) {
        if (type instanceof IrArrayType array) {
            return array.GetArraySize() * sizeOf(array.GetElementType());
        }
        return type.IsInt1Type() || type.IsInt8Type() ? 1 : WORD_BYTES;
    }

    /**
     * 从整数或字符常量取得可以写进数据段或装入寄存器的位模式。字符只保留低八位，避免把高位带入后续运算。
     * 同一个字节既可能代表字符，也可能作为有符号下标。这里保留字节本身，取址或运算时再根据具体用途解释正负。
     */
    static int integerConstant(IrValue value) {
        if (value instanceof IrConstantInt number) {
            return number.GetValue();
        }
        if (value instanceof IrConstantChar character) {
            return character.GetValue() & 0xff;
        }
        throw new IllegalArgumentException("Expected an integer constant: " + value);
    }

    /**
     * 找出不小于当前大小的最近对齐位置，两个参数分别给出已用字节数和对齐边界。
     * 局部对象需要按字安排，整个栈帧还要按八字节对齐。只向上补齐可以避免后面的存储区覆盖前一个对象。
     * 边界为二的幂时，先加边界减一再清除低位即可完成向上取整，已经对齐的大小保持原值。
     */
    private static int align(int size, int alignment) {
        return (size + alignment - 1) & -alignment;
    }
}
