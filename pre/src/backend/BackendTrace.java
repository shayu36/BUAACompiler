package backend;

import midend.llvm.instr.*;
import midend.llvm.value.*;
import optimize.IrSupport;
import optimize.RegisterAllocator;
import utils.CompilerTrace;
import static utils.CompilerTrace.code;
import static utils.CompilerTrace.value;
import java.util.*;

/** 把一条中间指令和它生成的每一行汇编对应起来。后面插入、替换或删除汇编时，同步调整这份对应关系。 */
final class BackendTrace {
    private final boolean optimized;
    private final MipsModule mips;
    private final StringBuilder steps = new StringBuilder();
    private final Map<String, List<Site>> blockLines = new LinkedHashMap<>();
    private final List<Site> rows = new ArrayList<>();
    private String function;
    private MipsFrame frame;
    private RegisterAllocator allocator;
    private int start;
    private int changes;
    private final Set<Integer> exitLines = new TreeSet<>();
    private final List<Helper> helpers = new ArrayList<>();
    private String indexBase;
    private int indexDisplacement;

    /** 一条指令可能先取操作数，再算地址，最后写回。这里记下其中一步由哪个方法完成、做了什么。 */
    private record Helper(String method, String action) { }

    /** 两个参数分别记录完成这一步的方法和它实际做的动作。把二者作为一对追加到当前指令的辅助步骤中，稍后可以沿着取数、计算、写回的顺序追到各自的实现。 */
    void helper(String method, String action) {
        if (optimized) helpers.add(new Helper(method, action));
    }

    /** 第一个参数标明做这一步的方法，第二个说明本次选择了什么操作。先把两项拼成一行保留发生顺序，再把它们分开登记，便于从同一条中间指令找回各个处理步骤。 */
    void step(String method, String action) {
        step(method + " " + action);
        helper(method, action + "。");
    }

    /**
     * 参数分别是参与动态寻址的基准寄存器和留给访存补上的固定字节数。先记下本次用了哪种拆分方式，
     * 后面在解释地址结果时才能区分完整指针和只加了动态下标的中间地址。
     */
    void indexed(String register, int displacement) {
        indexBase = register;
        indexDisplacement = displacement;
        step("BackEnd.planIndexedAccesses", "以 " + code(register) + " 为基准，把固定偏移 " + displacement
            + " 字节留到读写元素时处理");
    }

    /**
     * 第一个参数是要取的值，第二个是接收它的目标寄存器。先还原源值当前的位置，再判断这一步是装常量、算地址、读栈还是复制寄存器。
     * 这里对照的是已经选好的取数方式，不会再发出一条相同的装载指令。
     */
    void load(IrValue source, String register) {
        if (!optimized) return;
        // 先按常量、寄存器和栈帧记录找到原位置。目标由当前操作指定，原位置则由产生这个值的那次计算决定。
        String from = home(source);
        String action;
        if (IrSupport.isNumber(source)) action = "将立即数 " + code(value(source)) + " 装入 " + code(register) + "。";
        // 已知地址只需要基址加偏移。后面真正读取地址内的数据还要另有一次访存。
        else if (frame.constantAddress(source) != null)
            action = "将 " + code(value(source)) + " 的地址（" + code(from) + "）装入 " + code(register) + "。";
        else action = "取 " + code(value(source)) + "，" + (from.equals(register) ? "已在 " + code(register)
            + " 中，省去搬运。" : "从 " + code(from) + " 装入 " + code(register) + "。");
        helper("BackEnd.loadValue", action);
    }

    /**
     * 参数依次是产生结果的中间指令和计算刚结束时的寄存器。通过指令查最终位置，和当前寄存器比较，就能判断是否还需要搬运或写栈。
     * 同时按目标位宽辨认掩码，按取址记录判断这次保存的是完整地址还是等待补偏移的部分。
     */
    void save(Instr result, String register) {
        if (!optimized) return;
        String target = home(result);
        // 比较输出已经是一或零。其他窄结果依照目标类型只留下低八位或最低一位，保存时可能多出一次按位与。
        String mask = result instanceof CompareInstr ? "" : result.GetIrType().IsInt8Type()
            ? "保留低 8 位，" : result.GetIrType().IsInt1Type() ? "保留低 1 位，" : "";
        // 已拆分的元素地址要保留动态部分的含义，等到后续访存把偏移加回，才是实际访问的位置。
        String subject = result instanceof GepInstr ? (indexBase == null ? "元素地址" : "尚未加固定偏移的地址")
            : "结果 " + code(value(result));
        helper("BackEnd.saveResult", mask + subject + (target.equals(register)
            ? " 留在 " + code(register) + " 中，无须搬运。"
            : " 从 " + code(register) + " 转入 " + code(target) + "。"));
    }

    /** 用函数、基本块和块内序号定位原指令。后面汇编行号即使发生变化，仍能找到同一次计算。 */
    private record Site(String function, String block, int index, Instr instr) {
        /** 使用当前记录里的基本块名和块内序号确定具体的指令，再附上源码位置。即使同一行产生多条指令，也能靠块和序号区分，返回组合好的定位文本。 */
        String position() { return block + " #" + index + "  " + CompilerTrace.location(instr); }
    }

    /**
     * 第一个参数给出本轮选择的后端路径，第二个是后端实际追加汇编的模块。保留同一个模块对象，才能在每条指令前后读取准确的文本边界。
     * 每次构造都使用独立的行号表，之前生成过的汇编不会影响本轮位置计算。
     */
    BackendTrace(boolean optimized, MipsModule mips) {
        this.optimized = optimized;
        this.mips = mips;
        CompilerTrace.section(optimized ? "后" : "前", optimized ? "backend-after" : "backend-before",
            optimized ? "第三阶段 · 优化后 IR 生成 MIPS" : "第一阶段 · 原始 IR 生成 MIPS");
        CompilerTrace.write(optimized
            ? "本轮使用优化后的 IR。先跟踪活跃变量、冲突和栈帧，再逐块查看指令选择及汇编整理。\n\n"
            : "本轮读取原始 IR。普通函数实参按序放入调用者栈中，临时结果主要经栈传递。内置输入输出按单独的约定处理。\n\n");
    }

