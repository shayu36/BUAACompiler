package optimize;

import midend.llvm.IrModule;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;
import utils.CompilerTrace;
import static optimize.OptimizationTrace.Pass.*;

/**
 * 有些化简要看整个程序还有谁调用谁，有些只要看当前函数里一个值从哪来、在哪里用。
 * 这两类工作交替进行。内联让调用处看到了函数体里的计算，算出常量以后，原来必须保留的分支又可能整段消失。
 */
public final class OptimizeManager {
    /**
     * 优化的入口是静态方法，私有构造函数阻止创建多余的管理对象。
     * 每轮分析都从当前模块重新建立，避免沿用已删除指令的旧信息。
     */
    private OptimizeManager() { }

    /**
     * 组织整个模块的优化，让一次改写暴露出的常量、不可达分支和多余调用可以被后续步骤继续消除。
     * 各项处理直接更新传入的模块。
     * 先清除从主函数无法到达的函数，再消除符合条件的尾递归，减少后续需要分析的调用和内存访问。
     * 模块内多轮交替进行全局变量处理、函数内化简、内联和常量调用求值。
     * 内联把实际参数带进函数体，原本未知的运算就可能变成常量。
     * 随后处理循环中重复的计算和调用，优先尝试直接计算循环的最终效果，条件不合适时再尝试展开小循环。
     * 最后重新检查调用关系。原先可达的函数可能已没有任何调用点，及时删除可以避免后端为它生成整段汇编。
     */
    public static void optimize(IrModule module) {
        // 先清空上次处理留下的记录。只保留从主函数能到达的函数，下面就不用在永远不会执行的函数里重复分析。
        OptimizationTrace.begin();
        OptimizationTrace.module(UNUSED, module, () -> removeUnusedFunctions(module));
        // 尾调用后只剩返回时，把递归改成更新参数再跳回入口。接着检查哪些函数已没有调用，可以保留全局标量的局部副本。
        for (IrFunction function : module.GetFunctions())
            OptimizationTrace.function(TAIL, function, 0, () -> TailRecursion.run(function));
        OptimizationTrace.module(CACHE, module, () -> ScalarGlobalCache.run(module));
        // 这里连做三轮，因为这一轮的改动可能让前面跳过的地方也满足条件。
        // 比如函数体搬进主函数后，原来由多个函数共用的全局变量就可能只剩主函数还在读写。
        for (int iteration = 0; iteration < 3; iteration++) {
            OptimizationTrace.phase("模块优化第 " + (iteration + 1) + " 轮");
            // 主函数独占的全局量转成局部槽，紧接着的函数内传播就能追踪写进去的初值。
            OptimizationTrace.module(LOCAL, module, () -> GlobalLocalization.run(module));
            simplifyFunctions(module);
            // 化简后的循环可能露出固定步长。把能求出终值的循环换成公式，再清理公式中多余的计算。
            for (IrFunction function : module.GetFunctions())
                OptimizationTrace.function(AFFINE, function, 0, () -> AffineLoops.run(function));
            simplifyFunctions(module);
            // 先把不会再变的全局读取换成常量，再依次尝试复制直线函数体和带分支的短函数体。
            OptimizationTrace.module(GLOBAL, module, () -> GlobalConstants.run(module));
            OptimizationTrace.module(INLINE, module, () -> SmallFunctionInline.run(module));
            OptimizationTrace.module(MULTI, module, () -> ControlFlowInline.run(module));
            // 实参变成常量时，可以在编译期求出纯函数的返回值。删除这些调用后再查一遍还有谁能被调用。
            OptimizationTrace.module(EVAL, module, () -> new ConstantCallEvaluation(module).run(module));
            OptimizationTrace.module(UNUSED, module, () -> removeUnusedFunctions(module));
        }
        simplifyFunctions(module);
        OptimizationTrace.phase("循环不变式与纯调用");
        // 内联和求值已经改变了调用关系。重新检查哪些函数会改动外部数据，才能判断一次读取或调用的结果能不能留到下一轮用。
        FunctionEffects effects = new FunctionEffects(module);
        for (IrFunction function : module.GetFunctions()) {
            // 不依赖迭代的普通计算可以移到循环外。纯调用则留到第一次真正走到调用点时才算，避免零轮循环也执行调用。
            OptimizationTrace.function(HOIST, function, 0, () -> hoistInvariants(function, effects));
            OptimizationTrace.function(LOOP_CALL, function, 0, () -> LoopInvariantCalls.run(function, effects));
        }
        simplifyFunctions(module);
        // 每改写一个循环，基本块和定义关系都可能发生变化。最多重复八轮，每轮先把变化标记清空。
        for (int round = 0; round < 8; round++) {
            OptimizationTrace.phase("循环化简与展开第 " + (round + 1) + " 轮");
            boolean changed = false;
            for (IrFunction function : module.GetFunctions()) {
                // 先试着直接算出循环结束时的值。当前函数里没有这样的循环，才尝试把短循环逐轮展开。每轮每个函数至多改一处。
                changed |= OptimizationTrace.attempt(AFFINE, null, function, 0, () -> AffineLoops.run(function))
                    || OptimizationTrace.attempt(UNROLL, null, function, 0, () -> SmallLoopUnroll.run(function));
            }
            // 所有函数都没有发生循环改写就提前停下。否则再做一次函数内化简，处理新产生的常量和无用跳转。
            if (!changed) break;
            simplifyFunctions(module);
            // 展开以后，各轮访问数组时用的下标可能都确定了。只读数组就能直接取对应的初值，接着把用到它的运算也算出来。
            if (OptimizationTrace.attempt(GLOBAL, module, null, 0, () -> GlobalConstants.run(module)))
                simplifyFunctions(module);
        }
        OptimizationTrace.phase("最终可达性清理");
        // 最后一轮有可能连同整个分支删掉某个函数仅剩的调用点，所以结束前再检查一次可达性。
        OptimizationTrace.module(UNUSED, module, () -> removeUnusedFunctions(module));
        OptimizationTrace.finish();
    }

