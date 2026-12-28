package optimize;

import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.instr.io.*;
import midend.llvm.value.*;
import utils.CompilerTrace;
import static utils.CompilerTrace.code;
import static utils.CompilerTrace.value;

import java.util.*;
import java.util.function.BooleanSupplier;

/** 变换前先保存指令对象、所在块和当时的文本。变换结束后按对象找回同一条指令，就能区分移动、改写、新增和删除。 */
final class OptimizationTrace {
    /** 每一项把变换名称、具体实现位置和判断规则放在一起，同一项在不同轮次仍能相互对应。 */
    enum Pass {
        UNUSED("删除不可达函数", "OptimizeManager.removeUnusedFunctions", "从 main 沿 call 遍历。函数列表中未被访问的定义整段移除。"),
        TAIL("尾递归消除", "TailRecursion.run", "给形参分配槽。把尾调用的实参存入相应槽，删除递归调用与返回，改跳循环头。"),
        CACHE("全局标量缓存", "ScalarGlobalCache.run", "叶函数入口把重复访问的全局标量读入局部槽，重定向读写，在返回前写回修改过的值。"),
        LOCAL("全局变量局部化", "GlobalLocalization.run", "筛选仅由 main 直接读写的全局标量，入口建立槽并写入初值，使用点改指向槽。"),
        CFG("控制流简化", "OptimizeManager.simplifyControlFlow", "截去终结指令后的代码，折叠已确定的分支，从入口找可达块，合并只有单一前驱、单一后继的直跳边。"),
        PROP("标量传播与重复读取", "OptimizeManager.propagateMemory", "对所有前驱出口取相同的槽值，在块内按 store 更新。沿替换链找到最终值并重定向 load 的使用者。"),
        FOLD("常量折叠与公共子表达式", "OptimizeManager.foldAndNumber", "先算常量、化简恒等式或线性组合。剩余纯表达式按操作、类型、操作数编号，复用支配当前块的同式结果。"),
        MEMORY("内存转发与覆盖写删除", "MemoryForwarding.run", "用基址、偏移和类型匹配之前的值。写入使可能重叠的记录失效，普通调用清空记录，同块再次写入可覆盖旧 store。"),
        DIV("商余复用", "DivisionRemainders.run", "在块内按符号性、被除数、除数查商，按 被除数 − 商 × 除数 生成余数。"),
        DEAD("死代码删除", "OptimizeManager.removeDead", "ArrayUses 先清只写数组。由 OUT 逆扫去掉不活跃标量写入，再从调用和无结果指令沿操作数回溯，删除未标记定义。"),
        AFFINE("仿射循环化简", "AffineLoops.run", "从循环头比较和循环体更新识别归纳变量，将各槽写入表示为线性式。按实际命中的路径构造等价的循环结束值。"),
        GLOBAL("只读全局量常量传播", "GlobalConstants.run", "检查写入与地址用途。能确定元素及偏移时取初值，用它替换对应 load 的所有使用。"),
        INLINE("单块函数内联", "SmallFunctionInline.run", "形参映射到实参。复制指令并重映射操作数，返回表达式替换 call 结果，调用位置插入复制的指令。"),
        MULTI("多块函数内联", "ControlFlowInline.run", "拆出调用后续块，克隆被调函数的块与定义，修补跳转和数据引用。返回路径汇入后续块，非空返回值经局部槽传递。"),
        EVAL("常量实参调用求值", "ConstantCallEvaluation.run", "在编译期模拟符合条件的调用，得到确定返回值后替换 call 并移除调用。"),
        HOIST("循环不变式外提", "OptimizeManager.hoistInvariants", "用支配关系找回边。检查操作数在循环外定义且可到达前置块，将纯计算或稳定读取放到唯一前置块的终结指令之前。"),
        LOOP_CALL("循环不变调用缓存", "LoopInvariantCalls.run", "在前置块清有效标志。首次经过调用点计算并保存结果、置位，后续经分支复用结果。"),
        UNROLL("小循环展开", "SmallLoopUnroll.run", "由初值、步长、比较测试计算次数。逐轮把计数值换为常量，复制循环体并重映射定义，最后直跳出口。");

        final String topic, method, description;
        /**
         * 三个参数分别是本次变换的名称、实际执行它的方法和判断规则。每种变换保留同一份定义，
         * 后面统计执行次数、核对改写原因时都按这个枚举项归类，同一种变换重复执行也能对应起来。
         */
        Pass(String topic, String method, String description) {
            this.topic = topic;
            this.method = method;
            this.description = description;
        }
    }

    /** 保存指令当时所在的块、块内序号和文本，原对象后来被改写时仍能查到原来的内容。 */
    private record Site(String block, int index, String text) {
        /** 把记录中保存的基本块名和从一开始的指令序号合在一起返回。即使一条指令后来移动到别的块，旧记录仍然保留当时的位置。 */
        String place() { return block + " 第 " + index + " 条"; }
    }

    /** 按顺序保留基本块，再用指令对象查它当时的位置。这样既能认出块的重排，也能认出块内的指令改写。 */
    private static final class Snapshot {
        final List<String> blocks = new ArrayList<>();
        final Map<Instr, Site> instructions = new LinkedHashMap<>();

