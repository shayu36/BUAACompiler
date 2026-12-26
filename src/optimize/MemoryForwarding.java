package optimize;

import midend.llvm.instr.*;
import midend.llvm.type.IrArrayType;
import midend.llvm.type.IrPointerType;
import midend.llvm.type.IrType;
import midend.llvm.value.*;
import java.util.*;

/**
 * 跟踪地址、数据类型和当前已知内容。在所有前驱都提供相同信息时，将已知值带入后继块，
 * 省去重复读取。
 * 另行记录本块尚未被实际读取的写入，若同地址同类型再次写入，就能删除已被完全覆盖的旧写入。
 */
final class MemoryForwarding {
    private static final int MAX_FACTS = 128;
    /** 常量下标用根对象和总字节偏移表示。只要有一层下标是变量，就保留整条指针作为区分动态地址的依据。 */
    private record Address(IrValue root, Integer offset, IrValue symbolic) { }
    /**
     * 同时记住地址、已知值、类型和占用字节数。类型用于判断能否直接替换，
     * 宽度用于判断一次写入会覆盖哪些旧记录。
     */
    private record Fact(Address address, IrValue value, IrType type, int width) { }

    /**
     * 按控制流的逆后序扫描各块。读到已知地址且类型一致时直接复用记录中的值，
     * 写入时先撤销可能重叠的记录，再登记新值。
     * 未被替换的真实读取会阻止向前删除它可能观察到的写入。块处理结束后，
     * 统一移除已经确认被覆盖的指令。
     */
    static void run(IrFunction function, ControlFlow flow, FunctionEffects effects) {
        if (System.getProperty("compiler.memoryForward","on").equalsIgnoreCase("off")) return;
        Set<IrValue> privateSlots = IrSupport.scalarSlots(function);
        Map<IrBasicBlock, Map<Address, Fact>> outgoing = new HashMap<>();
        for (IrBasicBlock block : flow.reversePostOrder()) {
            Map<Address,Fact> facts = incoming(flow, block, outgoing);
            // 已知内容可以传到后继块。尚未被读取的写入只在当前块中追踪，
            // 跨分支时不能仅凭某一路的覆盖就删除它。
            Map<Address, StoreInstr> pending = new HashMap<>();
            Set<StoreInstr> overwritten = new HashSet<>();
            for (Iterator<Instr> it = block.GetInstrList().iterator(); it.hasNext();) {
                Instr instr = it.next();
                List<IrValue> args = instr.GetUseValueList();
                // 元素指针再加零仍是同类型的原指针。指向整数组的指针取首元素会改变类型，需要保留这次转换。
                if (instr instanceof GepInstr && IrSupport.isNumber(args.get(1)) && IrSupport.number(args.get(1)) == 0 &&
                    !((IrPointerType)args.get(0).GetIrType()).getTargetType().IsArrayType()) {
                    OptimizationTrace.replace(instr, args.get(0), "下标为零，直接复用同类型基址");
                    instr.ModifyAllUsersToNewValue(args.get(0));
                    IrSupport.detach(instr);
                    it.remove();
                // 已确认的纯调用不能观察或修改这些内存。其他调用和输入输出可能影响可见内容，清空两张记录表。
                } else if (instr instanceof CallInstr call && effects.isPure(call.GetTargetFunction())) {
                    continue;
                } else if (IrSupport.isCall(instr)) {
                    facts.clear();
                    pending.clear();
                } else if (instr instanceof StoreInstr store) {
                    IrValue value = args.get(0);
                    IrType type = value.GetIrType();
                    if (!scalar(type)) { facts.clear(); pending.clear(); continue; }
                    Address address = address(args.get(1));
                    int width = bytes(type);
                    // 同一地址在本块中又被同类型写入，且上一次写入仍在待检查表中，就可以标记上一次为无用写入。
                    StoreInstr old = pending.put(address, store);
                    if (old != null && old.GetUseValueList().get(0).GetIrType() == type) {
                        overwritten.add(old);
                        if (utils.CompilerTrace.active()) OptimizationTrace.note(old, "同一块内 " + old.toString().strip()
                            + " 被 " + store.toString().strip() + " 覆盖，字节宽度 " + width);
                    }
                    if (pending.size() > MAX_FACTS) pending.clear();
                    // 先撤销所有可能被本次写入覆盖的旧记录，再登记刚刚写下的值。
                    facts.values().removeIf(f -> overlaps(address,width,f.address,f.width,privateSlots));
                    remember(facts,new Fact(address,value,type,width));
                } else if (instr instanceof LoadInstr) {
                    if (!scalar(instr.GetIrType())) { pending.clear(); continue; }
                    Address address = address(args.get(0));
                    Fact previous = facts.get(address);
                    // 地址和类型同时匹配才复用旧内容。所有使用者改用已知值后，这条读取不再需要实际执行。
                    if (previous != null && previous.type.equals(instr.GetIrType())) {
                        if (utils.CompilerTrace.active()) OptimizationTrace.replace(instr, previous.value,
                            "同地址同类型，根 " + address.root.GetIrName() + "，字节偏移 "
                            + (address.offset == null ? "符号地址" : address.offset) + "，宽度 " + previous.width);
                        instr.ModifyAllUsersToNewValue(previous.value);
                        IrSupport.detach(instr);
                        it.remove();
                    } else {
                        // 未能替换的读取可能已经观察到先前的写入，因此结束对旧写入的覆盖追踪。
                        // 新读出的值仍然可以供后续相同地址复用。
                        pending.clear();
                        remember(facts,new Fact(address,instr,instr.GetIrType(),bytes(instr.GetIrType())));
                    }
                }
            }
            if (!overwritten.isEmpty()) {
                overwritten.forEach(IrSupport::detach);
                block.GetInstrList().removeIf(overwritten::contains);
            }
            // 普通局部标量另有跨块传播分析，这里只将其余内存的已知值传给后继。
            facts.keySet().removeIf(a -> privateSlots.contains(a.root));
            outgoing.put(block, facts);
        }
    }

