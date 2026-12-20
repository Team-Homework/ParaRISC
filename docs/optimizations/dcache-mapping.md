# D-cache 的两路 LRU、XOR 映射与 Victim Cache 对比

**建议优先采用两路 LRU。** 相比当前的轮换替换（RR），LRU 复用每组已有的 1 位指针，六项测试少回填 197 行（−9.37%），IPC 几何平均提高 0.38%。其中 189 行来自 `rsort`，这个程序节省了 3,033 拍。主线仍使用 RR，以下改动只在实验副本中验证。

## 八组整机结果

2026-12-20，在相同的三发射整机上比较 LRU、XOR 和 4 项 Victim Cache（VC）的全部八种组合。未标 LRU 的组采用 RR，未标 XOR 的组以地址位 `[10:6]` 直接选组。**每组均通过 19/19 项正确性测试和 6/6 项性能测试。**

| 方案 | IPC 几何平均 | IPC 变化 | 含 SRAM 面积（μm²） | Fmax（MHz） | 500 MHz 余量（ps） | IPC × Fmax（MIPS） |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| RR（基线） | 1.12122587 | — | 17,068.894 | 544.68 | +164.924 | 610.71 |
| LRU | 1.12546322 | +0.378% | 17,043.277 | 552.62 | +190.864 | 621.95 |
| XOR | 1.12144608 | +0.020% | 17,013.271 | 547.59 | +174.504 | 614.10 |
| LRU + XOR | 1.12582476 | +0.410% | 17,073.268 | 497.57 | −9.701 | 560.18 |
| VC | 1.12542026 | +0.374% | 17,747.290 | 501.71 | +7.523 | 564.64 |
| LRU + VC | 1.12563774 | +0.393% | 17,713.173 | 526.75 | +102.332 | 592.93 |
| XOR + VC | 1.12577173 | +0.405% | 17,657.448 | 552.92 | +192.200 | 622.46 |
| LRU + XOR + VC | 1.12598795 | +0.425% | 17,756.797 | 538.38 | +143.302 | 606.21 |

Verilator 按 10 拍外存延迟运行。逐项 IPC 为动态指令数除以周期数，几何平均和变化量使用未舍入的比值。IPC 变化以 RR 为基线。面积和估算 Fmax 来自课程 `MODE=opt` 展平综合，目标周期 2.0 ns。最后一列假设各组运行在各自的估算 Fmax，外存延迟仍固定为 10 拍。在这一假设下，LRU 相对 RR 的吞吐量提高了 1.84%。

- **固定在 500 MHz** 时，三者组合的 IPC 最高，但比 LRU 只高 0.047%，面积多 713.52 μm²。LRU + XOR 在 500 MHz 下差 9.701 ps，未满足该频率的时序要求。
- **按估算 Fmax 比吞吐量**，XOR + VC 以 622.46 MIPS 居首。LRU 达到 621.95 MIPS，仅相差约 0.08%，少用 614.17 μm²。两组 Fmax 只差 0.30 MHz，单次综合不足以确认排名能稳定复现。
- **只看面积**，XOR 最小，比 LRU 少 30.01 μm²。它相对 RR 的 IPC 增幅只有 0.020%。

## 哪些访问受益

### LRU 保住刚用过的行

