package optimize;

import midend.llvm.IrModule;
import midend.llvm.constant.IrConstantArray;
import midend.llvm.instr.*;
import midend.llvm.value.*;
import java.util.*;
import static optimize.IrSupport.*;

/** Fold scalar globals and constant-index reads of proven read-only arrays. */
public final class GlobalConstants {
    private GlobalConstants() { }

    public static boolean run(IrModule module) {
        boolean changed = false;
        Map<IrValue, IrValue> known = new HashMap<>();
        Map<IrValue, IrConstantArray> arrays = new HashMap<>();
        for (IrGlobalValue global : module.GetGlobalValues()) {
            if (isNumber(global.GetInitializer())) known.put(global, global.GetInitializer());
            if (global.GetInitializer() instanceof IrConstantArray array &&
                ArrayUses.onlyAccessedBy(global, LoadInstr.class)) arrays.put(global, array);
        }
        for (IrFunction function : module.GetFunctions()) {
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                for (Instr instr : block.GetInstrList()) {
                    List<IrValue> args = instr.GetUseValueList();
                    for (int i = 0; i < args.size(); i++) {
                        IrValue argument = args.get(i);
                        if (!known.containsKey(argument)) continue;
                        if (instr instanceof LoadInstr && i == 0) continue;
                        if (instr instanceof StoreInstr && i == 1 && isNumber(args.get(0)) &&
                            number(args.get(0)) == number(known.get(argument))) continue;
                        known.remove(argument);
                    }
                }
            }
        }
        for (IrFunction function : module.GetFunctions()) {
            for (IrBasicBlock block : function.GetBasicBlocks()) {
                for (Iterator<Instr> iterator = block.GetInstrList().iterator(); iterator.hasNext();) {
                    Instr instr = iterator.next();
                    if (!(instr instanceof LoadInstr load)) continue;
                    IrValue address = load.GetUseValueList().get(0);
                    IrValue value = known.get(address);
                    if (address instanceof GepInstr gep) {
                        IrConstantArray array = arrays.get(gep.GetUseValueList().get(0));
                        IrValue offset = gep.GetUseValueList().get(1);
                        if (array == null || !isNumber(offset)) continue;
                        int index = signedNumber(offset);
                        if (index < 0 || index >= array.GetArraySize()) continue;
                        var elements = array.GetValues();
                        value = index < elements.size() ? elements.get(index) : constant(0, load.GetIrType());
                    }
                    if (!isNumber(value) || value.GetIrType() != load.GetIrType()) continue;
                    load.ModifyAllUsersToNewValue(value);
                    detach(load);
                    iterator.remove();
                    changed = true;
                }
            }
        }
        return changed;
    }
}