    /**
     * 参数依次是正在布置的对象、写声明前的文本下标和对象在数据区的起始字节偏移。
     * 文本下标用于截出刚追加的声明，字节偏移用于寻址。二者单位不同，不能用声明文字的长度推算对象占了多少内存。
     */
    void data(IrValue value, int mark, long offset) {
        // 全局变量有自己的数据段标签和相对起点的位置。先记下这两项，后面引用同一个对象时仍能定位。
        if (optimized && value instanceof IrGlobalValue)
            CompilerTrace.variablePlacement("", value, "数据段 " + code(value.GetMipsLabel()) + "，字节偏移 " + offset, null);
        String layout = "按字节存放字符并在末尾补零。";
        if (value instanceof IrGlobalValue global) {
            // 全局对象看初值的类型。数组要分别说明元素个数、每项字节数和总大小，标量只要说明初值与宽度。
            var type = global.GetInitializer().GetIrType();
            int size = MipsFrame.sizeOf(type);
            if (type instanceof midend.llvm.type.IrArrayType array)
                layout = "数组含 " + array.GetArraySize() + " 个元素，每个占 "
                    + MipsFrame.sizeOf(array.GetElementType()) + " 字节，共 " + size + " 字节。";
            else layout = "初始值为 " + code(CompilerTrace.value(global.GetInitializer())) + "，占 " + size + " 字节。";
            // 只截取本对象刚产生的声明。若末尾有整段留空，初值列表虽然变短，对象实际占据的字节数仍按声明长度算。
            String emitted = mips.data.substring(mark);
            if (emitted.contains(".space ")) layout += "末尾的零值区域用 " + code(emitted.substring(emitted.lastIndexOf(".space ")).strip()) + " 预留。";
        }
        String answer = "把 " + code(value(value)) + " 放在数据段内偏移 " + offset + " 字节处，使用标签 "
            + code(value.GetMipsLabel()) + " 定位。" + layout;
        // 把源码中的对象、它在数据段的布局和真实声明放在同一处，区分全局变量与按字节排列的字符串。
        var event = CompilerTrace.event("全局数据与字符串", "", "`BackEnd.emitData` · `" + value.GetIrName() + "` → `"
            + value.GetMipsLabel() + "`", CompilerTrace.lines(value),
            "相对数据起点偏移 " + offset + " 字节，.word 占 4 字节，.byte 占 1 字节，.space 按字节预留。\n"
                + value + "\n" + mips.data.substring(mark),
            answer);
        if (optimized) event.step(value instanceof IrGlobalValue ? "BackEnd.emitGlobal → BackEnd.emitData"
            : "BackEnd.emitString → BackEnd.emitData", CompilerTrace.lines(value), answer);
    }

    /**
     * 前四项是当前函数、它的栈帧布局、寄存器分配结果和实际输出的块顺序。接着两项是入口标签和刚生成的入口汇编。
     * 最后两个标志分别说明是否有递归结果缓存、是否被判为纯函数。前者决定入口有无查表路径，后者只是是否适合复用结果的条件之一。
     * 这里把实参传入的位置、形参最终位置、栈帧各区大小和需要保护的寄存器对应起来，后面逐条翻译都沿用本函数的布局。
     */
    void frame(IrFunction f, MipsFrame layout, RegisterAllocator allocation, List<IrBasicBlock> blocks,
               String entry, String prologue, boolean memo, boolean pure) {
        // 进入新函数就切换名字和两张位置表。先给统一出口登记函数本身的位置，遇到具体返回指令时再补充各个返回点。
        function = f.GetIrName();
        exitLines.clear();
        exitLines.addAll(CompilerTrace.lines(f));
        frame = layout;
        allocator = allocation;
        if (optimized) CompilerTrace.variableLayoutStarted();
        // 一个函数可以有多个调用点，它们轮流用同一片传出区。下面只找参数最多的一次，不把所有调用的参数数目相加。
        int count = 0;
        StringBuilder slots = new StringBuilder();
        for (IrBasicBlock block : f.GetBasicBlocks()) for (Instr instr : block.GetInstrList()) {
            // 运行库操作按专用约定使用寄存器，普通调用才计入传出参数占用的空间。
            if (instr instanceof CallInstr call && MipsRuntime.Builtin.forFunction(call.GetTargetFunction().GetIrName()) == null)
                count = Math.max(count, call.GetParamList().size());
            // 局部对象的起点按栈帧查，实际有效字节按声明类型算。若槽的内容另有专用寄存器，还要把它和预留地址一起记下。
            if (instr instanceof AllocateInstr a) {
                slots.append("  局部对象 ").append(a.GetIrName()).append("  ").append(a.GetTargetType())
                    .append("  有效字节=").append(MipsFrame.sizeOf(a.GetTargetType()))
                    .append("，起点 ").append(frame.offsetOf(a)).append("($sp)");
                if (optimized && allocator.registers.containsKey(a)) slots.append("，读写使用 ").append(allocator.registers.get(a));
                slots.append('\n');
            } else if (instr.DefValue() && frame.constantAddress(instr) == null &&
                       (!optimized || !allocator.registers.containsKey(instr))) {
                // 有结果但不能按固定地址重建、也没有分到寄存器时，才会在这里看到保存中间值的栈槽。
                slots.append("  结果槽 ").append(instr.GetIrName()).append(" → ").append(frame.offsetOf(instr)).append("($sp)\n");
            }
        }
        // 传参空间按字数乘四。前四个参数即使通过寄存器送出，仍预留对应的位置给下一层保存。
        int outgoing = (optimized ? Math.max(count, 4) : count) * MipsFrame.WORD_BYTES;
        // 把传出区、局部对象、结果槽和备份区按实际偏移排在一起。最后加上返回地址占的一个字，再按八字节对齐。
        StringBuilder text = new StringBuilder("入口标签 ").append(entry).append("，以下偏移相对减去帧大小后的新 $sp。\n")
            .append("普通调用最多 ").append(count).append(" 个实参，传出参数区 ").append(outgoing)
            .append(" 字节").append(optimized ? "（至少 4 个字）" : "").append("。\n").append(slots)
            .append("  被调用者保存区 ").append(frame.savedOffsets).append("，$ra 预留 ").append(frame.returnAddress)
            .append("($sp)\n  帧大小 = align8(").append(frame.returnAddress).append(" + 4) = ").append(frame.size)
            .append(" 字节。叶函数最终是否保留 $ra 读写见函数尾声。\n");
        // 当前栈顶减去帧长才是本帧的起点。下面所有形参槽的位置都按这个新起点表示。
        StringBuilder answer = new StringBuilder("进入 ").append(code(value(f))).append(" 时，把 `$sp` 下移 ")
            .append(frame.size).append(" 字节建立栈帧。")
            .append(outgoing == 0 ? "不预留传出参数区。" : "其中 " + outgoing + " 字节留给传出参数。");
        if (f.GetParameterList().isEmpty()) answer.append("此函数没有形参。");
        // 先按序号找出参数进入函数时的位置，再看它分到了哪里。两者不同时，入口才需要搬运或访存。
        for (int i = 0; i < f.GetParameterList().size(); i++) {
            IrValue parameter = f.GetParameterList().get(i);
            // 先查函数体实际用的位置，再按序号还原入口收到的位置。两个位置相同就无需生成额外搬运。
            String dest = home(parameter);
            if (optimized) {
                // 第一个到第四个参数由寄存器带进来，其余参数直接在调用者的传出区。记录最终位置时也附上占用的保存寄存器备份位置。
                String from = i < 4 ? "$a" + i : frame.offsetOf(parameter) + "($sp)";
                String place = from.equals(dest) ? "形参使用 " + code(dest)
                    : "形参从 " + code(from) + " 转入 " + code(dest);
                CompilerTrace.variablePlacement(function, parameter, place, savedRegister(parameter));
            }
            answer.append("第 ").append(i + 1).append(" 个形参 ").append(code(value(parameter)));
            if (optimized && i < 4) {
                // 传入寄存器与目标相同就沿用原值，否则入口可能复制到另一个寄存器，也可能把它存入预留槽。
                String incoming = "$a" + i;
                answer.append(incoming.equals(dest) ? " 直接使用 " + code(dest) : " 从 " + code(incoming) + " 转入 " + code(dest));
            } else {
                // 旧栈顶在本层栈顶上方一个帧长。实参留在原地址，因此调用处的字节偏移再加本帧长度，才是形参看到的偏移。
                String stack = frame.offsetOf(parameter) + "($sp)";
                answer.append(" 由调用者写在 ").append(code(4 * i + "($sp)")).append("，建栈后偏移为 ")
                    .append(frame.size).append(" + ").append(4 * i).append(" = ").append(frame.offsetOf(parameter))
                    .append("，从 ").append(code(stack)).append(stack.equals(dest) ? " 取用" : " 读入 " + code(dest));
            }
            answer.append("。");
            // 同一个参数在调用处和接收处用的基准不同，保留两端的表示才能核对写入和读取是否指向同一处。
            String from = optimized && i < 4 ? "$a" + i : "调用处 " + (4 * i) + "($sp) = 新栈顶 + "
                + frame.size + " + " + 4 * i + " = " + frame.offsetOf(parameter) + "($sp)";
            text.append("  第 ").append(i + 1).append(" 个形参 ").append(parameter.GetIrName())
                .append("  ").append(from).append(" → ").append(home(parameter)).append('\n');
        }
        // 将函数本身的纯度和是否实际采用缓存分开。只有额外满足参数类型与递归结构的函数，入口才会查表。
        if (optimized) text.append("FunctionEffects 对纯标量函数的判定=").append(pure ? "是" : "否").append('\n');
        if (memo) text.append("RecursiveMemoization.emitLookup 建立 256 项、每项 16 字节的缓存。先查有效位和实参，命中直接返回，未命中进入函数体。\n");
        // 比较原来的基本块列表和实际输出顺序。循环头移到循环尾之后时，回边可能直接顺序进入判断。
        text.append("原块序 ").append(CompilerTrace.names(f.GetBasicBlocks())).append("\n")
            .append(optimized ? "BlockLayout.order 排列 " : "依次输出 ").append(CompilerTrace.names(blocks))
            .append("\n入口实际发出（此时暂存 $ra）\n").append(prologue);
        if (memo) answer.append("递归调用先用实参查 256 项结果缓存，命中直接返回，未命中才建栈执行函数体。");
        if (!blocks.equals(f.GetBasicBlocks())) answer.append("基本块按 ").append(CompilerTrace.names(blocks)).append(" 重排。");
        var event = CompilerTrace.event("栈帧与形参接收", function, "`MipsFrame` 分配槽，`BackEnd.emitFunction` 建栈并搬入参数。",
            CompilerTrace.lines(f), text.toString(), answer.toString());
        if (optimized) {
            Set<Integer> refs = CompilerTrace.lines(f);
            // 按建立栈帧、接收形参、排列块的实际先后保留步骤，入口暂存的返回地址是否最终需要保留要等函数体生成完再确定。
            event.step("MipsFrame 构造方法", refs, "为传出参数留出 " + outgoing + " 字节，返回地址预留在 "
                + code(frame.returnAddress + "($sp)") + "。帧长按 8 字节向上对齐，得到 " + frame.size + " 字节。");
            event.step("BackEnd.emitFunction", refs, answer.toString());
            event.step("BlockLayout.order", refs, "基本块按 " + code(CompilerTrace.names(blocks))
                + " 的顺序输出。相邻的目标块可直接顺序进入。");
        }
    }

