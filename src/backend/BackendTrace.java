package backend;

import midend.llvm.instr.*;
import midend.llvm.value.*;
import optimize.IrSupport;
import optimize.RegisterAllocator;
import utils.CompilerTrace;
import static utils.CompilerTrace.code;
import static utils.CompilerTrace.value;
import java.util.*;

/**
 * 在翻译每条中间指令时记录新生成的汇编行，并将它们与原函数、基本块、指令和源码位置关联。
 * 汇编化简可能改写或删除行。同步调整来源表后，再按最终的代码段顺序与数据段长度计算文件行号。
 */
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

    /**
     * 保存函数、基本块、块内序号与原指令对象。即使后续汇编行被删掉或位置改变，
     * 仍能从这份记录找到原始计算。
     */
    private record Site(String function, String block, int index, Instr instr) {
        /** 把基本块名和块内序号拼在一起，再附上原指令的源码位置，区分同一行产生的多条中间指令。 */
        String position() { return block + " #" + index + "  " + CompilerTrace.location(instr); }
    }

    /**
     * 保存本次生成使用的汇编缓冲区和优化开关，并在报告中分开记录两次翻译，
     * 避免把基础版的栈位置和优化版的寄存器混在一起。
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
     * 从生成数据前记下的字符位置截出本次追加的声明，再根据类型计算元素数、宽度和总空间。
     * 报告同时列出对象相对全局基址的字节偏移。缓冲区里的字符位置只用于截取文本，
     * 真正的寻址用字节偏移。
     */
    void data(IrValue value, int mark, long offset) {
        if (optimized && value instanceof IrGlobalValue)
            CompilerTrace.variablePlacement("", value, "数据段 " + code(value.GetMipsLabel()) + "，字节偏移 " + offset, null);
        String layout = "按字节存放字符并在末尾补零。";
        if (value instanceof IrGlobalValue global) {
            var type = global.GetInitializer().GetIrType();
            int size = MipsFrame.sizeOf(type);
            if (type instanceof midend.llvm.type.IrArrayType array)
                layout = "数组含 " + array.GetArraySize() + " 个元素，每个占 "
                    + MipsFrame.sizeOf(array.GetElementType()) + " 字节，共 " + size + " 字节。";
            else layout = "初始值为 " + code(CompilerTrace.value(global.GetInitializer())) + "，占 " + size + " 字节。";
            String emitted = mips.data.substring(mark);
            if (emitted.contains(".space ")) layout += "末尾的零值区域用 " + code(emitted.substring(emitted.lastIndexOf(".space ")).strip()) + " 预留。";
        }
        CompilerTrace.event("全局数据与字符串", "", "`BackEnd.emitData` · `" + value.GetIrName() + "` → `"
            + value.GetMipsLabel() + "`", CompilerTrace.lines(value),
            "相对数据起点偏移 " + offset + " 字节，.word 占 4 字节，.byte 占 1 字节，.space 按字节预留。\n"
                + value + "\n" + mips.data.substring(mark),
            "把 " + code(value(value)) + " 放在数据段内偏移 " + offset + " 字节处，使用标签 "
                + code(value.GetMipsLabel()) + " 定位。" + layout);
    }

    /**
     * 从栈帧布局和寄存器分配表还原函数入口的存储状态。统计传出区、局部对象和溢出值的位置，
     * 再将每个形参的传入位置与接收位置配对。
     * 对经栈传递的值，按帧长换算移动栈顶前后的相对偏移。对经寄存器传递的值，记录是否搬运、
     * 写回或原位使用。
     */
    void frame(IrFunction f, MipsFrame layout, RegisterAllocator allocation, List<IrBasicBlock> blocks,
               String entry, String prologue, boolean memo, boolean pure) {
        function = f.GetIrName();
        frame = layout;
        allocator = allocation;
        if (optimized) CompilerTrace.variableLayoutStarted();
        int count = 0;
        StringBuilder slots = new StringBuilder();
        for (IrBasicBlock block : f.GetBasicBlocks()) for (Instr instr : block.GetInstrList()) {
            if (instr instanceof CallInstr call && MipsRuntime.Builtin.forFunction(call.GetTargetFunction().GetIrName()) == null)
                count = Math.max(count, call.GetParamList().size());
            // 局部对象即使保留了栈位置，实际读写也可能在寄存器中完成，所以这里同时列出两种信息。
            if (instr instanceof AllocateInstr a) {
                slots.append("  局部对象 ").append(a.GetIrName()).append("  ").append(a.GetTargetType())
                    .append("  有效字节=").append(MipsFrame.sizeOf(a.GetTargetType()))
                    .append("，起点 ").append(frame.offsetOf(a)).append("($sp)");
                if (optimized && allocator.registers.containsKey(a)) slots.append("，读写使用 ").append(allocator.registers.get(a));
                slots.append('\n');
            } else if (instr.DefValue() && frame.constantAddress(instr) == null &&
                       (!optimized || !allocator.registers.containsKey(instr))) {
                slots.append("  结果槽 ").append(instr.GetIrName()).append(" → ").append(frame.offsetOf(instr)).append("($sp)\n");
            }
        }
        int outgoing = (optimized ? Math.max(count, 4) : count) * MipsFrame.WORD_BYTES;
        StringBuilder text = new StringBuilder("入口标签 ").append(entry).append("，以下偏移相对减去帧大小后的新 $sp。\n")
            .append("普通调用最多 ").append(count).append(" 个实参，传出参数区 ").append(outgoing)
            .append(" 字节").append(optimized ? "（至少 4 个字）" : "").append("。\n").append(slots)
            .append("  被调用者保存区 ").append(frame.savedOffsets).append("，$ra 预留 ").append(frame.returnAddress)
            .append("($sp)\n  帧大小 = align8(").append(frame.returnAddress).append(" + 4) = ").append(frame.size)
            .append(" 字节。叶函数最终是否保留 $ra 读写见函数尾声。\n");
        StringBuilder answer = new StringBuilder("进入 ").append(code(value(f))).append(" 时，把 `$sp` 下移 ")
            .append(frame.size).append(" 字节建立栈帧。")
            .append(outgoing == 0 ? "不预留传出参数区。" : "其中 " + outgoing + " 字节留给传出参数。");
        if (f.GetParameterList().isEmpty()) answer.append("此函数没有形参。");
        // 将实参到达入口时的位置与形参参与后续计算时的位置分别记录，保留两者之间的搬运关系。
        for (int i = 0; i < f.GetParameterList().size(); i++) {
            IrValue parameter = f.GetParameterList().get(i);
            String dest = home(parameter);
            if (optimized) {
                String from = i < 4 ? "$a" + i : frame.offsetOf(parameter) + "($sp)";
                String place = from.equals(dest) ? "形参使用 " + code(dest)
                    : "形参从 " + code(from) + " 转入 " + code(dest);
                CompilerTrace.variablePlacement(function, parameter, place, savedRegister(parameter));
            }
            answer.append("第 ").append(i + 1).append(" 个形参 ").append(code(value(parameter)));
            if (optimized && i < 4) {
                String incoming = "$a" + i;
                answer.append(incoming.equals(dest) ? " 直接使用 " + code(dest) : " 从 " + code(incoming) + " 转入 " + code(dest));
            } else {
                String stack = frame.offsetOf(parameter) + "($sp)";
                answer.append(" 由调用者写在 ").append(code(4 * i + "($sp)")).append("，建栈后偏移为 ")
                    .append(frame.size).append(" + ").append(4 * i).append(" = ").append(frame.offsetOf(parameter))
                    .append("，从 ").append(code(stack)).append(stack.equals(dest) ? " 取用" : " 读入 " + code(dest));
            }
            answer.append("。");
            String from = optimized && i < 4 ? "$a" + i : "调用处 " + (4 * i) + "($sp) = 新栈顶 + "
                + frame.size + " + " + 4 * i + " = " + frame.offsetOf(parameter) + "($sp)";
            text.append("  第 ").append(i + 1).append(" 个形参 ").append(parameter.GetIrName())
                .append("  ").append(from).append(" → ").append(home(parameter)).append('\n');
        }
        if (optimized) text.append("FunctionEffects 对纯标量函数的判定=").append(pure ? "是" : "否").append('\n');
        if (memo) text.append("RecursiveMemoization.emitLookup 建立 256 项、每项 16 字节的缓存。先查有效位和实参，命中直接返回，未命中进入函数体。\n");
        // 同时记录原基本块顺序和实际输出顺序。重新排列后，紧邻目标块的跳转可能转为顺序执行。
        text.append("原块序 ").append(CompilerTrace.names(f.GetBasicBlocks())).append("\n")
            .append(optimized ? "BlockLayout.order 排列 " : "依次输出 ").append(CompilerTrace.names(blocks))
            .append("\n入口实际发出（此时暂存 $ra）\n").append(prologue);
        if (memo) answer.append("递归调用先用实参查 256 项结果缓存，命中直接返回，未命中才建栈执行函数体。");
        if (!blocks.equals(f.GetBasicBlocks())) answer.append("基本块按 ").append(CompilerTrace.names(blocks)).append(" 重排。");
        CompilerTrace.event("栈帧与形参接收", function, "`MipsFrame` 分配槽，`BackEnd.emitFunction` 建栈并搬入参数。",
            CompilerTrace.lines(f), text.toString(), answer.toString());
    }

    private String savedRegister(IrValue value) {
        String register = allocator.registers.get(value);
        Integer offset = frame.savedOffsets.get(register);
        return offset == null ? null : code("sw " + register + ", " + offset + "($sp)")
            + " 保存旧值，返回时用 " + code("lw " + register + ", " + offset + "($sp)") + " 恢复";
    }

    /** 直接读取已确定的寄存器和栈位置。局部栈槽即使未被读写，也会占用帧空间。 */
    private void recordVariable(Instr instr) {
        if (!instr.DefValue()) return;
        String register = allocator.registers.get(instr);
        String position;
        if (instr instanceof AllocateInstr allocation) {
            String stack = code(frame.offsetOf(allocation) + "($sp)");
            position = register != null && allocator.slots.contains(allocation)
                ? "变量读写用 " + code(register) + "，帧内预留 " + stack
                : "对象位于 " + stack + "，占 " + MipsFrame.sizeOf(allocation.GetTargetType()) + " 字节";
        } else {
            position = "计算值使用 " + code(home(instr));
        }
        CompilerTrace.variablePlacement(function, instr, position, savedRegister(instr));
    }


    /**
     * 将入口备份和出口恢复按寄存器与偏移配对，再用实际带链接跳转的次数说明返回地址是否需要保护，
     * 附上真正生成的出口代码。
     */
    void exit(int calls, boolean preserve, boolean memo, String epilogue) {
        StringBuilder answer = new StringBuilder();
        frame.savedOffsets.forEach((reg, offset) -> answer.append("入口将 ").append(code(reg)).append(" 保存到 ")
            .append(code(offset + "($sp)")).append("，返回时从原处恢复。"));
        answer.append("本函数发出 ").append(calls).append(" 条 `jal` 或 `jalr`，")
            .append(preserve ? "用 " + code(frame.returnAddress + "($sp)") + " 保存和恢复 `$ra`。" : "省去 `$ra` 的保存和恢复。")
            .append("最后把 `$sp` 加回 ").append(frame.size).append(" 字节，用 `jr $ra` 返回。");
        CompilerTrace.event("函数尾声与寄存器恢复", function, "`BackEnd.emitFunction` · 统一返回出口", Set.of(),
            "此函数发出 " + calls + " 条 jal/jalr。" + (preserve
                ? "保留入口 sw $ra，并在返回时从 " + frame.returnAddress + "($sp) 恢复 $ra。"
                : "删除入口暂存 $ra 的指令，出口也省略对应的 lw。")
            + (memo ? "\nRecursiveMemoization.emitStore 用实参定位缓存项，写入键、返回值和有效位。" : "")
            + "\n恢复 " + frame.savedOffsets + "，$sp 加回 " + frame.size + "，jr $ra 返回。\n" + epilogue, answer.toString());
    }

    /**
     * 按值的种类还原它在哪里。先识别立即数和标签，再查分配寄存器、可计算的固定地址和栈槽，
     * 让报告能解释每个操作数的来源。
     */
    private String home(IrValue value) {
        if (IrSupport.isNumber(value)) return "立即数 " + MipsFrame.integerConstant(value);
        if (value instanceof IrBasicBlock || value instanceof IrFunction) return "标签 " + value.GetIrName();
        if (optimized && allocator.registers.containsKey(value)) return allocator.registers.get(value);
        MipsFrame.Address address = frame.constantAddress(value);
        if (address != null) return address.label() == null ? "地址 $sp + " + address.offset()
            : "地址 " + address.label() + " + " + address.offset();
        if (value instanceof IrParameter || value instanceof Instr instr && instr.DefValue())
            return frame.offsetOf(value) + "($sp)";
        return value.GetIrName();
    }

    /** 记下当前代码段的字符长度并清空步骤，翻译结束后就能截出这一条中间指令独自产生的汇编。 */
    void startInstruction() {
        start = mips.text.length();
        steps.setLength(0);
    }

    /** 把当前选中的指令形式、移位量或寻址方式依次追加，保留生成过程中每一步的实际选择。 */
    void step(String description) { steps.append("  · ").append(description).append('\n'); }

    /**
     * 遍历本次调用的实际参数，记录各值原来的位置和传出位置。普通调用按优化模式区分寄存器与栈，
     * 内置调用按参数寄存器说明。
     */
    void arguments(List<IrValue> args, boolean builtin) {
        for (int i = 0; i < args.size(); i++) {
            IrValue arg = args.get(i);
            String dest = builtin || optimized && i < 4 ? "$a" + i
                : "经 $t0 写入 " + 4 * i + "($sp)，字节偏移 = " + i + " × 4";
            step("第 " + (i + 1) + " 个实参 " + arg.GetIrName() + "（" + home(arg) + "）→ " + dest);
        }
    }

    /**
     * 从本条指令开始生成时的位置截取新增的汇编。每个新增行都登记同一条中间指令作为来源，
     * 再按种类整理操作数、计算步骤和结果位置。
     * 某条指令若已合并到其他操作中，仍保留其翻译决定，但不会给它分配独立的汇编行。
     */
    void instruction(IrBasicBlock block, int index, IrBasicBlock next, Instr instr, boolean fused) {
        if (optimized && !fused) recordVariable(instr);
        Site site = new Site(function, block.GetIrName(), index, instr);
        String asm = mips.text.substring(start);
        List<Site> emitted = blockLines.computeIfAbsent(site.block(), ignored -> new ArrayList<>());
        // 一条地址计算可能同时产生移位和加法，两行都指向这一次取址。
        // 没有独立汇编的指令仍可在后面的说明中找到。
        asm.lines().forEach(line -> emitted.add(site));
        List<IrValue> args = instr.GetUseValueList();
        String topic;
        String method = "emitInstruction";
        String action;
        switch (instr.GetInstrType()) {
            case ALLOCATE -> {
                topic = "局部变量与栈槽";
                action = "栈帧已预留 " + frame.offsetOf(instr) + "($sp)，本条不再调整栈顶。";
            }
            case LOAD, STORE -> {
                topic = "访存与标量读写";
                method = "accessMemory";
                action = instr instanceof LoadInstr ? "读取 " + args.get(0).GetIrName() + " 指向的内容。"
                    : "把 " + args.get(0).GetIrName() + " 写入 " + args.get(1).GetIrName() + " 指向的位置。";
            }
            case GEP -> {
                topic = "数组寻址";
                method = "emitAddress";
                int width = MipsFrame.sizeOf(GepInstr.GetTargetType(args.get(0)));
                action = "元素地址 = " + args.get(0).GetIrName() + " + 有符号下标 " + args.get(1).GetIrName()
                    + " × " + width + " 字节。";
                // 常量位移已经合入地址描述，本条只登记计算结果的位置，实际读写由后续访存指令记录。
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
                if (!fused) method = "emitCompare";
                action = fused ? "比较结果仅供紧接着的条件跳转使用，延迟到分支一起生成。"
                    : "计算比较 " + ((CompareInstr) instr).GetCompareOp() + "，得到 0 或 1。";
            }
            case EXTEND, TRUNC -> {
                topic = "类型转换";
                action = "将 " + args.get(0).GetIrType() + " 的值装入结果寄存器，按目标类型 " + instr.GetIrType() + " 保存。";
            }
            case JUMP, BRANCH -> {
                topic = "分支跳转与块布局";
                if (instr instanceof BranchInstr b) {
                    method = "emitBranch";
                    action = "条件 " + b.GetCond().GetIrName() + "，真 → " + b.GetTrueBlock().GetIrName()
                        + "，假 → " + b.GetFalseBlock().GetIrName();
                } else action = "目标 " + ((JumpInstr) instr).GetTargetBlock().GetIrName();
                action += "，顺序下一块 " + (next == null ? "无" : next.GetIrName())
                    + (asm.isEmpty() ? "，直接顺序落入。" : "。");
            }
            case CALL -> {
                boolean builtin = MipsRuntime.Builtin.forFunction(((CallInstr) instr).GetTargetFunction().GetIrName()) != null;
                topic = builtin ? "输入输出" : "函数调用与实参传递";
                method = builtin ? "emitCall → BackEnd.emitBuiltin" : "emitCall";
                action = "调用 " + ((CallInstr) instr).GetTargetFunction().GetIrName()
                    + (instr.DefValue() ? "，返回值从 $v0 接收。" : "，无返回值。");
            }
            case RETURN -> {
                topic = "返回值与跳转";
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
        StringBuilder info = new StringBuilder("IR  ").append(instr.toString().strip()).append('\n').append(action).append('\n');
        for (IrValue v : args) {
            // 无返回值的返回指令保留了一个空操作数，跳过它就不会把空值当作需要查找的寄存器。
            if (v == null) continue;
            info.append("  操作数 ").append(v.GetIrName()).append(" → ");
            if (v instanceof CompareInstr && instr instanceof BranchInstr && fused) info.append("与本分支合并");
            else info.append(home(v));
            info.append('\n');
        }
        info.append(steps);
        if (instr.DefValue() && !fused) info.append("  结果 ").append(instr.GetIrName()).append(" → ").append(home(instr)).append('\n');
        info.append("本条发出的 MIPS\n").append(asm.isEmpty() ? "  无独立指令" : asm);
        CompilerTrace.event(topic, function, "`" + site.position() + "` · `BackEnd." + method + "`",
            CompilerTrace.lines(instr), info.toString(), explain(instr, asm, fused, action));
    }


    /**
     * 结合原表达式、实际发出的汇编和寄存器分配，推导指令采用的翻译方式。
     * 同样读取高位寄存器，若前面执行除法则得到余数，若前面执行乘法则取得乘积高位。
     * 结合相邻运算才能区分两种含义。
     */
    private String explain(Instr instr, String asm, boolean fused, String action) {
        List<IrValue> args = instr.GetUseValueList();
        String result = instr.DefValue() && !fused ? code(home(instr)) : "";
        String expression = code(CompilerTrace.expression(instr));
        switch (instr.GetInstrType()) {
            case ALLOCATE -> {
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
                // 先检查标量槽有没有分到寄存器。若有，即使中间代码写着读写内存，
                // 汇编中也可能只剩搬运或根本无需搬运。
                if (optimized && allocator.slots.contains(pointer) && allocator.registers.containsKey(pointer)) {
                    String reg = code(allocator.registers.get(pointer));
                    return (load ? "从 " + reg + " 读取 " + object + "，结果留在 " + result
                        : "把 " + src + " 写入保存 " + object + " 的寄存器 " + reg)
                        + (asm.isBlank() ? "。源和目标共用寄存器，省去复制。" : "。");
                }
                var memory = asm.lines().map(String::strip).filter(line ->
                    load ? line.startsWith("lw ") || line.startsWith("lbu ")
                         : line.startsWith("sw ") || line.startsWith("sb ")).toList();
                String op = memory.isEmpty() ? code(home(pointer)) : code(memory.get(memory.size() - 1));
                if (!load) return "用 " + op + " 把 " + src + (src.equals(object) ? " 的值写入它的局部槽。" : " 写到 " + object + "。");
                String alias = value(instr);
                return "用 " + op + " 读取 " + object + "，"
                    + (alias.equals(value(pointer)) ? "结果" : "所得的 " + code(alias)) + " 保存在 " + result + "。";
            }
            case GEP -> {
                IrValue base = args.get(0), index = args.get(1);
                int width = MipsFrame.sizeOf(GepInstr.GetTargetType(base));
                if (base instanceof midend.llvm.constant.IrConstantString && frame.constantAddress(instr) != null)
                    return "字符串 " + code(value(base)) + " 的地址已确定为 " + result + "，传参时直接取址。";
                String prefix = "求 " + expression + " 的地址时，每个元素占 " + width + " 字节。";
                // 固定下标按元素宽度算出字节位移。动态下标结合已记录的寻址步骤，
                // 区分完整地址与推迟到访存时补齐的固定部分。
                if (IrSupport.isNumber(index)) {
                    int delta = IrSupport.signedNumber(index) * width;
                    return prefix + "下标 " + code(value(index)) + " 对应 " + delta + " 字节的偏移，"
                        + (frame.constantAddress(instr) == null ? "在运行时加到基址上，结果在 " : "编译时与基址合并为 ") + result + "。";
                }
                String op = width == 1 ? "直接用作字节偏移" : width == 4 ? "左移 2 位，相当于乘 4" : "乘以 " + width;
                boolean delayed = steps.indexOf("留给访问指令") >= 0;
                return prefix + "把 " + code(home(index)) + " 中的下标 " + code(value(index)) + " " + op
                    + "，再与 " + code(value(base)) + " 的基址（" + code(home(base)) + "）结合。"
                    + (delayed ? "先把基址寄存器和动态偏移的和放入 " + result + "，固定偏移留给访存指令。"
                               : "相加得到的地址放入 " + result + "。");
            }
            case ALU -> {
                String op = ((AluInstr) instr).GetOpName();
                String rule;
                // 按原运算和已发出的指令识别实际采用的运算序列，区分直接运算、移位加减和常量除余替换。
                String shift = asm.lines().map(String::strip).filter(s -> s.startsWith("sll ")).findFirst().orElse("");
                if (op.equals("mul") && !shift.isEmpty()) {
                    rule = "左移 " + shift.substring(shift.lastIndexOf(' ') + 1) + " 位";
                    if (asm.contains("subu ")) rule += "再做减法";
                    else if (asm.contains("addu ")) rule += "再做加法";
                    rule += "，乘法由 " + code(shift) + " 等指令完成";
                } else if (asm.contains("mflo ")) rule = "执行除法并从 LO 取商";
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
                return "判断 " + expression + " 时，" + (fused ? "把比较合并到紧随其后的分支，不单独保存布尔值。"
                    : "将真、假分别编码为 1、0，存入 " + result + "。");
            }
            case EXTEND, TRUNC -> {
                return "把 " + code(value(args.get(0))) + " 从 " + code(args.get(0).GetIrType().toString())
                    + " 转换为 " + code(instr.GetIrType().toString()) + "，"
                    + (instr instanceof TruncInstr ? "截取低位" : "扩展位宽") + "后放入 " + result + "。";
            }
            case JUMP -> { return "从本块转到 " + code(((JumpInstr) instr).GetTargetBlock().GetIrName())
                + (asm.isEmpty() ? "。目标紧接当前块，省去跳转指令。" : "，生成无条件跳转。"); }
            case BRANCH -> {
                BranchInstr branch = (BranchInstr) instr;
                return "判断 " + code(value(branch.GetCond())) + "，成立进入 " + code(branch.GetTrueBlock().GetIrName())
                    + "，否则进入 " + code(branch.GetFalseBlock().GetIrName()) + "。"
                    + (fused ? "比较与分支共同生成，直接使用比较的操作数。" : "");
            }
            case CALL, IO -> {
                if (instr instanceof CallInstr call && MipsRuntime.Builtin.forFunction(call.GetTargetFunction().GetIrName()) == null) {
                    List<IrValue> actual = call.GetParamList();
                    boolean recursive = function.equals(call.GetTargetFunction().GetIrName());
                    StringBuilder answer = new StringBuilder(recursive ? "递归调用 " : "调用 ")
                        .append(code(value(call.GetTargetFunction()))).append(" 时，");
                    if (actual.isEmpty()) answer.append("不传实参");
                    // 按实参顺序逐个说明传递的位置。传数组元素的地址和传元素中读出的数是两种不同的操作。
                    for (int i = 0; i < actual.size(); i++) {
                        if (i != 0) answer.append("，");
                        IrValue arg = actual.get(i);
                        String dest = optimized && i < 4 ? "$a" + i : (4 * i) + "($sp)";
                        answer.append("第 ").append(i + 1).append(" 个实参 ");
                        if (arg instanceof GepInstr) answer.append(code(value(arg))).append(" 的地址");
                        else if (arg.GetIrType().IsPointerType()) answer.append("指针 ").append(code(value(arg)));
                        else answer.append(code(value(arg))).append(' ');
                        answer.append("送入 ").append(code(dest));
                    }
                    String label = call.GetTargetFunction().IsMainFunction() ? "__sysy_main" : call.GetTargetFunction().GetMipsLabel();
                    return answer + "。用 " + code("jal " + label) + " 跳到被调函数，"
                        + (instr.DefValue() ? "返回后把 `$v0` 中的结果放到 " + result + "。" : "该调用无返回值。");
                }
                String name = instr instanceof CallInstr c ? value(c.GetTargetFunction()) : instr.getClass().getSimpleName();
                List<IrValue> actual = instr instanceof CallInstr c ? c.GetParamList() : args;
                String arg = actual.isEmpty() ? "" : code(value(actual.get(0)));
                String what = switch (name) {
                    case "get_int", "GetIntInstr" -> "读入一个整数";
                    case "get_char", "GetCharInstr" -> "读入一个字符";
                    case "get_string", "GetStringInstr" -> "将输入字符串写到 " + arg + " 指向的缓冲区";
                    case "put_int", "PrintIntInstr" -> "用 $a0 传入并输出整数 " + arg;
                    case "put_char", "PrintCharInstr" -> "用 $a0 传入并输出字符 " + arg;
                    default -> "用 $a0 传入字符串 " + arg + " 的地址并输出";
                };
                String op = asm.lines().map(String::strip).filter(s -> s.startsWith("jal ") || s.startsWith("li $v0,")).findFirst().orElse("");
                return what + "，" + (op.startsWith("li") ? "执行 " + code(op) + " 后用 syscall 完成输出"
                    : "执行 " + code(op) + " 调用运行库") + (instr.DefValue()
                    ? "，从 $v0 取得 " + code(value(instr)) + " 并放入 " + result : "") + "。";
            }
            case RETURN -> {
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
     * 等全局基址初始化和运行库都已插入后，从头扫描代码段。遇到已登记的块标签，
     * 就从该块的第一条来源记录开始配对。
     * 入口、出口或辅助代码没有对应的块内指令时保留空位置，使来源表与真实行号始终对齐。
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
        List<Site> current = List.of();
        int pos = 0;
        for (String line : text.split("\n")) {
            if (line.endsWith(":") && blockLines.containsKey(line.substring(0, line.length() - 1))) {
                current = blockLines.get(line.substring(0, line.length() - 1));
                pos = 0;
                rows.add(null);
            } else rows.add(pos < current.size() ? current.get(pos++) : null);
        }
    }

    /**
     * 汇编行被改写或删除时，先按旧行号找回中间指令，再根据分支模式或操作码说明原因，
     * 保存原指令和替换后的内容供对照。
     */
    void edit(int index, String old, String replacement, boolean branch) {
        changes++;
        Site site = rows.get(index);
        String rule;
        if (branch) rule = "反转条件，直接转向原 j 的目标，移除多余直跳、它的延迟槽和临时标签。";
        else rule = switch (old.strip().split(" ")[0]) {
            case "andi" -> "已知值的有效位都在掩码内，改为复制或去掉等值复制。";
            case "lw" -> "该地址的值已在寄存器中，复用相同值。";
            case "sw" -> "该地址已有相同的字，省去重复写回。";
            default -> "目的寄存器已有相同值，省去重复赋值。";
        };
        CompilerTrace.event(branch ? "条件分支反转" : "窥孔优化", site == null ? "" : site.function,
            (branch ? "`BranchSimplify.run`" : "`LocalPeephole.rewrite`") + " · 本轮 .text 第 " + (index + 1)
                + " 行" + (site == null ? "" : " · `" + site.position() + "`"),
            site == null ? Set.of() : CompilerTrace.lines(site.instr),
            rule + "\n原  " + old.strip() + "\n现  " + (replacement == null ? "删除" : replacement.strip()),
            rule + (replacement == null ? "删除 " + code(old.strip()) : "把 " + code(old.strip()) + " 改写成 " + code(replacement.strip())) + "。");
    }

    /**
     * 根据实际保留下来的汇编行同步压缩来源表。普通整理跳过已删除的行，清理延迟槽时跳过空操作。
     * 读位置遍历全部旧行，写位置只随保留的行前进，末尾多余的记录统一截掉。
     */
    void cleanup(String step, String[] input, boolean removeNops) {
        StringBuilder removed = new StringBuilder();
        int size = rows.size();
        for (int i = 0; i < input.length; i++) {
            if (removeNops && input[i].trim().equals("nop")) {
                Site site = rows.get(i);
                removed.append("  .text 第 ").append(i + 1).append(" 行  ")
                    .append(site == null ? "入口、函数边界或运行库" : site.function + " " + site.position()).append('\n');

            }
        }
        int kept = 0;
        for (int i = 0; i < input.length; i++) {
            if (removeNops ? !input[i].trim().equals("nop") : input[i] != null) rows.set(kept++, rows.get(i));
        }
        rows.subList(kept, size).clear();
        CompilerTrace.event("汇编整理", "", "`" + step + "`", Set.of(),
            "本轮 .text 行数 " + size + " → " + kept + (removeNops ? "，删除 nop 共 " + (size - kept) + " 条\n" + removed
            : "，命中改写或删除规则 " + changes + " 次。"),
            (removeNops ? "清理延迟槽时删去 " + (size - kept) + " 条 nop" :
                (step.startsWith("Local") ? "窥孔优化" : "分支简化") + "命中 " + changes + " 处")
                + "，代码段从 " + size + " 行变为 " + kept + " 行。");
        changes = 0;
    }

    /**
     * 按最终代码段顺序找回每条汇编对应的函数和中间指令。先加数据段行数与分隔空行，
     * 再将从零开始的下标换算为文件行号。
     */
    void finalLines() {
        String[] code = mips.text.toString().split("\n");
        // 数据段的换行数决定代码段之前已有的行数，再计入段间空行和文件行号从一开始的差值。
        long first = mips.data.chars().filter(ch -> ch == '\n').count() + 2;
        StringBuilder entries = new StringBuilder();
        Set<Integer> refs = new TreeSet<>();
        String owner = "";
        Site previous = null;
        for (int i = 0; i < code.length; i++) {
            Site site = rows.get(i);
            if (site == null) continue;
            if (!owner.equals(site.function)) {
                if (!entries.isEmpty()) finalGroup(owner, refs, entries);
                owner = site.function;
                entries.setLength(0);
                refs.clear();
            }
            // 一条中间指令生成的多行汇编连续出现时，只写一次来源位置，下面逐行列出最终行号和操作码。
            if (site != previous) {
                entries.append(site.position()).append('\n');
                refs.addAll(CompilerTrace.lines(site.instr));
                previous = site;
            }
            entries.append("  M").append(first + i).append("  ").append(code[i].strip().split("\\s+", 2)[0]).append('\n');
        }
        if (!entries.isEmpty()) finalGroup(owner, refs, entries);
    }

    /**
     * 从同一函数已有来源记录的汇编中提取首行、末行和条数，再连同源码行集合写入报告。
     * 范围只反映已建立对应关系的指令。
     */
    private void finalGroup(String owner, Set<Integer> refs, StringBuilder entries) {
        var mapped = entries.toString().lines().filter(line -> line.startsWith("  M")).toList();
        String first = mapped.get(0).strip().split(" ")[0], last = mapped.get(mapped.size() - 1).strip().split(" ")[0];
        CompilerTrace.event("最终汇编行号对照", owner, "M 表示本轮目标文件的行号，从 1 开始。每行只列助记符。",
            refs, entries.toString(), "在本轮目标文件的 " + first + " 至 " + last + " 之间，有 "
                + mapped.size() + " 行可以直接对应到该函数的 IR，含内部标签。", Map.of());
    }
}
