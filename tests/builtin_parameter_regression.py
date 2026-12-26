"""验证内置输入输出函数的参数诊断。可选参数为已构建的 classes 目录。"""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]


class BuiltinParameterTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        work = tempfile.TemporaryDirectory()
        cls.addClassCleanup(work.cleanup)
        cls.work = Path(work.name)
        cls.classes = supplied_classes or cls.work / "classes"
        if not supplied_classes:
            subprocess.run(
                ["javac", "--release", "17", "-encoding", "UTF-8", "-d", cls.classes,
                 *sorted((ROOT / "src").rglob("*.java"))],
                check=True,
            )

    def compile(self, body):
        with tempfile.TemporaryDirectory(dir=self.work) as work:
            folder = Path(work)
            (folder / "testfile.txt").write_text(
                f"int main(){{\n{body}\nreturn 0;\n}}\n", encoding="utf-8")
            subprocess.run(
                ["java", "-Dfile.encoding=UTF-8", "-Dcompiler.debug=false", "-Dcompiler.trace=false",
                 "-cp", self.classes, "Compiler"],
                cwd=folder, check=True, capture_output=True, timeout=30,
            )
            errors = (folder / "error.txt").read_text(encoding="utf-8")
            targets = [folder / "mips.txt", *folder.glob("*目标代码.txt")]
            return errors, any(path.is_file() and path.stat().st_size for path in targets)

    def test_each_invalid_call(self):
        cases = {
            "d_builtin_extra": ("get_int(1);", "2 d"),
            "d_builtin_missing": ("put_int();", "2 d"),
            "e_builtin_char": ("put_int('A');", "2 e"),
            "e_builtin_buffer": ("int a[3]={0};\nget_string(a,3);", "3 e"),
            "d_get_char_extra": ("get_char(1);", "2 d"),
            "e_get_string_capacity": ("char a[3];\nget_string(a,'A');", "3 e"),
            "e_put_char_int": ("put_char(65);", "2 e"),
            "e_put_string_buffer": ("int a[3];\nput_string(a);", "3 e"),
            "e_put_str_alias_buffer": ("int a[3];\nput_str(a);", "3 e"),
        }
        for name, (body, expected) in cases.items():
            with self.subTest(name=name):
                errors, has_target = self.compile(body)
                self.assertEqual(errors, expected + "\n")
                self.assertFalse(has_target)

    def test_valid_calls_with_scalar_array_and_explicit_cast(self):
        errors, has_target = self.compile(
            "int n=get_int();\n"
            "char c=get_char(), s[4];\n"
            "get_string(s,4);\n"
            "put_int(n); put_int((int)c);\n"
            "put_char(c); put_char((char)65); put_string(s);\n"
            'printf("%d %c", n, c);'
        )
        self.assertEqual(errors, "")
        self.assertTrue(has_target)


if __name__ == "__main__":
    supplied_classes = Path(sys.argv.pop(1)).resolve() if len(sys.argv) > 1 and not sys.argv[1].startswith("-") else None
    unittest.main()