    /**
     * 参数是当前中间值。先查它分到的寄存器，再用这个寄存器名查本函数的备份偏移。
     * 有记录就返回入口保存和出口恢复的对应位置。没有记录说明没有为这个值使用的寄存器单独安排保存槽。
     */
    private String savedRegister(IrValue value) {
        String register = allocator.registers.get(value);
        Integer offset = frame.savedOffsets.get(register);
        return offset == null ? null : code("sw " + register + ", " + offset + "($sp)")
            + " 保存旧值，返回时用 " + code("lw " + register + ", " + offset + "($sp)") + " 恢复";
    }

    /** 参数是刚翻译的中间指令。只对确实产生值的指令登记位置。局部对象同时保留预留的栈地址和实际读写位置，普通结果只记实际去向。 */
    private void recordVariable(Instr instr) {
        if (!instr.DefValue()) return;
        String register = allocator.registers.get(instr);
        String position;
        // 局部分配在栈上有确定起点。独立标量还可能分到寄存器，后续读写就可能完全不访问这块预留空间。
        if (instr instanceof AllocateInstr allocation) {
            String stack = code(frame.offsetOf(allocation) + "($sp)");
            position = register != null && allocator.slots.contains(allocation)
                ? "变量读写用 " + code(register) + "，帧内预留 " + stack
                : "对象位于 " + stack + "，占 " + MipsFrame.sizeOf(allocation.GetTargetType()) + " 字节";
        } else {
            position = "计算值使用 " + code(home(instr));
        }
        // 把结果位置和可能的寄存器备份位置关联到同一次定义，区分值本身存放的位置与调用者旧值的备份位置。
        CompilerTrace.variablePlacement(function, instr, position, savedRegister(instr));
    }


    /**
     * 四个参数依次是本函数实际生成的带链接跳转次数、是否保留返回地址读写、是否写递归缓存和真实出口汇编。
     * 把入口保存的寄存器和这里读取的槽一一配对。恢复旧内容以后才释放本层空间，最后沿返回地址回到调用者。
     */
    void exit(int calls, boolean preserve, boolean memo, String epilogue) {
        StringBuilder answer = new StringBuilder();
        // 只列出分配器实际用到的保存寄存器，每个寄存器沿用入口给它登记的偏移，避免把恢复顺序误认为存放位置。
        if (!frame.savedOffsets.isEmpty()) {
            StringJoiner restores = new StringJoiner("、");
            frame.savedOffsets.forEach((reg, offset) -> restores.add(code(offset + "($sp)") + " → " + code(reg)));
            answer.append("从栈帧恢复入口时保存的寄存器旧值（").append(restores).append("）。");
        }
        // 是否改写返回地址要看真正发出的调用，有些输入输出直接用系统调用完成。把调用次数与实际保留的返回地址读写对照起来。
        answer.append("本函数发出 ").append(calls).append(" 条 `jal` 或 `jalr`，")
            .append(preserve ? "用 " + code(frame.returnAddress + "($sp)") + " 保存和恢复 `$ra`。" : "省去 `$ra` 的保存和恢复。")
            .append("最后把 `$sp` 加回 ").append(frame.size).append(" 字节，用 `jr $ra` 返回。");
        // 所有返回路径最后共用这段汇编。把函数入口和各个返回点的源码位置一起关联到这份恢复过程。
        var event = CompilerTrace.event("函数尾声与寄存器恢复", function, "`BackEnd.emitFunction` · 统一返回出口", Set.of(),
            "此函数发出 " + calls + " 条 jal/jalr。" + (preserve
                ? "保留入口 sw $ra，并在返回时从 " + frame.returnAddress + "($sp) 恢复 $ra。"
                : "删除入口暂存 $ra 的指令，出口也省略对应的 lw。")
            + (memo ? "\nRecursiveMemoization.emitStore 用实参定位缓存项，写入键、返回值和有效位。" : "")
            + "\n恢复 " + frame.savedOffsets + "，$sp 加回 " + frame.size + "，jr $ra 返回。\n" + epilogue, answer.toString());
        if (optimized) event.step("BackEnd.emitFunction", exitLines, "各返回路径汇合到统一出口。" + answer);
    }

