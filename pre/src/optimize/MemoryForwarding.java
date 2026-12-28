package optimize;

import midend.llvm.instr.*;
import midend.llvm.type.IrArrayType;
import midend.llvm.type.IrPointerType;
import midend.llvm.type.IrType;
import midend.llvm.value.*;
import java.util.*;

/**
 * 读内存前先看看，这个地址里的值是不是已经知道了。知道就直接用，写入可能改变它时就撤销记录。
 * 同一个块里还有一种可以删的写入。刚存进去的值还没人从内存里读，就被下一次写入完整盖掉了。
 */
final class MemoryForwarding {
    private static final int MAX_FACTS = 128;
    /** 下标都确定时，用起始对象和总字节偏移认出同一地址。只要有一层下标会变，就要记住这次算出的指针。 */
    private record Address(IrValue root, Integer offset, IrValue symbolic) { }
    /**
     * 记录一个地址里的值时，还要记下类型和占用的字节数。
     * 读的时候用类型判断能不能直接沿用，写的时候用字节数检查会覆盖哪些旧值。
     */
    private record Fact(Address address, IrValue value, IrType type, int width) { }

    /**
     * 在传入函数中利用已经知道的内存内容消除重复读取，并删除尚未被观察就被同址同类型写入覆盖的旧存储。
     * 第二个参数提供控制流图，第三个参数说明哪些调用不会改变外部状态。
     * 沿可达路径追踪地址、访问宽度、类型和最后确认的值。
     * 已知内容可以来自先前的写入，也可以来自先前的读取。
     * 再次读取时地址和类型匹配，就让使用者直接使用那份已有的值。
     * 遇到新写入时，可能有字节重叠的旧记录都要失效。
     * 纯调用不改变记录，其他调用则可能读写内存，不能跨过它们推断。
     * 已知内容可以从多条来路共同确认，删除覆盖写入的判断则限制在块内，避免忽略另一条路径对旧值的使用。
     */
    static void run(IrFunction function, ControlFlow flow, FunctionEffects effects) {
        if (System.getProperty("compiler.memoryForward","on").equalsIgnoreCase("off")) return;
        // 先找出地址没有传出的局部槽。它们和来源不明的指针不会重叠，后面判断哪些记录失效时可以区分开。
        Set<IrValue> privateSlots = IrSupport.scalarSlots(function);
        Map<IrBasicBlock, Map<Address, Fact>> outgoing = new HashMap<>();
        for (IrBasicBlock block : flow.reversePostOrder()) {
            // 合并所有来路的已知内容。某一条路上才成立的事实，不能当作整个块入口处都成立的事实。
            Map<Address,Fact> facts = incoming(flow, block, outgoing);
            // 已知的值可以传给后继块。只凭一条分支上发生的覆盖，却不能断定别的分支也用不到旧值，所以待删的写入只在本块找。
            Map<Address, StoreInstr> pending = new HashMap<>();
            Set<StoreInstr> overwritten = new HashSet<>();
            for (Iterator<Instr> it = block.GetInstrList().iterator(); it.hasNext();) {
                Instr instr = it.next();
                List<IrValue> args = instr.GetUseValueList();
                // 元素指针加零后地址和类型都没变，可以直接用原指针。取整个数组的首元素时指针类型会变，这一步要保留。
                if (instr instanceof GepInstr && IrSupport.isNumber(args.get(1)) && IrSupport.number(args.get(1)) == 0 &&
                    !((IrPointerType)args.get(0).GetIrType()).getTargetType().IsArrayType()) {
                    OptimizationTrace.replace(instr, args.get(0), "下标为零，直接复用同类型基址");
                    // 原指针和这次零偏移得到的指针类型一致，先把使用者接回原指针，再移除这条取址及其使用记录。
                    instr.ModifyAllUsersToNewValue(args.get(0));
                    IrSupport.detach(instr);
                    it.remove();
                // 纯函数不会通过这些地址读写外部状态，两张表都能保留。其他调用和输入输出可能让旧记录失效，先清空再往下看。
                } else if (instr instanceof CallInstr call && effects.isPure(call.GetTargetFunction())) {
                    continue;
                } else if (IrSupport.isCall(instr)) {
                    // 调用可能让之前的值失效，也可能已经读走尚未被覆盖的写入。两张表都要清掉，避免误替换和误删除。
                    facts.clear();
                    pending.clear();
                } else if (instr instanceof StoreInstr store) {
                    // 第一个操作数给出数据，数据类型决定覆盖的宽度。无法按单个标量追踪时，同时放弃已知值和待删写入。
                    IrValue value = args.get(0);
                    IrType type = value.GetIrType();
                    if (!scalar(type)) { facts.clear(); pending.clear(); continue; }
                    // 第二个操作数是目的地址。把多层下标归到根对象上，再用访问宽度判断哪些相邻字节也可能受影响。
                    Address address = address(args.get(1));
                    int width = bytes(type);
                    // 旧写入还在表里，说明中间没有必须保留的读取。现在又往同一地址写入相同类型的值，旧值就被完整覆盖了。
                    StoreInstr old = pending.put(address, store);
                    // 更新待检查表时会取回同一地址的上一条写入。类型也一致就说明覆盖完整，先登记旧指令，稍后统一删除。
                    if (old != null && old.GetUseValueList().get(0).GetIrType() == type) {
                        overwritten.add(old);
                        if (utils.CompilerTrace.active()) OptimizationTrace.note(old, "同一块内 " + old.toString().strip()
                            + " 被 " + store.toString().strip() + " 覆盖，字节宽度 " + width);
                    }
                    // 记录过多时只放弃继续判断这些旧写入。已经确认被覆盖的写入仍在单独的集合中。
                    if (pending.size() > MAX_FACTS) pending.clear();
                    // 一次写入可能只改掉另一个值的部分字节。先删掉所有可能重叠的记录，才能把刚写进去的值记下来。
                    facts.values().removeIf(f -> overlaps(address,width,f.address,f.width,privateSlots));
                    remember(facts,new Fact(address,value,type,width));
                    if (utils.CompilerTrace.active()) utils.CompilerTrace.inspect(instr, "MemoryForwarding.run",
                        "记录写入 " + utils.CompilerTrace.code(utils.CompilerTrace.value(args.get(1)) + " = "
                            + utils.CompilerTrace.expression(value)) + "，宽度 " + width + " 字节，"
                            + (address.offset == null ? "地址随下标变化。" : "相对基址偏移 " + address.offset + " 字节。"));
                } else if (instr instanceof LoadInstr) {
                    // 读到不支持的类型也可能观察到旧写入，所以要结束覆盖追踪。普通标量再按地址查上一次已知的内容。
                    if (!scalar(instr.GetIrType())) { pending.clear(); continue; }
                    Address address = address(args.get(0));
                    Fact previous = facts.get(address);
                    // 地址对得上，还要看读出的类型是否相同。两项都符合，就让使用者直接取已知的值，省掉这一次访存。
                    if (previous != null && previous.type.equals(instr.GetIrType())) {
                        if (utils.CompilerTrace.active()) {
                            String location = address.offset == null
                                ? "下标在运行时确定，两次访问使用同一个元素地址 " + utils.CompilerTrace.code(args.get(0).GetIrName())
                                : "两次访问都从 " + utils.CompilerTrace.code(utils.CompilerTrace.value(address.root))
                                    + " 的基址偏移 " + address.offset + " 字节";
                            OptimizationTrace.replace(instr, previous.value, "本次读取与已有记录的地址和类型相同。"
                                + location + "，访问宽度为 " + previous.width + " 字节");
                        }
                        // 把后面的使用者直接接到原来的值，解除当前读取对指针的引用。消掉的是读取，原值本身仍可继续使用。
                        instr.ModifyAllUsersToNewValue(previous.value);
                        IrSupport.detach(instr);
                        it.remove();
                    } else {
                        // 这次确实要读内存，前面的写入可能已经被读到了，不能再按覆盖关系删除。刚读出的值倒是可以留给下一次用。
                        pending.clear();
                        remember(facts,new Fact(address,instr,instr.GetIrType(),bytes(instr.GetIrType())));
                    }
                }
            }
            // 走完块内指令才批量删除早先的存储。这样扫描新写入时不必同时回头改变正在遍历的列表。
            if (!overwritten.isEmpty()) {
                overwritten.forEach(IrSupport::detach);
                block.GetInstrList().removeIf(overwritten::contains);
            }
            // 局部标量有单独的跨块传播过程。这里把它们去掉，只把其余地址的已知内容留给后继块。
            facts.keySet().removeIf(a -> privateSlots.contains(a.root));
            outgoing.put(block, facts);
        }
    }

