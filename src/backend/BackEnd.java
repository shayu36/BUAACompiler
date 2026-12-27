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
 * 把中间代码的对象逐层翻译成目标汇编。数据段保存全局初值和常量串，代码段保存启动过程、
 * 各函数和实际使用的输入输出例程。
 * 翻译每个函数时先确定值的存放位置和基本块顺序，再把指令展开为取操作数、执行运算和保存结果。
 * 最后根据相邻指令及跳转目标缩短代码。
 */
public final class BackEnd {
    /** 每次分派中间指令前更新，进入取数、计算或访存函数后仍可看到当前翻译位置。 */
    public static String CurrentTranslation = "尚未开始后端翻译";

    private final MipsModule mips = new MipsModule();
    private final MipsRuntime runtime = new MipsRuntime();
    private MipsFrame frame;
    private String returnLabel;
    private int nextBranchId;
    private boolean optimized;
    private BackendTrace trace;
    private RegisterAllocator allocator;
    private IrBasicBlock nextBlock;
    private FunctionEffects effects;
    private final java.util.Set<CompareInstr> branchComparisons = new java.util.HashSet<>();
    /** 把数组基址拆成基准寄存器和固定字节偏移。前者参与下标加法，后者留给最后的读写指令。 */
    private record IndexedBase(String register, int displacement) { }
    private final java.util.Map<IrValue, IndexedBase> indexedBases = new java.util.HashMap<>();
    private final java.util.Map<String, Long> dataOffsets = new java.util.HashMap<>();
    private long dataSize;
    private boolean usesGlobalBase;
    private String currentFunction;

    /** 创建新的生成器，使用默认的栈式布局。每次生成都有独立的数据偏移、跳转标签计数和输出缓冲区。 */
    public static String GenerateMips(IrModule irModule) {
        return new BackEnd().lowerModule(irModule);
    }

    /**
     * 将本次翻译是否启用优化记入生成器。基础路径以栈槽传递和保存值，优化路径额外进行寄存器分配、
     * 指令选择和汇编化简。
     * 两条路径都遍历现有的中间代码，直接产生目标文本，不在此处改写中间代码。
     */
    public static String GenerateMips(IrModule irModule, boolean optimized) {
        BackEnd backend = new BackEnd();
        backend.optimized = optimized;
        return backend.lowerModule(irModule);
    }

    /**
     * 先按输出顺序记录全局对象的位置，再生成启动入口、各函数和用到的辅助例程。
     * 等所有访存方式确定后，按需在入口补入全局基址初始化。随后整理冗余操作和跳转，
     * 合并数据段与代码段。
     */
    private String lowerModule(IrModule irModule) {
        CurrentTranslation = (optimized ? "优化后" : "优化前") + "：准备生成数据和函数";
        if (utils.CompilerTrace.active()) trace = new BackendTrace(optimized, mips);
        effects = optimized ? new FunctionEffects(irModule) : null;
        if (optimized) mips.data.append(".align 2\n__sysy_global_base:\n");
        for (IrGlobalValue global : irModule.GetGlobalValues()) {
            int mark = mips.data.length();
            emitGlobal(global);
            if (trace != null) trace.data(global, mark, dataOffsets.get(global.GetMipsLabel()));
        }
        // 按中间代码中的名字排序后输出字符串，使同一组常量的排列顺序和相对地址稳定。
        irModule.GetStringConstants().stream()
            .sorted(Comparator.comparing(IrValue::GetIrName))
            .forEach(constant -> {
                int mark = mips.data.length();
                emitString(constant);
                if (trace != null) trace.data(constant, mark, dataOffsets.get(constant.GetMipsLabel()));
            });

        mips.text.append(".globl main\n");
        mips.label("main");
        // 记住启动代码的插入点。等所有函数生成完，才知道程序有没有用全局基址寻址。
        int globalBaseInitialization = mips.text.length();
        // 启动代码先调用用户主函数。主函数返回到这里后，系统调用号 10 结束整个程序。
        mips.transfer("jal", functionLabel(irModule.GetMainFunction()));
        mips.immediate("$v0", 10);
        mips.instruction("syscall");
        for (IrFunction function : irModule.GetFunctions()) {
            emitFunction(function);
        }
        CurrentTranslation = (optimized ? "优化后" : "优化前") + "：生成输入输出辅助函数";
        int runtimeText = mips.text.length(), runtimeData = mips.data.length();
        runtime.emit(mips);
        String helperCode = trace == null ? "" : mips.text.substring(runtimeText);
        if (usesGlobalBase) mips.text.insert(globalBaseInitialization, "    la $gp, __sysy_global_base\n");
        if (trace != null) trace.prepare(helperCode, mips.data.substring(runtimeData), usesGlobalBase);
        CurrentTranslation = (optimized ? "优化后" : "优化前") + "：整理汇编";
        if (optimized && !System.getProperty("compiler.peephole", "on").equalsIgnoreCase("off")) {
            LocalPeephole.run(mips.text, trace);
        }
        if (optimized) BranchSimplify.run(mips.text, trace);
        // 分支化简先利用跳转后的空操作识别固定模式。课程模拟器默认关闭延迟分支，最后再删去这些占位指令。
        if (optimized && !Boolean.getBoolean("compiler.mips.delaySlots")) {
            String compact = mips.text.toString().lines()
                .filter(line -> !line.trim().equals("nop"))
                .collect(java.util.stream.Collectors.joining("\n", "", "\n"));
            if (trace != null) trace.cleanup("BackEnd.lowerModule 清理延迟槽", mips.text.toString().split("\n"), true);
            mips.text.setLength(0);
            mips.text.append(compact);
        }
        if (trace != null) trace.finalLines();
        CurrentTranslation = (optimized ? "优化后" : "优化前") + "：后端翻译完成";
        return mips.toString();
    }

