# 双取指下，第三个发射口值得保留吗？

**建议保留默认三发射。** 为了判断能否缩小后端，我们把发射宽度从 3 降到 2，保持双取指、双分派和双退休。双发射能省下 637.452 μm²，但 IPC 几何平均只比阶段三门槛高 0.00097。以双发射为对照，三发射的 IPC 提高 **1.98%**，估算 Fmax 提高 **6.06%**，总面积增加 **3.88%**。

## 对照条件

2026-12-20，在同一份 [StudentTop](../../src/pararisc/StudentTop.scala#L48) 上分别指定 `--issue-width 2` 和 `--issue-width 3`。逐项核对 [生成器](../../src/pararisc/Generate.scala#L39) 输出的 `elaboration.json`，唯一不同的字段是 `issueWidth`。下文所有变化均按双发射 → 三发射计算。

| 模块 | 两组共同配置 |
| --- | --- |
| 前端 | 双取指，取指队列 8 项，I-cache 1 KiB 两路、32 B 行，BHT 256 项，BTB 32 项，64 项 1 位局部历史 |
| 乱序核心 | 双分派、双退休，ROB 32 项，generation 2 位，IQ 10 项 |
| 访存 | D-cache 4 KiB 两路、64 B 行、每路 4 个 bank，4 个 MSHR，Load 槽 8 个，Store 槽 16 个，普通 RAM 写缓冲开启，总线最多 16 笔在途请求 |

[整机回归脚本](../../tests/memory_system/run.py#L14)的 `dual` 配置还会改为单退休、ROB 13 项、IQ 6 项，并缩小访存队列。直接拿它与默认整机比较，会把这些变化也算进发射宽度的影响。

## 整机结果

两组均使用 10 拍外存延迟、2.0 ns 目标周期和课程 `MODE=opt` 展平综合。变化量由未舍入数值计算。

| 指标 | 双发射（对照） | 三发射（默认） | 变化 |
| --- | ---: | ---: | ---: |
| 正确性 | 19/19 | 19/19 | 全部通过 |
| 六项 IPC 几何平均 | 1.09946673 | 1.12122587 | +1.98% |
| 含 SRAM 总面积（μm²） | 16,431.442 | 17,068.894 | +3.88% |
| 组合逻辑（μm²） | 8,859.829 | 9,454.707 | +594.879 |
| 时序逻辑（μm²） | 5,496.952 | 5,539.525 | +42.574 |
| SRAM（μm²） | 2,074.662 | 2,074.662 | 0 |
| 估算 Fmax（MHz） | 513.54 | 544.68 | +6.06% |
| 最小周期（ns） | 1.94727 | 1.83594 | −0.11133 |
| 500 MHz 下最差 setup 余量（ps） | 52.817 | 164.924 | +112.107 |
| IPC × Fmax（百万指令/秒） | 564.62 | 610.71 | +8.16% |

**固定频率和跑到各自的频率上限，取舍不同。** 外存延迟均按 10 拍计算。固定在 500 MHz 时，三发射的吞吐量提高 1.98%，小于面积增幅，单位面积吞吐量下降 1.83%。若两组分别运行在各自的估算 Fmax，三发射的估算吞吐量提高 8.16%，单位面积吞吐量提高 4.12%。

按[课程评分标准](../../README-ZH.md#评分标准与时间安排)，两组本地结果均达到阶段三和 500 MHz 加分条件。保留三发射的主要理由是 IPC 相对 1.0985 的余量从 0.00097 扩大到 0.02273，500 MHz 下的时序余量也更大。

## 哪些程序受益

每项 IPC 等于动态指令数除以仿真周期数，再对六个未舍入的比值取几何平均。

| 用例 | 动态指令 | 双发射周期 | 三发射周期 | 双发射 IPC | 三发射 IPC | IPC 变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| perf_median | 6,961 | 7,407 | 7,179 | 0.939787 | 0.969634 | +3.18% |
| perf_multiply | 21,722 | 17,306 | 17,273 | 1.255172 | 1.257570 | +0.19% |
| perf_qsort | 139,900 | 147,806 | 144,140 | 0.946511 | 0.970584 | +2.54% |
| perf_rsort | 195,719 | 147,103 | 141,995 | 1.330490 | 1.378351 | +3.60% |
| perf_towers | 5,278 | 5,166 | 5,166 | 1.021680 | 1.021680 | 0.00% |
| perf_vvadd | 4,524 | 3,887 | 3,795 | 1.163880 | 1.192095 | +2.42% |

五项周期减少，`perf_towers` 持平。`perf_rsort` 收益最大，少跑 5,108 拍。`perf_multiply` 只少了 33 拍。单凭程序名称和总周期，无法判断其中有多少拍来自同时发射三条指令。

两组还通过了[整机定向测试](../../tests/memory_system/run.py#L31)，覆盖同址部分写前递、错路退出写、Load 与除法写回竞争，退出值均为 44122。外存延迟依次为 1、10、20、65 拍时，双发射耗时 95、147、189、445 拍，三发射耗时 95、139、189、445 拍。

## 为什么双取指能从三发射受益

每拍最多分派两条新指令，但 10 项 IQ 能保留前几拍等待操作数的指令。[操作数旁路](../../src/pararisc/Operand.scala#L69)可以在写回当拍唤醒多个等待者。例如，一条 Load 返回后，依赖它的 ADD、SUB 和另一条 Load 同时就绪。若没有未解决的老 Store 依赖，三个执行口也都可接收，三发射可以在同一上升沿将三条指令送入执行寄存器。双发射至少要让一条留在 IQ 中。

| 发射口 | 双发射 | 三发射 |
| --- | --- | --- |
| 0 | 整数、分支 | 整数、分支 |
| 1 | 整数、分支、访存或乘除 | 整数、分支 |
| 2 | 无 | 访存或乘除 |

两组都只有一个访存与乘除共享口，也都最多同拍发射两条普通整数指令。要用满三个发射口，必须有两条整数或分支指令与一条访存或乘除指令同时就绪。双分派和双退休仍把长期退休率限制在每拍两条。

[Core](../../src/pararisc/Core.scala#L274) 和 [IssueChoice](../../src/pararisc/IssueChoice.scala#L16) 还会随参数改变仲裁方式。双发射的第二口要排除第一口已选中的指令，端口停顿时先退出竞争。三发射的第三口与两个整数口候选集合互斥，可以独立选指。[执行口停顿](../../src/pararisc/Core.scala#L241)时，即使有 `grant`，该项也留在 IQ，原执行请求继续保持。发生冲刷时优先清空执行有效位。

[完成口仲裁](../../src/pararisc/Core.scala#L355)也有变化。双发射下，Load 返回会与第二口的整数结果竞争，乘除返回占用完成口 0。三发射下，Load 使用完成口 2，乘除返回占用完成口 1。实验测得的是调度、执行与写回一起变化后的整机收益。本次未统计每拍实际发射条数和各类写回冲突次数，无法拆分各自贡献。

## 面积与关键路径

新增面积中约 **93.3%** 来自组合逻辑，SRAM 面积不变。发射选择、[写回广播](../../src/pararisc/Common.scala#L25)和旁路都随发射宽度变化。本次只做了 `opt` 综合，没有逐模块分摊面积。

| 配置 | OpenSTA 最差路径 | 起止寄存器所在模块 |
| --- | --- | --- |
| 双发射 | `_231216_/QN → _231230_/D` | Core → Core |
| 三发射 | `_257218_/QN → _255269_/D` | ReorderBuffer → MultiPredictor |

按 `mapped.v` 和 `design.json` 的单元类型与引脚连接核对实例，再用寄存器的 `src` 行号回查生成的 RTL。两组最慢路径的端点变了。第三口并行仲裁、停顿判断位置改变都可能影响时序，但模块级定位无法证明双发射的最慢路径经过选择器，也无法把 **31.14 MHz** 的增幅归给某一处逻辑。

## 复现与核验

源码基线为 `23b503a215ada0f86bd4895078bd5d2e1c7e5155`。实测时仅 `Bus.scala` 和 `fetch/FetchTypes.scala` 有未提交的注释改动。随后从该提交的干净源码分别重新生成 RTL，两份 `student_top.sv` 的 SHA-256 均与对应实测输入一致。每份 `filelist.f` 只列出同目录的 `student_top.sv`。

| 参数 | `student_top.sv` SHA-256 |
| --- | --- |
| `--issue-width 2` | `abf76d899d8ee2ee09502b94d5ead71f502f770b79d4708fe71392718ff9341c` |
| `--issue-width 3` | `3359a6c085a4100e1bd3a106880b40630b9d33f54f9138dc61df648128f184b3` |

使用[项目工具链](../environment.md)中的 JDK 21、Mill 1.1.2、Scala 2.13.18、Chisel 7.7.0、firtool 1.139.0 和课程 AppImage 中的 Verilator 5.020、Yosys 0.63、ABC、ASAP7 RVT TT、OpenSTA 3.1.0。ABC 使用 `INVx1_ASAP7_75t_R` 驱动和 5 fF 负载。实测使用独立测试集副本，已核对 Git tree 与仓库锁定的 `29f980727f7d99a1842a58f34091c7579ba3fe85` 一致。

在仓库根目录用 Bash 运行下列命令。若测试集位于其他目录，先将 `TESTCASES` 设为其绝对路径。命令在临时目录展开指定版本，分别保存两组 RTL、仿真日志和综合报告。

```bash
set -euo pipefail
cases=${TESTCASES:-"$PWD/testcases"}
image="$PWD/cpu2026-tools-x86_64.AppImage"
test -d "$cases/perf_median"
test -x "$image"
out=$(mktemp -d)
echo "$out"
git archive 23b503a .mill-version Makefile config.mk build.mill src scripts tests/memory_system |
  tar -x -C "$out"
cd "$out"
for width in 2 3; do
  d="$out/w$width"
  make rtl RTL_DIR="$d/rtl" TOP_ARGS="--issue-width $width"
  sha256sum "$d/rtl/student_top.sv"
  filelist="$d/rtl/filelist.f"
  make build APPIMAGE="$image" FILELIST="$filelist" BUILD="$d/simobj" JOBS=2
  python3 - "$d" <<'PY'
import runpy, sys
from pathlib import Path
d = Path(sys.argv[1])
runpy.run_path("tests/memory_system/run.py")["directed"](d, d / "simobj/sim")
PY
  for target in perf test; do
    make "$target" SIM="$d/simobj/sim" BUILD="$d/simobj" TESTCASES="$cases" \
      LATENCY=10 MAX_CYCLES=20000000 | tee "$d/$target.log"
  done
  make synth APPIMAGE="$image" FILELIST="$filelist" SYNTH_OUT="$d/synth" \
    MODE=opt CLOCK_PERIOD_NS=2.0
done
```

对照 `w2/rtl/elaboration.json` 与 `w3/rtl/elaboration.json` 检查参数，用各组 `perf.log` 中的指令数和周期数复算 IPC。`synth/opt/report.json` 包含输入校验值、面积与时序，`timing.rpt` 保留最慢路径。重新综合后实例编号可能变化。

[返回多发射优化实验索引](README.md)
