# D-cache 回填期间继续读，IPC 能提高多少？

**建议保留默认的 4 项 MSHR。** 在双取指、三发射整机上，六项 IPC 几何平均从 **0.98758 提高到 1.12123（+13.53%）**，超过[阶段三](../../README-ZH.md#评分标准与时间安排)的 1.0985 门槛。代价是含 SRAM 面积增加 244.842 μm²（+1.46%）。六个程序合计回填的缓存行数相同，但非阻塞版能在回填期间继续接收 14,317 次缓存读。

本次从已有的非阻塞 D-cache 出发，在临时副本中移除 MSHR 表，构造阻塞读对照组。下文按**阻塞读 → 4 项 MSHR** 计算增幅。反向计算，移除 MSHR 后 IPC 下降 11.92%，两者分母不同。

## 一个缺失会挡住哪些读？

假设一条 `LW` 读地址 `0x128`，在第 N 拍握手并缺失。两版都先请求 `0x128`，再依次取到 `0x13c`，回绕到 `0x100`，最后取 `0x124`。区别在于这 16 个字陆续返回时，其他 Load 能做什么。

| 场景 | 阻塞读对照组 | 4 项 MSHR（默认） |
| --- | --- | --- |
| 下一个 Load 命中另一条已缓存的行 | 回填期间 `read.ready=0`，即使命中也要等 | 无 bank 冲突且下游可接收时，当拍握手，下一拍返回 |
| 下一个 Load 读同一行的 `0x12c` | 等整行回填后再读 | 该字未到时合并到已有缺失，刚到时可旁路，已到时可读 SRAM |
| 下一个 Load 缺失在另一行 | 等当前回填结束 | 有空槽、可用路且无同一行待确认写时，可发起另一行回填 |
| 何时通知 LoadQueue 目标字已到 | 暂存首字，等最后一个字返回 | 目标字返回当拍，剩余字继续回填 |

每个 [MSHR（Miss Status Holding Register）](../../src/pararisc/D-cache.scala#L47) 跟踪一条缺失行，记录行地址、替换路、起始字、发送进度、已返回和出错的字。[LoadQueue](../../src/pararisc/LoadQueue.scala#L70) 为每条等待的 Load 单独保留 ROB tag 和前递快照。回填广播按字地址匹配，命中的等待者在上升沿变为就绪，最早下一拍竞争完成口。

阻塞版仍用一组寄存器记录当前行和收发进度，同一行的多个读事务可以在途。它只需按序记录读写方向。默认版在多个槽间轮转发请求，[归属队列](../../src/pararisc/D-cache.scala#L97)在请求握手时还记录槽号和行内字号。两版都等所有字成功返回才发布完整缓存行。

两版都保留 [LSU 的全覆盖前递](../../src/pararisc/LoadStoreUnit.scala#L93)和已授权写的发送通路。[StoreBuffer](../../src/pararisc/StoreBuffer.scala) 按序发写请求，待发送的写若指向正在回填的行就等待，否则仍可发出。发生 flush 时清空 Load 等待者，旧回填继续排空，迟到的响应不能唤醒复用 tag 的新指令。Store 授权和 AXI 接口未变。

**实验同时改变了缺失并发、同一行合并、回填期间命中和提前返回。** 主线的 `--mshrs 1` 仍支持后三项，不能用来复现阻塞版。这里测到的是整套非阻塞机制的收益，只凭这两组结果无法判断 4 项相对 2 项多贡献了多少。

## 默认三发射整机结果

2026-12-20，以 [StudentTop](../../src/pararisc/StudentTop.scala#L48) 为基准。两版均为双取指、双分派、三发射、双退休，ROB 32 项、generation 2 位、IQ 10 项。取指队列 8 项，BHT 256 项、BTB 32 项、64 项 1 位局部历史。I-cache 为 1 KiB 两路、32 B 行。D-cache 为 4 KiB 两路、64 B 行，每路 4 个 bank。Load 槽 8 个、Store 槽 16 个，普通 RAM 写缓冲开启，总线最多 16 笔在途请求。

仿真使用 10 拍外存延迟。面积和频率取课程 `MODE=opt` 展平综合，目标周期 2.0 ns。正确性和 IPC 均在本次实验中重测。阻塞版重新综合，4 项 MSHR 版复用已核对 RTL 哈希、库和约束的历史综合报告。下文的单发射对照采用相同方法。

| 指标 | 阻塞读 | 4 项 MSHR | 变化 |
| --- | ---: | ---: | ---: |
| 正确性 | 19/19 | 19/19 | 全部通过 |
| IPC 几何平均 | 0.98758469 | 1.12122587 | +13.53% |
| 含 SRAM 总面积（μm²） | 16,824.052 | 17,068.894 | +1.46% |
| 组合逻辑（μm²） | 9,309.301 | 9,454.707 | +145.406 |
| 时序逻辑（μm²） | 5,440.090 | 5,539.525 | +99.436 |
| SRAM（μm²） | 2,074.662 | 2,074.662 | 0 |
| 估算 Fmax（MHz） | 523.79 | 544.68 | +3.99% |
| 500 MHz 下最差 setup 余量（ps） | 91.064 | 164.924 | +73.860 |
| IPC × Fmax（百万指令/秒） | 517.28 | 610.71 | +18.06% |

在相同的 500 MHz 下，吞吐量随 IPC 提高 13.53%。最后一行假设两版分别运行在各自的估算 Fmax，且外存延迟仍固定为 10 拍。

### 哪些程序受益最大

每项 IPC 用动态指令数除以仿真周期数，几何平均取六个未舍入比值。所有变化量均由未舍入值计算。

| 用例 | 动态指令 | 阻塞周期 | 非阻塞周期 | 阻塞 IPC | 非阻塞 IPC | IPC 提升 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| perf_median | 6,961 | 8,689 | 7,179 | 0.801128 | 0.969634 | +21.03% |
| perf_multiply | 21,722 | 17,764 | 17,273 | 1.222810 | 1.257570 | +2.84% |
| perf_qsort | 139,900 | 153,389 | 144,140 | 0.912060 | 0.970584 | +6.42% |
| perf_rsort | 195,719 | 166,871 | 141,995 | 1.172876 | 1.378351 | +17.52% |
| perf_towers | 5,278 | 5,242 | 5,166 | 1.006868 | 1.021680 | +1.47% |
| perf_vvadd | 4,524 | 5,145 | 3,795 | 0.879300 | 1.192095 | +35.57% |

**vvadd 的相对收益最大。** 两版都回填了 77 行，非阻塞版少用 1,350 拍。它在回填期间又接受了 585 次读，其中 413 次命中、151 次合并、21 次发起另一行回填。

**rsort 节省的周期最多。** 非阻塞版多回填了一行，仍少用 24,876 拍，也是唯一同时用满 4 个槽的用例。相比之下，towers 仅有 8 次行回填，节省 76 拍。

### 回填期间的读请求去了哪里

下表第二列按阻塞读 → 非阻塞读列出新发起的行回填次数。其余列均为非阻塞版。阻塞版同时最多回填一行，回填期间接受的缓存读为零。

| 用例 | 回填行数 | 同时回填行数峰值 | 回填期间接受的读 | 其中命中 | 合并到已有行 | 新开另一行 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| perf_median | 77 → 77 | 2 | 716 | 370 | 321 | 25 |
| perf_multiply | 27 → 27 | 2 | 144 | 77 | 60 | 7 |
| perf_qsort | 587 → 586 | 3 | 4,545 | 2,001 | 2,385 | 159 |
| perf_rsort | 1,326 → 1,327 | 4 | 8,286 | 5,153 | 2,900 | 233 |
| perf_towers | 8 → 8 | 2 | 41 | 29 | 11 | 1 |
| perf_vvadd | 77 → 77 | 3 | 585 | 413 | 151 | 21 |
| 合计 | 2,102 → 2,102 | — | 14,317 | 8,043 | 5,828 | 446 |

独立观察器复用两版 Verilator 模型和[课程内存模型](../../scripts/sim.cpp)，在每个非复位上升沿前采样。已有至少一行在回填时，按 `read.valid && read.ready` 计一次读，再按[命中、合并、新缺失](../../src/pararisc/D-cache.scala#L153)分类。命中包含回填中已收到的字和当拍旁路。计数包含推测访问，排除由 Store 完全前递的 Load。

两版均收到 33,632 个 D-cache 回填字，逐项退出值和周期数与课程脚本一致。六项共少跑 37,552 拍。一次读可能隐藏多拍等待，多条指令也可能重叠等待，不能把 14,317 次读直接换算成节省的周期数。

## 单发射对照与关键路径

只把 `--issue-width` 改为 1，保留双取指、双分派、双退休和上述队列容量。六项 IPC 几何平均从 **0.68821963 提高到 0.76523938（+11.19%）**。两版均通过 19/19 项正确性测试，含 SRAM 面积从 15,479.776 增至 15,719.413 μm²（+1.55%），估算 Fmax 从 510.72 降至 497.57 MHz（−2.58%）。

<details>
<summary>单发射逐项周期与 IPC</summary>

| 用例 | 阻塞周期 | 非阻塞周期 | 阻塞 IPC | 非阻塞 IPC | IPC 提升 |
| --- | ---: | ---: | ---: | ---: | ---: |
| perf_median | 12,143 | 10,427 | 0.573252 | 0.667594 | +16.46% |
| perf_multiply | 25,625 | 25,005 | 0.847688 | 0.868706 | +2.48% |
| perf_qsort | 226,223 | 215,028 | 0.618416 | 0.650613 | +5.21% |
| perf_rsort | 262,062 | 230,561 | 0.746842 | 0.848882 | +13.66% |
| perf_towers | 6,858 | 6,754 | 0.769612 | 0.781463 | +1.54% |
| perf_vvadd | 7,354 | 5,639 | 0.615175 | 0.802270 | +30.41% |

</details>

| 配置 | 500 MHz 下最差 setup 余量（ps） | OpenSTA 最差路径 | 起止寄存器所在模块 |
| --- | ---: | --- | --- |
| 三发射，阻塞读 | +91.064 | `_251905_/QN → _250283_/D` | ReorderBuffer → MultiPredictor |
| 三发射，4 项 MSHR | +164.924 | `_257218_/QN → _255269_/D` | ReorderBuffer → MultiPredictor |
| 单发射，阻塞读 | +42.266 | `_212685_/QN → _212709_/D` | Core → Core |
| 单发射，4 项 MSHR | −9.197 | `_217683_/QN → _217634_/D` | Core → Core |

按 `mapped.v` 与 `design.json` 中的单元类型、引脚连接和源码位置回查寄存器。两种发射宽度的 IPC 都有提升，频率变化方向却相反。四条最差路径的端点均在 D-cache 以外，单次展平综合无法证明 MSHR 本身提高了整机频率。本次未做分层综合，244.842 μm² 是三发射整机的净增量，包含仲裁、比较、旁路及归属队列等逻辑。

## 验证与复现

四组都在 1、10、20、65 拍外存延迟下通过[整机定向测试](../../tests/memory_system/run.py#L31)，覆盖部分写前递、错误路径退出写、Load 与除法写回竞争，退出值均为 44122。阻塞版另通过 [LSU 定向与 2,500 笔随机访存测试](../../tests/lsu/lsu.cpp#L144)，该独立测试使用 1 KiB 两路、32 B 行，观测到 1,865 次缺失、0 次合并。

源码基线为 `257e785bb0fae2afd96af190a43e500424c0b303`。实测快照另有 `Bus.scala` 和 `fetch/FetchTypes.scala` 的本地注释改动。用干净提交和文末补丁重新生成后，四份 `student_top.sv` 均与实测输入逐字节一致。下方保留临时文件名 `BlockingCache.scala`，因为仿真断言会写入源文件名和行号。

[项目工具链](../environment.md)为 JDK 21、Mill 1.1.2、Scala 2.13.18、Chisel 7.7.0、firtool 1.139.0。课程 AppImage 提供 Verilator 5.020、Yosys 0.63、ABC、ASAP7 RVT TT 和 OpenSTA 3.1.0。ABC 驱动单元为 `INVx1_ASAP7_75t_R`，负载 5 fF。测试集副本的 Git tree 为 `0469c11443a9e61d2daa52bc0f6e6abdef5faba6`，与仓库锁定的 `29f980727f7d99a1842a58f34091c7579ba3fe85` 对应的历史记录一致。

<details>
<summary>第一步，在临时目录生成四组 RTL 并核对 SHA-256</summary>

在包含本文的仓库根目录用 Bash 运行。各步共用同一个 shell。只有临时的阻塞版接受 `--mshrs 0`。

```bash
set -euo pipefail
rev=257e785bb0fae2afd96af190a43e500424c0b303
doc=docs/optimizations/dcache-mshr.md
out=$(mktemp -d)
echo "$out"
sed -n '/^```diff$/,/^```$/p' "$doc" | sed '1d;$d' > "$out/blocking.diff"
for version in blocking mshr; do
  project="$out/$version"
  mkdir "$project"
  git archive "$rev" src scripts tests/memory_system Makefile config.mk build.mill \
    .mill-version cpu2026-tools-x86_64.AppImage | tar -x -C "$project"
  slots=4
  if [[ "$version" == blocking ]]; then
    slots=0
    git -C "$project" apply --check "$out/blocking.diff"
    git -C "$project" apply "$out/blocking.diff"
    mv "$project/src/pararisc/D-cache.scala" "$project/src/pararisc/BlockingCache.scala"
  fi
  for width in 3 1; do
    d="$project/w$width"
    make -C "$project" rtl RTL_DIR="$d/rtl" \
      TOP_ARGS="--issue-width $width --mshrs $slots"
    test "$(cat "$d/rtl/filelist.f")" = student_top.sv
    grep '^module student_top(' "$d/rtl/student_top.sv"
  done
done
(cd "$out" && sha256sum -c <<'HASHES'
8f6ba22da981f049ec6632850feb6165ccc2624b87039b0e792a70b3db8388a4  blocking/w3/rtl/student_top.sv
3359a6c085a4100e1bd3a106880b40630b9d33f54f9138dc61df648128f184b3  mshr/w3/rtl/student_top.sv
c9a68ce958f189c05faf24ace3a72ee2ad82c8ec6bf5078fba4948e1595d9ef3  blocking/w1/rtl/student_top.sv
0df67591dd9c1c5c559f39e2e13a2ff97cc8e0373fc823331be5ff732fb3c3d5  mshr/w1/rtl/student_top.sv
HASHES
)
```

</details>

<details>
<summary>第二步，运行定向测试、全部课程用例和 opt 综合</summary>

若测试集在其他目录，先把 `TESTCASES` 设为其绝对路径。下列命令会重新综合四组，复核时可直接比较各组的 `rtl/elaboration.json`、`perf.log` 和 `synth/opt/report.json`。同一发射宽度下，参数表仅 `mshrs` 不同，阻塞逻辑由文末补丁提供。

```bash
cases=${TESTCASES:-"$PWD/testcases"}
test -d "$cases/perf_median"
for version in blocking mshr; do
  project="$out/$version"
  for width in 3 1; do
    d="$project/w$width"
    filelist="$d/rtl/filelist.f"
    make -C "$project" build FILELIST="$filelist" BUILD="$d/build" JOBS=2
    python3 - "$project" "$d" <<'PY'
import runpy, sys
from pathlib import Path
project, d = map(Path, sys.argv[1:])
runpy.run_path(str(project / "tests/memory_system/run.py"))["directed"](d, d / "build/sim")
PY
    for target in test perf; do
      make -C "$project" "$target" SIM="$d/build/sim" BUILD="$d/build" \
        TESTCASES="$cases" LATENCY=10 MAX_CYCLES=20000000 | tee "$d/$target.log"
    done
    make -C "$project" synth FILELIST="$filelist" SYNTH_OUT="$d/synth" \
      MODE=opt CLOCK_PERIOD_NS=2.0
  done
done
```

</details>

<details>
<summary>可选，独立复核回填和并发读计数</summary>

运行以下 Bash 代码，复用前一步的 Verilator 对象。观察器依赖本次 RTL 的内部信号名，先核对 RTL 哈希。每组的 `counts.txt` 依次列出用例、周期、新回填行数、并发行数峰值、有回填的周期数、回填期间接受的读、合并数、回填期间新开行数和返回字数。用接受的读减去合并数和新开行数，即得回填期间的命中数。

```bash
sed -n '/^```cpp$/,/^```$/p' "$doc" | sed '1d;$d' > "$out/observe.cpp"
for version in blocking mshr; do
  project="$out/$version"
  blocking=0
  if [[ "$version" == blocking ]]; then blocking=1; fi
  for width in 3 1; do
    d="$project/w$width"
    grep -Fq '_read_T_35 = io_read_ready_0 & io_read_valid;' "$d/rtl/student_top.sv"
    (
      cd "$d/build/obj"
      inc="$(awk '/^VERILATOR_ROOT = / {print $3}' Vstudent_top.mk)/include"
      test -f "$inc/verilated.h" || inc=/usr/share/verilator/include
      g++ -std=c++17 -O1 -DBLOCKING="$blocking" -DVM_TRACE=1 -DVM_TRACE_VCD=1 \
        -I. -I"$project/scripts" -I"$inc" -I"$inc/vltstd" "$out/observe.cpp" \
        verilated.o verilated_vcd_c.o verilated_threads.o Vstudent_top__ALL.a \
        -pthread -latomic -o "$d/observe"
    )
    for p in "$cases"/perf_*; do
      name=${p##*/}
      row=$("$d/observe" "$p/program.data" "$(cat "$p/expected.txt")")
      test "${row%% *}" = "$(awk -v key="$name" '$1 == key {print $3}' "$d/perf.log")"
      echo "$name $row"
    done > "$d/counts.txt"
  done
done
```

```cpp
#define main simulator_main
#include "sim.cpp"
#undef main
#include "Vstudent_top___024root.h"
#include <cassert>
#include <algorithm>
#define CACHE(name) top.rootp->student_top__DOT__memory__DOT__lsu__DOT__cache__DOT__##name
int main(int argc, char** argv) {
    assert(argc==3);
    Memory mem;
    mem.load(argv[1]);
    VerilatedContext ctx;
    ctx.commandArgs(argc,argv);
    Vstudent_top top{&ctx};
    unsigned lines=0,peak=0,overlap=0,active=0,merge=0,startBusy=0,returned=0;
    auto tick=[&](){
        top.clock=0;
        mem.drive(top);
        top.eval();
        if(!top.reset){
          const bool read=CACHE(_read_T_35), miss=CACHE(io_miss);
#if BLOCKING
          const unsigned n=CACHE(filling);
          assert(!n || (!read && !CACHE(io_read_ready_0)));
          assert(miss==(read && !CACHE(readWays)));
          assert(CACHE(last)==(CACHE(returning) && CACHE(received)==15));
#else
          const unsigned n=CACHE(busy_0)+CACHE(busy_1)+CACHE(busy_2)+CACHE(busy_3);
          assert(miss==(read && !CACHE(io_hit_0) && !CACHE(sameLine)));
          merge+=read && !CACHE(io_hit_0) && CACHE(sameLine);
#endif
          peak=std::max(peak,n);
          lines+=miss;
          active+=n>0;
          overlap+=read && n;
          startBusy+=miss && n;
          returned+=CACHE(returning);
        }
        ctx.timeInc(1);
        mem.step(top,10);
        top.clock=1;
        top.eval();
        ctx.timeInc(1);
    };
    top.reset=1;
    for (int i=0;i<5;i++) tick();
    top.reset=0;
    while(!mem.done && mem.cycle<20000000 && !ctx.gotFinish()) tick();
    top.final();
    assert(mem.done && mem.result==std::stoul(argv[2],nullptr,0));
    assert(returned==lines*16);
    std::cout<<mem.cycle<<" "<<lines<<" "<<peak<<" "<<active<<" "<<overlap<<" "<<merge<<" "<<startBusy<<" "<<returned<<std::endl;
}
```

</details>

<details>
<summary>阻塞读对照组的 Chisel 补丁，仅用于临时副本</summary>

```diff
--- a/src/pararisc/D-cache.scala
+++ b/src/pararisc/D-cache.scala
@@ -6,15 +6,14 @@
 import scala.language.reflectiveCalls

-/** 数据容量不含 tag。每路按字划分同步 1RW SRAM，缺失槽各锁住一个物理行。 */
-//MSHR（Miss Status Holding Register，缺失状态保持寄存器）是 CPU 中 Cache 用来记录尚未处理完成的 Cache Miss 请求的硬件结构。
-case class DCacheConfig(bytes: Int = 2048, ways: Int = 2, lineBytes: Int = 64, mshrs: Int = 4, loadSlots: Int = 8, storeSlots: Int = 8) {
+/** 数据容量不含 tag。每路按字划分同步 1RW SRAM。 */
+case class DCacheConfig(bytes: Int = 2048, ways: Int = 2, lineBytes: Int = 64, mshrs: Int = 0, loadSlots: Int = 8, storeSlots: Int = 8) {
   require(Set(1, 2, 4)(ways))
   require(bytes > 0 && isPow2(bytes) && lineBytes >= 8 && isPow2(lineBytes))
-  require(mshrs >= 1 && loadSlots >= 1 && storeSlots >= 2 && isPow2(storeSlots))
+  require(mshrs == 0 && loadSlots >= 1 && storeSlots >= 2 && isPow2(storeSlots))
   val sets = bytes / ways / lineBytes
   val lineWords = lineBytes / 4
   val depth = bytes / ways / 4
   require(sets >= 2 && depth <= (1 << 24) / 32)
-  // 相邻字条带化。访问已经返回的字时，允许另一个 bank 同拍回填。
+  // 相邻字交错分布在不同 bank，回填期间读口暂停。
   val banks = lineWords min 4
   val bankBits = log2Ceil(banks)
@@ -23,5 +22,4 @@
   val wayBits = log2Ceil(ways) max 1
   val tagLow = lineBits + log2Ceil(sets)
-  val slotBits = log2Ceil(mshrs) max 1
   // 字节地址分为 tag、组号、行内字号和字节偏移。bank 由字号低位选择。
   def tag(a: UInt): UInt = a(31, tagLow)
@@ -39,28 +37,4 @@
 }

-private[pararisc] class CacheOwner(d: DCacheConfig) extends Bundle {
-  val write = Bool()
-  val slot = UInt(d.slotBits.W)
-  val word = UInt(d.wordBits.W)
-}
-
-private[pararisc] class CacheMiss(d: DCacheConfig) extends Bundle {
-  val base = UInt((32 - d.lineBits).W)
-  val way = UInt(d.wayBits.W)
-  val first = UInt(d.wordBits.W)
-  val sent = UInt((d.wordBits + 1).W)
-  val received = UInt(d.lineWords.W)
-  val failed = UInt(d.lineWords.W)
-  val draining = Bool() // 冲刷后继续接收总线响应，不再唤醒等待者
-
-  // 从需要的字开始取，字号截断实现行内回绕。
-  def nextWord: UInt = first + sent(d.wordBits - 1, 0)
-  def address(word: UInt): UInt = Cat(base, word, 0.U(2.W))
-  def locks(set: UInt, w: Int): Bool = base(log2Ceil(d.sets) - 1, 0) === set && way === w.U
-}
-
-/** MSHR 跟踪缺失，回填时先请求关键字，owner FIFO 按序记录请求归属。使用课程 SRAM，
-  * 命中读在握手的下一拍返回。缺失只在相应字到达时广播，LoadQueue 保存等待者。
-  */
 class DCache(d: DCacheConfig = DCacheConfig(), credits: Int = Bus.DefaultOutstanding) extends Module {
   val io = IO(new Bundle {
@@ -83,114 +57,75 @@
   val tags = Reg(Vec(d.ways, Vec(d.sets, UInt((32 - d.tagLow).W))))
   val nextWay = RegInit(VecInit(Seq.fill(d.sets)(0.U(d.wayBits.W))))
-  val busy = RegInit(VecInit(Seq.fill(d.mshrs)(false.B)))
-  val misses = Reg(Vec(d.mshrs, new CacheMiss(d)))
-
-  def active(test: CacheMiss => Bool): UInt =
-    VecInit(misses.zip(busy).map { case (m, v) => v && test(m) }).asUInt
   def hits(addr: UInt): UInt = VecInit((0 until d.ways).map { way =>
     val set = d.set(addr)
     valid(way)(set) && tags(way)(set) === d.tag(addr)
   }).asUInt
-  def at[T <: Data](v: Vec[T], idx: UInt): T = if (v.length == 1) v(0) else v(idx)

-  // 1. 总线请求和归属。发送寄存器受阻时不变，真正握手后才把归属压入 FIFO。
-  val owners = Module(new Queue(new CacheOwner(d), credits))
+  // Blocking read port. No miss table, merging, partial hits or refill arbitration.
+  val filling = RegInit(false.B)
+  val base = Reg(UInt((32 - d.lineBits).W))
+  val fillWay = Reg(UInt(d.wayBits.W))
+  val first = Reg(UInt(d.wordBits.W))
+  val sent = Reg(UInt((d.wordBits + 1).W))
+  val received = Reg(UInt(d.wordBits.W))
+  val failed = Reg(Bool())
+  val cancelled = Reg(Bool())
+  def address(off: UInt): UInt = Cat(base, first + off(d.wordBits-1, 0), 0.U(2.W))
+
+  // Data responses are ordered. Only a direction bit is needed per transaction.
+  val directions = Module(new Queue(Bool(), credits))
   val pending = RegInit(false.B)
   val request = Reg(new MemReq)
-  val owner = Reg(new CacheOwner(d))
   val send = io.mem.req
-  send.valid := run && pending && owners.io.enq.ready
+  send.valid := run && pending && directions.io.enq.ready
   send.bits := request
-  owners.io.enq.valid := send.fire
-  owners.io.enq.bits := owner
+  directions.io.enq.valid := send.fire
+  directions.io.enq.bits := request.write
   val outFree = !pending || send.fire
-
-  // 已授权写优先，但写相同行时要等回填结束。其余机会由 MSHR 轮流取字。
-  val storeBusy = active(_.base === d.line(io.store.bits.addr)).orR
+  val storeBusy = filling && base === d.line(io.store.bits.addr)
   io.store.ready := run && outFree && !storeBusy
-  val arb = Module(new RRArbiter(new CacheOwner(d), d.mshrs))
-  for ((port, i) <- arb.io.in.zipWithIndex) {
-    val miss = misses(i)
-    port.valid := busy(i) && miss.sent < d.lineWords.U
-    port.bits.write := false.B
-    port.bits.slot := i.U
-    port.bits.word := miss.nextWord
-    when(port.fire) { miss.sent := miss.sent + 1.U }
-  }
-  val refill = arb.io.out
-  refill.ready := run && outFree && !io.store.fire
+  val issueBeat = run && outFree && !io.store.fire && filling && sent < d.lineWords.U
   when(outFree) {
-    val miss = at(misses, refill.bits.slot)
-    pending := io.store.fire || refill.fire
-    owner := refill.bits
-    owner.write := io.store.fire
+    pending := io.store.fire || issueBeat
     request.write := io.store.fire
     request.data := io.store.bits.data
     request.mask := io.store.bits.mask
-    request.addr := Mux(io.store.fire, io.store.bits.addr, miss.address(refill.bits.word))
+    request.addr := Mux(io.store.fire, io.store.bits.addr, address(sent))
   }
+  when(issueBeat) { sent := sent + 1.U }

-  // 2. 响应与原请求按序匹配。写响应交给写队列，读响应广播给同字的所有等待者。
   val response = io.mem.rsp
-  val front = owners.io.deq
+  val front = directions.io.deq
   response.ready := run && front.valid
   front.ready := response.fire
-  val returning = response.fire && !front.bits.write
-  val slot = front.bits.slot
-  val row = at(misses, slot)
-  val offset = front.bits.word
-  val wordMask = UIntToOH(offset, d.lineWords)
-  val arrived = row.received | wordMask
-  val fillAddr = row.address(offset)
+  io.ack.valid := response.fire && front.bits
+  io.ack.bits := response.bits.error
+  val returning = response.fire && !front.bits
+  val fillAddr = address(received)
   val fillOK = returning && !response.bits.error
-  val publishLine = fillOK && arrived.andR && !row.failed.orR
-  io.fill.valid := returning && !row.draining
-  io.fill.bits.addr := fillAddr
-  io.fill.bits.data := response.bits.data
-  io.fill.bits.error := response.bits.error
-  io.ack.valid := response.fire && front.bits.write
-  io.ack.bits := response.bits.error
+  val last = returning && received.andR
+  val publishLine = last && !response.bits.error && !failed

-  // 3. 命中来源有三种：完整行、回填中已经收到的字、本拍刚到达的字。
+  // Keep critical-word-first bus order. Release the load only on the final beat.
+  val critical = RegEnable(response.bits.data, returning && received === 0.U)
+  val criticalError = RegEnable(response.bits.error, returning && received === 0.U)
+  io.fill.valid := last && !cancelled && !io.flush
+  io.fill.bits.addr := Cat(base, first, 0.U(2.W))
+  io.fill.bits.data := critical
+  io.fill.bits.error := criticalError
+
   val addr = io.read.bits
   val set = d.set(addr)
-  val matches = hits(addr)
-  val sameLine = active(_.base === d.line(addr))
-  val merging = sameLine.orR
-  val existing = Mux1H(sameLine, misses)
-  val received = existing.received(d.word(addr))
-  val partialHit = merging && received && !existing.failed(d.word(addr))
-  val incoming = returning && fillAddr(31, 2) === addr(31, 2)
-  val bypass = incoming && !row.draining && !response.bits.error
-  val readWays = Mux(partialHit, UIntToOH(existing.way, d.ways), matches)
-  io.hit := matches.orR || partialHit || bypass
-
-  // 4. 缺失需要空 MSHR 和未锁定的路。先选空路，再看轮转指针，指针被锁时选编号最小的可用路。
-  val available = VecInit((0 until d.ways).map(w => !active(_.locks(set, w)).orR)).asUInt
-  val empty = available & VecInit(valid.map(v => !v(set))).asUInt
-  val victim = if (d.ways == 1) 0.U(d.wayBits.W) else {
-    val preferred = nextWay(set)
-    MuxCase(PriorityEncoder(available), Seq(
-      empty.orR -> PriorityEncoder(empty),
-      available(preferred) -> preferred
-    ))
-  }
-  val free = ~busy.asUInt
-  val allocate = if (d.mshrs == 1) 0.U else PriorityEncoder(free)
-  val canMerge = !existing.draining && !received
-  val canAllocate = free.orR && available.orR
-  val canMiss = !io.postedLine && Mux(merging, canMerge, canAllocate)
-
-  // 5. 只阻塞读写同一路同一 bank 的请求。出错或撤销的同字回包不能作为新读的旁路。
+  val readWays = hits(addr)
+  val empty = VecInit(valid.map(v => !v(set))).asUInt
+  val victim = if (d.ways == 1) 0.U(d.wayBits.W)
+               else Mux(empty.orR, PriorityEncoder(empty), nextWay(set))
   val update = io.ack.valid && !io.ack.bits
   val storeHits = hits(io.oldest.addr)
-  def conflictsWith(writeAddr: UInt, ways: UInt): Bool =
-    d.bank(writeAddr) === d.bank(addr) && (readWays & ways).orR
-  val fillConflict = returning && conflictsWith(fillAddr, UIntToOH(row.way, d.ways))
-  val storeConflict = update && conflictsWith(io.oldest.addr, storeHits)
-  val conflict = (incoming && !bypass) || fillConflict || storeConflict
-  io.read.ready := run && !io.flush && !conflict && (io.hit || canMiss)
-  io.miss := io.read.fire && !io.hit && !merging
-  io.merge := io.read.fire && !io.hit && merging
+  val storeConflict = update && d.bank(io.oldest.addr) === d.bank(addr) && (readWays & storeHits).orR
+  io.hit := readWays.orR
+  io.read.ready := run && !io.flush && !filling && !storeConflict && (io.hit || !io.postedLine)
+  io.miss := io.read.fire && !io.hit
+  io.merge := false.B

   // 6. 单端口同步 SRAM。本拍发地址，下一拍用对齐的 bank 和路选择读数。
@@ -200,5 +135,5 @@
     val banks = Wire(Vec(d.banks, UInt(32.W)))
     for (b <- 0 until d.banks) {
-      val writeFill = fillOK && row.way === w.U && d.bank(fillAddr) === b.U
+      val writeFill = fillOK && fillWay === w.U && d.bank(fillAddr) === b.U
       val writeStore = update && storeHits(w) && d.bank(io.oldest.addr) === b.U
       val read = io.read.fire && readWays(w) && d.bank(addr) === b.U
@@ -215,34 +150,35 @@
     readData(w) := banks(readBank)
   }
-  io.word := Mux(RegNext(bypass), RegEnable(response.bits.data, bypass), Mux1H(RegNext(readWays), readData))
+  io.word := Mux1H(RegNext(readWays), readData)

-  // 7. 分配时撤销旧 tag，所有字均成功返回后才发布新行。失败的行仍须收齐再释放。
   for (w <- 0 until d.ways) {
     when(io.miss && victim === w.U) { valid(w)(set) := false.B }
-    when(publishLine && row.way === w.U) {
+    when(publishLine && fillWay === w.U) {
       valid(w)(d.set(fillAddr)) := true.B
       tags(w)(d.set(fillAddr)) := d.tag(fillAddr)
     }
   }
-  when(io.flush) { misses.foreach(_.draining := true.B) }
+
+  // Drain all accepted traffic after flush. A cancelled load cannot wake a new tag.
+  when(io.flush && filling) { cancelled := true.B }
   when(returning) {
-    assert(at(busy, slot) && !row.received(offset))
-    row.received := arrived
-    when(response.bits.error) { row.failed := row.failed | wordMask }
-    when(arrived.andR) { at(busy, slot) := false.B }
+    assert(filling && received < sent)
+    received := received + 1.U
+    when(response.bits.error) { failed := true.B }
+    when(last) { filling := false.B }
   }
   when(io.miss) {
-    val miss = at(misses, allocate)
-    at(busy, allocate) := true.B
-    miss.base := d.line(addr)
-    miss.way := victim
-    miss.first := d.word(addr)
-    miss.sent := 0.U
-    miss.received := 0.U
-    miss.failed := 0.U
-    miss.draining := false.B
+    filling := true.B
+    base := d.line(addr)
+    fillWay := victim
+    first := d.word(addr)
+    sent := 0.U
+    received := 0.U
+    failed := false.B
+    cancelled := false.B
     if (d.ways > 1) nextWay(set) := victim + 1.U
   }
-  when(io.read.fire) { assert(PopCount(matches) +& PopCount(sameLine) <= 1.U) }
-  io.idle := run && !busy.asUInt.orR && !pending && !front.valid
+  when(filling) { assert(!io.read.fire) }
+  when(io.read.fire) { assert(PopCount(readWays) <= 1.U) }
+  io.idle := run && !filling && !pending && !front.valid
 }
```

</details>

[返回多发射优化实验索引](README.md)
