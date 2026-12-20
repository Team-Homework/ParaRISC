# 三发射下的 Local、XOR、Gshare、Tournament 与 RAS 对比

**建议保留高位 Gshare 2 作为候选，主线仍使用 Local 1。** 在十组整机中，只有高位 Gshare 2 同时提高了 IPC 并缩小了面积。相比默认配置，六项 IPC 几何平均提高 **0.424%**，含 SRAM 面积减少 **48.916 μm²**，估算 Fmax 从 544.68 降至 **537.82 MHz**。在 500 MHz 下，最差 setup 余量仍有 140.64 ps。

如果只追求更高的课程 IPC，直接把[局部历史长度](../../src/pararisc/Generate.scala#L66)设为 `--history-bits 2` 即可。Local 2 与 Local 2 + RAS 8 并列第一，前者少用 102.876 μm²。若按各自的估算 Fmax 运行，并假定外存延迟一直是 10 拍，默认 Local 1 的估算吞吐量最高，为 610.71 MIPS。

## 十组整机结果

2026-12-20，在临时目录中从 `main` 的 `76b4c9a` 工作树分别生成十组整机。**每组都通过 19/19 项正确性测试和 6/6 项性能测试。** IPC 来自 Verilator 整机仿真，面积与频率取课程 `MODE=opt` 下的 Yosys/ABC 综合和 OpenSTA 静态时序分析结果。IPC 变化以 Local 1 为对照，按未舍入值计算。MIPS 取 IPC 几何平均乘以估算 Fmax（MHz）。

| 方案 | IPC 几何平均 | IPC 变化 | 总面积（μm²） | Fmax（MHz） | 500 MHz 余量（ps） | 估算 MIPS | 重定向次数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Local 1 | 1.12122587 | 对照 | 17,068.894 | 544.68 | +164.92 | 610.71 | 11,410 |
| Local 2 | 1.12955073 | +0.742% | 17,153.254 | 523.25 | +89.34 | 591.04 | 11,525 |
| Local XOR 1 | 1.12164289 | +0.037% | 17,108.362 | 481.66 | −76.05 | 540.25 | 11,406 |
| Local XOR 2 低位 | 1.12346536 | +0.200% | 17,133.236 | 542.95 | +158.20 | 609.98 | 12,196 |
| Local XOR 2 高位 | 1.12846584 | +0.646% | 17,145.702 | 517.96 | +69.36 | 584.50 | 11,537 |
| Gshare 2 低位 | 1.10748556 | −1.225% | 16,979.038 | 533.33 | +125.37 | 590.66 | 12,825 |
| Gshare 2 高位 | 1.12598016 | +0.424% | 17,019.978 | 537.82 | +140.64 | 605.57 | 11,369 |
| Tournament | 1.12423977 | +0.269% | 17,540.951 | 533.33 | +125.92 | 599.59 | 11,425 |
| Local 1 + RAS 8 | 1.12122587 | +0.000% | 17,186.496 | 516.39 | +63.63 | 578.99 | 11,410 |
| Local 2 + RAS 8 | 1.12955073 | +0.742% | 17,256.130 | 537.82 | +141.38 | 607.49 | 11,525 |

十组都满足[课程阶段三](../../README-ZH.md#评分标准与时间安排)的三项门槛，面积不超过 36,000 μm²，IPC 至少为 1.0985，频率至少为 300 MHz。只有 Local XOR 1 未达到 500 MHz 加分线。它只让 `median` 少跑了 16 拍，其余五项周期不变，Fmax 却降至 481.66 MHz。其余九组在本地测量中处于同一分档。

## 预测与训练方式

[现有预测器](../../src/pararisc/fetch/MultiPredictor.scala#L28)为每个取指位置组合查表，每张方向表有 256 个 2 位饱和计数器，复位到弱不跳转。局部历史表按 `PC[7:2]` 索引，共 64 项。各组共用 32 项 BTB，JAL 和条件分支的目标在 I-cache 回填时计算。下表用 `P = PC[9:2]` 表示方向表的 8 位字地址索引，`L` 和 `G` 分别表示局部历史和全局历史，名称中的 1、2 表示历史位数。

| 方案 | 方向表索引或选择方法 |
| --- | --- |
| Local 1、Local 2 | 分别拼接 `Cat(PC[8:2], L)` 和 `Cat(PC[7:2], L)` |
| Local XOR 1、Local XOR 2 低位 | `P ^ L`，历史影响最低一位或两位 |
| Local XOR 2 高位 | `P ^ (L << 6)`，保留低六位 |
| Gshare 2 低位、高位 | 分别使用 `P ^ G` 和 `P ^ (G << 6)`，两条候选指令读取同一个 G |
| Tournament | Local 1 和 `P ^ G` 的 1 位 Gshare 分别查表，用 `PC[7:2]` 索引选择器 |
| Local 1 / 2 + RAS 8 | 沿用对应的 Local 方向表，额外用 8 项栈预测返回地址 |

[取指包与训练口](../../src/pararisc/fetch/FetchTypes.scala#L44)只传两位历史。预测读取时钟沿前的状态，预测时的历史随指令进入 ROB。[退休训练口](../../src/pararisc/Core.scala#L433)每拍最多接收一条条件分支或 JALR，两条同时退休时较老者优先。条件分支用随包历史定位原计数器，再把真实方向移入当前历史。基线六项共退休 59,530 条条件分支，其中 582 条未拿到训练口。Gshare 的全局历史也只包含拿到训练口的条件分支。

## 哪些程序决定了排名

六项合计有 59,530 条条件分支，以退休时的预测下一 PC 是否正确为准。高位 Gshare 2 的准确率最高，为 80.954%，Local 1 和 Local 2 分别为 80.885% 和 80.692%。各组另外都有 31 次 JALR 误预测，JAL 全部预测正确。表中的重定向次数包含这三类控制流指令的误预测。

`median` 对高位 Gshare 2 的贡献最大。与 Local 1 相比，它少了 48 次条件分支误预测，节省 219 拍。`qsort` 和 `rsort` 分别节省 125 和 9 拍，`multiply` 和 `towers` 合计多跑 45 拍。六项合计节省 **308 拍**，重定向从 11,410 次降到 11,369 次。

Local 2 的主要收益来自 `towers`。PC `0x2d0` 处的误预测从 49 次降至 20 次，整个程序少跑 215 拍，IPC 提高 4.343%。`qsort` 多跑 665 拍，IPC 只下降 0.459%。六项程序在几何平均中各自等权，因此 Local 2 即使合计多用 409 拍，IPC 几何平均仍比基线高 0.742%。

### 六项周期与 IPC

每列对应一个 `perf_*` 用例。动态指令数来自各自的 `metrics.json`，逐项 IPC 按指令数除以周期数计算，再对六个未舍入的比值取几何平均。

| 周期 | median | multiply | qsort | rsort | towers | vvadd | 合计 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 动态指令数 | 6,961 | 21,722 | 139,900 | 195,719 | 5,278 | 4,524 | 374,104 |
| Local 1 | 7,179 | 17,273 | 144,140 | 141,995 | 5,166 | 3,795 | 319,548 |
| Local 2 | 7,125 | 17,252 | 144,805 | 142,021 | 4,951 | 3,803 | 319,957 |
| Local XOR 1 | 7,163 | 17,273 | 144,140 | 141,995 | 5,166 | 3,795 | 319,532 |
| Local XOR 2 低位 | 7,187 | 17,252 | 148,286 | 142,020 | 4,951 | 3,803 | 323,499 |
| Local XOR 2 高位 | 7,166 | 17,252 | 144,809 | 142,021 | 4,951 | 3,803 | 320,002 |
| Gshare 2 低位 | 7,312 | 17,289 | 151,407 | 141,983 | 5,195 | 3,795 | 326,981 |
| Gshare 2 高位 | 6,960 | 17,289 | 144,015 | 141,986 | 5,195 | 3,795 | 319,240 |
| Tournament | 7,071 | 17,229 | 144,364 | 142,002 | 5,166 | 3,795 | 319,627 |
| Local 1 + RAS 8 | 7,179 | 17,273 | 144,140 | 141,995 | 5,166 | 3,795 | 319,548 |
| Local 2 + RAS 8 | 7,125 | 17,252 | 144,805 | 142,021 | 4,951 | 3,803 | 319,957 |

| IPC | median | multiply | qsort | rsort | towers | vvadd |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Local 1 | 0.969634 | 1.257570 | 0.970584 | 1.378351 | 1.021680 | 1.192095 |
| Local 2 | 0.976982 | 1.259100 | 0.966127 | 1.378099 | 1.066047 | 1.189587 |
| Local XOR 1 | 0.971800 | 1.257570 | 0.970584 | 1.378351 | 1.021680 | 1.192095 |
| Local XOR 2 低位 | 0.968554 | 1.259100 | 0.943447 | 1.378109 | 1.066047 | 1.189587 |
| Local XOR 2 高位 | 0.971393 | 1.259100 | 0.966100 | 1.378099 | 1.066047 | 1.189587 |
| Gshare 2 低位 | 0.951997 | 1.256406 | 0.924000 | 1.378468 | 1.015977 | 1.192095 |
| Gshare 2 高位 | 1.000144 | 1.256406 | 0.971427 | 1.378439 | 1.015977 | 1.192095 |
| Tournament | 0.984444 | 1.260781 | 0.969078 | 1.378283 | 1.021680 | 1.192095 |
| Local 1 + RAS 8 | 0.969634 | 1.257570 | 0.970584 | 1.378351 | 1.021680 | 1.192095 |
| Local 2 + RAS 8 | 0.976982 | 1.259100 | 0.966127 | 1.378099 | 1.066047 | 1.189587 |

### 为什么把 XOR 移到高位

`qsort` 中相邻的 `0x174` 与 `0x178` 两条分支，字地址低 8 位分别为 `0x5d` 和 `0x5e`。异或低两位时，两者都能写到 92 至 95 号计数器。以 Local XOR 2 的 94 号计数器为例，前者训练了 2,437 次跳转、763 次不跳转，后者训练了 217 次跳转、2,811 次不跳转。两条分支把同一计数器推向了相反方向。

把历史移到高两位后，两个 PC 的低六位分别保持为 29 和 30，访问的计数器不再重叠。下表中，共用项数按实际训练索引统计，误预测按退休时预测下一 PC 与实际下一 PC 不符统计，包含未获得训练口的指令。

| 方案 | 共用项数 | `0x174` 误预测 | `0x178` 误预测 | `qsort` 周期 |
| --- | ---: | ---: | ---: | ---: |
| Local 1 | 0 | 3,767 | 344 | 144,140 |
| Local 2 | 0 | 3,814 | 348 | 144,805 |
| Local XOR 2 低位 | 4 | 4,074 | 742 | 148,286 |
| Local XOR 2 高位 | 0 | 3,814 | 348 | 144,809 |
| Gshare 2 低位 | 4 | 4,287 | 1,121 | 151,407 |
| Gshare 2 高位 | 0 | 3,770 | 330 | 144,015 |

从低位换到高位，Local XOR 2 和 Gshare 2 分别少跑 3,477 和 7,392 拍。索引变化还会改变其他 PC 的冲突和取指时机，无法把全部周期差都归给这两条指令。

### Tournament 的第二张方向表值多少

取指包的两位历史分别记录局部历史和全局历史。两张方向表同时训练，另有 64 个 2 位选择计数器，初始偏向 Local。退休时按预测时的索引读出两个计数器，在更新前比较方向。只有方向不同时，选择器才向正确的一方移动。期间若有其他分支改写同一项，退休时比较的方向可能与取指时不同。

相对 Local 1，Tournament 在 `median` 节省 108 拍，在 `multiply` 节省 44 拍，`qsort` 多跑 224 拍。整机 IPC 提高 0.269%，面积增加 472.057 μm²，Fmax 下降 11.35 MHz。本次没有限制两种预测器的面积相等，也没有测试更长的全局历史。

### RAS 只在嵌套调用定向测试中受益

返回地址栈存放 8 个 30 位字地址。[前端](../../src/pararisc/fetch/MultiFrontend.scala#L66)只对成功入队、无故障、预测跳转的调用压栈。JAL 或 JALR 写 `x1` 或 `x5` 时压入 `PC + 4` 的高 30 位，标准返回 `jalr x0, 0(x1)` 或 `jalr x0, 0(x5)` 优先取栈顶，栈空回退 BTB。满栈覆盖最老项，重定向优先清栈，每拍最多压入或弹出一项。被反压或截断的指令不更新栈。

六项共退休 353 条 JALR，基线仅 31 次误预测。Local 1 加 RAS 后，`multiply` 的取指记录中有 100 次入栈、100 次重定向清空非空栈、0 次出栈。两种 Local 分别启用 RAS 后，各程序的退休控制流记录与对应对照逐条一致，周期完全相同。面积分别增加 117.602 和 102.876 μm²。

用含 `x1`、`x5`、栈溢出和空栈返回的独立程序测试，在 10 拍外存延迟下，Local 1 加 RAS 后从 288 拍降至 244 拍。该程序不计入课程 IPC。这里的结论只适用于重定向清栈的实现，尚未测试带检查点恢复的 RAS。

## 面积与关键路径

SRAM 面积始终为 2,074.662 μm²。下表的组合、时序面积来自 `opt`，最差 setup 路径按 OpenSTA 的第一条记录列出。用 `mapped.v`、`design.json` 的单元类型与引脚连接核对实例，再通过寄存器的源行号回查生成 RTL 中的模块。

| 方案 | 组合（μm²） | 时序（μm²） | 最小周期（ns） | 起点 → 终点 | OpenSTA 引脚 |
| --- | ---: | ---: | ---: | ---: | ---: |
| Local 1 | 9,454.707 | 5,539.525 | 1.835938 | ReorderBuffer → MultiPredictor | `_257218_/QN → _255269_/D` |
| Local 2 | 9,508.741 | 5,569.852 | 1.911133 | ReorderBuffer → MultiPredictor | `_260462_/QN → _258925_/D` |
| Local XOR 1 | 9,494.175 | 5,539.525 | 2.076172 | Core → MultiPredictor | `_247794_/QN → _256487_/D` |
| Local XOR 2 低位 | 9,488.722 | 5,569.852 | 1.841797 | ReorderBuffer → MultiPredictor | `_259656_/QN → _257781_/D` |
| Local XOR 2 高位 | 9,501.188 | 5,569.852 | 1.930664 | ReorderBuffer → MultiPredictor | `_260161_/QN → _258512_/D` |
| Gshare 2 低位 | 9,371.266 | 5,533.110 | 1.875000 | ReorderBuffer → Core | `_256046_/QN → _242989_/D` |
| Gshare 2 高位 | 9,412.206 | 5,533.110 | 1.859375 | ReorderBuffer → MultiPredictor | `_255572_/QN → _253811_/D` |
| Tournament | 9,728.184 | 5,738.105 | 1.875000 | ReorderBuffer → Core | `_250980_/QN → _255887_/D` |
| Local 1 + RAS 8 | 9,500.284 | 5,611.550 | 1.936523 | ReorderBuffer → MultiPredictor | `_259378_/QN → _257650_/D` |
| Local 2 + RAS 8 | 9,539.592 | 5,641.877 | 1.859375 | ReorderBuffer → MultiPredictor | `_261729_/QN → _259984_/D` |

每组只做一次整机展平综合。Local 2 加 RAS 后估算 Fmax 提高 14.57 MHz，但预测结果没有变化。跨模块逻辑映射和缓冲也会改变时序，单凭端点无法确定频率变化来自哪一段逻辑。

另对三组运行 `MODE=diagnose`，保留层次统计模块面积。前端面积已包含预测器。Local 2 的预测器增加 22.089 μm²，整机 `opt` 增加 84.360 μm²。两个模式的优化范围不同，评测以整机 `opt` 为准。

| 方案 | 预测器（μm²） | 整个前端（μm²） |
| --- | ---: | ---: |
| Local 1 | 1,560.425 | 3,655.355 |
| Local 2 | 1,582.513 | 3,682.196 |
| Tournament | 2,093.732 | 4,199.976 |

## 实验边界与复现

- [整机配置](../../src/pararisc/StudentTop.scala#L48)采用双取指、双分派、三发射、双退休，ROB 32 项、IQ 10 项、generation 2 位。取指队列 8 项。I-cache 为 1 KiB 两路、32 B 行，D-cache 为 4 KiB 两路、64 B 行，4 个 MSHR、8 个 Load 槽、16 个 Store 槽，开启 posted store，总线最多 16 笔在途。
- [工具链](../environment.md)为 JDK 21、Mill 1.1.2、Scala 2.13.18、Chisel 7.7.0、firtool 1.139.0。课程 AppImage 提供 Verilator 5.020、Yosys 0.63、ABC 1.01、ASAP7 RVT TT 和 OpenSTA 3.1.0。采用理想时钟，未计入布线寄生参数。目标周期 2.0 ns，驱动 `INVx1_ASAP7_75t_R`，负载 5 fF。各组均有 ABC 门库识别提示和 OpenSTA 标准单元库 `Warning 1212`，时序约束完整性检查通过。
- 测试集子模块锁定在 `29f980727f7d99a1842a58f34091c7579ba3fe85`。实测使用独立副本，核对了 101 个文件，Git tree 为 `0469c11443a9e61d2daa52bc0f6e6abdef5faba6`。每项上限 2,000 万拍，外存延迟 10 拍。各组另通过[整机定向测试](../../tests/memory_system/run.py#L31)的 1、10、20、65 拍延迟配置。
- 实验用独立观测程序复核了各组的仿真周期。十组在每个性能程序上的退休控制流指令、PC、实际方向和目标序列一致。另用参考模型核对 4,793,015 个无故障入队包的历史和预测下一 PC，包含投机路径与嵌套调用测试。下方步骤复现整机仿真与综合，未包含这套额外的观测程序、参考模型和嵌套调用镜像。

实测基线为 `76b4c9a1b8ce9a5d3f5f40ccc529cec1778eedb1`，工作树另有 `Bus.scala`、`D-cache.scala` 和 `fetch/FetchTypes.scala` 的注释改动。用干净提交和下方补丁逐组重新生成后，`filelist.f` 和 `elaboration.json` 与各自的实测输入逐字节相同。每份 `student_top.sv` 只有 10 处 `$error` 字符串中的 `D-cache.scala` 行号不同，干净提交的 213、229、246 行对应实测的 264、285、305 行。下方命令校验干净提交生成的文件，原始综合输入的哈希另列。

<details>
<summary>第一步，在临时目录生成十组 RTL，核对干净提交的 SHA-256</summary>

在包含本文的仓库根目录用 Bash 执行。两步共用一个 shell。`local1`、`local2` 直接使用原生成器，`ras8`、`local2ras8` 仅启用栈。方向表实验名中的 `hi` 表示高位 XOR。`BP_MODEL` 只由实验补丁读取，主线没有这个配置项。三段补丁按文末顺序提取，生成的各组 RTL 独立保留。

```bash
set -euo pipefail
doc=docs/optimizations/branch-prediction.md
rev=76b4c9a1b8ce9a5d3f5f40ccc529cec1778eedb1
out=$(mktemp -d)
echo "$out"
project="$out/project"
mkdir "$project"
git archive "$rev" src scripts tests/memory_system Makefile config.mk build.mill \
  .mill-version cpu2026-tools-x86_64.AppImage | tar -x -C "$project"

awk -v dir="$out" '
  /^```diff$/ { file=dir "/" ++n ".diff"; copying=1; next }
  /^```$/ { copying=0 }
  copying { print > file }
' "$doc"
cat > "$out/hashes" <<'HASHES'
3359a6c085a4100e1bd3a106880b40630b9d33f54f9138dc61df648128f184b3  local1/rtl/student_top.sv
5a8a480201c1247e92c47e83c5bca57b3a79219179f67b52ba41463cef653fce  local2/rtl/student_top.sv
b1cc279bdfbe24ed49aa08c6b2d04c86604a3e7ef3010649e9127fe657202807  ras8/rtl/student_top.sv
897b887569a977c3974bb3d6dfefc00f52adca45c161488868481ebd71231edc  local2ras8/rtl/student_top.sv
0de2180fb816713eba9a1a71f911eea2fae077e58e60ef238ce0a2ecf1bb9d32  xor1/rtl/student_top.sv
e86739ee86af8a293b45485b70032148159ac3072b3f8223a2fc3d8090368f1c  xor2/rtl/student_top.sv
14668730ba543318049d19a2122d2916afb75383acfeff0a9699baf26826302e  gshare2/rtl/student_top.sv
8ab5e6d04da7d2dc6c249b28175f7c89164813781ec4d7745fa54a274e1928ea  tournament/rtl/student_top.sv
385eff2fd925ca0c7ea11ee85a37e81c18fe8e5b1faae8fdb31f6764e9c2c420  xor2hi/rtl/student_top.sv
1c56564b4dfc0fc1e342c9b2d6ebbb119afbea9c0c6b75aad82a6e5a59a56754  gshare2hi/rtl/student_top.sv
HASHES

for p in local1 local2 ras8 local2ras8 xor1 xor2 gshare2 tournament xor2hi gshare2hi; do
  case "$p" in
    ras8) git -C "$project" apply "$out/1.diff" ;;
    xor1)
      git -C "$project" apply -R "$out/1.diff"
      git -C "$project" apply "$out/2.diff"
      ;;
    xor2hi) git -C "$project" apply "$out/3.diff" ;;
  esac
  case "$p" in
    local1|ras8|xor1) bits=1 ;;
    *) bits=2 ;;
  esac
  d="$out/$p"
  mkdir "$d"
  BP_MODEL="$p" make -C "$project" rtl RTL_DIR="$d/rtl" \
    TOP_ARGS="--issue-width 3 --history-bits $bits" > "$d/generate.log" 2>&1
  test "$(cat "$d/rtl/filelist.f")" = student_top.sv
  grep -q '^module student_top(' "$d/rtl/student_top.sv"
  grep -q '"issueWidth": 3,' "$d/rtl/elaboration.json"
  grep -q "\"historyBits\": $bits," "$d/rtl/elaboration.json"
done
(cd "$out" && sha256sum -c hashes)
```

</details>

<details>
<summary>第二步，用各自的 filelist.f 仿真并综合</summary>

测试集默认取自仓库根目录的 `testcases/`，也可把 `TESTCASES` 设为同一版本的测试集目录。每组分别保存仿真日志和综合报告。`perf.log` 给出指令数和周期数，`synth/opt/report.json` 记录综合输入校验值、总面积和时序。

```bash
cases=$(cd "${TESTCASES:-testcases}" && pwd)
test -f "$cases/perf_qsort/program.data"
for p in local1 local2 ras8 local2ras8 xor1 xor2 gshare2 tournament xor2hi gshare2hi; do
  d="$out/$p"
  args=(FILELIST="$d/rtl/filelist.f" BUILD="$d/sim" SYNTH_OUT="$d/synth"
        TESTCASES="$cases" LATENCY=10 MAX_CYCLES=20000000 JOBS=2)
  make -C "$project" build "${args[@]}"
  python3 - "$project" "$d" <<'PY'
from pathlib import Path
import runpy, sys
project, d = map(Path, sys.argv[1:])
runpy.run_path(str(project / "tests/memory_system/run.py"))["directed"](d, d / "sim/sim")
PY
  for target in test perf; do
    make -C "$project" "$target" "${args[@]}" SIM="$d/sim/sim" | tee "$d/$target.log"
  done
  make -C "$project" synth "${args[@]}" MODE=opt CLOCK_PERIOD_NS=2.0
  if [[ $p == local1 || $p == local2 || $p == tournament ]]; then
    make -C "$project" synth "${args[@]}" MODE=diagnose CLOCK_PERIOD_NS=2.0
  fi
done
```

</details>

<details>
<summary>实测工作树生成的 student_top.sv SHA-256</summary>

以下校验值来自各组整机 `opt` 综合报告的 `inputs` 字段。

```text
90207b12abd8cfdee58c734470ab535e9d69e027c9f84ec263789f0178a9bf97  local1/rtl/student_top.sv
a39f269dc6d69dc677b00f16639a5b90feea922ebaa49ab2921ea131176e4bd8  local2/rtl/student_top.sv
cf02fca335f820cdd75e5ffd8b8ce8100e58f801feea15d5bee186c62901c6c2  ras8/rtl/student_top.sv
96fa8f4e1b6a763d7a08b641e3c68b1bd95b563539ec2a33af18f2ca29ee7eca  local2ras8/rtl/student_top.sv
ee2e13dcbf8c7e5320f87be773e78e760298446c30700c9228a726ff241fb4e5  xor1/rtl/student_top.sv
09cfd3d0324390c6799017d53edb586534dde5ec81587c170486af8d00ffe9f1  xor2/rtl/student_top.sv
e87de4eb348854f386674fdb00ef423382b2740cf23726ea853e09f69fd688ad  gshare2/rtl/student_top.sv
506fe2189552cd4688740a8942d4dc228367677cbc4e04afc62556deb5e1a346  tournament/rtl/student_top.sv
2883f3078c9ce966e0110aafd509bfa833aa658cdfa6218d8dbb0ea9f2079341  xor2hi/rtl/student_top.sv
dcc2507f88b9c2611d08dd3f59a3ea57fedb8b1b951900559b1c5cdc5377be08  gshare2hi/rtl/student_top.sv
```

</details>

<details>
<summary>三段 Chisel 实验补丁，仅用于第一步的临时源码</summary>

第一段为 RAS。生成两个带栈版本后撤销这一段，再应用第二段生成低位 XOR、Gshare 和 Tournament。第三段叠加在第二段上，用于高位 XOR 的两组实验。

```diff
--- a/src/pararisc/fetch/MultiFrontend.scala
+++ b/src/pararisc/fetch/MultiFrontend.scala
@@ -45,6 +45,14 @@
   cache.io.allowMiss := active && queue.io.space =/= 0.U && !badAddress

   // 2. 各 lane 并行生成候选包。故障包保留出错 PC，后端不会看到原指令。
+  val ras = Reg(Vec(8, UInt(30.W)))
+  val used = RegInit(0.U(4.W))
+  val tail = RegInit(0.U(3.W))
+  val top = Cat(ras(tail - 1.U), 0.U(2.W))
+  val ret = Wire(Vec(p.fetchWidth, Bool()))
+  val call = Wire(Vec(p.fetchWidth, Bool()))
+  def isLink(reg: UInt): Bool = reg === 1.U || reg === 5.U
+
   val packets = queue.io.in
   for ((packet, lane) <- packets.zipWithIndex) {
     val word = cache.io.words(lane).bits
@@ -55,7 +63,13 @@
     packet.pc := lanePc
     packet.inst := Mux(failed, 0.U, word.inst)
     packet.history := predictor.io.history(lane)
-    packet.next := Mux(failed, lanePc, predictor.io.next(lane))
+    val jalr = word.inst(6, 0) === "h67".U && word.inst(14, 12) === 0.U
+    val jal = word.inst(6, 0) === "h6f".U
+    val rd = word.inst(11, 7)
+    call(lane) := (jal || jalr) && isLink(rd)
+    ret(lane) := jalr && rd === 0.U && isLink(word.inst(19, 15)) &&
+      word.inst(31, 20) === 0.U && used =/= 0.U
+    packet.next := Mux(failed, lanePc, Mux(ret(lane), top, predictor.io.next(lane)))
     packet.fault := MuxCase(FetchFault.none, Seq(
       misaligned -> FetchFault.align,
       outOfRange -> FetchFault.range,
@@ -70,9 +84,30 @@
     val enabled = if (lane == 0) active else sequential(lane - 1)
     val available = badAddress || cache.io.words(lane).valid
     accepted(lane) := enabled && queue.io.space > lane.U && available
-    sequential(lane) := accepted(lane) && packet.fault === FetchFault.none && !predictor.io.taken(lane)
+    sequential(lane) := accepted(lane) && packet.fault === FetchFault.none && !predictor.io.taken(lane) && !ret(lane)
   }
   queue.io.pushCount := PopCount(accepted)
+
+  // Only a predicted transfer truncating the accepted prefix may update the stack.
+  // On a cold indirect call the BTB miss will normally trigger a redirect and clear it.
+  val pushes = VecInit(packets.indices.map(i => accepted(i) &&
+    packets(i).fault === FetchFault.none && call(i) && predictor.io.taken(i)))
+  val pops = VecInit(packets.indices.map(i => accepted(i) &&
+    packets(i).fault === FetchFault.none && ret(i)))
+  assert(PopCount(pushes) +& PopCount(pops) <= 1.U)
+  assert(used <= 8.U)
+  when(io.redirect.valid) {
+    tail := 0.U
+    used := 0.U
+  }.elsewhen(pushes.asUInt.orR) {
+    val addr = Mux1H(pushes, packets.map(p => p.pc + 4.U))
+    ras(tail) := addr(31, 2)
+    tail := tail + 1.U
+    when(used < 8.U) { used := used + 1.U }
+  }.elsewhen(pops.asUInt.orR) {
+    tail := tail - 1.U
+    used := used - 1.U
+  }

   // 4. 最后一条入队的指令决定下一次选址。整组停顿时重读 PC，重定向始终优先。
   val advancing = accepted.head // 连续前缀非空时一定包含 lane 0
```

```diff
--- a/src/pararisc/fetch/MultiPredictor.scala
+++ b/src/pararisc/fetch/MultiPredictor.scala
@@ -4,15 +4,12 @@
 import chisel3.util._
 import scala.language.reflectiveCalls

-/** JALR 的索引和标签由源 PC 提供。目标按字对齐，只保存高 30 位。 */
 private[fetch] class BtbEntry(indexBits: Int) extends Bundle {
   val tag = UInt((30 - indexBits).W)
   val target = UInt(30.W)
 }

-/** 每条候选指令独立查表，共享一个分支训练口。JAL 和条件分支
-  * 直接使用回填时计算的目标，只有 JALR 需要按 PC 查 BTB。
-  */
+// The experiment uses the unmodified two-bit history round trip through the ROB.
 class MultiPredictor(p: MultiFetchConfig) extends Module {
   val io = IO(new Bundle {
     val pc = Input(Vec(p.fetchWidth, UInt(32.W)))
@@ -23,54 +20,75 @@
     val train = Flipped(Valid(new Training))
   })

+  private val model = sys.env("BP_MODEL")
+  require(Set("xor1","xor2","gshare2","tournament")(model))
+  private val hybrid = model == "tournament"
+  private val globalOnly = model == "gshare2"
+  private val bits = if (hybrid) 1 else p.historyBits
+  require((model == "xor1" && p.historyBits == 1) || (model != "xor1" && p.historyBits == 2))
   private val bhtBits = log2Ceil(p.bhtEntries)
   private val btbBits = log2Ceil(p.btbEntries)
   private def btbIndex(pc: UInt): UInt = pc(btbBits + 1, 2)
   private def btbTag(pc: UInt): UInt = pc(31, btbBits + 2)
   private def historyIndex(pc: UInt): UInt = pc(log2Ceil(p.historyEntries) + 1, 2)
-  private def counterIndex(pc: UInt, history: UInt): UInt = {
-    val index = pc(bhtBits - p.historyBits + 1, 2)
-    if (p.historyBits == 0) index else Cat(index, history(p.historyBits - 1, 0))
+  private def xorIndex(pc: UInt, h: UInt): UInt = pc(bhtBits + 1, 2) ^ h(bits - 1, 0)
+  private def localIndex(pc: UInt, h: UInt): UInt =
+    if (hybrid) Cat(pc(bhtBits, 2), h(0)) else xorIndex(pc, h)
+  private def table(n: Int) = RegInit(VecInit(Seq.fill(n)(1.U(2.W))))
+  private def change(c: UInt, up: Bool): Unit = {
+    when(up && c =/= 3.U) { c := c + 1.U }
+    when(!up && c =/= 0.U) { c := c - 1.U }
   }

-  val counters = RegInit(VecInit(Seq.fill(p.bhtEntries)(1.U(2.W)))) // 弱不跳转
-  val histories = if (p.historyBits == 0) None else
-    Some(RegInit(VecInit(Seq.fill(p.historyEntries)(0.U(p.historyBits.W)))))
+  val histories = if (globalOnly) None else Some(RegInit(VecInit(Seq.fill(p.historyEntries)(0.U(bits.W)))))
+  val ghr = if (globalOnly || hybrid) Some(RegInit(0.U(bits.W))) else None
+  val local = if (globalOnly) None else Some(table(p.bhtEntries))
+  val global = if (ghr.isDefined) Some(table(p.bhtEntries)) else None
+  val choose = if (hybrid) Some(table(p.historyEntries)) else None
   val btbValid = RegInit(VecInit(Seq.fill(p.btbEntries)(false.B)))
   val btb = Reg(Vec(p.btbEntries, new BtbEntry(btbBits)))

-  // 查询沿前状态。条件分支查两位计数器，JAL 无条件跳转，JALR 仅在 BTB 命中时跳转。
   for ((pc, lane) <- io.pc.zipWithIndex) {
     val word = io.words(lane)
     val opcode = word.inst(6, 0)
     val branch = opcode === "h63".U
     val jal = opcode === "h6f".U
     val jalr = opcode === "h67".U
-
-    val history = histories.map(_(historyIndex(pc))).getOrElse(0.U)
-    val direction = counters(counterIndex(pc, history))(1)
+    val lh = histories.map(_(historyIndex(pc))).getOrElse(0.U)
+    val gh = ghr.getOrElse(0.U)
+    val lp = local.map(_(localIndex(pc, lh))(1)).getOrElse(false.B)
+    val gp = global.map(_(xorIndex(pc, gh))(1)).getOrElse(false.B)
+    val direction = if (hybrid) Mux(choose.get(historyIndex(pc))(1), gp, lp)
+                    else if (globalOnly) gp else lp
     val index = btbIndex(pc)
     val entry = btb(index)
     val hit = btbValid(index) && entry.tag === btbTag(pc)
     val taken = jal || (branch && direction) || (jalr && hit)
     val target = Mux(jalr, Cat(entry.target, 0.U(2.W)), word.target)
-    io.history(lane) := history
+    io.history(lane) := (if (hybrid) Cat(gh, lh) else if (globalOnly) gh else lh)
     io.taken(lane) := taken
     io.next(lane) := Mux(taken, target, pc + 4.U)
   }

-  // 退休时用预测包里的历史找到原计数器，再把真实结果移入当前历史。
   val train = io.train.bits
   when(io.train.valid && train.conditional) {
-    val counter = counters(counterIndex(train.pc, train.history))
-    when(train.taken && counter =/= 3.U) { counter := counter + 1.U }
-    when(!train.taken && counter =/= 0.U) { counter := counter - 1.U }
+    val lc = local.map(_(localIndex(train.pc, train.history)))
+    val gc = global.map(_(xorIndex(train.pc, if (hybrid) train.history(1) else train.history)))
+    lc.foreach(c => change(c, train.taken))
+    gc.foreach(c => change(c, train.taken))
+    // The chooser compares the two counters before the retirement update.
+    // The index of each comes from the actual fetch-time history.
+    choose.foreach { table =>
+      when(lc.get(1) =/= gc.get(1)) {
+        change(table(historyIndex(train.pc)), gc.get(1) === train.taken)
+      }
+    }
     histories.foreach { table =>
-      val history = table(historyIndex(train.pc))
-      history := Cat(history, train.taken)(p.historyBits - 1, 0)
+      val h = table(historyIndex(train.pc))
+      h := Cat(h, train.taken)(bits - 1, 0)
     }
+    ghr.foreach { h => h := Cat(h, train.taken)(bits - 1, 0) }
   }
-  // 后端仅需训练条件分支与 JALR。无效的间接目标不能覆盖上一次的合法预测。
   val validTarget = train.target(31, 28) === 0.U && train.target(1, 0) === 0.U
   when(io.train.valid && !train.conditional && train.taken && validTarget) {
     val i = btbIndex(train.pc)
```

```diff
--- a/src/pararisc/fetch/MultiPredictor.scala
+++ b/src/pararisc/fetch/MultiPredictor.scala
@@ -20,7 +20,7 @@
     val train = Flipped(Valid(new Training))
   })

-  private val model = sys.env("BP_MODEL")
+  private val model = sys.env("BP_MODEL").stripSuffix("hi")
   require(Set("xor1","xor2","gshare2","tournament")(model))
   private val hybrid = model == "tournament"
   private val globalOnly = model == "gshare2"
@@ -31,7 +31,7 @@
   private def btbIndex(pc: UInt): UInt = pc(btbBits + 1, 2)
   private def btbTag(pc: UInt): UInt = pc(31, btbBits + 2)
   private def historyIndex(pc: UInt): UInt = pc(log2Ceil(p.historyEntries) + 1, 2)
-  private def xorIndex(pc: UInt, h: UInt): UInt = pc(bhtBits + 1, 2) ^ h(bits - 1, 0)
+  private def xorIndex(pc: UInt, h: UInt): UInt = pc(bhtBits + 1, 2) ^ (h(bits - 1, 0) << (bhtBits - bits))
   private def localIndex(pc: UInt, h: UInt): UInt =
     if (hybrid) Cat(pc(bhtBits, 2), h(0)) else xorIndex(pc, h)
   private def table(n: Int) = RegInit(VecInit(Seq.fill(n)(1.U(2.W))))
```

</details>
