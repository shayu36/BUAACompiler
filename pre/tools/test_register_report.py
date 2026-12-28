"""用独立编译目录验证优化版报告。直接运行 python tools/test_register_report.py。"""
from pathlib import Path
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class RegisterReport(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        work = tempfile.TemporaryDirectory()
        cls.addClassCleanup(work.cleanup)
        cls.root = Path(work.name)
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", cls.root, "-sourcepath", ROOT / "src",
                        ROOT / "src/Compiler.java"], check=True, cwd=cls.root)

    def compile(self, program):
        folder = self.root / self._testMethodName
        folder.mkdir()
        (folder / "testfile.txt").write_text(program, encoding="utf-8")
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-Dcompiler.optimize=on",
                        "-Dcompiler.trace=true", "-Dcompiler.debug=false", "-cp", self.root, "Compiler"],
                       cwd=folder, check=True, capture_output=True, timeout=45)
        self.assertEqual((folder / "error.txt").read_text(encoding="utf-8"), "")
        return [(folder / name).read_text(encoding="utf-8") for name in ("compiler_trace.md", "mips.txt")]

    def test_cross_call_values_and_conflict(self):
        report, target = self.compile("""int main() {
    int first = get_int();
    int second = get_int();
    printf("%d %d", first, second);
    return 0;
}
""")
        self.assertIn('id="conflicts"', report)
        part = report.split('id="conflicts"')[1].split('id="source"')[0]
        self.assertIn(" --- ", part)
        self.assertRegex(part, r"(?m)^\| .*main\.first L2.*main\.second L3.*%v\d+.*%v\d+.*\|$")
        self.assertIn("first", part)
        self.assertIn("second", part)
        self.assertRegex(part, r"\$s[0-7]")
        self.assertRegex(target, r"sw\s+\$s[0-7],")
        self.assertIn("全局寄存器", part)
        self.assertIn("临时寄存器", part)

    def test_local_temporary_and_scratch(self):
        report, target = self.compile("""int main() {
    int a = get_int();
    int b = a * 7;
    printf("%d", b);
    return 0;
}
""")
        self.assertIn('id="conflicts"', report)
        part = report.split('id="conflicts"')[1].split('id="source"')[0]
        self.assertRegex(part, r"\$t[4-9].*%v|%v.*\$t[4-9]")
        row = next(i for i, line in enumerate(target.splitlines(), 1) if "sll $t1," in line)
        self.assertRegex(part, rf"M{row}\b.*\$t1|\$t1.*M{row}\b")
        self.assertNotIn("first", part)

    def test_pressure_keeps_spilled_values_in_the_graph(self):
        declarations = "\n".join(f"    int item{i} = get_int();" for i in range(11))
        arguments = ", ".join(f"item{i}" for i in range(11))
        report, target = self.compile("int main() {\n" + declarations
            + '\n    printf("' + '%d' * 11 + '", ' + arguments + ');\n    return 0;\n}\n')
        part = report.split('id="conflicts"')[1].split('id="source"')[0]
        self.assertIn("栈槽`<br>", part)
        self.assertIn("item10", part)
        self.assertIn("$s7", target)
        self.assertRegex(part, r"(?m)^\| .*main\.item0 L2.*main\.item10 L12.*%v\d+.*%v\d+.*\|$")

    def test_graph_without_variables(self):
        report, _ = self.compile("int main() { return 0; }\n")
        self.assertIn('id="conflicts"', report)
        self.assertIn("0 个结点", report)
        self.assertNotIn("flowchart", report)


if __name__ == "__main__":
    unittest.main()
