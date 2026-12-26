package utils;

public class Setting {
    // 控制台调试总开关。设为 false 关闭，也可使用 VM 参数 -Dcompiler.debug=false。
    public static final boolean DEBUG = true;
    // 0 看所有源码行；填行号只看该行。符号表保留完整的作用域关系。
    public static final int DEBUG_LINE = 0;
    // ALL / LEX / PARSE / SEM / SYMBOL / IR / ERROR。按阶段输出源码对照结果。
    public static final String DEBUG_STAGE = "ALL";
    // 考试追踪报告开关。改为 false 停止本次报告生成和详细步骤收集；已有报告仍会保留。
    // 命令行 -Dcompiler.trace=true/false 可以临时覆盖这里的值。
    public static final boolean PRINT_COMPILER_TRACE = Boolean.parseBoolean(
        System.getProperty("compiler.trace", "false"));
    // 手动设置默认产物。true 选用优化后版本，false 选用优化前版本。
    public static final boolean FINE_TUNING = true;
    // VM 参数 -Dcompiler.optimize=off 或 -Dcompiler.optimize=on 可临时覆盖默认值。
    static final boolean OPTIMIZED_OUTPUT = !java.util.Set.of("off", "false", "0")
        .contains(System.getProperty("compiler.optimize", Boolean.toString(FINE_TUNING))
            .toLowerCase(java.util.Locale.ROOT));
    public static final String ARTIFACT_PREFIX = System.getProperty("compiler.case", "testfile14") +
        System.getProperty("compiler.studentId", "24373313") + System.getProperty("compiler.studentName", "贾鑫洋");
    public static final boolean PRINT_LEXER = false;
    public static final boolean PRINT_PARSER = false;
    public static final boolean PRINT_SYMBOL = true;
    public static final boolean PRINT_ERROR = true;
    public static final boolean PRINT_LLVM = true;
    public static final boolean PRINT_MIPS = true;
}
