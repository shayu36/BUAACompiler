package optimize;

import midend.llvm.IrBuilder;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/**
 * 如果编译时就能确定循环执行几轮，就把循环体按轮次排开。每一份都代入这一轮的计数值。
 * 执行完一份直接接着执行下一份，最后跳到出口，中间不必反复判断条件。
 */
final class SmallLoopUnroll {
    private static final int MAX_TRIPS = 8;
    private static final int MAX_COPIES = 96;

    /**
     * 展开规则和规模上限由类内静态方法及常量统一管理。
     * 私有构造函数避免为每个循环创建额外对象，轮数按当前循环单独推算。
     */
    private SmallLoopUnroll() { }

    /**
     * 将传入函数中轮数可准确推算的小循环展开成顺序代码，
     * 消除每一轮的条件判断和回跳，并让这一轮的计数值成为常量。
     * 只处理结构清楚的单块循环体，需要从前置块找到确定初值，
     * 从更新语句得到固定步长，再结合比较方向和边界推算轮数。
     * 这里最多展开八轮，复制的循环体指令总数不超过九十六条。
     * 即使轮数很少，过大的循环体也可能让复制代价超过收益。
     * 成功改写一处就返回真，外层重新分析控制流。下标变成常量后，后端还可能把数组地址直接写成基址加固定偏移。
     */
    static boolean run(IrFunction function) {
        // 先统计全函数的指令规模。超过五百条就停止本次尝试，避免进一步扩大函数体。
        if (function.GetBasicBlocks().stream().mapToInt(b -> b.GetInstrList().size()).sum() > 500) return false;
        ControlFlow flow = new ControlFlow(function);
        Set<IrValue> slots = scalarSlots(function);
        for (IrBasicBlock header : flow.blocks) {
            List<Instr> test = header.GetInstrList();
            // 条件块只能有读取计数、比较、分支三步。分支必须消费刚才的比较结果，循环头也要恰好有初次进入和跳回的两条来路。
            if (test.size() != 3 || !(test.get(0) instanceof LoadInstr load) ||
                !(test.get(1) instanceof CompareInstr cmp) || !(test.get(2) instanceof BranchInstr branch) ||
                branch.GetCond() != cmp || !load.GetIrType().IsInt32Type() ||
                flow.predecessors.get(header).size() != 2) continue;
            // 读取的地址就是计数器所在位置。只接受独立标量，防止另一个指针在循环里间接改掉计数器。
            IrValue index = load.GetUseValueList().get(0);
            if (!slots.contains(index)) continue;
            // 条件成立也可能是退出循环。先看哪一侧会跳回来，后面模拟时就知道比较结果为真究竟是继续还是退出。
            boolean onTrue = jumpsTo(branch.GetTrueBlock(), header);
            IrBasicBlock body = onTrue ? branch.GetTrueBlock() : branch.GetFalseBlock();
            IrBasicBlock exit = onTrue ? branch.GetFalseBlock() : branch.GetTrueBlock();
            // 循环体和出口必须能区分，循环体也只能从这个判断进入。否则复制一条直线路径会遗漏别的入口。
            if (body == header || exit == header || body == exit || !jumpsTo(body, header) ||
                flow.predecessors.get(body).size() != 1) continue;
            // 两个前驱里去掉跳回来的循环体，剩下的就是前置块。还要确认它每次都直接进入这个循环头。
            IrBasicBlock pre = flow.predecessors.get(header).stream().filter(b -> b != body).findFirst().orElseThrow();
            if (!jumpsTo(pre, header)) continue;
            IrValue start = null;
            for (Instr instr : pre.GetInstrList()) {
                // 同一个计数器可能被赋值多次。从前往后不断更新，最后留下的才是第一次判断时读到的值。
                if (instr instanceof StoreInstr && instr.GetUseValueList().get(1) == index)
                    start = instr.GetUseValueList().get(0);
            }
            // 只有常量初值才能在编译期间逐轮模拟。循环体最后那条跳回去的指令不算要复制的工作。
            if (!isNumber(start)) continue;
            List<Instr> instructions = body.GetInstrList();
            // 最后一条是回到循环头的跳转。如果也复制进去，第一份执行完就会跳走，后面的副本都执行不到。
            List<Instr> work = instructions.subList(0, instructions.size() - 1);
            // 一轮最多复制二十四条。再检查旧定义有没有在保留的块里使用，避免删除后还留下外部引用。
            if (work.size() > 24 || escapes(header, body) || escapes(body, body)) continue;
            int step = stride(work, index, load, body);
            // 步长为零表示无法证明固定推进。轮数为零却是可以展开的情形，表示第一次判断就退出。
            if (step == 0) continue;
            int count = trips(cmp, load, onTrue, number(start), step);
            // 轮数和复制量要一起看。最多展开八轮，所有副本加起来不超过九十六条指令。
            if (count < 0 || count * work.size() > MAX_COPIES) continue;
            if (utils.CompilerTrace.active()) OptimizationTrace.note(load, "初值 " + number(start)
                + "，步长 " + step + "，展开 " + count + " 次，退出块 " + exit.GetIrName());
            expand(function, header, body, exit, work, count, load, number(start), step, onTrue);
            return true;
        }
        return false;
    }