    /**
     * 参数是待定位的中间值。返回表示当前位置的文字，可能是立即数、跳转标签、寄存器、基址加偏移或当前栈帧里的槽。
     * 按实际分配记录优先找寄存器，能重建的指针则说明它的起点和相对距离，不额外分配存储空间。
     */
    private String home(IrValue value) {
        // 数值常量可直接装入。块和函数用标签标识去向，这两类对象都不用按普通中间结果去查栈槽。
        if (IrSupport.isNumber(value)) return "立即数 " + MipsFrame.integerConstant(value);
        if (value instanceof IrBasicBlock || value instanceof IrFunction) return "标签 " + value.GetIrName();
        if (optimized && allocator.registers.containsKey(value)) return allocator.registers.get(value);
        MipsFrame.Address address = frame.constantAddress(value);
        if (address != null) {
            // 局部地址从栈顶算起，全局对象从标签算起。偏移为零时基址就是结果，其他情况保留偏移的正负方向。
            String base = address.label() == null ? "$sp" : address.label();
            return address.offset() == 0 ? base : base + (address.offset() < 0 ? " - " : " + ") + Math.abs((long) address.offset());
        }
        // 只有形参和产生了值的指令还可能留在栈中。其他对象没有可查的保存槽，沿用它自身的名字。
        if (value instanceof IrParameter || value instanceof Instr instr && instr.DefValue())
            return frame.offsetOf(value) + "($sp)";
        return value.GetIrName();
    }

    /**
     * 记下当前汇编缓冲区末尾作为这一条指令的起点，再清掉前一条的步骤、辅助动作和拆分地址的标记。
     * 翻译结束时从这个起点截到新的末尾，恰好得到本条指令生成的全部汇编，长度为零也有明确含义。
     */
    void startInstruction() {
        start = mips.text.length();
        steps.setLength(0);
        helpers.clear();
        // 只要清空基准寄存器就表示新指令没有沿用上一次拆分。后面只有重新设置基址时才会读取对应偏移。
        indexBase = null;
    }

    /** 参数是一条已经确定的处理动作。按发生顺序追加到当前指令的步骤中并换行，连续的取数、计算和保存就能对应到同一条指令。 */
    void step(String description) { steps.append("  · ").append(description).append('\n'); }

    /**
     * 第一个参数按原顺序给出所有实参，第二个标明本次是否为内置操作。逐项对照取值来源和传出位置。
     * 普通调用的前四项由寄存器传递，后面的按原序号乘四求栈偏移。内置操作使用各自约定的参数寄存器。
     */
    void arguments(List<IrValue> args, boolean builtin) {
        for (int i = 0; i < args.size(); i++) {
            IrValue arg = args.get(i);
            // 程序内部从零编号，说明中从一开始计数。实际寄存器编号和栈偏移都沿用内部序号，不额外加一。
            String dest = builtin || optimized && i < 4 ? "$a" + i
                : "经 $t0 写入 " + 4 * i + "($sp)，字节偏移 = " + i + " × 4";
            step("第 " + (i + 1) + " 个实参 " + arg.GetIrName() + "（" + home(arg) + "）→ " + dest);
        }
    }

