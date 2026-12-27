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
     * 按控制流的逆后序逐块处理，尽量先看完前驱，再处理后继。每到一个块，先合并各条来路都认可的值。
     * 沿指令往下走，读到已知值就替换，遇到写入就更新记录，最后统一删掉已被覆盖的写入。
     */
    static void run(IrFunction function, ControlFlow flow, FunctionEffects effects) {
        if (System.getProperty("compiler.memoryForward","on").equalsIgnoreCase("off")) return;
        Set<IrValue> privateSlots = IrSupport.scalarSlots(function);
        Map<IrBasicBlock, Map<Address, Fact>> outgoing = new HashMap<>();
        for (IrBasicBlock block : flow.reversePostOrder()) {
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
                    instr.ModifyAllUsersToNewValue(args.get(0));
                    IrSupport.detach(instr);
                    it.remove();
                // 纯函数不会通过这些地址读写外部状态，两张表都能保留。其他调用和输入输出可能让旧记录失效，先清空再往下看。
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
                    // 旧写入还在表里，说明中间没有必须保留的读取。现在又往同一地址写入相同类型的值，旧值就被完整覆盖了。
                    StoreInstr old = pending.put(address, store);
                    if (old != null && old.GetUseValueList().get(0).GetIrType() == type) {
                        overwritten.add(old);
                    }
                    if (pending.size() > MAX_FACTS) pending.clear();
                    // 一次写入可能只改掉另一个值的部分字节。先删掉所有可能重叠的记录，才能把刚写进去的值记下来。
                    facts.values().removeIf(f -> overlaps(address,width,f.address,f.width,privateSlots));
                    remember(facts,new Fact(address,value,type,width));
                } else if (instr instanceof LoadInstr) {
                    if (!scalar(instr.GetIrType())) { pending.clear(); continue; }
                    Address address = address(args.get(0));
                    Fact previous = facts.get(address);
                    // 地址对得上，还要看读出的类型是否相同。两项都符合，就让使用者直接取已知的值，省掉这一次访存。
                    if (previous != null && previous.type.equals(instr.GetIrType())) {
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
     * 先拿第一个前驱的记录作起点，再逐个对照其他前驱。只要有一路缺少记录、类型不同或值不同，就把这一项划掉。
     * 循环回边还没处理时，后续各轮可能带来不同的值，所以这次不从前驱继承任何记录。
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

    /** 同一地址只留最新的值。超过一百二十八项就移除表首的记录，后面再用到它时重新读取即可。 */
    private static void remember(Map<Address,Fact> facts, Fact fact) {
        facts.put(fact.address,fact);
        if (facts.size() > MAX_FACTS) facts.remove(facts.keySet().iterator().next());
    }

    /** 整数、字符和布尔值的一次读写都对应一个标量，能直接记下这次读到或写入的值。 */
    private static boolean scalar(IrType type) {
        return type.IsInt32Type() || type.IsInt8Type() || type.IsInt1Type();
    }

    /** 下标数的是元素，地址数的是字节。整数占四字节，字符和布尔值各占一字节，数组再用长度乘每个元素的大小。 */
    private static int bytes(IrType type) {
        if (type instanceof IrArrayType array) return array.GetArraySize()*bytes(array.GetElementType());
        return type.IsInt8Type() || type.IsInt1Type() ? 1 : 4;
    }

    /**
     * 从最终指针沿每层下标往回找，直到找到最初的对象。每层用带符号的下标乘元素大小，再把各层字节偏移加起来。
     * 碰到变量下标仍要继续找根对象，但总偏移已经算不准了，改用原指针来识别这次访问。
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

    /** 局部分配和全局定义各自有独立的存储空间。两个形参的名字即使不同，调用时也可能传进同一块内存。 */
    private static boolean object(IrValue value) {
        return value instanceof AllocateInstr || value instanceof IrGlobalValue;
    }

    /**
     * 先看两次访问从哪里出发。不同的独立对象不会重叠，地址没有传出去的局部槽也不会被别的指针改写。
     * 来源不明或者下标会变时，保守地认为可能重叠。起点相同且偏移已知，才逐个比较占用的字节。
     */
    private static boolean overlaps(Address a, int aWidth, Address b, int bWidth, Set<IrValue> privateSlots) {
        if (a.root != b.root) {
            if (object(a.root) && object(b.root) || privateSlots.contains(a.root) || privateSlots.contains(b.root)) return false;
            return true;
        }
        if (a.offset == null || b.offset == null) return true;
        // 一次最多检查四个字节。直接比较每个字节的位置，即使地址加到三十二位边界后回绕，也不会漏掉相交的部分。
        for (int i = 0; i < aWidth; i++) for (int j = 0; j < bWidth; j++)
            if (a.offset+i == b.offset+j) return true;
        return false;
    }
}