    /**
     * 确定进入当前基本块时仍能可靠复用哪些内存内容。参数依次是控制流图、当前块和各前驱的出口记录。
     * 只有每条来路都能证明相同地址中保存着相同类型和数值，才保留该项。
     * 尚未处理的回边同样可能改变内容，不能直接忽略。
     * 返回一份独立的表，让当前路径后续发生的写入只影响本条路径的判断，不会改动其他后继还要使用的记录。
     */
    private static Map<Address, Fact> incoming(ControlFlow flow, IrBasicBlock block,
                                                Map<IrBasicBlock, Map<Address, Fact>> outgoing) {
        Map<Address, Fact> result = new LinkedHashMap<>();
        // 入口还没有上游记录，返回空表。绕回循环头时若某个前驱尚未分析，也不能只按第一次进入时的值推断。
        if (block == flow.blocks.get(0)) return result;
        boolean first = true;
        for (IrBasicBlock pred : flow.predecessors.get(block)) {
            Map<Address, Fact> values = outgoing.get(pred);
            // 缺少整条来路的信息就把交集清空。已有的某条来路即使知道全部内容，也无法代表这一条。
            if (values == null) { result.clear(); break; }
            if (first) {
                // 从第一个前驱复制记录，避免后面删减当前块的候选时破坏前驱的出口信息。
                result.putAll(values);
                first = false;
            } else {
                result.values().removeIf(f -> {
                    // 按相同地址逐项查其他前驱。常量允许比较类型和数值，普通中间值要能追溯到同一个定义。
                    Fact other = values.get(f.address);
                    return other == null || other.type != f.type || !IrSupport.same(f.value, other.value);
                });
            }
            // 交集只可能越来越小。已经没有可沿用的项，就不用继续扫描其余前驱。
            if (result.isEmpty()) break;
        }
        return result;
    }