    /**
     * 前三个参数给出当前块、指令在块里的序号和按汇编顺序紧接着的块。后两个参数是当前指令和比较是否与分支合并的标志。
     * 先截出本条新增的汇编，再为每一行登记同一个来源。随后把操作数位置、选中的处理步骤、结果位置和实际产生的汇编对应起来。
     */
    void instruction(IrBasicBlock block, int index, IrBasicBlock next, Instr instr, boolean fused) {
        // 并入分支的比较没有独立的结果需要安置。其余产生值的指令才登记自己的位置。
        if (optimized && !fused) recordVariable(instr);
        Site site = new Site(function, block.GetIrName(), index, instr);
        // 起点在翻译前记录，截取以后新增的全部文本，再用块名找到本块按顺序累积的来源列表。
        String asm = mips.text.substring(start);
        List<Site> emitted = blockLines.computeIfAbsent(site.block(), ignored -> new ArrayList<>());
        // 一次取址可能先移位再相加。每行都要指回同一条取址指令，没有独立汇编的操作则不占行。
        asm.lines().forEach(line -> emitted.add(site));
        List<IrValue> args = instr.GetUseValueList();
        String topic;
        String method = "emitInstruction";
        String action;
        // 以下按原指令种类还原目的。相同的汇编搬运既可能是读变量，也可能是存变量，要结合原来的操作数位置判断。
        switch (instr.GetInstrType()) {
            case ALLOCATE -> {
                // 局部空间已经计入函数入口一次移动的帧长，声明位置通常没有单独的栈顶调整指令。
                topic = "局部变量与栈槽";
                action = "栈帧已预留 " + frame.offsetOf(instr) + "($sp)，本条不再调整栈顶。";
            }
            case LOAD, STORE -> {
                topic = "访存与标量读写";
                method = "accessMemory";
                // 读取从首项得到地址，写入则把首项的数据送到第二项指向的位置。两种情况要区分数据流向。
                action = instr instanceof LoadInstr ? "读取 " + args.get(0).GetIrName() + " 指向的内容。"
                    : "把 " + args.get(0).GetIrName() + " 写入 " + args.get(1).GetIrName() + " 指向的位置。";
            }
            case GEP -> {
                topic = "数组寻址";
                method = "emitAddress";
                // 取址时下标表示元素序号，乘上指针所指元素的实际宽度才得到字节位移。
                int width = MipsFrame.sizeOf(GepInstr.GetTargetType(args.get(0)));
                action = "元素地址 = " + args.get(0).GetIrName() + " + 有符号下标 " + args.get(1).GetIrName()
                    + " × " + width + " 字节。";
                // 常量下标已经折进固定地址，真正的读写会在使用这个地址时才出现。
                if (frame.constantAddress(instr) != null)
                    action += "编译期已合并为 " + home(instr) + "，在使用处取址。";
            }
            case ALU -> {
                method = "emitArithmetic";
                topic = "算术与强度削弱";
                action = "运算 " + ((AluInstr) instr).GetOpName() + "，操作数依次为 " + CompilerTrace.names(args) + "。";
            }
            case CMP -> {
                topic = "比较与分支融合";
                // 合并时保留比较关系供分支使用，单独生成时才有自己的零一结果和保存位置。
                if (!fused) method = "emitCompare";
                action = fused ? "比较结果仅供紧接着的条件跳转使用，延迟到分支一起生成。"
                    : "计算比较 " + ((CompareInstr) instr).GetCompareOp() + "，得到 0 或 1。";
            }
            case EXTEND, TRUNC -> {
                topic = "类型转换";
                // 先看输入位宽，再看结果位宽。位宽缩小时保存阶段要丢掉高位，扩展时可以直接沿用已有的低位。
                action = "将 " + args.get(0).GetIrType() + " 的值装入结果寄存器，按目标类型 " + instr.GetIrType() + " 保存。";
            }
            case JUMP, BRANCH -> {
                topic = "分支跳转与块布局";
                // 条件分支要同时记录两个目标，直接跳转只有一个。对照顺序下一块，才能解释为什么有时看不到显式跳转。
                if (instr instanceof BranchInstr b) {
                    method = "emitBranch";
                    action = "条件 " + b.GetCond().GetIrName() + "，真 → " + b.GetTrueBlock().GetIrName()
                        + "，假 → " + b.GetFalseBlock().GetIrName();
                } else action = "目标 " + ((JumpInstr) instr).GetTargetBlock().GetIrName();
                action += "，顺序下一块 " + (next == null ? "无" : next.GetIrName())
                    + (asm.isEmpty() ? "，直接顺序落入。" : "。");
            }
            case CALL -> {
                // 同样表现为调用的中间指令可能对应普通函数或运行库操作，先按目标名字区分，再说明有没有返回值。
                boolean builtin = MipsRuntime.Builtin.forFunction(((CallInstr) instr).GetTargetFunction().GetIrName()) != null;
                topic = builtin ? "输入输出" : "函数调用与实参传递";
                method = builtin ? "emitCall → BackEnd.emitBuiltin" : "emitCall";
                action = "调用 " + ((CallInstr) instr).GetTargetFunction().GetIrName()
                    + (instr.DefValue() ? "，返回值从 $v0 接收。" : "，无返回值。");
            }
            case RETURN -> {
                topic = "返回值与跳转";
                // 空返回只需要进入统一出口。有返回值还要先准备数据，最后一个块恰好可以直接顺序到达出口。
                action = (((ReturnInstr) instr).GetReturnValue() == null ? "空返回。" : "将返回值放入 $v0。")
                    + (optimized && next == null ? "直接落入统一出口。" : "跳转到统一出口。");
            }
            case IO -> {
                method = "emitBuiltin";
                topic = "输入输出";
                action = "生成 " + instr.getClass().getSimpleName() + (instr.DefValue() ? "，从 $v0 接收结果。" : "。");
            }
            default -> throw new IllegalStateException("未识别的后端指令 " + instr.GetInstrType());
        }
        // 把原指令和上面确定的动作放在一起，再逐个标明输入从哪里读取。
        StringBuilder info = new StringBuilder("IR  ").append(instr.toString().strip()).append('\n').append(action).append('\n');
        for (IrValue v : args) {
            // 无返回值时对应的操作数为空，跳过它，避免把空值当成需要分配位置的结果。
            if (v == null) continue;
            info.append("  操作数 ").append(v.GetIrName()).append(" → ");
            // 比较一旦并入分支，条件就没有单独保存的位置。这里保留关联，避免把分配表中的候选位置当成真实读取。
            if (v instanceof CompareInstr && instr instanceof BranchInstr && fused) info.append("与本分支合并");
            else info.append(home(v));
            info.append('\n');
        }
        info.append(steps);
        // 只有确实生成独立结果时才记录去处。没有新增汇编也要保留原因，方便区分合并、原地沿用和顺序执行。
        if (instr.DefValue() && !fused) info.append("  结果 ").append(instr.GetIrName()).append(" → ").append(home(instr)).append('\n');
        info.append("本条发出的 MIPS\n").append(asm.isEmpty() ? "  无独立指令" : asm);
        // 将实际汇编和原操作一起分析。只有看到最后选择的指令，才能区分普通乘除与移位、加减等实现。
        String answer = explain(instr, asm, fused, action);
        var event = CompilerTrace.event(topic, function, "`" + site.position() + "` · `BackEnd." + method + "`",
            CompilerTrace.lines(instr), info.toString(), answer);
        if (!optimized) return;
        Set<Integer> refs = CompilerTrace.lines(instr);
        // 分散的返回指令最终都进入同一个出口。把当前位置并入出口关联集合，后面就能找回它共用的恢复步骤。
        if (instr instanceof ReturnInstr) exitLines.addAll(refs);
        String route = method.equals("emitInstruction") ? "BackEnd.emitInstruction"
            : "BackEnd.emitInstruction → BackEnd." + method;
        // 内联和循环展开会把同一行复制到不同的块，用实际块名和序号区分这些副本。
        String where = code(site.block + " #" + site.index)
            + (CompilerTrace.generated(instr) ? "（" + CompilerTrace.location(instr) + "）" : "");
        event.step(route, refs, where + "　" + answer);
        // 当前指令下的地址计算和寄存器搬运来自不同的辅助方法，按发生顺序和同一组源码行对应起来。
        for (Helper helper : helpers) event.step(helper.method, refs, helper.action);
    }


    /**
     * 参数依次是完整实参列表、缓冲区的名称和实际输入操作的说明。第二个实参给出容量，决定是否读入以及最多能写多少字符。
     * 返回的说明同时标出传地址和传容量的位置，容量未知时只说明运行时的判断规则。
     */
    private static String stringInput(List<IrValue> args, String buffer, String invoke) {
        IrValue size = args.get(1);
        String passing = "用 `$a0` 传入 " + buffer + " 的地址，用 `$a1` 传入容量 " + code(value(size)) + "，再" + invoke + "。";
        if (!IrSupport.isNumber(size))
            return passing + "容量非正时直接返回。容量为正时读至行尾或文件末尾，预留 1 字节存结束符";
        // 已知容量就能分别说明空缓冲区、仅够放结束零、还能放正文的情况。容量为一仍会读完本行，与容量非正不同。
        int n = MipsFrame.integerConstant(size);
        if (n <= 0) return passing + "容量不大于 0，运行库直接返回，不读取输入，也不改写缓冲区";
        if (n == 1) return passing + "运行库读至行尾或文件末尾，缓冲区只能放下结束符";
        return passing + "最多存入 " + (n - 1) + " 个输入字节，剩余空间至少为 2 字节时补换行，最后写入结束符";
    }

