# D-cache 从 4 KiB 扩至 8 KiB

**建议多发射整机保留 4 KiB。** 扩容主要改善了两个排序程序，六项 IPC 几何平均提高 0.75%，总面积增加 12.25%。两组都能达到 500 MHz，但 8 KiB 的 setup 余量只剩 37 ps。若分别按各自的估算 Fmax 运行，指令吞吐量反而降低约 5.81%。

## 对照条件

在同一份 [StudentTop](../../src/pararisc/StudentTop.scala) 上只改变 `--dcache-bytes`。核对两份 `elaboration.json`，仅 `bytes` 从 4096 变为 8192。

| 模块 | 两组共同配置 |
| --- | --- |
| 前端 | 双取指，取指队列 8 项，I-cache 1 KiB 两路、32 B 行，BHT 256 项，BTB 32 项，64 项 1 位局部历史 |
| 乱序核心 | 双分派、三发射、双退休，ROB 32 项，generation 2 位，IQ 10 项 |
| 访存 | D-cache 两路、64 B 行、每路 4 个 bank，4 个 MSHR，Load 槽 8 个，Store 槽 16 个，普通 RAM 写缓冲开启，总线最多 16 笔在途请求 |

[DCacheConfig](../../src/pararisc/D-cache.scala) 将组数从 32 增至 64，每个 32 位数据 bank 的深度从 128 增至 256。第 N 拍命中并握手，第 N+1 拍返回读数。回填、Store 授权、flush 和 AXI 握手规则均保持不变。

## 整机结果

以下为课程 `MODE=opt` 展平综合和 Verilator 仿真结果。目标周期 2.0 ns，外存延迟 10 拍。

| 指标 | 4 KiB 对照组 | 8 KiB 实验组 | 变化 |
| --- | ---: | ---: | ---: |
| 正确性 | 19/19 | 19/19 | 全部通过 |
| IPC 几何平均 | 1.12122587 | 1.12964134 | +0.75% |
| 总面积（μm²） | 17,068.894 | 19,159.707 | +12.25% |
| 组合逻辑（μm²） | 9,454.707 | 9,787.000 | +332.293 |
| 时序逻辑（μm²） | 5,539.525 | 5,922.104 | +382.579 |
| SRAM（μm²） | 2,074.662 | 3,450.603 | +1,375.941 |
| 估算 Fmax（MHz） | 544.68 | 509.20 | −6.51% |
| 最小周期（ns） | 1.83594 | 1.96387 | +0.12793 |
| 500 MHz 下最差 setup 余量（ps） | 164.924 | 37.090 | −127.834 |
| IPC × Fmax（百万指令/秒） | 610.71 | 575.21 | −5.81% |

