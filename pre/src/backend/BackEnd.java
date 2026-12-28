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
    /** 每次开始翻译一条指令就更新当前位置。进入取数、计算和写回的步骤时，仍能看到这条指令。 */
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
    /** 地址分两步算。基准寄存器先加动态下标产生的位移，固定偏移等到读写时再加。 */
    private record IndexedBase(String register, int displacement) { }
    private final java.util.Map<IrValue, IndexedBase> indexedBases = new java.util.HashMap<>();
    private final java.util.Map<String, Long> dataOffsets = new java.util.HashMap<>();
    private long dataSize;
    private boolean usesGlobalBase;
    private String currentFunction;

    /**
     * 把一个中间代码模块翻译成一份独立的汇编程序，入口接收的模块同时提供数据定义和函数体。
     * 每次翻译新建一个后端实例，把数据偏移、跳转编号和所需的运行库限制在这一次生成中。
     * 这样同一进程连续编译多个模块时，后一份程序中的标签仍从自己的数据段起点开始定位。
     */
    public static String GenerateMips(IrModule irModule) {
        return new BackEnd().lowerModule(irModule);
    }

    /**
     * 为整个模块选定同一套代码生成策略。第一个参数提供模块，第二个参数决定是否采用寄存器分配和指令化简。
     * 这种选择也会影响函数之间的约定。调用者将实参放在哪里，被调用者就必须从对应位置接收。
     * 因此策略在翻译模块之前确定，最终返回包含启动入口、各函数和所需运行库的完整汇编文本。
     */
    public static String GenerateMips(IrModule irModule, boolean optimized) {
        BackEnd backend = new BackEnd();
        backend.optimized = optimized;
        return backend.lowerModule(irModule);
    }

    /**
     * 将传入模块的全局对象、启动入口和函数体组织成可执行的汇编程序，并返回完整文本。
     * 先排数据，翻译函数时才能把某个全局对象的标签换成相对整个数据区起点的偏移。
     * 启动入口负责准备全局基址、调用用户主函数并在它返回后退出。只有程序用到相对寻址时，才补上基址初始化。
     * 所有调用点都已确定后，就能只生成实际需要的辅助函数。此时各段代码的相对位置也已经明确，
     * 可以先消掉多余的读写和搬运，再判断哪些条件分支能直接到达目标。
     */
    private String lowerModule(IrModule irModule) {
        CurrentTranslation = (optimized ? "优化后" : "优化前") + "：准备生成数据和函数";
        // 每次进入新的翻译阶段都更新监视内容。跟踪开启时，额外记录每条汇编来自哪条中间指令。
        if (utils.CompilerTrace.active()) trace = new BackendTrace(optimized, mips);
        // 先分析各函数会不会改变外部状态。后面判断递归调用能否复用旧结果时要用到这个信息。
        effects = optimized ? new FunctionEffects(irModule) : null;
        // 先在数据区起点放一个对齐的标签。所有相对全局基址的偏移都从这个标签开始量。
        if (optimized) mips.data.append(".align 2\n__sysy_global_base:\n");
        for (IrGlobalValue global : irModule.GetGlobalValues()) {
            // 记下追加前的文本长度，就能从数据段截出这个对象实际生成的声明。
            int mark = mips.data.length();
            emitGlobal(global);
            if (trace != null) trace.data(global, mark, dataOffsets.get(global.GetMipsLabel()));
        }
        // 字符串按名字排好再输出，这样同一批字符串每次都排在相同的相对位置。
        irModule.GetStringConstants().stream()
            .sorted(Comparator.comparing(IrValue::GetIrName))
            .forEach(constant -> {
                int mark = mips.data.length();
                emitString(constant);
                if (trace != null) trace.data(constant, mark, dataOffsets.get(constant.GetMipsLabel()));
            });

        mips.text.append(".globl main\n");
        // 启动代码放在程序入口，先执行这里的初始化，再调用用户写的主函数。
        mips.label("main");
        // 先记下入口标签后面的文本位置。等函数都翻译完，才知道这里是否需要补一条装入全局基址的指令。
        int globalBaseInitialization = mips.text.length();
        // 启动入口先调用用户主函数。主函数返回后，执行编号为十的系统调用，结束整个程序。
        mips.transfer("jal", functionLabel(irModule.GetMainFunction()));
        mips.immediate("$v0", 10);
        mips.instruction("syscall");
        for (IrFunction function : irModule.GetFunctions()) {
            // 每个函数重新安排栈帧和寄存器。所有函数往同一个代码段追加，已经确定的全局偏移可以一直共用。
            emitFunction(function);
        }
        CurrentTranslation = (optimized ? "优化后" : "优化前") + "：生成输入输出辅助函数";
        // 记下用户函数结束的位置。后面追加的内容属于运行库，数据和指令分别统计。
        int runtimeText = mips.text.length(), runtimeData = mips.data.length();
        // 调用点已经记录了要用的输入输出功能。同一种辅助函数即使被调用多次，也只在这里生成一份。
        runtime.emit(mips);
        String helperCode = trace == null ? "" : mips.text.substring(runtimeText);
        // 只要有一处使用全局基址，就把初始化插到启动入口保存的位置。这里虽然最后才写，目标程序却会在调用主函数前先执行它。
        if (usesGlobalBase) mips.text.insert(globalBaseInitialization, "    la $gp, __sysy_global_base\n");
        if (trace != null) trace.prepare(helperCode, mips.data.substring(runtimeData), usesGlobalBase);
        CurrentTranslation = (optimized ? "优化后" : "优化前") + "：整理汇编";
        // 先消除相邻的冗余读写和重复搬运，代码段可能因此缩短。下一步按新的距离判断分支目标是否已经能直接到达。
        if (optimized && !System.getProperty("compiler.peephole", "on").equalsIgnoreCase("off")) {
            LocalPeephole.run(mips.text, trace);
        }
        if (optimized) BranchSimplify.run(mips.text, trace);
        // 分支化简要靠跳转后面的空操作识别指令组合。模拟器不执行延迟槽时，等化简结束再统一去掉空操作。
        if (optimized && !Boolean.getBoolean("compiler.mips.delaySlots")) {
            // 只滤掉单独占一行的空操作，再把剩下的行按原顺序接起来，标签和它指向的第一条有效指令仍然相邻。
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
     * 为传入的全局变量安排静态存储，使程序启动时就能按声明给出的初值访问它。
     * 标量占一个元素，数组占声明的全部元素。
     * 数组中间的零决定后续初值落在哪个下标，必须保留。只有连续的尾零和未给初值的尾部可以合并成一段预留空间。
     * 这样能缩短数据段的文字表示，数组实际占用的字节数、各元素相对位置和下一个对象的起点都不变。
     */
    private void emitGlobal(IrGlobalValue global) {
        IrConstant initializer = global.GetInitializer();
        if (initializer instanceof IrConstantArray array) {
            // 取出单个元素的类型。决定每项宽度的是元素类型，整个数组的大小还要再乘长度。
            IrType elementType = ((IrArrayType) array.GetIrType()).GetElementType();
            List<IrConstant> values = array.GetValues();
            // 能从初值表取出的项数不能超过声明长度。这个数稍后还要扣掉尾部连续的零。
            int count = Math.min(values.size(), array.GetArraySize());
            // 从末尾往前遇到非零值就停。中间的零仍占原来的下标位置，不能一起删掉。
            while (count > 0 && integerConstant(values.get(count - 1)) == 0) {
                count--;
            }
            // 剩下的前缀按原下标收集，字符和整数都先换成数值，输出时再按元素宽度区分。
            List<Integer> data = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                data.add(integerConstant(values.get(i)));
            }
            // 用声明长度减去已写出的项数，尾部省略的零和没有显式初始化的位置都算在里面。
            emitData(global.GetMipsLabel(), sizeOf(elementType), data, array.GetArraySize() - count);
        } else {
            // 普通标量把唯一的初值放进列表，尾部没有额外空间要留。
            emitData(global.GetMipsLabel(), sizeOf(initializer.GetIrType()),
                List.of(integerConstant(initializer)), 0);
        }
    }

    /**
     * 把字符串常量转换成运行时能按地址逐字节读取的序列，并用参数中的标签标出首字节。
     * 源码中表示换行的两个字符只占一个字节，尾部还要另存一个零，让输出例程能判断字符串在哪里结束。
     * 计算后续对象的位置时，必须按实际写入的字节数累计，直接使用源码长度可能把后面的地址算偏。
     */
    private void emitString(IrConstantString constant) {
        String raw = constant.GetStringValue();
        List<Integer> bytes = new ArrayList<>();
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            // 只有反斜杠后面确实还有表示换行的字符时，才一起取走两个字符，避免在串尾多读一位。
            if (ch == '\\' && i + 1 < raw.length() && raw.charAt(i + 1) == 'n') {
                bytes.add((int) '\n');
                // 后一个字符已经和反斜杠一起表示换行，下一轮从它后面继续读。
                i++;
            } else {
                // 普通字符只保留低八位，每个元素恰好对应一个字节。
                bytes.add(ch & 0xff);
            }
        }
        // 末尾再写一个零，输出字符串时读到这个标记就停止。
        bytes.add(0);
        emitData(constant.GetMipsLabel(), 1, bytes, 0);
    }

    /**
     * 同时确定数据对象在汇编中的布局和后端寻址时使用的偏移，保证两者描述的是同一块存储空间。
     * 参数依次给出标签、单个元素的字节数、明确写出的初值和尾部补零的元素数。
     * 整字对象的起点按四字节对齐，前一个对象留下的空隙也算入总长度。每个标签记录对齐后的起点。
     * 这样，后面只凭全局基址和记录的偏移就能访问对象，即使它前面混排了字符、整数和未显式初始化的数组。
     */
    private void emitData(String label, int width, List<Integer> values, int zeroCount) {
        if (width == WORD_BYTES) {
            // 让汇编器把整字对象放到四字节边界，下面还要让编译器记下的偏移跳过同样多的填充字节。
            mips.data.append(".align 2\n");
            // 前一个对象可能只占几个字节。加三再清掉低两位，就和汇编器一样把起点向上对齐到四字节边界。
            dataSize = (dataSize + 3) & ~3L;
        }
        // 先记住当前对象的起点，再把初值和预留空间占用的字节数都加上，得到下一个可用位置。
        dataOffsets.put(label, dataSize);
        // 先把项数扩成更宽的整数，再乘单项宽度，避免统计总字节数时在中途越界。
        dataSize += ((long) values.size() + zeroCount) * width;
        mips.data.append(label).append(":\n");
        // 选择逐字节还是逐整字写初值。每十六项换一行只改变排版，不会在内存里插入空隙。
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
            // 留空指令接收的是字节数，所以尾部的元素个数还要乘一次元素宽度。
            mips.data.append("    .space ").append(zeroCount * width).append('\n');
        }
    }

    /**
     * 把传入函数翻译成一段遵守调用约定的汇编，负责接收实参、保护调用者的现场、执行函数体并交还结果。
     * 先确定哪些中间值常驻寄存器，哪些需要栈槽，再一次性划出整帧。函数内各处因此能用同一栈顶解释偏移。
     * 前四个形参从参数寄存器接收，后续形参沿用调用者预留的槽。
     * 传入位置由参数序号决定，函数内的使用位置由寄存器分配决定。
     * 形参沿用传入寄存器时无需复制。若后面还有调用，
     * 入口就要按分配结果把仍需使用的参数转移到合适的寄存器或栈槽。
     * 跨调用仍要使用的值由分配器安排在保存寄存器或栈中。本函数只备份自己会占用的保存寄存器，退出时归还原值。
     * 各返回点先放好返回值，再共用一个恢复现场的出口。若没有发出改写返回地址的调用，默认省去这对保存和恢复。
     * 删去这对指令仍保留原帧长，已经生成的局部对象和形参偏移就无需重算。
     */
    private void emitFunction(IrFunction function) {
        currentFunction = function.GetIrName();
        CurrentTranslation = (optimized ? "优化后" : "优化前") + " | 函数 " + currentFunction + " | 准备栈帧和函数入口";
        // 这个集合只记录当前函数里能并入条件跳转的比较，开始新函数时清空。
        branchComparisons.clear();
        if (optimized) {
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                List<Instr> instructions = block.GetInstrList();
                // 合并至少需要一条比较和一条分支。块内凑不齐两条指令，就不用再向前取下标。
                if (instructions.size() < 2) continue;
                // 最后一条必须是分支，条件必须来自紧挨着它的那条比较。两者相邻，原操作数就可以留到分支处再读。
                // 还要确认结果只用一次。若别处也要读取这个布尔值，跳过比较就会让那些读取失去来源。
                if (instructions.get(instructions.size() - 1) instanceof BranchInstr branch &&
                    branch.GetCond() instanceof CompareInstr compare &&
                    instructions.get(instructions.size() - 2) == compare &&
                    compare.GetUseList().size() == 1 &&
                    canFuseComparison(compare)) {
                    // 此处只做标记，中间指令还在原来的块里。真正跳过比较并生成合并指令发生在翻译函数体时。
                    branchComparisons.add(compare);
                }
            }
        }
        // 先确定每个值能用哪个寄存器，才知道哪些中间结果需要栈槽、哪些保存寄存器需要备份。
        allocator = optimized ? new RegisterAllocator(function, branchComparisons) : null;
        // 分配表给出哪些值留在寄存器里。栈帧据此只给其余需要保存的中间结果留槽，再安排保存寄存器的备份区。
        frame = new MipsFrame(function, allocator);
        // 局部数组的栈偏移已经确定，现在可以判断哪部分地址计算能留给最后的读写指令。
        indexedBases.clear();
        if (optimized) planIndexedAccesses(function);
        String label = functionLabel(function);
        // 函数名用来区分各自的出口。函数体内所有提前返回的路径都可以跳到同一个标签。
        returnLabel = "__sysy_return_" + label;
        // 记下进入本函数前已经发出多少次带链接的跳转。函数体生成完后看计数增加了多少，就知道返回地址会不会被覆盖。
        int callsBefore = mips.callCount;
        int prologueStart = mips.text.length();
        mips.label(label);
        // 能缓存的递归函数在建立栈帧前先查一次。没有缓存方案的函数直接走普通入口。
        RecursiveMemoization memo = optimized ? RecursiveMemoization.create(function, effects) : null;
        // 先查本组参数有没有算过。命中时栈顶还没有移动，可以带着缓存里的结果直接返回。
        if (memo != null) memo.emitLookup(mips);
        // 栈顶向低地址移动一个帧长，腾出本次调用的空间。原来传进来的栈参数仍在旧栈顶附近。
        mips.addOffset("$sp", "$sp", -frame.size);
        // 暂时把返回地址写进本帧，并记下这段汇编的起止位置。确认函数没有改写返回地址后就能删掉它。
        int returnSaveStart = mips.text.length();
        // 把上一层留下的返回地址保存到本层专用槽。保存指令可能因偏移过大展开成多行，所以记起止位置而不只记一行。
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
                // 用形参对象查分配表。查到的是函数体打算从哪里读这个参数，参数原来从哪里传进来仍由序号决定。
                String register = allocator.registers.get(parameter);
                // 前四项随参数寄存器传入。没有分到长期使用的寄存器时，需要在下次调用覆盖参数之前把值存好。
                // 后面的参数已经在栈里。若没有分到寄存器，就留在原槽，等函数体确实用到时再读。
                if (i < 4) {
                    if (register != null) {
                        // 当形参沿用传入寄存器时，数据已经在正确的位置。只有两个寄存器不同才需要复制。
                        if (!register.equals("$a" + i)) mips.instruction("move", register, "$a" + i);
                    }
                    // 调用者在传出区给前四个参数也预留了空间，因此这里能直接按形参偏移写入，不必再移动栈顶。
                    else mips.memory("sw", "$a" + i, "$sp", frame.offsetOf(parameter));
                } else if (register != null) mips.memory("lw", register, "$sp", frame.offsetOf(parameter));
            }
        }
        // 调整块的排列，让符合条件的循环尾能顺序走到下一次判断。每条边原本要去的目标仍然不变。
        List<IrBasicBlock> blocks = optimized ? BlockLayout.order(function) : function.GetBasicBlocks();
        if (trace != null) trace.frame(function, frame, allocator, blocks, label, mips.text.substring(prologueStart),
            memo != null, optimized && effects.isPure(function));
        for (int blockIndex = 0; blockIndex < blocks.size(); blockIndex++) {
            IrBasicBlock block = blocks.get(blockIndex);
            // 记住汇编里紧接着的块。跳转目标正好是它时，顺序往下执行就能到达。
            nextBlock = blockIndex + 1 < blocks.size() ? blocks.get(blockIndex + 1) : null;
            // 先输出块标签，再按原指令顺序追加汇编。改变基本块的排列不会打乱块内部的运算次序。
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
        // 每个返回点先把结果放进返回值寄存器，再到这里恢复现场。即使有多个返回点，恢复代码也只写一份。
        mips.label(returnLabel);
        // 递归结果要和这次进入函数时的参数配对。趁本层栈帧还在，取回原参数并登记返回值。
        if (memo != null) memo.emitStore(mips, frame);
        // 再调用其他函数会覆盖返回地址，直接执行系统调用则不会。检查本函数实际发出的带链接跳转就能区分这两种情况。
        boolean preserveReturn = !optimized || mips.callCount != callsBefore ||
            System.getProperty("compiler.leafReturn", "on").equalsIgnoreCase("off");
        // 返回地址一直没变时，删掉入口的保存指令，出口也省去恢复。帧长保持不变，已经算好的形参偏移仍然有效。
        if (!preserveReturn) mips.text.delete(returnSaveStart, returnSaveEnd);
        // 先按入口记录的位置取回旧值，最后才把栈顶加回去。提前移动栈顶会让这些偏移指向别处。
        for (var saved : frame.savedOffsets.entrySet()) mips.memory("lw", saved.getKey(), "$sp", saved.getValue());
        if (preserveReturn) mips.memory("lw", "$ra", "$sp", frame.returnAddress);
        // 现场全部取回后再释放本层空间。按恢复好的返回地址跳回调用者，返回值寄存器仍保留着本次计算结果。
        mips.addOffset("$sp", "$sp", frame.size);
        mips.transfer("jr", "$ra");
        if (trace != null) trace.exit(mips.callCount - callsBefore, preserveReturn, memo != null,
            mips.text.substring(epilogueStart - (preserveReturn ? 0 : returnSaveEnd - returnSaveStart)));
    }

    /**
     * 为传入函数确定调用指令和函数定义共用的入口标签，保证调用总能到达对应的函数体。
     * 用户主函数使用独立名字，把程序的主入口留给启动代码。这样主函数仍能像普通函数一样返回，
     * 启动代码在它返回后负责退出，初始化和退出逻辑只需生成一次。
     */
    private static String functionLabel(IrFunction function) {
        return function.IsMainFunction() ? "__sysy_main" : function.GetMipsLabel();
    }

    /**
     * 参数是即将翻译的指令。把它对应的源码行、所属函数、基本块和指令文本合在一起，供调试时查看。
     * 下层取数或写回不会另换指令，所以在这些步骤中暂停仍能认出正在处理哪次计算。
     */
    private void updateCurrentTranslation(Instr instr) {
        // 同一条指令可能来自多行源码。用有序集合去重并按行号排列，找不到时再尝试原语法节点的位置。
        var lines = new java.util.TreeSet<>(utils.CompilerTrace.lines(instr));
        var origin = utils.DebugTrace.OriginOf(instr);
        if (lines.isEmpty() && origin != null && origin.GetTraceLine() > 0) lines.add(origin.GetTraceLine());
        String source = lines.isEmpty() ? "未记录源码位置" : "源码行 " + lines;
        // 部分临时指令可能还没有所属块。此时仍然保留函数名和指令文本，方便定位。
        IrBasicBlock block = instr.GetInBasicBlock();
        CurrentTranslation = (optimized ? "优化后" : "优化前")
            + " | 函数 " + currentFunction
            + " | 基本块 " + (block == null ? "未关联" : block.GetIrName())
            + " | " + source + "\n" + instr.toString().strip();
    }

    /**
     * 根据传入的中间指令选择等价的汇编操作，并确定本条指令产生的值由谁保存。
     * 算术和读取会产生供后面使用的新值，写入改变已有位置的内容，跳转和返回改变接下来执行的位置。
     * 这也解释了为什么中间指令和汇编行数不会一一对应。局部空间在建帧时统一分配，某些读写只涉及同一寄存器，
     * 只供紧邻分支使用的比较可以并入分支，目的块恰好排在后面时还可以直接顺序执行。
     */
    private void emitInstruction(Instr instr) {
        updateCurrentTranslation(instr);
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
                // 先确定写入的数据在哪个寄存器里。计算目标地址时仍要保留这个寄存器里的值。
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
                // 原值和结果如果共用寄存器，这一步无需搬运。真正切掉多余高位发生在下一步保存结果时。
                loadValue(operands.get(0), result);
                saveResult(instr, result);
            }
            case GEP -> emitAddress((GepInstr) instr);
            case JUMP -> {
                // 取出跳转目的块，与实际排在后面的块比较。块的名字或创建顺序都不能说明二者是否相邻。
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

    /**
     * 将一条二元算术指令翻译成计算指令，使后续使用者能从分配的位置取到结果。运算名决定运算种类和符号解释。
     * 常量能直接参与指令时，交给常量运算处理。其余情况分别取得左右操作数所在的寄存器，保留原式的先后顺序。
     * 普通加减乘可以直接写入目标寄存器。除法会同时得到商和余数，
     * 求商从低位专用寄存器取值，求余从高位专用寄存器取值。
     * 结果能原地保留时无需额外搬运，未分到寄存器的结果才需要写回栈槽。
     */
    private void emitArithmetic(AluInstr instr) {
        String op = instr.GetOpName();
        // 常量处理成功时，连结果都已经安置好了，直接结束这条指令的翻译。
        if (optimized && emitConstantArithmetic(instr)) return;
        if (trace != null) trace.step("按寄存器运算生成 " + op
            + (op.endsWith("rem") ? "，取 HI 中的余数" : op.endsWith("div") ? "，取 LO 中的商" : ""));
        // 有符号除法和取余要按原位宽解释正负。取出窄操作数时先把符号位扩展到整个寄存器。
        boolean signed = op.equals("sdiv") || op.equals("srem");
        // 左右各有一个备用寄存器。即使两个数都要从栈里加载，取右值时也不会覆盖刚取出的左值。
        String left = operandRegister(instr.GetUseValueList().get(0), "$t0", signed);
        String right = operandRegister(instr.GetUseValueList().get(1), "$t1", signed);
        // 在生成运算前选定写入位置。如果左值用到这里就结束，结果也可能直接覆盖它原来的寄存器。
        String result = resultRegister(instr);
        switch (op) {
            case "add" -> mips.instruction("addu", result, left, right);
            case "sub" -> mips.instruction("subu", result, left, right);
            case "mul" -> mips.instruction("mul", result, left, right);
            case "sdiv", "srem", "udiv", "urem" -> {
                // 有符号和无符号除法对最高位的解释不同。一次除法同时产生两个独立结果，低位寄存器放商，高位寄存器放余数。
                mips.instruction(signed ? "div" : "divu", left, right);
                mips.instruction(op.endsWith("rem") ? "mfhi" : "mflo", result);
            }
            default -> throw new IllegalArgumentException("Unknown IR arithmetic operation: " + op);
        }
        // 此时结果已经算出。若还要截断、搬到另一个寄存器或写入栈槽，都在保存阶段完成。
        saveResult(instr, result);
    }

    /**
     * 根据传入指令中已知的操作数选择代价较低的运算形式。即使另一个操作数只能在运行时取得，也能提前选好算法。
     * 加减常数可以合并为带立即数的加法，判断能否编码时看实际要加的数。乘常数则尝试移位或移位配合一次加减。
     * 三十二位无符号数除以二的幂可直接右移，取余可保留低位。有符号除法还要保证商向零取整。
     * 返回真表示已经生成完整运算并安置了结果，外层无需再算一次。返回假时由外层沿用原操作数顺序生成通用运算。
     */
    private boolean emitConstantArithmetic(AluInstr instr) {
        String op = instr.GetOpName();
        IrValue left = instr.GetUseValueList().get(0), right = instr.GetUseValueList().get(1);
        // 只交换本方法里的两个引用，让常量尽量出现在右边。加法和乘法可以交换，减法和除法交换后会改变结果。
        if (IrSupport.isNumber(left) && (op.equals("add") || op.equals("mul"))) {
            IrValue swap = left; left = right; right = swap;
        }
        // 右边的值要到运行时才知道，编译器就没法在这里算好移位量或立即数。
        if (!IrSupport.isNumber(right)) return false;
        // 带符号的运算先按常量原来的位宽还原正负，避免把最高位为一的窄整数当成较大的正数。
        int value = op.startsWith("s") ? IrSupport.signedNumber(right) : integerConstant(right);
        // 无符号数除以二的幂，逻辑右移就能得到商。除数末尾有几个零，就右移几位。
        // 取余只保留移出去的低位。掩码是除数减一，放不进十六位时先把它装入寄存器。
        if ((op.equals("udiv") || op.equals("urem")) && value != 0 &&
            (value & (value - 1)) == 0 && instr.GetIrType().IsInt32Type()) {
            // 前面的判断用原数与原数减一做按位与，清掉最低的一个一。非零数清掉这一位就变成零，说明它恰好是二的幂。
            String source = operandRegister(left, "$t0", false), result = resultRegister(instr);
            if (trace != null) trace.step("BackEnd.emitConstantArithmetic", "无符号二次幂" + (op.equals("udiv")
                ? "除法，逻辑右移 " + Integer.numberOfTrailingZeros(value) + " 位" : "取余，掩码 " + (value - 1)));
            if (op.equals("udiv")) mips.instruction("srl", result, source, Integer.toString(Integer.numberOfTrailingZeros(value)));
            else if (Integer.compareUnsigned(value - 1, 65535) <= 0) mips.instruction("andi", result, source, Integer.toString(value - 1));
            else {
                // 掩码超过无符号十六位时不能直接写进按位与指令，先用另一个寄存器装下整个掩码。
                mips.immediate("$t1", value - 1);
                mips.instruction("and", result, source, "$t1");
            }
            saveResult(instr, result);
            return true;
        // 有符号除法要向零取整。负数直接算术右移会向下取整，所以交给常量除法处理取整差异。
        } else if ((op.equals("sdiv") || op.equals("srem")) && value != 0 && instr.GetIrType().IsInt32Type()) {
            // 常量除法内部反复改写零号临时寄存器。即使被除数已经在别处，也先复制过来，保留原位置的内容。
            loadValue(left, "$t0");
            if (trace != null) {
                long magnitude = Math.abs((long) value);
                trace.step("BackEnd.emitConstantArithmetic → ConstantArithmetic.divide", "除数 " + value + "，"
                    + (magnitude == 1 ? "取原值或相反数" : (magnitude & (magnitude - 1)) == 0
                        ? "对负数加偏置 " + (magnitude - 1) + " 再算术右移 " + Long.numberOfTrailingZeros(magnitude) + " 位"
                        : "乘预先算出的常量取高 32 位，按移位和符号修正商")
                    + (op.equals("srem") ? "，余数 = 原被除数 − 商 × 除数" : ""));
            }
            ConstantArithmetic.divide(mips, value, op.equals("srem"));
        } else if (op.equals("mul")) {
            // 乘法的源和目标都可以指定。被乘数已经在寄存器里，就直接从原位置读取。
            String source = operandRegister(left, "$t0", false);
            String result = resultRegister(instr);
            // 先转成更宽的整数再取绝对值，最小的三十二位整数取反后也能放得下。
            long magnitude = Math.abs((long) value);
            if (trace != null) trace.step("BackEnd.emitConstantArithmetic", "常量乘法，乘数 " + value + "，输入 " + source + "，结果 " + result);
            if (value == 0) mips.instruction("move", result, "$zero");
            // 乘数的绝对值是二的幂时，左移就能算出乘积。乘数为负再用零减去结果。
            // 其余乘数先试移位配合加减，凑不出来再用乘法指令。
            else if ((magnitude & (magnitude - 1)) == 0) {
                // 唯一的一位后面有几个零，就相当于把一向左移了几位，这也是被乘数要左移的位数。
                int shift = Long.numberOfTrailingZeros(magnitude);
                if (trace != null) trace.step("BackEnd.emitConstantArithmetic", "绝对值为 2 的 " + shift + " 次幂，左移 " + shift + " 位" + (value < 0 ? "，再取负" : ""));
                // 移位量为零表示乘数的绝对值是一。源和目标相同时连复制也省去，负号留到下一步单独处理。
                if (shift == 0) {
                    if (!result.equals(source)) mips.instruction("move", result, source);
                } else mips.instruction("sll", result, source, Integer.toString(shift));
                if (value < 0) mips.instruction("subu", result, "$zero", result);
            } else if (!ConstantArithmetic.multiplySmall(mips, source, result, value)) {
                // 移位配合一次加减也凑不出这个乘数时，把常量装进另一个寄存器，执行普通乘法。
                mips.immediate("$t1", value);
                mips.instruction("mul", result, source, "$t1");
                if (trace != null) trace.step("BackEnd.emitConstantArithmetic", "装常数到 $t1 后执行 mul");
            } else if (trace != null) trace.step("ConstantArithmetic.multiplySmall", "用移位与加减组合乘数 " + value);
            saveResult(instr, result);
            return true;
        // 减常数改成加它的相反数。先扩成更宽的整数再取负，即使减数是最小整数也不会因为溢出而误判立即数范围。
        } else if ((op.equals("add") || op.equals("sub")) &&
            (op.equals("sub") ? -(long) value : value) >= Short.MIN_VALUE &&
            (op.equals("sub") ? -(long) value : value) <= Short.MAX_VALUE) {
            String source = operandRegister(left, "$t0", false);
            String result = resultRegister(instr);
            if (trace != null) trace.step("BackEnd.emitConstantArithmetic", "将加减转为带符号立即数加法，立即数 " + (op.equals("sub") ? -value : value));
            // 到这里已经确认真正要加的数能放进指令。用一次带立即数的加法同时处理加常数和减常数。
            mips.addOffset(result, source, op.equals("sub") ? -value : value);
            saveResult(instr, result);
            return true;
        } else return false;
        // 有符号常量除法和取余把结果留在第一个临时寄存器里，走到这里再按分配结果保存。
        saveResult(instr, "$t0");
        return true;
    }

    /**
     * 为传入的比较指令生成能被后续计算读取的布尔值。条件成立时得到一，否则得到零。
     * 相等关系可直接判断，大小关系可以归结为小于。
     * 交换两个操作数能表示大于，把严格比较的结果取反能表示带等号的关系。
     * 比较同一组位时，按有符号数还是无符号数解释会影响大小顺序，因此必须按原比较种类选指令。
     * 这里产生的零或一已有确定的位宽，保存时可以省掉额外的低位掩码。
     */
    private void emitCompare(CompareInstr instr) {
        if (optimized && emitImmediateCompare(instr)) return;
        CompareInstr.CompareOp op = instr.GetCompareOp();
        // 有符号大小比较要先还原窄操作数的符号。相等和不等直接比较位模式，无符号大小比较按非负数解释。
        boolean signed = switch (op) {
            case SGT, SGE, SLT, SLE -> true;
            default -> false;
        };
        String left = operandRegister(instr.GetUseValueList().get(0), "$t0", signed);
        String right = operandRegister(instr.GetUseValueList().get(1), "$t1", signed);
        String result = resultRegister(instr);
        // 有符号比较把最高位看成符号，无符号比较把它当成数值的一部分。下面两组大小关系共用这个选择。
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
     * 把传入的有符号大小比较改写成与立即数的比较，省去单独装载常量以及占用一个输入寄存器的开销。
     * 整数小于等于某个数，等价于小于这个数加一。大于和大于等于也能借用小于判断，再对零或一取反。
     * 常量原本在左边时先调换关系方向。能否用立即数要看变换后的界限，原常量能放下并不保证加一后仍能放下。
     * 成功时保存比较结果并返回真。界限超出有符号十六位或关系不适用时返回假，保留普通比较的处理机会。
     */
    private boolean emitImmediateCompare(CompareInstr instr) {
        IrValue left = instr.GetUseValueList().get(0), right = instr.GetUseValueList().get(1);
        CompareInstr.CompareOp op = instr.GetCompareOp();
        // 常量在左边时，交换操作数的同时翻转大小关系，仍然比较原来的两个数。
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
        // 先用更宽的整数存阈值。后面即使给最大的三十二位整数加一，也不会在检查范围之前变成负数。
        long threshold = IrSupport.signedNumber(right);
        switch (op) {
            case SLT -> invert = false;
            case SGE -> invert = true;
            // 整数小于等于边界，等价于严格小于下一个整数。大于边界再把这个判断取反。
            case SLE -> { threshold++; invert = false; }
            case SGT -> { threshold++; invert = true; }
            default -> { return false; }
        }
        // 比较指令能存的是调整后的有符号十六位数，所以范围检查必须放在加一之后。
        if (threshold < Short.MIN_VALUE || threshold > Short.MAX_VALUE) return false;
        String source = operandRegister(left, "$t0", true), result = resultRegister(instr);
        if (trace != null) trace.step("BackEnd.emitImmediateCompare", "按小于 " + threshold + " 比较" + (invert ? "，结果异或 1 取反" : ""));
        mips.instruction("slti", result, source, Long.toString(threshold));
        // 比较结果只可能是零和一，异或一就把这两个值互换。随后按普通结果的去向保存。
        if (invert) mips.instruction("xori", result, result, "1");
        saveResult(instr, result);
        return true;
    }

    /**
     * 判断传入的比较关系能否交给分支直接处理。调用处已确认比较和分支相邻，并且这个分支是比较结果唯一的使用者。
     * 合并后不必单独保存布尔值。相等关系和与零的有符号比较可直接跳转，其他大小关系可以临时比较后立即判断。
     * 如果还有其他指令要读这个结果，就必须保留产生零或一的指令，不能仅凭比较关系决定省略它。
     */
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
     * 为当前运算找出可直接读取操作数的寄存器，尽量避免为了统一取数位置而复制数据。
     * 参数依次是要读的值、可借用的临时寄存器和是否按有符号数解释。返回的名字才是随后汇编实际读取的位置。
     * 已有寄存器中的值通常可以直接使用。常量零可以读零寄存器，位于全局区起点的地址可以直接读全局基址。
     * 从栈取数、重建地址或扩展符号时才借用临时位置。扩展只修改副本，后面仍可按原位宽使用同一份数据。
     */
    private String operandRegister(IrValue value, String scratch, boolean signed) {
        // 有符号运算要看原位宽的最高位。三十二位值已经占满寄存器，只有一位和八位的值需要把符号补到高位。
        boolean needsExtension = signed && (value.GetIrType().IsInt8Type() || value.GetIrType().IsInt1Type());
        // 先尝试把指针写成固定起点加偏移，再换算到全局基址。这里求的是指针值，尚未读取它指向的内容。
        Integer offset = globalOffset(frame.constantAddress(value));
        // 全局地址相对起点的偏移为零时，基址寄存器本身就给出了所需地址。
        if (offset != null && offset == 0) return "$gp";
        // 能直接查分配表还要满足两个条件。值无需改写高位，而且当前没有可直接算出的固定地址。
        // 局部标量即使分到了寄存器，里面放的也是标量内容。取这个对象的地址仍要从栈顶和偏移算起。
        if (optimized && !needsExtension && frame.constantAddress(value) == null) {
            // 用产生这个值的中间对象查表。查到就把名字交给下一条汇编，原寄存器的内容和备用寄存器都不变。
            String register = allocator.registers.get(value);
            if (register != null) return register;
            // 常量零可以直接读恒为零的专用寄存器，不必再生成一条装入常数的指令。
            if (IrSupport.isNumber(value) && integerConstant(value) == 0) return "$zero";
        }
        // 走到这里才需要把值送进备用寄存器。若还要扩展符号，只改这份副本，后面按原位宽读取时仍能拿到原值。
        loadValue(value, scratch);
        if (needsExtension) signExtend(value.GetIrType(), scratch);
        return scratch;
    }

    /**
     * 为即将产生结果的指令选定汇编的写入位置。参数中的指令对象同时代表它定义的中间值，可据此查询分配表。
     * 直接写到分配好的寄存器能省掉结果搬运。旧操作数在此处最后一次被读时，结果也可能复用它的位置。
     * 没有分到寄存器时先用零号临时寄存器接收，再由保存步骤写栈。临时借用只在本次计算期间有效。
     */
    private String resultRegister(Instr instr) {
        return optimized ? allocator.registers.getOrDefault(instr, "$t0") : "$t0";
    }

    /**
     * 在翻译函数前找出能把数组基址中的固定偏移并入读写指令的动态下标访问。
     * 地址可以拆成基址、随下标变化的字节位移和固定偏移。
     * 前两部分在取址时相加，最后一部分借用访存指令的偏移字段。
     * 只有偏移能够编码，并且这个指针的所有用途都是直接读写它指向的位置，才能让寄存器暂时只保存部分地址。
     * 如果指针还要作为实参或被存到别处，使用者必须拿到完整地址，此时保留通常的取址方式。
     */
    private void planIndexedAccesses(IrFunction function) {
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 常量下标可以直接折进地址。这里专门找下标需要在运行时才知道的取址指令。
                if (!(instr instanceof GepInstr gep) || IrSupport.isNumber(gep.GetUseValueList().get(1))) continue;
                // 先看数组起点能否写成已知基址加常量。基址本身还得从形参取，或者根本没有后续访问时，就不做拆分。
                MipsFrame.Address base = frame.constantAddress(gep.GetUseValueList().get(0));
                if (base == null || gep.GetUseList().isEmpty()) continue;
                // 必须检查每个使用位置。读取和作为写入的目的地址时，最后一条访存都可以补上固定偏移。
                // 写入的第二项才是目的地址。如果指针本身作为数据被保存或传给其他函数，对方看不到这里留下的偏移，必须先算完整。
                boolean direct = gep.GetUseList().stream().allMatch(use ->
                    use.GetUser() instanceof LoadInstr ||
                    (use.GetUser() instanceof StoreInstr store && store.GetUseValueList().get(1) == gep));
                if (!direct) continue;
                // 局部数组从栈顶算起，全局数组从数据区起点算起。只有固定偏移放得进访存指令，才记下这套拆分方式。
                if (base.label() == null) {
                    int offset = base.offset();
                    if (offset >= Short.MIN_VALUE && offset <= Short.MAX_VALUE)
                        // 表里的键是这次取址指令。后面算地址和实际读写时都按同一个对象查，避免加重或漏掉固定部分。
                        indexedBases.put(gep, new IndexedBase("$sp", offset));
                } else {
                    // 全局数组还要把标签离数据区起点的距离算进去，只有总偏移能编码时才能沿用全局基址。
                    Integer offset = globalOffset(base);
                    if (offset != null) indexedBases.put(gep, new IndexedBase("$gp", offset));
                }
            }
        }
    }

    /**
     * 求出数组元素所在的位置，供后续读写或传递指针使用。传入指令的两个操作数分别是起始指针和元素下标。
     * 下标以元素为单位，地址以字节为单位，所以元素地址等于起始地址加上下标乘元素宽度。
     * 整数数组的下标左移两位即可得到位移，字符数组的下标本身就是位移。
     * 基址相同时，元素宽度决定相邻元素相隔多远。
     * 整段地址可静态确定时，后续读写直接使用固定位置。只推迟了固定偏移时，最后一条读写指令负责补上这部分。
     */
    private void emitAddress(GepInstr instr) {
        // 能从固定起点和常量下标算出相对地址时，后续读写可直接带上偏移，这里无需另存一份指针。
        if (frame.constantAddress(instr) != null) {
            return;
        }
        IrValue base = instr.GetUseValueList().get(0);
        IrValue index = instr.GetUseValueList().get(1);
        // 查看前面是否为本次取址安排了拆分。若有，取表里的起点寄存器，暂时不加数组自身的固定偏移。
        IndexedBase indexed = indexedBases.get(instr);
        if (trace != null && indexed != null) trace.indexed(indexed.register(), indexed.displacement());
        // 数组形参要先取出传进来的首地址。已经拆过固定偏移的数组，直接用栈顶或全局基址参与加法。
        String pointer = indexed == null ? operandRegister(base, "$t0", false) : indexed.register();
        String result = resultRegister(instr);
        // 数组指针自身占一个字，但相邻元素隔多远由所指元素的类型决定，所以先取元素类型再算宽度。
        int width = sizeOf(GepInstr.GetTargetType(base));
        // 首地址即使要等运行时才知道，常量下标乘元素宽度仍然可以在编译时算好。
        if (optimized && IrSupport.isNumber(index)) {
            if (trace != null) trace.step("基址 " + pointer + " 加常量字节偏移 " + IrSupport.signedNumber(index) * width);
            // 下标按原位宽解释正负再乘元素宽度。这里只剩基址需要在运行时取得，加上算好的常量就得到完整地址。
            mips.addOffset(result, pointer, IrSupport.signedNumber(index) * width);
            saveResult(instr, result);
            return;
        }
        // 下标可能正在别的寄存器里。把实际读取位置记下来，接下来转换为字节数时不要把原下标一起改掉。
        String offset = operandRegister(index, "$t1", true);
        if (trace != null) trace.step("动态下标取自 " + offset + (width == 4 ? "，左移 2 位" : width == 1 ? "，按字节使用" : "，乘 " + width)
            + "，再与 " + pointer + " 相加");
        // 下标表示第几个元素。整型每项占四个字节，左移两位就得到字节位移。字符每项一个字节，直接用原下标。
        if (width == WORD_BYTES) {
            mips.instruction("sll", "$t1", offset, "2");
            // 从这里起，加到基址上的量已经是字节数，所以后面的加法改读移位结果。
            offset = "$t1";
        } else if (width != 1) {
            // 其他宽度不能直接照搬整型的移位量。装入实际宽度再乘，把乘积作为字节位移。
            mips.immediate("$t2", width);
            mips.instruction("mul", "$t1", offset, "$t2");
            offset = "$t1";
        }
        // 普通指针到这里已经算完整了。拆过的地址还差固定偏移，最后读写时再补上。
        mips.instruction("addu", result, pointer, offset);
        saveResult(instr, result);
    }

    /**
     * 把一个具有真假两个出口的条件分支落实为实际的跳转路径。传入指令给出条件和两个目标基本块。
     * 条件已有布尔值时判断它是否为零。比较只为这次跳转服务时，
     * 可以直接比较两个操作数，或利用专门判断正负的分支。
     * 真假目标的含义由中间代码确定，汇编中的排列决定哪条路径可以顺序执行。
     * 必要时反转判断方向，让相邻目标少一次跳转。
     * 目标较远时先让条件分支到附近的标签，再用无条件跳转到真正的目的地。
     */
    private void emitBranch(BranchInstr instr) {
        // 既要确认条件来自比较，也要在本函数的待合并集合里找到它。单独算过的比较直接在下面读布尔结果。
        if (instr.GetCond() instanceof CompareInstr compare && branchComparisons.contains(compare)) {
            if (trace != null) trace.step("比较与分支融合，直接使用 " + compare.toString().strip());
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
                // 有符号大小比较的一边为零时，只要检查另一边的正负和是否等于零，就能决定往哪跳。
                IrValue left = compare.GetUseValueList().get(0), right = compare.GetUseValueList().get(1);
                // 关系左边是零时，换到右边要同时反转大小关系。接下来只检查另一个操作数的正负和是否为零。
                boolean reversed = IrSupport.isNumber(left) && integerConstant(left) == 0;
                String source = operandRegister(reversed ? right : left, "$t0", true);
                // 从四种关系中选出直接检查源寄存器的跳转，比较中没有显式出现的零由指令本身表示。
                String op = switch (compare.GetCompareOp()) {
                    // 零在左侧时，小于零和大于零互换，小于等于零和大于等于零也互换。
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
        // 前面的分支都在拿到原比较后直接返回。走到这里说明条件值已经单独算好，先找到装着它的寄存器。
        String condition = operandRegister(instr.GetCond(), "$t0", false);
        if (optimized) {
            // 真块紧接当前块。条件非零就越过跳往假块的那条指令，零则直接执行那条跳转。
            if (instr.GetTrueBlock() == nextBlock) {
                // 每个分支生成独立的近处标签。条件跳转只需越过一条无条件跳转，后者负责跳到可能较远的目标。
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
        // 条件为零时从这里继续，执行最后一次跳转。非零路径已经在上面跳走，所以不会再进入假块。
        mips.label(falsePath);
        mips.transfer("j", instr.GetFalseBlock().GetIrName());
    }

    /**
     * 将分支和它依赖的大小比较合在一起，利用跳转方向表达大于、等于边界等不同关系。
     * 第一个参数提供真假去向，第二个参数提供比较关系和操作数。能用常量界限时直接比较，否则在寄存器间判断大小。
     * 小于比较只产生一个临时的零或一。原条件若是大于等于，检查结果是否为零就够了，省去了先翻转再判断的指令。
     */
    private void emitRelationalBranch(BranchInstr branch, CompareInstr compare) {
        IrValue left = compare.GetUseValueList().get(0), right = compare.GetUseValueList().get(1);
        CompareInstr.CompareOp op = compare.GetCompareOp();
        // 取出原来的左右值之后，先看最高位要当符号还是普通数位。这会同时影响取数和选用哪种小于指令。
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
            // 调整后还能放进有符号十六位才用立即数。超出范围就保留原操作数，改用下面的双寄存器比较。
            if (threshold >= Short.MIN_VALUE && threshold <= Short.MAX_VALUE) {
                String source = operandRegister(left, "$t0", true);
                if (trace != null) trace.helper("BackEnd.emitRelationalBranch",
                    "用 `slti` 判断 " + source + " 是否小于 " + threshold + "，比较结果暂存于 `$t2`。");
                mips.instruction("slti", "$t2", source, Long.toString(threshold));
                // 大于等于恰好是小于的反面，大于则是小于下一个整数的反面。这两种关系都在临时结果为零时成立。
                boolean invert = op == CompareInstr.CompareOp.SGE || op == CompareInstr.CompareOp.SGT;
                emitFusedBranch(branch, invert ? "beq" : "bne", "$t2", "$zero");
                return;
            }
        }
        // 常数不能直接编码或两边都随运行变化时，分别取出两个操作数，需要符号扩展的在取数时完成。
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
        if (trace != null) trace.helper("BackEnd.emitRelationalBranch", "用 " + (signed ? "`slt`" : "`sltu`")
            + " 比较 " + (reverse ? rhs + " < " + lhs : lhs + " < " + rhs) + "，结果暂存于 `$t2`。");
        // 二号临时寄存器里的零或一只给下一条跳转使用，比较没有其他使用者，不需要为它另写栈槽。
        mips.instruction(signed ? "slt" : "sltu", "$t2", reverse ? rhs : lhs, reverse ? lhs : rhs);
        emitFusedBranch(branch, invert ? "beq" : "bne", "$t2", "$zero");
    }

    /**
     * 为已经选好判断方式的分支安排两条实际路径，兼顾顺序执行和条件跳转的距离限制。
     * 第一个参数给出真假目标，第二个参数表示条件为真时的跳转操作，
     * 后两个是被比较的寄存器。只判断正负时只需一个来源。
     * 若真分支紧邻当前位置，条件成立时越过通往假分支的跳转即可。
     * 其他布局可以反转条件，优先安排通往真分支的跳转。
     * 先借附近标签保证条件分支可达，待汇编布局确定后，距离合适的组合还可以缩成一条直接分支。
     */
    private void emitFusedBranch(BranchInstr branch, String operation, String left, String right) {
        // 这个局部标签紧跟在无条件跳转之后。跳到这里相当于越过那条跳转，继续向下执行。
        String label = "__sysy_branch_" + nextBranchId++;
        boolean trueFallsThrough = branch.GetTrueBlock() == nextBlock;
        // 真块就在后面时，条件成立就越过通往假块的跳转。否则反过来，条件不成立才越过通往真块的跳转。
        String op = trueFallsThrough ? operation : BranchSimplify.inverse(operation);
        if (trace != null) trace.step("BackEnd.emitFusedBranch", (trueFallsThrough ? "真分支顺序落入" : "反转跳转条件")
            + "，使用 " + op + " 到临时标签 " + label);
        // 按实际需要的操作数个数输出。单寄存器判断已经把和零比较的含义写在操作码里。
        if (right == null) mips.transfer(op, left, label);
        else mips.transfer(op, left, right, label);
        // 执行到这条指令，说明前面的条件跳转没有发生。此时要去的是另一条路径。
        mips.transfer("j", (trueFallsThrough ? branch.GetFalseBlock() : branch.GetTrueBlock()).GetIrName());
        mips.label(label);
        // 两个块都不相邻时，越过真路径跳转还到不了假块，所以在局部标签后补上到假块的跳转。
        if (!trueFallsThrough && branch.GetFalseBlock() != nextBlock) mips.transfer("j", branch.GetFalseBlock().GetIrName());
    }

    /**
     * 完成一次函数调用中的参数传递、控制权转移和返回值接收。传入指令给出目标函数及按形参顺序排列的实参。
     * 前四项放入参数寄存器，后面的项按从零开始的序号乘四写入调用者的传参区。前四项也占有对应的预留位置。
     * 调用者以当前栈顶为起点写入栈参数。被调用者建帧后，新栈顶加上自身帧长就是调用者原来的栈顶。
     * 因此双方使用的偏移相差一个被调函数的帧长，实际访问的是同一地址。栈中的实参可以原地保留，等用到时再读。
     * 普通调用会改写返回地址，跨调用仍活跃的旧值已由分配器安排在保存寄存器或栈中，
     * 因此这里不必逐个备份临时寄存器。
     * 有返回值时，从约定的返回值寄存器取出结果，再放到这条指令对应的位置，避免后续调用覆盖它。
     */
    private void emitCall(CallInstr instr) {
        List<IrValue> args = instr.GetParamList();
        // 先按函数名识别运行库操作。它们有各自的输入输出实现，处理完就返回，避免再发一次普通调用。
        Builtin builtin = Builtin.forFunction(instr.GetTargetFunction().GetIrName());
        if (builtin != null) {
            emitBuiltin(instr, builtin, args);
            return;
        }
        if (trace != null) {
            trace.arguments(args, false);
            trace.step("jal " + functionLabel(instr.GetTargetFunction()) + "，返回地址进入 $ra");
        }
        // 前四个实参依次送入参数寄存器，其余写进本帧的传出区。数组传的是首地址，也只占一个字。
        for (int i = 0; i < args.size(); i++) {
            // 前四项的目的寄存器由参数序号固定。即使源值在其他寄存器里也要送到这里，被调函数才知道从哪里接。
            if (optimized && i < 4) loadValue(args.get(i), "$a" + i);
            else {
                // 栈写入指令的数据要来自寄存器，所以先把常量、地址或已有的值统一放进零号临时寄存器。
                loadValue(args.get(i), "$t0");
                // 每个实参占一个字，偏移等于从零开始的序号乘四。前四项也留着槽，所以第五项写在当前栈顶上方十六字节。
                // 被调用者建帧后，旧栈顶等于新栈顶加帧长。它给同一个参数查出的偏移就比这里多一个帧长。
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
     * 在输入输出指令和目标机提供的服务之间转换参数与结果。
     * 三个参数分别给出原指令、操作种类以及要传递的值或地址。
     * 整数输出和可以直接输出的常量串能使用系统调用。需要逐字节处理或解释输入格式的操作交给共享的运行库。
     * 两条路径对现场的影响不同。跳到辅助函数会改写返回地址，
     * 直接系统调用不会，因此函数是否需要备份返回地址也可能不同。
     */
    private void emitBuiltin(Instr instr, Builtin builtin, List<IrValue> args) {
        if (trace != null) trace.arguments(args, true);
        for (int i = 0; i < args.size(); i++) {
            // 传入字符串时这里送出首地址，运行库随后才沿地址逐字节访问。普通数值则直接放在相应的参数寄存器里。
            loadValue(args.get(i), "$a" + i);
        }
        // 确认是可直接输出的常量串后，把服务号四放进返回值寄存器，系统调用从第一个参数寄存器取得串首地址。
        if (optimized && builtin == Builtin.PUT_STRING && asciiString(args.get(0))) {
            mips.immediate("$v0", 4);
            mips.instruction("syscall");
            if (trace != null) trace.step("BackEnd.asciiString", "确认字符串全部为 ASCII，输出时可直接用 4 号系统调用");
        } else {
            if (trace != null) trace.step("MipsRuntime.call", builtin == Builtin.PUT_INT
                ? "将 `$v0` 设为 1，使用 `syscall` 输出整数" : "登记所需的运行库例程，并用 `jal` 跳转到 " + builtin.label);
            // 其余操作交给运行库选择实现。真正需要辅助函数时，调用点先跳向标签，函数体在全部用户代码之后统一补齐。
            runtime.call(mips, builtin);
        }
        if (instr.DefValue()) {
            // 读入值也从返回值寄存器传回来，和普通函数返回值一样要转到这条指令自己的位置。
            saveResult(instr, "$v0");
        }
    }

    /**
     * 判断传入指针指向的字符串能否安全使用系统提供的字符串输出，省去运行库扫描长度和按字节写出的过程。
     * 只有能追溯到常量串首地址，并且整串字符都落在七位编码范围内，才返回真。
     * 变量缓冲区的内容可能已经改变，非零偏移还会改变输出起点。
     * 无法由常量证明时就让通用例程按内存中的实际内容输出。
     */
    private boolean asciiString(IrValue pointer) {
        while (pointer instanceof GepInstr gep) {
            // 零下标只改变指针的表示，起始字节没变，可以退回上一层基址继续检查。
            if (!IrSupport.isNumber(gep.GetUseValueList().get(1)) || integerConstant(gep.GetUseValueList().get(1)) != 0) return false;
            pointer = gep.GetUseValueList().get(0);
        }
        if (!(pointer instanceof IrConstantString string)) return false;
        return string.GetStringValue().chars().allMatch(c -> c < 128);
    }

    /**
     * 把传入的专用输入输出指令归入对应的内置操作，使它和按函数名识别的调用共用同一套传参与返回规则。
     * 整数、字符和字符串的首地址都可能只占一个寄存器。选择输出方式必须依据指令种类，单看参数个数无法区分。
     * 返回的操作种类决定是直接使用系统服务，还是跳到相应的运行库入口。
     */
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
        // 到这里说明出现了还没有对应实现的输入输出指令，保留具体类名方便定位缺少的分支。
        throw new IllegalArgumentException("Unknown IR I/O instruction: " + instr.getClass().getName());
    }

    /**
     * 保证第一个参数代表的值在下一步能从第二个参数指定的寄存器读到。
     * 传实参、交还返回值和使用固定临时位置时都需要这个保证。
     * 地址值要根据对象起点和字节偏移算出，普通数据则按来源选择装入常量、寄存器复制或从栈槽读回。
     * 当参数是数组指针时，要传递的是数组的起始地址。沿这个地址再读一次，就会把数组首元素误当成指针。
     * 源值恰好位于要求的位置时，不需要生成任何汇编。
     */
    private void loadValue(IrValue value, String register) {
        if (trace != null) trace.load(value, register);
        // 先检查固定地址。取一个局部对象的地址，要把偏移加到栈顶上。若直接按这个偏移读内存，得到的就成了对象内容。
        MipsFrame.Address address = frame.constantAddress(value);
        if (address != null) {
            Integer offset = globalOffset(address);
            if (offset != null) {
                // 全局基址到对象起点、对象起点到元素这两段距离已经合并，做一次加法就能取到地址。
                mips.addOffset(register, "$gp", offset);
            } else if (address.label() == null) {
                // 没有全局标签说明对象在当前栈帧里，栈顶加上已经确定的字节偏移就是运行时地址。
                mips.addOffset(register, "$sp", address.offset());
            } else {
                // 全局偏移放不进指令时，先按标签取得对象起点。标签已经包含对象在数据区的位置，只需再补对象内部的位移。
                mips.instruction("la", register, address.label());
                if (address.offset() != 0) {
                    mips.addOffset(register, register, address.offset());
                }
            }
        } else if (value instanceof IrConstantInt || value instanceof IrConstantChar) {
            // 数字和字符常量的位模式在编译时就知道，可以直接装入指定寄存器，无需查询栈帧。
            mips.immediate(register, integerConstant(value));
        } else if (optimized && allocator.registers.containsKey(value)) {
            // 原值已经在寄存器里。只有指定的目标不同，才需要复制一次。
            String source = allocator.registers.get(value);
            if (!source.equals(register)) mips.instruction("move", register, source);
        } else {
            // 没有分到寄存器的中间结果在产生时按一个字写入栈槽。这里按同一偏移读回，窄值的高位在保存时已经处理过。
            // 形参的偏移已经包含本帧长度，即使槽在上一层，也能以当前栈顶为基址读取。
            mips.memory("lw", register, "$sp", frame.offsetOf(value));
        }
    }

    /**
     * 把对某一存储位置的读写落实为寄存器传值或实际访存。
     * 三个参数依次指定操作及宽度、传输数据的寄存器和目标地址。
     * 对外没有暴露地址的局部标量可以用寄存器保存当前内容。
     * 读取和写入只改变数据传送方向，两端同址时整字复制可以省略。
     * 对于仍在内存中的对象，局部量以栈顶为起点，全局量可用全局基址，动态指针则在运行时确定起点。
     * 一次源程序访问有时会出现两次读内存。前一次从栈槽取回指针，后一次才沿指针读出所需的数据。
     */
    private void accessMemory(String op, String register, IrValue pointer) {
        // 独立标量的地址没有传出去，其他指针就不能绕过这里修改它。分到寄存器时，里面保存的是该变量当前的内容。
        if (optimized && allocator.slots.contains(pointer) && allocator.registers.containsKey(pointer)) {
            String allocated = allocator.registers.get(pointer);
            if (trace != null) trace.step("标量槽已分配 " + allocated + "，用寄存器读写代替 " + op
                + (op.equals("sb") ? "，只保留低 8 位" : allocated.equals(register) ? "，源和目标相同，省去 move" : ""));
            // 写入时分配给变量的寄存器是目的地，读取时它是数据来源。两个位置相同的整字复制可以省掉。
            if (op.equals("sw") || op.equals("sb")) {
                // 字节写入只留下低八位。寄存器搬运会复制全部位，所以要用掩码模拟写一个字节再补零读出的效果。
                if (op.equals("sb")) mips.instruction("andi", allocated, register, "255");
                else if (!allocated.equals(register)) mips.instruction("move", allocated, register);
            } else if (!allocated.equals(register)) mips.instruction("move", register, allocated);
            return;
        }
        // 先把多层常量下标合成相对起点的偏移，再看能不能直接写成全局基址或栈顶加偏移的访存形式。
        MipsFrame.Address address = frame.constantAddress(pointer);
        Integer offset = globalOffset(address);
        if (offset != null) {
            if (trace != null) trace.step(op + " 使用全局基址 " + offset + "($gp)，数据寄存器 " + register);
            mips.memory(op, register, "$gp", offset);
        } else if (address != null && address.label() == null) {
            if (trace != null) trace.step(op + " 访问栈地址 " + address.offset() + "($sp)，数据寄存器 " + register);
            mips.memory(op, register, "$sp", address.offset());
        } else {
            // 这里先取得指针寄存器，再沿指针读写。若指针本身保存在栈里，第一次读栈拿到的是地址，第二次访存才访问目标。
            // 若前面只把动态位移加到了基址，最后一条访存还要带上之前留下的固定偏移，完整指针则用零偏移。
            String base = operandRegister(pointer, "$t1", false);
            IndexedBase indexed = indexedBases.get(pointer);
            if (trace != null) trace.step(op + " 访问 " + (indexed == null ? 0 : indexed.displacement()) + "(" + base + ")，数据寄存器 " + register);
            mips.memory(op, register, base, indexed == null ? 0 : indexed.displacement());
        }
    }

    /**
     * 判断传入的固定地址能否用全局基址加一个短偏移直接访问，从而避免每次重新装载对象的完整地址。
     * 对象相对数据区起点的距离，加上元素在对象内部的位移，才是访存指令真正使用的字节偏移。
     * 返回零表示基址本身正好是所需地址，返回空值才表示需要换一种寻址方式。
     * 成功使用一次就需要启动入口准备全局基址。
     */
    private Integer globalOffset(MipsFrame.Address address) {
        if (!optimized || address == null || address.label() == null) return null;
        // 先用标签找到对象起点。局部对象没有全局标签，查不到起点时也不能把它误当作偏移零。
        Long base = dataOffsets.get(address.label());
        if (base == null) return null;
        // 先用宽整数合并两段距离。访存指令能直接编码的是有符号十六位的总偏移，只有通过范围检查才能缩回整数。
        long offset = base + address.offset();
        if (offset < Short.MIN_VALUE || offset > Short.MAX_VALUE) return null;
        // 只要用到一次相对全局基址的寻址，启动代码就必须在进入主函数前准备好这个基址。
        usesGlobalBase = true;
        return (int) offset;
    }

    /**
     * 将当前计算交给后续使用者。第一个参数给出结果类型和分配位置，第二个参数是本次运算实际把结果放入的寄存器。
     * 先按目标位宽保留有效位，再决定原地保留、转移到分配好的寄存器，还是写回栈槽。保存结果不一定产生内存写入。
     * 溢出到栈中的中间值统一占一个字，便于后面用同样的宽度读回。
     * 写入字符数组则要遵守数组的逐字节布局，二者用途不同。
     */
    private void saveResult(Instr instr, String register) {
        if (trace != null) trace.save(instr, register);
        IrType type = instr.GetIrType();
        // 字符保留低八位，布尔量保留最低一位。比较指令本来就只产生零或一，可以直接跳过掩码。
        if ((type.IsInt8Type() || type.IsInt1Type()) && !(optimized && instr instanceof CompareInstr)) {
            if (trace != null) trace.step("saveResult 保留低 " + (type.IsInt8Type() ? 8 : 1) + " 位");
            mips.instruction("andi", register, register, type.IsInt8Type() ? "255" : "1");
        }
        // 算术指令通常已经写到最终位置。调用结果却先出现在返回值寄存器，目标不同才需要再搬一次。
        // 没有分到寄存器就按整字写入该指令的栈槽。即使有效数据只有一个字节，下一次也可以按整字读回。
        if (optimized && allocator.registers.containsKey(instr)) {
            String target = allocator.registers.get(instr);
            if (!target.equals(register)) mips.instruction("move", target, register);
        } else mips.memory("sw", register, "$sp", frame.offsetOf(instr));
    }

    /**
     * 把窄整数还原为同值的三十二位有符号整数，使后续有符号比较、除法和下标计算能正确解释最高有效位。
     * 第一个参数给出原位宽，第二个参数是存放数值的寄存器。先左移把原符号位移到最高位，再算术右移回原位置。
     * 高位随符号位填充，负数保持为负。如果只清空高位，原本为负的窄整数就会按较大的正整数参与运算。
     */
    private void signExtend(IrType type, String register) {
        if (type.IsInt8Type() || type.IsInt1Type()) {
            // 移位量等于寄存器位数减原位宽。八位数左移二十四位，一位数左移三十一位，都能把符号送到最高位。
            String shift = type.IsInt8Type() ? "24" : "31";
            if (trace != null) trace.step("BackEnd.signExtend", "先左移再算术右移 " + shift + " 位，符号扩展到 32 位");
            mips.instruction("sll", register, register, shift);
            mips.instruction("sra", register, register, shift);
        }
    }
}