    /**
     * 汇合点只保留每个前驱都确认的地址、类型和值。若循环回边的来源块尚未处理，
     * 就先放弃从前驱继承信息，避免拿第一次进入时的值代表所有轮次。
     */
    private static Map<Address, Fact> incoming(ControlFlow flow, IrBasicBlock block,
                                                Map<IrBasicBlock, Map<Address, Fact>> outgoing) {
        Map<Address, Fact> result = new LinkedHashMap<>();
        if (block == flow.blocks.get(0)) return result;
        boolean first = true;
        for (IrBasicBlock pred : flow.predecessors.get(block)) {
            Map<Address, Fact> values = outgoing.get(pred);
            if (values == null) { result.clear(); break; }
            if (first) {
                result.putAll(values);
                first = false;
            } else {
                result.values().removeIf(f -> {
                    Fact other = values.get(f.address);
                    return other == null || other.type != f.type || !IrSupport.same(f.value, other.value);
                });
            }
            if (result.isEmpty()) break;
        }
        return result;
    }

    /** 按地址更新已知值表，超过 128 项时淘汰首项。此后再碰到被淘汰的地址，就重新从内存读取。 */
    private static void remember(Map<Address,Fact> facts, Fact fact) {
        facts.put(fact.address,fact);
        if (facts.size() > MAX_FACTS) facts.remove(facts.keySet().iterator().next());
    }

    /** 按类型识别可逐次记录的三十二位整数、八位字符和一位布尔值。它们都能用一个标量值表示一次读写。 */
    private static boolean scalar(IrType type) {
        return type.IsInt32Type() || type.IsInt8Type() || type.IsInt1Type();
    }

    /** 将元素类型换算成字节宽度。数组按长度递归相乘，字符和布尔各一字节，整型占四字节。 */
    private static int bytes(IrType type) {
        if (type instanceof IrArrayType array) return array.GetArraySize()*bytes(array.GetElementType());
        return type.IsInt8Type() || type.IsInt1Type() ? 1 : 4;
    }

    /**
     * 沿多层元素地址回溯到最初的对象。常量下标按有符号解释，逐层乘元素宽度并累加，
     * 偏移按目标的三十二位运算。
     * 遇到动态下标就用完整指针标识本次地址，不能只凭数组名字相同认定它们是同一元素。
     */
    private static Address address(IrValue pointer) {
        IrValue root = pointer;
        int offset = 0;
        boolean known = true;
        while (root instanceof GepInstr gep) {
            IrValue base = gep.GetUseValueList().get(0), index = gep.GetUseValueList().get(1);
            if (IrSupport.isNumber(index)) offset += IrSupport.signedNumber(index)*bytes(GepInstr.GetTargetType(base));
            else known = false;
            root = base;
        }
        return new Address(root,known ? offset : null,known ? null : pointer);
    }

    /** 识别由局部空间分配或全局定义产生的独立对象。两个不同形参仍有可能指向同一个数组。 */
    private static boolean object(IrValue value) {
        return value instanceof AllocateInstr || value instanceof IrGlobalValue;
    }

    /**
     * 先判断两个根对象能否指向同一片存储。独立分配的不同对象和未外传的私有槽可以排除重叠，
     * 无法确认来源的不同指针则按可能重叠处理。
     * 同一对象中的动态偏移按可能重叠处理，两个偏移都已知时才逐字节检查访问范围。
     */
    private static boolean overlaps(Address a, int aWidth, Address b, int bWidth, Set<IrValue> privateSlots) {
        if (a.root != b.root) {
            if (object(a.root) && object(b.root) || privateSlots.contains(a.root) || privateSlots.contains(b.root)) return false;
            return true;
        }
        if (a.offset == null || b.offset == null) return true;
        // 每次标量访问最多四字节。直接比较每个字节的位置，也能覆盖地址在三十二位边界回绕的情况。
        for (int i = 0; i < aWidth; i++) for (int j = 0; j < bWidth; j++)
            if (a.offset+i == b.offset+j) return true;
        return false;
    }
}
