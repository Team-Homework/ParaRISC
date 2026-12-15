# 参数化乱序多发射整机实验

2026-12-15 在课程工具链上复测。默认整机通过 19 项正确性测试和 6 项性能测试。
按[课程评分表](../../README-ZH.md#评分标准与时间安排)，本地测量满足阶段 3 和 500 MHz 加分条件，折合 **104 分**。最终成绩以课程评测为准。

| 指标 | 104 分条件 | 本地默认整机 |
| --- | ---: | ---: |
| 正确性 | 全部通过 | 19/19 |
| IPC 几何平均 | ≥ 1.0985 | 1.12122587 |
| 含 SRAM 总面积 | ≤ 36,000 μm² | 17,054.985 μm² |
| 估算 Fmax | ≥ 500 MHz | 534.45 MHz |

## 来源与复现

最初整机联调的父版本是 `8b06b7e` 和 `61eefce`。本轮以已发布的 `f95b507` 为重构基线，
文末列出[相同参数下的对比](#结构重构前后)。
根目录 [build.mill](../../build.mill) 读取 `src/` 下的 Scala，
由 [Generate](../../src/pararisc/Generate.scala) 生成 `student_top`。
下列命令从仓库根目录运行，使用 Mill 1.1.2、Scala 2.13.18、Chisel 7.7.0、firtool 1.139.0，
以及课程 AppImage 中的 Verilator、Yosys 0.63、ABC、ASAP7 RVT TT 和 OpenSTA 3.1.0。

```sh
mill --no-server chisel.compile
python3 tests/multi_frontend/run.py
python3 tests/bus/run.py
python3 tests/dcache/run.py
python3 tests/lsu/run.py
python3 tests/multi_backend/run.py
python3 tests/multi_rat/run.py
python3 tests/multi_arf/run.py
python3 tests/memory_system/run.py --profile all --jobs 3
python3 tests/memory_system/run.py --full --synth --jobs 3 --testcases testcases
```

`testcases` 应为仓库锁定的 `29f980727f7d99a1842a58f34091c7579ba3fe85`。
本机的子模块未初始化，所以实测用 `--testcases ../ParaRisc/testcases` 指向同一提交的干净副本。
[整机测试脚本](../../tests/memory_system/run.py) 每次创建独立的临时目录并输出路径。
生成参数、文件校验值、每条命令的日志和综合报告都留在该目录中。手动执行等价的整机验收流程如下。

```sh
out=$(mktemp -d)
make rtl RTL_DIR="$out/rtl"
make build FILELIST="$out/rtl/filelist.f" BUILD="$out/simulation" JOBS=3
make test SIM="$out/simulation/sim" TESTCASES=testcases LATENCY=10 MAX_CYCLES=20000000
make perf SIM="$out/simulation/sim" TESTCASES=testcases LATENCY=10 MAX_CYCLES=20000000
make synth FILELIST="$out/rtl/filelist.f" SYNTH_OUT="$out/synth" MODE=opt
```

分数对应干净源码的 `student_top.sv`，SHA-256 为
`d53b6861d49038b800b1a55731d4f7a85abb1dddcfe911fb45a19ab46baeb172`。
`filelist.f` 仅列出该文件，SRAM 模型由课程框架提供。
`correctness_pi` 实测 12,886,886 拍，`correctness_tak` 实测 1,140,716 拍。
二者都超过根 Makefile 的默认 100 万拍上限。复测显式给出 2,000 万拍预算，保持内存延迟为 10 拍。
该预算只限制等待时间，IPC 使用仿真器报告的实际周期数。

## 实测参数

| 路径 | 配置 |
| --- | --- |
| [前端](multi-frontend.md) | 双取指，8 项队列，1 KiB 两路 I-Cache，32 B 行，BHT 256 项，BTB 32 项，64 项局部历史表，每项 1 位 |
| [乱序核心](core.md) | 双分派、三发射、双退休，32 项 ROB，2 位 generation，10 项 IQ，两个整数口和一个访存与乘除共享口 |
| [访存](lsu.md) | 8 个 Load 等待槽，16 个推测写槽和 16 个已授权写槽，普通 RAM 写缓冲开启 |
| [数据缓存](dcache.md) | 4 KiB 两路，每行 64 B，每路 4 个 bank，4 个 MSHR，总线在途上限 16 |

核心使用 ROB 保存推测寄存器值，容量随 `--rob` 变化。当前没有独立于 ROB 深度的 PRF 容量开关，
这一点与参考实现的独立 PRF 参数存在差异。整机结果只验证上表配置。
`--profile all` 额外测试双发射与单发射，三种宽度各在 1、10、20、65 拍延迟下运行同一段定向程序，
检查同字节多次覆盖、错误路径 MMIO、DIV/REM 和 Load 写回。三组共 12 次，预期输出均为 44122。

作为额外的参数回归，对 `dual` 测试配置的仿真器也运行了 `make perf`，延迟和周期上限保持一致。
该配置同时改为双发射、单退休、ROB 13、IQ 6、4 路 32 B 行 D-Cache、3 个 MSHR、
5 个 Load 槽、4 个写槽和 3 笔总线在途请求。按下表的程序顺序，IPC 分别为
0.6009、0.8441、0.6671、0.6922、0.4485、0.5737，几何平均为 0.6262。
这个小配置用于检查非 2 的幂队列和背压，无法单独衡量发射宽度的影响。

## 性能与参考对比

参考源码来自 `ParaRisc/dual-issue-chisel` 的 `5018268`。参考 IPC 沿用整机联调时在相同测试集和延迟下的实测值。
该实现也采用双分派、两个整数发射口加一个独立访存口，最多每拍发射三条。
参考版本的 35,930.967 μm² 和 502.70 MHz 来自其 `reports/requirements-2026-10-16` 归档，未重跑其综合。

| 程序 | 动态指令 | 本机周期 | 本机 IPC | 参考周期 | 参考 IPC |
| --- | ---: | ---: | ---: | ---: | ---: |
| perf_median | 6,961 | 7,179 | 0.9696 | 6,615 | 1.0523 |
| perf_multiply | 21,722 | 17,273 | 1.2576 | 16,794 | 1.2934 |
| perf_qsort | 139,900 | 144,140 | 0.9706 | 127,719 | 1.0954 |
| perf_rsort | 195,719 | 141,995 | 1.3784 | 120,418 | 1.6253 |
| perf_towers | 5,278 | 5,166 | 1.0217 | 4,804 | 1.0987 |
| perf_vvadd | 4,524 | 3,795 | 1.1921 | 3,614 | 1.2518 |
| **几何平均** | | | **1.1212** | | **1.2222** |

按各项未舍入的指令数与周期数相除，再取六项的几何平均。最大 IPC 差距出现在 `perf_rsort`。
目前没有按停顿原因拆分的证据，无法把差距单独归因于缓存或分支预测。

## 迭代记录

各行均为双分派、三发射、双退休。空白项表示该轮没有可引用的对应测量。
多项参数同时改变的试验只说明组合效果。

| 方案 | 正确性 | IPC 几何平均 | 面积 μm² | MHz |
| --- | ---: | ---: | ---: | ---: |
| 初次整机联调，IQ 8，D-Cache 2 KiB，8 个写槽 | 18/19 | 0.9509 | 15,262.594 | 489.02 |
| RAM 写可在进入已授权队列的同拍退休 | 18/19 | 1.0347 | | |
| IQ 14，16 个写槽，D-Cache 4 KiB，6 个 MSHR，I-Cache 两路，generation 2 位 | | 1.0586 | | |
| IQ 12，4 个 MSHR，分 bank 与回填旁路，复用商余 | 19/19 | 1.1208 | 17,439.882 | 478.95 |
| 重构前默认配置，IQ 10，访存独立选择，完成时比较分支目标 | 19/19 | 1.1212 | 17,230.397 | 531.95 |
| 默认配置仅将 ROB 从 32 项缩至 16 项 | | 1.0957 | | |

前两轮 `pi` 超时。[乘除单元](muldiv.md) 复用同一对操作数的完整商余结果，
避免连续 DIV 和 REM 重复执行 32 拍试除。最后一轮缩小 ROB 导致 IPC 低于阶段 3 门槛，因此保留 32 项。

## 重构前的综合与时序

- 课程 `MODE=opt`，目标周期 2.0 ns。组合 9,616.210 μm²，时序 5,539.525 μm²，
  SRAM 2,074.662 μm²。最小周期 1.8799 ns，最差建立时间裕量 +0.1202 ns。
  关键路径为 `_266640_/QN → _254642_/D`。
- 另用 `MODE=diagnose` 保留层次定位时序问题。该次总面积 17,582.460 μm²，估算频率 347.35 MHz，
  关键路径为 `core/rob/_59233_/QN → core/_40230_/D`。诊断时的 RTL 与上述干净版本只差一处断言行号。
  评分使用展平优化后的 `opt` 结果。

## 结构重构前后

三组均从各自的 Scala 源码生成独立的 RTL 和 filelist，使用相同的双分派、三发射、双退休参数。
内存延迟为 10 拍，综合均使用课程 `MODE=opt` 和 2.0 ns 目标周期。
19 项正确性用例逐项通过，周期数逐项相同。6 项性能用例的动态指令数和周期数也逐项相同，
详见上方[性能表](#性能与参考对比)。

| 实现 | IPC 几何平均 | 含 SRAM 面积 μm² | Fmax MHz | 建立时间裕量 ns |
| --- | ---: | ---: | ---: | ---: |
| 重构前 `f95b507` | 1.12122587 | 17,230.397 | 531.95 | +0.1202 |
| 第一版，按 lane 依次更新分派临时变量 | 1.12122587 | 17,200.522 | 542.37 | +0.1571 |
| **提交版**，从同组更老指令直接计算依赖 | **1.12122587** | **17,054.985** | **534.45** | **+0.1298** |

第一版频率最高。提交版去掉了 6 个循环中反复赋值的 Scala 变量，便于沿着
[`DispatchSlot`](core.md#3-简单实现思路) 追踪一条指令占用的 IQ 槽和依赖的 Store。
这一版保留了 34.45 MHz 的频率余量，面积比重构前减少 175.412 μm²。
组合逻辑占 9,440.798 μm²，时序单元和 SRAM 分别占 5,539.525 和 2,074.662 μm²。
最小周期 1.8711 ns，关键路径为 `_259494_/QN → _246192_/D`。
面积和时序是综合估计值，不能据此断定某个 Scala 写法在其他配置下也会更快。

另用同一份提交版 RTL 跑了保留层次的 `MODE=diagnose`。总面积 17,646.335 μm²，
估算频率 346.65 MHz，关键路径为 `core/rob/_59143_/QN → core/_40423_/D`。
该模式便于定位跨模块路径，评分采用上表展平优化后的结果。

本轮分别检查了生成结果和运行行为。

- 重构前 RTL 的 SHA-256 为 `3ce84740d49bbc869d7483899d46b8e61a41ae9518770f081f50bee159c14267`。
  默认整机的 63 个模块中，仅 Core、RAT、ReorderBuffer、MulDiv、DCache 和 LoadStoreUnit 的内容改变。
  端口声明、`student_top` 接线和生成参数保持一致。
- 在 `default`、`dual`、`single` 三种配置下，用 Yosys 对这六个模块逐一检查。
  固定新旧模块对应的寄存器状态、端口输入与子模块返回值相同，比较输出、发往子模块的信号和下一拍寄存器值。
  单发射配置的 DCache 整体求解超时，改用 `equiv_simple` 分解后，5,895 个检查点全部通过。
  另对四种独立 RAT 配置检查了快照路径。这些是模块级检查，完整系统另做仿真回归。
- 前端、Bus、DCache、LSU、后端、RAT、ARF 与 Rename 的模块回归全部通过。
  三种整机配置各通过四种延迟的定向测试。只有默认整机的课程测试与综合数据用于上表评分。
- 在干净目录运行 `PATH=/usr/bin:/bin make`，该路径能找到系统 Verilator，找不到 Mill。
  默认入口读取 `verilog/filelist.f` 编译出 `code`。指定 `SIM=./code` 重跑课程用例，
  19 项正确性与 6 项性能的周期数都与从 Scala 生成的版本一致。以上是本地复测结果。
