# ParaRISC 14 天学习计划

第一周从一条指令的生命周期入手，读通单发射和多发射 CPU，再追踪参数如何改变 elaboration 后的电路。第二周按瓶颈读优化，用源码差异、逐拍时序、性能日志和 STA 报告解释每个候选为什么保留或淘汰。

每天按 **3 小时**安排：约 70 分钟读代码，70 分钟手推周期、看波形或跑小实验，40 分钟整理和闭卷复述。全量回归和综合可以后台运行。每天的最低交付是一份可以从源码复核的记录，格式见文末。

## 阅读用的两个工作树

| 工作树 | 用途 | 构建入口 |
| --- | --- | --- |
| 同级 `../ParaRisc`，核对时为 `main@5018268` | 主教材。单发射在 `single-issue-chisel/src/main/scala/tier2/`，多发射在 `dual-issue-chisel/src/main/scala/tier3/`，各有完整 CPU 和优化归档。 | 两个子工程各有 `build.sbt`。根 Makefile 默认 filelist 选多发射，测单发射时显式指定。 |
| 当前 `MyCPU`，核对时为 `main@73f0d4c` | 对照团队当前的 Frontend、Decoder、Execute 和独立 ROB。当前 `StudentTop` 仍是空闲 AXI 骨架，整机追踪和测量用同级仓库。 | `build.mill` 和 `src/pararisc/Generate.scala`，当前 checkout 的课程测试子模块尚未初始化。 |

后文用 **T2** 和 **T3** 分别指同级仓库中的上述 Scala 目录。表格涉及的相对路径以对应工作树根目录为准。实验可用独立临时目录，已有源文件、发布 RTL 和测量归档按原有审批规则维护。 [单发射入口](../../ParaRisc/single-issue-chisel/README.md) · [多发射入口](../../ParaRisc/dual-issue-chisel/README.md) · [团队顶层](../src/pararisc/StudentTop.scala)

## 第一周 · 代码、时序与参数

### Day 1 · 顶层与一条 ADD 的全流程

- **读代码**　从 T2 `Core.scala` 末尾的 `Generate` 和 `StudentTop` 进入 `Core`。标出 Frontend、I/D-cache、`MemoryArbiter`、`Bus` 及五个 AXI 通道。再反向走一遍 `Makefile → filelist.f → build.py → sim.cpp`，找到取指、时钟/复位和退出值检查的位置。对照 `MyCPU` 的 `StudentTop`、`EnvironmentSmokeTop` 和 `build.mill`。
- **动手**　拿 `addi x1,x0,3; addi x2,x0,5; add x3,x1,x2`，逐段记录 PC、译码字段、源标签、结果和退休条件。选一个合法 MMIO 退出程序，标出最后一个 `SW` 的地址、数据、strobe 和可见时机。若工具可用，从已归档的单发射 filelist 构建到新目录，跑一个 correctness case 验证入口。
- **验收**　能从空白纸画出 Fetch → Decode/Dispatch → IQ → Execute → Writeback → Commit，指出哪些边是组合、哪些跨时钟沿。能分清一拍最多发射一条、同拍多路完成，以及按序退休。