以同组的 A、B、C 三条缓存行为例。假设从空组开始，各次缺失都已完成回填，依次读取 A、B、A、C、A。[基线的替换指针](../../src/pararisc/D-cache.scala#L234)只在分配时推进。第三次读取 A 命中，指针仍指向 A 所在的路，随后 C 覆盖 A，最后一次访问再次缺失。LRU 在第三次读取时把 B 标为下一替换对象，最后一次读取 A 就能命中。

实际运行还要考虑[回填锁定](../../src/pararisc/D-cache.scala#L169)。两种策略都优先选未锁定的空路，不能替换在途行。LRU 在读握手时记录最近使用的路，包括合并到 MSHR、读取已回填字和当拍旁路。新分配沿用原指针更新规则，Store 确认不更新读访问顺序。

| 用例 | RR 周期 | LRU 周期 | 节省周期 | RR IPC | LRU IPC | 少回填行数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| `perf_qsort` | 144,140 | 143,990 | 150 | 0.970584 | 0.971595 | 8 |
| `perf_rsort` | 141,995 | 138,962 | 3,033 | 1.378351 | 1.408435 | 189 |

其余四项的周期与回填次数均不变。基线已有 [4 项 MSHR 和关键字优先回填](dcache-mshr.md)，回填可与计算和其他访问重叠，回填次数的降幅不能直接换算成 IPC 增幅。

### XOR 改变冲突分布

本次选组公式为 `addr[10:6] ^ addr[15:11]`。例如 `0x10000` 和 `0x10800` 相隔 2 KiB，直接索引都落在第 0 组，XOR 后分别落在第 0、1 组。与此同时，`0x10840` 从第 1 组移入第 0 组，与 `0x10000` 同组。两路可以同时容纳同组的两行，第三条活跃行才会造成替换压力。

与 RR 相比，单用 XOR 时，`qsort` 多回填 9 行、多用 208 拍，`rsort` 多回填 3 行、多用 96 拍。`towers` 回填次数不变，少用 17 拍。六项几何平均给每个程序相同权重，因而总回填增加 12 行时 IPC 仍略有上升。这一结论只适用于本次选择的地址位和测试集。

### Victim Cache 与 LRU 的收益重叠

| 方案 | qsort 回填 | rsort 回填 | 六项总回填 | 返回字数 | VC 命中（qsort / rsort） |
| --- | ---: | ---: | ---: | ---: | ---: |
| RR（基线） | 586 | 1,327 | 2,102 | 33,632 | — |
| LRU | 578 | 1,138 | 1,905 | 30,480 | — |
| XOR | 595 | 1,330 | 2,114 | 33,824 | — |
| LRU + XOR | 584 | 1,136 | 1,909 | 30,544 | — |
| VC | 577 | 1,129 | 1,895 | 30,320 | 9 / 198 |
| LRU + VC | 570 | 1,128 | 1,887 | 30,192 | 8 / 10 |
| XOR + VC | 585 | 1,136 | 1,910 | 30,560 | 10 / 194 |
| LRU + XOR + VC | 577 | 1,135 | 1,901 | 30,416 | 7 / 1 |

其余四项在所有组中的新回填行数相同，`median` 为 77，`multiply` 为 27，`towers` 为 8，`vvadd` 为 77，均无 VC 命中。独立观察器在每个非复位上升沿前采样。新回填按 D-cache 的 `io.miss` 统计，包含推测读，排除合并到已有 MSHR 的读和完全由 Store 前递的读。VC 命中只统计实际握手的读。各项退出值和周期均与课程仿真一致，每次新回填收到 16 个字。

**RR 下 VC 命中 207 次，换成 LRU 后只命中 18 次。** 其中 `rsort` 从 198 次降至 10 次。相对单独 LRU，再加 VC 少回填 18 行，IPC 仅提高 0.0155%，整机面积增加 669.90 μm²。已有 LRU + XOR 时，VC 只命中 8 次。

<details>
<summary>六项性能程序的动态指令数、周期和 IPC</summary>

各列省略用例名前缀 `perf_`。第一张表给出动态指令数和各组周期，第二张表给出逐项 IPC。

| 方案 | median | multiply | qsort | rsort | towers | vvadd |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 动态指令数 | 6,961 | 21,722 | 139,900 | 195,719 | 5,278 | 4,524 |
| RR（基线） | 7,179 | 17,273 | 144,140 | 141,995 | 5,166 | 3,795 |
| LRU | 7,179 | 17,273 | 143,990 | 138,962 | 5,166 | 3,795 |
| XOR | 7,179 | 17,273 | 144,348 | 142,091 | 5,149 | 3,795 |
| LRU + XOR | 7,179 | 17,273 | 144,124 | 139,023 | 5,149 | 3,795 |
| VC | 7,179 | 17,273 | 143,995 | 138,989 | 5,166 | 3,795 |
| LRU + VC | 7,179 | 17,273 | 143,853 | 138,965 | 5,166 | 3,795 |
| XOR + VC | 7,179 | 17,273 | 144,144 | 139,043 | 5,149 | 3,795 |
| LRU + XOR + VC | 7,179 | 17,273 | 143,978 | 139,043 | 5,149 | 3,795 |

| 方案 | median | multiply | qsort | rsort | towers | vvadd |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| RR（基线） | 0.969634 | 1.257570 | 0.970584 | 1.378351 | 1.021680 | 1.192095 |
| LRU | 0.969634 | 1.257570 | 0.971595 | 1.408435 | 1.021680 | 1.192095 |
| XOR | 0.969634 | 1.257570 | 0.969186 | 1.377420 | 1.025053 | 1.192095 |
| LRU + XOR | 0.969634 | 1.257570 | 0.970692 | 1.407817 | 1.025053 | 1.192095 |
| VC | 0.969634 | 1.257570 | 0.971562 | 1.408162 | 1.021680 | 1.192095 |
| LRU + VC | 0.969634 | 1.257570 | 0.972521 | 1.408405 | 1.021680 | 1.192095 |
| XOR + VC | 0.969634 | 1.257570 | 0.970557 | 1.407615 | 1.025053 | 1.192095 |
| LRU + XOR + VC | 0.969634 | 1.257570 | 0.971676 | 1.407615 | 1.025053 | 1.192095 |

</details>

## 面积和时序

将 RR 和 LRU 各自用于展平综合的 RTL 另跑 `MODE=diagnose`，提取 `student_top/memory/lsu/cache` 子树。以下面积单位均为 μm²。

| 分层 DCache | 组合 | 时序 | SRAM | 总面积 |
| --- | ---: | ---: | ---: | ---: |
| RR（基线） | 845.538 | 570.370 | 1,375.941 | 2,791.849 |
| LRU | 857.639 | 570.370 | 1,375.941 | 2,803.950 |

LRU 的 D-cache 组合逻辑增加 **12.101 μm²**，时序逻辑和 SRAM 面积相同。整机 `opt` 结果却减少了 **25.617 μm²**。展平和分层综合的优化边界不同，不能把整机面积下降解释为替换电路本身变小。

VC 组每个 32 位 bank 从 128 字增至 136 字，8 个 bank 共增加 256 B，对应 **85.996 μm²** SRAM。单独加 VC 时整机面积增加 678.396 μm²，余下的逻辑面积变化包含行指针、额外 tag、比较和选路，以及全局映射差异。

<details>
<summary>八组展平综合的面积分解和 OpenSTA 最差 setup 路径</summary>

| 方案 | 组合 | 时序 | SRAM | 最差路径起点 → 终点 | 终点模块 |
| --- | ---: | ---: | ---: | --- | --- |
| RR（基线） | 9,454.707 | 5,539.525 | 2,074.662 | `_257218_/QN` → `_255269_/D` | MultiPredictor |
| LRU | 9,429.090 | 5,539.525 | 2,074.662 | `_256518_/QN` → `_244508_/D` | Core |
| XOR | 9,399.084 | 5,539.525 | 2,074.662 | `_258921_/QN` → `_257359_/D` | MultiPredictor |
| LRU + XOR | 9,459.081 | 5,539.525 | 2,074.662 | `_257575_/QN` → `_255775_/D` | MultiPredictor |
| VC | 9,876.230 | 5,710.403 | 2,160.658 | `_269778_/QN` → `_267858_/D` | MultiPredictor |
| LRU + VC | 9,842.112 | 5,710.403 | 2,160.658 | `_270765_/QN` → `_269072_/D` | MultiPredictor |
| XOR + VC | 9,786.388 | 5,710.403 | 2,160.658 | `_268900_/QN` → `_255270_/D` | Core |
| LRU + XOR + VC | 9,885.736 | 5,710.403 | 2,160.658 | `_269639_/QN` → `_267924_/D` | MultiPredictor |

通过 `mapped.v` 和 `design.json` 的单元类型、引脚连接及源码位置回查 `student_top.sv`。八条路径均从 ReorderBuffer 出发，终点为 Core 或 MultiPredictor。每组只做了一次展平综合，采用理想时钟且未计布线寄生。路径端点不足以确定中间所有组合逻辑的归属，也无法将 LRU + XOR 的降频直接归因于索引上的 XOR 门。

</details>

## 实验边界与验证

| 模块 | 固定参数 |
| --- | --- |
| [乱序核心](../../src/pararisc/StudentTop.scala) | 双分派、三发射、双退休，ROB 32 项，generation 2 位，IQ 10 项 |
| 前端 | 双取指，取指队列 8 项，I-cache 1 KiB 两路、32 B 行，BHT 256 项，BTB 32 项，64 项 1 位局部历史 |
| [访存系统](../../src/pararisc/LoadStoreUnit.scala) | 主缓存 4 KiB 两路、32 组、64 B 行，每物理路 4 个 bank，4 项 MSHR，Load 槽 8 个，Store 槽 16 个，普通 RAM 写缓冲开启，总线最多 16 笔在途请求 |

实验仅改变临时副本的 [D-cache.scala](../../src/pararisc/D-cache.scala)。命中读在第 N 拍握手，N+1 拍返回。Store 授权、AXI、flush 后排空旧回填、整行成功后才发布等规则保持不变。

- **XOR** 保留 `addr[31:11]` 作为 tag，bank 仍由字号低两位选择。查询、MSHR 锁定、SRAM 寻址、回填和 Store 更新使用一致的组号。重构被驱逐的行地址时再异或一次，恢复原索引。
- **VC** 采用 4 项全相联独占结构，空项优先，满时轮换。主阵列与 VC 并行比较。VC 命中且组内有可用路时，交换物理行指针及归属信息。若两路均被锁定，直接从 VC 读出，不移动该行。成功的 Store 确认按字节掩码更新命中位置，端口冲突按物理路和 bank 判断。含 VC 时数据容量为 4.25 KiB，结果同时反映容量增加和映射变化。

每组均通过[整机定向测试](../../tests/memory_system/run.py)的 1、10、20、65 拍延迟配置，退出值均为 44122。另用各组生成的 DCache 独立运行定向检查和 5,000 轮随机访存，覆盖同组替换、2 KiB 步长、两路锁定、部分写、flush 与回包同拍、复位、错误回填和背压。该独立测试使用实验专用驱动，下面的复现命令覆盖整机结果和回填计数。

## 复现与核验

2026-12-20 测量的源码基线为 `f5041384857fd56b4a36347fa8e53a39df8019c4`。实测工作树另有 `Bus.scala`、`D-cache.scala` 和 `fetch/FetchTypes.scala` 的注释改动。从干净提交按下方步骤重新生成后，八组的 `student_top.sv`、`filelist.f` 和 `elaboration.json` 均与各自的实测输入逐字节一致。八组的 `elaboration.json` 相同，必须同时核对策略、补丁和 RTL 哈希。

[工具链](../environment.md)为 JDK 21、Mill 1.1.2、Scala 2.13.18、Chisel 7.7.0、firtool 1.139.0。课程 AppImage 提供 Verilator 5.020、Yosys 0.63、ABC、ASAP7 RVT TT 和 OpenSTA 3.1.0。ABC 输入驱动为 `INVx1_ASAP7_75t_R`，输出负载 5 fF。实测时测试子模块未初始化，使用已有测试副本，Git tree 为 `0469c11443a9e61d2daa52bc0f6e6abdef5faba6`，与锁定提交 `29f980727f7d99a1842a58f34091c7579ba3fe85` 的项目记录一致。

<details>
<summary>第一步，在临时目录生成八组 RTL 并校验 SHA-256</summary>

在包含本文的仓库根目录用 Bash 执行，几个步骤共用同一个 shell。`rr` 是未经改动的对照组。`l`、`x`、`v` 分别代表 LRU、XOR、VC。补丁按顺序应用到同一份临时源码，`v` 及后续组使用带 VC 的版本，`CACHE_POLICY` 只控制 LRU 和 XOR。两段补丁仅适用于表中的 D-cache 参数。

```bash
set -euo pipefail
doc=docs/optimizations/dcache-mapping.md
out=$(mktemp -d)
echo "$out"
awk '/^```diff$/ {n++; active=1; next} /^```$/ {active=0} active && n==1' "$doc" > "$out/policy.diff"
awk '/^```diff$/ {n++; active=1; next} /^```$/ {active=0} active && n==2' "$doc" > "$out/vc.diff"
cat > "$out/hashes" <<'HASHES'
3359a6c085a4100e1bd3a106880b40630b9d33f54f9138dc61df648128f184b3  rr/rtl/student_top.sv
c836b7f426ba950551bfd991c62addddbd84c4cbfb2bb771bce38b1833969319  l/rtl/student_top.sv
1f9803d6ae9bd709f73cc6d5ff0e3099e2b61d72263c695104f9b1aee40ee8cc  x/rtl/student_top.sv
b847b1168649bc58156d14058c4ab5ea0a61e0bc244e57f6a28caea7fa405a79  lx/rtl/student_top.sv
9f9b919ede89e33553ac4b46721cc4c148095640d1f6bba34712f9946b81a3f8  v/rtl/student_top.sv
3c6a24eda6f5e6dddc9e01518cba5c958a257467de64d927646e5db505714a09  lv/rtl/student_top.sv
d3dd70fddef89337f2fb60af6213906a1d47428e49fadc3d20e020570b038f44  xv/rtl/student_top.sv
c3df4f678f298353a4827d89d25b0c2bb77f154c2df26dfe3bdeab7dea6f40cd  lxv/rtl/student_top.sv
HASHES
rev=f5041384857fd56b4a36347fa8e53a39df8019c4
project="$out/project"
mkdir "$project"
git archive "$rev" src scripts tests/memory_system Makefile config.mk build.mill \
  .mill-version cpu2026-tools-x86_64.AppImage | tar -x -C "$project"
for p in rr l x lx v lv xv lxv; do
  case "$p" in
    l) git -C "$project" apply "$out/policy.diff" ;;
    v) git -C "$project" apply "$out/vc.diff" ;;
  esac
  d="$out/$p"
  mkdir "$d"
  CACHE_POLICY="$p" make -C "$project" rtl RTL_DIR="$d/rtl" \
    TOP_ARGS="--issue-width 3" > "$d/generate.log" 2>&1
  test "$(cat "$d/rtl/filelist.f")" = student_top.sv
  grep -q '^module student_top(' "$d/rtl/student_top.sv"
  cmp "$out/rr/rtl/elaboration.json" "$d/rtl/elaboration.json"
  sha256sum "$d/rtl/student_top.sv"
done
(cd "$out" && sha256sum -c hashes)
```

</details>

<details>
<summary>第二步，复测整机正确性、IPC、展平综合和分层对照</summary>

将 `TESTCASES` 设为同版本测试集目录，默认读取仓库的 `testcases/`。后续构建均显式使用每组已核验的文件清单。可从 `perf.log` 复算几何平均，在 `synth/opt/report.json` 核对输入 SHA-256、面积和时序。

```bash
cases=${TESTCASES:-"$PWD/testcases"}
test -f "$cases/perf_rsort/program.data"
cases=$(cd "$cases" && pwd)
for p in rr l x lx v lv xv lxv; do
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
  if [[ $p == rr || $p == l ]]; then
    make -C "$project" synth "${args[@]}" MODE=diagnose CLOCK_PERIOD_NS=2.0
  fi
done
```

</details>

<details>
<summary>可选，复核 48 条记录的回填行数、VC 命中和返回字数</summary>

复用整机仿真器的 Verilator 对象。以下观察器依赖已校验 RTL 中的内部信号名。VC 组的 `_promote_T` 对应 `io.read.fire`，`_GEN_1[3:0]` 是四项 VC 的匹配位。各组 `counts.txt` 依次列出用例名、周期、新回填行数、VC 命中次数和回填返回字数。

```bash
sed -n '/^```cpp$/,/^```$/p' "$doc" | sed '1d;$d' > "$out/observe.cpp"
for p in rr l x lx v lv xv lxv; do
  d="$out/$p"
  (
    cd "$d/sim/obj"
    inc="$(awk '/^VERILATOR_ROOT = / {print $3}' Vstudent_top.mk)/include"
    test -f "$inc/verilated.h" || inc=/usr/share/verilator/include
    flags=()
    if [[ $p == *v ]]; then flags=(-DHAS_VC); fi
    g++ -std=c++17 -O1 -DVM_TRACE=1 -DVM_TRACE_VCD=1 "${flags[@]}" \
      -I. -I"$project/scripts" -I"$inc" -I"$inc/vltstd" "$out/observe.cpp" \
      verilated.o verilated_vcd_c.o verilated_threads.o Vstudent_top__ALL.a \
      -pthread -latomic -o "$d/observe"
  )
  for t in "$cases"/perf_*; do
    name=${t##*/}
    row=$("$d/observe" "$t/program.data" "$(cat "$t/expected.txt")")
    test "${row%% *}" = "$(awk -v key="$name" '$1 == key {print $3}' "$d/perf.log")"
    echo "$name $row"
  done > "$d/counts.txt"
done
```

```cpp
#define main simulator_main
#include "sim.cpp"
#undef main
#include "Vstudent_top___024root.h"
#include <cassert>
#define DC(name) top.rootp->student_top__DOT__memory__DOT__lsu__DOT__cache__DOT__##name
int main(int argc, char** argv) {
    assert(argc == 3);
    Memory mem;
    mem.load(argv[1]);
    VerilatedContext ctx;
    ctx.commandArgs(argc, argv);
    Vstudent_top top{&ctx};
    unsigned lines = 0, victims = 0, words = 0;
    auto tick = [&]() {
        top.clock = 0;
        mem.drive(top);
        top.eval();
        if (!top.reset) {
            lines += DC(io_miss);
            words += DC(returning);
#ifdef HAS_VC
            // _promote_T is read.fire. The low four bits are the VC comparisons.
            victims += DC(_promote_T) && (DC(_GEN_1) & 15);
#endif
        }
        ctx.timeInc(1);
        mem.step(top, 10);
        top.clock = 1;
        top.eval();
        ctx.timeInc(1);
    };
    top.reset = 1;
    for (int i = 0; i < 5; ++i) tick();
    top.reset = 0;
    while (!mem.done && mem.cycle < 20000000 && !ctx.gotFinish()) tick();
    top.final();
    assert(mem.done && mem.result == std::stoul(argv[2], nullptr, 0));
    assert(words == 16 * lines);
    std::cout << mem.cycle << " " << lines << " " << victims << " " << words << "\n";
}
```

</details>

<details>
<summary>实验补丁一，增加 LRU 和 XOR 开关</summary>

```diff
--- a/src/pararisc/D-cache.scala
+++ b/src/pararisc/D-cache.scala
@@ -28,6 +28,11 @@
   def line(a: UInt): UInt = a(31, lineBits)
-  def set(a: UInt): UInt = a(tagLow - 1, lineBits)
+  val policy = sys.env("CACHE_POLICY")
+  val xor = policy.contains("x")
+  val lru = policy.contains("l")
+  require(ways == 2 && sets == 32 && lineBytes == 64)
+  def rawIndex(s: UInt, t: UInt): UInt = if (xor) s ^ t(4,0) else s
+  def set(a: UInt): UInt = rawIndex(a(tagLow - 1, lineBits), tag(a))
   def word(a: UInt): UInt = a(lineBits - 1, 2)
   def bank(a: UInt): UInt = a(bankBits + 1, 2)
-  def bankRow(a: UInt): UInt = a(tagLow - 1, bankBits + 2)
+  def bankRow(a: UInt): UInt = Cat(set(a),a(lineBits-1,bankBits+2))
 }
@@ -58,3 +63,3 @@
   def address(word: UInt): UInt = Cat(base, word, 0.U(2.W))
-  def locks(set: UInt, w: Int): Bool = base(log2Ceil(d.sets) - 1, 0) === set && way === w.U
+  def locks(set: UInt, w: Int): Bool = d.set(Cat(base, 0.U(d.lineBits.W))) === set && way === w.U
 }
@@ -245,2 +250,9 @@
   }
+  // Replacement order follows accepted load accesses, including MSHR merges.
+  // Store acknowledgements leave the load replacement order unchanged.
+  if (d.lru) {
+    when(io.read.fire && !io.miss) {
+      nextWay(set) := Mux(merging, ~existing.way, matches(0).asUInt)
+    }
+  }
   when(io.read.fire) { assert(PopCount(matches) +& PopCount(sameLine) <= 1.U) }
```

</details>

<details>
<summary>实验补丁二，在补丁一上增加 4 项 VC</summary>

```diff
--- a/src/pararisc/D-cache.scala
+++ b/src/pararisc/D-cache.scala
@@ -161,3 +161,22 @@
   val set = d.set(addr)
+  // Exclusive, fully associative victim cache. Exchange row pointers instead
+  // of copying 512 bits between 1RW SRAMs. Low pointer bit is the physical way.
+  val nVC = 4
+  val rows = d.sets + nVC / d.ways
+  val ptrBits = log2Ceil(rows) + 1
+  val loc = RegInit(VecInit((0 until d.ways).map(w =>
+    VecInit((0 until d.sets).map(s => (2*s + w).U(ptrBits.W))))))
+  val vcLoc = RegInit(VecInit((0 until nVC).map(i => (2*d.sets+i).U(ptrBits.W))))
+  val vcValid = RegInit(VecInit(Seq.fill(nVC)(false.B)))
+  val vcTag = Reg(Vec(nVC, UInt((32 - d.lineBits).W)))
+  val vcNext = RegInit(0.U(log2Ceil(nVC).W))
+  def vcHits(a: UInt): UInt = VecInit((0 until nVC).map(i =>
+    vcValid(i) && vcTag(i) === d.line(a))).asUInt
+  def pickLoc(idx: UInt, logical: UInt, secondary: UInt): UInt =
+    Mux1H(logical, loc.map(_(idx))) | Mux1H(secondary, vcLoc)
+  def physical(en: Bool, ptr: UInt): UInt = Mux(en,UIntToOH(ptr(0),d.ways),0.U)
+  def ramRow(ptr: UInt, a: UInt): UInt = Cat(ptr(ptrBits-1,1), a(d.lineBits-1,d.bankBits+2))
   val matches = hits(addr)
+  val vcRead = vcHits(addr)
+  val vcHit = vcRead.orR
   val sameLine = active(_.base === d.line(addr))
@@ -169,4 +188,6 @@
   val bypass = incoming && !row.draining && !response.bits.error
-  val readWays = Mux(partialHit, UIntToOH(existing.way, d.ways), matches)
-  io.hit := matches.orR || partialHit || bypass
+  val logicalRead = Mux(partialHit, UIntToOH(existing.way, d.ways), matches)
+  val readLoc = pickLoc(set,logicalRead,vcRead)
+  val readWays = physical(logicalRead.orR || vcHit,readLoc)
+  io.hit := matches.orR || partialHit || bypass || vcHit

@@ -190,6 +211,10 @@
   val update = io.ack.valid && !io.ack.bits
-  val storeHits = hits(io.oldest.addr)
+  val mainStoreHits = hits(io.oldest.addr)
+  val vcStore = vcHits(io.oldest.addr)
+  val storeLoc = pickLoc(d.set(io.oldest.addr), mainStoreHits, vcStore)
+  val storeHits = physical(mainStoreHits.orR || vcStore.orR,storeLoc)
+  val fillLoc = loc(row.way)(d.set(fillAddr))
   def conflictsWith(writeAddr: UInt, ways: UInt): Bool =
     d.bank(writeAddr) === d.bank(addr) && (readWays & ways).orR
-  val fillConflict = returning && conflictsWith(fillAddr, UIntToOH(row.way, d.ways))
+  val fillConflict = returning && conflictsWith(fillAddr, UIntToOH(fillLoc(0), d.ways))
   val storeConflict = update && conflictsWith(io.oldest.addr, storeHits)
@@ -206,6 +231,6 @@
     for (b <- 0 until d.banks) {
-      val writeFill = fillOK && row.way === w.U && d.bank(fillAddr) === b.U
+      val writeFill = fillOK && fillLoc(0) === w.U && d.bank(fillAddr) === b.U
       val writeStore = update && storeHits(w) && d.bank(io.oldest.addr) === b.U
       val read = io.read.fire && readWays(w) && d.bank(addr) === b.U
-      val ram = Module(new Sram(d.depth / d.banks)).io
+      val ram = Module(new Sram(rows * (d.lineWords / d.banks))).io
       ram.clk := clock
@@ -213,3 +238,4 @@
       ram.we := writeFill || writeStore
-      ram.addr := d.bankRow(Mux(writeFill, fillAddr, Mux(writeStore, io.oldest.addr, addr)))
+      ram.addr := Mux(writeFill, ramRow(fillLoc,fillAddr),
+        Mux(writeStore,ramRow(storeLoc,io.oldest.addr),ramRow(readLoc,addr)))
       ram.wmask := Mux(writeFill, 15.U, io.oldest.mask)
@@ -253,3 +279,3 @@
   if (d.lru) {
-    when(io.read.fire && !io.miss) {
+    when(io.read.fire && !io.miss && !vcHit) {
       nextWay(set) := Mux(merging, ~existing.way, matches(0).asUInt)
@@ -257,3 +283,31 @@
   }
-  when(io.read.fire) { assert(PopCount(matches) +& PopCount(sameLine) <= 1.U) }
+  // Swap on a VC hit unless both ways are locked by refills. If both are
+  // locked, serve the word from the VC without moving it. The physical location
+  // of a locked line cannot change until the last return, even on flush.
+  val promote = io.read.fire && vcHit && available.orR
+  val evict = valid(victim)(set)
+  val vcEmpty = ~vcValid.asUInt
+  val destination = Mux(promote, OHToUInt(vcRead), Mux(vcEmpty.orR, PriorityEncoder(vcEmpty), vcNext))
+  val evictedTag = tags(victim)(set)
+  when(promote || (io.miss && evict)) {
+    loc(victim)(set) := vcLoc(destination)
+    vcLoc(destination) := loc(victim)(set)
+    vcTag(destination) := Cat(evictedTag,d.rawIndex(set,evictedTag))
+    vcValid(destination) := evict
+    when(!promote) { vcNext := destination + 1.U }
+  }
+  when(promote) {
+    valid(victim)(set) := true.B
+    tags(victim)(set) := d.tag(addr)
+    nextWay(set) := victim + 1.U
+  }
+  when(io.read.fire) {
+    assert(PopCount(Cat(matches,sameLine,vcRead)) <= 1.U)
+    when(readWays.orR) { assert(readLoc < (rows*d.ways).U) }
+  }
+  when(update) { assert(PopCount(Cat(mainStoreHits,vcStore)) <= 1.U) }
+  when(fillOK) { assert(fillLoc < (rows*d.ways).U) }
+  when((io.miss || promote) && publishLine) {
+    assert(set =/= d.set(fillAddr) || victim =/= row.way)
+  }
   io.idle := run && !busy.asUInt.orR && !pending && !front.valid
```

</details>

[返回多发射优化实验索引](README.md)
