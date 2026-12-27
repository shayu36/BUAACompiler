package optimize;

import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import utils.CompilerTrace;
import static utils.CompilerTrace.code;
import static utils.CompilerTrace.value;

import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * 每轮优化开始前保存指令对象、位置和文本，执行结束后按对象比较两份记录。所属块改变、内容改写、
 * 增加或删除都会形成差异。
 * 调度次数与实际改变代码的次数分开统计，变换原因和源码位置跟随相应指令保留。
 */
final class OptimizationTrace {
    /** 将每种优化的主题、实现入口与规则说明保存在同一项中。汇总和逐次变化记录由此使用一致的分类。 */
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
        /** 将主题、方法位置和概述保存到对应优化项，便于在生成报告时从一次具体变化追到执行它的代码。 */
        Pass(String topic, String method, String description) {
            this.topic = topic;
            this.method = method;
            this.description = description;
        }
    }

    /** 保存当时的基本块、块内序号和指令文本。即使原指令随后被移走、改写或删除，也能还原改动前的内容。 */
    private record Site(String block, int index, String text) {
        /** 将原基本块和从一开始的指令序号拼成位置说明，用来并排显示改写前后的位置。 */
        String place() { return block + " 第 " + index + " 条"; }
    }

    /**
     * 用基本块有序列表和指令到位置的映射保存函数快照。比较时按指令对象找同一条计算，
     * 再检查它的内容或所属块是否变化。
     */
    private static final class Snapshot {
        final List<String> blocks = new ArrayList<>();
        final Map<Instr, Site> instructions = new LinkedHashMap<>();

        /**
         * 逐块记下块名，每进一个块就重新计数。把当时的指令立刻转成文本保存，
         * 原对象之后改了操作数也不会改掉旧记录。
         */
        Snapshot(IrFunction function) {
            for (IrBasicBlock block : function.GetBasicBlocks()) {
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
    private static final Map<IrFunction, Instr> loopOrigins = new IdentityHashMap<>();
    private static final StringBuilder schedule = new StringBuilder();
    private static String phase;
    private static int serial;
    private static int simplification;

    /**
     * 开始一轮模块优化追踪时，清空各项执行和命中计数，重置序号与调度记录，
     * 再从入口清理阶段开始写报告。
     */
    static void begin() {
        if (!CompilerTrace.active()) return;
        calls.clear();
        hits.clear();
        serial = simplification = 0;
        schedule.setLength(0);
        CompilerTrace.section("优", "optimization", "第二阶段 · IR 优化");
        CompilerTrace.write("每项先列本轮实际判定，再按基本块核对前后差异。位置按该次变换前、后的块内序号计数。无变化的调用汇总在统计表。\n\n");
        phase("入口清理");
    }

    /** 更新当前阶段并写入小标题，让同一项优化在内联前、内联后或循环展开后的多次执行可以区分。 */
    static void phase(String label) {
        phase = label;
        if (CompilerTrace.active()) CompilerTrace.write("### " + label + "\n\n");
    }

    /** 每次进入一整组基础化简时计数加一。组内各函数还会继续迭代，报告用两个序号区分组次和轮次。 */
    static void simplify() { simplification++; }

    /**
     * 将每项优化的尝试次数与确实改变代码的次数并列汇总，附上调度顺序，最后清除保存的函数、
     * 指令和判定记录。
     */
    static void finish() {
        if (!CompilerTrace.active()) return;
        StringBuilder result = new StringBuilder("按实际进入各方法的次数计数。一次模块调用可能改动多个函数。短路跳过的步骤不计入调用。\n\n");
        result.append("|优化项目|执行方法|调用|有改动|无改动|\n|---|---|---:|---:|---:|\n");
        calls.forEach((pass, count) -> {
            int changed = hits.getOrDefault(pass, 0);
            result.append('|').append(pass.topic).append("|`").append(pass.method).append("`|")
                .append(count).append('|').append(changed).append('|').append(count - changed).append("|\n");
        });
        CompilerTrace.summary(result.toString());
        CompilerTrace.write("<details><summary>展开全部 " + serial + " 次 IR 优化调用，含未改动的检查</summary>\n\n"
            + "```text\n" + schedule + "```\n\n</details>\n\n");
        decisions.clear();
        loopOrigins.clear();
        explanations.clear();
        schedule.setLength(0);
    }

    /** 对整个模块执行一次优化，比较时覆盖执行前的所有函数，因此也能发现某个函数的定义整体被删除。 */
    static void module(Pass pass, IrModule module, Runnable action) {
        attempt(pass, module, null, 0, () -> { action.run(); return false; });
    }

    /** 只为本次处理的函数建立前后快照，并保留当前轮号，将多轮基础化简中的改动分别定位。 */
    static void function(Pass pass, IrFunction function, int round, Runnable action) {
        attempt(pass, null, function, round, () -> { action.run(); return false; });
    }

    /**
     * 先保存执行前的函数，再实际运行一次优化，最后逐个比较新旧快照。至少一个函数发生变化，
     * 本次调度才计一次命中。
     * 报告里的命中来自快照比较，调度器是否继续下一轮仍取决于原优化方法返回的结果。
     */
    static boolean attempt(Pass pass, IrModule module, IrFunction function, int round, BooleanSupplier action) {
        if (!CompilerTrace.active()) return action.getAsBoolean();
        decisions.clear();
        int id = ++serial;
        explanations.clear();
        loopOrigins.clear();
        calls.merge(pass, 1, Integer::sum);
        Map<IrFunction, Snapshot> before = new LinkedHashMap<>();
        if (function != null) before.put(function, new Snapshot(function));
        else for (IrFunction f : module.GetFunctions()) before.put(f, new Snapshot(f));
        // 优化只执行一次。单独保留它返回的布尔值，避免报告中的统计结果影响后续循环变换的顺序。
        boolean result = action.getAsBoolean();
        boolean changed = false;
        String context = phase + (round > 0 ? " · 第 " + simplification + " 次基础简化的第 " + round + " 轮" : "");
        for (var entry : before.entrySet()) {
            IrFunction f = entry.getKey();
            boolean removed = module != null && !module.GetFunctions().contains(f);
            changed |= compare(pass, id, context, f, entry.getValue(), removed);
        }
        schedule.append('#').append(id).append("  ").append(context).append("  ")
            .append(function == null ? "模块" : function.GetIrName()).append("  ").append(pass.method)
            .append(changed ? "  有改动\n" : "  无改动\n");
        if (changed) hits.merge(pass, 1, Integer::sum);
        return result;
    }

    /**
     * 用当前循环的比较指令记下这次变换的来源。一轮公式化简命中一处就返回，
     * 因此本轮新生成的求和指令可以关联到这条循环条件。
     */
    static void loop(Instr test, String message) {
        loopOrigins.put(test.GetInBasicBlock().GetIrFunction(), test);
        explanations.put(test, "循环条件是 " + code(value(test)) + "。" + message.split("\\n", 2)[0] + "。");
        note(test, message);
    }

    /**
     * 在改动发生时保存块名、原指令和判定依据。分支化简和循环展开还会单独保留解释，
     * 供删除旧指令后回查。
     */
    static void note(Instr site, String message) {
        if (!CompilerTrace.active()) return;
        IrBasicBlock block = site.GetInBasicBlock();
        if (site instanceof BranchInstr || site instanceof JumpInstr) explanations.put(site, message + "。");
        if (site instanceof LoadInstr && message.startsWith("初值 "))
            explanations.put(site, "循环计数变量为 " + code(value(site)) + "，" + message
                + "。把各轮计数值代入复制出的循环体，最后直接进入出口。");
        decisions.computeIfAbsent(block.GetIrFunction(), k -> new StringBuilder())
            .append("  ").append(block.GetIrName()).append(" · ").append(CompilerTrace.location(site))
            .append("  ").append(message).append('\n');
    }

    /**
     * 在替换旧值之前记录原表达式和替代值，再按指令类型区分读取传播、调用替换、公共表达式复用、
     * 地址化简或商余复用。
     * 当新旧名字相同时，继续区分替代值来自形参、前一次读取还是调用结果，避免漏掉实际消除的读取。
     */
    static void replace(Instr old, IrValue value, String reason) {
        if (!CompilerTrace.active()) return;
        String source = code(CompilerTrace.expression(old)), target = code(value(value));
        CompilerTrace.variableReplacement(old, value);
        String result;
        if (old instanceof LoadInstr) {
            result = "读取 " + source + " 时，" + (reason.startsWith("从全局") ? "从全局初始化数据确定其值为 "
                : "已知该位置的值为 ") + target + "，后续直接用这个值，删去这次读取。";
            if (source.equals(target)) {
                if (value instanceof IrParameter) result = "直接使用传入的形参 " + target + "，省去从参数槽重新读取的操作。";
                else if (value instanceof CallInstr c) result = "直接使用 " + code(value(c.GetTargetFunction()))
                    + " 返回的 " + target + "，省去从局部槽重复读取的操作。";
                else if (value instanceof LoadInstr && !CompilerTrace.expression(value).equals(value(value)))
                    result = "直接复用从 " + code(CompilerTrace.expression(value)) + " 读出的 " + target + "，省去一次栈读取。";
                else result = "直接复用先前得到的 " + target + "，省去一次重复读取。";
            }
        } else if (old instanceof CallInstr call) {
            if (value instanceof LoadInstr && reason.startsWith("内联"))
                result = "各返回分支把结果写到同一个局部槽，汇合后读取该槽作为返回值。";
            else result = (reason.startsWith("内联") ? "内联后" : "编译期求值后") + "，用 " + target
                + " 替换 " + code(value(call.GetTargetFunction())) + " 的返回值。";
        } else if (reason.startsWith("公共子表达式")) {
            result = source + " 已在支配当前块的路径上算过，直接复用 " + code(value.GetIrName()) + "，删去重复计算。";
        } else if (old instanceof GepInstr) {
            result = "下标为零的 " + source + " 和基址类型相同，直接使用 " + target + "。";
        } else if (reason.startsWith("复用同块商")) {
            result = "计算 " + source + " 时利用本块已有的商，以被除数减去商和除数的乘积，得到 " + target + "。";
        } else result = "把 " + source + " 化简为 " + target + "，直接替换后续使用。";
        explanations.merge(old, result, String::concat);
        note(old, reason + "  " + old.toString().strip() + " → "
            + value.GetIrType() + " " + value.GetIrName() + "，改写 " + old.GetUseList().size() + " 处引用");
    }

    /**
     * 在删除调用之前逐项配对形参与实参，记录每个形参改由哪个值提供，
     * 再把当前调用点的源码位置与展开后的函数体关联起来。
     */
    static void inline(CallInstr call) {
        if (!CompilerTrace.active()) return;
        var callee = call.GetTargetFunction();
        StringJoiner args = new StringJoiner("，");
        for (int i = 0; i < call.GetParamList().size(); i++)
            args.add(callee.GetParameterList().get(i).GetIrName() + " ← " + call.GetParamList().get(i).GetIrName());
        StringJoiner bindings = new StringJoiner("，");
        for (int i = 0; i < call.GetParamList().size(); i++)
            bindings.add("用 " + code(value(call.GetParamList().get(i))) + " 替换形参 " + code(value(callee.GetParameterList().get(i))));
        String sites = String.join("/", CompilerTrace.lines(call).stream().map(line -> "L" + line).toList());
        String where = sites.isEmpty() ? "" : "调用点 " + sites + " 处，";
        explanations.put(call, where + "内联 " + code(value(callee)) + " 时，" + (bindings.length() == 0 ? "" : bindings + "，")
            + "把函数体复制到调用处，省去这次跳转和返回。");
        note(call, "展开 " + callee.GetIrName() + "，形参接收实参 " + args);
    }

    /** 将一次优化产生的解释按源码行分别归集，同时保留去重后的总体说明和可直接展示的计算结果。 */
    private static final class Answers {
        private final Map<Integer, Set<String>> rows = new LinkedHashMap<>();
        private final Set<String> all = new LinkedHashSet<>();
        private final Set<String> results = new LinkedHashSet<>();

        /**
         * 按指令关联的每一条源程序行号登记说明。同一个解释放进集合去重，
         * 复制出来的多条指令不会反复显示同一句话。
         */
        void add(Instr instr, String text) {
            all.add(text);
            for (int n : CompilerTrace.lines(instr)) rows.computeIfAbsent(n, k -> new LinkedHashSet<>()).add(text);
        }

        /** 按原先登记顺序将同一源码行的说明连接起来，形成按行查询的文字结果。 */
        Map<Integer, String> lines() {
            Map<Integer, String> result = new LinkedHashMap<>();
            rows.forEach((n, texts) -> result.put(n, String.join("", texts)));
            return result;
        }

        /**
         * 优先选出折叠得到的具体结果，否则取至多两条实际变化。
         * 只有指令数量确实改变时才在末尾附上前后条数。
         */
        String summary(Pass pass, int before, int after) {
            String example = (results.isEmpty() ? all : results).stream().limit(2)
                .collect(java.util.stream.Collectors.joining());
            if (example.isEmpty()) example = pass.description;
            return before == after ? example : example + "本轮函数内的 IR 指令由 " + before + " 条变为 " + after + " 条。";
        }
    }

    /**
     * 先取优化过程中直接记录的判定。没有专门记录时，再根据优化种类、指令类型、是否换块和新旧文本，
     * 说明一条指令为何移动、改写或消失。
     */
    private static String change(Pass pass, Instr instr, Site old, Site now) {
        if (explanations.containsKey(instr)) return explanations.get(instr);
        if (pass == Pass.LOCAL || pass == Pass.CACHE) {
            int i = instr instanceof StoreInstr ? 1 : 0;
            if (instr instanceof StoreInstr || instr instanceof LoadInstr) {
                String variable = code(value(instr.GetUseValueList().get(i)));
                return pass == Pass.LOCAL ? "全局变量 " + variable + " 只在 main 内直接读写。入口用初值初始化局部槽，后续使用该槽。"
                    : "将重复访问的全局量 " + variable + " 读到函数局部槽。后续读写改用它，若有修改再在返回前写回。";
            }
        }
        if (pass == Pass.LOOP_CALL && instr instanceof CallInstr call)
            return "调用 " + code(value(call.GetTargetFunction())) + " 的参数在循环里不变。首次调用后保存结果并置位，之后直接读取缓存。";
        if (now != null && !old.block.equals(now.block)) {
            String operation = switch (instr.GetInstrType()) {
                case RETURN -> "返回指令";
                case STORE -> "对 " + code(value(instr.GetUseValueList().get(1))) + " 的写入";
                case LOAD -> "对 " + code(CompilerTrace.expression(instr)) + " 的读取";
                case BRANCH, JUMP -> "跳转指令";
                case IO -> "输入输出指令";
                default -> code(CompilerTrace.expression(instr)) + " 的计算";
            };
            return "把" + operation + "从 " + code(old.block) + " 移到 " + code(now.block) + "。"
                + (pass == Pass.HOIST ? "该计算改在进入循环之前完成。" : "");
        }
        if (now == null && pass == Pass.DEAD) {
            if (instr instanceof StoreInstr store)
                return "后续不再从 " + code(value(store.GetUseValueList().get(1))) + " 的局部槽取值，删除写槽指令。";
            if (instr instanceof AllocateInstr)
                return code(value(instr)) + " 不再需要独立的局部存储，删除对应的栈槽申请。";
            if (instr instanceof ExtendInstr || instr instanceof TruncInstr)
                return "删除不再使用的类型转换，原操作数为 " + code(CompilerTrace.expression(instr)) + "。";
            return "保留的操作不依赖 " + code(CompilerTrace.expression(instr)) + "，删除这项计算。";
        }
        if (pass == Pass.UNUSED) return "从 main 沿剩余的调用关系已无法到达这个函数，优化后不再为它生成独立代码。";
        if (pass == Pass.CFG && now == null) return "控制流简化后，原来位于 " + code(old.block) + " 的这项操作被删除。";
        if (pass == Pass.MEMORY && instr instanceof StoreInstr && now == null)
            return "对 " + code(value(instr.GetUseValueList().get(1))) + " 的这次写入被同一块内后面的写入覆盖，删去旧写入。";
        if (pass == Pass.TAIL && instr instanceof CallInstr call)
            return "把 " + code(value(call.GetTargetFunction())) + " 的尾递归改为循环。依次把 "
                + String.join("、", call.GetParamList().stream().map(v -> code(value(v))).toList())
                + " 写入形参槽，再跳回循环头，省去本次递归建栈。";
        if (now != null && old.block.equals(now.block) && !old.text.equals(now.text)) {
            if (instr instanceof ReturnInstr ret && ret.GetReturnValue() != null)
                return "替换操作数后，返回值改用 " + code(value(ret.GetReturnValue())) + "。";
            if (instr instanceof StoreInstr store)
                return "改写后把 " + code(value(store.GetUseValueList().get(0))) + " 存入 "
                    + code(value(store.GetUseValueList().get(1))) + "。";
            if (instr instanceof CallInstr call)
                return "更新 " + code(value(call.GetTargetFunction())) + " 的实参，依次传入 "
                    + String.join("、", call.GetParamList().stream().map(v -> code(value(v))).toList()) + "。";
            if (instr.DefValue()) return "替换操作数后，当前计算变为 " + code(CompilerTrace.expression(instr)) + "。";
        }
        return pass.description;
    }

    /**
     * 用指令对象对齐两份快照。先从旧表找删除、移动和改写，再从新表找新增，
     * 另行对比基本块顺序与函数是否仍然存在。
     * 若没有实际差异就结束本次比较。否则将原始判定、前后指令和受影响的源码行放在同一条记录里。
     */
    private static boolean compare(Pass pass, int id, String context, IrFunction function, Snapshot old, boolean removed) {
        Snapshot now = removed ? null : new Snapshot(function);
        StringBuilder diff = new StringBuilder();
        Answers answers = new Answers();
        for (var e : explanations.entrySet()) if (old.instructions.containsKey(e.getKey())) {
            answers.add(e.getKey(), e.getValue());
            // 内联同时影响调用位置和被调函数体。把两边的源行都关联起来，从任一处都能查到实参替换过程。
            if ((pass == Pass.INLINE || pass == Pass.MULTI) && e.getKey() instanceof CallInstr call) {
                IrFunction callee = call.GetTargetFunction();
                CompilerTrace.inlined(callee, function, e.getValue());
                for (int line : CompilerTrace.lines(callee))
                    answers.rows.computeIfAbsent(line, k -> new LinkedHashSet<>()).add(e.getValue());
                for (var block : callee.GetBasicBlocks()) for (Instr original : block.GetInstrList())
                    answers.add(original, e.getValue());
            }
        }
        Set<Integer> refs = new TreeSet<>();
        if (removed) diff.append("删除整个函数 ").append(function.GetIrName()).append('\n');
        if (!removed && !old.blocks.equals(now.blocks))
            diff.append("块顺序 ").append(old.blocks).append(" → ").append(now.blocks).append('\n');
        for (var entry : old.instructions.entrySet()) {
            Instr instr = entry.getKey();
            Site a = entry.getValue(), b = removed ? null : now.instructions.get(instr);
            // 只因前面的指令被删而序号改变时，本条指令的块和文本都没变，不再重复报告它被改写。
            if (b != null && a.block.equals(b.block) && a.text.equals(b.text)) continue;
            refs.addAll(CompilerTrace.lines(instr));
            if (pass == Pass.FOLD && instr instanceof StoreInstr store && b != null
                && IrSupport.isNumber(store.GetUseValueList().get(0))) {
                String result = "常量折叠得到 " + code(value(store.GetUseValueList().get(1))
                    + " = " + value(store.GetUseValueList().get(0))) + "。";
                answers.results.add(result);
                answers.add(instr, result);
            }
            if (removed || !answers.rows.keySet().containsAll(CompilerTrace.lines(instr)) ||
                pass == Pass.DEAD || pass == Pass.HOIST || (pass == Pass.TAIL || pass == Pass.LOOP_CALL) && instr instanceof CallInstr)
                answers.add(instr, change(pass, instr, a, b));
            diff.append("  ").append(CompilerTrace.location(instr)).append("  ");
            if (b == null) diff.append("删除  ").append(a.place()).append("  ").append(a.text);
            else {
                diff.append(a.block.equals(b.block) ? "改写" : "移动").append("  ").append(a.place()).append("  ").append(a.text)
                    .append("\n        → ").append(b.place()).append("  ").append(b.text);
            }
            diff.append('\n');
        }
        // 反过来从新表找旧表里没有的指令。已有来源的副本沿用原记录，其余尝试关联本轮循环条件。
        if (!removed) for (var entry : now.instructions.entrySet()) {
            Instr instr = entry.getKey();
            if (old.instructions.containsKey(instr)) continue;
            if (!CompilerTrace.generated(instr))
                CompilerTrace.derive(instr, pass.method + " 生成", loopOrigins.get(function));
            refs.addAll(CompilerTrace.lines(instr));
            diff.append("  ").append(CompilerTrace.location(instr)).append("  新增  ")
                .append(entry.getValue().place()).append("  ").append(entry.getValue().text).append('\n');
        }
        if (diff.isEmpty()) return false;
        StringBuilder text = new StringBuilder("处理方法  ").append(pass.description).append('\n');
        if (decisions.containsKey(function)) text.append("实际判定\n").append(decisions.get(function));
        text.append("IR 指令数  ").append(old.instructions.size()).append(" → ")
            .append(removed ? 0 : now.instructions.size()).append("\n逐条变化\n").append(diff);
        // 整个函数被删除时，把函数定义所在行也加进受影响的范围，说明它已无法从主函数到达。
        if (removed) {
            refs.addAll(CompilerTrace.lines(function));
            String reason = "从 main 沿剩余调用已无法到达 " + code(value(function)) + "，不再为它生成独立入口和栈帧。";
            for (int n : CompilerTrace.lines(function)) answers.rows.put(n, Set.of(reason));
        }
        refs.addAll(answers.rows.keySet());
        for (int n : refs) answers.rows.putIfAbsent(n,
            (pass == Pass.INLINE || pass == Pass.MULTI || pass == Pass.AFFINE) && !answers.all.isEmpty()
                ? Set.of(answers.all.iterator().next()) : Set.of(pass.description));
        CompilerTrace.event(pass.topic, function.GetIrName(), context + " · 调度 #" + id + " · `"
            + pass.method + "`", refs, text.toString(), answers.summary(pass, old.instructions.size(),
                removed ? 0 : now.instructions.size()), answers.lines());
        return true;
    }
}