    /**
     * 第一个参数是原指令，第二个是刚生成的汇编，第三个标明比较是否合并，第四个是已经确定的一般动作。
     * 先还原各个输入代表的数据，再从实际指令识别采用了哪种计算和寻址方式，返回从输入到结果的执行说明。
     */
    private String explain(Instr instr, String asm, boolean fused, String action) {
        List<IrValue> args = instr.GetUseValueList();
        // 只有独立产生结果的指令才查询最终位置。原表达式仍保留，便于对照指令选择时改变的运算形式。
        String result = instr.DefValue() && !fused ? code(home(instr)) : "";
        String expression = code(CompilerTrace.expression(instr));
        switch (instr.GetInstrType()) {
            case ALLOCATE -> {
                // 局部对象的首地址和有效字节数来自两个地方。前者按栈帧查，后者按被分配的类型算。
                AllocateInstr slot = (AllocateInstr) instr;
                String at = code(frame.offsetOf(slot) + "($sp)");
                return "为 " + code(value(slot)) + " 在 " + at + " 预留 " + MipsFrame.sizeOf(slot.GetTargetType())
                    + " 字节的对象空间。" + (optimized && allocator.registers.containsKey(slot)
                    ? "实际读写使用 " + result + "。" : "");
            }
            case LOAD, STORE -> {
                boolean load = instr instanceof LoadInstr;
                IrValue pointer = args.get(load ? 0 : 1);
                String object = code(value(pointer));
                String src = load ? "" : code(value(args.get(0)));
                // 槽的内容已经在寄存器里时，查看有没有搬运或按位与。汇编为空可能只是源和目标恰好共用一个位置。
                if (optimized && allocator.slots.contains(pointer) && allocator.registers.containsKey(pointer)) {
                    String reg = code(allocator.registers.get(pointer));
                    if (asm.isBlank())
                        return (load ? "直接使用 " + reg + " 中 " + object + " 的值"
                            : (src.equals(object) ? object + " 的新值" : "要写入 " + object + " 的值 " + src)
                                + " 已在 " + reg + " 中") + "，省去寄存器复制和栈访存。";
                    if (load) return "从 " + reg + " 读取 " + object + "，结果放入 " + result + "。";
                    String name = src.equals(object) ? object + " 的新值" : src + " ";
                    return "将 " + name + (asm.contains("andi ") ? "的低 8 位" : "") + "写入 " + reg
                        + (src.equals(object) ? "，无需写栈。" : "，更新 " + object + "，无需写栈。");
                }
                // 一条访存可能还伴随取指针或写回结果。先挑出同一读写方向的访存指令，再对照数据来源和实际目标。
                var memory = asm.lines().map(String::strip).filter(line ->
                    load ? line.startsWith("lw ") || line.startsWith("lbu ")
                         : line.startsWith("sw ") || line.startsWith("sb ")).toList();
                String op = memory.isEmpty() ? code(home(pointer)) : code(memory.get(memory.size() - 1));
                if (!load) return "用 " + op + " 把 " + src + (src.equals(object) ? " 的值写入它的局部槽。" : " 写到 " + object + "。");
                String alias = value(instr);
                return "用 " + op + " 读取 " + object + "，"
                    + (alias.equals(value(pointer)) ? "结果保存在 " : "得到的 " + code(alias) + " 保存在 ") + result + "。";
            }
            case GEP -> {
                // 先拆出基址和下标。元素宽度决定下标换成字节以后要移动多远，字符串首地址则可以直接按标签取得。
                IrValue base = args.get(0), index = args.get(1);
                int width = MipsFrame.sizeOf(GepInstr.GetTargetType(base));
                if (base instanceof midend.llvm.constant.IrConstantString && frame.constantAddress(instr) != null)
                    return "字符串 " + code(value(base)) + " 的地址已确定为 " + result + "，传参时直接取址。";
                String prefix = "求 " + expression + " 的地址时，每个元素占 " + width + " 字节。";
                // 常量下标的位移在编译时已知。动态下标还要看元素宽度，判断是沿用原值、移位还是做乘法。
                if (IrSupport.isNumber(index)) {
                    int delta = IrSupport.signedNumber(index) * width;
                    return prefix + "下标 " + code(value(index)) + " 对应 " + delta + " 字节的偏移，"
                        + (frame.constantAddress(instr) == null ? "在运行时加到基址上，结果在 " : "编译时与基址合并为 ") + result + "。";
                }
                String op = width == 1 ? "直接用作字节偏移" : width == 4 ? "左移 2 位，相当于乘 4" : "乘以 " + width;
                String scale = prefix + "把 " + code(home(index)) + " 中的下标 " + code(value(index)) + " " + op + "。";
                // 若前面专门记录了基准寄存器，当前保存的只是基址加动态位移，读写时仍要加回固定距离。
                if (indexBase != null) {
                    return scale + "将动态字节偏移与 " + code(indexBase) + " 相加，结果存入 " + result + "。"
                        + "读写元素时再加上 " + code(value(base)) + " 的固定偏移 " + indexDisplacement + " 字节。";
                }
                return scale + "把字节偏移加到 " + code(value(base)) + " 的基址 " + code(home(base))
                    + " 上，所得元素地址放入 " + result + "。";
            }
            case ALU -> {
                String op = ((AluInstr) instr).GetOpName();
                String rule;
                // 查找移位和随后的加减，判断乘数是二的幂还是与二的幂相差一。两者生成的后半段不同。
                String shift = asm.lines().map(String::strip).filter(s -> s.startsWith("sll ")).findFirst().orElse("");
                if (op.equals("mul") && !shift.isEmpty()) {
                    rule = "左移 " + shift.substring(shift.lastIndexOf(' ') + 1) + " 位";
                    if (asm.contains("subu ")) rule += "再做减法";
                    else if (asm.contains("addu ")) rule += "再做加法";
                    rule += "，乘法由 " + code(shift) + " 等指令完成";
                } else if (asm.contains("mflo ")) rule = "执行除法并从 LO 取商";
                // 取高位寄存器的含义取决于前面的运算。除法后取得余数，乘法后拿到的是乘积的高半段。
                else if (asm.contains("mfhi ") && (asm.contains("div ") || asm.contains("divu "))) rule = "执行除法并从 HI 取余数";
                else if (asm.contains("mfhi ")) rule = "乘预先算好的常数，取乘积高位并修正符号" + (op.endsWith("rem") ? "，再用原数减去商与除数的积" : "");
                else if (asm.contains("sra ") && op.startsWith("s")) rule = "对负值加偏置，再算术右移得到向零截断的商" + (op.endsWith("rem") ? "，再反算余数" : "");
                else if (asm.contains("addiu ")) rule = "用 addiu 将常数直接加到寄存器的值上";
                else if (op.equals("udiv") && asm.contains("srl ")) rule = "用逻辑右移求无符号商";
                else if (op.equals("urem") && asm.contains("and")) rule = "用按位与保留低位求余数";
                else if (asm.isBlank()) rule = "沿用原寄存器的值";
                else rule = switch (op) {
                    case "add" -> "用 addu 将两个操作数相加";
                    case "sub" -> "用 subu 从左操作数中减去右操作数";
                    case "mul" -> asm.contains("mul ") ? "用 mul 将两个操作数相乘" : "用常数特例化简乘法";
                    default -> "按常量运算规则求值";
                };
                return "计算 " + expression + " 时，" + rule + "，结果放入 " + result + "。";
            }
            case CMP -> {
                // 单独比较需要保存布尔结果，合并比较只在分支处读取原始操作数。
                return "判断 " + expression + " 时，" + (fused ? "把比较合并到紧随其后的分支，不单独保存布尔值。"
                    : "将真、假分别编码为 1、0，存入 " + result + "。");
            }
            case EXTEND, TRUNC -> {
                return "把 " + code(value(args.get(0))) + " 从 " + code(args.get(0).GetIrType().toString())
                    + " 转换为 " + code(instr.GetIrType().toString()) + "，"
                    + (instr instanceof TruncInstr ? "截取低位" : "扩展位宽") + "后放入 " + result + "。";
            }
            case JUMP -> { return (CompilerTrace.defaultLine(instr) == null ? "从本块转到 " : "没有 case 分支，直接进入 default 所在块 ")
                + code(((JumpInstr) instr).GetTargetBlock().GetIrName())
                + (asm.isEmpty() ? "。目标紧接当前块，省去跳转指令。" : "，生成无条件跳转。"); }
            case BRANCH -> {
                // 先按中间指令确定真正的真假目标。汇编可能反转判断来让一条路径顺序进入，但目标的含义保持不变。
                BranchInstr branch = (BranchInstr) instr;
                return "判断 " + code(value(branch.GetCond())) + "，成立进入 " + code(branch.GetTrueBlock().GetIrName())
                    + "，否则进入 " + code(branch.GetFalseBlock().GetIrName()) + "。"
                    + (CompilerTrace.defaultLine(instr) == null ? "" : "各个 case 均未匹配时沿假分支进入 L"
                        + CompilerTrace.defaultLine(instr) + " 的 default。")
                    + (fused ? "比较与分支共同生成，直接使用比较的操作数。" : "");
            }
            case CALL, IO -> {
                // 普通调用从实参表取出传入值，比较目标和当前函数名来辨认递归。内置操作留给下面按具体输入输出功能处理。
                if (instr instanceof CallInstr call && MipsRuntime.Builtin.forFunction(call.GetTargetFunction().GetIrName()) == null) {
                    List<IrValue> actual = call.GetParamList();
                    List<String> names = CompilerTrace.argumentNames(call);
                    boolean recursive = function.equals(call.GetTargetFunction().GetIrName());
                    StringBuilder answer = new StringBuilder(recursive ? "递归调用 " : "调用 ")
                        .append(code(value(call.GetTargetFunction()))).append(" 时，");
                    if (actual.isEmpty()) answer.append("不传实参");
                    // 按实参顺序检查传入的值。传递元素地址时保留指针，传递元素内容时还要沿指针读取。
                    for (int i = 0; i < actual.size(); i++) {
                        if (i != 0) answer.append("，");
                        IrValue arg = actual.get(i);
                        // 参数序号决定传到哪里。另根据实际参数是取址、指针还是标量，确定传出的是地址还是该位置里的内容。
                        String dest = optimized && i < 4 ? "$a" + i : (4 * i) + "($sp)";
                        answer.append("第 ").append(i + 1).append(" 个实参 ");
                        String name = code(names.get(i));
                        if (arg instanceof GepInstr) answer.append(name).append(" 的地址");
                        else if (arg.GetIrType().IsPointerType()) answer.append("指针 ").append(name);
                        else {
                            answer.append(name).append(' ');
                            if (arg instanceof Instr || arg instanceof IrParameter)
                                // 常量直接装入，形参和中间值则可从原分配的位置取出，最后按序号送到约定的传出位置。
                                answer.append("从 ").append(code(home(arg))).append(' ');
                        }
                        answer.append("送入 ").append(code(dest));
                    }
                    // 用户主函数的标签与程序启动入口分开，记录实际跳去的那个标签。有结果时再说明从返回值寄存器转到哪里。
                    String label = call.GetTargetFunction().IsMainFunction() ? "__sysy_main" : call.GetTargetFunction().GetMipsLabel();
                    return answer + "。用 " + code("jal " + label) + " 跳到被调函数，"
                        + (instr.DefValue() ? "返回后把 `$v0` 中的结果放到 " + result + "。" : "该调用无返回值。");
                }
                // 内置操作可能来自普通调用，也可能来自专门的输入输出指令。两种形式取出功能名和参数表的位置不同。
                String name = instr instanceof CallInstr c ? value(c.GetTargetFunction()) : instr.getClass().getSimpleName();
                List<IrValue> actual = instr instanceof CallInstr c ? c.GetParamList() : args;
                String arg = actual.isEmpty() ? "" : code(value(actual.get(0)));
                // 从实际指令辨认是装入系统服务号还是跳往运行库。字符串输入还要结合容量单独解释边界情况。
                String op = asm.lines().map(String::strip).filter(s -> s.startsWith("jal ") || s.startsWith("li $v0,")).findFirst().orElse("");
                String invoke = op.startsWith("li") ? "执行 " + code(op) + " 后用 `syscall` 完成输出"
                    : "执行 " + code(op) + " 调用运行库";
                if (name.equals("get_string") || name.equals("GetStringInstr"))
                    return stringInput(actual, arg, invoke) + "。";
                String what = switch (name) {
                    case "get_int", "GetIntInstr" -> "读入一个整数";
                    case "get_char", "GetCharInstr" -> "读入一个字符";
                    case "put_int", "PrintIntInstr" -> "用 `$a0` 传入并输出整数 " + arg;
                    case "put_char", "PrintCharInstr" -> "用 `$a0` 传入并输出字符 " + arg;
                    default -> "用 `$a0` 传入字符串 " + arg + " 的地址并输出";
                };
                return what + "，" + invoke + (instr.DefValue()
                    ? "，从 `$v0` 取得 " + code(value(instr)) + " 并放入 " + result : "") + "。";
            }
            case RETURN -> {
                // 先区分空返回、常量返回和已有位置的计算值，随后再说明怎样到达统一出口。
                IrValue v = ((ReturnInstr) instr).GetReturnValue();
                return (v == null ? "本处空返回，无需传递结果。" : IrSupport.isNumber(v)
                    ? "把返回常量 " + code(value(v)) + " 装入 `$v0`。"
                    : "把返回值 " + code(value(v)) + " 从 " + code(home(v)) + " 送入 `$v0`。")
                    + (asm.contains("    j ") ? "跳到统一出口。" : "顺序进入统一出口。");
            }
            default -> { return action; }
        }
    }