固定在 500 MHz 时，两组都满足时序，8 KiB 有 0.75% 的同频收益。表中最后一行假设各自运行在估算上限，且外存延迟仍为 10 拍，仅用于比较吞吐量。按[课程评分标准](../../README-ZH.md#评分标准与时间安排)，两组本地结果均满足阶段三和 500 MHz 加分条件，扩容没有增加分数。

两组都在 1、10、20、65 拍延迟下通过了[整机定向测试](../../tests/memory_system/run.py)，检查多次 Store 写同一字节后的前递、错误路径退出写以及 Load 与除法的写回竞争。8 KiB 另通过了 [D-cache 独立测试](../../tests/dcache/run.py)的定向用例和 3,000 次随机操作。独立测试使用 8 个 Store 槽，表中的整机使用 16 个。

## 哪些程序受益

每项 IPC 用动态指令数除以仿真周期数，几何平均使用六个未舍入的比值。最后一列统计新分配 MSHR 的次数，按 4 KiB → 8 KiB 排列。

| 用例 | 动态指令 | 4 KiB 周期 | 8 KiB 周期 | 4 KiB IPC | 8 KiB IPC | MSHR 分配次数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| perf_median | 6,961 | 7,179 | 7,179 | 0.969634 | 0.969634 | 77 → 77 |
| perf_multiply | 21,722 | 17,273 | 17,273 | 1.257570 | 1.257570 | 27 → 27 |
| perf_qsort | 139,900 | 144,140 | 141,334 | 0.970584 | 0.989854 | 586 → 347 |
| perf_rsort | 195,719 | 141,995 | 138,242 | 1.378351 | 1.415771 | 1,327 → 957 |
| perf_towers | 5,278 | 5,166 | 5,166 | 1.021680 | 1.021680 | 8 → 8 |
| perf_vvadd | 4,524 | 3,795 | 3,801 | 1.192095 | 1.190213 | 77 → 77 |

- **qsort 与 rsort** 分别减少 2,806 和 3,753 拍，IPC 提高 1.99% 和 2.71%。两者的 MSHR 分配次数分别减少 239 和 370。每条 64 B 缓存行要读 16 个字，恰好对应 AXI 读地址握手减少的 3,824 次和 5,920 次。
- **vvadd** 多跑了 6 拍。缺失次数相同，回填期间命中读受阻从 56 拍增至 62 拍。同一路、同一 bank 的回填写优先于命中读。其余三个程序的周期数完全相同。

事件计数来自独立观察器，复用两组 Verilator 模型，逐项核对了退出值与课程脚本报告的周期数。每个非复位上升沿前统计 `io.miss` 和 `arvalid && arready`。前者包含推测访问，排除合并到已有 MSHR 的请求。回填冲突统计 `read.valid && hit && !read.ready` 中与回填同时发生的周期，已排除 Store 更新和同字无效回包。

## 面积增加在哪里

增加的 2,090.813 μm² 中，约 66% 来自 SRAM。组数翻倍后，每行 tag 从 21 位缩到 20 位，但总行数从 64 增到 128。tag 共增加 `128 × 20 − 64 × 21 = 1,216` 位，再加 64 个有效位和 32 个替换指针位，合计 1,312 位。网表中归属于 DCache 的触发器从 1,833 个增至 3,145 个，与计算一致。

另用 `MODE=diagnose` 保留层次复核。该模式下 `memory/lsu/cache` 子树面积从 2,791.849 增至 5,021.843 μm²，整机面积从 17,672.521 增至 19,898.301 μm²，Fmax 从 352.13 降至 346.06 MHz。两种模式的优化范围不同，前面的取舍依据仅使用 `opt`。

## 为什么频率降低

**两组最慢路径都从 ROB 队首指针出发，落在分支预测器的 BHT 更新端。** [ROB](../../src/pararisc/ReorderBuffer.scala#L114) 用 `head` 选择退休项，[Core](../../src/pararisc/Core.scala#L433) 从两条退休指令中优先选择较老的训练请求，[MultiPredictor](../../src/pararisc/fetch/MultiPredictor.scala#L62) 在同一拍用 PC 和历史索引并更新两位饱和计数器。

OpenSTA 在相同的 2.0 ns 约束下得到以下结果。两组最差路径的终点发生了变化，因此也对比了相同起止寄存器。

| 路径 | 4 KiB setup 余量（ps） | 8 KiB setup 余量（ps） |
| --- | ---: | ---: |
| `ROB.head[3] → counters[243][1]` | **164.924** | 130.107 |
| `ROB.head[3] → counters[31][0]` | 199.896 | **37.090** |
| 以 D-cache 数据 SRAM 为终点的最差路径 | 434.720 | 403.837 |
| 以 D-cache 数据 SRAM 为起点的最差路径 | 1,201.742 | 1,209.548 |

以 `counters[31][0]` 为终点时，两个版本都经过 30 个逻辑单元和 12 个缓冲器。下表比较同一对寄存器之间的延迟，单位为 ps。

| 延迟来源 | 4 KiB | 8 KiB | 增量 |
| --- | ---: | ---: | ---: |
| 起始触发器 clock-to-Q | 58.5 | 64.1 | +5.6 |
| 逻辑单元 | 1,128.1 | 1,241.0 | +112.8 |
| 缓冲器 | 557.7 | 603.3 | +45.6 |
| 数据到达时间 | 1,744.4 | 1,908.3 | +164.0 |

增量用未舍入值计算。同一对寄存器的数据到达时间增加约 164 ps。整机比较的是两组各自最慢路径的 setup 余量，减少约 128 ps。

两组的 ReorderBuffer、Core 和 MultiPredictor RTL 逐字节相同。Yosys 展平后由 ABC 做全局逻辑映射，实际网表在训练路径上的门型、负载和缓冲分布发生了变化。数据 SRAM 模型的 clock-to-Q 仅从 83.348 增至 85.487 ps，输入和输出路径都留有较大余量。**本次降频可以定位到映射后的训练路径，无法据此推断 D-cache 翻倍必然损失 35 MHz。**

后续可单独验证把预测器训练延后一拍的方案。它会改变相邻分支看到的预测器状态，需要同时复测预测命中率、IPC 和时序。本次没有实现或测量该方案。

## 复现与核验

源码版本为 `6fdac8a0c6c323b7a01f35a4e1cf416a170e8401`。实测快照带有本地注释，随后从该提交的干净源码重新生成了两组 RTL，`student_top.sv`、`filelist.f` 和 `elaboration.json` 均与实测输入逐字节一致。每份清单只列出同目录的 `student_top.sv`。

| D-cache | `student_top.sv` SHA-256 |
| --- | --- |
| 4 KiB | `3359a6c085a4100e1bd3a106880b40630b9d33f54f9138dc61df648128f184b3` |
| 8 KiB | `300255d05877ff1b2ce6d0e818fd9153aebfdf5364bba7c5078273bcb5437319` |

使用[项目工具链](../environment.md)中的 JDK 21、Mill 1.1.2、Scala 2.13.18、Chisel 7.7.0、firtool 1.139.0，课程 AppImage 中的 Verilator 5.020、Yosys 0.63、ABC、ASAP7 RVT TT 和 OpenSTA 3.1.0。测试集与仓库锁定的 `29f980727f7d99a1842a58f34091c7579ba3fe85` 一致，已核对 Git tree。

在该版本的仓库根目录用 Bash 运行以下命令。若测试集在其他目录，提前将 `TESTCASES` 设为其绝对路径。脚本将各组生成结果、仿真和综合输出分开保存。

```bash
set -euo pipefail
out=$(mktemp -d)
cases=${TESTCASES:-"$PWD/testcases"}
echo "$out"
for bytes in 4096 8192; do
  d="$out/$bytes"
  mkdir -p "$d"
  make rtl RTL_DIR="$d/rtl" TOP_ARGS="--dcache-bytes $bytes"
  sha256sum "$d/rtl/student_top.sv"
  filelist="$d/rtl/filelist.f"
  make build FILELIST="$filelist" BUILD="$d/sim" JOBS=2
  for target in test perf; do
    make "$target" SIM="$d/sim/sim" BUILD="$d/sim" TESTCASES="$cases" \
      LATENCY=10 MAX_CYCLES=20000000 | tee "$d/$target.log"
  done
  for mode in opt diagnose; do
    make synth FILELIST="$filelist" SYNTH_OUT="$d/synth" \
      MODE="$mode" CLOCK_PERIOD_NS=2.0
  done
done
```

命令覆盖课程整机测试和综合。事件计数与指定端点的路径分析需要额外采样。复查时可从 `synth/opt/report.json` 确认输入 SHA-256，从 `timing.rpt` 查看最慢路径。在相同网表和约束下，用 OpenSTA 的 `report_checks -path_delay max` 分别以 `-from` 和 `-to` 限定 `[get_cells {memory.lsu.cache.sram_fakeram*}]`，本次两组各匹配 32 个字节宽 SRAM 实例。

下表保留本次 `mapped.v` 的实例名，方便按起点和终点复查 BHT 路径。重新综合后编号可能变化，应先核对寄存器映射。

| D-cache | `ROB.head[3]` | `counters[243][1]` | `counters[31][0]` |
| --- | --- | --- | --- |
| 4 KiB | `_257218_` | `_255269_` | `_255692_` |
| 8 KiB | `_270484_` | `_268535_` | `_268958_` |

[返回多发射优化实验索引](README.md)
