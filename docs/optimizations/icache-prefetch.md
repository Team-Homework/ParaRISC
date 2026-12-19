# I-cache 下一行预取

**建议保留为候选方案，当前整机尚未启用。** 在默认三发射配置上，预取下一个 32 B 指令缓存行后，六项性能程序的运行周期均有减少，IPC 几何平均提高 **0.82%**。含 SRAM 总面积增加 **0.47%**，估算 Fmax 降低 **0.53%**。固定在 500 MHz 时可以获得完整的 IPC 收益。若两组分别运行在各自的估算 Fmax，且外存延迟仍为 10 拍，估算吞吐量只提高 **0.28%**。

主要收益来自 `perf_towers`，其 IPC 提高 3.26%。两个排序程序各自的提升都低于 0.10%。短程序还可能因多余取指和等待在途事务排空而变慢。

## 什么时候预取

[原版 I-cache](../../src/pararisc/fetch/MultiFetchCache.scala) 缺失时先请求目标字，再回绕读完整行。已返回的字可以提前供给前端，但同一时间只有一行在回填。实验只修改临时副本的 `MultiFetchCache.scala`，利用当前行请求发完后等待响应的时间，提前发出下一行的读请求。

| 时刻 | 预取版行为 |
| --- | --- |
| 第 N 拍，需求行的第 8 个请求握手 | 若此前及本拍均未收到首字、`allowMiss` 有效、当前 PC 仍在该行，且下一行在 256 MiB RAM 内并未缓存，则置位 `ahead`。每次需求缺失最多预取一行。 |
| 第 N+1 拍起 | 从下一行的第 0 个字开始顺序请求。`aheadSent` 只在 `req.valid && req.ready` 时递增，背压期间保持请求和地址。 |
| 需求行最后一个响应握手 | 发布需求行的 tag，为预取行选择替换路。将已发出的预取字数连同本拍握手计入 `sent`，清空逐字有效位。未握手的请求在换行后继续保持。 |
| 换行后的第一拍 | 保留刚完成的行地址，仍可从缓冲区旁路该行。预取响应按序复用同一缓冲区和 SRAM，收完整行才发布新 tag。 |

[总线](../../src/pararisc/Bus.scala) 仍按序交付响应，I-cache 和 D-cache 共用仲裁器。预取不会触发下一轮预取。[前端重定向](../../src/pararisc/fetch/MultiFrontend.scala) 清空取指队列，已经启动的回填继续完成。若新路径在其他行上缺失，必须等当前回填结束才能发出请求。[退出写](../../src/pararisc/LoadStoreUnit.scala) 仍须等前端和总线排空。Core、预测器以及 AXI 接口均未改动。

## 整机对照

2026-12-19 从 `82f65f1` 的 [StudentTop](../../src/pararisc/StudentTop.scala) 默认配置生成两组 RTL。两份 `elaboration.json` 完全相同。

| 模块 | 两组共同配置 |
| --- | --- |
| 前端 | 双取指，取指队列 8 项，I-cache 1 KiB 两路、32 B 行，BHT 256 项，BTB 32 项，64 项 1 位局部历史 |
| 乱序核 | 双分派、三发射、双退休，ROB 32 项，generation 2 位，IQ 10 项 |
| 访存 | D-cache 4 KiB 两路、64 B 行、每路 4 个 bank，4 个 MSHR，Load 槽 8 个，Store 槽 16 个，普通 RAM 写缓冲开启，总线最多 16 笔在途请求 |

整机仿真采用 10 拍外存延迟，综合采用课程 `MODE=opt` 和 2.0 ns 时钟目标。变化量使用未舍入值计算。

