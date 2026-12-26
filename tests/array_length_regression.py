"""验证普通数组和常量数组的长度类型检查。可传入已构建的 classes 目录。"""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
MARS = ROOT / "tools/mars/mars-2026-BUAA.jar"


class ArrayLengthTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        work = tempfile.TemporaryDirectory()
        cls.addClassCleanup(work.cleanup)
        cls.work = Path(work.name)
        cls.classes = supplied_classes or cls.work / "classes"
        if not supplied_classes:
            subprocess.run(
                ["javac", "--release", "17", "-encoding", "UTF-8", "-d", cls.classes,
                 *sorted((ROOT / "src").rglob("*.java"))], check=True,
            )

    def compile(self, folder, body):
        (folder / "testfile.txt").write_text(f"int main(){{\n{body}\nreturn 0;\n}}\n", encoding="utf-8")
        subprocess.run(
            ["java", "-Dfile.encoding=UTF-8", "-Dcompiler.debug=false", "-Dcompiler.trace=false",
             "-cp", self.classes, "Compiler"], cwd=folder, check=True, capture_output=True, timeout=30,
        )
        return (folder / "error.txt").read_text(encoding="utf-8")

    def test_invalid_length_types(self):
        cases = {
            "variable": ("int a['A'];\na[0]=1;", "2 e"),
            "constant": ("const int a['A']={1};", "2 e"),
            "char_symbol": ("const char n='A';\nint a[n];", "3 e"),
            "undefined": ("int a[\nmissing];", "3 c"),
        }
        for name, (body, expected) in cases.items():
            with self.subTest(name=name), tempfile.TemporaryDirectory(dir=self.work) as work:
                folder = Path(work)
                self.assertEqual(self.compile(folder, body), expected + "\n")
                outputs = [folder / "llvm_ir.txt", folder / "mips.txt",
                           *folder.glob("*中间代码.txt"), *folder.glob("*目标代码.txt")]
                self.assertFalse(any(p.is_file() and p.stat().st_size for p in outputs))

    def test_int_constant_and_explicit_cast(self):
        with tempfile.TemporaryDirectory(dir=self.work) as work:
            folder = Path(work)
            self.assertEqual(self.compile(folder, 'const int n=2; int a[n]={7,8};\n'
                                           'const int b[(int)\'A\']={10};\n'
                                           'printf("%d %d",a[1],b[0]);'), "")
            for mode in ("前", "后"):
                target = next(folder.glob(f"*优化{mode}目标代码.txt"))
                run = subprocess.run(
                    ["java", "-Dfile.encoding=UTF-8", "-jar", MARS, "--no-copyright",
                     "--messages-to-stderr", "--start-at-main", "--max-steps=1000000",
                     "--assemble-error-exit-code=2", "--simulate-error-exit-code=3", target],
                    cwd=folder, check=True, capture_output=True, timeout=30,
                )
                self.assertEqual(run.stdout.decode("utf-8").replace("\r\n", "\n").removesuffix("\n"), "8 10")


if __name__ == "__main__":
    supplied_classes = Path(sys.argv.pop(1)).resolve() if len(sys.argv) > 1 and not sys.argv[1].startswith("-") else None
    unittest.main()