    /**
     * 前两个参数分别是追加的运行库代码和数据，第三个标记入口是否补了全局基址初始化。
     * 等这些内容全部到位，再从代码段开头逐行核对基本块的来源表，插入入口指令不会让后面的行号错位。
     */
    void prepare(String runtime, String runtimeData, boolean gp) {
        String text = mips.text.toString();
        CompilerTrace.event("程序入口与运行库", "", "`BackEnd.lowerModule` 和 `MipsRuntime.emit`", Set.of(),
            (gp ? "使用 $gp 相对寻址，在入口补入全局基址初始化。\n" : "")
            + "跳转到用户主函数，返回后用 10 号系统调用退出。\n"
            + text.substring(0, text.indexOf("syscall") + 7) + "\n本轮追加的运行库数据与指令\n"
            + (runtime.isEmpty() ? "  无" : runtimeData + runtime.lines().filter(l -> l.endsWith(":")).toList()),
            (gp ? "先将全局数据区首地址装入 $gp。" : "") + "程序入口用 jal 调用用户的 main，返回后将 $v0 设为 10 并执行 syscall 退出。"
                + (runtime.isEmpty() ? "本次无须额外的运行库例程。" : "按本程序的输入输出需求补入运行库例程。"));
        // 从空的来源列表起步。启动入口和函数保存现场的指令没有对应的块内运算，也要在行表中占一个位置。
        List<Site> current = List.of();
        int pos = 0;
        // 普通汇编行按顺序取走当前块的一项来源。本块记录用完后，统一出口和运行库等其他行填空值保持行数一致。
        for (String line : text.split("\n")) {
            if (line.endsWith(":") && blockLines.containsKey(line.substring(0, line.length() - 1))) {
                // 识别到已登记的基本块标签时，换成这个块的指令来源并从第一项重新开始。标签行本身没有对应的计算。
                current = blockLines.get(line.substring(0, line.length() - 1));
                pos = 0;
                rows.add(null);
            } else rows.add(pos < current.size() ? current.get(pos++) : null);
        }
    }