| 指标 | 对照组 | 预取版 | 变化 |
| --- | ---: | ---: | ---: |
| 正确性 | 19/19 | 19/19 | 全部通过 |
| IPC 几何平均 | 1.12122587 | 1.13038926 | +0.82% |
| 含 SRAM 总面积（μm²） | 17,068.894 | 17,149.784 | +80.890 |
| 组合逻辑（μm²） | 9,454.707 | 9,525.974 | +71.267 |
| 时序逻辑（μm²） | 5,539.525 | 5,549.148 | +9.623 |
| SRAM（μm²） | 2,074.662 | 2,074.662 | 0 |
| 映射后 DFF 数 | 18,997 | 19,030 | +33 |
| 估算 Fmax（MHz） | 544.68 | 541.80 | −2.88 |
| 最小周期（ns） | 1.83594 | 1.84570 | +0.00977 |
| 500 MHz 下最差 setup 余量（ps） | 164.924 | 154.390 | −10.534 |
| IPC × Fmax（百万指令/秒） | 610.71 | 612.44 | +0.28% |

按[课程评分标准](../../README-ZH.md#评分标准与时间安排)，两组本地结果均满足阶段三和 500 MHz 加分条件，预取没有改变得分档位。

## 哪些程序受益

每项 IPC 用动态指令数除以运行周期，六个未舍入的比值等权计算几何平均。六项共节省 491 拍，其中 `perf_towers` 节省 163 拍。它的基线只有 5,166 拍，因此相对收益远大于两个排序程序。

| 用例 | 动态指令 | 对照周期 | 预取周期 | 对照 IPC | 预取 IPC | IPC 变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| perf_median | 6,961 | 7,179 | 7,145 | 0.969634 | 0.974248 | +0.476% |
| perf_multiply | 21,722 | 17,273 | 17,229 | 1.257570 | 1.260781 | +0.255% |
| perf_qsort | 139,900 | 144,140 | 144,057 | 0.970584 | 0.971143 | +0.058% |
| perf_rsort | 195,719 | 141,995 | 141,858 | 1.378351 | 1.379682 | +0.097% |
| perf_towers | 5,278 | 5,166 | 5,003 | 1.021680 | 1.054967 | +3.258% |
| perf_vvadd | 4,524 | 3,795 | 3,765 | 1.192095 | 1.201594 | +0.797% |

### 46 行预取中有 44 行被前端使用

箭头表示对照组 → 预取版。每行按回填完成计一次。若该行被替换前有指令进入取指队列，就计一次使用。其中 37 行在回填完成前已经供给了第一条指令。**95.65% 的使用率按入队统计**，包含以后可能被冲刷的指令，无法据此判断有多少条最终退休。

| 用例 | 按需回填行数 | 预取行数 | 使用行数 | 回填中首次使用 | 整机 AR 握手次数 | 取指队列为空的拍数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| perf_median | 10 → 6 | 5 | 4 | 3 | 1,312 → 1,320 | 663 → 610 |
| perf_multiply | 11 → 7 | 4 | 4 | 4 | 520 → 520 | 904 → 851 |
| perf_qsort | 19 → 10 | 9 | 9 | 6 | 9,528 → 9,528 | 10,503 → 10,370 |
| perf_rsort | 31 → 20 | 11 | 11 | 10 | 21,480 → 21,480 | 666 → 496 |
| perf_towers | 37 → 23 | 15 | 14 | 12 | 424 → 432 | 733 → 533 |
| perf_vvadd | 7 → 5 | 2 | 2 | 2 | 1,288 → 1,288 | 147 → 116 |
| 合计 | 115 → 71 | 46 | 44 | 37 | 34,552 → 34,568 | 13,616 → 12,976 |

按需回填减少 44 行，额外预取 46 行，净增 2 行。每行 8 个字，I-cache 读响应由 920 次增至 936 次。D-cache 读响应两组均为 33,632 次，恰好解释了整机读请求净增的 16 次。队列为空的时间减少 640 拍，其中包含重定向等影响，不能直接换算为节省的运行周期。

独立观察器复用两组 Verilator 模型和[课程内存模型](../../scripts/sim.cpp)，在非复位上升沿前采样并逐项核对退出值和周期。首字返回时按组和路记录行地址及 `prefetch`，在 `last` 时统计回填，在 `accepted_0` 时用 PC 匹配首次使用。另统计 `arvalid && arready` 和 [FetchQueue](../../src/pararisc/fetch/FetchQueue.scala) 的 `count == 0`。

### 短程序的反例

两组都通过了[整机定向程序](../../tests/memory_system/run.py)，退出值均为 44122。程序覆盖同址 Store 前递、错误路径退出写、Load 与除法写回竞争，以及退出前仍有普通写在途的情况。

| 外存延迟（拍） | 对照周期 | 预取周期 | 周期变化 |
| ---: | ---: | ---: | ---: |
| 1 | 95 | 95 | 0 |
| 10 | 139 | 146 | +7 |
| 20 | 189 | 189 | 0 |
| 65 | 445 | 308 | −137 |

10 拍延迟时，I-cache 从读 4 行增至 6 行。按内存模型调用 `step` 前的周期号，最后一次普通写的 AW 握手从第 109 拍推迟到第 116 拍，退出写的 AW 从第 126 拍推迟到第 133 拍，最终 B 从第 138 拍推迟到第 145 拍。这段轨迹能确认写事务完成时间推迟了 7 拍，尚未单独量化总线竞争与排空等待各占多少。

实验版另用[前端测试](../../tests/multi_frontend/frontend.cpp)和临时驱动验证了换行同拍握手、请求受阻、连续重定向、复位、地址上界、已缓存行和错误响应。30,000 拍随机测试通过。额外的 200,000 拍长延迟压力测试核对了 30,212 条指令，包含 4,240 次重定向，峰值为 16 笔在途读。

## 面积和关键路径

**新增的 33 个触发器都在 I-cache。** 展平网表中归属于 `MultiFetchCache` 的 DFF 从 1,379 个增至 1,412 个，与新增状态相符。保存刚完成回填的行地址需要 27 位，记录已发预取字数需要 4 位，`ahead` 和 `prefetch` 各占 1 位。两行共用回填缓冲区，SRAM 面积不变。

另用 `MODE=diagnose` 保留层次定位开销。`memory/frontend/cache` 子树面积从 1,527.666 增至 1,635.558 μm²，整机面积从 17,672.521 增至 17,777.745 μm²，Fmax 从 352.13 降至 349.73 MHz。该模式限制跨模块优化，整机取舍采用前面的 `opt` 结果。

**两组最慢路径都从 [ReorderBuffer](../../src/pararisc/ReorderBuffer.scala) 到 [MultiPredictor](../../src/pararisc/fetch/MultiPredictor.scala)。** 在各自的 `opt` 网表上沿用原 Liberty 和 SDC，用 OpenSTA 复查以下路径。余量单位为 ps。

| 路径范围 | 对照组 | 预取版 |
| --- | ---: | ---: |
| 整机最差 setup 余量 | 164.924 | 154.390 |
| 从 I-cache 寄存器出发的最差余量 | 685.8 | 608.3 |
| 以 I-cache 寄存器为终点的最差余量 | 636.4 | 662.5 |

本次最差路径分别为 `_257218_/QN → _255269_/D` 和 `_259369_/QN → _257843_/D`。重新综合后实例编号可能变化。复查时可按单元类型和引脚连接匹配 `mapped.v` 与 `design.json`，再用 `src` 属性定位 RTL 模块。对 I-cache 的触发器分别用 `report_checks -path_delay max` 限定 `-from` 时钟引脚和 `-to` 数据引脚。每组各做了一次展平映射，全局门级映射和缓冲分布也会影响时序，无法将 2.88 MHz 的频差全部归因于预取逻辑。

## 复现与核验

实测工作树基于 `82f65f1ffa124ad67563bda47df7326378e7915c`，另有两份文件的本地注释差异。从该提交的干净源码和文末补丁重新生成两组 RTL 后，各自的 `student_top.sv`、`filelist.f` 和 `elaboration.json` 均与实测输入逐字节一致。下面的命令内含两个 RTL 的 SHA-256 校验值。

使用[项目工具链](../environment.md)中的 JDK 21、Mill 1.1.2、Scala 2.13.18、Chisel 7.7.0、firtool 1.139.0，课程 AppImage 中的 Verilator 5.020、Yosys 0.63、ABC、ASAP7 RVT TT 和 OpenSTA 3.1.0。ABC 使用默认驱动单元和 5 fF 负载。两组 OpenSTA 均有相同的标准单元库 `Warning 1212`，时序约束完整性检查通过。测试集已核对 Git tree，与仓库锁定的 `29f980727f7d99a1842a58f34091c7579ba3fe85` 一致。

在包含本文的仓库根目录用 Bash 运行。若未初始化测试子模块，先将 `TESTCASES` 设为同版本测试集的绝对路径。命令只在新建的临时目录应用补丁，覆盖两组 RTL 生成、整机正确性、性能和两种综合模式。事件采样、额外定向测试和指定端点的 STA 需另行运行。

```bash
set -euo pipefail
rev=82f65f1ffa124ad67563bda47df7326378e7915c
doc=docs/optimizations/icache-prefetch.md
cases=${TESTCASES:-"$PWD/testcases"}
out=$(mktemp -d)
echo "$out"
sed -n '/^```diff$/,/^```$/p' "$doc" | sed '1d;$d' > "$out/prefetch.diff"
for v in base pf; do
  d="$out/$v"
  mkdir "$d"
  git archive "$rev" src scripts tests Makefile config.mk build.mill .mill-version \
    cpu2026-tools-x86_64.AppImage | tar -x -C "$d"
  if [[ "$v" == pf ]]; then
    git -C "$d" apply --check "$out/prefetch.diff"
    git -C "$d" apply "$out/prefetch.diff"
  fi
  make -C "$d" rtl RTL_DIR="$d/rtl"
  grep -Fx student_top.sv "$d/rtl/filelist.f"
  grep '^module student_top(' "$d/rtl/student_top.sv"
done
cmp "$out/base/rtl/elaboration.json" "$out/pf/rtl/elaboration.json"
(cd "$out" && sha256sum -c <<'HASHES'
3359a6c085a4100e1bd3a106880b40630b9d33f54f9138dc61df648128f184b3  base/rtl/student_top.sv
f8b93b004731de5e5b5483b40e4f52c0ebe9904184186bd63cc84c52dc7076f8  pf/rtl/student_top.sv
HASHES
)
for v in base pf; do
  d="$out/$v"
  filelist="$d/rtl/filelist.f"
  make -C "$d" build FILELIST="$filelist" BUILD="$d/sim" JOBS=2
  for target in test perf; do
    make -C "$d" "$target" SIM="$d/sim/sim" BUILD="$d/sim" TESTCASES="$cases" \
      LATENCY=10 MAX_CYCLES=20000000 | tee "$d/$target.log"
  done
  for mode in opt diagnose; do
    make -C "$d" synth FILELIST="$filelist" SYNTH_OUT="$d/synth" \
      MODE="$mode" CLOCK_PERIOD_NS=2.0
  done
done
```

<details>
<summary>实验版 Chisel 差异（仅用于在 82f65f1 的临时副本中复现）</summary>

```diff
--- a/src/pararisc/fetch/MultiFetchCache.scala
+++ b/src/pararisc/fetch/MultiFetchCache.scala
@@ -6,7 +6,7 @@
 import scala.language.reflectiveCalls

 /** 同步读 I-Cache。lookupPc 在上升沿进入各 bank，下一拍 pc 和 words 同时有效。
-  * 最多保留一条正在回填的 cache line，行内允许多笔按序返回的读请求在途。
+  * 需求行发完后可以先请求下一行。两行按序回包，共用一个回填缓冲区。
   */
 class MultiFetchCache(p: MultiFetchConfig) extends Module {
   val io = IO(new Bundle {
@@ -44,15 +44,6 @@
   io.idle := !busy
   io.miss := io.allowMiss && !busy && !hits.asUInt.orR && !reset.asBool

-  // 优先填空路。组满后按组内轮转指针替换，避免冲突地址总是驱逐同一路。
-  val victim = if (p.icacheWays == 1) 0.U(wayBits.W) else {
-    val replace = RegInit(VecInit(Seq.fill(p.sets)(0.U(wayBits.W))))
-    val empty = VecInit(valid.map(v => !v(set))).asUInt
-    val choice = Mux(empty.orR, PriorityEncoder(empty), replace(set))
-    when(io.miss) { replace(set) := choice + 1.U }
-    choice
-  }
-
   // 2. 回填始终沿用分配时的 PC 和路。即使重定向，也要按原顺序收齐整行。
   val fillPc = Reg(UInt(32.W))
   val fillWay = Reg(UInt(wayBits.W))
@@ -60,24 +51,28 @@
   val received = RegInit(0.U((wordBits + 1).W))
   val buffer = Reg(Vec(p.lineWords, new CachedInstruction))
   val present = RegInit(VecInit(Seq.fill(p.lineWords)(false.B)))
-  when(io.miss) {
-    busy := true.B
-    fillPc := pc
-    fillWay := victim
-    sent := 0.U
-    received := 0.U
-    present.foreach(_ := false.B)
-  }
+  val prefetch = RegInit(false.B) // 当前回填是否来自预取，禁止递归预取
+  val ahead = RegInit(false.B) // 已经决定发第二行，在第一行收完前保持
+  val aheadSent = RegInit(0.U((wordBits + 1).W))
+  val nextBase = Cat(lineOf(fillPc) + 1.U, 0.U(offsetBits.W))
+  val nextSet = setOf(nextBase)
+  val cached = valid.zip(tags).map { case (v, t) =>
+    v(nextSet) && t(nextSet) === tagOf(nextBase)
+  }.reduce(_ || _)

   // 请求和响应从同一缺失字开始回绕，分别在各自的握手沿前进。
   def fillOffset(count: UInt): UInt = (offsetOf(fillPc) + count)(wordBits - 1, 0)
   def fillAddress(offset: UInt): UInt = Cat(lineOf(fillPc), offset, 0.U(2.W))
   val filling = busy && !reset.asBool
   val request = io.mem.req
-  request.valid := filling && sent < p.lineWords.U
+  val sendCurrent = sent < p.lineWords.U
+  request.valid := filling && (sendCurrent || (ahead && aheadSent < p.lineWords.U))
   request.bits := 0.U.asTypeOf(request.bits)
-  request.bits.addr := fillAddress(fillOffset(sent))
-  when(request.fire) { sent := sent + 1.U }
+  request.bits.addr := Mux(sendCurrent, fillAddress(fillOffset(sent)),
+    Cat(lineOf(nextBase), aheadSent(wordBits - 1, 0), 0.U(2.W)))
+  val aheadAfter = aheadSent + (request.fire && !sendCurrent).asUInt
+  when(request.fire && sendCurrent) { sent := sent + 1.U }
+  when(request.fire && !sendCurrent) { aheadSent := aheadAfter }

   val response = io.mem.rsp
   response.ready := filling && received < sent
@@ -86,6 +81,24 @@
   val returnOffset = fillOffset(received)
   val returnAddress = fillAddress(returnOffset)

+  // 只利用首个响应尚未到来的等待窗口。决定后即使遇到重定向或背压也收完两行。
+  when(request.fire && sent === (p.lineWords - 1).U && !prefetch &&
+       received === 0.U && !returning && io.allowMiss && lineOf(pc) === lineOf(fillPc) &&
+       !nextBase(31, 28).orR && !cached) {
+    ahead := true.B
+  }
+  // MemPort 有序，需求行的最后一次响应握手后，下一拍才可能写预取行。
+  val promote = last && ahead
+  val allocate = io.miss || promote
+  val allocSet = Mux(busy, nextSet, set)
+  val victim = if (p.icacheWays == 1) 0.U(wayBits.W) else {
+    val replace = RegInit(VecInit(Seq.fill(p.sets)(0.U(wayBits.W))))
+    val empty = VecInit(valid.map(v => !v(allocSet))).asUInt
+    val choice = Mux(empty.orR, PriorityEncoder(empty), replace(allocSet))
+    when(allocate) { replace(allocSet) := choice + 1.U }
+    choice
+  }
+
   // 直接跳转目标随指令一起缓存，查询时预测器只需选择目标或顺序地址。
   val inst = response.bits.data
   val displacement = Mux(inst(6, 0) === "h6f".U, Util.jumpOffset(inst), Util.branchOffset(inst))
@@ -99,6 +112,18 @@
     received := received + 1.U
     when(last) { busy := false.B }
   }
+  when(allocate) {
+    busy := true.B
+    prefetch := promote
+    fillPc := Mux(promote, nextBase, pc)
+    fillWay := victim
+    // 同拍握手的预取字也必须计入，未握手的地址在换行后保持不变。
+    sent := Mux(promote, aheadAfter, 0.U)
+    received := 0.U
+    present.foreach(_ := false.B)
+    ahead := false.B
+    aheadSent := 0.U
+  }

   // 3. 每个 bank 只有一个读写端口。双取指从奇数号字起步时，偶 bank 读下一行。
   def accessBank(bank: Int, writing: Bool): UInt = {
@@ -119,7 +144,7 @@
   val data = Wire(Vec(p.icacheWays, Vec(p.fetchWidth, UInt(dataBits.W))))
   for (way <- 0 until p.icacheWays) {
     // 第一笔写之前撤销旧 tag，最后一笔写完成才发布新 tag。
-    when(io.miss && victim === way.U) { valid(way)(set) := false.B }
+    when(allocate && victim === way.U) { valid(way)(allocSet) := false.B }
     when(last && fillWay === way.U) {
       tags(way)(setOf(fillPc)) := tagOf(fillPc)
       valid(way)(setOf(fillPc)) := true.B
@@ -134,16 +159,20 @@
   // 4. 先选命中的路，再按行内字号选择 bank。行末的第二条留到下次查找。
   // 最后一个字写入后仍旁路一拍，等 SRAM 恢复有效读数。
   val bankData = Mux1H(readable, data)
-  val fromBuffer = (busy || RegNext(last, false.B)) && lineOf(pc) === lineOf(fillPc)
+  // 换行后 fillPc 已经前移，但 buffer 在新响应到达前仍包含刚写完的整行。
+  val justFilled = RegNext(last, false.B) && lineOf(pc) === RegEnable(lineOf(fillPc), last)
+  val fromBuffer = justFilled || (busy && lineOf(pc) === lineOf(fillPc))
   val firstWord = offsetOf(pc)
   for ((word, lane) <- io.words.zipWithIndex) {
     val position = firstWord +& lane.U
     val offset = position(wordBits - 1, 0)
     val sameLine = !position(wordBits) // 保留加法进位，跨行时禁止把行首当成下一条
     val ramWord = if (p.fetchWidth == 1) bankData(0) else bankData(offset(0))
-    word.valid := sameLine && Mux(fromBuffer, present(offset), readable.asUInt.orR)
+    word.valid := sameLine && Mux(fromBuffer, justFilled || present(offset), readable.asUInt.orR)
     word.bits := Mux(fromBuffer, buffer(offset), ramWord.asTypeOf(new CachedInstruction))
   }
   assert(received <= sent && sent <= p.lineWords.U)
+  assert(!ahead || (busy && !prefetch && sent === p.lineWords.U && aheadSent <= p.lineWords.U))
+  when(promote) { assert(!cached && nextSet =/= setOf(fillPc)) }
   assert(PopCount(hits) <= 1.U)
 }
```

</details>

[返回多发射优化实验索引](README.md)
