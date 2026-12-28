# 按源码行查优化与后端方法

**本次编译完成** · `testfile.txt` 共 44 行

本表只跟踪 **IR 优化和优化后的后端处理**。本次已开启优化，M 行号对应 `mips.txt`。点击 L 行号查看过程，点击“优”和“后”的编号可查 [编译追踪](compiler_trace.md) 中的原始记录。

编译器按 `OptimizeManager.optimize` 调度优化，再由 `BackEnd.GenerateMips` 调用 `BackEnd.lowerModule` 生成目标代码。表中按编译顺序列出能定位到本行的变换、分析及翻译。内联副本同时关联原语句和调用点。在活跃集合和冲突图中，`&a[i]` 表示元素地址，`a[i]` 表示元素值。优化方法的总调用次数见 [执行统计](compiler_trace.md#passes)。

<a id="index"></a>

## 行号速查

|行号|源码|优化操作|优化后的后端处理|
|---|---|---|---|
|[L1](#L1)|`const int N = 3;`|全局变量局部化、死代码删除|全局数据与字符串|
|[L2](#L2)|`int base = 2;`|—|全局数据与字符串|
|[L3](#L3)|（空行）|—|空行，无独立操作。|
|[L4](#L4)|`int calc(int a[], int n) {`|死代码删除|寄存器分配与跨调用保护、栈帧与形参接收、函数尾声与寄存器恢复|
|[L5](#L5)|`int i = 0, total = 0;`|参与优化检查|控制流与活跃变量、寄存器分配与跨调用保护、局部变量与栈槽、访存与标量读写|
|[L6](#L6)|`while (i < n) {`|常量折叠与公共子表达式、死代码删除、循环不变式外提、标量传播与重复读取|控制流与活跃变量、寄存器分配与跨调用保护、分支跳转与块布局、访存与标量读写、比较与分支融合、条件分支反转、汇编整理|
|[L7](#L7)|`if (a[i] > 0) total = total + a[i];`|常量折叠与公共子表达式、死代码删除|控制流与活跃变量、寄存器分配与跨调用保护、访存与标量读写、数组寻址、比较与分支融合、分支跳转与块布局、算术与强度削弱、条件分支反转、汇编整理|
|[L8](#L8)|`else total = total - 1;`|参与优化检查|控制流与活跃变量、寄存器分配与跨调用保护、访存与标量读写、算术与强度削弱|
|[L9](#L9)|`i = i + 1;`|参与优化检查|控制流与活跃变量、寄存器分配与跨调用保护、访存与标量读写、算术与强度削弱|
|[L10](#L10)|`}`|—|语句块边界，无独立指令。|
|[L11](#L11)|`return total + base;`|只读全局量常量传播|控制流与活跃变量、寄存器分配与跨调用保护、访存与标量读写、算术与强度削弱、返回值与跳转、函数尾声与寄存器恢复、汇编整理|
|[L12](#L12)|`}`|—|语句块边界，无独立指令。|
|[L13](#L13)|（空行）|—|空行，无独立操作。|
|[L14](#L14)|`int main() {`|—|栈帧与形参接收、函数尾声与寄存器恢复|
|[L15](#L15)|`const char tag = 'A';`|死代码删除|无独立后端记录|
|[L16](#L16)|`int a[N] = {1, -2, 3};`|常量折叠与公共子表达式、内存转发与覆盖写删除|控制流与活跃变量、寄存器分配与跨调用保护、局部变量与栈槽、数组寻址|
|[L17](#L17)|`char text[3] = "OK";`|参与优化检查|控制流与活跃变量、寄存器分配与跨调用保护、局部变量与栈槽、数组寻址、访存与标量读写|
|[L18](#L18)|`int x = 8, y = 3;`|死代码删除|无独立后端记录|
|[L19](#L19)|`int p = (x + y) * 2 - x / y;`|标量传播与重复读取、常量折叠与公共子表达式、死代码删除|无独立后端记录|
|[L20](#L20)|`int q = x % y + y * 3;`|标量传播与重复读取、常量折叠与公共子表达式、死代码删除|无独立后端记录|
|[L21](#L21)|`int neg = -y;`|标量传播与重复读取、常量折叠与公共子表达式、死代码删除|无独立后端记录|
|[L22](#L22)|`a[0] = p - q;`|标量传播与重复读取、常量折叠与公共子表达式|控制流与活跃变量、访存与标量读写|
|[L23](#L23)|`a[1] = neg;`|标量传播与重复读取、常量折叠与公共子表达式|控制流与活跃变量、访存与标量读写|
|[L24](#L24)|`a[2] = (a[0] + x) / 2;`|标量传播与重复读取、常量折叠与公共子表达式、内存转发与覆盖写删除|控制流与活跃变量、访存与标量读写|
|[L25](#L25)|（空行）|—|空行，无独立操作。|
|[L26](#L26)|`int result = calc(a, N);`|全局变量局部化、标量传播与重复读取、常量折叠与公共子表达式、死代码删除|控制流与活跃变量、寄存器分配与跨调用保护、局部变量与栈槽、函数调用与实参传递、汇编整理|
|[L27](#L27)|`if (result >= 10 && x != y \|\| !q)`|标量传播与重复读取、常量折叠与公共子表达式、死代码删除、控制流简化|控制流与活跃变量、寄存器分配与跨调用保护、比较与分支融合、分支跳转与块布局、条件分支反转、汇编整理|
|[L28](#L28)|`result = result + q;`|标量传播与重复读取、常量折叠与公共子表达式、控制流简化|控制流与活跃变量、寄存器分配与跨调用保护、算术与强度削弱、访存与标量读写|
|[L29](#L29)|`else`|—|没有单独绑定到本行的操作。跨行语句可查表达式或语句的起始行。|
|[L30](#L30)|`result = result - 1;`|标量传播与重复读取、控制流简化|控制流与活跃变量、寄存器分配与跨调用保护、算术与强度削弱、访存与标量读写|
|[L31](#L31)|（空行）|—|空行，无独立操作。|
|[L32](#L32)|`int i = 0, total = 0;`|死代码删除|无独立后端记录|
|[L33](#L33)|`while (i < N) {`|全局变量局部化、常量折叠与公共子表达式、死代码删除、循环不变式外提、标量传播与重复读取、小循环展开、控制流简化|控制流与活跃变量、寄存器分配与跨调用保护、访存与标量读写、算术与强度削弱|
|[L34](#L34)|`total = total + a[i] * (i + 1);`|内存转发与覆盖写删除、小循环展开、控制流简化、标量传播与重复读取、常量折叠与公共子表达式、死代码删除|控制流与活跃变量、寄存器分配与跨调用保护、访存与标量读写、算术与强度削弱|
|[L35](#L35)|`i = i + 1;`|内存转发与覆盖写删除、常量折叠与公共子表达式、小循环展开、控制流简化、死代码删除|无独立后端记录|
|[L36](#L36)|`}`|—|语句块边界，无独立指令。|
|[L37](#L37)|`{`|—|语句块边界，无独立指令。|
|[L38](#L38)|`int result = p % 7;`|死代码删除、控制流简化、标量传播与重复读取、常量折叠与公共子表达式|无独立后端记录|
|[L39](#L39)|`total = total + result;`|标量传播与重复读取、死代码删除、控制流简化、常量折叠与公共子表达式|控制流与活跃变量、寄存器分配与跨调用保护、算术与强度削弱|
|[L40](#L40)|`}`|—|语句块边界，无独立指令。|
|[L41](#L41)|`printf("%s %c p=%d q=%d result=%d total=%d\n",`|标量传播与重复读取、常量折叠与公共子表达式、内存转发与覆盖写删除、控制流简化|全局数据与字符串、控制流与活跃变量、寄存器分配与跨调用保护、输入输出、数组寻址、汇编整理|
|[L42](#L42)|`text, tag, p, q, result, total);`|标量传播与重复读取、常量折叠与公共子表达式、内存转发与覆盖写删除、控制流简化|控制流与活跃变量、寄存器分配与跨调用保护、访存与标量读写|
|[L43](#L43)|`return 0;`|控制流简化|控制流与活跃变量、返回值与跳转、函数尾声与寄存器恢复、汇编整理|
|[L44](#L44)|`}`|—|语句块边界，无独立指令。|

<a id="L1"></a>

## L1　`const int N = 3;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 全局变量局部化|`GlobalLocalization.run`|筛选仅由 main 直接读写的全局标量，入口建立槽并写入初值，使用点改指向槽。|[优200](compiler_trace.md#e200)|
|2|`main` · 死代码删除|`OptimizeManager.removeDead`|`N` 不再需要独立的局部存储，删除对应的栈槽申请。后续不再从 `N` 的局部槽取值，删除写槽指令。|[优215](compiler_trace.md#e215)|
|3|模块 · 全局数据与字符串|`BackEnd.emitGlobal → BackEnd.emitData`|把 `N` 放在数据段内偏移 0 字节处，使用标签 `g_0` 定位。初始值为 `3`，占 4 字节。|[后221](compiler_trace.md#e221)|

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `N = 3`。|10|
|`main`|`MemoryForwarding.run`|记录写入 `N = 3`，宽度 4 字节，相对基址偏移 0 字节。|10|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `N` 时，活跃集合 `{%v10, %v2}` 不含该槽 `%v140`，该次写入可删除。|1|

[返回行号速查](#index)

<a id="L2"></a>

## L2　`int base = 2;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|模块 · 全局数据与字符串|`BackEnd.emitGlobal → BackEnd.emitData`|把 `base` 放在数据段内偏移 4 字节处，使用标签 `g_1` 定位。初始值为 `2`，占 4 字节。|[后222](compiler_trace.md#e222)|

[返回行号速查](#index)

<a id="L3"></a>

## L3　（空行）

空行，无独立操作。

<a id="L4"></a>

## L4　`int calc(int a[], int n) {`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`calc` · 死代码删除|`OptimizeManager.removeDead`|`n` 不再需要独立的局部存储，删除对应的栈槽申请。后续不再从 `n` 的局部槽取值，删除写槽指令。|[优213](compiler_trace.md#e213)|
|2|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a (%v0)` 在本函数中被 2 条指令读取。与 18 个值冲突，包括 `total (%v6)`、`i (%v4)`、`n (%v1)` 等，完整列表见本条编号。分配到 `$a0`。|[后230](compiler_trace.md#e230)|
|3|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`n (%v1)` 在本函数中被 1 条指令读取。与 18 个值冲突，包括 `total (%v6)`、`i (%v4)`、`a (%v0)` 等，完整列表见本条编号。分配到 `$a1`。|[后230](compiler_trace.md#e230)|
|4|`calc` · 栈帧与形参接收|`MipsFrame 构造方法`|为传出参数留出 16 字节，返回地址预留在 `24($sp)`。帧长按 8 字节向上对齐，得到 32 字节。|[后231](compiler_trace.md#e231)|
|5|`calc` · 栈帧与形参接收|`BackEnd.emitFunction`|进入 `calc` 时，把 `$sp` 下移 32 字节建立栈帧。其中 16 字节留给传出参数。第 1 个形参 `a` 直接使用 `$a0`。第 2 个形参 `n` 直接使用 `$a1`。基本块按 {b_0, b_2, b_3, b_4, b_5, b_6, b_1} 重排。|[后231](compiler_trace.md#e231)|
|6|`calc` · 栈帧与形参接收|`BlockLayout.order`|基本块按 `{b_0, b_2, b_3, b_4, b_5, b_6, b_1}` 的顺序输出。相邻的目标块可直接顺序进入。|[后231](compiler_trace.md#e231)|
|7|`calc` · 函数尾声与寄存器恢复|`BackEnd.emitFunction`|各返回路径汇合到统一出口。本函数发出 0 条 `jal` 或 `jalr`，省去 `$ra` 的保存和恢复。最后把 `$sp` 加回 32 字节，用 `jr $ra` 返回。|[后263](compiler_trace.md#e263)|

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`calc`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `n = n`。|9|
|`calc`|`MemoryForwarding.run`|记录写入 `n = n`，宽度 4 字节，相对基址偏移 0 字节。|9|
|`calc`|`OptimizeManager.removeDead`|逆扫到写入 `n` 时，活跃集合 `{%v0, %v1}` 不含该槽 `%v2`，该次写入可删除。|1|

[返回行号速查](#index)

<a id="L5"></a>

## L5　`int i = 0, total = 0;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_0 #4` `StoreInstr`　读入 ∅，定义 `total (%v6)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`。|[后229](compiler_trace.md#e229)|
|2|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_0 #3` `AllocateInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `a (%v0)`、`n (%v1)`、`i (%v4)`。|[后229](compiler_trace.md#e229)|
|3|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_0 #2` `StoreInstr`　读入 ∅，定义 `i (%v4)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`。|[后229](compiler_trace.md#e229)|
|4|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_0 #1` `AllocateInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `a (%v0)`、`n (%v1)`。|[后229](compiler_trace.md#e229)|
|5|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`i (%v4)` 在本函数中被 4 条指令读取。与 13 个值冲突，包括 `total (%v6)`、`a (%v0)`、`n (%v1)` 等，完整列表见本条编号。分配到 `$t4`。|[后230](compiler_trace.md#e230)|
|6|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`total (%v6)` 在本函数中被 3 条指令读取。与 11 个值冲突，包括 `a (%v0)`、`n (%v1)`、`i (%v4)` 等，完整列表见本条编号。分配到 `$t5`。|[后230](compiler_trace.md#e230)|
|7|`calc` · 局部变量与栈槽|`BackEnd.emitInstruction`|`b_0 #1`　为 `i` 在 `16($sp)` 预留 4 字节的对象空间。实际读写使用 `$t4`。|[后232](compiler_trace.md#e232)|
|8|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_0 #2`　将 `0` 写入 `$t4`，更新 `i`，无需写栈。|[后233](compiler_trace.md#e233)|
|9|`calc` · 局部变量与栈槽|`BackEnd.emitInstruction`|`b_0 #3`　为 `total` 在 `20($sp)` 预留 4 字节的对象空间。实际读写使用 `$t5`。|[后234](compiler_trace.md#e234)|
|10|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_0 #4`　将 `0` 写入 `$t5`，更新 `total`，无需写栈。|[后235](compiler_trace.md#e235)|

**最终指令位置**　`M34 move`、`M35 move`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`calc`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `i = 0`。|11|
|`calc`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `total = 0`。|11|
|`calc`|`MemoryForwarding.run`|记录写入 `i = 0`，宽度 4 字节，相对基址偏移 0 字节。|11|
|`calc`|`MemoryForwarding.run`|记录写入 `total = 0`，宽度 4 字节，相对基址偏移 0 字节。|11|

[返回行号速查](#index)

<a id="L6"></a>

## L6　`while (i < n) {`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`calc` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|把 `(i < n) != 0` 化简为 `i < n`，直接替换后续使用。|[优201](compiler_trace.md#e201)|
|2|`calc` · 死代码删除|`OptimizeManager.removeDead`|删除不再使用的类型转换，原操作数为 `(i < n)`。|[优202](compiler_trace.md#e202)|
|3|`calc` · 循环不变式外提|`OptimizeManager.hoistInvariants`|原来在 `b_1` 读取 `n`，现在改在 `b_0` 执行。该计算改在进入循环之前完成。|[优210](compiler_trace.md#e210)|
|4|`calc` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|直接使用传入的形参 `n`，省去从参数槽重新读取的操作。|[优212](compiler_trace.md#e212)|
|5|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_0 #5` `JumpInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`。|[后229](compiler_trace.md#e229)|
|6|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_1 #3` `BranchInstr`　读入 `i < n (%v10)`，没有新定义。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`i < n (%v10)`。|[后229](compiler_trace.md#e229)|
|7|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_1 #2` `CompareInstr`　读入 `i (%v8)`、`n (%v1)`，定义 `i < n (%v10)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`i < n (%v10)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`i (%v8)`。|[后229](compiler_trace.md#e229)|
|8|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_1 #1` `LoadInstr`　读入 `i (%v4)`，定义 `i (%v8)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`i (%v8)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`。|[后229](compiler_trace.md#e229)|
|9|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_6 #4` `JumpInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`。|[后229](compiler_trace.md#e229)|
|10|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`i < n (%v10)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)` 冲突。分配表中为它预选了 `$t6`，但后端会把比较并入分支，不为比较结果单独写入寄存器。|[后230](compiler_trace.md#e230)|
|11|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`i (%v8)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`total (%v6)` 冲突。分配到 `$t4`。|[后230](compiler_trace.md#e230)|
|12|`calc` · 分支跳转与块布局|`BackEnd.emitInstruction`|`b_0 #5`　从本块转到 `b_1`，生成无条件跳转。|[后236](compiler_trace.md#e236)|
|13|`calc` · 分支跳转与块布局|`BackEnd.emitInstruction`|`b_6 #4`　从本块转到 `b_1`。目标紧接当前块，省去跳转指令。|[后259](compiler_trace.md#e259)|
|14|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_1 #1`　直接使用 `$t4` 中 `i` 的值，省去寄存器复制和栈访存。|[后260](compiler_trace.md#e260)|
|15|`calc` · 访存与标量读写|`BackEnd.saveResult`|结果 `i` 留在 `$t4` 中，无须搬运。|[后260](compiler_trace.md#e260)|
|16|`calc` · 比较与分支融合|`BackEnd.emitInstruction`|`b_1 #2`　判断 `i < n` 时，把比较合并到紧随其后的分支，不单独保存布尔值。|[后261](compiler_trace.md#e261)|
|17|`calc` · 分支跳转与块布局|`BackEnd.emitInstruction → BackEnd.emitBranch`|`b_1 #3`　判断 `i < n`，成立进入 `b_2`，否则进入 `b_3`。比较与分支共同生成，直接使用比较的操作数。|[后262](compiler_trace.md#e262)|
|18|`calc` · 分支跳转与块布局|`BackEnd.emitRelationalBranch`|用 `slt` 比较 $t4 < $a1，结果暂存于 `$t2`。|[后262](compiler_trace.md#e262)|
|19|`calc` · 分支跳转与块布局|`BackEnd.emitFusedBranch`|反转跳转条件，使用 beq 到临时标签 __sysy_branch_1。|[后262](compiler_trace.md#e262)|
|20|`calc` · 条件分支反转|`BranchSimplify.run`|反转条件，直接转向原 j 的目标，移除多余直跳、它的延迟槽和临时标签。把 `beq $t2, $zero, __sysy_branch_1 / nop / j b_2 / nop / __sysy_branch_1:` 改写成 `bne $t2, $zero, b_2 / nop`。|[后323](compiler_trace.md#e323)|
|21|模块 · 汇编整理|`BackEnd.lowerModule`|清理延迟槽，删去本行跳转后面的 3 条 `nop`。|[后326](compiler_trace.md#e326)|

**最终指令位置**　`M36 j`、`M58 slt`、`M59 bne`、`M60 j`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`calc`|`OptimizeManager.propagateMemory`|检查 `i`，当前没有可直接替代该读取的值。|11|
|`calc`|`OptimizeManager.propagateMemory`|检查 `n`，当前没有可直接替代该读取的值。|8|
|`calc`|`OptimizeManager.fold`|尝试化简 `i < n`，本次保留原计算。|11|
|`calc`|`OptimizeManager.expressionKey`|为 `i < n` 生成表达式键 `SLT/i1/i32 %v8,i32 %v9`，用于查找支配当前块的相同计算。|8|
|`calc`|`OptimizeManager.expressionKey`|为 `(i < n)` 生成表达式键 `EXTEND/i32/i1 %v10`，用于查找支配当前块的相同计算。|1|
|`calc`|`OptimizeManager.fold`|尝试化简 `(i < n) != 0`，得到 `i < n`。|1|
|`calc`|`OptimizeManager.expressionKey`|为 `i < n` 生成表达式键 `SLT/i1/i32 %v8,i32 %v1`，用于查找支配当前块的相同计算。|3|

[返回行号速查](#index)

<a id="L7"></a>

## L7　`if (a[i] > 0) total = total + a[i];`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`calc` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|把 `(a[i] > 0) != 0` 化简为 `a[i] > 0`，直接替换后续使用。|[优201](compiler_trace.md#e201)|
|2|`calc` · 死代码删除|`OptimizeManager.removeDead`|删除不再使用的类型转换，原操作数为 `(a[i] > 0)`。|[优202](compiler_trace.md#e202)|
|3|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_2 #5` `BranchInstr`　读入 `a[i] > 0 (%v17)`，没有新定义。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`a[i] > 0 (%v17)`。|[后229](compiler_trace.md#e229)|
|4|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_2 #4` `CompareInstr`　读入 `a[i] (%v16)`，定义 `a[i] > 0 (%v17)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`a[i] > 0 (%v17)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`a[i] (%v16)`。|[后229](compiler_trace.md#e229)|
|5|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_2 #3` `LoadInstr`　读入 `&a[i] (%v15)`，定义 `a[i] (%v16)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`a[i] (%v16)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`&a[i] (%v15)`。|[后229](compiler_trace.md#e229)|
|6|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_2 #2` `GepInstr`　读入 `a (%v0)`、`i (%v14)`，定义 `&a[i] (%v15)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`&a[i] (%v15)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`i (%v14)`。|[后229](compiler_trace.md#e229)|
|7|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_2 #1` `LoadInstr`　读入 `i (%v4)`，定义 `i (%v14)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`、`i (%v14)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`。|[后229](compiler_trace.md#e229)|
|8|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_4 #7` `JumpInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `a (%v0)`、`n (%v1)`、`total (%v6)`、`i (%v4)`。|[后229](compiler_trace.md#e229)|
|9|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_4 #6` `StoreInstr`　读入 `total (%v25)`，定义 `total (%v6)`。从指令后的 `a (%v0)`、`n (%v1)`、`total (%v6)`、`i (%v4)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v25)`。|[后229](compiler_trace.md#e229)|
|10|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_4 #5` `AluInstr`　读入 `total (%v21)`、`a[i] (%v24)`，定义 `total (%v25)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v25)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v21)`、`a[i] (%v24)`。|[后229](compiler_trace.md#e229)|
|11|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_4 #4` `LoadInstr`　读入 `&a[i] (%v23)`，定义 `a[i] (%v24)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v21)`、`a[i] (%v24)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v21)`、`&a[i] (%v23)`。|[后229](compiler_trace.md#e229)|
|12|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_4 #3` `GepInstr`　读入 `a (%v0)`、`i (%v22)`，定义 `&a[i] (%v23)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v21)`、`&a[i] (%v23)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v21)`、`i (%v22)`。|[后229](compiler_trace.md#e229)|
|13|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_4 #2` `LoadInstr`　读入 `i (%v4)`，定义 `i (%v22)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v21)`、`i (%v22)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v21)`。|[后229](compiler_trace.md#e229)|
|14|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_4 #1` `LoadInstr`　读入 `total (%v6)`，定义 `total (%v21)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v21)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`。|[后229](compiler_trace.md#e229)|
|15|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_5 #4` `JumpInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `a (%v0)`、`n (%v1)`、`total (%v6)`、`i (%v4)`。|[后229](compiler_trace.md#e229)|
|16|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`i (%v14)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`total (%v6)` 冲突。分配到 `$t4`。|[后230](compiler_trace.md#e230)|
|17|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`&a[i] (%v15)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)` 冲突。分配到 `$t6`。|[后230](compiler_trace.md#e230)|
|18|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[i] (%v16)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)` 冲突。分配到 `$t6`。|[后230](compiler_trace.md#e230)|
|19|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[i] > 0 (%v17)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)` 冲突。分配表中为它预选了 `$t6`，但后端会把比较并入分支，不为比较结果单独写入寄存器。|[后230](compiler_trace.md#e230)|
|20|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`total (%v21)` 在本函数中被 1 条指令读取。与 6 个值冲突，包括 `a[i] (%v24)`、`&a[i] (%v23)`、`i (%v22)` 等，完整列表见本条编号。分配到 `$t5`。|[后230](compiler_trace.md#e230)|
|21|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`i (%v22)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`total (%v21)` 冲突。分配到 `$t4`。|[后230](compiler_trace.md#e230)|
|22|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`&a[i] (%v23)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v21)` 冲突。分配到 `$t6`。|[后230](compiler_trace.md#e230)|
|23|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[i] (%v24)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v21)` 冲突。分配到 `$t6`。|[后230](compiler_trace.md#e230)|
|24|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`total (%v25)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`i (%v4)` 冲突。分配到 `$t5`。|[后230](compiler_trace.md#e230)|
|25|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_2 #1`　直接使用 `$t4` 中 `i` 的值，省去寄存器复制和栈访存。|[后237](compiler_trace.md#e237)|
|26|`calc` · 访存与标量读写|`BackEnd.saveResult`|结果 `i` 留在 `$t4` 中，无须搬运。|[后237](compiler_trace.md#e237)|
|27|`calc` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_2 #2`　求 `a[i]` 的地址时，每个元素占 4 字节。把 `$t4` 中的下标 `i` 左移 2 位，相当于乘 4。把字节偏移加到 `a` 的基址 `$a0` 上，所得元素地址放入 `$t6`。|[后238](compiler_trace.md#e238)|
|28|`calc` · 数组寻址|`BackEnd.saveResult`|元素地址 留在 `$t6` 中，无须搬运。|[后238](compiler_trace.md#e238)|
|29|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_2 #3`　用 `lw $t6, 0($t6)` 读取 `a[i]`，结果保存在 `$t6`。|[后239](compiler_trace.md#e239)|
|30|`calc` · 访存与标量读写|`BackEnd.saveResult`|结果 `a[i]` 留在 `$t6` 中，无须搬运。|[后239](compiler_trace.md#e239)|
|31|`calc` · 比较与分支融合|`BackEnd.emitInstruction`|`b_2 #4`　判断 `a[i] > 0` 时，把比较合并到紧随其后的分支，不单独保存布尔值。|[后240](compiler_trace.md#e240)|
|32|`calc` · 分支跳转与块布局|`BackEnd.emitInstruction → BackEnd.emitBranch`|`b_2 #5`　判断 `a[i] > 0`，成立进入 `b_4`，否则进入 `b_5`。比较与分支共同生成，直接使用比较的操作数。|[后241](compiler_trace.md#e241)|
|33|`calc` · 分支跳转与块布局|`BackEnd.emitFusedBranch`|反转跳转条件，使用 blez 到临时标签 __sysy_branch_0。|[后241](compiler_trace.md#e241)|
|34|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_4 #1`　直接使用 `$t5` 中 `total` 的值，省去寄存器复制和栈访存。|[后245](compiler_trace.md#e245)|
|35|`calc` · 访存与标量读写|`BackEnd.saveResult`|结果 `total` 留在 `$t5` 中，无须搬运。|[后245](compiler_trace.md#e245)|
|36|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_4 #2`　直接使用 `$t4` 中 `i` 的值，省去寄存器复制和栈访存。|[后246](compiler_trace.md#e246)|
|37|`calc` · 访存与标量读写|`BackEnd.saveResult`|结果 `i` 留在 `$t4` 中，无须搬运。|[后246](compiler_trace.md#e246)|
|38|`calc` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_4 #3`　求 `a[i]` 的地址时，每个元素占 4 字节。把 `$t4` 中的下标 `i` 左移 2 位，相当于乘 4。把字节偏移加到 `a` 的基址 `$a0` 上，所得元素地址放入 `$t6`。|[后247](compiler_trace.md#e247)|
|39|`calc` · 数组寻址|`BackEnd.saveResult`|元素地址 留在 `$t6` 中，无须搬运。|[后247](compiler_trace.md#e247)|
|40|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_4 #4`　用 `lw $t6, 0($t6)` 读取 `a[i]`，结果保存在 `$t6`。|[后248](compiler_trace.md#e248)|
|41|`calc` · 访存与标量读写|`BackEnd.saveResult`|结果 `a[i]` 留在 `$t6` 中，无须搬运。|[后248](compiler_trace.md#e248)|
|42|`calc` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_4 #5`　计算 `total + a[i]` 时，用 addu 将两个操作数相加，结果放入 `$t5`。|[后249](compiler_trace.md#e249)|
|43|`calc` · 算术与强度削弱|`BackEnd.saveResult`|结果 `total` 留在 `$t5` 中，无须搬运。|[后249](compiler_trace.md#e249)|
|44|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_4 #6`　`total` 的新值 已在 `$t5` 中，省去寄存器复制和栈访存。|[后250](compiler_trace.md#e250)|
|45|`calc` · 分支跳转与块布局|`BackEnd.emitInstruction`|`b_4 #7`　从本块转到 `b_6`，生成无条件跳转。|[后251](compiler_trace.md#e251)|
|46|`calc` · 分支跳转与块布局|`BackEnd.emitInstruction`|`b_5 #4`　从本块转到 `b_6`。目标紧接当前块，省去跳转指令。|[后255](compiler_trace.md#e255)|
|47|`calc` · 条件分支反转|`BranchSimplify.run`|反转条件，直接转向原 j 的目标，移除多余直跳、它的延迟槽和临时标签。把 `blez $t6, __sysy_branch_0 / nop / j b_4 / nop / __sysy_branch_0:` 改写成 `bgtz $t6, b_4 / nop`。|[后322](compiler_trace.md#e322)|
|48|模块 · 汇编整理|`BackEnd.lowerModule`|清理延迟槽，删去本行跳转后面的 3 条 `nop`。|[后326](compiler_trace.md#e326)|

**最终指令位置**　`M38 sll`、`M39 addu`、`M40 lw`、`M41 bgtz`、`M42 j`、`M48 sll`、`M49 addu`、`M50 lw`、`M51 addu`、`M52 j`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`calc`|`OptimizeManager.propagateMemory`|检查 `i`，当前没有可直接替代该读取的值。|22|
|`calc`|`OptimizeManager.propagateMemory`|检查 `a[i]`，当前没有可直接替代该读取的值。|22|
|`calc`|`OptimizeManager.propagateMemory`|检查 `total`，当前没有可直接替代该读取的值。|11|
|`calc`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `total = total + a[i]`。|11|
|`calc`|`OptimizeManager.expressionKey`|为 `a[i]` 生成表达式键 `GEP/i32*/i32* %v0,i32 %v14`，用于查找支配当前块的相同计算。|11|
|`calc`|`OptimizeManager.fold`|尝试化简 `a[i] > 0`，本次保留原计算。|11|
|`calc`|`OptimizeManager.expressionKey`|为 `a[i] > 0` 生成表达式键 `SGT/i1/i32 %v16,i32 0`，用于查找支配当前块的相同计算。|11|
|`calc`|`OptimizeManager.expressionKey`|为 `(a[i] > 0)` 生成表达式键 `EXTEND/i32/i1 %v17`，用于查找支配当前块的相同计算。|1|
|`calc`|`OptimizeManager.fold`|尝试化简 `(a[i] > 0) != 0`，得到 `a[i] > 0`。|1|
|`calc`|`OptimizeManager.expressionKey`|为 `a[i]` 生成表达式键 `GEP/i32*/i32* %v0,i32 %v22`，用于查找支配当前块的相同计算。|11|
|`calc`|`OptimizeManager.fold`|尝试化简 `total + a[i]`，本次保留原计算。|11|
|`calc`|`OptimizeManager.expressionKey`|为 `total + a[i]` 生成表达式键 `add/i32/i32 %v21,i32 %v24`，用于查找支配当前块的相同计算。|11|
|`calc`|`MemoryForwarding.run`|记录写入 `total = total + a[i]`，宽度 4 字节，相对基址偏移 0 字节。|11|

[返回行号速查](#index)

<a id="L8"></a>

## L8　`else total = total - 1;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_5 #3` `StoreInstr`　读入 `total (%v28)`，定义 `total (%v6)`。从指令后的 `a (%v0)`、`n (%v1)`、`total (%v6)`、`i (%v4)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v28)`。|[后229](compiler_trace.md#e229)|
|2|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_5 #2` `AluInstr`　读入 `total (%v27)`，定义 `total (%v28)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v28)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v27)`。|[后229](compiler_trace.md#e229)|
|3|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_5 #1` `LoadInstr`　读入 `total (%v6)`，定义 `total (%v27)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v27)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)`。|[后229](compiler_trace.md#e229)|
|4|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`total (%v27)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`i (%v4)` 冲突。分配到 `$t5`。|[后230](compiler_trace.md#e230)|
|5|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`total (%v28)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`i (%v4)` 冲突。分配到 `$t5`。|[后230](compiler_trace.md#e230)|
|6|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_5 #1`　直接使用 `$t5` 中 `total` 的值，省去寄存器复制和栈访存。|[后252](compiler_trace.md#e252)|
|7|`calc` · 访存与标量读写|`BackEnd.saveResult`|结果 `total` 留在 `$t5` 中，无须搬运。|[后252](compiler_trace.md#e252)|
|8|`calc` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_5 #2`　计算 `total - 1` 时，用 addiu 将常数直接加到寄存器的值上，结果放入 `$t5`。|[后253](compiler_trace.md#e253)|
|9|`calc` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|将加减转为带符号立即数加法，立即数 -1。|[后253](compiler_trace.md#e253)|
|10|`calc` · 算术与强度削弱|`BackEnd.saveResult`|结果 `total` 留在 `$t5` 中，无须搬运。|[后253](compiler_trace.md#e253)|
|11|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_5 #3`　`total` 的新值 已在 `$t5` 中，省去寄存器复制和栈访存。|[后254](compiler_trace.md#e254)|

**最终指令位置**　`M54 addiu`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`calc`|`OptimizeManager.propagateMemory`|检查 `total`，当前没有可直接替代该读取的值。|11|
|`calc`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `total = total - 1`。|11|
|`calc`|`OptimizeManager.fold`|尝试化简 `total - 1`，本次保留原计算。|11|
|`calc`|`OptimizeManager.expressionKey`|为 `total - 1` 生成表达式键 `sub/i32/i32 %v27,i32 1`，用于查找支配当前块的相同计算。|11|
|`calc`|`MemoryForwarding.run`|记录写入 `total = total - 1`，宽度 4 字节，相对基址偏移 0 字节。|11|

[返回行号速查](#index)

<a id="L9"></a>

## L9　`i = i + 1;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_6 #3` `StoreInstr`　读入 `i (%v31)`，定义 `i (%v4)`。从指令后的 `a (%v0)`、`n (%v1)`、`i (%v4)`、`total (%v6)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`total (%v6)`、`i (%v31)`。|[后229](compiler_trace.md#e229)|
|2|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_6 #2` `AluInstr`　读入 `i (%v30)`，定义 `i (%v31)`。从指令后的 `a (%v0)`、`n (%v1)`、`total (%v6)`、`i (%v31)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`total (%v6)`、`i (%v30)`。|[后229](compiler_trace.md#e229)|
|3|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_6 #1` `LoadInstr`　读入 `i (%v4)`，定义 `i (%v30)`。从指令后的 `a (%v0)`、`n (%v1)`、`total (%v6)`、`i (%v30)` 逆推，指令前活跃 `a (%v0)`、`n (%v1)`、`total (%v6)`、`i (%v4)`。|[后229](compiler_trace.md#e229)|
|4|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`i (%v30)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`total (%v6)` 冲突。分配到 `$t4`。|[后230](compiler_trace.md#e230)|
|5|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`i (%v31)` 在本函数中被 1 条指令读取。与 `a (%v0)`、`n (%v1)`、`total (%v6)` 冲突。分配到 `$t4`。|[后230](compiler_trace.md#e230)|
|6|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_6 #1`　直接使用 `$t4` 中 `i` 的值，省去寄存器复制和栈访存。|[后256](compiler_trace.md#e256)|
|7|`calc` · 访存与标量读写|`BackEnd.saveResult`|结果 `i` 留在 `$t4` 中，无须搬运。|[后256](compiler_trace.md#e256)|
|8|`calc` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_6 #2`　计算 `i + 1` 时，用 addiu 将常数直接加到寄存器的值上，结果放入 `$t4`。|[后257](compiler_trace.md#e257)|
|9|`calc` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|将加减转为带符号立即数加法，立即数 1。|[后257](compiler_trace.md#e257)|
|10|`calc` · 算术与强度削弱|`BackEnd.saveResult`|结果 `i` 留在 `$t4` 中，无须搬运。|[后257](compiler_trace.md#e257)|
|11|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_6 #3`　`i` 的新值 已在 `$t4` 中，省去寄存器复制和栈访存。|[后258](compiler_trace.md#e258)|

**最终指令位置**　`M56 addiu`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`calc`|`OptimizeManager.propagateMemory`|检查 `i`，当前没有可直接替代该读取的值。|11|
|`calc`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `i = i + 1`。|11|
|`calc`|`OptimizeManager.fold`|尝试化简 `i + 1`，本次保留原计算。|11|
|`calc`|`OptimizeManager.expressionKey`|为 `i + 1` 生成表达式键 `add/i32/i32 %v30,i32 1`，用于查找支配当前块的相同计算。|11|
|`calc`|`MemoryForwarding.run`|记录写入 `i = i + 1`，宽度 4 字节，相对基址偏移 0 字节。|11|

[返回行号速查](#index)

<a id="L10"></a>

## L10　`}`

语句块边界，无独立指令。

<a id="L11"></a>

## L11　`return total + base;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`calc` · 只读全局量常量传播|`GlobalConstants.run`|读取 `base` 时，从全局初始化数据确定其值为 `2`，后续直接用这个值，删去这次读取。|[优209](compiler_trace.md#e209)|
|2|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_3 #3` `ReturnInstr`　读入 `total + 2 (%v35)`，没有新定义。从指令后的 ∅ 逆推，指令前活跃 `total + 2 (%v35)`。|[后229](compiler_trace.md#e229)|
|3|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_3 #2` `AluInstr`　读入 `total (%v33)`，定义 `total + 2 (%v35)`。从指令后的 `total + 2 (%v35)` 逆推，指令前活跃 `total (%v33)`。|[后229](compiler_trace.md#e229)|
|4|`calc` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_3 #1` `LoadInstr`　读入 `total (%v6)`，定义 `total (%v33)`。从指令后的 `total (%v33)` 逆推，指令前活跃 `total (%v6)`。|[后229](compiler_trace.md#e229)|
|5|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`total (%v33)` 在本函数中被 1 条指令读取。冲突图中没有与它相连的值。分配到 `$t5`。|[后230](compiler_trace.md#e230)|
|6|`calc` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`total + 2 (%v35)` 在本函数中被 1 条指令读取。冲突图中没有与它相连的值。分配到 `$t4`。|[后230](compiler_trace.md#e230)|
|7|`calc` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_3 #1`　直接使用 `$t5` 中 `total` 的值，省去寄存器复制和栈访存。|[后242](compiler_trace.md#e242)|
|8|`calc` · 访存与标量读写|`BackEnd.saveResult`|结果 `total` 留在 `$t5` 中，无须搬运。|[后242](compiler_trace.md#e242)|
|9|`calc` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_3 #2`　计算 `total + 2` 时，用 addiu 将常数直接加到寄存器的值上，结果放入 `$t4`。|[后243](compiler_trace.md#e243)|
|10|`calc` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|将加减转为带符号立即数加法，立即数 2。|[后243](compiler_trace.md#e243)|
|11|`calc` · 算术与强度削弱|`BackEnd.saveResult`|结果 `total + 2` 留在 `$t4` 中，无须搬运。|[后243](compiler_trace.md#e243)|
|12|`calc` · 返回值与跳转|`BackEnd.emitInstruction`|`b_3 #3`　把返回值 `total + 2` 从 `$t4` 送入 `$v0`。跳到统一出口。|[后244](compiler_trace.md#e244)|
|13|`calc` · 返回值与跳转|`BackEnd.loadValue`|取 `total + 2`，从 `$t4` 装入 `$v0`。|[后244](compiler_trace.md#e244)|
|14|`calc` · 函数尾声与寄存器恢复|`BackEnd.emitFunction`|各返回路径汇合到统一出口。本函数发出 0 条 `jal` 或 `jalr`，省去 `$ra` 的保存和恢复。最后把 `$sp` 加回 32 字节，用 `jr $ra` 返回。|[后263](compiler_trace.md#e263)|
|15|模块 · 汇编整理|`BackEnd.lowerModule`|清理延迟槽，删去本行跳转后面的 1 条 `nop`。|[后326](compiler_trace.md#e326)|

**最终指令位置**　`M44 addiu`、`M45 move`、`M46 j`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`calc`|`OptimizeManager.propagateMemory`|检查 `total`，当前没有可直接替代该读取的值。|11|
|`calc`|`OptimizeManager.propagateMemory`|检查 `base`，当前没有可直接替代该读取的值。|3|
|`calc`|`OptimizeManager.fold`|尝试化简 `total + base`，本次保留原计算。|3|
|`calc`|`OptimizeManager.expressionKey`|为 `total + base` 生成表达式键 `add/i32/i32 %v33,i32 %v34`，用于查找支配当前块的相同计算。|3|
|`calc`|`OptimizeManager.fold`|尝试化简 `total + 2`，本次保留原计算。|8|
|`calc`|`OptimizeManager.expressionKey`|为 `total + 2` 生成表达式键 `add/i32/i32 %v33,i32 2`，用于查找支配当前块的相同计算。|8|

[返回行号速查](#index)

<a id="L12"></a>

## L12　`}`

语句块边界，无独立指令。

<a id="L13"></a>

## L13　（空行）

空行，无独立操作。

<a id="L14"></a>

## L14　`int main() {`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 栈帧与形参接收|`MipsFrame 构造方法`|为传出参数留出 16 字节，返回地址预留在 `44($sp)`。帧长按 8 字节向上对齐，得到 48 字节。|[后266](compiler_trace.md#e266)|
|2|`main` · 栈帧与形参接收|`BackEnd.emitFunction`|进入 `main` 时，把 `$sp` 下移 48 字节建立栈帧。其中 16 字节留给传出参数。此函数没有形参。|[后266](compiler_trace.md#e266)|
|3|`main` · 栈帧与形参接收|`BlockLayout.order`|基本块按 `{b_7, b_10, b_11, b_12}` 的顺序输出。相邻的目标块可直接顺序进入。|[后266](compiler_trace.md#e266)|
|4|`main` · 函数尾声与寄存器恢复|`BackEnd.emitFunction`|各返回路径汇合到统一出口。从栈帧恢复入口时保存的寄存器旧值（`36($sp)` → `$s0`、`40($sp)` → `$s1`）。本函数发出 3 条 `jal` 或 `jalr`，用 `44($sp)` 保存和恢复 `$ra`。最后把 `$sp` 加回 48 字节，用 `jr $ra` 返回。|[后319](compiler_trace.md#e319)|

[返回行号速查](#index)

<a id="L15"></a>

## L15　`const char tag = 'A';`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 死代码删除|`OptimizeManager.removeDead`|`tag` 不再需要独立的局部存储，删除对应的栈槽申请。后续不再从 `tag` 的局部槽取值，删除写槽指令。|[优220](compiler_trace.md#e220)|

优化后，后端没有单独翻译这一行。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `tag = 65`。|12|
|`main`|`MemoryForwarding.run`|记录写入 `tag = 65`，宽度 1 字节，相对基址偏移 0 字节。|12|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `tag` 时，活跃集合 `{%v10, %v2}` 不含该槽 `%v0`，该次写入可删除。|1|

[返回行号速查](#index)

<a id="L16"></a>

## L16　`int a[N] = {1, -2, 3};`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|把 `0 - 2` 化简为 `-2`，直接替换后续使用。常量折叠得到 `a[1] = -2`。|[优204](compiler_trace.md#e204)|
|2|`main` · 内存转发与覆盖写删除|`MemoryForwarding.run`|对 `a[0]` 的这次写入被同一块内后面的写入覆盖，删去旧写入。|[优205](compiler_trace.md#e205)|
|3|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #4` `GepInstr`　读入 `a (%v2)`，定义 `&a[2] (%v8)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`。|[后264](compiler_trace.md#e264)|
|4|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #3` `GepInstr`　读入 `a (%v2)`，定义 `&a[1] (%v5)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)` 逆推，指令前活跃 `&a[0] (%v3)`。|[后264](compiler_trace.md#e264)|
|5|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #2` `GepInstr`　读入 `a (%v2)`，定义 `&a[0] (%v3)`。从指令后的 `&a[0] (%v3)` 逆推，指令前活跃 ∅。|[后264](compiler_trace.md#e264)|
|6|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #1` `AllocateInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 ∅。|[后264](compiler_trace.md#e264)|
|7|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&a[0] (%v3)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|8|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&a[1] (%v5)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|9|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&a[2] (%v8)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|10|`main` · 局部变量与栈槽|`BackEnd.emitInstruction`|`b_7 #1`　为 `a` 在 `16($sp)` 预留 12 字节的对象空间。|[后267](compiler_trace.md#e267)|
|11|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_7 #2`　求 `a[0]` 的地址时，每个元素占 4 字节。下标 `0` 对应 0 字节的偏移，编译时与基址合并为 `$sp + 16`。|[后268](compiler_trace.md#e268)|
|12|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_7 #3`　求 `a[1]` 的地址时，每个元素占 4 字节。下标 `1` 对应 4 字节的偏移，编译时与基址合并为 `$sp + 20`。|[后269](compiler_trace.md#e269)|
|13|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_7 #4`　求 `a[2]` 的地址时，每个元素占 4 字节。下标 `2` 对应 8 字节的偏移，编译时与基址合并为 `$sp + 24`。|[后270](compiler_trace.md#e270)|

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.expressionKey`|为 `a[0]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 0`，用于查找支配当前块的相同计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `a[1]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 1`，用于查找支配当前块的相同计算。|13|
|`main`|`OptimizeManager.fold`|尝试化简 `0 - 2`，得到 `-2`。|1|
|`main`|`OptimizeManager.expressionKey`|为 `a[2]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 2`，用于查找支配当前块的相同计算。|13|
|`main`|`MemoryForwarding.run`|记录写入 `a[0] = 1`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `a[1] = -2`，宽度 4 字节，相对基址偏移 4 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `a[2] = 3`，宽度 4 字节，相对基址偏移 8 字节。|1|

[返回行号速查](#index)

<a id="L17"></a>

## L17　`char text[3] = "OK";`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #11` `StoreInstr`　读入 `&text[2] (%v15)`，没有新定义。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`&text[2] (%v15)`。|[后264](compiler_trace.md#e264)|
|2|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #10` `GepInstr`　读入 `text (%v10)`，定义 `&text[2] (%v15)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`&text[2] (%v15)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|3|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #9` `StoreInstr`　读入 `&text[1] (%v13)`，没有新定义。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`&text[1] (%v13)`。|[后264](compiler_trace.md#e264)|
|4|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #8` `GepInstr`　读入 `text (%v10)`，定义 `&text[1] (%v13)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`&text[1] (%v13)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|5|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #7` `StoreInstr`　读入 `&text[0] (%v11)`，没有新定义。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|6|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #6` `GepInstr`　读入 `text (%v10)`，定义 `&text[0] (%v11)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`。|[后264](compiler_trace.md#e264)|
|7|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #5` `AllocateInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`。|[后264](compiler_trace.md#e264)|
|8|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&text[0] (%v11)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|9|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&text[1] (%v13)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|10|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&text[2] (%v15)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|11|`main` · 局部变量与栈槽|`BackEnd.emitInstruction`|`b_7 #5`　为 `text` 在 `28($sp)` 预留 3 字节的对象空间。|[后271](compiler_trace.md#e271)|
|12|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_7 #6`　求 `text[0]` 的地址时，每个元素占 1 字节。下标 `0` 对应 0 字节的偏移，编译时与基址合并为 `$sp + 28`。|[后272](compiler_trace.md#e272)|
|13|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_7 #7`　用 `sb $t0, 28($sp)` 把 `79` 写到 `text[0]`。|[后273](compiler_trace.md#e273)|
|14|`main` · 访存与标量读写|`BackEnd.loadValue`|将立即数 `79` 装入 `$t0`。|[后273](compiler_trace.md#e273)|
|15|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_7 #8`　求 `text[1]` 的地址时，每个元素占 1 字节。下标 `1` 对应 1 字节的偏移，编译时与基址合并为 `$sp + 29`。|[后274](compiler_trace.md#e274)|
|16|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_7 #9`　用 `sb $t0, 29($sp)` 把 `75` 写到 `text[1]`。|[后275](compiler_trace.md#e275)|
|17|`main` · 访存与标量读写|`BackEnd.loadValue`|将立即数 `75` 装入 `$t0`。|[后275](compiler_trace.md#e275)|
|18|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_7 #10`　求 `text[2]` 的地址时，每个元素占 1 字节。下标 `2` 对应 2 字节的偏移，编译时与基址合并为 `$sp + 30`。|[后276](compiler_trace.md#e276)|
|19|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_7 #11`　用 `sb $zero, 30($sp)` 把 `0` 写到 `text[2]`。|[后277](compiler_trace.md#e277)|

**最终指令位置**　`M70 li`、`M71 sb`、`M72 li`、`M73 sb`、`M74 sb`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.expressionKey`|为 `text[0]` 生成表达式键 `GEP/i8*/[3 x i8]* %v10,i32 0`，用于查找支配当前块的相同计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `text[1]` 生成表达式键 `GEP/i8*/[3 x i8]* %v10,i32 1`，用于查找支配当前块的相同计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `text[2]` 生成表达式键 `GEP/i8*/[3 x i8]* %v10,i32 2`，用于查找支配当前块的相同计算。|13|
|`main`|`MemoryForwarding.run`|记录写入 `text[0] = 79`，宽度 1 字节，相对基址偏移 0 字节。|13|
|`main`|`MemoryForwarding.run`|记录写入 `text[1] = 75`，宽度 1 字节，相对基址偏移 1 字节。|13|
|`main`|`MemoryForwarding.run`|记录写入 `text[2] = 0`，宽度 1 字节，相对基址偏移 2 字节。|13|

[返回行号速查](#index)

<a id="L18"></a>

## L18　`int x = 8, y = 3;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 死代码删除|`OptimizeManager.removeDead`|`x` 不再需要独立的局部存储，删除对应的栈槽申请。后续不再从 `x` 的局部槽取值，删除写槽指令。`y` 不再需要独立的局部存储，删除对应的栈槽申请。后续不再从 `y` 的局部槽取值，删除写槽指令。|[优206](compiler_trace.md#e206)|

优化后，后端没有单独翻译这一行。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `x = 8`。|1|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `y = 3`。|1|
|`main`|`MemoryForwarding.run`|记录写入 `x = 8`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `y = 3`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `y` 时，活跃集合 `{%v0, %v11, %v140, %v2, %v3, %v5, %v8}` 不含该槽 `%v19`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `x` 时，活跃集合 `{%v0, %v11, %v140, %v2, %v3, %v5, %v8}` 不含该槽 `%v17`，该次写入可删除。|1|

[返回行号速查](#index)

<a id="L19"></a>

## L19　`int p = (x + y) * 2 - x / y;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `x` 时，已知该位置的值为 `8`，后续直接用这个值，删去这次读取。读取 `y` 时，已知该位置的值为 `3`，后续直接用这个值，删去这次读取。|[优203](compiler_trace.md#e203)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|把 `8 + 3` 化简为 `11`，直接替换后续使用。把 `11 * 2` 化简为 `22`，直接替换后续使用。把 `8 / 3` 化简为 `2`，直接替换后续使用。把 `22 - 2` 化简为 `20`，直接替换后续使用。常量折叠得到 `p = 20`。|[优204](compiler_trace.md#e204)|
|3|`main` · 死代码删除|`OptimizeManager.removeDead`|`p` 不再需要独立的局部存储，删除对应的栈槽申请。后续不再从 `p` 的局部槽取值，删除写槽指令。|[优220](compiler_trace.md#e220)|

优化后，后端没有单独翻译这一行。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `p = ((x + y) * 2) - (x / y)`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `8 + 3`，得到 `11`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `11 * 2`，得到 `22`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `8 / 3`，得到 `2`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `22 - 2`，得到 `20`。|1|
|`main`|`MemoryForwarding.run`|记录写入 `p = 20`，宽度 4 字节，相对基址偏移 0 字节。|12|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `p = 20`。|11|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `p` 时，活跃集合 `{%v11, %v3, %v5, %v8}` 不含该槽 `%v21`，该次写入可删除。|1|

[返回行号速查](#index)

<a id="L20"></a>

## L20　`int q = x % y + y * 3;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `x` 时，已知该位置的值为 `8`，后续直接用这个值，删去这次读取。读取 `y` 时，已知该位置的值为 `3`，后续直接用这个值，删去这次读取。|[优203](compiler_trace.md#e203)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|把 `8 % 3` 化简为 `2`，直接替换后续使用。把 `3 * 3` 化简为 `9`，直接替换后续使用。把 `2 + 9` 化简为 `11`，直接替换后续使用。常量折叠得到 `q = 11`。|[优204](compiler_trace.md#e204)|
|3|`main` · 死代码删除|`OptimizeManager.removeDead`|`q` 不再需要独立的局部存储，删除对应的栈槽申请。后续不再从 `q` 的局部槽取值，删除写槽指令。|[优220](compiler_trace.md#e220)|

优化后，后端没有单独翻译这一行。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `q = (x % y) + (y * 3)`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `8 % 3`，得到 `2`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `3 * 3`，得到 `9`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `2 + 9`，得到 `11`。|1|
|`main`|`MemoryForwarding.run`|记录写入 `q = 11`，宽度 4 字节，相对基址偏移 0 字节。|12|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `q = 11`。|11|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `q` 时，活跃集合 `{%v11, %v3, %v5, %v8}` 不含该槽 `%v31`，该次写入可删除。|1|

[返回行号速查](#index)

<a id="L21"></a>

## L21　`int neg = -y;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `y` 时，已知该位置的值为 `3`，后续直接用这个值，删去这次读取。|[优203](compiler_trace.md#e203)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|把 `0 - 3` 化简为 `-3`，直接替换后续使用。常量折叠得到 `neg = -3`。|[优204](compiler_trace.md#e204)|
|3|`main` · 死代码删除|`OptimizeManager.removeDead`|`neg` 不再需要独立的局部存储，删除对应的栈槽申请。后续不再从 `neg` 的局部槽取值，删除写槽指令。|[优206](compiler_trace.md#e206)|

优化后，后端没有单独翻译这一行。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `neg = 0 - y`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `0 - 3`，得到 `-3`。|1|
|`main`|`MemoryForwarding.run`|记录写入 `neg = -3`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `neg` 时，活跃集合 `{%v0, %v11, %v140, %v2, %v21, %v3, %v31, %v5, %v8}` 不含该槽 `%v39`，该次写入可删除。|1|

[返回行号速查](#index)

<a id="L22"></a>

## L22　`a[0] = p - q;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|直接复用先前得到的 `p`，省去一次重复读取。直接复用先前得到的 `q`，省去一次重复读取。|[优203](compiler_trace.md#e203)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|`a[0]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v3`，删去本次重复计算。把 `20 - 11` 化简为 `9`，直接替换后续使用。常量折叠得到 `a[0] = 9`。|[优204](compiler_trace.md#e204)|
|3|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #12` `StoreInstr`　读入 `&a[0] (%v3)`，没有新定义。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|4|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_7 #12`　用 `sw $t0, 16($sp)` 把 `9` 写到 `a[0]`。|[后278](compiler_trace.md#e278)|
|5|`main` · 访存与标量读写|`BackEnd.loadValue`|将立即数 `9` 装入 `$t0`。|[后278](compiler_trace.md#e278)|

**最终指令位置**　`M75 li`、`M76 sw`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.expressionKey`|为 `a[0]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 0`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `20 - 11`，得到 `9`。|1|
|`main`|`MemoryForwarding.run`|记录写入 `a[0] = 9`，宽度 4 字节，相对基址偏移 0 字节。|13|

[返回行号速查](#index)

<a id="L23"></a>

## L23　`a[1] = neg;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|直接复用先前得到的 `neg`，省去一次重复读取。|[优203](compiler_trace.md#e203)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|`a[1]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v5`，删去本次重复计算。常量折叠得到 `a[1] = -3`。|[优204](compiler_trace.md#e204)|
|3|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #13` `StoreInstr`　读入 `&a[1] (%v5)`，没有新定义。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|4|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_7 #13`　用 `sw $t0, 20($sp)` 把 `-3` 写到 `a[1]`。|[后279](compiler_trace.md#e279)|
|5|`main` · 访存与标量读写|`BackEnd.loadValue`|将立即数 `-3` 装入 `$t0`。|[后279](compiler_trace.md#e279)|

**最终指令位置**　`M77 li`、`M78 sw`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.expressionKey`|为 `a[1]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 1`，用于查找支配当前块的相同计算。|1|
|`main`|`MemoryForwarding.run`|记录写入 `a[1] = -3`，宽度 4 字节，相对基址偏移 4 字节。|13|

[返回行号速查](#index)

<a id="L24"></a>

## L24　`a[2] = (a[0] + x) / 2;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `x` 时，已知该位置的值为 `8`，后续直接用这个值，删去这次读取。|[优203](compiler_trace.md#e203)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|`a[2]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v8`，删去本次重复计算。`a[0]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v3`，删去本次重复计算。|[优204](compiler_trace.md#e204)|
|3|`main` · 内存转发与覆盖写删除|`MemoryForwarding.run`|读取 `a[0]` 时，已知该位置的值为 `9`，后续直接用这个值，删去这次读取。本次读取与已有记录的地址和类型相同。两次访问都从 `a` 的基址偏移 0 字节，访问宽度为 4 字节。|[优205](compiler_trace.md#e205)|
|4|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|把 `9 + 8` 化简为 `17`，直接替换后续使用。把 `17 / 2` 化简为 `8`，直接替换后续使用。常量折叠得到 `a[2] = 8`。|[优208](compiler_trace.md#e208)|
|5|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #14` `StoreInstr`　读入 `&a[2] (%v8)`，没有新定义。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|6|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_7 #14`　用 `sw $t0, 24($sp)` 把 `8` 写到 `a[2]`。|[后280](compiler_trace.md#e280)|
|7|`main` · 访存与标量读写|`BackEnd.loadValue`|将立即数 `8` 装入 `$t0`。|[后280](compiler_trace.md#e280)|

**最终指令位置**　`M79 li`、`M80 sw`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|检查 `a[0]`，当前没有可直接替代该读取的值。|1|
|`main`|`OptimizeManager.expressionKey`|为 `a[2]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 2`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.expressionKey`|为 `a[0]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 0`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `a[0] + 8`，本次保留原计算。|1|
|`main`|`OptimizeManager.expressionKey`|为 `a[0] + 8` 生成表达式键 `add/i32/i32 %v53,i32 8`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `(a[0] + 8) / 2`，本次保留原计算。|1|
|`main`|`OptimizeManager.expressionKey`|为 `(a[0] + 8) / 2` 生成表达式键 `sdiv/i32/i32 %v55,i32 2`，用于查找支配当前块的相同计算。|1|
|`main`|`MemoryForwarding.run`|记录写入 `a[2] = (9 + 8) / 2`，宽度 4 字节，相对基址偏移 8 字节。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `9 + 8`，得到 `17`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `17 / 2`，得到 `8`。|1|
|`main`|`MemoryForwarding.run`|记录写入 `a[2] = 8`，宽度 4 字节，相对基址偏移 8 字节。|12|

[返回行号速查](#index)

<a id="L25"></a>

## L25　（空行）

空行，无独立操作。

<a id="L26"></a>

## L26　`int result = calc(a, N);`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 全局变量局部化|`GlobalLocalization.run`|数据段中的 `N` 只在 main 内直接读写。把初值存入入口块的局部槽，后续通过该槽读写。|[优200](compiler_trace.md#e200)|
|2|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `N` 时，已知该位置的值为 `3`，后续直接用这个值，删去这次读取。|[优203](compiler_trace.md#e203)|
|3|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|`a[0]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v3`，删去本次重复计算。|[优204](compiler_trace.md#e204)|
|4|`main` · 死代码删除|`OptimizeManager.removeDead`|后续不再从 `result` 的局部槽取值，删除写槽指令。|[优206](compiler_trace.md#e206)|
|5|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #16` `CallInstr`　读入 `&a[0] (%v3)`，定义 `result (%v61)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v61)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|6|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #15` `AllocateInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|7|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`result (%v61)` 在本函数中被 3 条指令读取。与 5 个值冲突，包括 `result >= 10 (%v64)`、`&a[0] (%v3)`、`&a[1] (%v5)` 等，完整列表见本条编号。分配到 `$t4`。|[后265](compiler_trace.md#e265)|
|8|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`result (%v58)` 在本函数中被 1 条指令读取。与 12 个值冲突，包括 `total (%v114)`、`(a[0] + (a[1] * 2)) + (a[2] * 3) (%v166)`、`a[2] * 3 (%v165)` 等，完整列表见本条编号。分配到 `$s1`。|[后265](compiler_trace.md#e265)|
|9|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `calc(a[0], 3)` 处，没有需要跨调用保存的寄存器值。|[后265](compiler_trace.md#e265)|
|10|`main` · 局部变量与栈槽|`BackEnd.emitInstruction`|`b_7 #15`　为 `result` 在 `32($sp)` 预留 4 字节的对象空间。实际读写使用 `$s1`。|[后281](compiler_trace.md#e281)|
|11|`main` · 函数调用与实参传递|`BackEnd.emitInstruction → BackEnd.emitCall`|`b_7 #16`　调用 `calc` 时，第 1 个实参 `a[0]` 的地址送入 `$a0`，第 2 个实参 `3` 送入 `$a1`。用 `jal f_calc` 跳到被调函数，返回后把 `$v0` 中的结果放到 `$t4`。|[后282](compiler_trace.md#e282)|
|12|`main` · 函数调用与实参传递|`BackEnd.loadValue`|将 `a[0]` 的地址（`$sp + 16`）装入 `$a0`。|[后282](compiler_trace.md#e282)|
|13|`main` · 函数调用与实参传递|`BackEnd.loadValue`|将立即数 `3` 装入 `$a1`。|[后282](compiler_trace.md#e282)|
|14|`main` · 函数调用与实参传递|`BackEnd.saveResult`|结果 `result` 从 `$v0` 转入 `$t4`。|[后282](compiler_trace.md#e282)|
|15|模块 · 汇编整理|`BackEnd.lowerModule`|清理延迟槽，删去本行跳转后面的 1 条 `nop`。|[后326](compiler_trace.md#e326)|

**最终指令位置**　`M81 addiu`、`M82 li`、`M83 jal`、`M84 move`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `result = calc(…)`。|1|
|`main`|`OptimizeManager.expressionKey`|为 `a[0]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 0`，用于查找支配当前块的相同计算。|1|
|`main`|`MemoryForwarding.run`|记录写入 `result = calc(…)`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `result` 时，活跃集合 `{%v0, %v11, %v140, %v2, %v21, %v31, %v61}` 不含该槽 `%v58`，该次写入可删除。|1|

[返回行号速查](#index)

<a id="L27"></a>

## L27　`if (result >= 10 && x != y || !q)`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|直接使用 `calc` 返回的 `result`，省去从局部槽重复读取的操作。直接复用先前得到的 `q`，省去一次重复读取。读取 `x` 时，已知该位置的值为 `8`，后续直接用这个值，删去这次读取。读取 `y` 时，已知该位置的值为 `3`，后续直接用这个值，删去这次读取。|[优203](compiler_trace.md#e203)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|把 `(result >= 10) != 0` 化简为 `result >= 10`，直接替换后续使用。把 `0 == 11` 化简为 `0`，直接替换后续使用。将常量 `0` 从 `i1` 扩展为 `i32`，转换结果为 `0`，省去运行时转换。把 `0 != 0` 化简为 `0`，直接替换后续使用。把 `8 != 3` 化简为 `1`，直接替换后续使用。将常量 `1` 从 `i1` 扩展为 `i32`，转换结果为 `1`，省去运行时转换。把 `1 != 0` 化简为 `1`，直接替换后续使用。|[优204](compiler_trace.md#e204)|
|3|`main` · 死代码删除|`OptimizeManager.removeDead`|删除不再使用的类型转换，原操作数为 `(result >= 10)`。|[优206](compiler_trace.md#e206)|
|4|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|在 `b_11` 中，条件恒为假（值为 `0`），只保留假分支，直接跳到 `b_9`，删去从本块到 `b_8` 的边。在 `b_12` 中，条件恒为真（值为 `1`），只保留真分支，直接跳到 `b_8`，删去从本块到 `b_11` 的边。把只有一个入口的 `b_8` 合并到 `b_12` 末尾，删去两块之间的无条件跳转。把只有一个入口的 `b_9` 合并到 `b_11` 末尾，删去两块之间的无条件跳转。|[优207](compiler_trace.md#e207)|
|5|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #18` `BranchInstr`　读入 `result >= 10 (%v64)`，没有新定义。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v61)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v61)`、`result >= 10 (%v64)`。|[后264](compiler_trace.md#e264)|
|6|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_7 #17` `CompareInstr`　读入 `result (%v61)`，定义 `result >= 10 (%v64)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v61)`、`result >= 10 (%v64)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v61)`。|[后264](compiler_trace.md#e264)|
|7|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_11 #3` `JumpInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`result (%v58)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|8|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_12 #3` `JumpInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`result (%v58)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|9|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`result >= 10 (%v64)` 在本函数中被 1 条指令读取。与 5 个值冲突，包括 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)` 等，完整列表见本条编号。分配表中为它预选了 `$t5`，但后端会把比较并入分支，不为比较结果单独写入寄存器。|[后265](compiler_trace.md#e265)|
|10|`main` · 比较与分支融合|`BackEnd.emitInstruction`|`b_7 #17`　判断 `result >= 10` 时，把比较合并到紧随其后的分支，不单独保存布尔值。|[后283](compiler_trace.md#e283)|
|11|`main` · 分支跳转与块布局|`BackEnd.emitInstruction → BackEnd.emitBranch`|`b_7 #18`　判断 `result >= 10`，成立进入 `b_12`，否则进入 `b_11`。比较与分支共同生成，直接使用比较的操作数。|[后284](compiler_trace.md#e284)|
|12|`main` · 分支跳转与块布局|`BackEnd.emitRelationalBranch`|用 `slti` 判断 $t4 是否小于 10，比较结果暂存于 `$t2`。|[后284](compiler_trace.md#e284)|
|13|`main` · 分支跳转与块布局|`BackEnd.emitFusedBranch`|反转跳转条件，使用 bne 到临时标签 __sysy_branch_2。|[后284](compiler_trace.md#e284)|
|14|`main` · 分支跳转与块布局|`BackEnd.emitInstruction`|`b_11 #3`　从本块转到 `b_10`，生成无条件跳转。|[后315](compiler_trace.md#e315)|
|15|`main` · 分支跳转与块布局|`BackEnd.emitInstruction`|`b_12 #3`　从本块转到 `b_10`，生成无条件跳转。|[后318](compiler_trace.md#e318)|
|16|`main` · 条件分支反转|`BranchSimplify.run`|反转条件，直接转向原 j 的目标，移除多余直跳、它的延迟槽和临时标签。把 `bne $t2, $zero, __sysy_branch_2 / nop / j b_12 / nop / __sysy_branch_2:` 改写成 `beq $t2, $zero, b_12 / nop`。|[后324](compiler_trace.md#e324)|
|17|模块 · 汇编整理|`BackEnd.lowerModule`|清理延迟槽，删去本行跳转后面的 4 条 `nop`。|[后326](compiler_trace.md#e326)|

**最终指令位置**　`M85 slti`、`M86 beq`、`M87 j`、`M136 j`、`M139 j`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.fold`|尝试化简 `result >= 10`，本次保留原计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `result >= 10` 生成表达式键 `SGE/i1/i32 %v61,i32 10`，用于查找支配当前块的相同计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `(result >= 10)` 生成表达式键 `EXTEND/i32/i1 %v64`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `(result >= 10) != 0`，得到 `result >= 10`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `0 == 11`，得到 `0`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `0`，得到 `0`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `0 != 0`，得到 `0`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `8 != 3`，得到 `1`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `1`，得到 `1`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `1 != 0`，得到 `1`。|1|

[返回行号速查](#index)

<a id="L28"></a>

## L28　`result = result + q;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|直接使用 `calc` 返回的 `result`，省去从局部槽重复读取的操作。直接复用先前得到的 `q`，省去一次重复读取。|[优203](compiler_trace.md#e203)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|替换操作数后，当前计算变为 `result + 11`。|[优204](compiler_trace.md#e204)|
|3|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|原来在 `b_8` 计算 `result + 11`，现在改在 `b_12` 执行。|[优207](compiler_trace.md#e207)|
|4|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_12 #2` `StoreInstr`　读入 `result (%v81)`，定义 `result (%v58)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`result (%v58)`、`&text[0] (%v11)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v81)`。|[后264](compiler_trace.md#e264)|
|5|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_12 #1` `AluInstr`　读入 `result (%v61)`，定义 `result (%v81)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v81)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v61)`。|[后264](compiler_trace.md#e264)|
|6|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`result (%v81)` 在本函数中被 1 条指令读取。与 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)` 冲突。分配到 `$s1`。|[后265](compiler_trace.md#e265)|
|7|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_12 #1`　计算 `result + 11` 时，用 addiu 将常数直接加到寄存器的值上，结果放入 `$s1`。|[后316](compiler_trace.md#e316)|
|8|`main` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|将加减转为带符号立即数加法，立即数 11。|[后316](compiler_trace.md#e316)|
|9|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `result` 留在 `$s1` 中，无须搬运。|[后316](compiler_trace.md#e316)|
|10|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_12 #2`　`result` 的新值 已在 `$s1` 中，省去寄存器复制和栈访存。|[后317](compiler_trace.md#e317)|

**最终指令位置**　`M138 addiu`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `result = result + q`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `result + 11`，本次保留原计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `result + 11` 生成表达式键 `add/i32/i32 %v61,i32 11`，用于查找支配当前块的相同计算。|13|
|`main`|`MemoryForwarding.run`|记录写入 `result = result + 11`，宽度 4 字节，相对基址偏移 0 字节。|13|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `result = result + 11`。|12|

[返回行号速查](#index)

<a id="L29"></a>

## L29　`else`

没有单独绑定到本行的操作。跨行语句可查表达式或语句的起始行。

<a id="L30"></a>

## L30　`result = result - 1;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|直接使用 `calc` 返回的 `result`，省去从局部槽重复读取的操作。|[优203](compiler_trace.md#e203)|
|2|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|原来在 `b_9` 计算 `result - 1`，现在改在 `b_11` 执行。|[优207](compiler_trace.md#e207)|
|3|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_11 #2` `StoreInstr`　读入 `result (%v84)`，定义 `result (%v58)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`result (%v58)`、`&text[0] (%v11)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v84)`。|[后264](compiler_trace.md#e264)|
|4|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_11 #1` `AluInstr`　读入 `result (%v61)`，定义 `result (%v84)`。从指令后的 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v84)` 逆推，指令前活跃 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)`、`result (%v61)`。|[后264](compiler_trace.md#e264)|
|5|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`result (%v84)` 在本函数中被 1 条指令读取。与 `&a[0] (%v3)`、`&a[1] (%v5)`、`&a[2] (%v8)`、`&text[0] (%v11)` 冲突。分配到 `$s1`。|[后265](compiler_trace.md#e265)|
|6|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_11 #1`　计算 `result - 1` 时，用 addiu 将常数直接加到寄存器的值上，结果放入 `$s1`。|[后313](compiler_trace.md#e313)|
|7|`main` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|将加减转为带符号立即数加法，立即数 -1。|[后313](compiler_trace.md#e313)|
|8|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `result` 留在 `$s1` 中，无须搬运。|[后313](compiler_trace.md#e313)|
|9|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_11 #2`　`result` 的新值 已在 `$s1` 中，省去寄存器复制和栈访存。|[后314](compiler_trace.md#e314)|

**最终指令位置**　`M135 addiu`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `result = result - 1`。|13|
|`main`|`OptimizeManager.fold`|尝试化简 `result - 1`，本次保留原计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `result - 1` 生成表达式键 `sub/i32/i32 %v61,i32 1`，用于查找支配当前块的相同计算。|13|
|`main`|`MemoryForwarding.run`|记录写入 `result = result - 1`，宽度 4 字节，相对基址偏移 0 字节。|13|

[返回行号速查](#index)

<a id="L31"></a>

## L31　（空行）

空行，无独立操作。

<a id="L32"></a>

## L32　`int i = 0, total = 0;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 死代码删除|`OptimizeManager.removeDead`|`i` 不再需要独立的局部存储，删除对应的栈槽申请。`total` 不再需要独立的局部存储，删除对应的栈槽申请。后续不再从 `i` 的局部槽取值，删除写槽指令。后续不再从 `total` 的局部槽取值，删除写槽指令。|[优220](compiler_trace.md#e220)|

优化后，后端没有单独翻译这一行。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `i = 0`。|12|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `total = 0`。|12|
|`main`|`MemoryForwarding.run`|记录写入 `i = 0`，宽度 4 字节，相对基址偏移 0 字节。|12|
|`main`|`MemoryForwarding.run`|记录写入 `total = 0`，宽度 4 字节，相对基址偏移 0 字节。|12|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `total` 时，活跃集合 `{%v11, %v3, %v5, %v58, %v8}` 不含该槽 `%v88`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `i` 时，活跃集合 `{%v11, %v3, %v5, %v58, %v8}` 不含该槽 `%v86`，该次写入可删除。|1|

[返回行号速查](#index)

<a id="L33"></a>

## L33　`while (i < N) {`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 全局变量局部化|`GlobalLocalization.run`|数据段中的 `N` 只在 main 内直接读写。把初值存入入口块的局部槽，后续通过该槽读写。|[优200](compiler_trace.md#e200)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|把 `(i < N) != 0` 化简为 `i < N`，直接替换后续使用。|[优204](compiler_trace.md#e204)|
|3|`main` · 死代码删除|`OptimizeManager.removeDead`|删除不再使用的类型转换，原操作数为 `(i < N)`。|[优206](compiler_trace.md#e206)|
|4|`main` · 循环不变式外提|`OptimizeManager.hoistInvariants`|原来在 `b_13` 读取 `N`，现在改在 `b_10` 执行。该计算改在进入循环之前完成。|[优211](compiler_trace.md#e211)|
|5|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `N` 时，已知该位置的值为 `3`，后续直接用这个值，删去这次读取。|[优214](compiler_trace.md#e214)|
|6|`main` · 小循环展开|`SmallLoopUnroll.run → SmallLoopUnroll.expand`|循环计数变量为 `i`，初值 0，步长 1，展开 3 次，退出块 b_15。把各轮计数值代入复制出的循环体，最后直接进入出口。|[优216](compiler_trace.md#e216)|
|7|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|把只有一个入口的 `b_13` 合并到 `b_10` 末尾，删去两块之间的无条件跳转。把只有一个入口的 `b_15` 合并到 `b_10` 末尾，删去两块之间的无条件跳转。原来在 `b_13` 读取 `total`，现在改在 `b_10` 执行。原来在 `b_13` 将 `i + 1` 写入 `i`，现在改在 `b_10` 执行。|[优217](compiler_trace.md#e217)|
|8|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `total` 时，已知该位置的值为 `0`，后续直接用这个值，删去这次读取。读取 `i` 时，已知该位置的值为 `0`，后续直接用这个值，删去这次读取。读取 `total` 时，已知该位置的值为 `0 + (a[0] * (0 + 1))`，后续直接用这个值，删去这次读取。读取 `i` 时，已知该位置的值为 `0 + 1`，后续直接用这个值，删去这次读取。读取 `total` 时，已知该位置的值为 `(0 + (a[0] * (0 + 1))) + (a[0 + 1] * ((0 + 1) + 1))`，后续直接用这个值，删去这次读取。读取 `i` 时，已知该位置的值为 `(0 + 1) + 1`，后续直接用这个值，删去这次读取。|[优218](compiler_trace.md#e218)|
|9|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|`a[0]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v3`，删去本次重复计算。把 `0 + 1` 化简为 `1`，直接替换后续使用。把 `a[0] * 1` 化简为 `a[0]`，直接替换后续使用。把 `0 + a[0]` 化简为 `a[0]`，直接替换后续使用。`a[1]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v5`，删去本次重复计算。把 `1 + 1` 化简为 `2`，直接替换后续使用。`a[2]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v8`，删去本次重复计算。把 `2 + 1` 化简为 `3`，直接替换后续使用。常量折叠得到 `i = 1`。常量折叠得到 `i = 2`。常量折叠得到 `i = 3`。|[优219](compiler_trace.md#e219)|
|10|`main` · 死代码删除|`OptimizeManager.removeDead`|后续不再从 `total` 的局部槽取值，删除写槽指令。后续不再从 `i` 的局部槽取值，删除写槽指令。|[优220](compiler_trace.md#e220)|
|11|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #7` `AluInstr`　读入 `a[0] + (a[1] * 2) (%v157)`、`a[2] * 3 (%v165)`，定义 `(a[0] + (a[1] * 2)) + (a[2] * 3) (%v166)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`(a[0] + (a[1] * 2)) + (a[2] * 3) (%v166)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`a[2] * 3 (%v165)`。|[后264](compiler_trace.md#e264)|
|12|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #6` `AluInstr`　读入 `a[2] (%v163)`，定义 `a[2] * 3 (%v165)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`a[2] * 3 (%v165)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`a[2] (%v163)`。|[后264](compiler_trace.md#e264)|
|13|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #5` `LoadInstr`　读入 `&a[2] (%v8)`，定义 `a[2] (%v163)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`a[2] (%v163)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`&a[2] (%v8)`。|[后264](compiler_trace.md#e264)|
|14|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #4` `AluInstr`　读入 `a[0] (%v145)`、`a[1] * 2 (%v156)`，定义 `a[0] + (a[1] * 2) (%v157)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`&a[2] (%v8)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`a[1] * 2 (%v156)`。|[后264](compiler_trace.md#e264)|
|15|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #3` `AluInstr`　读入 `a[1] (%v154)`，定义 `a[1] * 2 (%v156)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`a[1] * 2 (%v156)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`a[1] (%v154)`。|[后264](compiler_trace.md#e264)|
|16|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #2` `LoadInstr`　读入 `&a[1] (%v5)`，定义 `a[1] (%v154)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`a[1] (%v154)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`&a[1] (%v5)`。|[后264](compiler_trace.md#e264)|
|17|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #1` `LoadInstr`　读入 `&a[0] (%v3)`，定义 `a[0] (%v145)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`&a[1] (%v5)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`&a[1] (%v5)`、`&a[0] (%v3)`。|[后264](compiler_trace.md#e264)|
|18|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[0] (%v145)` 在本函数中被 1 条指令读取。与 6 个值冲突，包括 `a[1] * 2 (%v156)`、`a[1] (%v154)`、`&text[0] (%v11)` 等，完整列表见本条编号。分配到 `$t4`。|[后265](compiler_trace.md#e265)|
|19|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[1] (%v154)` 在本函数中被 1 条指令读取。与 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)` 冲突。分配到 `$t5`。|[后265](compiler_trace.md#e265)|
|20|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[1] * 2 (%v156)` 在本函数中被 1 条指令读取。与 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)` 冲突。分配到 `$t5`。|[后265](compiler_trace.md#e265)|
|21|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[0] + (a[1] * 2) (%v157)` 在本函数中被 1 条指令读取。与 5 个值冲突，包括 `a[2] * 3 (%v165)`、`a[2] (%v163)`、`&text[0] (%v11)` 等，完整列表见本条编号。分配到 `$t4`。|[后265](compiler_trace.md#e265)|
|22|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[2] (%v163)` 在本函数中被 1 条指令读取。与 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)` 冲突。分配到 `$t5`。|[后265](compiler_trace.md#e265)|
|23|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[2] * 3 (%v165)` 在本函数中被 1 条指令读取。与 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)` 冲突。分配到 `$t5`。|[后265](compiler_trace.md#e265)|
|24|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`(a[0] + (a[1] * 2)) + (a[2] * 3) (%v166)` 在本函数中被 1 条指令读取。与 `&text[0] (%v11)`、`result (%v58)` 冲突。分配到 `$t4`。|[后265](compiler_trace.md#e265)|
|25|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_10 #1`（展开第 1 轮，计数值 0 关联 L33/L34）　用 `lw $t4, 16($sp)` 读取 `a[0]`，结果保存在 `$t4`。|[后285](compiler_trace.md#e285)|
|26|`main` · 访存与标量读写|`BackEnd.saveResult`|结果 `a[0]` 留在 `$t4` 中，无须搬运。|[后285](compiler_trace.md#e285)|
|27|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_10 #2`（展开第 2 轮，计数值 1 关联 L33/L34）　用 `lw $t5, 20($sp)` 读取 `a[1]`，结果保存在 `$t5`。|[后286](compiler_trace.md#e286)|
|28|`main` · 访存与标量读写|`BackEnd.saveResult`|结果 `a[1]` 留在 `$t5` 中，无须搬运。|[后286](compiler_trace.md#e286)|
|29|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_10 #3`（展开第 2 轮，计数值 1 关联 L33/L34）　计算 `a[1] * 2` 时，左移 1 位，乘法由 `sll $t5, $t5, 1` 等指令完成，结果放入 `$t5`。|[后287](compiler_trace.md#e287)|
|30|`main` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|常量乘法，乘数 2，输入 $t5，结果 $t5。|[后287](compiler_trace.md#e287)|
|31|`main` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|绝对值为 2 的 1 次幂，左移 1 位。|[后287](compiler_trace.md#e287)|
|32|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `a[1] * 2` 留在 `$t5` 中，无须搬运。|[后287](compiler_trace.md#e287)|
|33|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_10 #4`（展开第 2 轮，计数值 1 关联 L33/L34）　计算 `a[0] + (a[1] * 2)` 时，用 addu 将两个操作数相加，结果放入 `$t4`。|[后288](compiler_trace.md#e288)|
|34|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `a[0] + (a[1] * 2)` 留在 `$t4` 中，无须搬运。|[后288](compiler_trace.md#e288)|
|35|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_10 #5`（展开第 3 轮，计数值 2 关联 L33/L34）　用 `lw $t5, 24($sp)` 读取 `a[2]`，结果保存在 `$t5`。|[后289](compiler_trace.md#e289)|
|36|`main` · 访存与标量读写|`BackEnd.saveResult`|结果 `a[2]` 留在 `$t5` 中，无须搬运。|[后289](compiler_trace.md#e289)|
|37|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_10 #6`（展开第 3 轮，计数值 2 关联 L33/L34）　计算 `a[2] * 3` 时，左移 1 位再做加法，乘法由 `sll $t1, $t5, 1` 等指令完成，结果放入 `$t5`。|[后290](compiler_trace.md#e290)|
|38|`main` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|常量乘法，乘数 3，输入 $t5，结果 $t5。|[后290](compiler_trace.md#e290)|
|39|`main` · 算术与强度削弱|`ConstantArithmetic.multiplySmall`|用移位与加减组合乘数 3。|[后290](compiler_trace.md#e290)|
|40|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `a[2] * 3` 留在 `$t5` 中，无须搬运。|[后290](compiler_trace.md#e290)|
|41|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_10 #7`（展开第 3 轮，计数值 2 关联 L33/L34）　计算 `(a[0] + (a[1] * 2)) + (a[2] * 3)` 时，用 addu 将两个操作数相加，结果放入 `$t4`。|[后291](compiler_trace.md#e291)|
|42|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `(a[0] + (a[1] * 2)) + (a[2] * 3)` 留在 `$t4` 中，无须搬运。|[后291](compiler_trace.md#e291)|

**最终指令位置**　`M89 lw`、`M90 lw`、`M91 sll`、`M92 addu`、`M93 lw`、`M94 sll`、`M95 addu`、`M96 addu`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|检查 `i`，当前没有可直接替代该读取的值。|11|
|`main`|`OptimizeManager.propagateMemory`|检查 `N`，当前没有可直接替代该读取的值。|9|
|`main`|`OptimizeManager.fold`|尝试化简 `i < N`，本次保留原计算。|9|
|`main`|`OptimizeManager.expressionKey`|为 `i < N` 生成表达式键 `SLT/i1/i32 %v90,i32 %v91`，用于查找支配当前块的相同计算。|9|
|`main`|`OptimizeManager.expressionKey`|为 `(i < N)` 生成表达式键 `EXTEND/i32/i1 %v92`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `(i < N) != 0`，得到 `i < N`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `i < 3`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `i < 3` 生成表达式键 `SLT/i1/i32 %v90,i32 3`，用于查找支配当前块的相同计算。|2|
|`main`|`OptimizeManager.propagateMemory`|检查 `a[i]`，当前没有可直接替代该读取的值。|3|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `total = total + (a[i] * (i + 1))`。|3|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `i = i + 1`。|3|
|`main`|`OptimizeManager.expressionKey`|为 `a[0]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 0`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `0 + 1`，得到 `1`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `a[0] * 1`，得到 `a[0]`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `0 + a[0]`，得到 `a[0]`。|1|
|`main`|`OptimizeManager.expressionKey`|为 `a[1]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 1`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `1 + 1`，得到 `2`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `a[1] * 2`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `a[1] * 2` 生成表达式键 `mul/i32/i32 %v154,i32 2`，用于查找支配当前块的相同计算。|2|
|`main`|`OptimizeManager.fold`|尝试化简 `a[0] + (a[1] * 2)`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `a[0] + (a[1] * 2)` 生成表达式键 `add/i32/i32 %v145,i32 %v156`，用于查找支配当前块的相同计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `a[2]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 2`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `2 + 1`，得到 `3`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `a[2] * 3`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `a[2] * 3` 生成表达式键 `mul/i32/i32 %v163,i32 3`，用于查找支配当前块的相同计算。|2|
|`main`|`OptimizeManager.fold`|尝试化简 `(a[0] + (a[1] * 2)) + (a[2] * 3)`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `(a[0] + (a[1] * 2)) + (a[2] * 3)` 生成表达式键 `add/i32/i32 %v157,i32 %v165`，用于查找支配当前块的相同计算。|2|
|`main`|`MemoryForwarding.run`|记录写入 `total = a[0]`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `i = 1`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `total = a[0] + (a[1] * 2)`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `i = 2`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `total = (a[0] + (a[1] * 2)) + (a[2] * 3)`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `i = 3`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `i` 时，活跃集合 `{%v11, %v166, %v58}` 不含该槽 `%v86`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `total` 时，活跃集合 `{%v11, %v166, %v58}` 不含该槽 `%v88`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `i` 时，活跃集合 `{%v11, %v157, %v58, %v8}` 不含该槽 `%v86`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `total` 时，活跃集合 `{%v11, %v157, %v58, %v8}` 不含该槽 `%v88`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `i` 时，活跃集合 `{%v11, %v145, %v5, %v58, %v8}` 不含该槽 `%v86`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `total` 时，活跃集合 `{%v11, %v145, %v5, %v58, %v8}` 不含该槽 `%v88`，该次写入可删除。|1|
|`main`|`OptimizeManager.propagateMemory`|检查 `a[0]`，当前没有可直接替代该读取的值。|1|
|`main`|`OptimizeManager.propagateMemory`|检查 `a[1]`，当前没有可直接替代该读取的值。|1|
|`main`|`OptimizeManager.propagateMemory`|检查 `a[2]`，当前没有可直接替代该读取的值。|1|

[返回行号速查](#index)

<a id="L34"></a>

## L34　`total = total + a[i] * (i + 1);`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 内存转发与覆盖写删除|`MemoryForwarding.run`|直接复用先前得到的 `i`，省去一次重复读取。本次读取与已有记录的地址和类型相同。两次访问都从 `i` 的基址偏移 0 字节，访问宽度为 4 字节。|[优205](compiler_trace.md#e205)|
|2|`main` · 小循环展开|`SmallLoopUnroll.run → SmallLoopUnroll.expand`|由初值、步长、比较测试计算次数。逐轮把计数值换为常量，复制循环体并重映射定义，最后直跳出口。|[优216](compiler_trace.md#e216)|
|3|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|原来在 `b_13` 读取 `total`，现在改在 `b_10` 执行。|[优217](compiler_trace.md#e217)|
|4|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `total` 时，已知该位置的值为 `0`，后续直接用这个值，删去这次读取。读取 `i` 时，已知该位置的值为 `0`，后续直接用这个值，删去这次读取。读取 `total` 时，已知该位置的值为 `0 + (a[0] * (0 + 1))`，后续直接用这个值，删去这次读取。读取 `i` 时，已知该位置的值为 `0 + 1`，后续直接用这个值，删去这次读取。读取 `total` 时，已知该位置的值为 `(0 + (a[0] * (0 + 1))) + (a[0 + 1] * ((0 + 1) + 1))`，后续直接用这个值，删去这次读取。读取 `i` 时，已知该位置的值为 `(0 + 1) + 1`，后续直接用这个值，删去这次读取。|[优218](compiler_trace.md#e218)|
|5|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|`a[0]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v3`，删去本次重复计算。把 `0 + 1` 化简为 `1`，直接替换后续使用。把 `a[0] * 1` 化简为 `a[0]`，直接替换后续使用。把 `0 + a[0]` 化简为 `a[0]`，直接替换后续使用。`a[1]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v5`，删去本次重复计算。把 `1 + 1` 化简为 `2`，直接替换后续使用。`a[2]` 的地址已在 L16 算出。先前的计算支配当前位置，复用其结果 `%v8`，删去本次重复计算。把 `2 + 1` 化简为 `3`，直接替换后续使用。|[优219](compiler_trace.md#e219)|
|6|`main` · 死代码删除|`OptimizeManager.removeDead`|后续不再从 `total` 的局部槽取值，删除写槽指令。|[优220](compiler_trace.md#e220)|
|7|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #7` `AluInstr`　读入 `a[0] + (a[1] * 2) (%v157)`、`a[2] * 3 (%v165)`，定义 `(a[0] + (a[1] * 2)) + (a[2] * 3) (%v166)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`(a[0] + (a[1] * 2)) + (a[2] * 3) (%v166)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`a[2] * 3 (%v165)`。|[后264](compiler_trace.md#e264)|
|8|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #6` `AluInstr`　读入 `a[2] (%v163)`，定义 `a[2] * 3 (%v165)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`a[2] * 3 (%v165)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`a[2] (%v163)`。|[后264](compiler_trace.md#e264)|
|9|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #5` `LoadInstr`　读入 `&a[2] (%v8)`，定义 `a[2] (%v163)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`a[2] (%v163)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`&a[2] (%v8)`。|[后264](compiler_trace.md#e264)|
|10|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #4` `AluInstr`　读入 `a[0] (%v145)`、`a[1] * 2 (%v156)`，定义 `a[0] + (a[1] * 2) (%v157)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)`、`&a[2] (%v8)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`a[1] * 2 (%v156)`。|[后264](compiler_trace.md#e264)|
|11|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #3` `AluInstr`　读入 `a[1] (%v154)`，定义 `a[1] * 2 (%v156)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`a[1] * 2 (%v156)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`a[1] (%v154)`。|[后264](compiler_trace.md#e264)|
|12|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #2` `LoadInstr`　读入 `&a[1] (%v5)`，定义 `a[1] (%v154)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`a[1] (%v154)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`&a[1] (%v5)`。|[后264](compiler_trace.md#e264)|
|13|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #1` `LoadInstr`　读入 `&a[0] (%v3)`，定义 `a[0] (%v145)`。从指令后的 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)`、`&a[1] (%v5)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`&a[1] (%v5)`、`&a[0] (%v3)`。|[后264](compiler_trace.md#e264)|
|14|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[0] (%v145)` 在本函数中被 1 条指令读取。与 6 个值冲突，包括 `a[1] * 2 (%v156)`、`a[1] (%v154)`、`&text[0] (%v11)` 等，完整列表见本条编号。分配到 `$t4`。|[后265](compiler_trace.md#e265)|
|15|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[1] (%v154)` 在本函数中被 1 条指令读取。与 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)` 冲突。分配到 `$t5`。|[后265](compiler_trace.md#e265)|
|16|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[1] * 2 (%v156)` 在本函数中被 1 条指令读取。与 `&text[0] (%v11)`、`result (%v58)`、`&a[2] (%v8)`、`a[0] (%v145)` 冲突。分配到 `$t5`。|[后265](compiler_trace.md#e265)|
|17|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[0] + (a[1] * 2) (%v157)` 在本函数中被 1 条指令读取。与 5 个值冲突，包括 `a[2] * 3 (%v165)`、`a[2] (%v163)`、`&text[0] (%v11)` 等，完整列表见本条编号。分配到 `$t4`。|[后265](compiler_trace.md#e265)|
|18|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[2] (%v163)` 在本函数中被 1 条指令读取。与 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)` 冲突。分配到 `$t5`。|[后265](compiler_trace.md#e265)|
|19|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`a[2] * 3 (%v165)` 在本函数中被 1 条指令读取。与 `&text[0] (%v11)`、`result (%v58)`、`a[0] + (a[1] * 2) (%v157)` 冲突。分配到 `$t5`。|[后265](compiler_trace.md#e265)|
|20|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`(a[0] + (a[1] * 2)) + (a[2] * 3) (%v166)` 在本函数中被 1 条指令读取。与 `&text[0] (%v11)`、`result (%v58)` 冲突。分配到 `$t4`。|[后265](compiler_trace.md#e265)|
|21|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_10 #1`（展开第 1 轮，计数值 0 关联 L33/L34）　用 `lw $t4, 16($sp)` 读取 `a[0]`，结果保存在 `$t4`。|[后285](compiler_trace.md#e285)|
|22|`main` · 访存与标量读写|`BackEnd.saveResult`|结果 `a[0]` 留在 `$t4` 中，无须搬运。|[后285](compiler_trace.md#e285)|
|23|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_10 #2`（展开第 2 轮，计数值 1 关联 L33/L34）　用 `lw $t5, 20($sp)` 读取 `a[1]`，结果保存在 `$t5`。|[后286](compiler_trace.md#e286)|
|24|`main` · 访存与标量读写|`BackEnd.saveResult`|结果 `a[1]` 留在 `$t5` 中，无须搬运。|[后286](compiler_trace.md#e286)|
|25|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_10 #3`（展开第 2 轮，计数值 1 关联 L33/L34）　计算 `a[1] * 2` 时，左移 1 位，乘法由 `sll $t5, $t5, 1` 等指令完成，结果放入 `$t5`。|[后287](compiler_trace.md#e287)|
|26|`main` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|常量乘法，乘数 2，输入 $t5，结果 $t5。|[后287](compiler_trace.md#e287)|
|27|`main` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|绝对值为 2 的 1 次幂，左移 1 位。|[后287](compiler_trace.md#e287)|
|28|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `a[1] * 2` 留在 `$t5` 中，无须搬运。|[后287](compiler_trace.md#e287)|
|29|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_10 #4`（展开第 2 轮，计数值 1 关联 L33/L34）　计算 `a[0] + (a[1] * 2)` 时，用 addu 将两个操作数相加，结果放入 `$t4`。|[后288](compiler_trace.md#e288)|
|30|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `a[0] + (a[1] * 2)` 留在 `$t4` 中，无须搬运。|[后288](compiler_trace.md#e288)|
|31|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_10 #5`（展开第 3 轮，计数值 2 关联 L33/L34）　用 `lw $t5, 24($sp)` 读取 `a[2]`，结果保存在 `$t5`。|[后289](compiler_trace.md#e289)|
|32|`main` · 访存与标量读写|`BackEnd.saveResult`|结果 `a[2]` 留在 `$t5` 中，无须搬运。|[后289](compiler_trace.md#e289)|
|33|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_10 #6`（展开第 3 轮，计数值 2 关联 L33/L34）　计算 `a[2] * 3` 时，左移 1 位再做加法，乘法由 `sll $t1, $t5, 1` 等指令完成，结果放入 `$t5`。|[后290](compiler_trace.md#e290)|
|34|`main` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|常量乘法，乘数 3，输入 $t5，结果 $t5。|[后290](compiler_trace.md#e290)|
|35|`main` · 算术与强度削弱|`ConstantArithmetic.multiplySmall`|用移位与加减组合乘数 3。|[后290](compiler_trace.md#e290)|
|36|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `a[2] * 3` 留在 `$t5` 中，无须搬运。|[后290](compiler_trace.md#e290)|
|37|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_10 #7`（展开第 3 轮，计数值 2 关联 L33/L34）　计算 `(a[0] + (a[1] * 2)) + (a[2] * 3)` 时，用 addu 将两个操作数相加，结果放入 `$t4`。|[后291](compiler_trace.md#e291)|
|38|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `(a[0] + (a[1] * 2)) + (a[2] * 3)` 留在 `$t4` 中，无须搬运。|[后291](compiler_trace.md#e291)|

**最终指令位置**　`M89 lw`、`M90 lw`、`M91 sll`、`M92 addu`、`M93 lw`、`M94 sll`、`M95 addu`、`M96 addu`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|检查 `total`，当前没有可直接替代该读取的值。|11|
|`main`|`OptimizeManager.propagateMemory`|检查 `i`，当前没有可直接替代该读取的值。|12|
|`main`|`OptimizeManager.propagateMemory`|检查 `a[i]`，当前没有可直接替代该读取的值。|14|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `total = total + (a[i] * (i + 1))`。|14|
|`main`|`OptimizeManager.expressionKey`|为 `a[i]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 %v97`，用于查找支配当前块的相同计算。|11|
|`main`|`OptimizeManager.fold`|尝试化简 `i + 1`，本次保留原计算。|11|
|`main`|`OptimizeManager.expressionKey`|为 `i + 1` 生成表达式键 `add/i32/i32 %v100,i32 1`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `a[i] * (i + 1)`，本次保留原计算。|11|
|`main`|`OptimizeManager.expressionKey`|为 `a[i] * (i + 1)` 生成表达式键 `mul/i32/i32 %v101,i32 %v99`，用于查找支配当前块的相同计算。|11|
|`main`|`OptimizeManager.fold`|尝试化简 `total + (a[i] * (i + 1))`，本次保留原计算。|11|
|`main`|`OptimizeManager.expressionKey`|为 `total + (a[i] * (i + 1))` 生成表达式键 `add/i32/i32 %v102,i32 %v96`，用于查找支配当前块的相同计算。|11|
|`main`|`MemoryForwarding.run`|记录写入 `total = total + (a[i] * (i + 1))`，宽度 4 字节，相对基址偏移 0 字节。|11|
|`main`|`OptimizeManager.expressionKey`|为 `i + 1` 生成表达式键 `add/i32/i32 %v97,i32 1`，用于查找支配当前块的相同计算。|10|
|`main`|`OptimizeManager.expressionKey`|为 `a[0]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 0`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `0 + 1`，得到 `1`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `a[0] * 1`，得到 `a[0]`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `0 + a[0]`，得到 `a[0]`。|1|
|`main`|`OptimizeManager.expressionKey`|为 `a[1]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 1`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `1 + 1`，得到 `2`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `a[1] * 2`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `a[1] * 2` 生成表达式键 `mul/i32/i32 %v154,i32 2`，用于查找支配当前块的相同计算。|2|
|`main`|`OptimizeManager.fold`|尝试化简 `a[0] + (a[1] * 2)`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `a[0] + (a[1] * 2)` 生成表达式键 `add/i32/i32 %v145,i32 %v156`，用于查找支配当前块的相同计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `a[2]` 生成表达式键 `GEP/i32*/[3 x i32]* %v2,i32 2`，用于查找支配当前块的相同计算。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `2 + 1`，得到 `3`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `a[2] * 3`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `a[2] * 3` 生成表达式键 `mul/i32/i32 %v163,i32 3`，用于查找支配当前块的相同计算。|2|
|`main`|`OptimizeManager.fold`|尝试化简 `(a[0] + (a[1] * 2)) + (a[2] * 3)`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `(a[0] + (a[1] * 2)) + (a[2] * 3)` 生成表达式键 `add/i32/i32 %v157,i32 %v165`，用于查找支配当前块的相同计算。|2|
|`main`|`MemoryForwarding.run`|记录写入 `total = a[0]`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `total = a[0] + (a[1] * 2)`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `total = (a[0] + (a[1] * 2)) + (a[2] * 3)`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `total` 时，活跃集合 `{%v11, %v166, %v58}` 不含该槽 `%v88`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `total` 时，活跃集合 `{%v11, %v157, %v58, %v8}` 不含该槽 `%v88`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `total` 时，活跃集合 `{%v11, %v145, %v5, %v58, %v8}` 不含该槽 `%v88`，该次写入可删除。|1|
|`main`|`OptimizeManager.propagateMemory`|检查 `a[0]`，当前没有可直接替代该读取的值。|1|
|`main`|`OptimizeManager.propagateMemory`|检查 `a[1]`，当前没有可直接替代该读取的值。|1|
|`main`|`OptimizeManager.propagateMemory`|检查 `a[2]`，当前没有可直接替代该读取的值。|1|

[返回行号速查](#index)

<a id="L35"></a>

## L35　`i = i + 1;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 内存转发与覆盖写删除|`MemoryForwarding.run`|直接复用先前得到的 `i`，省去一次重复读取。本次读取与已有记录的地址和类型相同。两次访问都从 `i` 的基址偏移 0 字节，访问宽度为 4 字节。|[优205](compiler_trace.md#e205)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|`i + 1` 的值已在 L34 算出。先前的计算支配当前位置，复用其结果 `%v101`，删去本次重复计算。|[优208](compiler_trace.md#e208)|
|3|`main` · 小循环展开|`SmallLoopUnroll.run → SmallLoopUnroll.expand`|由初值、步长、比较测试计算次数。逐轮把计数值换为常量，复制循环体并重映射定义，最后直跳出口。|[优216](compiler_trace.md#e216)|
|4|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|原来在 `b_13` 将 `i + 1` 写入 `i`，现在改在 `b_10` 执行。|[优217](compiler_trace.md#e217)|
|5|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|常量折叠得到 `i = 1`。常量折叠得到 `i = 2`。常量折叠得到 `i = 3`。|[优219](compiler_trace.md#e219)|
|6|`main` · 死代码删除|`OptimizeManager.removeDead`|后续不再从 `i` 的局部槽取值，删除写槽指令。|[优220](compiler_trace.md#e220)|

优化后，后端没有单独翻译这一行。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|检查 `i`，当前没有可直接替代该读取的值。|1|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `i = i + 1`。|14|
|`main`|`OptimizeManager.fold`|尝试化简 `i + 1`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `i + 1` 生成表达式键 `add/i32/i32 %v105,i32 1`，用于查找支配当前块的相同计算。|1|
|`main`|`MemoryForwarding.run`|记录写入 `i = i + 1`，宽度 4 字节，相对基址偏移 0 字节。|11|
|`main`|`OptimizeManager.expressionKey`|为 `i + 1` 生成表达式键 `add/i32/i32 %v97,i32 1`，用于查找支配当前块的相同计算。|1|
|`main`|`MemoryForwarding.run`|记录写入 `i = 1`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `i = 2`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`MemoryForwarding.run`|记录写入 `i = 3`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `i` 时，活跃集合 `{%v11, %v166, %v58}` 不含该槽 `%v86`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `i` 时，活跃集合 `{%v11, %v157, %v58, %v8}` 不含该槽 `%v86`，该次写入可删除。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `i` 时，活跃集合 `{%v11, %v145, %v5, %v58, %v8}` 不含该槽 `%v86`，该次写入可删除。|1|

[返回行号速查](#index)

<a id="L36"></a>

## L36　`}`

语句块边界，无独立指令。

<a id="L37"></a>

## L37　`{`

语句块边界，无独立指令。

<a id="L38"></a>

## L38　`int result = p % 7;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 死代码删除|`OptimizeManager.removeDead`|`result` 不再需要独立的局部存储，删除对应的栈槽申请。后续不再从 `result` 的局部槽取值，删除写槽指令。|[优206](compiler_trace.md#e206)|
|2|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|原来在 `b_15` 读取 `p`，现在改在 `b_10` 执行。|[优217](compiler_trace.md#e217)|
|3|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `p` 时，已知该位置的值为 `20`，后续直接用这个值，删去这次读取。|[优218](compiler_trace.md#e218)|
|4|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|把 `20 % 7` 化简为 `6`，直接替换后续使用。|[优219](compiler_trace.md#e219)|

优化后，后端没有单独翻译这一行。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|检查 `p`，当前没有可直接替代该读取的值。|11|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `result = p % 7`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `p % 7`，本次保留原计算。|11|
|`main`|`OptimizeManager.expressionKey`|为 `p % 7` 生成表达式键 `srem/i32/i32 %v109,i32 7`，用于查找支配当前块的相同计算。|11|
|`main`|`MemoryForwarding.run`|记录写入 `result = p % 7`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `result` 时，活跃集合 `{%v0, %v109, %v11, %v110, %v31, %v58, %v88}` 不含该槽 `%v108`，该次写入可删除。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `20 % 7`，得到 `6`。|1|

[返回行号速查](#index)

<a id="L39"></a>

## L39　`total = total + result;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|直接复用先前得到的 `result`，省去一次重复读取。|[优203](compiler_trace.md#e203)|
|2|`main` · 死代码删除|`OptimizeManager.removeDead`|后续不再从 `total` 的局部槽取值，删除写槽指令。|[优206](compiler_trace.md#e206)|
|3|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|原来在 `b_15` 读取 `total`，现在改在 `b_10` 执行。|[优217](compiler_trace.md#e217)|
|4|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `total` 时，已知该位置的值为 `((0 + (a[0] * (0 + 1))) + (a[0 + 1] * ((0 + 1) + 1))) + (a[(0 + 1) + 1] * (((0 + 1) + 1) + 1))`，后续直接用这个值，删去这次读取。|[优218](compiler_trace.md#e218)|
|5|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|替换操作数后，当前计算变为 `((a[0] + (a[1] * 2)) + (a[2] * 3)) + 6`。|[优219](compiler_trace.md#e219)|
|6|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #8` `AluInstr`　读入 `(a[0] + (a[1] * 2)) + (a[2] * 3) (%v166)`，定义 `total (%v114)`。从指令后的 `total (%v114)`、`&text[0] (%v11)`、`result (%v58)` 逆推，指令前活跃 `&text[0] (%v11)`、`result (%v58)`、`(a[0] + (a[1] * 2)) + (a[2] * 3) (%v166)`。|[后264](compiler_trace.md#e264)|
|7|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`total (%v114)` 在本函数中被 1 条指令读取。与 8 个值冲突，包括 `&" total=" (%v135)`、`&" result=" (%v132)`、`&" q=" (%v129)` 等，完整列表见本条编号。该值在调用返回后仍需使用，只能选用保存寄存器。分配到 `$s0`。|[后265](compiler_trace.md#e265)|
|8|`main` · 算术与强度削弱|`BackEnd.emitInstruction → BackEnd.emitArithmetic`|`b_10 #8`　计算 `((a[0] + (a[1] * 2)) + (a[2] * 3)) + 6` 时，用 addiu 将常数直接加到寄存器的值上，结果放入 `$s0`。|[后292](compiler_trace.md#e292)|
|9|`main` · 算术与强度削弱|`BackEnd.emitConstantArithmetic`|将加减转为带符号立即数加法，立即数 6。|[后292](compiler_trace.md#e292)|
|10|`main` · 算术与强度削弱|`BackEnd.saveResult`|结果 `total` 留在 `$s0` 中，无须搬运。|[后292](compiler_trace.md#e292)|

**最终指令位置**　`M97 addiu`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|检查 `total`，当前没有可直接替代该读取的值。|11|
|`main`|`OptimizeManager.propagateMemory`|更新当前基本块的已知值表，登记 `total = total + result`。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `total + result`，本次保留原计算。|11|
|`main`|`OptimizeManager.expressionKey`|为 `total + result` 生成表达式键 `add/i32/i32 %v110,i32 %v112`，用于查找支配当前块的相同计算。|11|
|`main`|`MemoryForwarding.run`|记录写入 `total = total + result`，宽度 4 字节，相对基址偏移 0 字节。|1|
|`main`|`OptimizeManager.removeDead`|逆扫到写入 `total` 时，活跃集合 `{%v0, %v109, %v11, %v114, %v31, %v58}` 不含该槽 `%v88`，该次写入可删除。|1|
|`main`|`OptimizeManager.fold`|尝试化简 `((a[0] + (a[1] * 2)) + (a[2] * 3)) + 6`，本次保留原计算。|2|
|`main`|`OptimizeManager.expressionKey`|为 `((a[0] + (a[1] * 2)) + (a[2] * 3)) + 6` 生成表达式键 `add/i32/i32 %v166,i32 6`，用于查找支配当前块的相同计算。|2|

[返回行号速查](#index)

<a id="L40"></a>

## L40　`}`

语句块边界，无独立指令。

<a id="L41"></a>

## L41　`printf("%s %c p=%d q=%d result=%d total=%d\n",`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|替换参数后，改为输出整数 `total`。|[优203](compiler_trace.md#e203)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|替换参数后，改为从 `text[0]` 开始输出字符串。|[优204](compiler_trace.md#e204)|
|3|`main` · 内存转发与覆盖写删除|`MemoryForwarding.run`|替换参数后，改为输出整数 `p`。|[优205](compiler_trace.md#e205)|
|4|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|原来在 `b_15` 从 `text[0]` 开始输出字符串，现在改在 `b_10` 执行。原来在 `b_15` 从 `" "` 开始输出字符串，现在改在 `b_10` 执行。原来在 `b_15` 输出字符码为 `tag` 的字符，现在改在 `b_10` 执行。原来在 `b_15` 从 `" p="` 开始输出字符串，现在改在 `b_10` 执行。原来在 `b_15` 输出整数 `p`，现在改在 `b_10` 执行。原来在 `b_15` 从 `" q="` 开始输出字符串，现在改在 `b_10` 执行。原来在 `b_15` 输出整数 `q`，现在改在 `b_10` 执行。原来在 `b_15` 从 `" result="` 开始输出字符串，现在改在 `b_10` 执行。原来在 `b_15` 输出整数 `result`，现在改在 `b_10` 执行。原来在 `b_15` 从 `" total="` 开始输出字符串，现在改在 `b_10` 执行。原来在 `b_15` 输出整数 `total`，现在改在 `b_10` 执行。原来在 `b_15` 从 `"\n"` 开始输出字符串，现在改在 `b_10` 执行。|[优217](compiler_trace.md#e217)|
|5|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|替换参数后，改为输出字符码为 `65` 的字符。替换参数后，改为输出整数 `20`。替换参数后，改为输出整数 `11`。|[优218](compiler_trace.md#e218)|
|6|模块 · 全局数据与字符串|`BackEnd.emitString → BackEnd.emitData`|把 `" "` 放在数据段内偏移 8 字节处，使用标签 `s_0` 定位。按字节存放字符并在末尾补零。|[后223](compiler_trace.md#e223)|
|7|模块 · 全局数据与字符串|`BackEnd.emitString → BackEnd.emitData`|把 `" p="` 放在数据段内偏移 10 字节处，使用标签 `s_1` 定位。按字节存放字符并在末尾补零。|[后224](compiler_trace.md#e224)|
|8|模块 · 全局数据与字符串|`BackEnd.emitString → BackEnd.emitData`|把 `" q="` 放在数据段内偏移 14 字节处，使用标签 `s_2` 定位。按字节存放字符并在末尾补零。|[后225](compiler_trace.md#e225)|
|9|模块 · 全局数据与字符串|`BackEnd.emitString → BackEnd.emitData`|把 `" result="` 放在数据段内偏移 18 字节处，使用标签 `s_3` 定位。按字节存放字符并在末尾补零。|[后226](compiler_trace.md#e226)|
|10|模块 · 全局数据与字符串|`BackEnd.emitString → BackEnd.emitData`|把 `" total="` 放在数据段内偏移 27 字节处，使用标签 `s_4` 定位。按字节存放字符并在末尾补零。|[后227](compiler_trace.md#e227)|
|11|模块 · 全局数据与字符串|`BackEnd.emitString → BackEnd.emitData`|把 `"\n"` 放在数据段内偏移 35 字节处，使用标签 `s_5` 定位。按字节存放字符并在末尾补零。|[后228](compiler_trace.md#e228)|
|12|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #27` `PrintStrInstr`　读入 `&"\n" (%v138)`，没有新定义。从指令后的 ∅ 逆推，指令前活跃 `&"\n" (%v138)`。|[后264](compiler_trace.md#e264)|
|13|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #26` `GepInstr`　读入 ∅，定义 `&"\n" (%v138)`。从指令后的 `&"\n" (%v138)` 逆推，指令前活跃 ∅。|[后264](compiler_trace.md#e264)|
|14|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #25` `PrintIntInstr`　读入 `total (%v114)`，没有新定义。从指令后的 ∅ 逆推，指令前活跃 `total (%v114)`。|[后264](compiler_trace.md#e264)|
|15|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #24` `PrintStrInstr`　读入 `&" total=" (%v135)`，没有新定义。从指令后的 `total (%v114)` 逆推，指令前活跃 `total (%v114)`、`&" total=" (%v135)`。|[后264](compiler_trace.md#e264)|
|16|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #23` `GepInstr`　读入 ∅，定义 `&" total=" (%v135)`。从指令后的 `total (%v114)`、`&" total=" (%v135)` 逆推，指令前活跃 `total (%v114)`。|[后264](compiler_trace.md#e264)|
|17|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #22` `PrintIntInstr`　读入 `result (%v120)`，没有新定义。从指令后的 `total (%v114)` 逆推，指令前活跃 `total (%v114)`、`result (%v120)`。|[后264](compiler_trace.md#e264)|
|18|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #21` `PrintStrInstr`　读入 `&" result=" (%v132)`，没有新定义。从指令后的 `total (%v114)`、`result (%v120)` 逆推，指令前活跃 `total (%v114)`、`result (%v120)`、`&" result=" (%v132)`。|[后264](compiler_trace.md#e264)|
|19|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #20` `GepInstr`　读入 ∅，定义 `&" result=" (%v132)`。从指令后的 `total (%v114)`、`result (%v120)`、`&" result=" (%v132)` 逆推，指令前活跃 `total (%v114)`、`result (%v120)`。|[后264](compiler_trace.md#e264)|
|20|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #19` `PrintIntInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `total (%v114)`、`result (%v120)`。|[后264](compiler_trace.md#e264)|
|21|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #18` `PrintStrInstr`　读入 `&" q=" (%v129)`，没有新定义。从指令后的 `total (%v114)`、`result (%v120)` 逆推，指令前活跃 `total (%v114)`、`result (%v120)`、`&" q=" (%v129)`。|[后264](compiler_trace.md#e264)|
|22|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #17` `GepInstr`　读入 ∅，定义 `&" q=" (%v129)`。从指令后的 `total (%v114)`、`result (%v120)`、`&" q=" (%v129)` 逆推，指令前活跃 `total (%v114)`、`result (%v120)`。|[后264](compiler_trace.md#e264)|
|23|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #16` `PrintIntInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `total (%v114)`、`result (%v120)`。|[后264](compiler_trace.md#e264)|
|24|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #15` `PrintStrInstr`　读入 `&" p=" (%v126)`，没有新定义。从指令后的 `total (%v114)`、`result (%v120)` 逆推，指令前活跃 `total (%v114)`、`result (%v120)`、`&" p=" (%v126)`。|[后264](compiler_trace.md#e264)|
|25|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #14` `GepInstr`　读入 ∅，定义 `&" p=" (%v126)`。从指令后的 `total (%v114)`、`result (%v120)`、`&" p=" (%v126)` 逆推，指令前活跃 `total (%v114)`、`result (%v120)`。|[后264](compiler_trace.md#e264)|
|26|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #13` `PrintCharInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 `total (%v114)`、`result (%v120)`。|[后264](compiler_trace.md#e264)|
|27|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #12` `PrintStrInstr`　读入 `&" " (%v123)`，没有新定义。从指令后的 `total (%v114)`、`result (%v120)` 逆推，指令前活跃 `total (%v114)`、`result (%v120)`、`&" " (%v123)`。|[后264](compiler_trace.md#e264)|
|28|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #11` `GepInstr`　读入 ∅，定义 `&" " (%v123)`。从指令后的 `total (%v114)`、`result (%v120)`、`&" " (%v123)` 逆推，指令前活跃 `total (%v114)`、`result (%v120)`。|[后264](compiler_trace.md#e264)|
|29|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #10` `PrintStrInstr`　读入 `&text[0] (%v11)`，没有新定义。从指令后的 `total (%v114)`、`result (%v120)` 逆推，指令前活跃 `total (%v114)`、`result (%v120)`、`&text[0] (%v11)`。|[后264](compiler_trace.md#e264)|
|30|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&" " (%v123)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|31|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&" p=" (%v126)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|32|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&" q=" (%v129)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|33|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&" result=" (%v132)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|34|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&" total=" (%v135)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|35|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.staticAddress`|`&"\n" (%v138)` 可用固定基址和常量位移重算，不单独占用寄存器。|[后265](compiler_trace.md#e265)|
|36|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintStrInstr("\n")` 处，没有需要跨调用保存的寄存器值。|[后265](compiler_trace.md#e265)|
|37|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintIntInstr(total)` 处，没有需要跨调用保存的寄存器值。|[后265](compiler_trace.md#e265)|
|38|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintStrInstr(" total=")` 处，下列值在返回后仍需使用。`total (%v114)` 用 `$s0`。|[后265](compiler_trace.md#e265)|
|39|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintIntInstr(result)` 处，下列值在返回后仍需使用。`total (%v114)` 用 `$s0`。|[后265](compiler_trace.md#e265)|
|40|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintStrInstr(" result=")` 处，下列值在返回后仍需使用。`total (%v114)` 用 `$s0`、`result (%v120)` 用 `$s1`。|[后265](compiler_trace.md#e265)|
|41|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintIntInstr(11)` 处，下列值在返回后仍需使用。`total (%v114)` 用 `$s0`、`result (%v120)` 用 `$s1`。|[后265](compiler_trace.md#e265)|
|42|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintStrInstr(" q=")` 处，下列值在返回后仍需使用。`total (%v114)` 用 `$s0`、`result (%v120)` 用 `$s1`。|[后265](compiler_trace.md#e265)|
|43|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintIntInstr(20)` 处，下列值在返回后仍需使用。`total (%v114)` 用 `$s0`、`result (%v120)` 用 `$s1`。|[后265](compiler_trace.md#e265)|
|44|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintStrInstr(" p=")` 处，下列值在返回后仍需使用。`total (%v114)` 用 `$s0`、`result (%v120)` 用 `$s1`。|[后265](compiler_trace.md#e265)|
|45|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintCharInstr(65)` 处，下列值在返回后仍需使用。`total (%v114)` 用 `$s0`、`result (%v120)` 用 `$s1`。|[后265](compiler_trace.md#e265)|
|46|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintStrInstr(" ")` 处，下列值在返回后仍需使用。`total (%v114)` 用 `$s0`、`result (%v120)` 用 `$s1`。|[后265](compiler_trace.md#e265)|
|47|`main` · 寄存器分配与跨调用保护|`RegisterAllocator 构造方法`|在 `PrintStrInstr(text[0])` 处，下列值在返回后仍需使用。`total (%v114)` 用 `$s0`、`result (%v120)` 用 `$s1`。|[后265](compiler_trace.md#e265)|
|48|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #10`　用 `$a0` 传入字符串 `text[0]` 的地址并输出，执行 `jal __sysy_put_string` 调用运行库。|[后294](compiler_trace.md#e294)|
|49|`main` · 输入输出|`BackEnd.loadValue`|将 `text[0]` 的地址（`$sp + 28`）装入 `$a0`。|[后294](compiler_trace.md#e294)|
|50|`main` · 输入输出|`MipsRuntime.call`|登记所需的运行库例程，并用 `jal` 跳转到 __sysy_put_string。|[后294](compiler_trace.md#e294)|
|51|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_10 #11`　字符串 `" "` 的地址已确定为 `s_0`，传参时直接取址。|[后295](compiler_trace.md#e295)|
|52|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #12`　用 `$a0` 传入字符串 `" "` 的地址并输出，执行 `li $v0, 4` 后用 `syscall` 完成输出。|[后296](compiler_trace.md#e296)|
|53|`main` · 输入输出|`BackEnd.loadValue`|将 `" "` 的地址（`s_0`）装入 `$a0`。|[后296](compiler_trace.md#e296)|
|54|`main` · 输入输出|`BackEnd.asciiString`|确认字符串全部为 ASCII，输出时可直接用 4 号系统调用。|[后296](compiler_trace.md#e296)|
|55|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #13`　用 `$a0` 传入并输出字符 `65`，执行 `jal __sysy_put_char` 调用运行库。|[后297](compiler_trace.md#e297)|
|56|`main` · 输入输出|`BackEnd.loadValue`|将立即数 `65` 装入 `$a0`。|[后297](compiler_trace.md#e297)|
|57|`main` · 输入输出|`MipsRuntime.call`|登记所需的运行库例程，并用 `jal` 跳转到 __sysy_put_char。|[后297](compiler_trace.md#e297)|
|58|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_10 #14`　字符串 `" p="` 的地址已确定为 `s_1`，传参时直接取址。|[后298](compiler_trace.md#e298)|
|59|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #15`　用 `$a0` 传入字符串 `" p="` 的地址并输出，执行 `li $v0, 4` 后用 `syscall` 完成输出。|[后299](compiler_trace.md#e299)|
|60|`main` · 输入输出|`BackEnd.loadValue`|将 `" p="` 的地址（`s_1`）装入 `$a0`。|[后299](compiler_trace.md#e299)|
|61|`main` · 输入输出|`BackEnd.asciiString`|确认字符串全部为 ASCII，输出时可直接用 4 号系统调用。|[后299](compiler_trace.md#e299)|
|62|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #16`　用 `$a0` 传入并输出整数 `20`，执行 `li $v0, 1` 后用 `syscall` 完成输出。|[后300](compiler_trace.md#e300)|
|63|`main` · 输入输出|`BackEnd.loadValue`|将立即数 `20` 装入 `$a0`。|[后300](compiler_trace.md#e300)|
|64|`main` · 输入输出|`MipsRuntime.call`|将 `$v0` 设为 1，使用 `syscall` 输出整数。|[后300](compiler_trace.md#e300)|
|65|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_10 #17`　字符串 `" q="` 的地址已确定为 `s_2`，传参时直接取址。|[后301](compiler_trace.md#e301)|
|66|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #18`　用 `$a0` 传入字符串 `" q="` 的地址并输出，执行 `li $v0, 4` 后用 `syscall` 完成输出。|[后302](compiler_trace.md#e302)|
|67|`main` · 输入输出|`BackEnd.loadValue`|将 `" q="` 的地址（`s_2`）装入 `$a0`。|[后302](compiler_trace.md#e302)|
|68|`main` · 输入输出|`BackEnd.asciiString`|确认字符串全部为 ASCII，输出时可直接用 4 号系统调用。|[后302](compiler_trace.md#e302)|
|69|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #19`　用 `$a0` 传入并输出整数 `11`，执行 `li $v0, 1` 后用 `syscall` 完成输出。|[后303](compiler_trace.md#e303)|
|70|`main` · 输入输出|`BackEnd.loadValue`|将立即数 `11` 装入 `$a0`。|[后303](compiler_trace.md#e303)|
|71|`main` · 输入输出|`MipsRuntime.call`|将 `$v0` 设为 1，使用 `syscall` 输出整数。|[后303](compiler_trace.md#e303)|
|72|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_10 #20`　字符串 `" result="` 的地址已确定为 `s_3`，传参时直接取址。|[后304](compiler_trace.md#e304)|
|73|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #21`　用 `$a0` 传入字符串 `" result="` 的地址并输出，执行 `li $v0, 4` 后用 `syscall` 完成输出。|[后305](compiler_trace.md#e305)|
|74|`main` · 输入输出|`BackEnd.loadValue`|将 `" result="` 的地址（`s_3`）装入 `$a0`。|[后305](compiler_trace.md#e305)|
|75|`main` · 输入输出|`BackEnd.asciiString`|确认字符串全部为 ASCII，输出时可直接用 4 号系统调用。|[后305](compiler_trace.md#e305)|
|76|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #22`　用 `$a0` 传入并输出整数 `result`，执行 `li $v0, 1` 后用 `syscall` 完成输出。|[后306](compiler_trace.md#e306)|
|77|`main` · 输入输出|`BackEnd.loadValue`|取 `result`，从 `$s1` 装入 `$a0`。|[后306](compiler_trace.md#e306)|
|78|`main` · 输入输出|`MipsRuntime.call`|将 `$v0` 设为 1，使用 `syscall` 输出整数。|[后306](compiler_trace.md#e306)|
|79|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_10 #23`　字符串 `" total="` 的地址已确定为 `s_4`，传参时直接取址。|[后307](compiler_trace.md#e307)|
|80|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #24`　用 `$a0` 传入字符串 `" total="` 的地址并输出，执行 `li $v0, 4` 后用 `syscall` 完成输出。|[后308](compiler_trace.md#e308)|
|81|`main` · 输入输出|`BackEnd.loadValue`|将 `" total="` 的地址（`s_4`）装入 `$a0`。|[后308](compiler_trace.md#e308)|
|82|`main` · 输入输出|`BackEnd.asciiString`|确认字符串全部为 ASCII，输出时可直接用 4 号系统调用。|[后308](compiler_trace.md#e308)|
|83|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #25`　用 `$a0` 传入并输出整数 `total`，执行 `li $v0, 1` 后用 `syscall` 完成输出。|[后309](compiler_trace.md#e309)|
|84|`main` · 输入输出|`BackEnd.loadValue`|取 `total`，从 `$s0` 装入 `$a0`。|[后309](compiler_trace.md#e309)|
|85|`main` · 输入输出|`MipsRuntime.call`|将 `$v0` 设为 1，使用 `syscall` 输出整数。|[后309](compiler_trace.md#e309)|
|86|`main` · 数组寻址|`BackEnd.emitInstruction → BackEnd.emitAddress`|`b_10 #26`　字符串 `"\n"` 的地址已确定为 `s_5`，传参时直接取址。|[后310](compiler_trace.md#e310)|
|87|`main` · 输入输出|`BackEnd.emitInstruction → BackEnd.emitBuiltin`|`b_10 #27`　用 `$a0` 传入字符串 `"\n"` 的地址并输出，执行 `li $v0, 4` 后用 `syscall` 完成输出。|[后311](compiler_trace.md#e311)|
|88|`main` · 输入输出|`BackEnd.loadValue`|将 `"\n"` 的地址（`s_5`）装入 `$a0`。|[后311](compiler_trace.md#e311)|
|89|`main` · 输入输出|`BackEnd.asciiString`|确认字符串全部为 ASCII，输出时可直接用 4 号系统调用。|[后311](compiler_trace.md#e311)|
|90|模块 · 汇编整理|`BackEnd.lowerModule`|清理延迟槽，删去本行跳转后面的 2 条 `nop`。|[后326](compiler_trace.md#e326)|

**最终指令位置**　`M98 addiu`、`M99 jal`、`M100 addiu`、`M101 li`、`M102 syscall`、`M103 li`、`M104 jal`、`M105 addiu`、`M106 li`、`M107 syscall`、`M108 li`、`M109 li`、`M110 syscall`、`M111 addiu`、`M112 li`、`M113 syscall`、`M114 li`、`M115 li`、`M116 syscall`、`M117 addiu`、`M118 li`、`M119 syscall`、`M120 move`、`M121 li`、`M122 syscall`、`M123 addiu`、`M124 li`、`M125 syscall`、`M126 move`、`M127 li`、`M128 syscall`、`M129 addiu`、`M130 li`、`M131 syscall`。

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.expressionKey`|为 `" "` 生成表达式键 `GEP/i8*/[2 x i8]* @s_0,i32 0`，用于查找支配当前块的相同计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `" p="` 生成表达式键 `GEP/i8*/[4 x i8]* @s_1,i32 0`，用于查找支配当前块的相同计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `" q="` 生成表达式键 `GEP/i8*/[4 x i8]* @s_2,i32 0`，用于查找支配当前块的相同计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `" result="` 生成表达式键 `GEP/i8*/[9 x i8]* @s_3,i32 0`，用于查找支配当前块的相同计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `" total="` 生成表达式键 `GEP/i8*/[8 x i8]* @s_4,i32 0`，用于查找支配当前块的相同计算。|13|
|`main`|`OptimizeManager.expressionKey`|为 `"\n"` 生成表达式键 `GEP/i8*/[2 x i8]* @s_5,i32 0`，用于查找支配当前块的相同计算。|13|

[返回行号速查](#index)

<a id="L42"></a>

## L42　`text, tag, p, q, result, total);`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|直接复用先前得到的 `total`，省去一次重复读取。|[优203](compiler_trace.md#e203)|
|2|`main` · 常量折叠与公共子表达式|`OptimizeManager.foldAndNumber`|`text[0]` 的地址已在 L17 算出。先前的计算支配当前位置，复用其结果 `%v11`，删去本次重复计算。|[优204](compiler_trace.md#e204)|
|3|`main` · 内存转发与覆盖写删除|`MemoryForwarding.run`|直接复用先前得到的 `p`，省去一次重复读取。本次读取与已有记录的地址和类型相同。两次访问都从 `p` 的基址偏移 0 字节，访问宽度为 4 字节。|[优205](compiler_trace.md#e205)|
|4|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|原来在 `b_15` 读取 `tag`，现在改在 `b_10` 执行。|[优217](compiler_trace.md#e217)|
|5|`main` · 标量传播与重复读取|`OptimizeManager.propagateMemory`|读取 `tag` 时，已知该位置的值为 `65`，后续直接用这个值，删去这次读取。读取 `q` 时，已知该位置的值为 `11`，后续直接用这个值，删去这次读取。|[优218](compiler_trace.md#e218)|
|6|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #9` `LoadInstr`　读入 `result (%v58)`，定义 `result (%v120)`。从指令后的 `total (%v114)`、`result (%v120)`、`&text[0] (%v11)` 逆推，指令前活跃 `total (%v114)`、`&text[0] (%v11)`、`result (%v58)`。|[后264](compiler_trace.md#e264)|
|7|`main` · 寄存器分配与跨调用保护|`RegisterAllocator.color`|`result (%v120)` 在本函数中被 1 条指令读取。与 6 个值冲突，包括 `&" result=" (%v132)`、`&" q=" (%v129)`、`&" p=" (%v126)` 等，完整列表见本条编号。该值在调用返回后仍需使用，只能选用保存寄存器。分配到 `$s1`。|[后265](compiler_trace.md#e265)|
|8|`main` · 访存与标量读写|`BackEnd.emitInstruction → BackEnd.accessMemory`|`b_10 #9`　直接使用 `$s1` 中 `result` 的值，省去寄存器复制和栈访存。|[后293](compiler_trace.md#e293)|
|9|`main` · 访存与标量读写|`BackEnd.saveResult`|结果 `result` 留在 `$s1` 中，无须搬运。|[后293](compiler_trace.md#e293)|

**优化检查明细**　次数表示编译器作出相同判断的次数。

|所在函数|编译器方法|本行检查结果|次数|
|---|---|---|---:|
|`main`|`OptimizeManager.propagateMemory`|检查 `tag`，当前没有可直接替代该读取的值。|11|
|`main`|`OptimizeManager.propagateMemory`|检查 `p`，当前没有可直接替代该读取的值。|1|
|`main`|`OptimizeManager.propagateMemory`|检查 `q`，当前没有可直接替代该读取的值。|11|
|`main`|`OptimizeManager.propagateMemory`|检查 `result`，当前没有可直接替代该读取的值。|13|
|`main`|`OptimizeManager.expressionKey`|为 `text[0]` 生成表达式键 `GEP/i8*/[3 x i8]* %v10,i32 0`，用于查找支配当前块的相同计算。|1|

[返回行号速查](#index)

<a id="L43"></a>

## L43　`return 0;`

|顺序|处理位置|编译器方法|本行具体做了什么|核对|
|---:|---|---|---|---|
|1|`main` · 控制流简化|`OptimizeManager.simplifyControlFlow`|原来在 `b_15` 返回 `0`，现在改在 `b_10` 执行。|[优217](compiler_trace.md#e217)|
|2|`main` · 控制流与活跃变量|`LiveAnalysis.uses / LiveAnalysis.definition → RegisterAllocator 构造方法`|`b_10 #28` `ReturnInstr`　没有需要跟踪的读入值或新定义，活跃集合保持为 ∅。|[后264](compiler_trace.md#e264)|
|3|`main` · 返回值与跳转|`BackEnd.emitInstruction`|`b_10 #28`　把返回常量 `0` 装入 `$v0`。跳到统一出口。|[后312](compiler_trace.md#e312)|
|4|`main` · 返回值与跳转|`BackEnd.loadValue`|将立即数 `0` 装入 `$v0`。|[后312](compiler_trace.md#e312)|
|5|`main` · 函数尾声与寄存器恢复|`BackEnd.emitFunction`|各返回路径汇合到统一出口。从栈帧恢复入口时保存的寄存器旧值（`36($sp)` → `$s0`、`40($sp)` → `$s1`）。本函数发出 3 条 `jal` 或 `jalr`，用 `44($sp)` 保存和恢复 `$ra`。最后把 `$sp` 加回 48 字节，用 `jr $ra` 返回。|[后319](compiler_trace.md#e319)|
|6|模块 · 汇编整理|`BackEnd.lowerModule`|清理延迟槽，删去本行跳转后面的 1 条 `nop`。|[后326](compiler_trace.md#e326)|

**最终指令位置**　`M132 li`、`M133 j`。

[返回行号速查](#index)

<a id="L44"></a>

## L44　`}`

语句块边界，无独立指令。
