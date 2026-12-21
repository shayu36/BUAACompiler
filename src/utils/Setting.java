package utils;

public class Setting {
    // 控制台调试总开关。设为 false 关闭，也可使用 VM 参数 -Dcompiler.debug=false。
    public static final boolean DEBUG = true;
    // 0 看所有源码行；填行号只看该行。符号表保留完整的作用域关系。
    public static final int DEBUG_LINE = 0;
    // ALL / LEX / PARSE / SEM / SYMBOL / IR / ERROR。按阶段输出源码对照结果。
    public static final String DEBUG_STAGE = "ALL";
    // java -Dcompiler.optimize=off Compiler selects the baseline target.
    public static final boolean FINE_TUNING = !java.util.Set.of("off", "false", "0")
        .contains(System.getProperty("compiler.optimize", "on").toLowerCase(java.util.Locale.ROOT));
    public static final String ARTIFACT_PREFIX = System.getProperty("compiler.case", "testfile14") +
        System.getProperty("compiler.studentId", "24373313") + System.getProperty("compiler.studentName", "贾鑫洋");
    public static final boolean PRINT_LEXER = false;
    public static final boolean PRINT_PARSER = true;
    public static final boolean PRINT_SYMBOL = true;
    public static final boolean PRINT_ERROR = true;
    public static final boolean PRINT_LLVM = true;
    public static final boolean PRINT_MIPS = true;
}
