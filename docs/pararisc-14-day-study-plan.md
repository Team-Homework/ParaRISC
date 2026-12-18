# ParaRISC 14 天学习计划

第一周从一条指令的生命周期入手，读通同一套 CPU 的单发射和多发射配置，再追踪参数如何改变 elaboration 后的电路。第二周按瓶颈读优化，用源码差异、逐拍时序、性能日志和 STA 报告解释每个候选为什么保留或淘汰。

每天按 **3 小时**安排：约 70 分钟读代码，70 分钟手推周期、看波形或跑小实验，40 分钟整理和闭卷复述。全量回归和综合可以后台运行。每天的最低交付是一份可以从源码复核的记录，格式见文末。

## 阅读入口

从 [StudentTop](../src/pararisc/StudentTop.scala) 进入 [Core](../src/pararisc/Core.scala) 和 [MemorySubsystem](../src/pararisc/MemorySubsystem.scala)。[build.mill](../build.mill) 读取 Scala 源码，由 [Generate](../src/pararisc/Generate.scala) 生成整机 RTL。

第 1 至 4 天用 `--dispatch-width 1 --issue-width 1 --commit-width 1` 手推单路流程，取指宽度默认跟随分派宽度。第 5 天起看整机默认配置，双取指、双分派、三发射、双退休。两种配置共用同一组 Scala 源码。

## 第一周 · 代码、时序与参数

### Day 1 · 顶层与一条 ADD 的全流程

- **读代码**　从 `StudentTop` 进入 `Core`，标出前端、I/D-Cache、`Bus` 及五个 AXI 通道。再沿 `Makefile → filelist.f → scripts/build.py → scripts/sim.cpp` 找到时钟、复位和退出值检查的位置。
- **动手**　拿 `addi x1,x0,3; addi x2,x0,5; add x3,x1,x2`，逐段记录 PC、译码字段、源标签、结果和退休条件。选一个合法 MMIO 退出程序，标出最后一个 `SW` 的地址、数据、strobe 和可见时机。若工具可用，在临时目录生成单发射 RTL 并构建仿真器，跑一个 correctness case 验证入口。
- **验收**　能从空白纸画出 Fetch → Decode/Dispatch → IQ → Execute → Writeback → Commit，指出哪些边是组合、哪些跨时钟沿。能分清一拍最多发射一条、同拍多路完成，以及按序退休。

入口见 [Core 的分派与退休](modules/core.md) · [访存路径](modules/lsu.md) · [课程说明](../README-ZH.md)。

### Day 2 · 单发射取指、译码与算术执行

- **读代码**　跟踪 `MultiFetchCache.scala` 的取指请求与回填、`FetchQueue.scala` 的入队和出队、`Decode.scala` 的立即数与控制信号、`Adder.scala` 的前缀加法和 `MulDiv.scala` 的多周期执行。把 ALU、分支、访存地址、MDU 四条路径各写成一行输入和输出。
- **动手**　挑 `ADDI`、`BLT`、`JALR`、`MULH`、`DIV` 分别追踪。手推一次 I-cache miss，记录地址接受、同步 SRAM、首字返回、其余 refill 和下游背压。另用除零和有符号最小值除以 −1 检查结果语义。
- **验收**　能从指令位域推至执行结果或实际 next PC，解释为什么队列输出有效仍可能停一拍，以及为什么首字可用与整行 refill 完成是两个事件。

对照 [团队 Fetch 文档](fetch.md) · [Decoder 文档](decoder.md) · [Execute 文档](modules/execute.md) · [SRAM 合约](sram.md)。

### Day 3 · 单发射重命名、唤醒、ROB 与恢复

- **读代码**　从 `Core.scala` 跟踪 `Rename`、`OperandEntry`、`IssueChoice` 和 `ReorderBuffer`。标出 RAT 的生产者映射、操作数旁路、ROB 结果槽和 Store 授权。查明分支在哪一拍比较目标，在哪一拍触发重定向。
- **动手**　设一条慢 `DIV` 在前，一条依赖其结果的 ADD 在后，再放一条独立 ADD 和一个对同一目的寄存器的年轻写入。手填至少 8 拍，追踪 RAW、WAW、就绪、写回和退休。再画一次误预测，加入一个延迟返回的被取消请求，标明旧结果如何被过滤。
- **验收**　能判断哪条可以越过未就绪项发射、哪条只能等队首退休。能说明回绕后识别新旧指令的依据，以及 ROB 的有限代际计数对响应排空有什么约束。