入口见 [单发射架构图](../../ParaRisc/docs/architecture/single-issue-overview.html) · [T2 Core 和生成器](../../ParaRisc/single-issue-chisel/src/main/scala/tier2/Core.scala) · [课程接口与规则](https://github.com/ACMClassCourse-2025/RISC-V-CPU-2026/blob/main/README-ZH.md)。

### Day 2 · 单发射取指、译码与算术执行

- **读代码**　T2 `Cache.scala` 的取指请求/响应、`PreparedQueue.scala` 的直通和队首缓存、`Decode.scala` 的立即数与控制信号、`Adder.scala` 的前缀加法和 `MulDiv.scala` 的多周期执行。对照 `MyCPU` 的 `fetch/Frontend.scala`、`Decode.scala`、`Execute.scala`。把 ALU、branch、load/store 地址、MDU 四条路径各写成一行输入和输出。
- **动手**　挑 `ADDI`、`BLT`、`JALR`、`MULH`、`DIV` 分别追踪。手推一次 I-cache miss，记录地址接受、同步 SRAM、首字返回、其余 refill 和下游背压。另用除零和有符号最小值除以 −1 检查结果语义。
- **验收**　能从指令位域推至执行结果或实际 next PC，解释为什么队列输出有效仍可能停一拍，以及为什么首字可用与整行 refill 完成是两个事件。

对照 [团队 Fetch 文档](fetch.md) · [Decoder 文档](decoder.md) · [Execute 文档](modules/execute.md) · [SRAM 合约](sram.md)。

### Day 3 · 单发射重命名、唤醒、ROB 与恢复

- **读代码**　T2 `Rename.scala → Operand.scala → IssueAge.scala / IssueChoice.scala → Core.scala` 的 dispatch、issue、writeback、retire 和 flush。追踪 RAT 的生产者映射、操作数旁路、ROB 结果槽和提交状态。对照 `MyCPU` 的 `ReorderBuffer.scala`，记录它单独验证的 `index + generation`、队首 Store 授权和**退休时** redirect。T2 要按自己源码追踪检查点和早期恢复。
- **动手**　设一条慢 `DIV` 在前，一条依赖其结果的 ADD 在后，再放一条独立 ADD 和一个对同一目的寄存器的年轻写入。手填至少 8 拍，追踪 RAW、WAW、就绪、写回和退休。再画一次误预测，加入一个延迟返回的被取消请求，标明旧结果如何被过滤。
- **验收**　能判断哪条可以越过未就绪项发射、哪条只能等队首退休。能说明回绕后识别新旧指令的依据，以及团队独立 ROB 的有限代际计数对响应排空有什么约束。

对照 [团队独立 ROB](../src/pararisc/ReorderBuffer.scala) · [T2 源码目录](../../ParaRisc/single-issue-chisel/src/main/scala/tier2/)。

### Day 4 · 单发射 Load/Store 与 AXI

- **读代码**　从 T2 `Core.scala` 的地址形成、Store 表和 `committedStore` 入手，接着读 `LoadQueue.scala`、`WordCache.scala`、`CacheOwner.scala`、`Cache.scala` 和 `Common.scala` 的 `Bus` / `MemoryArbiter`。逐段确认地址、字节掩码、请求 tag、bank owner、退休许可和响应归属分别由谁保存。
- **动手**　画 `SB base+1; LBU base+1` 和 `SH base+2; LW base`。分别推演完全覆盖转发、部分重叠等待和同 bank 冲突。补三条总线时序：AW 先握手、W 先握手、Load miss 发出后 redirect 且 R 延迟返回。标出 AXI 对齐地址、lane、扩展方式以及哪些 payload 在背压期间必须保持。
- **验收**　能解释年轻 Load 为什么看到最近的有效旧 Store，部分覆盖时其余字节从哪里来。能解释 Store 何时获得不可撤销的权限、旧 Load 响应如何排空，以及错路径上的 MMIO Store 为什么无法结束运行。

对照 [AXI4-Lite 合约](axi4-lite.md) · [T2 访存实现](../../ParaRisc/single-issue-chisel/src/main/scala/tier2/)。

### Day 5 · 多发射前端、双分派与双提交

- **读代码**　T3 `Generate.scala → Top.scala → Core.scala`，结合 `Frontend.scala`、`Decode.scala`、`Rename.scala` 和 `LocalLogic.scala`。从 `packet_*` 追到 `dispatch_count`、`dispatch_payload`，再从头部连续已完成的指令追到 `commit_count`、`ArchWord`。把 lane 0 与 lane 1 的资源检查分别抄出来。
- **动手**　手推同组 `addi x5,x0,1; add x6,x5,x0` 的跨 lane RAW，再推同组两条写 `x5` 的 WAW。令 ROB 尾指针在最后一项，推双分派回绕。最后让队首未完成、第二项完成，计算本拍可提交数。
- **验收**　能解释第二 lane 为何受第一 lane 的分派和重命名影响、同拍提交如何保持顺序，以及为什么分派宽度和退休宽度需要分别读。

依照 [多发射架构和代码索引](../../ParaRisc/docs/architecture/dual-issue-overview.md)。

### Day 6 · 多路发射、写回、访存与恢复

- **读代码**　T3 `Core.scala` 的三组 IQ、`executing`、`select_valid`、`wb_*` 与 checkpoint、`Select.scala` 的年龄比较、`MulDiv.scala` 的取消、`DCache.scala` 的 miss 状态和 `Bus.scala` 的事务信用。默认两个整数端口和一个 LSU，新发射总上限为 3。对照整数 IQ 的最老就绪选择和访存组先选最老项再等待操作数的约束。
- **动手**　列出同拍两条 ALU 加一条 Load 的就绪条件，分别用发射上限 1、2、3 决定哪些候选入选。再让 MDU 响应与整数完成争用，并加入一次误预测和晚到 D-cache 响应。比较 T2 逐 bank owner 与 T3 Load 槽及 MSHR，标出 tag、信用和 squash 的所有者。
- **验收**　能分别数出分派、新发射、完成、退休事件。能从代码说明异步回包为何不占新的发射名额，Store 和已经发出的请求如何越过或响应恢复时钟边界。

依照 [T3 Core](../../ParaRisc/dual-issue-chisel/src/main/scala/tier3/Core.scala) · [T3 访存与端口索引](../../ParaRisc/docs/architecture/dual-issue-overview.md)。

### Day 7 · 参数从命令行到实际电路

- **读代码**　用两边的 `build.sbt`、`Generate`、`Common.scala` 追踪 CLI → `Config` → 合法性检查 → `Vec` 深度、位宽、端口屏蔽及 Cache 地址划分。T2 的 `issueWidth` 固定 1，`prfSize = 32 + rob` 表示架构字加 ROB 值字的派生规模。T3 的 `--prf` 独立配置推测值槽，另外有固定 32 项 ARF。T3 默认 `dispatch/commit/integerPorts/issue = 2/2/2/3`，分派、提交、整数端口各支持 1/2，总发射宽度支持 `1..integerPorts+1`。T2 I-cache 固定直接映射，D-cache 的 `--ways` 支持 1/2。T3 两缓存分别支持 1/2/4 路。
- **动手**　做一张参数表，列 CLI 名、默认值、范围、受影响模块、行为边界、可验证信号。至少追踪 ROB、IQ、PRF、四类宽度、I/D-cache 容量/相联度、bank、检查点、Load/Store 槽和 BTB。选 T3 默认与 `--issue-width 1` 或 `--prf 8` 做一次独立 elaboration。比较 `elaboration.json` 与实际选通、计数或槽映射逻辑。生成和复测命令见文末。
- **验收**　能解释 `--issue-width 1` 为什么仍可能保留两路整数候选和双提交，也能解释 T3 缩小 ROB 与单独缩小 PRF 的区别。闭卷用 Day 1 的 ADD 和 Day 4 的 Store/Load，各讲一遍 T2 和 T3 的流程。

参考 [参数定义](../../ParaRisc/docs/parameters.md) · [14 组参数敏感度和合法范围](../../ParaRisc/dual-issue-chisel/reports/requirements-2026-10-16/parameter-sensitivity.md)。

## 第二周 · IPC、频率与面积

### Day 8 · 建立可比较的性能与时序基线

- **读代码与报告**　读参考仓库根 `scripts/testcase.py`、`synth.py` 和阶段 5 的 `perf.log`、`report.json`、`timing.rpt`。找到动态指令数、周期、GEOMEAN、逻辑/时序/SRAM 面积、约束周期、setup slack、最小周期和 Fmax。课程 Tier2 要同时满足完整正确性、IPC GM ≥0.8450、面积 ≤18,000 μm² 与 Fmax ≥300 MHz，加分频点为 400/500 MHz。
- **动手**　从 v109 六项原始指令数与周期重算 IPC 和几何平均。用“运行时间 = 周期数 ÷ 实际时钟频率”分别判断降低周期与提高 Fmax 的意义。给历史 v109、新流程复测 v109 和 v110 各建一条记录，区分延迟 10/20，标出同流程可直接比较的两行。
- **验收**　能指出某个结果对应的源码、参数、RTL、测试集和综合流程。能解释为什么同一版本更换综合流程后可能出现更高 Fmax 和超限面积，以及为什么要把 IPC 与 Fmax 各自记录。

查阅 [v109 阶段 5 原始记录](../../ParaRisc/single-issue-chisel/reports/stage5/v109-final-cached-banked/summary.json) · [v109 复测](../../ParaRisc/single-issue-chisel/reports/remeasure-2026-10-21/report.md) · [v110](../../ParaRisc/single-issue-chisel/reports/area-recovery-2026-10-21/report.md) · [官方评分](https://github.com/ACMClassCourse-2025/RISC-V-CPU-2026/blob/main/README-ZH.md)。

### Day 9 · 前端 IPC：预测、重定向与供给

- **读代码与报告**　T2 `Predictor.scala`、`Cache.scala`、`PreparedQueue.scala`，分开看 BTB 的目标、BHT/局部历史的方向、RAS 的返回预测、取指响应修正和后端 redirect。对照阶段 1 的执行期训练与提前恢复，阶段 2 的 v72 RAS 写入流水与待写旁路，及团队 Frontend 的粘滞旧响应失效标记。
- **动手**　写一组循环分支和嵌套 call/return 的短 trace。记录预测 next PC、实际 next PC、训练接受、目标发布、RAS push/pop 和恢复之间的时钟差。挑一个可测的前端参数，如 `--history-bits 0` 相对默认，预先写下可能变化的 case、拟观察的事件及反例。时间允许时跑两个代表 case。
- **验收**　能区分减少误预测、缩短每次误预测罚时、减少 I-cache 供给空拍三条收益路径。证据只有总周期时，把具体归因记为待验证。

查阅 [阶段 1](../../ParaRisc/single-issue-chisel/reports/stage1/optimization-notes.md) · [阶段 2](../../ParaRisc/single-issue-chisel/reports/stage2/optimization-notes.md) · [团队预测器接口与历史验证](fetch.md)。

### Day 10 · 访存 IPC：L0、Store 缓冲、bank 与预取

- **读代码与报告**　追踪 T2 的 L0 命中/回填、Store-to-Load 转发、每 bank Store 缓冲、关键字优先、Load credit、流式预取。按阶段 1 的 v41、v58/v59、v64/v66 和阶段 2 的 v69b/v71 对照，分别找出减少等待与缩短组合路径的证据。再看 T3 的 D-cache 容量与相联度对照。
- **动手**　用三个例子找瓶颈：反复访问同一 cache set、连续跨行读、窄 Store 写入后立即读同字。标出 Demand miss、bank conflict、队列满、预取是否及时，以及未使用预取占用的总线。比较 T3 `default/dcache1024/dcache1` 的 qsort、rsort、vvadd 原始周期，验证同容量改相联度与缩小容量的差异。
- **验收**　能给出每种优化适合的访问模式、可能的面积/带宽代价，以及 flush、部分转发和背压下要复查的条件。能用候选 v41 或 v61 讲明为何必须保留失败记录。

查阅 [阶段 1 访存实验](../../ParaRisc/single-issue-chisel/reports/stage1/optimization-notes.md) · [阶段 2 预取训练](../../ParaRisc/single-issue-chisel/reports/stage2/optimization-notes.md) · [T3 逐项周期](../../ParaRisc/dual-issue-chisel/reports/requirements-2026-10-16/parameter-sensitivity.md)。

### Day 11 · 后端 IPC：发射窗口、端口、旁路与 MDU

- **读代码与报告**　重读 T2 的 `Operand.scala`、`IssueChoice.scala`、`MulDiv.scala` 和 T3 的全局发射裁剪与 PRF 所有权。对照 T3 `issue1/issue2/int1`、`rob16/prf8/prf64/iq2`。看 T2 阶段 4 的 v90 两位除法和 v91 商余数缓存，分别检查操作延迟、六项 IPC、Fmax 和取消验证。
- **动手**　用三组指令模拟压力来源：连续 RAW 链、多条独立 ALU、慢 Load/MDU 堵队首。给每组列出加宽发射、增加窗口、增加旁路或缩短运算延迟哪个更可能有效，并写出用于区分假设的占用、等待或利用率计数。重算 T3 `issue2` 与 `int1` 的 IPC 差值。
- **验收**　能解释为什么限制每拍新发射数和关闭物理执行端口会产生不同结果。能举出算术单元通过验证、基准周期不变，但 Fmax 下降的候选。

查阅 [T3 参数实验](../../ParaRisc/dual-issue-chisel/reports/requirements-2026-10-16/parameter-sensitivity.md) · [T2 阶段 4 对照](../../ParaRisc/single-issue-chisel/reports/stage4/comparison.md)。

### Day 12 · 频率：关键路径、寄存边界与局部逻辑

- **读代码与报告**　沿 `timing.rpt` 标出 startpoint、endpoint、主要组合单元、扇出和 slack，再回标 Chisel。顺序研究 v64 → v66 的逐 bank 地址准备、阶段 3 的寄存 squash mask、v79/v84 的 16/8 位发射 payload 分片，以及 v94 → v95 → v109 的队首预存、bank owner 提前匹配与局部就绪。对照 T3 的 `Distribution` 和可选寄存 redirect。
- **动手**　把 v94 的取指队首 → 重命名/ROB 读数 → 地址加法，与 v109 的 Load 返回 → 操作数旁路 → 地址加法画成两条路径。标出 v95 消掉的选择、随后暴露的返回 tag 扇出，以及 v109 实际 fire 才允许唤醒的条件。对比关键路径移动前后六项周期。
- **验收**　面对一个候选，能给出逻辑关系在哪拍算、何时寄存、相邻 ready/valid 是否变化、旧响应能否写回，以及优化后最慢路径转移到哪里。能解释分片更细或单独开启头部预存有时反而更慢的实例。

查阅 [阶段 3 恢复](../../ParaRisc/single-issue-chisel/reports/stage3/optimization-notes.md) · [阶段 4 分片](../../ParaRisc/single-issue-chisel/reports/stage4/optimization-notes.md) · [阶段 5 关键路径](../../ParaRisc/single-issue-chisel/reports/stage5/optimization-notes.md)。

### Day 13 · 面积与频率：综合层次、扇出与取舍

- **读代码与报告**　对读 v109/v110 冻结源的 `LocalLogic.scala`，定位 `LocalMask` 和 `LocalWord` 的层次属性变化。根据同流程归档比较组合、时序和 SRAM 面积，以及 2 ns 约束下 slack 和实际估计 Fmax。复核归档的 token 比较口径和逐项周期记录。再看 T3 默认完整 PPA 与参数矩阵覆盖范围。
- **动手**　手算 v109 新流程超出 Tier2 面积多少、v110 剩多少面积预算，再用最小可行周期复核 v110 的频率是否满足 400 MHz 加分门槛。把 v110、ROB16、IQ4/检查点2 放一张表，分别写延迟 10/20 IPC、面积、Fmax 和正确性状态。有时间可按文末模板复跑同一输入的 `diagnose` 与 `opt`，查阅两份报告。
- **验收**　能解释为什么仅放开两个小模块的层次限制就可能减少相邻 mux 和掩码逻辑，为什么这个案例用同一工具流程做对照，以及为什么指标齐全才能判断同一配置是否达标。

查阅 [v110 完整报告](../../ParaRisc/single-issue-chisel/reports/area-recovery-2026-10-21/report.md) · [T3 课程要求与验收](../../ParaRisc/dual-issue-chisel/reports/requirements-2026-10-16/report.md)。

### Day 14 · 完成一次 A/B 验证与闭卷复盘

- **选题**　只改一个已有参数。优先选 T2 `--history-bits 0`、T2 `--rob 16` 或 T3 `--dcache-ways 1`。用同一 revision 的默认配置作 A，单因素候选作 B。先写出预计改变的信号、可能受益/受损的两个 benchmark 和正确性边界。
- **动手**　分别生成 RTL 并核对 filelist 与配置，跑一个定向 case 后跑完整 correctness 和全部 perf，资源允许时补两份同模式综合。记录发生回归的 case 与关键路径。遇到工具、用例权限或长任务阻塞，可完成归档复核并记录本机缺失的实测项。
- **验收**　交一页 A/B 对照，包含每项周期和 IPC GM、正确性、面积/Fmax、关键路径及采用/拒绝/待测结论。闭卷画出两套流水线，用 ADD、Load miss + redirect、提交 Store 各讲一次。再任选一个 IPC 优化、一个频率优化和一个被拒绝的候选，解释它改了哪拍、如何验证、代价在哪里。

## 实验入口

以下命令在同级 **ParaRisc 仓库根目录**执行，适用于已经配置好课程 AppImage 或原生工具的环境。先用 `git status --short --branch`、`git rev-parse HEAD`、`git submodule status` 记录身份。若输出的 testcase 子模块行以 `-` 开头，按课程 README 初始化，或先用归档练习。使用不含中文的临时输出路径，规避归档中记录的 Yosys 路径问题。

```sh
study_out=$(mktemp -d /tmp/pararisc-study.XXXXXX)

# T2 从当前可编辑源码生成默认 A 和仅改变 ROB 深度的 B。
(cd single-issue-chisel && sbt -batch "run --out ${study_out}/t2-default")
(cd single-issue-chisel && sbt -batch "run --out ${study_out}/t2-rob16 --rob 16")

# T3 示例，只限制新发射总宽度。和 T3 默认组对照时再单独生成默认组。
(cd dual-issue-chisel && sbt -batch "run --out ${study_out}/t3-issue1 --issue-width 1")
cat "$study_out/t3-issue1/elaboration.json"

# 以 A 为例。用另一个 run_dir 重复同一流程即可测 B。
run_dir="$study_out/t2-default"
test -s "$run_dir/student_top.sv"
rg -n '^module student_top\b' "$run_dir/student_top.sv"
sha256sum "$run_dir/student_top.sv"
printf '%s\n' student_top.sv > "$run_dir/filelist.f"

make build FILELIST="$run_dir/filelist.f" BUILD="$run_dir/sim" JOBS=2
make test SIM="$run_dir/sim/sim" LATENCY=10 MAX_CYCLES=30000000 Case=correctness_add_to_100
make test SIM="$run_dir/sim/sim" LATENCY=10 MAX_CYCLES=30000000
make perf SIM="$run_dir/sim/sim" LATENCY=10 MAX_CYCLES=30000000
make synth FILELIST="$run_dir/filelist.f" SYNTH_OUT="$run_dir/synth" MODE=opt
```

直接 `sbt run` 使用可编辑源码。T2 的 `make generate` 经 `generate_baseline.py` 从冻结源码重建并发布已验收的基线。要做定向波形可给 `make run` 传 `PROGRAM`、`EXPECTED`、同一 `SIM` 及临时 `WAVE` 路径。对照延迟 20 归档时，A、B 都用 `LATENCY=20` 重跑。综合使用相同工具、库和约束，先用 `MODE=diagnose` 定位问题时，最终仍保留同条件的 `MODE=opt` 对比。 [参考仓库 Makefile](../../ParaRisc/Makefile) · [冻结基线生成脚本](../../ParaRisc/single-issue-chisel/scripts/generate_baseline.py)

## 每日记录模板

| 字段 | 要写的内容 |
| --- | --- |
| 源码锚点 | 工作树与 revision、相对路径、类或信号名、源码/RTL hash（若运行） |
| 一段逐拍时序 | 每一拍的队列占用、指令 tag、valid/ready/fire、谁持有 payload、哪个状态在上升沿更新 |
| 一个边界 | 满/空、回绕、同拍入出队、晚响应、背压或 flush 任选一项，写出会出错的条件及现有保护 |
| 实验结果 | 参数、工具/约束、子模块 revision、延迟、case、动态指令、周期、IPC、GM、逻辑/时序/SRAM 面积、Fmax、起点与终点。按当日目标填写，注明归档、当日实测或未测 |
| 复述与待核对项 | 合上文档讲 3 分钟，记录一个仍无法用源码或证据解释的问题 |

第 7 天把前七份记录合成两张流水线图和一张参数表。第 14 天加一份 A/B 对照、两条前后关键路径，以及采用和拒绝案例各一份短说明。