        /**
         * 参数是准备对照的函数。按当前排列写下各块名字，另外以指令对象为键，保存它当时的块名、块内序号和完整文本。
         * 块顺序可以判断结构有无变化，对象身份可以识别同一条指令，保留旧文本则能发现就地更换操作数的情况。
         */
        Snapshot(IrFunction function) {
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                // 每进入一个块都重新从零开始计数，登记前先加一。立即取出这一刻的指令文本，避免以后同一对象被改写时丢掉原内容。
                blocks.add(block.GetIrName());
                int index = 0;
                for (Instr instr : block.GetInstrList())
                    instructions.put(instr, new Site(block.GetIrName(), ++index, instr.toString().strip()));
            }
        }
    }

    private static final Map<Pass, Integer> calls = new LinkedHashMap<>();
    private static final Map<Pass, Integer> hits = new EnumMap<>(Pass.class);
    private static final Map<IrFunction, StringBuilder> decisions = new IdentityHashMap<>();
    private static final Map<Instr, String> explanations = new LinkedHashMap<>();
    private static final Map<List<String>, Integer> inlineCounts = new HashMap<>();
    private static final Map<IrFunction, Instr> loopOrigins = new IdentityHashMap<>();
    private static final StringBuilder schedule = new StringBuilder();
    private static String phase;
    private static int serial;
    private static int simplification;

    /**
     * 一次新的模块处理从这里开始。清空各项的调用次数、实际改变次数和内联位置计数，再把调度序号和函数内化简次数归零。
     * 这样同一进程连续处理多个模块时，前一个模块的轮数和调用位置不会被算到本轮。
     */
    static void begin() {
        if (!CompilerTrace.active()) return;
        calls.clear();
        inlineCounts.clear();
        hits.clear();
        // 调度编号每次尝试都加一，化简次数只在重新进入整组函数化简时增加，两个计数的含义不同。
        serial = simplification = 0;
        schedule.setLength(0);
        CompilerTrace.section("优", "optimization", "第二阶段 · IR 优化");
        CompilerTrace.write("每项先列本轮实际判定，再按基本块核对前后差异。位置按该次变换前、后的块内序号计数。无变化的调用汇总在统计表。\n\n");
        // 第一项工作从主函数检查可达性，先把当前阶段设为入口清理，后面的调度就能关联到这一步。
        phase("入口清理");
    }

    /** 参数是接下来这一组变换的阶段名称。保存当前阶段，随后每次尝试都用它区分同一个算法在不同时间发生的修改。 */
    static void phase(String label) {
        phase = label;
        if (CompilerTrace.active()) CompilerTrace.write("### " + label + "\n\n");
    }

    /** 每次进入一整组函数内化简只加一次计数。组内每个函数还可能反复处理多轮，结合组号和轮数才能定位到某一次执行。 */
    static void simplify() { simplification++; }

    /**
     * 全部变换结束后，按每个项目的执行总数和真实改变次数计算未改变次数，保留这一轮实际执行的顺序。
     * 完成统计后释放各函数的临时判定和指令引用，下一次分析不再沿用这些旧对象。
     */
    static void finish() {
        if (!CompilerTrace.active()) return;
        StringBuilder result = new StringBuilder("按实际进入各方法的次数计数。一次模块调用可能改动多个函数。短路跳过的步骤不计入调用。\n\n");
        result.append("|优化项目|执行方法|调用|有改动|无改动|\n|---|---|---:|---:|---:|\n");
        calls.forEach((pass, count) -> {
            // 某一项可能执行过却从未改变指令，这时改变次数按零算。总次数减去它就是尝试过但没有变化的次数。
            int changed = hits.getOrDefault(pass, 0);
            result.append('|').append(pass.topic).append("|`").append(pass.method).append("`|")
                .append(count).append('|').append(changed).append('|').append(count - changed).append("|\n");
        });
        CompilerTrace.summary(result.toString());
        CompilerTrace.write("<details><summary>展开全部 " + serial + " 次 IR 优化调用，含未改动的检查</summary>\n\n"
            + "```text\n" + schedule + "```\n\n</details>\n\n");
        // 判定说明、循环来源和替换理由都含有对旧指令的引用。统计结束即可清空，避免让已删除的函数一直被引用。
        decisions.clear();
        loopOrigins.clear();
        explanations.clear();
        schedule.setLength(0);
    }

    /**
     * 参数依次是变换种类、待处理的整个模块和真正执行改写的动作。没有指定某一个函数，所以统一入口会对照模块中的所有函数。
     * 动作本身没有返回值，这里补上的假只用于适配统一入口，是否发生变化另看实际指令差异。
     */
    static void module(Pass pass, IrModule module, Runnable action) {
        attempt(pass, module, null, 0, () -> { action.run(); return false; });
    }

    /**
     * 参数依次是变换种类、目标函数、当前轮数和要执行的动作。只保存这一份函数的原状态，轮数用来区分连续化简中的多次处理。
     * 原动作没有布尔结果，执行完只把控制权交还给统一入口，实际差异仍会独立计算。
     */
    static void function(Pass pass, IrFunction function, int round, Runnable action) {
        attempt(pass, null, function, round, () -> { action.run(); return false; });
    }

    /**
     * 前三个参数说明执行哪项变换、要处理整个模块还是指定的函数，第四个给出化简轮次，第五个是真正执行变换并返回判断结果的动作。
     * 先保存原状态，只执行一次动作，再逐函数对比。发现差异用于统计命中次数，交还调度器的却始终是动作自己的返回值。
     * 两者分开，循环化简和展开才能继续按各自算法的判断决定要不要再做一轮。
     */
    static boolean attempt(Pass pass, IrModule module, IrFunction function, int round, BooleanSupplier action) {
        // 不需要记录过程时仍然执行原来的动作，并把结果直接交回去，省掉建立前后两份快照的工作。
        if (!CompilerTrace.active()) return action.getAsBoolean();
        // 清掉上一项遗留的判定，为本次分配唯一序号。循环来源和具体替换理由只在本次比较期间有效。
        decisions.clear();
        int id = ++serial;
        explanations.clear();
        loopOrigins.clear();
        // 进入一次就记一次执行。即使是模块级处理，也不会按模块里的函数个数重复计数。
        calls.merge(pass, 1, Integer::sum);
        Map<IrFunction, Snapshot> before = new LinkedHashMap<>();
        // 指定了函数就只保存它。处理整个模块时必须提前保存当时所有的函数，否则删除后就找不到原来的定义。
        if (function != null) before.put(function, new Snapshot(function));
        else for (IrFunction f : module.GetFunctions()) before.put(f, new Snapshot(f));
        // 只执行一次变换。保留算法自己返回的结果，后面是否继续处理循环仍由这个结果决定。
        boolean result = action.getAsBoolean();
        boolean changed = false;
        // 轮数大于零时同时保留是第几组化简和组内第几轮。其他变换沿用当前阶段即可。
        String context = phase + (round > 0 ? " · 第 " + simplification + " 次基础简化的第 " + round + " 轮" : "");
        for (var entry : before.entrySet()) {
            IrFunction f = entry.getKey();
            // 先查原函数是否还在模块里。整函数被删时不再读取它的新状态，仍要把所有旧指令计入变化。
            boolean removed = module != null && !module.GetFunctions().contains(f);
            // 每个函数都要实际比较，不能在第一个有变化的函数就停止。把各函数的变化合并成这一次调度的判断。
            changed |= compare(pass, id, context, f, entry.getValue(), removed);
        }
        schedule.append('#').append(id).append("  ").append(context).append("  ")
            .append(function == null ? "模块" : function.GetIrName()).append("  ").append(pass.method)
            .append(changed ? "  有改动\n" : "  无改动\n");
        // 一次调度改动再多函数也只增加一次命中。下面返回最初保存的算法结果，不能用这里的统计结论代替。
        if (changed) hits.merge(pass, 1, Integer::sum);
        return result;
    }

    /**
     * 两个参数是控制循环的原比较指令和已经推导出的循环变化。先按所属函数保存原条件，给新生成的公式保留追溯起点。
     * 再把比较内容和变化原因配到一起，即使旧循环被删也能找到它原来控制的是哪一段计算。
     */
    static void loop(Instr test, String message) {
        loopOrigins.put(test.GetInBasicBlock().GetIrFunction(), test);
        explanations.put(test, "循环条件是 " + code(value(test)) + "。" + message.split("\\n", 2)[0] + "。");
        note(test, message);
    }

    /**
     * 第一个参数是作出判断的指令，第二个是当前判断及理由。取出所属块和函数，按执行顺序追加具体步骤。
     * 跳转和计数器读取还要保留单独的说明，稍后原指令消失时仍能解释它为什么被替换。
     */
    static void note(Instr site, String message) {
        if (!CompilerTrace.active()) return;
        IrBasicBlock block = site.GetInBasicBlock();
        // 控制流改写可能直接移除原跳转，先保存判断原因。循环展开则用读取初值的指令定位计数变量。
        if (site instanceof BranchInstr || site instanceof JumpInstr) explanations.put(site, message + "。");
        if (site instanceof LoadInstr && message.startsWith("初值 "))
            explanations.put(site, "循环计数变量为 " + code(value(site)) + "，" + message
                + "。把各轮计数值代入复制出的循环体，最后直接进入出口。");
        // 不属于任何基本块的临时指令没有所属函数。能定位到函数时，按本次判断的发生顺序保留块名、位置和指令。
        decisions.computeIfAbsent(block.GetIrFunction(), k -> new StringBuilder())
            .append("  ").append(block.GetIrName()).append(" · ").append(CompilerTrace.location(site))
            .append("  ").append(message).append('\n');
    }

    /**
     * 第一个参数是原来的条件分支，第二个是确定要去的目标块。若两条路本来就相同，删掉判断与条件真假无关。
     * 目标不同才根据保留的是哪一侧还原真假，并找出不再从这里到达的另一侧。
     */
    static void foldedBranch(BranchInstr branch, IrBasicBlock target) {
        if (!CompilerTrace.active()) return;
        String dest = code(target.GetIrName());
        // 两个目标相同时无法靠目标反推出条件真假，单独说明两条路径汇合后立即结束。
        if (branch.GetTrueBlock() == branch.GetFalseBlock()) {
            note(branch, "真假分支都到达 " + dest + "，省去条件判断，直接跳到该块");
            return;
        }
        // 目标不同就可以与真目标比较。若保留真边，另一条就是假边，反之亦然。
        boolean taken = target == branch.GetTrueBlock();
        String truth = taken ? "真" : "假";
        IrBasicBlock other = taken ? branch.GetFalseBlock() : branch.GetTrueBlock();
        note(branch, "在 " + code(branch.GetInBasicBlock().GetIrName()) + " 中，条件恒为" + truth
            + "（值为 " + code(value(branch.GetCond())) + "），只保留"
            + truth + "分支，直接跳到 " + dest + "，删去从本块到 " + code(other.GetIrName()) + " 的边");
    }

    /**
     * 参数是从入口已经走不到的基本块。把原块里具有相同源码来源的指令放在一起，按先后顺序还原这一行做过的运算。
     * 同一条语句可能先取地址、再读写、最后跳转，整块被删时这些动作应当关联到同一次不可达判断。
     */
    static void unreachable(IrBasicBlock block) {
        if (!CompilerTrace.active()) return;
        // 短路条件中的调用和比较可能写在同一行，也可能跨行。只有来源行完全相同时才把几项操作合起来。
        Map<Set<Integer>, List<Instr>> groups = new LinkedHashMap<>();
        for (Instr instr : block.GetInstrList())
            groups.computeIfAbsent(CompilerTrace.lines(instr), k -> new ArrayList<>()).add(instr);
        for (List<Instr> group : groups.values()) {
            // 逐条恢复原动作，再按组大小区分一条指令被删和同一行的多条指令一起被删。
            String actions = String.join("、", group.stream().map(OptimizationTrace::action).toList());
            String removed = group.size() == 1 ? "删除" + actions + (actions.endsWith("`") ? " " : "") + "的指令"
                : "本行在该块中的 " + group.size() + " 条指令一起删除，原操作依次是" + actions;
            // 用组内第一条指令承接整组原因。它若已有先前的分支判定，就保留两项，让删边和删块的关系可追溯。
            explanations.merge(group.get(0), "基本块 " + code(block.GetIrName()) + " 已不可达，" + removed + "。", String::concat);
        }
    }

    /**
     * 参数是需要解释的中间指令。按照原操作类型和输入位置还原它具体执行的动作，返回一段能直接对应源码的说明。
     * 输入输出、返回和跳转要说明实际影响，普通计算还原表达式，取址则强调得到的是位置。
     */
    private static String action(Instr instr) {
        var args = instr.GetUseValueList();
        // 先识别专门的输入输出指令。输出的参数是数据或串地址，字符串读入还要看接收缓冲区及其容量。
        if (instr instanceof PrintIntInstr print) return "输出整数 " + code(value(print.GetPrintValue()));
        if (instr instanceof PrintCharInstr print) return "输出字符码为 " + code(value(print.GetPrintValue())) + " 的字符";
        if (instr instanceof PrintStrInstr) return "从 " + code(value(args.get(0))) + " 开始输出字符串";
        if (instr instanceof GetStringInstr) return "向 " + code(value(args.get(0)))
            + " 读入字符串（容量参数为 " + code(value(args.get(1))) + "）";
        if (instr instanceof GetIntInstr) return "读入整数";
        if (instr instanceof GetCharInstr) return "读入字符";
        // 返回指令可能没有返回值。直接跳转看目的地，条件跳转还要看决定路径的条件值。
        if (instr instanceof ReturnInstr ret)
            return ret.GetReturnValue() == null ? "直接返回" : "返回 " + code(value(ret.GetReturnValue()));
        if (instr instanceof JumpInstr jump) return "跳到 " + code(jump.GetTargetBlock().GetIrName());
        if (instr instanceof BranchInstr branch) return "根据 " + code(value(branch.GetCond())) + " 选择分支";
        // 函数调用把目标和各项实参配在一起，按实参原顺序还原这一次实际要执行的调用。
        if (instr instanceof CallInstr call) return "调用 " + code(value(call.GetTargetFunction()) + "("
            + String.join(", ", CompilerTrace.argumentNames(call)) + ")");
        // 保存指令的第一项是写入数据，第二项是目的位置。读取指令只给出来源位置，不能沿用同一解释。
        if (instr instanceof StoreInstr) return "将 " + code(value(args.get(0))) + " 写入 " + code(value(args.get(1)));
        if (instr instanceof LoadInstr) return "读取 " + code(CompilerTrace.expression(instr));
        if (instr instanceof AllocateInstr) return "为 " + code(value(instr)) + " 分配存储空间";
        // 宽度变化既要说明原操作数也要说明目标类型，取数组元素地址则和真正的读取分开。
        if (instr instanceof ExtendInstr || instr instanceof TruncInstr)
            return "将 " + code(value(args.get(0))) + " 转为 " + code(instr.GetIrType().toString());
        if (instr instanceof GepInstr) return "计算 " + code(CompilerTrace.expression(instr)) + " 的地址";
        return "计算 " + code(CompilerTrace.expression(instr));
    }

    /**
     * 参数依次是即将被替换的指令、接替它的新值和做这次替换的原因。趁旧指令的操作数和使用表仍然完整，先留下原表达式和受影响的引用数量。
     * 替代值可能是常数、形参或先前算出的值。根据具体来源解释为什么这次读取或计算能够省掉。
     */
    static void replace(Instr old, IrValue value, String reason) {
        if (!CompilerTrace.active()) return;
        // 在使用者改接到新值之前，取出原表达式和替代值的名称，并登记二者之间的对应关系。
        String source = code(CompilerTrace.expression(old)), target = code(value(value));
        CompilerTrace.variableReplacement(old, value);
        String result;
        // 常量扩展或截断要对照原位宽和目标位宽，才能区分数值来源与保留了多少有效位。
        if ((old instanceof ExtendInstr || old instanceof TruncInstr) && IrSupport.isNumber(value)) {
            result = "将常量 " + source + " 从 " + code(old.GetUseValueList().get(0).GetIrType().toString())
                + (old instanceof TruncInstr ? " 截断为 " : " 扩展为 ") + code(old.GetIrType().toString())
                + "，转换结果为 " + target + "，省去运行时转换。";
        } else if (old instanceof LoadInstr) {
            // 若来自全局初值，依据是所有访问都没有改变它。其他读取则可能沿用最近写入的值或之前读出的结果。
            result = "读取 " + source + " 时，" + (reason.startsWith("从全局") ? "从全局初始化数据确定其值为 "
                : "已知该位置的值为 ") + target + "，后续直接用这个值，删去这次读取。";
            // 同一个变量前后名字相同，也可能已经省掉了一次加载。继续沿替代对象区分来自形参、调用返回还是旧读取。
            if (source.equals(target)) {
                if (value instanceof IrParameter) result = "直接使用传入的形参 " + target + "，省去从参数槽重新读取的操作。";
                else if (value instanceof CallInstr c) result = "直接使用 " + code(value(c.GetTargetFunction()))
                    + " 返回的 " + target + "，省去从局部槽重复读取的操作。";
                else if (value instanceof LoadInstr && !CompilerTrace.expression(value).equals(value(value)))
                    result = "直接复用从 " + code(CompilerTrace.expression(value)) + " 读出的 " + target + "，省去一次栈读取。";
                else result = "直接复用先前得到的 " + target + "，省去一次重复读取。";
            }
        } else if (old instanceof CallInstr call) {
            // 多处返回的内联函数会在汇合点读公共槽。其他调用替换可以直接指出用哪个新值接手原结果。
            if (value instanceof LoadInstr && reason.startsWith("内联"))
                result = "各返回分支把结果写到同一个局部槽，汇合后读取该槽作为返回值。";
            else result = (reason.startsWith("内联") ? "内联后" : "编译期求值后") + "，用 " + target
                + " 替换 " + code(value(call.GetTargetFunction())) + " 的返回值。";
        } else if (reason.startsWith("公共子表达式")) {
            // 相同的表达式若已经计算过，保留原计算所在位置。元素取址复用的是地址，其他计算复用的是结果值。
            String previous = value instanceof Instr earlier ? CompilerTrace.location(earlier) : "";
            String kind = old instanceof GepInstr ? " 的地址" : " 的值";
            result = source + kind + "已在 " + previous + " 算出。先前的计算支配当前位置，复用其结果 "
                + code(value.GetIrName()) + "，删去本次重复计算。";
        } else if (old instanceof GepInstr) {
            // 零下标而且类型不变时可以直接沿用基址。求余复用同一块的商时则保留乘回除数再相减的计算依据。
            result = "下标为零的 " + source + " 和基址类型相同，直接使用 " + target + "。";
        } else if (reason.startsWith("复用同块商")) {
            result = "计算 " + source + " 时利用本块已有的商，以被除数减去商和除数的乘积，得到 " + target + "。";
        } else result = "把 " + source + " 化简为 " + target + "，直接替换后续使用。";
        // 内存转发的依据还包含两次访问的地址和宽度。把具体判断接到已有说明之后，再记录旧指令仍有多少处使用。
        if (reason.startsWith("本次读取与")) result += reason + "。";
        explanations.merge(old, result, String::concat);
        note(old, reason + "  " + old.toString().strip() + " → "
            + value.GetIrType() + " " + value.GetIrName() + "，改写 " + old.GetUseList().size() + " 处引用");
    }

    /**
     * 参数是即将内联的调用指令。沿实参顺序找到对应的形参，保留中间代码里的对应关系和源码中实际传入的名字。
     * 调用者、源码行和目标函数共同标识这次展开的位置。同一行反复展开时还要按出现次数区分各份副本。
     */
    static void inline(CallInstr call) {
        if (!CompilerTrace.active()) return;
        var callee = call.GetTargetFunction();
        StringJoiner args = new StringJoiner("，");
        // 第一遍按中间名字逐项配对，能够区分源码里同名但由不同指令产生的值。
        for (int i = 0; i < call.GetParamList().size(); i++)
            args.add(callee.GetParameterList().get(i).GetIrName() + " ← " + call.GetParamList().get(i).GetIrName());
        StringJoiner bindings = new StringJoiner("，");
        for (int i = 0; i < call.GetParamList().size(); i++) {
            // 第二遍改用源码中的称呼。实参和形参名字相同也要说明数据直接传给哪一个形参，避免看起来像没有替换。
            String actual = value(call.GetParamList().get(i));
            String formal = value(callee.GetParameterList().get(i));
            bindings.add(formal.equals(actual) ? "形参 " + code(formal) + " 直接使用调用者的同名实参"
                : "用实参 " + code(actual) + " 替换形参 " + code(formal));
        }
        // 同一调用经过其他变换后可能关联多行，合起来作为位置的一部分，再和调用者名字、被调函数名字一起计数。
        String sites = String.join("/", CompilerTrace.lines(call).stream().map(line -> "L" + line).toList());
        String caller = value(call.GetInBasicBlock().GetIrFunction());
        // 同一行可能两次调用同一个函数。分别编号，避免把两个独立的内联位置当成同一次。
        int occurrence = inlineCounts.merge(List.of(caller, sites, value(callee)), 1, Integer::sum);
        String where = sites.isEmpty() ? "" : "调用点 " + sites + "，";
        // 保存这次展开的来源和参数对应。后面比较时即使原调用已被移除，也能在两边函数中找回这次内联。
        explanations.put(call, where + "调用者 " + code(caller) + (occurrence == 1 ? " " : " 在此处第 " + occurrence + " 次")
            + "内联 " + code(value(callee)) + "。" + (bindings.length() == 0 ? "" : bindings + "。")
            + "把函数体复制到调用处，省去这次跳转和返回。");
        note(call, "展开 " + callee.GetIrName() + "，形参接收实参 " + args);
    }

    /** 把同一次变换分别关联到受影响的源码行，同时单独保留能确定的计算结果。 */
    private static final class Answers {
        private final Map<Integer, Set<String>> rows = new LinkedHashMap<>();
        private final Set<String> all = new LinkedHashSet<>();
        private final Set<String> results = new LinkedHashSet<>();

        /**
         * 两个参数是发生变化的指令和对应说明。先在函数范围内按出现顺序去重，再分发到指令关联的每一个源码行。
         * 同一条指令来自多个位置时，每处都能找到它，同一行反复登记同一内容则只保留一次。
         */
        void add(Instr instr, String text) {
            all.add(text);
            for (int n : CompilerTrace.lines(instr)) rows.computeIfAbsent(n, k -> new LinkedHashSet<>()).add(text);
        }

        /** 按源码行整理先前积累的说明。把同一行的多次变化按出现顺序接成一段，返回新的行号对应表，原有的去重集合保持不变。 */
        Map<Integer, String> lines() {
            Map<Integer, String> result = new LinkedHashMap<>();
            rows.forEach((n, texts) -> result.put(n, String.join("", texts)));
            return result;
        }

        /**
         * 第一个参数给出本次变换，后两个数分别是执行前后的函数指令数。优先选出实际得到的结果，没有结果项再取普通判断。
         * 最多取两条作为概括，没有具体记录就采用这项变换的规则。指令数确有变化时再附上数量，避免把数量不变误判为没有改写。
         */
        String summary(Pass pass, int before, int after) {
            String example = (results.isEmpty() ? all : results).stream().limit(2)
                .collect(java.util.stream.Collectors.joining());
            if (example.isEmpty()) example = pass.description;
            return before == after ? example : example + "本轮函数内的 IR 指令由 " + before + " 条变为 " + after + " 条。";
        }
    }

    /**
     * 参数依次是执行的变换、要解释的原指令、它原来的位置和它现在的位置。现在的位置为空表示这条指令已被移除。
     * 先采用变换时保存的直接原因，再根据位置和内容变化区分跨块移动、原地改写和删除，最后返回相应解释。
     */
    private static String change(Pass pass, Instr instr, Site old, Site now) {
        if (explanations.containsKey(instr)) return explanations.get(instr);
        // 全局量变成本地存储后，先按读写方向找到地址操作数，再区分只在主函数使用的变量和返回前还要写回的副本。
        if (pass == Pass.LOCAL || pass == Pass.CACHE) {
            int i = instr instanceof StoreInstr ? 1 : 0;
            if (instr instanceof StoreInstr || instr instanceof LoadInstr) {
                String variable = code(value(instr.GetUseValueList().get(i)));
                return pass == Pass.LOCAL ? "数据段中的 " + variable + " 只在 main 内直接读写。把初值存入入口块的局部槽，后续通过该槽读写。"
                    : "把数据段中反复访问的 " + variable + " 读到函数的局部槽。后续通过该槽读写，有修改时在返回前写回。";
            }
        }
        // 循环缓存的调用从原块移到了按需计算的分支，移动的原因是后续到达时可以直接读取先前结果。
        if (pass == Pass.LOOP_CALL && instr instanceof CallInstr call)
            return "调用 " + code(value(call.GetTargetFunction())) + " 的参数在循环里不变。首次调用后保存结果并置位，之后直接读取缓存。";
        // 同一个对象还存在但所属块变了，说明发生了移动。保留两个块的位置才能看清计算被提前到哪里。
        if (now != null && !old.block.equals(now.block)) {
            return "原来在 " + code(old.block) + " " + action(instr) + "，现在改在 " + code(now.block) + " 执行。"
                + (pass == Pass.HOIST ? "该计算改在进入循环之前完成。" : "");
        }
        // 删除无用指令时分别检查只写数组、没有后续读取的标量、无需分配的对象和没人再用的中间结果。
        if (now == null && pass == Pass.DEAD) {
            if (instr instanceof StoreInstr store && store.GetUseValueList().get(1) instanceof GepInstr pointer)
                return "该数组已无读取，删去对 " + code(value(pointer)) + " 的写入。";
            if (instr instanceof StoreInstr store)
                return "后续不再从 " + code(value(store.GetUseValueList().get(1))) + " 的局部槽取值，删除写槽指令。";
            if (instr instanceof AllocateInstr)
                return code(value(instr)) + " 不再需要独立的局部存储，删除对应的栈槽申请。";
            if (instr instanceof ExtendInstr || instr instanceof TruncInstr)
                return "删除不再使用的类型转换，原操作数为 " + code(CompilerTrace.expression(instr)) + "。";
            return "保留的操作不依赖 " + code(CompilerTrace.expression(instr)) + "，删除这项计算。";
        }
        // 整个函数不可达、块尾指令执行不到、先前存储被覆盖都可能表现为删除，但去掉它们的依据各不相同。
        if (pass == Pass.UNUSED) return "从 main 沿剩余的调用关系已无法到达这个函数，优化后不再为它生成独立代码。";
        if (pass == Pass.CFG && now == null)
            return "基本块 " + code(old.block) + " 已在此前结束，删除其终结指令之后用于" + action(instr) + " 的指令。";
        if (pass == Pass.MEMORY && instr instanceof StoreInstr && now == null)
            return "对 " + code(value(instr.GetUseValueList().get(1))) + " 的这次写入被同一块内后面的写入覆盖，删去旧写入。";
        if (pass == Pass.TAIL && instr instanceof CallInstr call)
            return "把 " + code(value(call.GetTargetFunction())) + " 的尾递归改为循环。依次把 "
                + String.join("、", call.GetParamList().stream().map(v -> code(value(v))).toList())
                + " 写入形参槽，再跳回循环头，省去本次递归建栈。";
        // 对象和块都没变而指令文本发生变化，通常是输入被替换。再按指令种类确定改动的是返回值、写入数据、实参还是计算本身。
        if (now != null && old.block.equals(now.block) && !old.text.equals(now.text)) {
            if (instr instanceof ReturnInstr ret && ret.GetReturnValue() != null)
                return "替换操作数后，返回值改用 " + code(value(ret.GetReturnValue())) + "。";
            if (instr instanceof StoreInstr store)
                return "改写后把 " + code(value(store.GetUseValueList().get(0))) + " 存入 "
                    + code(value(store.GetUseValueList().get(1))) + "。";
            if (instr instanceof CallInstr call)
                return "更新 " + code(value(call.GetTargetFunction())) + " 的实参，依次传入 "
                    + String.join("、", CompilerTrace.argumentNames(call).stream().map(CompilerTrace::code).toList()) + "。";
            if (instr instanceof IoInstr) return "替换参数后，改为" + action(instr) + "。";
            if (instr.DefValue()) return "替换操作数后，当前计算变为 " + code(CompilerTrace.expression(instr)) + "。";
        }
        // 找不到更具体的变化原因时沿用本项规则，避免凭指令位置猜测一条没有记录的替换。
        return pass.description;
    }

    /**
     * 前三项是变换种类、这次调度的编号和所属阶段，后三项是当前函数、它的旧快照以及整个函数是否被删除。
     * 先按旧对象找删除、跨块移动和原地改写，再反过来查新出现的对象。只要块顺序或指令内容发生变化就返回真。
     * 把变化和对应的原始指令关联起来，即使一条计算已被删除，仍能知道哪一行受到了影响。
     */
    private static boolean compare(Pass pass, int id, String context, IrFunction function, Snapshot old, boolean removed) {
        // 函数已删除就没有新快照。保留两个容器，一个顺序记录具体差异，另一个按源码行收集产生差异的原因。
        Snapshot now = removed ? null : new Snapshot(function);
        StringBuilder diff = new StringBuilder();
        Answers answers = new Answers();
        for (var e : explanations.entrySet()) {
            // 条件跳转可能先改成直跳，又在这一轮合并块时被删掉。新旧指令表都找不到这次直跳，还能从继承的条件行号追到它。
            if (!old.instructions.containsKey(e.getKey()) && !(pass == Pass.CFG && e.getKey() instanceof JumpInstr
                && e.getKey().GetInBasicBlock().GetIrFunction() == function)) continue;
            answers.add(e.getKey(), e.getValue());
            // 内联同时改变调用处和被调函数的使用关系，把两边的源码位置都保留下来。
            if ((pass == Pass.INLINE || pass == Pass.MULTI) && e.getKey() instanceof CallInstr call) {
                IrFunction callee = call.GetTargetFunction();
                CompilerTrace.inlined(call, function, e.getValue());
                // 内联会使调用指令消失，而原函数中的运算会以副本形式出现。沿被调函数的声明和原指令补上另一端的位置。
                for (int line : CompilerTrace.lines(callee))
                    answers.rows.computeIfAbsent(line, k -> new LinkedHashSet<>()).add(e.getValue());
                for (var block : callee.GetBasicBlocks()) for (Instr original : block.GetInstrList())
                    answers.add(original, e.getValue());
            }
        }
        Set<Integer> refs = new TreeSet<>();
        // 先检查整函数删除和基本块顺序变化。指令总数即使完全相同，布局也可能已经改变。
        if (removed) diff.append("删除整个函数 ").append(function.GetIrName()).append('\n');
        if (!removed && !old.blocks.equals(now.blocks))
            diff.append("块顺序 ").append(old.blocks).append(" → ").append(now.blocks).append('\n');
        for (var entry : old.instructions.entrySet()) {
            Instr instr = entry.getKey();
            // 用旧指令对象在新快照中查找。只因前面删了指令而改变块内序号，不代表这条计算本身发生了变化。
            Site a = entry.getValue(), b = removed ? null : now.instructions.get(instr);
            // 只删掉前面的指令也会使序号前移。所在块和文本都没变时，这条指令本身没有被改写。
            if (b != null && a.block.equals(b.block) && a.text.equals(b.text)) continue;
            refs.addAll(CompilerTrace.lines(instr));
            // 对折叠后直接写入常量的指令，除了原来的表达式变化，还保留最终写到了哪里、实际写入的数值是多少。
            if (pass == Pass.FOLD && instr instanceof StoreInstr store && b != null
                && IrSupport.isNumber(store.GetUseValueList().get(0))) {
                String result = "常量折叠得到 " + code(value(store.GetUseValueList().get(1))
                    + " = " + value(store.GetUseValueList().get(0))) + "。";
                answers.results.add(result);
                answers.add(instr, result);
            }
            // 优先使用已经记下的具体原因。对于整函数删除、无用计算和循环外提等情况，还要结合新旧位置说明实际影响。
            if (removed || (instr instanceof IoInstr && b != null) || !answers.rows.keySet().containsAll(CompilerTrace.lines(instr)) ||
                pass == Pass.DEAD || pass == Pass.HOIST || (pass == Pass.TAIL || pass == Pass.LOOP_CALL) && instr instanceof CallInstr)
                answers.add(instr, change(pass, instr, a, b));
            diff.append("  ").append(CompilerTrace.location(instr)).append("  ");
            // 新位置为空表示旧指令没有留下来。对象仍在时根据所属块是否变化，再决定记录为就地改写还是移动。
            if (b == null) diff.append("删除  ").append(a.place()).append("  ").append(a.text);
            else {
                diff.append(a.block.equals(b.block) ? "改写" : "移动").append("  ").append(a.place()).append("  ").append(a.text)
                    .append("\n        → ").append(b.place()).append("  ").append(b.text);
            }
            diff.append('\n');
        }
        // 第二遍从新快照出发，旧表里没有的对象才是新增指令。新建对象即使文本一样也不能误认成原指令移动。
        if (!removed) for (var entry : now.instructions.entrySet()) {
            Instr instr = entry.getKey();
            if (old.instructions.containsKey(instr)) continue;
            // 变换本身没有单独登记来源时，就尝试沿本轮保存的循环条件找回新公式与原语句的关系。
            if (!CompilerTrace.generated(instr))
                CompilerTrace.derive(instr, pass.method + " 生成", loopOrigins.get(function));
            refs.addAll(CompilerTrace.lines(instr));
            diff.append("  ").append(CompilerTrace.location(instr)).append("  新增  ")
                .append(entry.getValue().place()).append("  ").append(entry.getValue().text).append('\n');
        }
        // 一项差异都没有就返回假。下面有实际变化时才把原判定、指令计数和逐项位置关联起来。
        if (diff.isEmpty()) return false;
        StringBuilder text = new StringBuilder("处理方法  ").append(pass.description).append('\n');
        if (decisions.containsKey(function)) text.append("实际判定\n").append(decisions.get(function));
        text.append("IR 指令数  ").append(old.instructions.size()).append(" → ")
            .append(removed ? 0 : now.instructions.size()).append("\n逐条变化\n").append(diff);
        // 整个函数都消失时，给函数声明和相关位置补上不可达的原因，不能只从某一条内部计算推断删除理由。
        if (removed) {
            refs.addAll(CompilerTrace.lines(function));
            String reason = "从 main 沿剩余调用已无法到达 " + code(value(function)) + "，不再为它生成独立入口和栈帧。";
            for (int n : CompilerTrace.lines(function)) answers.rows.put(n, Set.of(reason));
        }
        // 合并所有受影响的源码行。已有的具体说明优先保留，只给还没有内容的行补充本次变换的原因。
        refs.addAll(answers.rows.keySet());
        for (int n : refs) answers.rows.putIfAbsent(n,
            (pass == Pass.INLINE || pass == Pass.MULTI || pass == Pass.AFFINE) && !answers.all.isEmpty()
                ? Set.of(answers.all.iterator().next()) : Set.of(pass.description));
        // 汇总每一行的变化并结合前后指令数。若是内联或展开，再把实际复制或改写指令的步骤和外层调度区分开。
        Map<Integer, String> byLine = answers.lines();
        var event = CompilerTrace.event(pass.topic, function.GetIrName(), context + " · 调度 #" + id + " · `"
            + pass.method + "`", refs, text.toString(), answers.summary(pass, old.instructions.size(),
                removed ? 0 : now.instructions.size()), byLine);
        // 按本轮实际执行的方法区分变化，每个源码行只关联自己参与的那部分操作。
        String method = switch (pass) {
            case INLINE -> pass.method + " → SmallFunctionInline.inline";
            case MULTI -> pass.method + " → ControlFlowInline.inline";
            case UNROLL -> pass.method + " → SmallLoopUnroll.expand";
            default -> pass.method;
        };
        event.steps(method, byLine);
        return true;
    }
}
