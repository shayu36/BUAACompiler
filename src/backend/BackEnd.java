package backend;

import midend.llvm.IrModule;
import midend.llvm.constant.IrConstant;
import midend.llvm.constant.IrConstantArray;
import midend.llvm.constant.IrConstantChar;
import midend.llvm.constant.IrConstantInt;
import midend.llvm.constant.IrConstantString;
import midend.llvm.instr.AluInstr;
import midend.llvm.instr.BranchInstr;
import midend.llvm.instr.CallInstr;
import midend.llvm.instr.CompareInstr;
import midend.llvm.instr.GepInstr;
import midend.llvm.instr.Instr;
import midend.llvm.instr.JumpInstr;
import midend.llvm.instr.LoadInstr;
import midend.llvm.instr.ReturnInstr;
import midend.llvm.instr.StoreInstr;
import midend.llvm.instr.io.GetCharInstr;
import midend.llvm.instr.io.GetIntInstr;
import midend.llvm.instr.io.GetStringInstr;
import midend.llvm.instr.io.PrintCharInstr;
import midend.llvm.instr.io.PrintIntInstr;
import midend.llvm.instr.io.PrintStrInstr;
import midend.llvm.type.IrArrayType;
import midend.llvm.type.IrPointerType;
import midend.llvm.type.IrType;
import midend.llvm.value.IrBasicBlock;
import midend.llvm.value.IrFunction;
import midend.llvm.value.IrGlobalValue;
import midend.llvm.value.IrValue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import optimize.RegisterAllocator;
import optimize.IrSupport;
import optimize.FunctionEffects;

import static backend.MipsFrame.WORD_BYTES;
import static backend.MipsFrame.integerConstant;
import static backend.MipsFrame.sizeOf;
import static backend.MipsRuntime.Builtin;

/**
 * 数据段先排好全局变量和字符串，翻译函数时就能查到它们的位置。
 * 每个函数先安排寄存器和栈帧，再逐块生成汇编。整段代码生成完，才能看出哪些跳转可以缩短。
 */
public final class BackEnd {
    private final MipsModule mips = new MipsModule();
    private final MipsRuntime runtime = new MipsRuntime();
    private MipsFrame frame;
    private String returnLabel;
    private int nextBranchId;
    private boolean optimized;
    private RegisterAllocator allocator;
    private IrBasicBlock nextBlock;
    private FunctionEffects effects;
    private final java.util.Set<CompareInstr> branchComparisons = new java.util.HashSet<>();
    /** 地址分两步算。基准寄存器先加动态下标产生的位移，固定偏移等到读写时再加。 */
    private record IndexedBase(String register, int displacement) { }
    private final java.util.Map<IrValue, IndexedBase> indexedBases = new java.util.HashMap<>();
    private final java.util.Map<String, Long> dataOffsets = new java.util.HashMap<>();
    private long dataSize;
    private boolean usesGlobalBase;

    /** 每次翻译都从空的偏移表和新的输出缓冲区开始，跳转标签也从头编号。 */
    public static String GenerateMips(IrModule irModule) {
        return new BackEnd().lowerModule(irModule);
    }

    /** 为这次翻译单独建立生成器。各个函数共用数据段和代码段，全部翻译完再拼成一份汇编。 */
    public static String GenerateMips(IrModule irModule, boolean optimized) {
        BackEnd backend = new BackEnd();
        backend.optimized = optimized;
        return backend.lowerModule(irModule);
    }

    /**
     * 先安排全局数据，再生成程序入口和各个函数。
     * 函数体决定了哪些辅助函数会被调用，也决定了启动时要不要准备全局基址。
     */
    private String lowerModule(IrModule irModule) {
        // 先分析各函数会不会改变外部状态。后面判断递归调用能否复用旧结果时要用到这个信息。
        effects = optimized ? new FunctionEffects(irModule) : null;
        // 全局数据从四字节边界开始排。下面记下的每个对象的偏移，都从这个起点算起。
        if (optimized) mips.data.append(".align 2\n__sysy_global_base:\n");
        for (IrGlobalValue global : irModule.GetGlobalValues()) {
            emitGlobal(global);
        }
        // 字符串按名字排好再输出，这样同一批字符串每次都排在相同的相对位置。
        irModule.GetStringConstants().stream()
            .sorted(Comparator.comparing(IrValue::GetIrName))
            .forEach(constant -> {
                emitString(constant);
            });

        mips.text.append(".globl main\n");
        mips.label("main");
        // 先记下入口标签后面的文本位置。等函数都翻译完，才知道这里是否需要补一条装入全局基址的指令。
        int globalBaseInitialization = mips.text.length();
        // 启动入口先调用用户主函数。主函数返回后，执行编号为十的系统调用，结束整个程序。
        mips.transfer("jal", functionLabel(irModule.GetMainFunction()));
        mips.immediate("$v0", 10);
        mips.instruction("syscall");
        for (IrFunction function : irModule.GetFunctions()) {
            emitFunction(function);
        }
        // 调用点已经记录了要用的输入输出功能。同一种辅助函数即使被调用多次，也只在这里生成一份。
        runtime.emit(mips);
        // 只要有一处用到了全局基址，就把初始化插在调用主函数之前，保证第一次访存时基址已经就绪。
        if (usesGlobalBase) mips.text.insert(globalBaseInitialization, "    la $gp, __sysy_global_base\n");

        // 先找出相邻指令中重复的读写和搬运，再看条件跳转能否直接到达目标块。
        if (optimized && !System.getProperty("compiler.peephole", "on").equalsIgnoreCase("off")) {
            LocalPeephole.run(mips.text);
        }
        if (optimized) BranchSimplify.run(mips.text);
        // 分支化简要靠跳转后面的空操作识别指令组合。模拟器不执行延迟槽时，等化简结束再统一去掉空操作。
        if (optimized && !Boolean.getBoolean("compiler.mips.delaySlots")) {
            String compact = mips.text.toString().lines()
                .filter(line -> !line.trim().equals("nop"))
                .collect(java.util.stream.Collectors.joining("\n", "", "\n"));

            mips.text.setLength(0);
            mips.text.append(compact);
        }

        return mips.toString();
    }