查阅 [ROB](modules/rob.md) · [寄存器重命名](modules/rat.md) · [操作数就绪](modules/operand.md)。

### Day 4 · 单发射 Load/Store 与 AXI

- **读代码**　从 `Core.scala` 的地址形成、推测写槽和 `storeAuthorize` 入手，接着读 `LoadStoreUnit.scala`、`LoadQueue.scala`、`StoreBuffer.scala`、`D-cache.scala` 和 `Bus.scala`。逐段确认地址、字节掩码、请求 tag、退休许可和响应归属分别由谁保存。
- **动手**　画 `SB base+1; LBU base+1` 和 `SH base+2; LW base`。分别推演完全覆盖转发、部分覆盖时等待其余字节和同 bank 冲突。补画三种情形下的总线时序，分别为 AW 先握手、W 先握手、Load miss 发出后 redirect 且 R 延迟返回。标出 AXI 对齐地址、lane、扩展方式以及哪些 payload 在背压期间必须保持。
- **验收**　能解释年轻 Load 为什么看到最近的有效旧 Store，部分覆盖时其余字节从哪里来。能解释 Store 何时获得不可撤销的权限、旧 Load 响应如何排空，以及错路径上的 MMIO Store 为什么无法结束运行。

查阅 [AXI4-Lite 合约](axi4-lite.md) · [Load/Store](modules/lsu.md) · [总线](modules/bus.md)。

### Day 5 · 多发射前端、双分派与双提交

- **读代码**　从 `MultiFrontend` 输出的两条指令跟到 `Core` 中各 lane 的 `prefixReady` 和 `allocate.fire`，再由 `popCount` 回到取指队列。比较两条指令的 ROB、IQ 和 Store 槽需求，沿 `retire.fire` 找到 ARF 的写入条件。
- **动手**　手推同组 `addi x5,x0,1; add x6,x5,x0` 的跨 lane RAW，再推同组两条写 `x5` 的 WAW。令 ROB 尾指针在最后一项，推双分派回绕。最后让队首未完成、第二项完成，计算本拍可提交数。
- **验收**　能解释第二 lane 为何受第一 lane 的分派和重命名影响、同拍提交如何保持顺序，以及为什么分派宽度和退休宽度需要分别读。

查阅 [前端时序](modules/multi-frontend.md) · [架构寄存器堆](modules/arf.md) · [ROB](modules/rob.md)。

### Day 6 · 多路发射、写回、访存与恢复

- **读代码**　查看 `Core.scala` 的 `integerCandidates`、`lastPortCandidates` 和 `execHold`。默认两个整数口和一个访存与乘除共享口。沿 `IssueChoice` 的 `grant` 追到执行寄存器，再看 `MulDiv`、`LoadQueue` 在冲刷和写回冲突时如何处理结果。
- **动手**　列出同拍两条 ALU 加一条 Load 的就绪条件，分别用发射上限 1、2、3 决定哪些候选入选。再让 MDU 响应与整数完成争用，并加入一次误预测和晚到 D-cache 响应。在 Load 槽、MSHR 和响应队列中分别标出何时能释放对应的状态。
- **验收**　能分别数出分派、新发射、完成、退休事件。能从代码说明异步回包为何不占新的发射名额，Store 和已经发出的请求如何越过或响应恢复时钟边界。

查阅 [发射选择](modules/issue-choice.md) · [乘除单元](modules/muldiv.md) · [D-Cache](modules/dcache.md)。

### Day 7 · 参数从命令行到实际电路

- **读代码**　从 `Generate.scala` 的选项解析追到 `StudentTop` 的默认值、各配置类的合法性检查和 `Vec` 深度。分派和退休宽度各支持 1、2，发射宽度支持 1 至 3。I/D-Cache 各支持 1、2、4 路。
- **动手**　做一张参数表，列出 CLI 名、默认值、范围、受影响模块和可验证信号。至少追踪 ROB、IQ、四类宽度、缓存容量与相联度、bank、Load/Store 槽和 BTB。生成默认配置与仅设 `--issue-width 1` 的电路，比较 `elaboration.json` 和实际执行端口。
- **验收**　解释为什么只限制发射宽度仍可双分派和双退休，以及推测值存储容量为何随 ROB 深度变化。闭卷用 Day 1 的 ADD 和 Day 4 的 Store/Load，各讲一遍单路与默认配置的流程。