    /**
     * 标量按类型宽度输出一个初值。数组从末尾回退到最后一个非零元素，保留此前所有位置，
     * 包括夹在非零元素之间的零。
     * 用声明长度减去保留项数，得到尾部需要预留的元素数，保证后一个对象的起点不因省略零值而改变。
     */
    private void emitGlobal(IrGlobalValue global) {
        IrConstant initializer = global.GetInitializer();
        if (initializer instanceof IrConstantArray array) {
            IrType elementType = ((IrArrayType) array.GetIrType()).GetElementType();
            List<IrConstant> values = array.GetValues();
            int count = Math.min(values.size(), array.GetArraySize());
            while (count > 0 && integerConstant(values.get(count - 1)) == 0) {
                count--;
            }
            List<Integer> data = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                data.add(integerConstant(values.get(i)));
            }
            emitData(global.GetMipsLabel(), sizeOf(elementType), data, array.GetArraySize() - count);
        } else {
            emitData(global.GetMipsLabel(), sizeOf(initializer.GetIrType()),
                List.of(integerConstant(initializer)), 0);
        }
    }

    /**
     * 从左到右编码字符串。遇到表示换行的两个字符就合成字节 10，其余字符取低八位，
     * 最后补零作结束标记。
     */
    private void emitString(IrConstantString constant) {
        String raw = constant.GetStringValue();
        List<Integer> bytes = new ArrayList<>();
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == '\\' && i + 1 < raw.length() && raw.charAt(i + 1) == 'n') {
                bytes.add((int) '\n');
                i++;
            } else {
                bytes.add(ch & 0xff);
            }
        }
        bytes.add(0);
        emitData(constant.GetMipsLabel(), 1, bytes, 0);
    }

    /**
     * 在数据段为对象写标签，按元素宽度输出初值，再为尾部的零预留字节。
     * 同时模拟汇编器的地址增长过程，记住每个标签距全局基址的字节数，供后续访存直接使用。
     */
    private void emitData(String label, int width, List<Integer> values, int zeroCount) {
        if (width == WORD_BYTES) {
            mips.data.append(".align 2\n");
            // 加 3 后清掉低两位，得到不小于当前位置的首个四字节边界。前一项是字符串时可能需要补齐。
            dataSize = (dataSize + 3) & ~3L;
        }
        // 当前累计长度是本标签的起点。显式初值和预留空间都要占用地址，二者共同决定下一项的位置。
        dataOffsets.put(label, dataSize);
        dataSize += ((long) values.size() + zeroCount) * width;
        mips.data.append(label).append(":\n");
        String directive = width == 1 ? "    .byte " : "    .word ";
        for (int i = 0; i < values.size(); i++) {
            int value = values.get(i);
            // 按有符号字节输出可让汇编器接受高位为一的初值。内存中的八个位保持原样。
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
     * 把一个函数翻译成入口、基本块和统一出口。先找出可以同分支合并的比较，确定寄存器分配、
     * 栈帧和数组寻址方案。
     * 入口按帧长移动栈顶并备份现场，函数体按布局逐块生成。各返回点汇入同一个出口，
     * 按入口使用的偏移恢复寄存器，再弹栈返回。
     */
    private void emitFunction(IrFunction function) {
        currentFunction = function.GetIrName();
        CurrentTranslation = (optimized ? "优化后" : "优化前") + " | 函数 " + currentFunction + " | 准备栈帧和函数入口";
        branchComparisons.clear();
        if (optimized) {
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                List<Instr> instructions = block.GetInstrList();
                if (instructions.size() < 2) continue;
                // 比较结果仅供紧接的分支使用时，先把这对指令记下来。翻译比较时跳过它，在分支处直接使用原操作数。
                if (instructions.get(instructions.size() - 1) instanceof BranchInstr branch &&
                    branch.GetCond() instanceof CompareInstr compare &&
                    instructions.get(instructions.size() - 2) == compare &&
                    compare.GetUseList().size() == 1 &&
                    canFuseComparison(compare)) {
                    branchComparisons.add(compare);
                }
            }
        }
        // 先分配寄存器，再按分配结果安排溢出槽和保存区。计算动态数组地址时又要用到已经确定的栈偏移。
        allocator = optimized ? new RegisterAllocator(function) : null;
        frame = new MipsFrame(function, allocator);
        indexedBases.clear();
        if (optimized) planIndexedAccesses(function);
        String label = functionLabel(function);
        returnLabel = "__sysy_return_" + label;
        // 记录函数开始前的调用计数与文本位置。生成结束后，用计数差判断返回地址是否被改写，
        // 用文本位置定位已输出的序言。
        int callsBefore = mips.callCount;
        int prologueStart = mips.text.length();
        mips.label(label);
        RecursiveMemoization memo = optimized ? RecursiveMemoization.create(function, effects) : null;
        // 递归缓存命中时直接返回，尚未移动栈顶，也就无须经过本函数的恢复现场代码。
        if (memo != null) memo.emitLookup(mips);
        // 设入口时栈顶为旧栈顶。减去帧长后，旧栈顶恰好等于新栈顶加帧长。
        mips.addOffset("$sp", "$sp", -frame.size);
        int returnSaveStart = mips.text.length();
        mips.memory("sw", "$ra", "$sp", frame.returnAddress);
        int returnSaveEnd = mips.text.length();
        if (memo != null) memo.saveArguments(mips, frame);
        // 被调函数只备份自己实际占用的保存寄存器。递归时每一层都有自己的备份，返回后上一层的值仍在。
        for (var saved : frame.savedOffsets.entrySet()) mips.memory("sw", saved.getKey(), "$sp", saved.getValue());
        // 接收形参。优化版将前四个参数从参数寄存器搬到分配位置，已经在目标寄存器中的值无需搬动。
        if (optimized) {
            for (int i = 0; i < function.GetParameterList().size(); i++) {
                IrValue parameter = function.GetParameterList().get(i);
                String register = allocator.registers.get(parameter);
                // 按形参序号区分两种来源。寄存器传入的值移到分配位置，未分配时写入对应的预留槽。
                // 栈上传入的值已有存储位置，仅在分到寄存器时提前取出，否则保留到使用时读取。
                if (i < 4) {
                    if (register != null) {
                        if (!register.equals("$a" + i)) mips.instruction("move", register, "$a" + i);
                    }
                    else mips.memory("sw", "$a" + i, "$sp", frame.offsetOf(parameter));
                } else if (register != null) mips.memory("lw", register, "$sp", frame.offsetOf(parameter));
            }
        }
        List<IrBasicBlock> blocks = optimized ? BlockLayout.order(function) : function.GetBasicBlocks();
        if (trace != null) trace.frame(function, frame, allocator, blocks, label, mips.text.substring(prologueStart),
            memo != null, optimized && effects.isPure(function));
        for (int blockIndex = 0; blockIndex < blocks.size(); blockIndex++) {
            IrBasicBlock block = blocks.get(blockIndex);
            // 记录实际排在后面的块。若某条边可以顺序走到它，就能省下一次无条件跳转。
            nextBlock = blockIndex + 1 < blocks.size() ? blocks.get(blockIndex + 1) : null;
            mips.label(block.GetIrName());
            int index = 0;
            for (Instr instr : block.GetInstrList()) {
                if (trace != null) trace.startInstruction();
                emitInstruction(instr);
                if (trace != null) trace.instruction(block, ++index, nextBlock, instr, branchComparisons.contains(instr)
                    || instr instanceof BranchInstr branch && branchComparisons.contains(branch.GetCond()));
            }
        }
        CurrentTranslation = (optimized ? "优化后" : "优化前") + " | 函数 " + currentFunction + " | 生成统一出口";
        int epilogueStart = mips.text.length();
        // 各返回点先给出返回值，再汇入这里。恢复寄存器、弹栈和跳回调用点的代码全函数只生成一份。
        mips.label(returnLabel);
        if (memo != null) memo.emitStore(mips, frame);
        // 带链接的跳转会改写返回地址。比较本函数生成前后的调用计数，
        // 可以把直接系统调用与真正跳入辅助函数的情况区分开。
        boolean preserveReturn = !optimized || mips.callCount != callsBefore ||
            System.getProperty("compiler.leafReturn", "on").equalsIgnoreCase("off");
        // 优化版叶函数可删掉入口的返回地址保存并省去恢复。帧长保持不变，已生成的形参偏移仍然有效。
        if (!preserveReturn) mips.text.delete(returnSaveStart, returnSaveEnd);
        for (var saved : frame.savedOffsets.entrySet()) mips.memory("lw", saved.getKey(), "$sp", saved.getValue());
        if (preserveReturn) mips.memory("lw", "$ra", "$sp", frame.returnAddress);
        mips.addOffset("$sp", "$sp", frame.size);
        mips.transfer("jr", "$ra");
        if (trace != null) trace.exit(mips.callCount - callsBefore, preserveReturn, memo != null,
            mips.text.substring(epilogueStart - (preserveReturn ? 0 : returnSaveEnd - returnSaveStart)));
    }

    /** 为用户主函数另取标签，把程序启动入口和用户函数体分开。普通函数沿用中间代码记录的目标标签。 */
    private static String functionLabel(IrFunction function) {
        return function.IsMainFunction() ? "__sysy_main" : function.GetMipsLabel();
    }

    /** 优先采用优化追踪记录的关联行号，原始指令则可直接读取语法节点的行号；未记录时明确标出。 */
    //加监视backend.BackEnd.CurrentTranslation
    private void updateCurrentTranslation(Instr instr) {
        var lines = new java.util.TreeSet<>(utils.CompilerTrace.lines(instr));
        var origin = utils.DebugTrace.OriginOf(instr);
        if (lines.isEmpty() && origin != null && origin.GetTraceLine() > 0) lines.add(origin.GetTraceLine());
        String source = lines.isEmpty() ? "未记录源码位置" : "源码行 " + lines;
        IrBasicBlock block = instr.GetInBasicBlock();
        CurrentTranslation = (optimized ? "优化后" : "优化前")
            + " | 函数 " + currentFunction
            + " | 基本块 " + (block == null ? "未关联" : block.GetIrName())
            + " | " + source + "\n" + instr.toString().strip();
    }

    /**
     * 按指令种类翻译。读内存先取数再保存结果，写内存先取得待写值，再按目标类型选择宽度。
     * 返回、跳转和调用会改变执行位置，分别转到统一出口、目标基本块或被调函数。
     */
    private void emitInstruction(Instr instr) {
        updateCurrentTranslation(instr);
        List<IrValue> operands = instr.GetUseValueList();
        switch (instr.GetInstrType()) {
            // 局部对象的空间已计入帧长。执行到声明处无需再次移动栈顶。
            case ALLOCATE -> { }
            case LOAD -> {
                String result = resultRegister(instr);
                // 字符读一个字节并补零，整型读一个字。读出的值随后可能保留在寄存器中，也可能写回栈槽。
                accessMemory(sizeOf(instr.GetIrType()) == 1 ? "lbu" : "lw", result, operands.get(0));
                saveResult(instr, result);
            }
            case STORE -> {
                IrValue pointer = operands.get(1);
                // 写入宽度取决于指针所指对象。即使源寄存器有三十二位，写入字符数组时也只存低八位。
                IrType type = ((IrPointerType) pointer.GetIrType()).getTargetType();
                String value = operandRegister(operands.get(0), "$t0", false);
                accessMemory(sizeOf(type) == 1 ? "sb" : "sw", value, pointer);
            }
            case ALU -> emitArithmetic((AluInstr) instr);
            case CMP -> { if (!branchComparisons.contains(instr)) emitCompare((CompareInstr) instr); }
            case EXTEND, TRUNC -> {
                // 扩展和截断都先搬运原值。保存结果时再按目标位宽截取，已有的高位补零可直接沿用。
                String result = resultRegister(instr);
                loadValue(operands.get(0), result);
                saveResult(instr, result);
            }
            case GEP -> emitAddress((GepInstr) instr);
            case JUMP -> {
                IrBasicBlock target = ((JumpInstr) instr).GetTargetBlock();
                // 目标块就是下一段输出时，顺序执行到达同一位置。基础模式保留原跳转，优化模式省去这条指令。
                if (!optimized || target != nextBlock) mips.transfer("j", target.GetIrName());
            }
            case BRANCH -> emitBranch((BranchInstr) instr);
            case CALL -> emitCall((CallInstr) instr);
            case RETURN -> {
                IrValue value = ((ReturnInstr) instr).GetReturnValue();
                if (value != null) {
                    loadValue(value, "$v0");
                }
                // 最后一个块紧挨统一出口，优化时可以顺序进入。其他返回点需要跳过尚未执行的块。
                if (!optimized || nextBlock != null) mips.transfer("j", returnLabel);
            }
            case IO -> emitBuiltin(instr, builtinForInstruction(instr), operands);
        }
    }

    /**
     * 先试常量化简。若仍需双寄存器运算，按运算的符号属性取出左右值，选定结果寄存器，再生成加减乘除。
     * 除法同时产生商和余数。取低位寄存器得到商，取高位寄存器得到余数。最后按结果位宽和分配位置保存。
     */
    private void emitArithmetic(AluInstr instr) {
        String op = instr.GetOpName();
        if (optimized && emitConstantArithmetic(instr)) return;
        if (trace != null) trace.step("按寄存器运算生成 " + op
            + (op.endsWith("rem") ? "，取 HI 中的余数" : op.endsWith("div") ? "，取 LO 中的商" : ""));
        boolean signed = op.equals("sdiv") || op.equals("srem");
        String left = operandRegister(instr.GetUseValueList().get(0), "$t0", signed);
        String right = operandRegister(instr.GetUseValueList().get(1), "$t1", signed);
        String result = resultRegister(instr);
        switch (op) {
            case "add" -> mips.instruction("addu", result, left, right);
            case "sub" -> mips.instruction("subu", result, left, right);
            case "mul" -> mips.instruction("mul", result, left, right);
            case "sdiv", "srem", "udiv", "urem" -> {
                mips.instruction(signed ? "div" : "divu", left, right);
                mips.instruction(op.endsWith("rem") ? "mfhi" : "mflo", result);
            }
            default -> throw new IllegalArgumentException("Unknown IR arithmetic operation: " + op);
        }
        saveResult(instr, result);
    }

    /**
     * 把加法和乘法中的常量换到右边，再按操作种类、位宽和常数的二进制形式选择指令。
     * 能用移位、掩码、乘积高位或立即数加法替代原运算时，直接生成并安置结果。
     * 其余情况留给双寄存器运算。
     */
    private boolean emitConstantArithmetic(AluInstr instr) {
        String op = instr.GetOpName();
        IrValue left = instr.GetUseValueList().get(0), right = instr.GetUseValueList().get(1);
        if (IrSupport.isNumber(left) && (op.equals("add") || op.equals("mul"))) {
            IrValue swap = left; left = right; right = swap;
        }
        if (!IrSupport.isNumber(right)) return false;
        int value = op.startsWith("s") ? IrSupport.signedNumber(right) : integerConstant(right);
        // 无符号数除以二的幂时，逻辑右移的位数等于除数的尾零数。取余时用除数减一作掩码保留低位，
        // 较大的掩码先装入寄存器。
        if ((op.equals("udiv") || op.equals("urem")) && value != 0 &&
            (value & (value - 1)) == 0 && instr.GetIrType().IsInt32Type()) {
            String source = operandRegister(left, "$t0", false), result = resultRegister(instr);
            if (trace != null) trace.step("emitConstantArithmetic 无符号二次幂" + (op.equals("udiv")
                ? "除法，逻辑右移 " + Integer.numberOfTrailingZeros(value) + " 位" : "取余，掩码 " + (value - 1)));
            if (op.equals("udiv")) mips.instruction("srl", result, source, Integer.toString(Integer.numberOfTrailingZeros(value)));
            else if (Integer.compareUnsigned(value - 1, 65535) <= 0) mips.instruction("andi", result, source, Integer.toString(value - 1));
            else {
                mips.immediate("$t1", value - 1);
                mips.instruction("and", result, source, "$t1");
            }
            saveResult(instr, result);
            return true;
        // 有符号除法必须向零取整。负数直接算术右移会向下取整，专门的常量除法会补偿这一步。
        } else if ((op.equals("sdiv") || op.equals("srem")) && value != 0 && instr.GetIrType().IsInt32Type()) {
            loadValue(left, "$t0");
            if (trace != null) {
                long magnitude = Math.abs((long) value);
                trace.step("ConstantArithmetic.divide 除数 " + value + "，"
                    + (magnitude == 1 ? "取原值或相反数" : (magnitude & (magnitude - 1)) == 0
                        ? "对负数加偏置 " + (magnitude - 1) + " 再算术右移 " + Long.numberOfTrailingZeros(magnitude) + " 位"
                        : "乘预先算出的常量取高 32 位，按移位和符号修正商")
                    + (op.equals("srem") ? "，余数 = 原被除数 − 商 × 除数" : ""));
            }
            ConstantArithmetic.divide(mips, value, op.equals("srem"));
        } else if (op.equals("mul")) {
            String source = operandRegister(left, "$t0", false);
            String result = resultRegister(instr);
            // 一次移位不能表示乘数时，尝试在移位后加减原数。仍无法表示才把乘数装入寄存器执行乘法。
            long magnitude = Math.abs((long) value);
            if (trace != null) trace.step("emitConstantArithmetic 常量乘法，乘数 " + value + "，输入 " + source + "，结果 " + result);
            if (value == 0) mips.instruction("move", result, "$zero");
            // 乘数绝对值只有一个二进制位为一时，尾零数就是左移量。乘数为负再用零减去结果。
            else if ((magnitude & (magnitude - 1)) == 0) {
                int shift = Long.numberOfTrailingZeros(magnitude);
                if (trace != null) trace.step("绝对值为 2 的 " + shift + " 次幂，左移 " + shift + " 位" + (value < 0 ? "，再取负" : ""));
                if (shift == 0) {
                    if (!result.equals(source)) mips.instruction("move", result, source);
                } else mips.instruction("sll", result, source, Integer.toString(shift));
                if (value < 0) mips.instruction("subu", result, "$zero", result);
            } else if (!ConstantArithmetic.multiplySmall(mips, source, result, value)) {
                mips.immediate("$t1", value);
                mips.instruction("mul", result, source, "$t1");
                if (trace != null) trace.step("装常数到 $t1 后执行 mul");
            } else if (trace != null) trace.step("ConstantArithmetic.multiplySmall 用移位与加减组合乘数");
            saveResult(instr, result);
            return true;
        // 减一个常数转成加它的相反数。先用更宽的整数取负，再判断能否装进有符号十六位立即数。
        } else if ((op.equals("add") || op.equals("sub")) &&
            (op.equals("sub") ? -(long) value : value) >= Short.MIN_VALUE &&
            (op.equals("sub") ? -(long) value : value) <= Short.MAX_VALUE) {
            String source = operandRegister(left, "$t0", false);
            String result = resultRegister(instr);
            if (trace != null) trace.step("emitConstantArithmetic 将加减转为带符号立即数加法，立即数 " + (op.equals("sub") ? -value : value));
            mips.addOffset(result, source, op.equals("sub") ? -value : value);
            saveResult(instr, result);
            return true;
        } else return false;
        saveResult(instr, "$t0");
        return true;
    }

    /**
     * 把比较结果保存成零或一。大于通过交换两个数做小于比较，大于等于通过对小于的结果异或一得到。
     * 有符号和无符号比较使用不同指令，前者取窄操作数时还要先扩展符号位。
     */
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
            case SLT, SGE, ULT, UGE ->
                mips.instruction(lessThan, result, left, right);
            case SGT, SLE, UGT, ULE ->
                mips.instruction(lessThan, result, right, left);
        }
        switch (op) {
            case SGE, SLE, UGE, ULE -> mips.instruction("xori", result, result, "1");
            default -> { }
        }
        saveResult(instr, result);
    }

    /**
     * 先把左侧常数换到右边，同时反转对应的大小关系。再把有符号比较化为小于阈值，
     * 必要时将阈值加一或将结果取反。
     * 用更宽的整数调整阈值，确认可编码后直接比较立即数，省去装载常数的指令。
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
        if (trace != null) trace.step("emitImmediateCompare 按小于 " + threshold + " 比较" + (invert ? "，结果异或 1 取反" : ""));
        mips.instruction("slti", result, source, Long.toString(threshold));
        if (invert) mips.instruction("xori", result, result, "1");
        saveResult(instr, result);
        return true;
    }

    /** 选择能并入跳转的比较。默认允许全部关系，关闭通用融合后仍保留相等、不等和有符号数与零的比较。 */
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

    /**
     * 按操作数的存放位置选取寄存器。能直接参与运算的已分配值原地使用，
     * 零值和全局起始地址可直接引用专用寄存器。
     * 需要装入数值或扩展符号时，先复制到指定的临时寄存器再处理，保留其他指令还会使用的原值。
     */
    private String operandRegister(IrValue value, String scratch, boolean signed) {
        boolean needsExtension = signed && (value.GetIrType().IsInt8Type() || value.GetIrType().IsInt1Type());
        Integer offset = globalOffset(frame.constantAddress(value));
        if (offset != null && offset == 0) return "$gp";
        if (optimized && !needsExtension && frame.constantAddress(value) == null) {
            String register = allocator.registers.get(value);
            if (register != null) return register;
            if (IrSupport.isNumber(value) && integerConstant(value) == 0) return "$zero";
        }
        loadValue(value, scratch);
        if (needsExtension) signExtend(value.GetIrType(), scratch);
        return scratch;
    }

    /**
     * 有分配结果就直接把运算写到目标寄存器，省去一次搬运。其余结果先放临时寄存器，
     * 稍后由保存步骤写回。
     */
    private String resultRegister(Instr instr) {
        return optimized ? allocator.registers.getOrDefault(instr, "$t0") : "$t0";
    }

    /**
     * 扫描下标在运行时确定的地址计算，把基址中能提前算出的常量部分留给访存指令。
     * 若所有使用者都只把结果当作读写地址，且固定部分能编码为有符号十六位偏移，
     * 就记录基准寄存器与固定偏移，省去一次单独的加法。
     */
    private void planIndexedAccesses(IrFunction function) {
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                if (!(instr instanceof GepInstr gep) || IrSupport.isNumber(gep.GetUseValueList().get(1))) continue;
                MipsFrame.Address base = frame.constantAddress(gep.GetUseValueList().get(0));
                if (base == null || gep.GetUseList().isEmpty()) continue;
                // 逐个检查地址的用途。若还要把地址传给别的函数，就必须先算出完整指针，不能把偏移留给访存。
                boolean direct = gep.GetUseList().stream().allMatch(use ->
                    use.GetUser() instanceof LoadInstr ||
                    (use.GetUser() instanceof StoreInstr store && store.GetUseValueList().get(1) == gep));
                if (!direct) continue;
                // 局部对象用栈顶作基准，全局对象用全局数据起点。两种固定偏移都要能放进访存指令。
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

    /**
     * 将元素下标换算成字节位移。完整地址已能静态表示时直接保留地址信息，否则取得基址，
     * 把下标按元素宽度缩放后与基址相加。
     * 若此前拆出了固定偏移，这里只保存基准寄存器加动态位移的结果。后续访存再补齐固定偏移，
     * 完成对元素的读取或写入。
     */
    private void emitAddress(GepInstr instr) {
        // 局部或全局对象加常量下标可在编译时算出相对地址，后续读写直接带偏移，此处无需生成指令。
        if (frame.constantAddress(instr) != null) {
            return;
        }
        IrValue base = instr.GetUseValueList().get(0);
        IrValue index = instr.GetUseValueList().get(1);
        IndexedBase indexed = indexedBases.get(instr);
        if (trace != null && indexed != null) trace.step("planIndexedAccesses 先用 " + indexed.register()
            + " 加动态下标的字节偏移，固定偏移 " + indexed.displacement() + " 留给访问指令");
        // 数组形参传进来的是运行时首地址，通常直接取这个指针。已拆分的局部或全局数组改用栈顶或全局基址。
        String pointer = indexed == null ? operandRegister(base, "$t0", false) : indexed.register();
        String result = resultRegister(instr);
        int width = sizeOf(GepInstr.GetTargetType(base));
        // 即使数组首地址要运行时才能知道，常量下标乘元素宽度也可提前算好。
        if (optimized && IrSupport.isNumber(index)) {
            if (trace != null) trace.step("基址 " + pointer + " 加常量字节偏移 " + IrSupport.signedNumber(index) * width);
            mips.addOffset(result, pointer, IrSupport.signedNumber(index) * width);
            saveResult(instr, result);
            return;
        }
        String offset = operandRegister(index, "$t1", true);
        if (trace != null) trace.step("动态下标取自 " + offset + (width == 4 ? "，左移 2 位" : width == 1 ? "，按字节使用" : "，乘 " + width)
            + "，再与 " + pointer + " 相加");
        // 整型元素占 4 字节，下标左移 2 位。字符元素占 1 字节，原下标就是字节偏移。
        if (width == WORD_BYTES) {
            mips.instruction("sll", "$t1", offset, "2");
            offset = "$t1";
        } else if (width != 1) {
            mips.immediate("$t2", width);
            mips.instruction("mul", "$t1", offset, "$t2");
            offset = "$t1";
        }
        // 加法得到指针值。保存这个值让后续读写或传参可以使用它，此时还没有访问元素内容。
        mips.instruction("addu", result, pointer, offset);
        saveResult(instr, result);
    }

    /**
     * 优先把比较和跳转合在一起。相等或不等直接比较两个寄存器，与零比较可直接检查正负，
     * 其余关系先算小于。
     * 条件已经是独立值时，将它与零比较，再按哪个分支紧挨当前块来安排跳转。
     */
    private void emitBranch(BranchInstr instr) {
        if (instr.GetCond() instanceof CompareInstr compare && branchComparisons.contains(compare)) {
            if (trace != null) trace.step("比较与分支融合，直接使用 " + compare.toString().strip());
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
                // 零位于关系左侧时，交换两侧并反转关系，使分支能直接检测另一个操作数的正负或是否为零。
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
            // 真块就在后面。条件成立时越过跳往假块的指令，顺序进入真块。
            if (instr.GetTrueBlock() == nextBlock) {
                String fallthrough = "__sysy_branch_" + nextBranchId++;
                mips.transfer("bne", condition, "$zero", fallthrough);
                mips.transfer("j", instr.GetFalseBlock().GetIrName());
                mips.label(fallthrough);
                return;
            }
            if (instr.GetFalseBlock() == nextBlock) {
                String fallthrough = "__sysy_branch_" + nextBranchId++;
                mips.transfer("beq", condition, "$zero", fallthrough);
                mips.transfer("j", instr.GetTrueBlock().GetIrName());
                mips.label(fallthrough);
                return;
            }
        }
        // 两个目标都不顺接时，条件跳转先选附近的入口，再分别用无条件跳转到真正的基本块。
        String falsePath = "__sysy_branch_" + nextBranchId++;
        mips.transfer("beq", condition, "$zero", falsePath);
        mips.transfer("j", instr.GetTrueBlock().GetIrName());
        mips.label(falsePath);
        mips.transfer("j", instr.GetFalseBlock().GetIrName());
    }

    /**
     * 把大小关系化成一次小于比较。常量阈值可以直接编码时用立即数，
     * 否则按有无符号和操作数顺序选择比较指令。
     * 需要取反的关系直接交换按零和按非零跳转的条件，省去对临时布尔值单独取反的操作。
     */
    private void emitRelationalBranch(BranchInstr branch, CompareInstr compare) {
        IrValue left = compare.GetUseValueList().get(0), right = compare.GetUseValueList().get(1);
        CompareInstr.CompareOp op = compare.GetCompareOp();
        boolean signed = switch (op) {
            case SLT, SLE, SGT, SGE -> true;
            default -> false;
        };
        if (signed && IrSupport.isNumber(left) && !IrSupport.isNumber(right)) {
            IrValue swap = left; left = right; right = swap;
            op = switch (op) {
                case SLT -> CompareInstr.CompareOp.SGT; case SGT -> CompareInstr.CompareOp.SLT;
                case SLE -> CompareInstr.CompareOp.SGE; case SGE -> CompareInstr.CompareOp.SLE;
                default -> throw new IllegalStateException();
            };
        }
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
     * 先根据紧邻的后继决定哪条路径可以顺序进入，再用条件跳转越过另一条路径的无条件跳转。
     * 条件分支始终指向附近的临时标签，较远的目标由无条件跳转到达。两条路径都不相邻时，
     * 在临时标签处补上第二个远跳转。
     */
    private void emitFusedBranch(BranchInstr branch, String operation, String left, String right) {
        String label = "__sysy_branch_" + nextBranchId++;
        boolean trueFallsThrough = branch.GetTrueBlock() == nextBlock;
        String op = trueFallsThrough ? operation : BranchSimplify.inverse(operation);
        if (trace != null) trace.step("emitFusedBranch " + (trueFallsThrough ? "真分支顺序落入" : "反转跳转条件")
            + "，使用 " + op + " 到临时标签 " + label);
        if (right == null) mips.transfer(op, left, label);
        else mips.transfer(op, left, right, label);
        mips.transfer("j", (trueFallsThrough ? branch.GetFalseBlock() : branch.GetTrueBlock()).GetIrName());
        mips.label(label);
        if (!trueFallsThrough && branch.GetFalseBlock() != nextBlock) mips.transfer("j", branch.GetFalseBlock().GetIrName());
    }

    /**
     * 生成调用点的传参、控制转移和结果接收。内置操作转入专用路径，普通函数依次把实参送到约定位置。
     * 基础版全部经栈传递。优化版将前四项送入参数寄存器，其余写入当前帧预留的传出区。
     * 带链接跳转记录返回位置，返回后再安置调用结果。
     */
    private void emitCall(CallInstr instr) {
        List<IrValue> args = instr.GetParamList();
        Builtin builtin = Builtin.forFunction(instr.GetTargetFunction().GetIrName());
        if (builtin != null) {
            emitBuiltin(instr, builtin, args);
            return;
        }
        if (trace != null) {
            trace.arguments(args, false);
            trace.step("jal " + functionLabel(instr.GetTargetFunction()) + "，返回地址进入 $ra");
        }
        // 先摆好全部实参再跳转。数组实参传首地址，和整型实参一样占一个字。
        for (int i = 0; i < args.size(); i++) {
            if (optimized && i < 4) loadValue(args.get(i), "$a" + i);
            else {
                loadValue(args.get(i), "$t0");
                // 实参按原序号从零编号，每项占一个字。寄存器传递的项也占有对应的预留位置，
                // 因此栈中偏移始终是序号乘字节宽度。
                mips.memory("sw", "$t0", "$sp", i * WORD_BYTES);
            }
        }
        // 带链接跳转把返回位置写进返回地址寄存器。这里没有逐个压入临时寄存器，
        // 跨调用仍要用的值已由分配器另行安置。
        mips.transfer("jal", functionLabel(instr.GetTargetFunction()));
        if (instr.DefValue()) {
            // 被调函数把返回值留在返回值寄存器。按这条调用指令的分配结果把值搬走或写回栈，
            // 后续调用就能复用它。
            saveResult(instr, "$v0");
        }
    }

    /**
     * 输入输出的参数依次进入参数寄存器。优化版对已知的七位字符常量串直接发出系统调用，
     * 其余按内置功能选择系统调用或辅助函数。
     * 读取操作有返回值时，沿用普通调用的结果保存方式。
     */
    private void emitBuiltin(Instr instr, Builtin builtin, List<IrValue> args) {
        if (trace != null) trace.arguments(args, true);
        for (int i = 0; i < args.size(); i++) {
            loadValue(args.get(i), "$a" + i);
        }
        if (optimized && builtin == Builtin.PUT_STRING && asciiString(args.get(0))) {
            mips.immediate("$v0", 4);
            mips.instruction("syscall");
            if (trace != null) trace.step("字符串为 ASCII，$v0 = 4，直接 syscall");
        } else {
            if (trace != null) trace.step(builtin == Builtin.PUT_INT ? "$v0 = 1，syscall 输出整数"
                : "MipsRuntime.call 跳转到 " + builtin.label);
            runtime.call(mips, builtin);
        }
        if (instr.DefValue()) {
            saveResult(instr, "$v0");
        }
    }

    /**
     * 沿下标为零的地址计算回溯到字符串常量，逐字符检查编码是否都小于 128。
     * 这样能识别从常量串首地址开始的直接输出。
     */
    private boolean asciiString(IrValue pointer) {
        while (pointer instanceof GepInstr gep) {
            if (!IrSupport.isNumber(gep.GetUseValueList().get(1)) || integerConstant(gep.GetUseValueList().get(1)) != 0) return false;
            pointer = gep.GetUseValueList().get(0);
        }
        if (!(pointer instanceof IrConstantString string)) return false;
        return string.GetStringValue().chars().allMatch(c -> c < 128);
    }

    /** 按输入输出指令的实际种类区分整数、字符和字符串的读写，再交给相应的运行库生成路径。 */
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

    /**
     * 将中间值放进指定的目标寄存器。先尝试把它表示为固定基址加偏移，不能直接寻址时再按常量、
     * 已分配寄存器和栈槽分别处理。
     * 已有寄存器与目标相同时省去复制。取指针时得到地址，只有随后的访存才会读取该地址中的内容。
     */
    private void loadValue(IrValue value, String register) {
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
            String source = allocator.registers.get(value);
            if (!source.equals(register)) mips.instruction("move", register, source);
        } else {
            // 对于栈上传入的形参，偏移表已经计入本帧长度。局部结果和传入形参都能相对当前栈顶取出。
            mips.memory("lw", register, "$sp", frame.offsetOf(value));
        }
    }

    /**
     * 把读写指令的地址操作数落实成实际存储位置。可独立分配的标量槽在寄存器间传值，
     * 已知地址相对栈顶或全局基址读写。
     * 剩余的指针先取到寄存器。若地址计算阶段保留了常量位移，就在最终访存时将它补到该寄存器上。
     */
    private void accessMemory(String op, String register, IrValue pointer) {
        if (optimized && allocator.slots.contains(pointer) && allocator.registers.containsKey(pointer)) {
            String allocated = allocator.registers.get(pointer);
            if (trace != null) trace.step("标量槽已分配 " + allocated + "，用寄存器读写代替 " + op
                + (op.equals("sb") ? "，只保留低 8 位" : allocated.equals(register) ? "，源和目标相同，省去 move" : ""));
            if (op.equals("sw") || op.equals("sb")) {
                // 寄存器没有字节写入的效果，显式保留低八位才能模拟写入字符后再读出的结果。
                if (op.equals("sb")) mips.instruction("andi", allocated, register, "255");
                else if (!allocated.equals(register)) mips.instruction("move", allocated, register);
            } else if (!allocated.equals(register)) mips.instruction("move", register, allocated);
            return;
        }
        MipsFrame.Address address = frame.constantAddress(pointer);
        Integer offset = globalOffset(address);
        if (offset != null) {
            if (trace != null) trace.step(op + " 使用全局基址 " + offset + "($gp)，数据寄存器 " + register);
            mips.memory(op, register, "$gp", offset);
        } else if (address != null && address.label() == null) {
            if (trace != null) trace.step(op + " 访问栈地址 " + address.offset() + "($sp)，数据寄存器 " + register);
            mips.memory(op, register, "$sp", address.offset());
        } else {
            // 普通指针已经指向元素，位移为零。拆过的数组地址还差固定部分，在这条读写指令里一次补齐。
            String base = operandRegister(pointer, "$t1", false);
            IndexedBase indexed = indexedBases.get(pointer);
            if (trace != null) trace.step(op + " 访问 " + (indexed == null ? 0 : indexed.displacement()) + "(" + base + ")，数据寄存器 " + register);
            mips.memory(op, register, base, indexed == null ? 0 : indexed.displacement());
        }
    }

    /**
     * 将全局标签在数据段的位置与对象内部偏移相加。落在有符号十六位范围内时，直接相对全局基址访问，
     * 并标记入口需要初始化基址。
     */
    private Integer globalOffset(MipsFrame.Address address) {
        if (!optimized || address == null || address.label() == null) return null;
        Long base = dataOffsets.get(address.label());
        if (base == null) return null;
        long offset = base + address.offset();
        if (offset < Short.MIN_VALUE || offset > Short.MAX_VALUE) return null;
        usesGlobalBase = true;
        return (int) offset;
    }

    /**
     * 先把结果裁到目标位宽，再按分配表决定去向。结果已经在目标寄存器中就不发搬运指令，
     * 未分配的值按一个字写回栈。
     * 优化后的比较天然只产生零和一，可以省去布尔掩码。
     */
    private void saveResult(Instr instr, String register) {
        IrType type = instr.GetIrType();
        if ((type.IsInt8Type() || type.IsInt1Type()) && !(optimized && instr instanceof CompareInstr)) {
            if (trace != null) trace.step("saveResult 保留低 " + (type.IsInt8Type() ? 8 : 1) + " 位");
            mips.instruction("andi", register, register, type.IsInt8Type() ? "255" : "1");
        }
        // 已分配的结果只有在当前寄存器与目标不同时才需搬运。未分配的结果写入栈槽，
        // 之后可按同一偏移重新取出。
        if (optimized && allocator.registers.containsKey(instr)) {
            String target = allocator.registers.get(instr);
            if (!target.equals(register)) mips.instruction("move", target, register);
        } else mips.memory("sw", register, "$sp", frame.offsetOf(instr));
    }

    /**
     * 先左移把原符号位移到最高位，再算术右移相同位数。八位数移 24 位，一位数移 31 位，
     * 空出的高位都填原符号位。
     */
    private void signExtend(IrType type, String register) {
        if (type.IsInt8Type() || type.IsInt1Type()) {
            String shift = type.IsInt8Type() ? "24" : "31";
            if (trace != null) trace.step("signExtend 先左移再算术右移 " + shift + " 位，符号扩展到 32 位");
            mips.instruction("sll", register, register, shift);
            mips.instruction("sra", register, register, shift);
        }
    }
}
