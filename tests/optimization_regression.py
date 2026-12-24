"""Run with python tests/optimization_regression.py [compiled-classes]."""
from pathlib import Path
import json
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
MARS = ROOT / "tools/mars/mars-2026-BUAA.jar"
FLAGS = ["java", "-Dcompiler.debug=false", "-Dfile.encoding=UTF-8", "-Djava.awt.headless=true"]


class OptimizationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        work = tempfile.TemporaryDirectory()
        cls.addClassCleanup(work.cleanup)
        cls.root = Path(work.name)
        cls.classes = supplied_classes or cls.root / "classes"
        if not supplied_classes:
            subprocess.run(["javac", "--release", "17", "-encoding", "UTF-8", "-d", cls.classes,
                            *sorted((ROOT / "src").rglob("*.java"))], check=True)

    def check(self, source, *runs):
        case = self.root / self._testMethodName
        case.mkdir()
        (case / "testfile.txt").write_text(source, encoding="utf-8")
        subprocess.run([*FLAGS, "-cp", self.classes, "Compiler"], cwd=case,
                       check=True, timeout=30, stdout=subprocess.DEVNULL)
        self.assertEqual((case / "error.txt").read_bytes().strip(), b"")
        ir = (case / "llvm_ir.txt").read_text(encoding="utf-8")
        self.assembly = (case / "mips.txt").read_text(encoding="utf-8")
        for stdin, expected in runs:
            run = subprocess.run([*FLAGS, "-jar", MARS, "--no-copyright", "--messages-to-stderr",
                                  "--start-at-main", "--max-steps=1000000",
                                  "--assemble-error-exit-code=2", "--simulate-error-exit-code=3",
                                  "mips.txt"], cwd=case, input=stdin, capture_output=True,
                                 text=True, timeout=30, check=True)
            self.assertEqual(run.stdout.removesuffix("\n"), expected)
            cycles = json.loads((case / "instruction_statistics.json").read_text())["finalCycles"]
            print(self._testMethodName, cycles, flush=True)
        return ir

    def test_read_only_array(self):
        ir = self.check('''int table[6]={4,8,17};
            int main(){printf("%d %d",table[2],table[5]);return 0;}''', ("", "17 0"))
        self.assertNotIn("load i32", ir)

    def test_dead_array_preserves_input(self):
        ir = self.check('''int main(){int a[4]; int x; x=get_int(); a[2]=x;
            x=get_int(); printf("%d",x);return 0;}''', ("3\n9\n", "9"))
        self.assertNotIn("alloca [4 x i32]", ir)

    def test_branch_store_forwarding(self):
        ir = self.check('''int main(){int a[3]; int n; n=get_int();
            if(n){a[0]=19;a[1]=3;}else{a[0]=19;a[1]=7;}
            printf("%d %d",a[0],a[1]);return 0;}''', ("0\n", "19 7"), ("1\n", "19 3"))
        self.assertEqual(ir.count("load i32"), 1)

    def test_alias_and_call(self):
        self.check('''int g[2]={3,4};
            int f(int a[],int b[],int k){int x=a[0];if(k){b[0]=9;}
                printf("%d ",x);return a[0];}
            int main(){int n; n=get_int();printf("%d %d",f(g,g,n),g[0]);return 0;}''',
                   ("1\n", "3 9 9"), ("0\n", "3 3 3"))

    def test_overwritten_store(self):
        ir = self.check('''int a[2]; int main(){int k;k=get_int();
            a[0]=1;a[0]=8;printf("%d",a[k]);return 0;}''', ("0\n", "8"), ("1\n", "0"))
        self.assertNotIn("store i32 1,", ir)

    def test_cross_block_load(self):
        ir = self.check('''int main(){int a[2]={7,11};int k;int x;k=get_int();
            x=a[k];if(k){x=x+1;}printf("%d",x+a[k]);return 0;}''', ("1\n", "23"), ("0\n", "14"))
        self.assertEqual(ir.count("load i32, i32* %"), 2)
        body = self.assembly.split("__sysy_main:\n")[1].split("__sysy_return_")[0]
        self.assertNotRegex(body, r"move \$t\d, \$t\d\s*\n\s*addu")

    def test_branch_arms_are_independent(self):
        self.check('''int f(int n,int k){while(n>0){k=k*k%101;n=n-1;}return k;}
            int main(){int n;int x;n=get_int();if(n>1){x=f(n,2);}
            else{x=f(n,2)+1;}printf("%d %d",x,f(n,3));return 0;}''',
                   ("1\n", "5 9"), ("3\n", "54 97"))

    def test_loop_with_conditional_exit(self):
        self.check('''int a[5]={9,7,5,3,1};
            int main(){int i=0;int n;int s=0;n=get_int();
            while(i<5){if(a[i]<n){break;}s=s+a[i];i=i+1;}
            printf("%d %d",s,i);return 0;}''', ("4\n", "21 3"), ("10\n", "0 0"))

    def test_indexed_addresses(self):
        self.check('''int pad[3]={1,2,3};int g[3]={11,13,17};
            int main(){int a[3]={2,3,4};int n;n=get_int();
            a[n]=a[n]+g[n];printf("%d %d",a[n],a[0]);return 0;}''',
                   ("0\n", "13 13"), ("2\n", "21 2"))
        body = self.assembly.split("__sysy_main:\n")[1].split("__sysy_return_")[0]
        self.assertNotRegex(body, r"addiu \$t\d, \$(sp|gp), \d+\s*\n\s*sll")

    def test_static_address_across_calls(self):
        self.check('''int main(){printf("a");printf("b");printf("a");return 0;}''', ("", "aba"))
        self.assertNotRegex(self.assembly, r"sw \$s[0-7],")

    def test_parameter_offset(self):
        self.check('''int read(int a[]){printf("x");return a[2];}
            int main(){int a[3]={1,2,3};printf("%d",read(a));return 0;}''', ("", "x3"))
        self.assertNotIn("sll $t1, $t1, 2", self.assembly)

    def test_escaping_pointer_and_bytes(self):
        self.check('''char g[3]={'A','B','C'};
            void change(char a[],int k){printf("x");a[k]=(char)255;}
            int main(){int k;k=get_int();change(g,k);
            printf("%d %d",(int)g[1],(int)g[k]);return 0;}''',
                   ("1\n", "x255 255"), ("2\n", "x66 255"))

    def test_equal_constant_arguments(self):
        ir = self.check('''int f(int n,int k){while(n>0){k=k*k%101;n=n-1;}return k;}
            int main(){int n;n=get_int();printf("%d",f(n,2)+f(n,2));return 0;}''',
                        ("3\n", "108"))
        self.assertEqual(ir.count("call i32 @f_f("), 1)

    def test_short_array_loop(self):
        ir = self.check('''int main(){int a[4];int i=0;int n;int s=0;n=get_int();
            while(i<4){a[i]=n+i;s=s+a[i]*a[i];i=i+1;}
            printf("%d %d %d",s,a[3],i);return 0;}''', ("2\n", "54 5 4"))
        self.assertNotIn("br i1", ir)

    def test_reverse_stride(self):
        ir = self.check('''int table[6]={4,8,17,9,2,11};
            int main(){int s=0; int i=5;
            while(i>=1){s=s+table[i];i=i-2;}printf("%d %d",s,i);return 0;}''',
                        ("", "28 -1"))
        self.assertNotIn("br i1", ir)

    def test_unroll_limits_and_zero_trips(self):
        ir = self.check('''int a[10]={1,2,3,4,5,6,7,8,9,10};
            int main(){int i=6; int s=0;
            while(i<2){s=s+a[i];i=i+1;}
            while(i!=0){s=s+a[i];i=i-2;}
            while(i<9){s=s+a[i];i=i+1;}
            printf("%d %d",s,i);return 0;}''', ("", "60 9"))
        self.assertEqual(ir.count("br i1"), 1)

    def test_multiple_counter_writes(self):
        self.check('''int a[6]={1,2,3,4,5,6};
            int main(){int s=0;int i=0;
            while(i<6){i=i+1;s=s+a[i];i=i+1;}
            printf("%d %d",s,i);return 0;}''', ("", "12 6"))

    def test_large_global_address(self):
        self.check('''int pad[9000];int a[2]={8,9};
            int main(){int k;k=get_int();pad[8999]=k;
            printf("%d %d",a[k],pad[8999]);return 0;}''', ("1\n", "9 1"))

    def test_store_visible_to_callee(self):
        self.check('''int g[2]={2,1};
            void show(){printf("%d ",g[0]);g[0]=18;}
            int main(){int x;g[0]=7;show();x=g[0];g[0]=11;
            printf("%d %d",x,g[0]);return 0;}''', ("", "7 18 11"))

    def test_no_speculation_or_stale_loop_value(self):
        self.check('''int a[2]={3,4};
            int main(){int i=0;int n;int s=a[0];n=get_int();
            while(i<n){s=s+a[0];a[0]=a[0]+1;i=i+1;}
            printf("%d %d",s,a[0]);return 0;}''', ("0\n", "3 3"), ("3\n", "15 6"))


if __name__ == "__main__":
    supplied_classes = Path(sys.argv.pop(1)).resolve() if len(sys.argv) > 1 else None
    unittest.main()
