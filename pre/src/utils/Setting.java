package utils;

public class Setting {
    // 考试报告总开关。改成 true 后直接运行 Compiler，生成 compiler_trace.md 和 line-table.md。
    // false 时不收集报告明细，保留磁盘上已有的报告。考试时保持 FINE_TUNING 为 true。
    public static final boolean PRINT_COMPILER_TRACE = true;
    // 生成考试报告时默认关闭控制台调试。需要单独控制时可直接把这里改为 true 或 false。
    public static final boolean DEBUG = true;
    // 0 看所有源码行；填行号只看该行。符号表保留完整的作用域关系。
    public static final int DEBUG_LINE = 0;
    // ALL / LEX / PARSE / SEM / SYMBOL / IR / ERROR。按阶段输出源码对照结果。
    public static final String DEBUG_STAGE = "ALL";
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