    /** 标量只写一个初值。数组先找出需要逐项写出的那一段，末尾连续的零统一预留空间。 */
    private void emitGlobal(IrGlobalValue global) {
        IrConstant initializer = global.GetInitializer();
        if (initializer instanceof IrConstantArray array) {
            IrType elementType = ((IrArrayType) array.GetIrType()).GetElementType();
            List<IrConstant> values = array.GetValues();
            int count = Math.min(values.size(), array.GetArraySize());
            // 从末尾往前遇到非零值就停。中间的零仍占原来的下标位置，不能一起删掉。
            while (count > 0 && integerConstant(values.get(count - 1)) == 0) {
                count--;
            }
            List<Integer> data = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                data.add(integerConstant(values.get(i)));
            }
            // 用声明长度减去已写出的项数，尾部省略的零和没有显式初始化的位置都算在里面。
            emitData(global.GetMipsLabel(), sizeOf(elementType), data, array.GetArraySize() - count);
        } else {
            emitData(global.GetMipsLabel(), sizeOf(initializer.GetIrType()),
                List.of(integerConstant(initializer)), 0);
        }
    }

    /** 把字符串拆成字节。换行转义占两个源码字符，写进数据段时只占一个字节。 */
    private void emitString(IrConstantString constant) {
        String raw = constant.GetStringValue();
        List<Integer> bytes = new ArrayList<>();
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == '\\' && i + 1 < raw.length() && raw.charAt(i + 1) == 'n') {
                bytes.add((int) '\n');
                // 后一个字符已经和反斜杠一起表示换行，下一轮从它后面继续读。
                i++;
            } else {
                bytes.add(ch & 0xff);
            }
        }
        // 末尾再写一个零，输出字符串时读到这个标记就停止。
        bytes.add(0);
        emitData(constant.GetMipsLabel(), 1, bytes, 0);
    }

    /**
     * 一边写数据段，一边按对象实际占用的字节数推进地址。
     * 后面按标签查到这个位置，就能算出对象相对全局基址的偏移。
     */
    private void emitData(String label, int width, List<Integer> values, int zeroCount) {
        if (width == WORD_BYTES) {
            mips.data.append(".align 2\n");
            // 前一个对象可能只占几个字节。加三再清掉低两位，就和汇编器一样把起点向上对齐到四字节边界。
            dataSize = (dataSize + 3) & ~3L;
        }
        // 先记住当前对象的起点，再把初值和预留空间占用的字节数都加上，得到下一个可用位置。
        dataOffsets.put(label, dataSize);
        dataSize += ((long) values.size() + zeroCount) * width;
        mips.data.append(label).append(":\n");
        String directive = width == 1 ? "    .byte " : "    .word ";
        for (int i = 0; i < values.size(); i++) {
            int value = values.get(i);
            // 字节按有符号十进制数写出，最高位为一时文本里会出现负数，存入内存的八个位保持原样。
            mips.data.append(i % 16 == 0 ? directive : ", ").append(width == 1 ? (byte) value : value);
            if (i % 16 == 15 || i + 1 == values.size()) {
                mips.data.append('\n');
            }
        }
        if (zeroCount > 0 || values.isEmpty()) {
            mips.data.append("    .space ").append(zeroCount * width).append('\n');
        }
    }

    /**
     * 先确定一个函数需要哪些寄存器和多少栈空间，入口据此保存现场并接收参数。
     * 接着按基本块顺序翻译指令。各返回点准备好返回值后，共用一份恢复现场和返回的代码。
     */
    private void emitFunction(IrFunction function) {
        // 这个集合只记录当前函数里能并入条件跳转的比较，开始新函数时清空。
        branchComparisons.clear();
        if (optimized) {
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                List<Instr> instructions = block.GetInstrList();
                if (instructions.size() < 2) continue;
                // 先看块末尾的分支用的是哪次比较，再确认它就是上一条指令，且结果只在这里用一次。
                // 满足条件就记下这条比较。翻译到分支时直接取原操作数，省去单独保存和读取条件值的过程。
                if (instructions.get(instructions.size() - 1) instanceof BranchInstr branch &&
                    branch.GetCond() instanceof CompareInstr compare &&
                    instructions.get(instructions.size() - 2) == compare &&
                    compare.GetUseList().size() == 1 &&
                    canFuseComparison(compare)) {
                    branchComparisons.add(compare);
                }
            }
        }
        // 先确定每个值能用哪个寄存器，才知道哪些中间结果需要栈槽、哪些保存寄存器需要备份。
        allocator = optimized ? new RegisterAllocator(function, branchComparisons) : null;
        frame = new MipsFrame(function, allocator);
        // 局部数组的栈偏移已经确定，现在可以判断哪部分地址计算能留给最后的读写指令。
        indexedBases.clear();
        if (optimized) planIndexedAccesses(function);
        String label = functionLabel(function);
        returnLabel = "__sysy_return_" + label;
        // 记下进入本函数前已经发出多少次带链接的跳转。函数体生成完后看计数增加了多少，就知道返回地址会不会被覆盖。
        int callsBefore = mips.callCount;
        mips.label(label);
        RecursiveMemoization memo = optimized ? RecursiveMemoization.create(function, effects) : null;
        // 先查本组参数有没有算过。命中时栈顶还没有移动，可以带着缓存里的结果直接返回。
        if (memo != null) memo.emitLookup(mips);
        // 栈顶向低地址移动一个帧长，腾出本次调用的空间。原来传进来的栈参数仍在旧栈顶附近。
        mips.addOffset("$sp", "$sp", -frame.size);
        // 暂时把返回地址写进本帧，并记下这段汇编的起止位置。确认函数没有改写返回地址后就能删掉它。
        int returnSaveStart = mips.text.length();
        mips.memory("sw", "$ra", "$sp", frame.returnAddress);
        int returnSaveEnd = mips.text.length();
        // 嵌套调用会改写参数寄存器。先保留这次调用的原始参数，返回时才能把结果填回正确的缓存项。
        if (memo != null) memo.saveArguments(mips, frame);
        // 接收参数可能会用到保存寄存器，所以先备份调用者留在里面的旧值。每层递归都把备份放在自己的栈帧里。
        for (var saved : frame.savedOffsets.entrySet()) mips.memory("sw", saved.getKey(), "$sp", saved.getValue());
        // 形参从哪里传进来，由参数序号决定。接下来放在哪里，要看它分到了哪个寄存器。
        if (optimized) {
            for (int i = 0; i < function.GetParameterList().size(); i++) {
                IrValue parameter = function.GetParameterList().get(i);
                String register = allocator.registers.get(parameter);
                // 前四个参数从参数寄存器传入。已经在目标寄存器里的值直接沿用，没分到寄存器的值写进预留槽。
                // 其余参数本来就在栈上，只有分到寄存器才提前加载，否则等真正用到它时再读。
                if (i < 4) {
                    if (register != null) {
                        if (!register.equals("$a" + i)) mips.instruction("move", register, "$a" + i);
                    }
                    else mips.memory("sw", "$a" + i, "$sp", frame.offsetOf(parameter));
                } else if (register != null) mips.memory("lw", register, "$sp", frame.offsetOf(parameter));
            }
        }
        // 调整块的排列，让符合条件的循环尾能顺序走到下一次判断。每条边原本要去的目标仍然不变。
        List<IrBasicBlock> blocks = optimized ? BlockLayout.order(function) : function.GetBasicBlocks();

        for (int blockIndex = 0; blockIndex < blocks.size(); blockIndex++) {
            IrBasicBlock block = blocks.get(blockIndex);
            // 记住汇编里紧接着的块。跳转目标正好是它时，顺序往下执行就能到达。
            nextBlock = blockIndex + 1 < blocks.size() ? blocks.get(blockIndex + 1) : null;
            mips.label(block.GetIrName());
            for (Instr instr : block.GetInstrList()) {
                emitInstruction(instr);
            }
        }
        // 每个返回点先把结果放进返回值寄存器，再到这里恢复现场。即使有多个返回点，恢复代码也只写一份。
        mips.label(returnLabel);
        if (memo != null) memo.emitStore(mips, frame);
        // 再调用其他函数会覆盖返回地址，直接执行系统调用则不会。检查本函数实际发出的带链接跳转就能区分这两种情况。
        boolean preserveReturn = !optimized || mips.callCount != callsBefore ||
            System.getProperty("compiler.leafReturn", "on").equalsIgnoreCase("off");
        // 返回地址一直没变时，删掉入口的保存指令，出口也省去恢复。帧长保持不变，已经算好的形参偏移仍然有效。
        if (!preserveReturn) mips.text.delete(returnSaveStart, returnSaveEnd);
        // 先按入口记录的位置取回旧值，最后才把栈顶加回去。提前移动栈顶会让这些偏移指向别处。
        for (var saved : frame.savedOffsets.entrySet()) mips.memory("lw", saved.getKey(), "$sp", saved.getValue());
        if (preserveReturn) mips.memory("lw", "$ra", "$sp", frame.returnAddress);
        mips.addOffset("$sp", "$sp", frame.size);
        mips.transfer("jr", "$ra");
    }

    /** 启动入口负责调用主函数并结束程序。给用户主函数另取标签，调用时就能跳到真正的函数体。 */
    private static String functionLabel(IrFunction function) {
        return function.IsMainFunction() ? "__sysy_main" : function.GetMipsLabel();
    }

    /**
     * 取出这条指令使用的操作数，再按指令类型决定要生成哪些汇编。
     * 地址已经能直接表示，或者目标块就在后面时，一条中间指令也可能不产生任何汇编。
     */
    private void emitInstruction(Instr instr) {
        List<IrValue> operands = instr.GetUseValueList();
        switch (instr.GetInstrType()) {
            // 局部对象的位置已经计入栈帧，执行到声明处就不用再移动栈顶。
            case ALLOCATE -> { }
            case LOAD -> {
                // 先选一个寄存器接收读取结果。有分配好的寄存器就直接使用它，否则暂存在临时寄存器里。
                String result = resultRegister(instr);
                // 第一个操作数给出地址，结果类型决定读多少字节。读一个字节时高位补零，读整型时取四个字节。
                // 如果这个局部变量的内容已经保存在寄存器里，直接在寄存器之间传值就够了。
                accessMemory(sizeOf(instr.GetIrType()) == 1 ? "lbu" : "lw", result, operands.get(0));
                // 读出的值也是这条指令的中间结果。窄类型先保留目标位数，已经在目标寄存器里就省去搬运，没分到寄存器才写栈。
                saveResult(instr, result);
            }
            case STORE -> {
                // 第二个操作数是要写到的地址，第一个操作数才是准备写入的值。
                IrValue pointer = operands.get(1);
                // 从指针所指的对象判断写入宽度。源寄存器有三十二位，写入字符时只存低八位。
                IrType type = ((IrPointerType) pointer.GetIrType()).getTargetType();
                String value = operandRegister(operands.get(0), "$t0", false);
                // 写完就完成了这次赋值，没有另外产生一个需要保存的计算结果。
                accessMemory(sizeOf(type) == 1 ? "sb" : "sw", value, pointer);
            }
            case ALU -> emitArithmetic((AluInstr) instr);
            // 标记过的比较留给紧接着的分支一起处理。其余比较要算出零或一，供后面的指令读取。
            case CMP -> { if (!branchComparisons.contains(instr)) emitCompare((CompareInstr) instr); }
            case EXTEND, TRUNC -> {
                // 先把原值放进结果寄存器。零扩展可以沿用原来补零的高位，截断则在保存时按目标位宽保留低位。
                String result = resultRegister(instr);
                loadValue(operands.get(0), result);
                saveResult(instr, result);
            }
            case GEP -> emitAddress((GepInstr) instr);
            case JUMP -> {
                IrBasicBlock target = ((JumpInstr) instr).GetTargetBlock();
                // 目标块就排在下一段时，顺序执行和跳过去会到达同一个位置，可以省掉这条跳转。
                if (!optimized || target != nextBlock) mips.transfer("j", target.GetIrName());
            }
            case BRANCH -> emitBranch((BranchInstr) instr);
            case CALL -> emitCall((CallInstr) instr);
            case RETURN -> {
                IrValue value = ((ReturnInstr) instr).GetReturnValue();
                // 有返回值时先放到调用者约定读取的寄存器，恢复现场的工作交给统一出口。
                if (value != null) {
                    loadValue(value, "$v0");
                }
                // 后面还有别的基本块就要跳过它们。最后一个块紧挨统一出口，直接往下执行即可。
                if (!optimized || nextBlock != null) mips.transfer("j", returnLabel);
            }
            // 输入输出在中间代码里也写成调用。这里按指令对象的种类区分具体功能。
            case IO -> emitBuiltin(instr, builtinForInstruction(instr), operands);
        }
    }

    /** 先看常量能否直接参与运算。需要两个寄存器时，取出左右操作数，选好结果位置，再生成运算并保存结果。 */
    private void emitArithmetic(AluInstr instr) {
        String op = instr.GetOpName();
        // 常量处理成功时，连结果都已经安置好了，直接结束这条指令的翻译。
        if (optimized && emitConstantArithmetic(instr)) return;

        // 有符号除法和取余要按原位宽解释正负。取出窄操作数时先把符号位扩展到整个寄存器。
        boolean signed = op.equals("sdiv") || op.equals("srem");
        String left = operandRegister(instr.GetUseValueList().get(0), "$t0", signed);
        String right = operandRegister(instr.GetUseValueList().get(1), "$t1", signed);
        String result = resultRegister(instr);
        switch (op) {
            case "add" -> mips.instruction("addu", result, left, right);
            case "sub" -> mips.instruction("subu", result, left, right);
            case "mul" -> mips.instruction("mul", result, left, right);
            case "sdiv", "srem", "udiv", "urem" -> {
                // 一次除法同时得到商和余数。需要商就取低位寄存器的内容，需要余数就取高位寄存器的内容。
                mips.instruction(signed ? "div" : "divu", left, right);
                mips.instruction(op.endsWith("rem") ? "mfhi" : "mflo", result);
            }
            default -> throw new IllegalArgumentException("Unknown IR arithmetic operation: " + op);
        }
        saveResult(instr, result);
    }

    /**
     * 把能交换的常量放到右边，再看运算能否改用立即数、移位或掩码。
     * 返回真表示已经生成并保存结果，返回假时外层继续用两个寄存器完成运算。
     */
    private boolean emitConstantArithmetic(AluInstr instr) {
        String op = instr.GetOpName();
        IrValue left = instr.GetUseValueList().get(0), right = instr.GetUseValueList().get(1);
        if (IrSupport.isNumber(left) && (op.equals("add") || op.equals("mul"))) {
            IrValue swap = left; left = right; right = swap;
        }
        if (!IrSupport.isNumber(right)) return false;
        int value = op.startsWith("s") ? IrSupport.signedNumber(right) : integerConstant(right);
        // 无符号数除以二的幂，逻辑右移就能得到商。除数末尾有几个零，就右移几位。
        // 取余只保留移出去的低位。掩码是除数减一，放不进十六位时先把它装入寄存器。
        if ((op.equals("udiv") || op.equals("urem")) && value != 0 &&
            (value & (value - 1)) == 0 && instr.GetIrType().IsInt32Type()) {
            String source = operandRegister(left, "$t0", false), result = resultRegister(instr);

            if (op.equals("udiv")) mips.instruction("srl", result, source, Integer.toString(Integer.numberOfTrailingZeros(value)));
            else if (Integer.compareUnsigned(value - 1, 65535) <= 0) mips.instruction("andi", result, source, Integer.toString(value - 1));
            else {
                mips.immediate("$t1", value - 1);
                mips.instruction("and", result, source, "$t1");
            }
            saveResult(instr, result);
            return true;
        // 有符号除法要向零取整。负数直接算术右移会向下取整，所以交给常量除法处理取整差异。
        } else if ((op.equals("sdiv") || op.equals("srem")) && value != 0 && instr.GetIrType().IsInt32Type()) {
            loadValue(left, "$t0");

            ConstantArithmetic.divide(mips, value, op.equals("srem"));
        } else if (op.equals("mul")) {
            String source = operandRegister(left, "$t0", false);
            String result = resultRegister(instr);
            // 先转成更宽的整数再取绝对值，最小的三十二位整数取反后也能放得下。
            long magnitude = Math.abs((long) value);

            if (value == 0) mips.instruction("move", result, "$zero");
            // 乘数的绝对值是二的幂时，左移就能算出乘积。乘数为负再用零减去结果。
            // 其余乘数先试移位配合加减，凑不出来再用乘法指令。
            else if ((magnitude & (magnitude - 1)) == 0) {
                int shift = Long.numberOfTrailingZeros(magnitude);

                if (shift == 0) {
                    if (!result.equals(source)) mips.instruction("move", result, source);
                } else mips.instruction("sll", result, source, Integer.toString(shift));
                if (value < 0) mips.instruction("subu", result, "$zero", result);
            } else if (!ConstantArithmetic.multiplySmall(mips, source, result, value)) {
                mips.immediate("$t1", value);
                mips.instruction("mul", result, source, "$t1");
            }
            saveResult(instr, result);
            return true;
        // 减去常量等于加上它的相反数。先用更宽的整数取负，再检查真正要加的数能否放进有符号十六位立即数。
        } else if ((op.equals("add") || op.equals("sub")) &&
            (op.equals("sub") ? -(long) value : value) >= Short.MIN_VALUE &&
            (op.equals("sub") ? -(long) value : value) <= Short.MAX_VALUE) {
            String source = operandRegister(left, "$t0", false);
            String result = resultRegister(instr);

            mips.addOffset(result, source, op.equals("sub") ? -value : value);
            saveResult(instr, result);
            return true;
        } else return false;
        // 有符号常量除法和取余把结果留在第一个临时寄存器里，走到这里再按分配结果保存。
        saveResult(instr, "$t0");
        return true;
    }

    /** 比较成立得到一，不成立得到零。先试立即数比较，再按操作数的符号含义选择比较指令。 */
    private void emitCompare(CompareInstr instr) {
        if (optimized && emitImmediateCompare(instr)) return;
        CompareInstr.CompareOp op = instr.GetCompareOp();
        boolean signed = switch (op) {
            case SGT, SGE, SLT, SLE -> true;
            default -> false;
        };
        String left = operandRegister(instr.GetUseValueList().get(0), "$t0", signed);
        String right = operandRegister(instr.GetUseValueList().get(1), "$t1", signed);
        String result = resultRegister(instr);
        String lessThan = signed ? "slt" : "sltu";
        switch (op) {
            case EQ -> mips.instruction("seq", result, left, right);
            case NE -> mips.instruction("sne", result, left, right);
            // 小于直接按原顺序比较。大于换成右边小于左边，就能复用同一种指令。
            case SLT, SGE, ULT, UGE ->
                mips.instruction(lessThan, result, left, right);
            case SGT, SLE, UGT, ULE ->
                mips.instruction(lessThan, result, right, left);
        }
        // 大于等于是小于的反面，小于等于是大于的反面。结果只有零和一，异或一就能取反。
        switch (op) {
            case SGE, SLE, UGE, ULE -> mips.instruction("xori", result, result, "1");
            default -> { }
        }
        saveResult(instr, result);
    }

    /**
     * 把有符号大小比较都写成小于某个阈值，必要时再取反。
     * 阈值能放进指令时就直接比较，省去一次常量装载。
     */
    private boolean emitImmediateCompare(CompareInstr instr) {
        IrValue left = instr.GetUseValueList().get(0), right = instr.GetUseValueList().get(1);
        CompareInstr.CompareOp op = instr.GetCompareOp();
        if (IrSupport.isNumber(left) && !IrSupport.isNumber(right)) {
            IrValue swap = left; left = right; right = swap;
            op = switch (op) {
                case SLT -> CompareInstr.CompareOp.SGT; case SGT -> CompareInstr.CompareOp.SLT;
                case SLE -> CompareInstr.CompareOp.SGE; case SGE -> CompareInstr.CompareOp.SLE;
                default -> op;
            };
        }
        if (!IrSupport.isNumber(right)) return false;
        boolean invert;
        long threshold = IrSupport.signedNumber(right);
        switch (op) {
            case SLT -> invert = false;
            case SGE -> invert = true;
            case SLE -> { threshold++; invert = false; }
            case SGT -> { threshold++; invert = true; }
            default -> { return false; }
        }
        if (threshold < Short.MIN_VALUE || threshold > Short.MAX_VALUE) return false;
        String source = operandRegister(left, "$t0", true), result = resultRegister(instr);

        mips.instruction("slti", result, source, Long.toString(threshold));
        if (invert) mips.instruction("xori", result, result, "1");
        saveResult(instr, result);
        return true;
    }

    /** 默认允许各种比较并入分支。即使关闭通用合并，相等、不等和有符号数与零的比较仍能直接跳转。 */
    private boolean canFuseComparison(CompareInstr compare) {
        if (!System.getProperty("compiler.branchFusion", "on").equalsIgnoreCase("off")) return true;
        switch (compare.GetCompareOp()) {
            case EQ, NE -> { return true; }
            case SLT, SGT, SLE, SGE -> {
                return compare.GetUseValueList().stream().anyMatch(v -> IrSupport.isNumber(v) && integerConstant(v) == 0);
            }
            default -> { return false; }
        }
    }

    /** 找到能直接读取这个操作数的寄存器。值已经在合适的位置就原地使用，需要搬运或扩展时才占用临时寄存器。 */
    private String operandRegister(IrValue value, String scratch, boolean signed) {
        boolean needsExtension = signed && (value.GetIrType().IsInt8Type() || value.GetIrType().IsInt1Type());
        Integer offset = globalOffset(frame.constantAddress(value));
        // 全局地址相对起点的偏移为零时，基址寄存器本身就给出了所需地址。
        if (offset != null && offset == 0) return "$gp";
        if (optimized && !needsExtension && frame.constantAddress(value) == null) {
            String register = allocator.registers.get(value);
            if (register != null) return register;
            if (IrSupport.isNumber(value) && integerConstant(value) == 0) return "$zero";
        }
        // 需要符号扩展时先复制到临时寄存器，其他指令以后再读原位置，仍能拿到未扩展的值。
        loadValue(value, scratch);
        if (needsExtension) signExtend(value.GetIrType(), scratch);
        return scratch;
    }

    /** 选定本次运算把结果写到哪里。直接写入分配好的寄存器可以省去搬运，否则先用临时寄存器接收。 */
    private String resultRegister(Instr instr) {
        return optimized ? allocator.registers.getOrDefault(instr, "$t0") : "$t0";
    }

    /**
     * 动态下标决定的位移要在运行时计算，数组起点的固定偏移却可以放在读写指令里。
     * 先找出能够这样拆开的地址，生成数组访问时就能少做一次加法。
     */
    private void planIndexedAccesses(IrFunction function) {
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                if (!(instr instanceof GepInstr gep) || IrSupport.isNumber(gep.GetUseValueList().get(1))) continue;
                MipsFrame.Address base = frame.constantAddress(gep.GetUseValueList().get(0));
                if (base == null || gep.GetUseList().isEmpty()) continue;
                // 逐个检查地址的用途。读取和写入目标都能在访存时补偏移，传参或把指针值本身存起来则需要完整地址。
                boolean direct = gep.GetUseList().stream().allMatch(use ->
                    use.GetUser() instanceof LoadInstr ||
                    (use.GetUser() instanceof StoreInstr store && store.GetUseValueList().get(1) == gep));
                if (!direct) continue;
                // 局部数组从栈顶算起，全局数组从数据区起点算起。只有固定偏移放得进访存指令，才记下这套拆分方式。
                if (base.label() == null) {
                    int offset = base.offset();
                    if (offset >= Short.MIN_VALUE && offset <= Short.MAX_VALUE)
                        indexedBases.put(gep, new IndexedBase("$sp", offset));
                } else {
                    Integer offset = globalOffset(base);
                    if (offset != null) indexedBases.put(gep, new IndexedBase("$gp", offset));
                }
            }
        }
    }

    /** 先把元素下标换成字节位移，再加到数组基址上。这里得到的是地址，元素内容要等读写指令处理。 */
    private void emitAddress(GepInstr instr) {
        // 能从固定起点和常量下标算出相对地址时，后续读写可直接带上偏移，这里无需另存一份指针。
        if (frame.constantAddress(instr) != null) {
            return;
        }
        IrValue base = instr.GetUseValueList().get(0);
        IrValue index = instr.GetUseValueList().get(1);
        IndexedBase indexed = indexedBases.get(instr);

        // 数组形参要先取出传进来的首地址。已经拆过固定偏移的数组，直接用栈顶或全局基址参与加法。
        String pointer = indexed == null ? operandRegister(base, "$t0", false) : indexed.register();
        String result = resultRegister(instr);
        int width = sizeOf(GepInstr.GetTargetType(base));
        // 首地址即使要等运行时才知道，常量下标乘元素宽度仍然可以在编译时算好。
        if (optimized && IrSupport.isNumber(index)) {
            mips.addOffset(result, pointer, IrSupport.signedNumber(index) * width);
            saveResult(instr, result);
            return;
        }
        String offset = operandRegister(index, "$t1", true);

        // 下标表示第几个元素。整型每项占四个字节，左移两位就得到字节位移。字符每项一个字节，直接用原下标。
        if (width == WORD_BYTES) {
            mips.instruction("sll", "$t1", offset, "2");
            offset = "$t1";
        } else if (width != 1) {
            mips.immediate("$t2", width);
            mips.instruction("mul", "$t1", offset, "$t2");
            offset = "$t1";
        }
        // 普通指针到这里已经算完整了。拆过的地址还差固定偏移，最后读写时再补上。
        mips.instruction("addu", result, pointer, offset);
        saveResult(instr, result);
    }

    /** 先看条件是不是刚才留给分支的那次比较。能合并就直接取它的原操作数，否则读取已经算好的条件值。 */
    private void emitBranch(BranchInstr instr) {
        if (instr.GetCond() instanceof CompareInstr compare && branchComparisons.contains(compare)) {
            // 相等和不等可以直接比较两个寄存器并跳转，省去先算出零或一再测试的步骤。
            if (compare.GetCompareOp() == CompareInstr.CompareOp.EQ || compare.GetCompareOp() == CompareInstr.CompareOp.NE) {
                String left = operandRegister(compare.GetUseValueList().get(0), "$t0", false);
                String right = operandRegister(compare.GetUseValueList().get(1), "$t1", false);
                emitFusedBranch(instr, compare.GetCompareOp() == CompareInstr.CompareOp.EQ ? "beq" : "bne", left, right);
            } else if (switch (compare.GetCompareOp()) {
                case SLT, SGT, SLE, SGE -> compare.GetUseValueList().stream()
                    .anyMatch(v -> IrSupport.isNumber(v) && integerConstant(v) == 0);
                default -> false;
            }) {
                IrValue left = compare.GetUseValueList().get(0), right = compare.GetUseValueList().get(1);
                // 关系左边是零时，换到右边要同时反转大小关系。接下来只检查另一个操作数的正负和是否为零。
                boolean reversed = IrSupport.isNumber(left) && integerConstant(left) == 0;
                String source = operandRegister(reversed ? right : left, "$t0", true);
                String op = switch (compare.GetCompareOp()) {
                    case SLT -> reversed ? "bgtz" : "bltz";
                    case SGT -> reversed ? "bltz" : "bgtz";
                    case SLE -> reversed ? "bgez" : "blez";
                    case SGE -> reversed ? "blez" : "bgez";
                    default -> throw new IllegalStateException();
                };
                emitFusedBranch(instr, op, source, null);
            } else {
                emitRelationalBranch(instr, compare);
            }
            return;
        }
        String condition = operandRegister(instr.GetCond(), "$t0", false);
        if (optimized) {
            // 真块紧接着当前块。条件为真就越过跳往假块的那条指令，顺序进入真块。
            if (instr.GetTrueBlock() == nextBlock) {
                String fallthrough = "__sysy_branch_" + nextBranchId++;
                mips.transfer("bne", condition, "$zero", fallthrough);
                mips.transfer("j", instr.GetFalseBlock().GetIrName());
                mips.label(fallthrough);
                return;
            }
            // 假块紧接着当前块时，改成条件为零就越过跳往真块的指令。
            if (instr.GetFalseBlock() == nextBlock) {
                String fallthrough = "__sysy_branch_" + nextBranchId++;
                mips.transfer("beq", condition, "$zero", fallthrough);
                mips.transfer("j", instr.GetTrueBlock().GetIrName());
                mips.label(fallthrough);
                return;
            }
        }
        // 两个目标都没排在后面时，条件为零先跳到附近的假路径入口，两条路径再各自跳到真正的目标块。
        String falsePath = "__sysy_branch_" + nextBranchId++;
        mips.transfer("beq", condition, "$zero", falsePath);
        mips.transfer("j", instr.GetTrueBlock().GetIrName());
        mips.label(falsePath);
        mips.transfer("j", instr.GetFalseBlock().GetIrName());
    }

    /**
     * 把大小关系化成一次小于比较，临时结果只供紧接着的分支使用。
     * 原关系需要取反时，改成结果为零就跳转，省去专门的取反指令。
     */
    private void emitRelationalBranch(BranchInstr branch, CompareInstr compare) {
        IrValue left = compare.GetUseValueList().get(0), right = compare.GetUseValueList().get(1);
        CompareInstr.CompareOp op = compare.GetCompareOp();
        boolean signed = switch (op) {
            case SLT, SLE, SGT, SGE -> true;
            default -> false;
        };
        // 把左边的常量换到右边，同时把小于换成大于、小于等于换成大于等于，保持判断结果不变。
        if (signed && IrSupport.isNumber(left) && !IrSupport.isNumber(right)) {
            IrValue swap = left; left = right; right = swap;
            op = switch (op) {
                case SLT -> CompareInstr.CompareOp.SGT; case SGT -> CompareInstr.CompareOp.SLT;
                case SLE -> CompareInstr.CompareOp.SGE; case SGE -> CompareInstr.CompareOp.SLE;
                default -> throw new IllegalStateException();
            };
        }
        // 整数小于等于某个常量，等价于小于这个常量加一。大于则把后一个判断取反。
        if (signed && IrSupport.isNumber(right)) {
            long threshold = IrSupport.signedNumber(right);
            if (op == CompareInstr.CompareOp.SLE || op == CompareInstr.CompareOp.SGT) threshold++;
            if (threshold >= Short.MIN_VALUE && threshold <= Short.MAX_VALUE) {
                String source = operandRegister(left, "$t0", true);

                mips.instruction("slti", "$t2", source, Long.toString(threshold));
                boolean invert = op == CompareInstr.CompareOp.SGE || op == CompareInstr.CompareOp.SGT;
                emitFusedBranch(branch, invert ? "beq" : "bne", "$t2", "$zero");
                return;
            }
        }
        String lhs = operandRegister(left, "$t0", signed);
        String rhs = operandRegister(right, "$t1", signed);
        // 交换操作数决定比较谁小于谁，取反决定分支检查零还是非零。这两个选择可以独立组合。
        boolean reverse = switch (op) {
            case SGT, SLE, UGT, ULE -> true;
            default -> false;
        };
        boolean invert = switch (op) {
            case SLE, SGE, ULE, UGE -> true;
            default -> false;
        };

        mips.instruction(signed ? "slt" : "sltu", "$t2", reverse ? rhs : lhs, reverse ? lhs : rhs);
        emitFusedBranch(branch, invert ? "beq" : "bne", "$t2", "$zero");
    }

    /**
     * 先看真块能否顺序进入。能顺接时条件成立就越过跳往假块的指令，否则反转判断方向。
     * 条件跳转只到附近的标签，较远的路径交给无条件跳转。假块也不相邻时再补一次跳转。
     */
    private void emitFusedBranch(BranchInstr branch, String operation, String left, String right) {
        String label = "__sysy_branch_" + nextBranchId++;
        boolean trueFallsThrough = branch.GetTrueBlock() == nextBlock;
        String op = trueFallsThrough ? operation : BranchSimplify.inverse(operation);

        if (right == null) mips.transfer(op, left, label);
        else mips.transfer(op, left, right, label);
        mips.transfer("j", (trueFallsThrough ? branch.GetFalseBlock() : branch.GetTrueBlock()).GetIrName());
        mips.label(label);
        if (!trueFallsThrough && branch.GetFalseBlock() != nextBlock) mips.transfer("j", branch.GetFalseBlock().GetIrName());
    }

    /** 在调用处先准备实参，再跳到已经约定的函数入口。返回后把结果从返回值寄存器取走，供后续指令使用。 */
    private void emitCall(CallInstr instr) {
        List<IrValue> args = instr.GetParamList();
        Builtin builtin = Builtin.forFunction(instr.GetTargetFunction().GetIrName());
        if (builtin != null) {
            emitBuiltin(instr, builtin, args);
            return;
        }

        // 前四个实参依次送入参数寄存器，其余写进本帧的传出区。数组传的是首地址，也只占一个字。
        for (int i = 0; i < args.size(); i++) {
            if (optimized && i < 4) loadValue(args.get(i), "$a" + i);
            else {
                loadValue(args.get(i), "$t0");
                // 前四个参数即使走寄存器也留有对应的栈槽。参数从零编号，栈偏移始终用原序号乘四。
                mips.memory("sw", "$t0", "$sp", i * WORD_BYTES);
            }
        }
        // 带链接的跳转把回来时要执行的位置写入返回地址寄存器。
        // 返回后还要用的旧值已安排在保存寄存器或栈里，调用处无需把临时寄存器逐个压栈。
        mips.transfer("jal", functionLabel(instr.GetTargetFunction()));
        if (instr.DefValue()) {
            // 把返回值转到这条调用指令自己的保存位置，下一次调用就可以重新使用返回值寄存器。
            saveResult(instr, "$v0");
        }
    }

    /**
     * 输入输出先把实参送进参数寄存器。整数和符合条件的常量串直接用系统调用，其余功能转到辅助函数。
     * 读取操作产生的值也从返回值寄存器取出。
     */
    private void emitBuiltin(Instr instr, Builtin builtin, List<IrValue> args) {
        for (int i = 0; i < args.size(); i++) {
            loadValue(args.get(i), "$a" + i);
        }
        if (optimized && builtin == Builtin.PUT_STRING && asciiString(args.get(0))) {
            mips.immediate("$v0", 4);
            mips.instruction("syscall");
        } else {
            runtime.call(mips, builtin);
        }
        if (instr.DefValue()) {
            saveResult(instr, "$v0");
        }
    }

    /** 沿下标为零的地址计算往回找。确认指针仍指向常量串开头，再检查所有字符能否用七位表示。 */
    private boolean asciiString(IrValue pointer) {
        while (pointer instanceof GepInstr gep) {
            if (!IrSupport.isNumber(gep.GetUseValueList().get(1)) || integerConstant(gep.GetUseValueList().get(1)) != 0) return false;
            pointer = gep.GetUseValueList().get(0);
        }
        if (!(pointer instanceof IrConstantString string)) return false;
        return string.GetStringValue().chars().allMatch(c -> c < 128);
    }

    /** 根据指令对象辨认读写方向和数据类型，确定要执行哪一种输入输出操作。 */
    private static Builtin builtinForInstruction(Instr instr) {
        if (instr instanceof GetCharInstr) {
            return Builtin.GET_CHAR;
        } else if (instr instanceof GetIntInstr) {
            return Builtin.GET_INT;
        } else if (instr instanceof GetStringInstr) {
            return Builtin.GET_STRING;
        } else if (instr instanceof PrintCharInstr) {
            return Builtin.PUT_CHAR;
        } else if (instr instanceof PrintIntInstr) {
            return Builtin.PUT_INT;
        } else if (instr instanceof PrintStrInstr) {
            return Builtin.PUT_STRING;
        }
        throw new IllegalArgumentException("Unknown IR I/O instruction: " + instr.getClass().getName());
    }

    /** 把值放进指定的目标寄存器。遇到指针时得到的是地址，之后的访存才会读出地址里的内容。 */
    private void loadValue(IrValue value, String register) {
        // 能提前确定相对位置的地址，直接用全局基址或栈顶加偏移。全局偏移过大时先取标签地址，再加对象内部的偏移。
        MipsFrame.Address address = frame.constantAddress(value);
        if (address != null) {
            Integer offset = globalOffset(address);
            if (offset != null) {
                mips.addOffset(register, "$gp", offset);
            } else if (address.label() == null) {
                mips.addOffset(register, "$sp", address.offset());
            } else {
                mips.instruction("la", register, address.label());
                if (address.offset() != 0) {
                    mips.addOffset(register, register, address.offset());
                }
            }
        } else if (value instanceof IrConstantInt || value instanceof IrConstantChar) {
            mips.immediate(register, integerConstant(value));
        } else if (optimized && allocator.registers.containsKey(value)) {
            // 原值已经在寄存器里。只有指定的目标不同，才需要复制一次。
            String source = allocator.registers.get(value);
            if (!source.equals(register)) mips.instruction("move", register, source);
        } else {
            // 最后从栈槽读取。形参的偏移已经加上了本帧长度，所以和局部结果一样，都能从当前栈顶定位。
            mips.memory("lw", register, "$sp", frame.offsetOf(value));
        }
    }

    /**
     * 根据地址决定数据实际放在哪里。局部标量可能一直留在寄存器中，栈对象和全局对象可以按固定偏移读写。
     * 其余情况先取得指针，再通过它访问目标。
     */
    private void accessMemory(String op, String register, IrValue pointer) {
        // 写入时把新值送进保存变量的寄存器，读取时反向复制。两个位置相同就省去搬运。
        if (optimized && allocator.slots.contains(pointer) && allocator.registers.containsKey(pointer)) {
            String allocated = allocator.registers.get(pointer);

            if (op.equals("sw") || op.equals("sb")) {
                // 字节写入只留下低八位。寄存器搬运会复制全部位，所以要用掩码模拟写一个字节再补零读出的效果。
                if (op.equals("sb")) mips.instruction("andi", allocated, register, "255");
                else if (!allocated.equals(register)) mips.instruction("move", allocated, register);
            } else if (!allocated.equals(register)) mips.instruction("move", register, allocated);
            return;
        }
        MipsFrame.Address address = frame.constantAddress(pointer);
        Integer offset = globalOffset(address);
        if (offset != null) {
            mips.memory(op, register, "$gp", offset);
        } else if (address != null && address.label() == null) {
            mips.memory(op, register, "$sp", address.offset());
        } else {
            // 完整指针直接用零偏移。之前拆过的数组地址只算了动态部分，在这次读写里加回固定偏移。
            String base = operandRegister(pointer, "$t1", false);
            IndexedBase indexed = indexedBases.get(pointer);

            mips.memory(op, register, base, indexed == null ? 0 : indexed.displacement());
        }
    }

    /** 把标签相对数据区起点的位置与对象内部偏移相加。能直接编码这个总偏移时，顺便记下启动入口需要装入全局基址。 */
    private Integer globalOffset(MipsFrame.Address address) {
        if (!optimized || address == null || address.label() == null) return null;
        Long base = dataOffsets.get(address.label());
        if (base == null) return null;
        long offset = base + address.offset();
        if (offset < Short.MIN_VALUE || offset > Short.MAX_VALUE) return null;
        usesGlobalBase = true;
        return (int) offset;
    }

    /** 先按目标类型保留结果的有效位，再决定这个中间结果以后从哪个位置读取。 */
    private void saveResult(Instr instr, String register) {
        IrType type = instr.GetIrType();
        if ((type.IsInt8Type() || type.IsInt1Type()) && !(optimized && instr instanceof CompareInstr)) {
            mips.instruction("andi", register, register, type.IsInt8Type() ? "255" : "1");
        }
        // 结果已经在分配好的寄存器里时无需再搬。没分到寄存器才写栈，窄值也用一个字保存。
        if (optimized && allocator.registers.containsKey(instr)) {
            String target = allocator.registers.get(instr);
            if (!target.equals(register)) mips.instruction("move", target, register);
        } else mips.memory("sw", register, "$sp", frame.offsetOf(instr));
    }

    /** 左移把原符号位送到最高位，再算术右移相同位数。低位回到原处，高位全部补上原来的符号位。 */
    private void signExtend(IrType type, String register) {
        if (type.IsInt8Type() || type.IsInt1Type()) {
            String shift = type.IsInt8Type() ? "24" : "31";

            mips.instruction("sll", register, register, shift);
            mips.instruction("sra", register, register, shift);
        }
    }
}