参数定义见 [Common.scala](../src/pararisc/Common.scala)、[MultiFetchConfig.scala](../src/pararisc/fetch/MultiFetchConfig.scala) 和 [D-cache.scala](../src/pararisc/D-cache.scala)。

## 第二周 · IPC、频率与面积

### Day 8 · 建立可比较的性能与时序基线

- **读代码与报告**　读 `testcase.py`、`synth.py` 和整机实验记录。找到动态指令数、周期、IPC 几何平均、逻辑和 SRAM 面积、约束周期、setup slack、最小周期及 Fmax。
- **动手**　用六项动态指令数与周期重算 IPC 和几何平均。再按“运行时间 = 周期数 ÷ 时钟频率”估算各程序的耗时，分别列出 `opt` 和 `diagnose` 的测量条件。
- **验收**　能指出某个结果对应的源码、参数、RTL、测试集和综合流程。能解释为什么同一版本更换综合流程后可能出现更高 Fmax 和超限面积，以及为什么要把 IPC 与 Fmax 各自记录。

查阅 [默认配置逐项性能](modules/memory-results.md#默认配置逐项性能) · [结构重构前后](modules/memory-results.md#结构重构前后)。

### Day 9 · 前端 IPC：预测、重定向与供给

- **读代码与报告**　读 `MultiPredictor.scala`、`MultiFetchCache.scala` 和 `FetchQueue.scala`。分开追踪 JALR 的 BTB 查找、条件分支的方向预测、回填和后端重定向。
- **动手**　写一组循环分支和间接跳转的短 trace。记录预测 next PC、实际 next PC、退休训练和下一次查表之间的时钟差。在回填过程中插入一次重定向，检查旧响应写入哪一行、哪些指令允许入队。
- **验收**　能区分减少误预测、缩短每次误预测罚时、减少 I-cache 供给空拍三条收益路径。证据只有总周期时，把具体归因记为待验证。

查阅 [前端内部实现](modules/multi-frontend.md#内部实现) · [前端生成与验证](modules/multi-frontend.md#生成与验证)。

### Day 10 · 访存 IPC：写缓冲、bank 与缺失合并

- **读代码与报告**　沿 `StoreForward` 追踪字节覆盖，沿 `LoadQueue` 和 `DCache` 追踪同字缺失合并、关键字返回及整行回填。比较已返回的字和仍在等待的字何时可以交付。
- **动手**　分别推演反复访问同一组、连续跨行读、窄 Store 后立即读取同字。记录 bank 冲突、MSHR 占用和前递掩码，检查已授权写遇到总线背压时保存在何处。
- **验收**　能解释哪些请求可合并、部分覆盖时如何补齐剩余字节，以及冲刷后哪些响应仍需排空。

查阅 [数据缓存](modules/dcache.md) · [同一地址的读写](modules/lsu.md#同一地址的读写)。

### Day 11 · 后端 IPC：发射窗口、端口、旁路与 MDU

- **读代码与报告**　读 `Operand.scala`、`IssueChoice.scala`、`MulDiv.scala` 和 `Core.scala`。跟踪唤醒、端口选择、乘除结果复用与取消。对比整机实验中 ROB 为 32 项和 16 项时的 IPC。
- **动手**　用连续 RAW 链、多条独立 ALU、慢 Load 或 MDU 堵住队首这三组指令模拟压力。分别记录 IQ 就绪项数、ROB 占用和执行口停顿，判断哪一种限制了吞吐。
- **验收**　说明缩小 ROB 和减少发射口分别影响哪些周期，解释为什么多个参数一起变化时无法单独判断每项收益。

查阅 [整机迭代记录](modules/memory-results.md#迭代记录) · [发射选择](modules/issue-choice.md) · [乘除单元](modules/muldiv.md)。

### Day 12 · 频率：关键路径、寄存边界与局部逻辑

- **读代码与报告**　沿 `timing.rpt` 标出 startpoint、endpoint、主要组合单元、扇出和 slack。对照保留层次的诊断报告，定位相关的 Chisel 模块。
- **动手**　画出从 IQ 就绪判断到执行寄存器、从 Load 返回到操作数唤醒的两段数据流。标出组合选择和寄存边界，再检查报告中实际最慢的路径。缺少网表映射时，把无法定位的端点单独记下。
- **验收**　解释在哪一拍计算、何时寄存、相邻 ready/valid 如何配合，以及旧响应如何被过滤。

查阅 [重构前的综合与时序](modules/memory-results.md#重构前的综合与时序) · [前端与队列重构](modules/memory-results.md#前端与队列重构)。

### Day 13 · 面积与频率：综合层次、扇出与取舍

- **读代码与报告**　从 `LocalLogic.scala` 找出综合层次属性。用相同约束下的整机记录比较组合、时序和 SRAM 面积，检查建立时间裕量与最小周期。
- **动手**　用三类面积的和复核总面积，用 `1000 / 最小周期(ns)` 复核 MHz。选取两轮重构，把正确性、六项周期、面积和频率放入同一张表。
- **验收**　解释为什么相同周期数仍可能对应不同运行时间，以及为什么要用同一配置判断各项指标是否同时达标。

查阅 [整机实验](modules/memory-results.md) · [SRAM 面积与时序](sram.md)。

### Day 14 · 完成一次 A/B 验证与闭卷复盘

- **选题**　只改一个已有参数。优先选 `--history-bits 0`、`--rob 16` 或 `--dcache-ways 1`。用同一 revision 的默认配置作 A，单因素候选作 B。先写出预计改变的信号、可能受益/受损的两个 benchmark 和正确性边界。
- **动手**　分别生成 RTL 并核对 filelist 与配置，跑一个定向 case 后跑完整 correctness 和全部 perf，资源允许时补两份同模式综合。记录发生回归的 case 与关键路径。遇到工具、用例权限或长任务阻塞，可完成归档复核并记录本机缺失的实测项。
- **验收**　交一页 A/B 对照，包含每项周期和 IPC GM、正确性、面积/Fmax、关键路径及采用/拒绝/待测结论。闭卷画出两套流水线，用 ADD、Load miss + redirect、提交 Store 各讲一次。再任选一个 IPC 优化、一个频率优化和一个被拒绝的候选，解释它改了哪拍、如何验证、代价在哪里。

## 实验入口

在项目根目录执行，先用 `git status --short --branch`、`git rev-parse HEAD` 和 `git submodule status` 记录版本。若测试子模块尚未初始化，按课程说明配置后再跑用例。以下示例只改变 ROB 深度。

```sh
set -e
study_out=$(mktemp -d)

make rtl RTL_DIR="$study_out/default"
make rtl RTL_DIR="$study_out/rob16" TOP_ARGS="--rob 16"

for run_dir in "$study_out/default" "$study_out/rob16"; do
  cat "$run_dir/elaboration.json" "$run_dir/filelist.f"
  rg -n '^module student_top\b' "$run_dir/student_top.sv"
  sha256sum "$run_dir/student_top.sv"
  make build FILELIST="$run_dir/filelist.f" BUILD="$run_dir/sim" JOBS=2
  make test SIM="$run_dir/sim/sim" LATENCY=10 MAX_CYCLES=30000000 Case=correctness_add_to_100
  make test SIM="$run_dir/sim/sim" LATENCY=10 MAX_CYCLES=30000000
  make perf SIM="$run_dir/sim/sim" LATENCY=10 MAX_CYCLES=30000000
  make synth FILELIST="$run_dir/filelist.f" SYNTH_OUT="$run_dir/synth" MODE=opt
done
```

每组使用独立目录，`make rtl` 自动生成 `filelist.f`。要看波形，可给 `make run` 传 `PROGRAM`、`EXPECTED`、同一 `SIM` 及临时 `WAVE` 路径。两组使用相同的延迟、工具、库和约束。可用 `MODE=diagnose` 定位问题，最终按 `MODE=opt` 比较。

## 每日记录模板

| 字段 | 要写的内容 |
| --- | --- |
| 源码锚点 | 工作树与 revision、相对路径、类或信号名、源码/RTL hash（若运行） |
| 一段逐拍时序 | 每一拍的队列占用、指令 tag、valid/ready/fire、谁持有 payload、哪个状态在上升沿更新 |
| 一个边界 | 满/空、回绕、同拍入出队、晚响应、背压或 flush 任选一项，写出会出错的条件及现有保护 |
| 实验结果 | 参数、工具/约束、子模块 revision、延迟、case、动态指令、周期、IPC、GM、逻辑/时序/SRAM 面积、Fmax、起点与终点。按当日目标填写，注明归档、当日实测或未测 |
| 复述与待核对项 | 合上文档讲 3 分钟，记录一个仍无法用源码或证据解释的问题 |

第 7 天把前七份记录合成两张流水线图和一张参数表。第 14 天加一份 A/B 对照、两条前后关键路径，以及采用和拒绝案例各一份短说明。