    /**
     * 判断第一个基本块是否以无条件跳转进入第二个基本块，帮助识别首次进入循环的路径和完成一轮后返回判断的路径。
     * 有条件地跳向目标仍可能走另一条路。只有无条件转移才满足这里对单一路径结构的要求。
     */
    private static boolean jumpsTo(IrBasicBlock from, IrBasicBlock to) {
        List<Instr> list = from.GetInstrList();
        return !list.isEmpty() && list.get(list.size() - 1) instanceof JumpInstr jump && jump.GetTargetBlock() == to;
    }

    /**
     * 检查待删除的旧定义是否在允许范围以外仍有使用者。两个参数分别是提供这些定义的原块和将被复制的循环体。
     * 展开后每轮都有自己的结果，原来的指令对象会被删除。
     * 若循环外还直接引用旧结果，就必须先确定它该使用哪一轮的副本。
     * 发现这种引用或无法判断使用位置时返回真，外层保留原循环，防止产生失去定义的操作数。
     */
    private static boolean escapes(IrBasicBlock block, IrBasicBlock body) {
        for (Instr def : block.GetInstrList()) {
            for (var use : def.GetUseList()) {
                if (!(use.GetUser() instanceof Instr user) ||
                    (user.GetInBasicBlock() != block && user.GetInBasicBlock() != body)) return true;
            }
        }
        return false;
    }

    /**
     * 从循环体中识别计数器每轮的固定增量，四个参数给出待复制的指令、计数器位置、条件中的读数和循环体所在块。
     * 可靠的更新必须把同一计数器的旧值加减常量后写回，并且每轮只写一次。
     * 加法允许常量在左侧，减法要保留操作数方向。
     * 返回值的正负表示递增或递减。更新不唯一、步长未知或无法证明计数器会前进时返回零，放弃按固定轮数展开。
     */
    private static int stride(List<Instr> work, IrValue index, LoadInstr test, IrBasicBlock body) {
        AluInstr update = null;
        for (Instr instr : work) {
            // 普通计算和读取不会写计数器。遇到其他操作时只继续检查直接写入，调用等有外部影响的操作会终止匹配。
            if (isPure(instr) || instr instanceof LoadInstr) continue;
            if (!(instr instanceof StoreInstr store)) return 0;
            if (store.GetUseValueList().get(1) != index) continue;
            // 一轮多次改写计数器，或者写入的值不是由算术指令得出，都无法按这里的单步更新计算。
            if (update != null || !(store.GetUseValueList().get(0) instanceof AluInstr op)) return 0;
            update = op;
        }
        if (update == null || update.GetInBasicBlock() != body) return 0;
        IrValue a = update.GetUseValueList().get(0), b = update.GetUseValueList().get(1);
        // 加法允许把常量换到右边。减法左右不能交换，否则会把固定增量变成常数减去计数器。
        if (isNumber(a) && update.GetOpName().equals("add")) {
            IrValue swap = a; a = b; b = swap;
        }
        // 更新的左边必须来自本轮对同一个槽的读取。若使用进入循环前的旧值，每一轮都从相同的数开始，不能视为逐轮推进。
        if (!isNumber(b) || !(a instanceof LoadInstr read) || read.GetUseValueList().get(0) != index ||
            (read != test && read.GetInBasicBlock() != body)) return 0;
        // 加法保留常数，减法取相反数。其他运算不能表示成每轮都加同一个数。
        return switch (update.GetOpName()) {
            case "add" -> number(b);
            case "sub" -> -number(b);
            default -> 0;
        };
    }

