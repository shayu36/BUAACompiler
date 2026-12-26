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
 * 计算每个函数的栈帧布局。从新栈顶向高地址依次安排传出参数区、局部对象、溢出值、保存寄存器、
 * 返回地址和对齐填充。
 * 保存的是相对位置。每次进入函数都会建立新的栈顶，同一份布局便可描述不同调用各自的存储空间。
 */
final class MipsFrame {
    static final int WORD_BYTES = 4;

    /** 用标签和字节偏移表示可提前算出的地址。标签为空时以当前栈顶为基准，否则以标签指向的数据为基准。 */
    record Address(String label, int offset) {
    }

    private final Map<IrValue, Integer> offsets = new HashMap<>();
    final int size;
    final int returnAddress;
    final Map<String, Integer> savedOffsets = new java.util.LinkedHashMap<>();

    /**
     * 扫描函数内各普通调用，按最大的实参数量留出共享传出区。在此基础上依次累计局部对象、
     * 未分配寄存器的中间结果、保存寄存器和返回地址所需的空间。
     * 将总长度向上对齐后，才能把调用者传参区的地址换算为相对本函数栈顶的形参偏移。
     * 整个过程只计算布局，实际移动栈顶的指令在生成函数入口时输出。
     */
    MipsFrame(IrFunction function, RegisterAllocator allocator) {
        int outgoingWords = 0;
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof CallInstr call &&
                    MipsRuntime.Builtin.forFunction(call.GetTargetFunction().GetIrName()) == null) {
                    outgoingWords = Math.max(outgoingWords, call.GetParamList().size());
                }
            }
        }
        // 传出区按本函数各普通调用中的最大参数个数预留。优化模式至少留四个字，
        // 供被调函数在需要时存回寄存器参数。
        int offset = (allocator == null ? outgoingWords : Math.max(4, outgoingWords)) * WORD_BYTES;
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof AllocateInstr allocation) {
                    // 数组按全部元素的总字节数分配。每个对象占用的空间向上补齐到整字，下一项就能从整字边界开始。
                    offsets.put(allocation, offset);
                    offset += align(Math.max(1, sizeOf(allocation.GetTargetType())), WORD_BYTES);
                }
            }
        }
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 能从固定基址重算的地址无需存副本。其他没有分到寄存器的计算结果各占一个字，
                // 作为溢出后的存放位置。
                if (instr.DefValue() && constantAddress(instr) == null &&
                    (allocator == null || !allocator.registers.containsKey(instr))) {
                    offsets.put(instr, offset);
                    offset += WORD_BYTES;
                }
            }
        }
        if (allocator != null) {
            // 分配器只列出本函数实际使用的保存寄存器。入口按这张表写栈，出口按同一张表读回。
            for (String register : allocator.savedRegisters) {
                savedOffsets.put(register, offset);
                offset += WORD_BYTES;
            }
        }
        // 返回地址单独占一个字，再把帧长补齐到八字节边界。补齐部分也计入栈顶的移动距离。
        returnAddress = offset;
        size = align(offset + WORD_BYTES, 8);
        // 进入函数后，新栈顶等于调用时的栈顶减去帧长。形参仍在原来的内存位置，
        // 因此相对新栈顶的偏移等于帧长加参数序号乘字长。
        for (int i = 0; i < function.GetParameterList().size(); i++) {
            offsets.put(function.GetParameterList().get(i), size + i * WORD_BYTES);
        }
    }

    /**
     * 用中间代码中的值查栈偏移表。局部对象查到的是对象起点，溢出值查到的是保存位置，
     * 形参查到的是上一帧的传参槽。
     */
    int offsetOf(IrValue value) {
        Integer offset = offsets.get(value);
        if (offset == null) {
            throw new IllegalStateException("Missing stack slot for " + value.GetIrName());
        }
        return offset;
    }

    /**
     * 从指针沿常量下标递归追溯，先确定根对象，再逐层累加下标乘当前元素宽度。局部对象以栈顶为基准，
     * 全局对象和字符串以标签为基准。
     * 有一层依赖运行时的指针或下标，就不能把完整地址归结为固定的基址和偏移。
     */
    Address constantAddress(IrValue value) {
        if (value instanceof AllocateInstr) {
            return new Address(null, offsetOf(value));
        }
        if (value instanceof IrGlobalValue || value instanceof IrConstantString) {
            return new Address(value.GetMipsLabel(), 0);
        }
        if (value instanceof GepInstr gep) {
            IrValue pointer = gep.GetUseValueList().get(0);
            IrValue index = gep.GetUseValueList().get(1);
            if (index instanceof IrConstantInt || index instanceof IrConstantChar) {
                Address base = constantAddress(pointer);
                if (base != null) {
                    int signedIndex = integerConstant(index);
                    if (index.GetIrType().IsInt8Type()) {
                        signedIndex = (byte) signedIndex;
                    }
                    int displacement = signedIndex * sizeOf(GepInstr.GetTargetType(pointer));
                    return new Address(base.label(), base.offset() + displacement);
                }
            }
        }
        return null;
    }

    /**
     * 递归计算对象需要的字节数。数组长度乘元素大小，字符和布尔量各占一个字节，
     * 整型和指针各占四个字节。
     */
    static int sizeOf(IrType type) {
        if (type instanceof IrArrayType array) {
            return array.GetArraySize() * sizeOf(array.GetElementType());
        }
        return type.IsInt1Type() || type.IsInt8Type() ? 1 : WORD_BYTES;
    }

    /**
     * 整型常量直接取值，字符常量用 255 作掩码保留低八位。
     * 需要把它解释成有符号下标时再单独扩展符号。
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
     * 对齐单位是二的幂。先加上对齐单位减一，再用负的对齐单位作掩码清掉低位，
     * 使原本对齐的长度保持不变，其余长度向上补齐。
     */
    private static int align(int size, int alignment) {
        return (size + alignment - 1) & -alignment;
    }
}