    /**
     * 将第二个参数描述的最新内容登记到第一个参数给出的已知地址表中，为后续读取提供替代值。
     * 同一地址只保留一份当前记录，限制表的容量可以控制逐次检查地址重叠的成本。
     * 被移除的记录以后按未知处理，必要时重新访存。
     */
    private static void remember(Map<Address,Fact> facts, Fact fact) {
        facts.put(fact.address,fact);
        if (facts.size() > MAX_FACTS) facts.remove(facts.keySet().iterator().next());
    }

    /**
     * 判断传入类型是否能作为单个标量直接进行内存值传递。
     * 三十二位整数、八位字符和一位布尔量都可用一个中间值表示。
     * 整段数组有多个可单独变化的元素，不能把一次读写某个位置所得的标量当作整段对象的内容。
     */
    private static boolean scalar(IrType type) {
        return type.IsInt32Type() || type.IsInt8Type() || type.IsInt1Type();
    }

    /**
     * 求出传入类型在内存中的实际字节数，让不同类型的地址计算和重叠判断使用相同的长度单位。
     * 字符和布尔量占一个字节，普通整数占四个字节，数组按元素个数和宽度换算。
     * 两次访问起点不同，覆盖的字节仍可能相交。
     */
    private static int bytes(IrType type) {
        if (type instanceof IrArrayType array) return array.GetArraySize()*bytes(array.GetElementType());
        return type.IsInt8Type() || type.IsInt1Type() ? 1 : 4;
    }

    /**
     * 将传入指针整理成可比较的地址记录，使写入和后来的读取即使通过不同取址指令生成，也有机会认出同一元素。
     * 沿取址链回到根对象。所有下标都已知时，累加每一层下标乘元素宽度的结果，得到相对根对象的字节偏移。
     * 动态下标则保留原指针作为标识。这样可以复用同一个动态地址，又不会把同一数组的不同动态下标误认成同一元素。
     */
    private static Address address(IrValue pointer) {
        IrValue root = pointer;
        int offset = 0;
        boolean known = true;
        // 每退回一层就取出本层基址和下标。常量下标按原位宽解释正负，再乘这一层的元素宽度。
        while (root instanceof GepInstr gep) {
            IrValue base = gep.GetUseValueList().get(0), index = gep.GetUseValueList().get(1);
            // 已知下标按原位宽还原正负，乘这一层的元素宽度后加到总偏移。动态下标让总偏移未知，但仍要沿基址找到根对象。
            if (IrSupport.isNumber(index)) offset += IrSupport.signedNumber(index)*bytes(GepInstr.GetTargetType(base));
            else known = false;
            root = base;
        }
        return new Address(root,known ? offset : null,known ? null : pointer);
    }

    /**
     * 判断传入的根地址能否代表一个独立的存储对象。不同的局部分配和不同的全局定义分别拥有自己的空间。
     * 两个指针形参虽然是不同的中间值，调用者却可能传入同一个数组。因此形参名字不同不足以证明两次访问互不影响。
     */
    private static boolean object(IrValue value) {
        return value instanceof AllocateInstr || value instanceof IrGlobalValue;
    }

    /**
     * 判断两次访问是否可能触及同一个字节，决定新写入后哪些旧内容仍能使用。
     * 前四项分别给出两组地址与宽度，最后一项是独立局部位置集合。
     * 根对象不同且能证明各自独立时可以排除重叠。
     * 根相同时还要比较实际字节范围，因为较宽的写入可能只覆盖先前读取的一部分。
     * 下标在运行时确定或两个形参可能指向同一对象时，返回真表示不能排除重叠。只有返回假才能放心保留原记录。
     */
    private static boolean overlaps(Address a, int aWidth, Address b, int bWidth, Set<IrValue> privateSlots) {
        if (a.root != b.root) {
            // 根不同还要检查是否确实是两个独立对象。若其中一个是私有槽，也能排除另一个指针绕过槽名来改写它。
            if (object(a.root) && object(b.root) || privateSlots.contains(a.root) || privateSlots.contains(b.root)) return false;
            return true;
        }
        // 根相同但有一个下标要到运行时才能知道，就无法确定两段范围错开，按可能重叠处理。
        if (a.offset == null || b.offset == null) return true;
        // 一次最多检查四个字节。直接比较每个字节的位置，即使地址加到三十二位边界后回绕，也不会漏掉相交的部分。
        for (int i = 0; i < aWidth; i++) for (int j = 0; j < bWidth; j++)
            if (a.offset+i == b.offset+j) return true;
        return false;
    }
}
