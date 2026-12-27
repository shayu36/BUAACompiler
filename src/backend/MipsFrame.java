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
     * 从栈顶开始，依次给传出参数、局部对象、中间结果和需要备份的寄存器留位置。
     * 这里算出的帧长决定入口和出口各移动多少字节，真正调整栈顶的指令由函数入口和出口生成。
     */
    MipsFrame(IrFunction function, RegisterAllocator allocator) {
        // 同一个函数的各次调用可以轮流使用同一块传参空间。找出实参最多的一次，就知道要留多少个字。
        int outgoingWords = 0;
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof CallInstr call &&
                    MipsRuntime.Builtin.forFunction(call.GetTargetFunction().GetIrName()) == null) {
                    outgoingWords = Math.max(outgoingWords, call.GetParamList().size());
                }
            }
        }
        // 前四个参数虽然通过寄存器传递，仍要给被调用函数留下把它们写回栈的地方。
        // 因此至少留四个字。下面的偏移始终指向下一个还没分配的位置。
        int offset = (allocator == null ? outgoingWords : Math.max(4, outgoingWords)) * WORD_BYTES;
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof AllocateInstr allocation) {
                    // 先记对象起点，再把它占用的空间补齐到整字。数组按全部元素的总大小一次分配，下一个对象从数组末尾之后开始。
                    offsets.put(allocation, offset);
                    offset += align(Math.max(1, sizeOf(allocation.GetTargetType())), WORD_BYTES);
                }
            }
        }
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 先看这条指令是否产生结果。固定地址能随时重算，已经分到寄存器的值也有了去处。
                // 剩下的结果各占一个字，保存时写到这里，后面再用同一偏移取回。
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
                savedOffsets.put(register, offset);
                offset += WORD_BYTES;
            }
        }
        // 当前位置留给返回地址。加上它占的一个字，再把总长补齐到八字节的整数倍。
        returnAddress = offset;
        size = align(offset + WORD_BYTES, 8);
        // 建栈只移动了栈顶，调用者放好的参数留在原处。旧栈顶等于新栈顶加本帧长度。
        // 因此形参槽相对新栈顶的偏移是帧长加参数序号乘四。这些槽属于调用者，算偏移时不再扩大本帧。
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            offsets.put(function.GetParameterList().get(i), size + i * WORD_BYTES);
        }
    }

    /** 用中间值本身查偏移表。局部对象查到的是起点，中间结果查到的是保存槽，传入形参查到的是上一帧的参数槽。 */
    int offsetOf(IrValue value) {
        Integer offset = offsets.get(value);
        if (offset == null) {
            throw new IllegalStateException("Missing stack slot for " + value.GetIrName());
        }
        return offset;
    }

    /**
     * 判断这个指针能否写成固定起点加字节偏移。能这样表示，取地址或读写时就可以直接用这个位置。
     * 整个结果为空表示还得在运行时算地址。只有标签为空则表示已经知道它离栈顶有多远。
     */
    Address constantAddress(IrValue value) {
        // 局部对象分配空间时已记下起点。即使运行时栈顶还未知，相对栈顶的偏移已经确定了。
        if (value instanceof AllocateInstr) {
            return new Address(null, offsetOf(value));
        }
        if (value instanceof IrGlobalValue || value instanceof IrConstantString) {
            return new Address(value.GetMipsLabel(), 0);
        }
        // 先沿指针往回找根对象。每一层下标都已知时，再逐层把这一层的字节位移加到基址上。
        if (value instanceof GepInstr gep) {
            IrValue pointer = gep.GetUseValueList().get(0);
            IrValue index = gep.GetUseValueList().get(1);
            if (index instanceof IrConstantInt || index instanceof IrConstantChar) {
                Address base = constantAddress(pointer);
                if (base != null) {
                    int signedIndex = integerConstant(index);
                    // 八位下标的最高位是符号位。先按有符号字节还原正负，再乘元素大小。
                    if (index.GetIrType().IsInt8Type()) {
                        signedIndex = (byte) signedIndex;
                    }
                    // 这里只跨过下标指定的元素个数，所以乘的是单个元素的宽度。
                    int displacement = signedIndex * sizeOf(GepInstr.GetTargetType(pointer));
                    return new Address(base.label(), base.offset() + displacement);
                }
            }
        }
        return null;
    }

    /** 给数组留空间时，先递归算出单个元素占几字节，再乘元素个数。字符和布尔量占一字节，整数和指针占四字节。 */
    static int sizeOf(IrType type) {
        if (type instanceof IrArrayType array) {
            return array.GetArraySize() * sizeOf(array.GetElementType());
        }
        return type.IsInt1Type() || type.IsInt8Type() ? 1 : WORD_BYTES;
    }

    /** 整数直接取常量值，字符只取低八位。按有符号数参与运算时再根据原来的位宽扩展符号。 */
    static int integerConstant(IrValue value) {
        if (value instanceof IrConstantInt number) {
            return number.GetValue();
        }
        if (value instanceof IrConstantChar character) {
            return character.GetValue() & 0xff;
        }
        throw new IllegalArgumentException("Expected an integer constant: " + value);
    }

    /** 对齐到二的幂时，先加上对齐单位减一，再清掉低位。原本对齐的位置不动，其余位置进到下一个边界。 */
    private static int align(int size, int alignment) {
        return (size + alignment - 1) & -alignment;
    }
}
