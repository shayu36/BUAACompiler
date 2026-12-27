package utils;

public class Setting {
    // 控制台输出。CONSOLE 是总开关，下面四项分别控制各阶段，不影响文件写入。
    public static final boolean CONSOLE = true;
    public static final boolean CONSOLE_LEXER = true;  // 词法分析
    public static final boolean CONSOLE_PARSER = true; // 语法分析
    public static final boolean CONSOLE_SYMBOL = true; // 符号表
    public static final boolean CONSOLE_IR = true;     // 与 llvm_ir.txt 使用同一版 IR

    // 手动设置默认产物。true 选用优化后版本，false 选用优化前版本。
    public static final boolean FINE_TUNING = true;
    // VM 参数 -Dcompiler.optimize=off 或 -Dcompiler.optimize=on 可临时覆盖默认值。
    static final boolean OPTIMIZED_OUTPUT = !java.util.Set.of("off", "false", "0")
        .contains(System.getProperty("compiler.optimize", Boolean.toString(FINE_TUNING))
            .toLowerCase(java.util.Locale.ROOT));
    public static final String ARTIFACT_PREFIX = System.getProperty("compiler.case", "testfile14") +
        System.getProperty("compiler.studentId", "24373313") + System.getProperty("compiler.studentName", "贾鑫洋");

    // 文件输出
    public static final boolean PRINT_LEXER = false;
    public static final boolean PRINT_PARSER = false;
    public static final boolean PRINT_SYMBOL = true;
    public static final boolean PRINT_ERROR = true;
    public static final boolean PRINT_LLVM = true;
    public static final boolean PRINT_MIPS = true;
}