    /**
     * 在传入模块中逐个函数反复化简，消除多个优化步骤相互依赖造成的遗漏。
     * 局部值传播可以让表达式变成常量，常量折叠又可能确定分支方向。
     * 当一条路径被删掉后，原来在汇合处不确定的值也可能变得唯一。
     * 因此每轮都重新整理控制流，再处理值传播、重复计算、内存访问、商余复用和无用指令。
     * 以整轮前后的函数文本是否相同判断能否提前结束，每个函数最多八轮，避免在收益很小时继续反复扫描。
     */
    private static void simplifyFunctions(IrModule module) {
        OptimizationTrace.simplify();
        // 先根据当前函数体重新分析调用的影响，后面的内存追踪需要知道经过某个调用时能否保留已有记录。
        FunctionEffects effects = new FunctionEffects(module);
        for (IrFunction function : module.GetFunctions()) {
            for (int round = 0; round < 8; round++) {
                // 保存这一轮开始时的文本。先删去走不到的路径，再沿剩下的路径传播局部标量的已知值。
                String before = function.toString();
                OptimizationTrace.function(CFG, function, round + 1, () -> simplifyControlFlow(function));
                OptimizationTrace.function(PROP, function, round + 1, () -> propagateMemory(function));
                // 前面可能已经删掉或合并了基本块。按现在的跳转关系重新建图，才能判断先前的计算是不是每条来路都执行过。
                ControlFlow flow = new ControlFlow(function);
                // 先算出能直接求值的表达式，再复用相同的计算。相同地址的读取还要确认中间没有写入，因此另做一次内存分析。
                OptimizationTrace.function(FOLD, function, round + 1, () -> foldAndNumber(flow));
                OptimizationTrace.function(MEMORY, function, round + 1, () -> MemoryForwarding.run(function, flow, effects));
                // 同一块已经求过商时，可以用乘减计算余数。最后从仍有用途的指令倒推，删掉改写后没人再用的计算。
                OptimizationTrace.function(DIV, function, round + 1, () -> DivisionRemainders.run(function));
                OptimizationTrace.function(DEAD, function, round + 1, () -> removeDead(function));
                if (before.equals(function.toString())) break;
            }
        }
    }