    /**
     * 参数依次是原行下标、原指令、替换结果和是否属于分支化简的标志。替换结果为空表示直接删除。
     * 先按变动前的下标找回原始中间指令，再结合具体操作判断是省掉重复内容，还是改变跳转方向。
     */
    void edit(int index, String old, String replacement, boolean branch) {
        changes++;
        Site site = rows.get(index);
        String rule;
        // 分支组合单独解释。其余改写按原操作码区分重复装载、重复写入、复制和掩码处理。
        if (branch) rule = "反转条件，直接转向原 j 的目标，移除多余直跳、它的延迟槽和临时标签。";
        else rule = switch (old.strip().split(" ")[0]) {
            case "andi" -> "已知值的有效位都在掩码内，改为复制或去掉等值复制。";
            case "lw" -> "该地址的值已在寄存器中，复用相同值。";
            case "sw" -> "该地址已有相同的字，省去重复写回。";
            default -> "目的寄存器已有相同值，省去重复赋值。";
        };
        // 同时保留旧内容和新的执行方式。若这行来自入口或辅助代码，允许找不到对应的块内指令。
        String answer = rule + (replacement == null ? "删除 " + code(old.strip())
            : "把 " + code(old.strip()) + " 改写成 " + code(replacement.strip())) + "。";
        var event = CompilerTrace.event(branch ? "条件分支反转" : "窥孔优化", site == null ? "" : site.function,
            (branch ? "`BranchSimplify.run`" : "`LocalPeephole.rewrite`") + " · 本轮 .text 第 " + (index + 1)
                + " 行" + (site == null ? "" : " · `" + site.position() + "`"),
            site == null ? Set.of() : CompilerTrace.lines(site.instr),
            rule + "\n原  " + old.strip() + "\n现  " + (replacement == null ? "删除" : replacement.strip()),
            answer);
        if (site != null) event.step(branch ? "BranchSimplify.run" : "LocalPeephole.rewrite",
            CompilerTrace.lines(site.instr), answer);
    }

    /**
     * 第一个参数是当前清理步骤，第二个是保持原行号的文本数组，第三个决定按空操作还是按删除标记筛选。
     * 一边遍历旧行一边把保留行的来源挪到前面，最后截掉多余尾项，使来源下标始终和汇编下标一致。
     */
    void cleanup(String step, String[] input, boolean removeNops) {
        StringBuilder removed = new StringBuilder();
        Map<Integer, Integer> removedByLine = new TreeMap<>();
        int size = rows.size();
        for (int i = 0; i < input.length; i++) {
            // 先在原行号仍有效时取出要移走的空操作。若有对应的中间指令，再按其源码行分别统计移除数量。
            if (removeNops && input[i].trim().equals("nop")) {
                Site site = rows.get(i);
                if (site != null) for (int line : CompilerTrace.lines(site.instr))
                    removedByLine.merge(line, 1, Integer::sum);
                removed.append("  .text 第 ").append(i + 1).append(" 行  ")
                    .append(site == null ? "入口、函数边界或运行库" : site.function + " " + site.position()).append('\n');

            }
        }
        int kept = 0;
        for (int i = 0; i < input.length; i++) {
            // 读取下标每行前进一次，写入下标只在保留行时前进一次。所以写入不会覆盖尚未读取的来源。
            if (removeNops ? !input[i].trim().equals("nop") : input[i] != null) rows.set(kept++, rows.get(i));
        }
        // 从写入位置到原长度的区间已经不再代表有效行，清除后剩余长度就等于新的汇编行数。
        rows.subList(kept, size).clear();
        var event = CompilerTrace.event("汇编整理", "", "`" + step + "`", Set.of(),
            "本轮 .text 行数 " + size + " → " + kept + (removeNops ? "，删除 nop 共 " + (size - kept) + " 条\n" + removed
            : "，命中改写或删除规则 " + changes + " 次。"),
            (removeNops ? "清理延迟槽时删去 " + (size - kept) + " 条 nop" :
                (step.startsWith("Local") ? "窥孔优化" : "分支简化") + "命中 " + changes + " 处")
                + "，代码段从 " + size + " 行变为 " + kept + " 行。");
        removedByLine.forEach((n, count) -> event.step("BackEnd.lowerModule", Set.of(n),
            "清理延迟槽，删去本行跳转后面的 " + count + " 条 `nop`。"));
        // 同一轮的计数到这里结束。清零以后，下一种改写只统计它自己的变化。
        changes = 0;
    }

    /**
     * 在代码段不再增加或删减指令时，按最终排列重新计算汇编文件中的实际行号。
     * 同一条中间指令可能对应连续多行汇编，每行都保留对应关系。函数发生变化时再汇总前一个函数的全部位置。
     */
    void finalLines() {
        String[] code = mips.text.toString().split("\n");
        // 代码段前面还有整个数据段和一行空行，数组下标又从零开始，换算时要把这两处差值都算上。
        long first = mips.data.chars().filter(ch -> ch == '\n').count() + 2;
        StringBuilder entries = new StringBuilder();
        Set<Integer> refs = new TreeSet<>();
        String owner = "";
        Site previous = null;
        for (int i = 0; i < code.length; i++) {
            // 代码段下标已经和来源表同步。没有来源的行参与文件行号计数，但不能硬分给某个中间指令。
            Site site = rows.get(i);
            if (site == null) continue;
            if (!owner.equals(site.function)) {
                // 先处理上一函数留下的记录，再换当前函数名并清空明细和源码行集合，防止不同函数的指令混在一起。
                if (!entries.isEmpty()) finalGroup(owner, refs, entries);
                owner = site.function;
                entries.setLength(0);
                refs.clear();
            }
            // 连续几行可能都来自同一条中间指令。只有来源改变时才切换位置，原来各行的顺序仍然保留。
            if (site != previous) {
                // 来源对象发生变化时才追加一次块内位置。后续属于同一条中间指令的汇编行只需逐行记录操作码。
                entries.append(site.position()).append('\n');
                refs.addAll(CompilerTrace.lines(site.instr));
                previous = site;
            }
            // 用第一段文本辨认操作码，把数据段与分隔行造成的偏移加到当前下标上，得到从一开始的最终行号。
            String opcode = code[i].strip().split("\\s+", 2)[0];
            if (optimized) {
                CompilerTrace.targetLine(site.instr, first + i, opcode);
                CompilerTrace.workingRegisters(site.function, site.block, site.instr, first + i, code[i]);
            }
            entries.append("  M").append(first + i).append("  ").append(opcode).append('\n');
        }
        // 最后一个函数没有下一个函数触发切换，退出循环后还要单独处理一次。
        if (!entries.isEmpty()) finalGroup(owner, refs, entries);
    }

    /**
     * 参数依次是函数名、关联的源码行和本函数按顺序收集的位置明细。筛出真正包含汇编行号的条目，排除块内位置说明。
     * 取第一项和最后一项确定行号范围，按实际条目数统计能追溯到中间指令的行数，避免把范围中间的无关行算进去。
     */
    private void finalGroup(String owner, Set<Integer> refs, StringBuilder entries) {
        var mapped = entries.toString().lines().filter(line -> line.startsWith("  M")).toList();
        String first = mapped.get(0).strip().split(" ")[0], last = mapped.get(mapped.size() - 1).strip().split(" ")[0];
        CompilerTrace.event("最终汇编行号对照", owner, "M 表示本轮目标文件的行号，从 1 开始。每行只列助记符。",
            refs, entries.toString(), "在本轮目标文件的 " + first + " 至 " + last + " 之间，有 "
                + mapped.size() + " 行可以直接对应到该函数的 IR，含内部标签。", Map.of());
    }
}
