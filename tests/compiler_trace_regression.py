"""Isolated inputs for the trace tests. They are never read by the compiler."""
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SOURCE = """int pick(int a[], int j, int x, int y, int z) {
    int v = a[j];
    printf("%d ", v);
    return v + x * 8 + y + z;
}
int twice(int x) { return x + x; }
int main() {
    int a[3] = {5, 7, 9};
    int n;
    n = get_int();
    int s = 0;
    int i = 0;
    while (i < 3) { s = s + i; i = i + 1; }
    printf("%d", pick(a, n, twice(n), s, 11));
    return 0;
}
"""


class TraceTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        work = tempfile.TemporaryDirectory()
        cls.addClassCleanup(work.cleanup)
        cls.root = Path(work.name)
        cls.classes = supplied_classes or cls.root / "classes"
        if not supplied_classes:
            subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "-d", cls.classes,
                            *sorted((ROOT / "src").rglob("*.java"))], check=True)

    def compile(self, case, *flags, source=SOURCE):
        case.mkdir(exist_ok=True)
        (case / "testfile.txt").write_text(source, encoding="utf-8")
        # 追踪测试显式开启报告；用例传入 -Dcompiler.trace=false 时仍以最后的参数为准。
        subprocess.run(["java", "-Dfile.encoding=UTF-8", "-Dcompiler.trace=true", *flags, "-cp", self.classes, "Compiler"],
                       cwd=case, check=True, timeout=30, capture_output=True)
        return {p.name: p.read_bytes() for p in case.glob("*.txt")}

    def test_detailed_report_and_unchanged_artifacts(self):
        case = self.root / "trace"
        before = self.compile(case, "-Dcompiler.debug=false", "-Dcompiler.trace=false")
        self.assertFalse(before["error.txt"])
        self.assertFalse((case / "compiler_trace.md").exists())
        after = self.compile(case, "-Dcompiler.debug=false", "-Dcompiler.trace=true")
        self.assertEqual(before, after)
        report = (case / "compiler_trace.md").read_text(encoding="utf-8")
        variables = report.split("## 源码变量与寄存器分配")[1].split("## 源码行索引")[0]
        self.assertRegex(variables, r"\| `pick` \| `z` \|[^\n]*56\(\$sp\)[^\n]*\$s3")
        self.assertRegex(variables, r"\| `pick` \| `v` \|[^\n]*\$s0[^\n]*sw \$s0, 16\(\$sp\)")
        self.assertRegex(variables, r"\| `main` \| `s` \|[^\n]*常量记录[^\n]*`3`")
        self.assertEqual(len(re.findall(r"\| (?:全局|`\w+`) \| `a` \|", variables)), 2)
        for keyword in ["源码行索引", "考点索引", "函数索引", "L14", "L2", "@f_pick",
                        "第 5 个实参", "16($sp)", "数组寻址", "跨调用", "栈帧", "冲突",
                        "SmallFunctionInline", "删除", "新增", "优化前", "优化后",
                        "BackEnd.emit", "getelementptr", "sll", "jal", "IN=", "OUT="]:
            self.assertIn(keyword, report, keyword)
        for name, text in after.items():
            if name in ["llvm_ir.txt", "mips.txt"] or "优化" in name:
                self.assertFalse(text.decode("utf-8").strip() in report, name)
        self.assertFalse("全文" in report)
        lines = report.split("## 源码行索引")[1].split("## 考点索引")[0]
        topics = report.split("## 考点索引")[1].split("## 函数索引")[0]
        functions = report.split("## 函数索引")[1].split("## 优化执行统计")[0]
        for section in [lines, topics, functions]:
            for word in ["16($sp)", "56($sp)", "4 字节", "内联", "3 次", "s = 3", "$s0"]:
                self.assertTrue(word in section, word)
            self.assertFalse("BackEnd." in section or "OptimizeManager." in section)
        for i, words in [(2, ["a[j]", "4 字节", "$t5", "$s0"]),
                         (4, ["左移 3 位"]), (13, ["步长", "3 次"]),
                         (14, ["第 5 个实参", "16($sp)", "twice"])]:
            answer = lines.split(f"**L{i}**")[1].split(f"**L{i + 1}**")[0].split("\n", 1)[1]
            for word in words:
                self.assertIn(word, answer)
        self.assertRegex(functions, r"(?s)### `twice`.*?内联.*?不再")
        anchors = re.findall(r'<a id="([^"]+)">', report)
        self.assertEqual(len(anchors), len(set(anchors)))
        self.assertFalse(set(re.findall(r'\]\(#([^)]+)\)', report)) - set(anchors))
        self.assertRegex(report, r"第 5 个形参 .*56\(\$sp\).*\$s3")
        self.assertIn("单块内联 关联 L6/L14", report)
        self.assertIn("迭代 3 次", report)
        self.check_mapping(report, after)

    def check_mapping(self, report, outputs):
        for stage, title in [("前", "第一阶段"), ("后", "第三阶段")]:
            code = next(v.decode("utf-8").splitlines() for k, v in outputs.items()
                        if "优化" + stage + "目标" in k or k == ("mips_before.txt" if stage == "前" else "mips_after.txt"))
            part = report.split("## " + title)[1].split("\n## ")[0]
            mapped = re.findall(r"^  M(\d+)  (\w+)$", part, re.MULTILINE)
            self.assertTrue(mapped)
            for number, line in mapped:
                self.assertEqual(code[int(number) - 1].strip().split()[0], line)

    def test_byte_array_answers_follow_the_input(self):
        case = self.root / "byte"
        outputs = self.compile(case, "-Dcompiler.debug=false", "-Dcompiler.trace=true",
            source="""char letters[3]={'a','b','c'};
int main() {
    int pos;
    pos = get_int();
    printf("%c", letters[pos]);
    return 0;
}
""")
        self.assertFalse(outputs["error.txt"])
        intro = (case / "compiler_trace.md").read_text(encoding="utf-8").split("## 优化执行统计")[0]
        answer = intro.split("**L5**")[1].split("**L6**")[0].split("\n", 1)[1]
        for word in ["letters[pos]", "1 字节", "lbu"]:
            self.assertIn(word, answer)
        self.assertFalse("twice" in intro or "第 5 个实参" in intro)

    def test_void_return_and_branch(self):
        case = self.root / "void"
        outputs = self.compile(case, "-Dcompiler.debug=false", "-Dcompiler.trace=true",
            source="""void show(int x) { if (x < 3) {printf("a");} else {printf("b");} }
int main() { int x; x=get_int(); show(x); return 0; }
""")
        report = (case / "compiler_trace.md").read_text(encoding="utf-8")
        self.assertIn("空返回", report)
        self.assertIn("条件分支反转", report)
        self.check_mapping(report, outputs)

    def test_enabled_and_error(self):
        case = self.root / "default"
        output = self.compile(case, "-Dcompiler.optimize=off", "-Dcompiler.trace=true")
        path = case / "compiler_trace.md"
        report = path.read_text(encoding="utf-8")
        self.assertIn("当前选用**优化前**", report)
        self.assertFalse(output["mips.txt"].decode("utf-8").strip() in report)
        self.compile(case, "-Dcompiler.trace=true", source="int main(){return missing;}\n")
        report = path.read_text(encoding="utf-8")
        self.assertIn("跳过", report)
        self.assertNotIn("@f_pick", report)

    def test_recompile_same_directory_uses_latest_source(self):
        case = self.root / "changes"
        for name, width, previous in [("quadruple", 4, "scale_other"), ("scale_other", 32, "quadruple")]:
            source = f"""int {name}(int amount) {{
    printf("%d ", amount);
    return amount * {width};
}}
int main() {{
    int number = get_int();
    printf("%d", {name}(number));
    return 0;
}}
"""
            files = self.compile(case, "-Dcompiler.debug=false", "-Dcompiler.trace=true", source=source)
            self.assertFalse(files["error.txt"])
            text = (case / "compiler_trace.md").read_text(encoding="utf-8")
            self.assertNotIn(previous, text)
            self.assertNotIn("twice", text)
            self.assertNotIn("第 5 个实参", text)
            for line, statement in enumerate(source.splitlines(), 1):
                self.assertIn(f"**L{line}** `{statement.strip()}`", text)
            by_line, rest = text.split("## 考点索引", 1)
            by_topic, rest = rest.split("## 函数索引", 1)
            by_function = rest.split("## 优化执行统计", 1)[0]
            for part in [by_line, by_topic, by_function]:
                self.assertIn(name, part)
                self.assertIn(f"左移 {width.bit_length() - 1} 位", part)
            self.assertIn(f"### `{name}`", by_function)
            overview = text.split("## 源码行索引", 1)[0]
            self.assertIn("本次源码", overview)
            self.assertIn(f"`{name}`", overview)
            allocation = text.split("## 源码变量与寄存器分配")[1].split("## 源码行索引")[0]
            self.assertIn(f"| `{name}` |", allocation)
            self.assertIn("| `amount` |", allocation)
            self.assertIn("| `number` |", allocation)
            self.assertNotIn(previous, allocation)
            self.check_mapping(text, files)

    def test_distinct_inline_sites_and_calls(self):
        case = self.root / "sites"
        program = """int increase(int d) {
    return d + 3;
}
int main() {
    int n = get_int();
    int u = increase(n);
    int v = increase(n + 5);
    printf("%d %d", u, v);
    return 0;
}
"""
        self.assertFalse(self.compile(case, "-Dcompiler.trace=true", source=program)["error.txt"])
        report = (case / "compiler_trace.md").read_text(encoding="utf-8")
        definition = report.split("**L2**")[1].split("**L3**")[0]
        for expected in ["调用点 L6", "调用点 L7", "n + 5"]:
            self.assertIn(expected, definition)
        self.assertIn("调用点 L6", report.split("**L6**")[1].split("**L7**")[0])
        self.assertNotIn("调用点 L7", report.split("**L6**")[1].split("**L7**")[0])
        self.assertIn("调用点 L7", report.split("**L7**")[1].split("**L8**")[0])
        self.assertNotIn("调用点 L6", report.split("**L7**")[1].split("**L8**")[0])


if __name__ == "__main__":
    supplied_classes = Path(sys.argv.pop(1)).resolve() if len(sys.argv) > 1 else None
    unittest.main()