    /**
     * 删除传入模块中从主函数出发不可能调用到的函数，减少需要继续分析的代码和最终汇编中的函数体。
     * 以主函数为根沿调用关系不断扩展，每个函数只需处理一次。能否保留取决于是否存在从入口到它的调用路径。
     * 即使一组函数互相调用，只要整个调用环与主函数断开，也会一起被清理。内联消去最后一个调用点后同样适用。
     */
    private static void removeUnusedFunctions(IrModule module) {
        Set<IrFunction> reachable = new HashSet<>();
        Deque<IrFunction> queue = new ArrayDeque<>();
        // 主函数由启动代码调用，即使没有普通调用指令指向它，也必须作为第一个入口保留。
        queue.add(module.GetMainFunction());
        while (!queue.isEmpty()) {
            IrFunction function = queue.remove();
            // 第一次取到这个函数才扫描函数体。递归边再次把它放进队列时，已有记录会阻止重复展开。
            if (!reachable.add(function)) continue;
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                for (Instr instr : block.GetInstrList()) {
                    if (instr instanceof CallInstr call) queue.add(call.GetTargetFunction());
                }
            }
        }
        // 遍历完成再删定义，避免尚未检查的调用边因为提前删除目标而丢失。
        module.GetFunctions().removeIf(function -> !reachable.contains(function));
    }

    /**
     * 简化传入函数中实际可能执行的路径，减少多余的条件判断、无条件跳转和不可达代码。
     * 条件已确定或两个出口相同时，条件分支可以改成直接跳转。
     * 终结指令后的语句以及从入口再也到不了的块都没有执行机会。
     * 若前块只通向后块，且后块也只能从前块进入，就可以删除中间跳转，把两块接成连续的计算。
     * 要求两端都唯一，是为了避免其他路径误执行前块的语句，或把原本只属于一条分支的语句变成必定执行。
     */
    private static void simplifyControlFlow(IrFunction function) {
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            List<Instr> instructions = block.GetInstrList();
            // 每进一个新块都重新开始判断。某一块已经跳走，不影响其他入口可以独立到达的块。
            boolean terminated = false;
            for (ListIterator<Instr> it = instructions.listIterator(); it.hasNext();) {
                Instr instr = it.next();
                // 遇到过跳转或返回，控制流就已经离开了这个块。后面的指令执行不到，删除时也要解除它们对操作数的引用。
                if (terminated) { detach(instr); it.remove(); continue; }
                // 条件是常量时，按真假选出唯一的去处。两条路本来就去同一个块时，连条件的值都不用知道。
                if (instr instanceof BranchInstr branch &&
                    (isNumber(branch.GetCond()) || branch.GetTrueBlock() == branch.GetFalseBlock())) {
                    // 先取真目标。已知条件为零才换成假目标，两个目标相同时选哪一个都能到达同一处。
                    IrBasicBlock target = branch.GetTrueBlock();
                    if (isNumber(branch.GetCond()) && number(branch.GetCond()) == 0) target = branch.GetFalseBlock();
                    OptimizationTrace.foldedBranch(branch, target);
                    // 解除旧分支对条件和两个目标的引用，再在原位置放入只引用一个目标的直接跳转。
                    detach(instr);
                    instr = new JumpInstr(target, block);
                    utils.CompilerTrace.derive(instr, "分支折叠", branch);
                    it.set(instr);
                }
                // 直接跳转、条件分支和返回都会结束本块。接下来如果还有指令，就没有从本块开头执行到它的路径。
                terminated = instr instanceof JumpInstr || instr instanceof BranchInstr || instr instanceof ReturnInstr;
            }
        }
        ControlFlow flow = new ControlFlow(function);
        Set<IrBasicBlock> reachable = new HashSet<>();
        Deque<IrBasicBlock> queue = new ArrayDeque<>();
        // 刚删掉一条边，并不代表它指向的块一定没用。重新从入口走一遍，连别的路径也到不了的块才能删。
        queue.add(flow.blocks.get(0));
        while (!queue.isEmpty()) {
            IrBasicBlock block = queue.remove();
            // 第一次访问才把所有后继放入队列，循环回到旧块时不会反复展开同一批路径。
            if (reachable.add(block)) queue.addAll(flow.successors.get(block));
        }
        for (IrBasicBlock block : new ArrayList<>(flow.blocks)) {
            if (!reachable.contains(block)) {
                OptimizationTrace.unreachable(block);
                // 先断开整块指令对外面定义的引用，再从函数移除这个块。外面的定义也可能因此不再需要。
                block.GetInstrList().forEach(IrSupport::detach);
                function.GetBasicBlocks().remove(block);
            }
        }
        // 每接起两个块，周围的前驱和后继关系都会变化。重新建图再找下一对，避免拿已经删掉的块来判断。
        for (int round = 0; round < 100; round++) {
            flow = new ControlFlow(function);
            boolean merged = false;
            for (IrBasicBlock block : new ArrayList<>(flow.blocks)) {
                // 当前块只能从这个前驱进入，前驱又只能到当前块，两段代码就一定连着执行。删掉中间的跳转，接上后一段指令。
                if (block == flow.blocks.get(0) || flow.predecessors.get(block).size() != 1) continue;
                IrBasicBlock pred = flow.predecessors.get(block).iterator().next();
                // 排除指向自身的循环。前驱如果还有别的出口，直接拼接会让本来要走另一条路的执行也进入当前块。
                if (pred == block || flow.successors.get(pred).size() != 1) continue;
                List<Instr> list = pred.GetInstrList();
                if (!(list.get(list.size() - 1) instanceof JumpInstr)) continue;
                if (CompilerTrace.active()) OptimizationTrace.note(list.get(list.size() - 1),
                    "把只有一个入口的 `" + block.GetIrName() + "` 合并到 `" + pred.GetIrName() + "` 末尾，删去两块之间的无条件跳转");
                // 去掉原来跨块的跳转，后一个块的指令按原顺序接到前驱末尾。只移除空出的块，保留新末尾的跳转方向。
                detach(list.remove(list.size() - 1));
                for (Instr instr : block.GetInstrList()) pred.AddInstr(instr);
                function.GetBasicBlocks().remove(block);
                merged = true;
                // 一旦合并就停止使用旧图。若遍历一遍也没合并，就不必再建图重试。
                break;
            }
            if (!merged) break;
        }
    }

    /**
     * 求出一个基本块刚进入时就能确定的局部变量值。参数分别是控制流图、当前块和各前驱的出口记录。
     * 汇合点的实际来路由运行时决定，因此所有来路都知道同一位置保存相同值时，才能把它放进返回表。
     * 只要某条路径没有记录或给出不同值，就保留后续读取。这里求各前驱结论的交集，活跃分析则求各后继需求的并集。
     */
    private static Map<IrValue, IrValue> incoming(ControlFlow flow, IrBasicBlock block,
            Map<IrBasicBlock, Map<IrValue, IrValue>> outgoing) {
        Map<IrValue, IrValue> result = new LinkedHashMap<>();
        // 函数入口没有本次调用中更早的写入，不能假定上一次调用留在相同位置的内容仍然有效。
        if (block == flow.blocks.get(0)) return result;
        boolean first = true;
        for (IrBasicBlock pred : flow.predecessors.get(block)) {
            Map<IrValue, IrValue> values = outgoing.get(pred);
            // 复制第一份表以后只修改本地副本。缺少某个槽的记录和槽值不一致一样，都会把它从交集里删掉。
            if (first) { result.putAll(values); first = false; }
            else result.entrySet().removeIf(entry -> !same(entry.getValue(), values.get(entry.getKey())));
        }
        return result;
    }

    /**
     * 利用传入函数中已有的写入和读取结果替代重复读取，把存储位置之间的数据传递变成指令之间的直接依赖。
     * 对地址未外传的局部标量，先反复计算各块出口的已知值，
     * 直到回边和分支的信息稳定，再依据所有前驱的共同结论替换读取。
     * 普通指针可能从别处改写同一对象，这里只在一个块内复用相同指针的读取，遇到写入或调用就清除这类记录。
     * 替换时沿依赖追到最终可用的值。一次读取被消掉后，依赖它的运算可能继续折叠，原先的写入也可能变得无用。
     */
    private static void propagateMemory(IrFunction function) {
        ControlFlow flow = new ControlFlow(function);
        // 先筛出地址始终只用于直接读写的局部槽，每个块各有一张出口表，初始都不知道槽里的值。
        Set<IrValue> slots = scalarSlots(function);
        Map<IrBasicBlock, Map<IrValue, IrValue>> outgoing = new LinkedHashMap<>();
        for (IrBasicBlock block : flow.blocks) outgoing.put(block, new LinkedHashMap<>());
        boolean changed;
        do {
            changed = false;
            for (IrBasicBlock block : flow.blocks) {
                // 循环头既能从外面进入，也能从上一轮跳回来。先只模拟写入，反复合并各条来路，等出口记录稳定再改指令。
                Map<IrValue, IrValue> values = incoming(flow, block, outgoing);
                for (Instr instr : block.GetInstrList()) {
                    List<IrValue> args = instr.GetUseValueList();
                    // 同一槽被写入多次时，后一次覆盖前一次。扫到块尾留下的才是沿这条边传给后继的值。
                    if (instr instanceof StoreInstr && slots.contains(args.get(1))) values.put(args.get(1), args.get(0));
                }
                // 如果出口记录变化，已经处理的后继也可能需要重新计算。下一轮继续，直到一整轮都没有变化。
                if (!values.equals(outgoing.get(block))) { outgoing.put(block, values); changed = true; }
            }
        } while (changed);
        // 第二遍先登记读取和替代值的对应关系，等所有块都查完后再真正删除，避免边扫描边破坏后面要追溯的来源。
        Map<Instr, IrValue> replacements = new LinkedHashMap<>();
        for (IrBasicBlock block : flow.blocks) {
            Map<IrValue, IrValue> values = incoming(flow, block, outgoing);
            // 局部标量的值从各个前驱合并得到。其他指针单独记在下面这张表里，每进一个块就从空表开始。
            Map<IrValue, IrValue> loads = new HashMap<>();
            for (Instr instr : block.GetInstrList()) {
                List<IrValue> args = instr.GetUseValueList();
                if (instr instanceof StoreInstr) {
                    // 两个不同的指针也可能指向同一地址，写入后先清掉普通指针的读取记录。独立的局部槽只更新刚写入的那一个。
                    loads.clear();
                    if (slots.contains(args.get(1))) {
                        values.put(args.get(1), args.get(0));
                        if (CompilerTrace.active()) CompilerTrace.inspect(instr, "OptimizeManager.propagateMemory",
                            "更新当前基本块的已知值表，登记 " + CompilerTrace.code(CompilerTrace.value(args.get(1))
                                + " = " + CompilerTrace.expression(args.get(0))) + "。");
                    }
                } else if (isCall(instr)) {
                    // 调用可能经由另一个指针修改内存，之前记录的普通读取不再可靠。独立槽的地址没有传出去，值仍留在另一张表里。
                    loads.clear();
                } else if (instr instanceof LoadInstr) {
                    IrValue pointer = args.get(0);
                    // 独立槽查最近一次赋值，普通指针查本块上一次读取。找不到就保留真实读取，供后续指令复用。
                    IrValue known = slots.contains(pointer) ? values.get(pointer) : loads.get(pointer);
                    if (CompilerTrace.active() && known == null) CompilerTrace.inspect(instr, "OptimizeManager.propagateMemory",
                        "检查 " + CompilerTrace.code(CompilerTrace.value(pointer)) + "，当前没有可直接替代该读取的值。");
                    // 避免把读取替换成自身。替代值也可能是另一条即将删除的读取，所以先记下关系。
                    if (known != null && known != instr) replacements.put(instr, known);
                    else loads.put(pointer, instr);
                }
            }
        }
        for (Map.Entry<Instr, IrValue> replacement : replacements.entrySet()) {
            Instr instr = replacement.getKey();
            IrValue value = replacement.getValue();
            Set<IrValue> visited = new HashSet<>();
            // 一次读取可能被换成更早的读取，而那次读取又能换成别的值。沿着这条链找到最终来源，遇到环就放弃替换。
            while (value instanceof Instr next && replacements.containsKey(next) && visited.add(value)) {
                value = replacements.get(next);
            }
            // 追溯回原指令或遇到重复节点都说明没有找到可靠的最终来源，这次保留原读取。
            if (value == instr || visited.contains(value)) continue;
            OptimizationTrace.replace(instr, value, "沿已知槽值或先前读取追到最终值");
            // 先让用到读取结果的指令改用新值，再从原操作数的使用记录中去掉这次读取，最后删掉指令本身。
            instr.ModifyAllUsersToNewValue(value);
            detach(instr);
            instr.GetInBasicBlock().GetInstrList().remove(instr);
        }
    }

    /**
     * 在传入的控制流图上进行常量折叠和公共子表达式消除，让等价计算的使用者共享已经得到的结果。
     * 能够直接求值时优先替换为常量或现成的操作数。其余纯运算按运算种类、类型和输入分组，寻找相同计算。
     * 跨块复用还要求旧计算所在块支配当前块。若旧计算只在某个分支执行，另一条路径到这里时就没有可用的结果。
     * 确认可复用后，把当前结果的所有使用者转向旧定义，再删除重复指令。
     * 最终汇编中相应的运算和临时结果都有机会减少。
     */
    private static void foldAndNumber(ControlFlow flow) {
        // 先求支配集合，再建立从表达式到旧定义列表的对应表。一个式子可能分别在两个互不支配的分支出现。
        flow.computeDominators();
        Map<String, List<Instr>> expressions = new HashMap<>();
        for (IrBasicBlock block : flow.blocks) {
            for (Iterator<Instr> it = block.GetInstrList().iterator(); it.hasNext();) {
                Instr instr = it.next();
                // 能折叠成常量或已有值就直接替换，不需要再往表达式表里放一个马上会被删掉的定义。
                IrValue replacement = fold(instr);
                if (CompilerTrace.active() && (replacement != null || instr instanceof AluInstr || instr instanceof CompareInstr))
                    CompilerTrace.inspect(instr, "OptimizeManager.fold", "尝试化简 "
                        + CompilerTrace.code(CompilerTrace.expression(instr)) + (replacement == null ? "，本次保留原计算。"
                        : "，得到 " + CompilerTrace.code(CompilerTrace.value(replacement)) + "。"));
                String rule = "常量折叠或代数化简";
                // 只有结果完全取决于操作数的运算才能这样查重。相同的读取地址不保证内存内容没变。
                if (replacement == null && isPure(instr)) {
                    String key = expressionKey(instr);
                    if (CompilerTrace.active()) CompilerTrace.inspect(instr, "OptimizeManager.expressionKey",
                        "为 " + CompilerTrace.code(CompilerTrace.expression(instr)) + " 生成表达式键 "
                            + CompilerTrace.code(key) + "，用于查找支配当前块的相同计算。");
                    List<Instr> candidates = expressions.computeIfAbsent(key, ignored -> new ArrayList<>());
                    for (Instr previous : candidates) {
                        // 旧计算若只在其中一个分支执行，走另一条路过来就拿不到结果。检查支配关系可以排除这种情况。
                        if (flow.dominators.get(block).contains(previous.GetInBasicBlock())) {
                            replacement = previous;
                            if (utils.CompilerTrace.active())
                                rule = "公共子表达式，键 " + key + "，复用支配块 " + previous.GetInBasicBlock().GetIrName();
                            break;
                        }
                    }
                    // 当前计算找不到可用的旧定义，就保留自己，并让后面必经此处的代码有机会复用它。
                    if (replacement == null) candidates.add(instr);
                }
                // 替代值接手原结果的所有用途。这条指令也不再读取原来的操作数，先解除引用再从块中删掉。
                if (replacement != null) {
                    OptimizationTrace.replace(instr, replacement, rule);
                    instr.ModifyAllUsersToNewValue(replacement);
                    detach(instr);
                    it.remove();
                }
            }
        }
    }

    /**
     * 为传入的计算生成用于查重的表达式标识。标识中同时包含操作、结果类型以及各操作数的类型和定义名。
     * 加法、乘法、相等和不等可以交换左右操作数，因此先统一两侧顺序，互换写法也能识别为同一个表达式。
     * 减法、除法和有方向的比较保留原顺序。标识相同只说明两次计算等价，能否直接复用还要检查控制流上的支配关系。
     */
    private static String expressionKey(Instr instr) {
        List<String> operands = new ArrayList<>();
        for (IrValue value : instr.GetUseValueList()) operands.add(value.GetIrType() + " " + value.GetIrName());
        // 先用指令大类作为默认名称。算术和比较各自还有不同操作，需要进一步区分加减或具体关系。
        String operation = instr.GetInstrType().toString();
        if (instr instanceof AluInstr alu) {
            operation = alu.GetOpName();
            if (operation.equals("add") || operation.equals("mul")) Collections.sort(operands);
        }
        if (instr instanceof CompareInstr compare) {
            operation = compare.GetCompareOp().toString();
            if (operation.equals("EQ") || operation.equals("NE")) Collections.sort(operands);
        }
        // 即使输入完全相同，结果位宽不同的两次转换也不能互换，所以把结果类型一起写进查重依据。
        return operation + "/" + instr.GetIrType() + "/" + String.join(",", operands);
    }

    /**
     * 判断传入的指令能否直接用常量或已有操作数替代。返回空值表示当前信息不足以消去这次运算。
     * 操作数都确定时按原来的符号和位宽提前计算。即使还有未知量，
     * 加零、乘一、相同值相减等恒等关系也能得到更简单的结果。
     * 对连续的三十二位加减运算，还可以把正负项合并，识别跨越多条指令的抵消。
     * 比较得到常量时，后续分支就可能只剩一个方向。
     * 除数为零时放弃相应的常量计算，窄结果按目标位数截断，避免编译时的整数表示改变程序原有的运算含义。
     */
    private static IrValue fold(Instr instr) {
        List<IrValue> args = instr.GetUseValueList();
        if (instr instanceof CompareInstr compare && compare.GetCompareOp() == CompareInstr.CompareOp.NE) {
            // 左右各检查一次，保证零写在哪一侧都能识别。只有另一侧最初就是一位布尔值时才能复用它。
            for (int i = 0; i < 2; i++) {
                if (isNumber(args.get(1 - i)) && number(args.get(1 - i)) == 0) {
                    IrValue value = args.get(i);
                    // 布尔值扩展成整数后仍然只有零和一，再判断它是否非零，答案就是原来的布尔值。沿扩展指令往回找就能拿到它。
                    while (value instanceof ExtendInstr) value = ((Instr) value).GetUseValueList().get(0);
                    if (value.GetIrType().IsInt1Type()) return value;
                }
            }
        }
        if ((instr instanceof TruncInstr || instr instanceof ExtendInstr) && isNumber(args.get(0))) {
            // 常量转换不用生成运行时指令。用原数值和目标类型重建常量，按新宽度保留有效位。
            return constant(number(args.get(0)), instr.GetIrType());
        }
        if (instr instanceof AluInstr alu) {
            IrValue left = args.get(0), right = args.get(1);
            String op = alu.GetOpName();
            if (isNumber(left) && isNumber(right)) {
                int a = number(left), b = number(right);
                // 加减乘只保留结果的低位。有符号除法和求余还要先还原操作数正负，否则商和余数可能不同。
                if (op.startsWith("s")) { a = signedNumber(left); b = signedNumber(right); }
                // 除数为零时保留原指令，防止编译器自己执行除零。其余情况按原来的有符号或无符号规则求商和余数。
                if ((op.endsWith("div") || op.endsWith("rem")) && b == 0) return null;
                int value = switch (op) {
                    case "add" -> a + b;
                    case "sub" -> a - b;
                    case "mul" -> a * b;
                    case "sdiv" -> a / b;
                    case "srem" -> a % b;
                    case "udiv" -> Integer.divideUnsigned(a, b);
                    case "urem" -> Integer.remainderUnsigned(a, b);
                    default -> throw new IllegalStateException(op);
                };
                // 在较宽的整数上算完，还要按原指令结果类型截断。后续比较读到的才是实际保留下来的位。
                IrValue folded = constant(value, instr.GetIrType());
                if (CompilerTrace.active() && (instr.GetIrType().IsInt8Type() || instr.GetIrType().IsInt1Type())) {
                    int bits = instr.GetIrType().IsInt8Type() ? 8 : 1;
                    CompilerTrace.inspect(instr, "OptimizeManager.fold → IrSupport.constant",
                        "先算出 " + CompilerTrace.code(CompilerTrace.expression(instr) + " = " + value)
                            + "，结果类型为 " + CompilerTrace.code(instr.GetIrType().toString()) + "，保留低 "
                            + bits + " 位，得到 " + CompilerTrace.code(folded.GetIrName()) + "。");
                }
                return folded;
            }
            // 只知道右边的数也能继续判断。加减零、乘除一都保留左值，乘零和对一取余则直接得到零。
            if (isNumber(right)) {
                int n = number(right);
                if (n == 0 && (op.equals("add") || op.equals("sub"))) return left;
                if (n == 1 && (op.equals("mul") || op.endsWith("div"))) return left;
                if ((n == 0 && op.equals("mul")) || (n == 1 && op.endsWith("rem"))) return constant(0, instr.GetIrType());
            }
            // 零在左侧的加法也能直接取右边。同一个定义减去自身，即使运行时数值未知，差也一定是零。
            if (isNumber(left) && op.equals("add") && number(left) == 0) return right;
            if (left == right && op.equals("sub")) return constant(0, instr.GetIrType());
            if (instr.GetIrType().IsInt32Type() && (op.equals("add") || op.equals("sub"))) {
                // 展开多层加减，把同一个值出现的正负次数加起来。抵消后若只剩常数，或恰好只剩一份原值，就用它换掉整段计算。
                Map<IrValue, Integer> terms = new LinkedHashMap<>();
                // 数组第一格累计常数，第二格限制还能展开多少个节点。根表达式没有外层负号，所以从正一开始。
                int[] sumAndBudget = {0, 128};
                if (collectLinear(instr, 1, terms, sumAndBudget, 0)) {
                    // 先删除互相抵消的项。所有变量都消失就只剩常数，只剩一个变量时还要求常数为零且系数为一。
                    terms.values().removeIf(coefficient -> coefficient == 0);
                    if (terms.isEmpty()) return constant(sumAndBudget[0], instr.GetIrType());
                    if (terms.size() == 1 && sumAndBudget[0] == 0) {
                        var term = terms.entrySet().iterator().next();
                        if (term.getValue() == 1) return term.getKey();
                    }
                }
            }
        }
        if (instr instanceof CompareInstr compare && isNumber(args.get(0)) && isNumber(args.get(1))) {
            // 同一串位可以作两种解释。先分别准备带符号数和无符号大小关系，再按原比较操作选择正确的一种。
            int a = signedNumber(args.get(0)), b = signedNumber(args.get(1));
            int unsigned = Integer.compareUnsigned(number(args.get(0)), number(args.get(1)));
            boolean result = switch (compare.GetCompareOp()) {
                case EQ -> a == b; case NE -> a != b;
                case SGT -> a > b; case SGE -> a >= b; case SLT -> a < b; case SLE -> a <= b;
                case UGT -> unsigned > 0; case UGE -> unsigned >= 0; case ULT -> unsigned < 0; case ULE -> unsigned <= 0;
            };
            // 真和假分别写成一和零，保留原比较的结果类型，后面的条件分支就可以直接选择去向。
            return constant(result ? 1 : 0, instr.GetIrType());
        }
        return null;
    }

    /**
     * 把一串加减运算整理为常数部分和各个中间值的系数，使相隔多层的正负项也有机会互相抵消。
     * 前两个参数给出当前子表达式和它在外层的符号，后面依次是系数表、常数与剩余访问额度、当前递归深度。
     * 进入减法右侧时反转符号，遇到其他种类的计算则把整个结果视为一项。只有拆分完整时才返回真。
     * 外层据此判断能否把整条表达式换成常量或某个现成的值，避免为了化简又构造一串新的计算。
     */
    private static boolean collectLinear(IrValue value, int sign, Map<IrValue, Integer> terms,
                                         int[] sumAndBudget, int depth) {
        // 每访问一个节点扣减一次额度。总节点数或嵌套深度超出限度时，立即把失败传回最外层。
        if (--sumAndBudget[1] < 0 || depth > 16) return false;
        // 遇到常量就按当前正负号并入总和。三十二位加减继续往下拆，乘法、读取等其他来源作为独立项，按定义合并系数。
        if (isNumber(value)) sumAndBudget[0] += sign * number(value);
        else if (value instanceof AluInstr alu && alu.GetIrType().IsInt32Type() &&
            (alu.GetOpName().equals("add") || alu.GetOpName().equals("sub"))) {
            // 左边继承外层符号。减法右边整体取反，所以嵌套两次减号时这一项会重新变为正号。
            int rightSign = alu.GetOpName().equals("sub") ? -sign : sign;
            return collectLinear(alu.GetUseValueList().get(0), sign, terms, sumAndBudget, depth + 1) &&
                collectLinear(alu.GetUseValueList().get(1), rightSign, terms, sumAndBudget, depth + 1);
        } else terms.merge(value, sign, Integer::sum);
        return true;
    }

    /**
     * 删除传入函数中对程序可观察行为没有贡献的写入和计算。
     * 判断依据既包括结果是否被使用，也包括指令本身是否产生作用。
     * 只写而从不读取的局部数组可以去掉存储。
     * 独立标量则从块出口反向检查，旧值还没被读就被覆盖时，对应写入也可删除。
     * 以仍需执行的存储、跳转、返回、调用和输入输出为起点，沿操作数追溯并标记它们依赖的定义。
     * 没有被标记的整条计算链可以一起消失。
     * 调用即使没人接收返回值也先保留，因为它仍可能修改外部状态或进行输入输出。
     */
    private static void removeDead(IrFunction function) {
        ArrayUses.removeWriteOnlyStores(function);
        // 数组写入已经删去，重新求当前的活跃集合。倒扫时先复制块出口的需求，以免修改后继分析用到的原集合。
        LiveAnalysis live = new LiveAnalysis(function);
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            Set<IrValue> active = new HashSet<>(live.out.get(block));
            List<Instr> list = block.GetInstrList();
            for (int i = list.size() - 1; i >= 0; i--) {
                Instr instr = list.get(i);
                IrValue definition = live.definition(instr);
                // 从块尾倒推到一次写入，如果这个槽里的新值在下次覆盖或退出前都用不到，就删掉写入，也不再为它保留源值。
                if (instr instanceof StoreInstr && live.slots.contains(definition) && !active.contains(definition)) {
                    if (utils.CompilerTrace.active()) OptimizationTrace.note(instr, "删除无后续读取的写入，槽 "
                        + definition.GetIrName() + " 不在活跃集合 " + utils.CompilerTrace.names(active));
                    if (CompilerTrace.active()) CompilerTrace.inspect(instr, "OptimizeManager.removeDead",
                        "逆扫到写入 " + CompilerTrace.code(CompilerTrace.value(definition)) + " 时，活跃集合 "
                            + CompilerTrace.code(CompilerTrace.names(active)) + " 不含该槽 " + CompilerTrace.code(definition.GetIrName())
                            + "，该次写入可删除。");
                    // 刚删掉的写入不再需要右侧数据，直接继续倒扫。若把它的输入再加回集合，就会错误保留前面的旧赋值。
                    detach(instr); list.remove(i); continue;
                }
                // 保留的指令则正常倒推。先去掉它产生的新值，再加入执行这一步要用的输入。
                active.remove(definition);
                active.addAll(live.uses(instr));
            }
        }
        // 队列存还要追踪来源的指令，集合存已经确认要留下的指令。多个使用者共用一个定义只需检查一次。
        Set<Instr> needed = new HashSet<>();
        Deque<Instr> queue = new ArrayDeque<>();
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            for (Instr instr : block.GetInstrList()) {
                // 返回、跳转和剩余的写入都要保留。调用即使没人接收返回值，也可能修改外部状态，所以一起放进队列。
                if (!instr.DefValue() || isCall(instr)) queue.add(instr);
            }
        }
        while (!queue.isEmpty()) {
            Instr instr = queue.remove();
            if (!needed.add(instr)) continue;
            // 如果一个操作数是前面某条指令算出来的，那条指令也必须留下。多个地方共用同一个结果时，只追溯一次它的来源。
            for (IrValue value : instr.GetUseValueList()) if (value instanceof Instr dependency) queue.add(dependency);
        }
        // 所有依赖追完后再删。否则先看到一条暂时没被标记的指令时，还可能有后面的有效计算需要它。
        for (IrBasicBlock block : function.GetBasicBlocks()) {
            block.GetInstrList().removeIf(instr -> {
                if (needed.contains(instr)) return false;
                if (utils.CompilerTrace.active()) OptimizationTrace.note(instr, instr.GetIrName() + " 未被有效指令的依赖链标记");
                detach(instr);
                return true;
            });
        }
    }

    /**
     * 把传入函数中每轮结果相同且允许提前执行的计算移到循环之前，第二个参数用于判断调用对内存的影响。
     * 通过回边和支配关系确定循环范围，选择只通往该循环头的唯一外部前驱作为插入点，避免在无关路径上执行计算。
     * 操作数必须在进入循环前已经可用。外提一次后，
     * 依赖它的其他运算也可能成为不变量，所以继续检查直到没有新候选。
     * 循环体可能一次也不执行。这里仅允许已知除数非零的除法和取余提前执行，读取还要证明循环内不会改写该位置。
     * 成功后在循环前计算一次，循环体内反复使用同一结果，减少的运算次数随实际循环轮数增加。
     */
    private static void hoistInvariants(IrFunction function, FunctionEffects effects) {
        // 按当前跳转关系建图并计算支配。回边的目标必须是所有到达回边起点的路径都经过的块。
        ControlFlow flow = new ControlFlow(function);
        flow.computeDominators();
        Map<IrBasicBlock, Set<IrBasicBlock>> loops = new LinkedHashMap<>();
        for (IrBasicBlock tail : flow.blocks) {
            for (IrBasicBlock header : flow.successors.get(tail)) {
                // 回边指向的循环头支配回边的起点。从各个起点沿前驱往回找，把回到同一循环头的路径合起来，才不会漏掉某条路径上的写入。
                if (!flow.dominators.get(tail).contains(header)) continue;
                Set<IrBasicBlock> loop = loops.computeIfAbsent(header, ignored -> new LinkedHashSet<>());
                // 先把循环头放进已收集的集合，再从循环尾沿前驱回溯。回到循环头就不会继续走到循环外。
                loop.add(header);
                Deque<IrBasicBlock> queue = new ArrayDeque<>();
                queue.add(tail);
                while (!queue.isEmpty()) {
                    IrBasicBlock block = queue.remove();
                    if (loop.add(block)) queue.addAll(flow.predecessors.get(block));
                }
            }
        }
        for (var entry : loops.entrySet()) {
            Set<IrBasicBlock> loop = entry.getValue();
            // 每处理一个循环就重新找独立标量槽。之前移动过的指令可能已经改变某个值定义的位置。
            Set<IrValue> slots = scalarSlots(function);
            // 找到唯一从循环外进入的块，再确认它没有别的去处。这样移到这里的计算不会跑到无关分支上。
            List<IrBasicBlock> outside = flow.predecessors.get(entry.getKey()).stream().filter(b -> !loop.contains(b)).toList();
            if (outside.size() != 1) continue;
            IrBasicBlock preheader = outside.get(0);
            // 前置块如果还有别的出口，把计算插在末尾会让不经过循环头的路径也执行它，所以放弃这个循环。
            if (flow.successors.get(preheader).size() != 1) continue;
            boolean changed;
            do {
                changed = false;
                for (IrBasicBlock block : loop) {
                    for (Iterator<Instr> it = block.GetInstrList().iterator(); it.hasNext();) {
                        Instr instr = it.next();
                        // 一般的读取不能当作纯运算。先单独证明读到的内容在循环里不变，再让它参加后面的操作数检查。
                        boolean stableLoad = instr instanceof LoadInstr &&
                            stableMemory(instr.GetUseValueList().get(0), slots, loop, effects);
                        // 这里保留循环里的元素地址计算。除法和取余只有除数是非零常量才继续检查，避免循环原本一次也不执行却提前触发除零。
                        if ((!isPure(instr) && !stableLoad) || instr instanceof GepInstr) continue;
                        if (instr instanceof AluInstr alu && (alu.GetOpName().endsWith("div") || alu.GetOpName().endsWith("rem"))) {
                            IrValue divisor = alu.GetUseValueList().get(1);
                            if (!isNumber(divisor) || number(divisor) == 0) continue;
                        }
                        // 从暂时认为不变开始，逐个检查输入。只要有一项来自循环内或不能保证在插入位置已经算好，就留下原指令。
                        boolean invariant = true;
                        for (IrValue value : instr.GetUseValueList()) {
                            // 所有操作数都得在循环外算好，而且从哪条路走到前置块都能拿到。
                            // 一条定义被移出去以后，依赖它的下一条指令也可能符合条件，所以还要再扫一轮。
                            if (value instanceof Instr definition && (loop.contains(definition.GetInBasicBlock()) ||
                                !flow.dominators.get(preheader).contains(definition.GetInBasicBlock()))) invariant = false;
                        }
                        if (invariant) {
                            if (utils.CompilerTrace.active()) OptimizationTrace.note(instr, "循环头 " + entry.getKey().GetIrName()
                                + "，循环块 " + utils.CompilerTrace.names(loop) + "，移动到 " + preheader.GetIrName()
                                + (stableLoad ? "，循环内存稳定" : "，操作数均为循环不变量"));
                            // 把计算插到前置块的跳转之前。第一次进入循环时结果已经就绪，后面每轮只跳回循环头，不会重复执行这条指令。
                            it.remove(); preheader.AddInstrBeforeTerminator(instr); changed = true;
                        }
                    }
                }
            } while (changed);
        }
    }

    /**
     * 判断一次读取在各轮循环中能否得到相同内容，供循环外提决定能否提前读取。
     * 参数给出目标指针、独立局部位置、循环块和函数副作用信息。
     * 地址本身没有变化，只能说明读的是同一个位置。要复用它的内容，还要逐块排除对同一对象的写入。
     * 地址未传出的局部量可以单独分析。全局标量还可能被间接写入或被其他函数改动，
     * 因此遇到来源不明的写入或无法确认是纯函数的调用，就保留循环内的读取。
     * 只有这些检查都通过才返回真，取数所依赖的地址能否在循环外得到仍由外层判断。
     */
    private static boolean stableMemory(IrValue pointer, Set<IrValue> slots,
                                        Set<IrBasicBlock> loop, FunctionEffects effects) {
        boolean local = slots.contains(pointer);
        // 只分析独立局部标量和有数值初值的全局标量。数组元素或来源未知的指针无法用这个检查证明稳定。
        if (!local && !(pointer instanceof IrGlobalValue global && isNumber(global.GetInitializer()))) return false;
        for (IrBasicBlock block : loop) {
            for (Instr instr : block.GetInstrList()) {
                if (instr instanceof StoreInstr) {
                    IrValue target = instr.GetUseValueList().get(1);
                    // 写入可能经过多层元素地址。逐层退回基址，和要读取的位置相同就说明本循环能够改写它。
                    while (target instanceof GepInstr) target = ((Instr) target).GetUseValueList().get(0);
                    if (target == pointer) return false;
                    // 全局位置还可能被另一个传入的指针间接改写。写入来源既非独立局部对象也非具体全局对象时，不能排除重叠。
                    if (!local && !(target instanceof IrGlobalValue) && !(target instanceof AllocateInstr)) return false;
                }
                // 地址没有传出的局部槽不会被其他函数碰到。全局变量还要防止调用引入的写入，只有已确认的纯调用可以通过。
                if (!local && isCall(instr) &&
                    (!(instr instanceof CallInstr call) || !effects.isPure(call.GetTargetFunction()))) return false;
            }
        }
        return true;
    }
}