    /**
     * 在编译期间只模拟计数器的变化和循环条件，求出循环体实际执行几次。
     * 前两个参数提供比较和计数读取，后三个给出继续方向、初值和步长。
     * 模拟时保留原比较的左右顺序、是否包含边界，以及条件为真还是为假才进入循环体，从而正确处理递减和反向判断。
     * 第一次判断就退出时返回零。计数超出原整数范围、比较无法分析或轮数过多时返回负一，表示无法按本规则展开。
     */
    private static int trips(CompareInstr cmp, LoadInstr load, boolean onTrue, int start, int step) {
        List<IrValue> args = cmp.GetUseValueList();
        // 计数器在左边就从右边取边界，反之从左边取。还要核对比较确实用的是这次读取，且另一边为常量。
        boolean left = args.get(0) == load;
        IrValue bound = args.get(left ? 1 : 0);
        if (args.get(left ? 0 : 1) != load || !isNumber(bound)) return -1;
        int limit = number(bound);
        // 用宽整数模拟下一次计数，超出三十二位范围时放弃，避免把实际回绕的计数当作普通递增或递减。
        long index = start;
        for (int n = 0; n <= MAX_TRIPS; n++, index += step) {
            if (index < Integer.MIN_VALUE || index > Integer.MAX_VALUE) return -1;
            // 按原来的左右顺序放好计数器与边界，这样不用另外翻转比较关系。
            long a = left ? index : limit, b = left ? limit : index;
            boolean condition;
            switch (cmp.GetCompareOp()) {
                case EQ -> condition = a == b;
                case NE -> condition = a != b;
                case SLT -> condition = a < b;
                case SLE -> condition = a <= b;
                case SGT -> condition = a > b;
                case SGE -> condition = a >= b;
                default -> { return -1; }
            }
            // 比较结果和继续方向不一致时，当前轮还没有进入循环体，已经完成的次数就是所求轮数。
            if (condition != onTrue) return n;
        }
        return -1;
    }

    /**
     * 把原来的循环替换为按执行顺序排列的多份循环体，消除重复判断，同时保留各轮之间真实的内存读写依赖。
     * 前四个参数给出所属函数、循环头、循环体和出口。
     * 指令列表与轮数决定复制内容，计数读取、初值、步长和判断方向决定各轮常量。
     * 每轮单独建立新旧定义的对应关系。临时结果只对应本轮副本，
     * 对同一变量的存储仍能传给下一轮，保持原来的先后次序。
     * 副本依次放在原循环头，最后只转向出口一次。轮数为零时没有任何副本，原来不应执行的写入也不会发生。
     */
    private static void expand(IrFunction function, IrBasicBlock header, IrBasicBlock body, IrBasicBlock exit,
                               List<Instr> work, int count, LoadInstr load, int start, int step, boolean onTrue) {
        IrFunction savedFunction = IrBuilder.GetCurFunctionIr();
        IrBasicBlock savedBlock = IrBuilder.GetCurrentBasicBlock();
        // 让新指令直接追加到原循环头，前置块原来的跳转仍能到达这段代码，不必重接入口。
        IrBuilder.SetCurrentFunction(function);
        IrBuilder.SetCurrentBasicBlock(header);
        try {
            // 清空之前记住旧比较对象，后面仍要用它查找本轮替代值。移除旧指令时同时解除对操作数的引用。
            Instr cmp = header.GetInstrList().get(1);
            header.GetInstrList().forEach(IrSupport::detach);
            header.GetInstrList().clear();
            for (int i = 0; i < count; i++) {
                // 每轮都重新建表。这样本轮引用的中间结果来自本轮的副本，原来通过内存传递的值仍按顺序读写。
                Map<IrValue, IrValue> values = new HashMap<>();
                // 初值加上轮号乘步长，就是本轮读到的计数。既然已经进入循环体，比较结果也能按分支方向直接确定。
                values.put(load, constant(start + i * step, load.GetIrType()));
                values.put(cmp, constant(onTrue ? 1 : 0, cmp.GetIrType()));
                for (Instr instr : work) {
                    // 按本轮替换表新建指令。每复制完一条就登记旧定义和新结果的对应关系，供同一轮剩下的指令取用。
                    Instr copy = SmallFunctionInline.copy(instr, values);
                    if (utils.CompilerTrace.active())
                        utils.CompilerTrace.derive(copy, "展开第 " + (i + 1) + " 轮，计数值 " + (start + i * step), instr, load);
                    values.put(instr, copy);
                }
            }
            // 所有副本已经按顺序排好，补一个到出口的跳转。原循环体和回边都不会再执行，解除使用关系后删除整块。
            JumpInstr done = new JumpInstr(exit);
            utils.CompilerTrace.derive(done, "展开后跳至出口", load);
            body.GetInstrList().forEach(IrSupport::detach);
            function.GetBasicBlocks().remove(body);
        } finally {
            // 退出展开过程时把生成器的当前函数和基本块恢复到进入以前的位置。
            IrBuilder.SetCurrentFunction(savedFunction);
            IrBuilder.SetCurrentBasicBlock(savedBlock);
        }
    }
}
