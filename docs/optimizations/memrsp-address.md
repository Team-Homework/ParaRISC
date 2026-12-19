# MemRsp 回传完整地址能否减少队头阻塞？

**建议保留原版的按序响应和精简归属队列。** 在默认三发射整机上，让 `MemRsp` 回传 32 位地址，并用地址替代 D-cache 的回填归属记录，六项性能程序都没有节省一个周期。含 SRAM 总面积增加 1.41%，本次综合估算的 Fmax 降低 4.57%。

这次实验检验的是**改变响应归属的记录方式**。读写响应仍共用一个交付顺序。课程用例中没有观测到可消除的响应等待，在刻意使读写响应错开的测试中，两版又都受制于相同的交付规则。

## 改了什么

[AXI4-Lite](../axi4-lite.md) 的 R 和 B 通道都不返回请求地址。要让缓存收到原始字节地址，必须在 CPU 内部保存它。实验只在临时副本中改动下列四处，表中链接指向原版。

| 位置 | 对照组 | 地址版 |
| --- | --- | --- |
| [MemRsp](../../src/pararisc/fetch/FetchTypes.scala) | 32 位数据和 1 位错误标志 | 另带 32 位原始地址和 1 位写方向，共 66 位，无请求 ID |
| [Bus](../../src/pararisc/Bus.scala) | `owners` 记 I/D 来源，`directions` 记读写方向，各 16 × 1 位 | 保留来源队列，将 `directions` 扩至 16 × 33 位，方向和地址一起进出 |
| [I-cache](../../src/pararisc/fetch/MultiFetchCache.scala) | 用缺失 PC 和已收字数推算本次回填地址 | 用响应地址选择行内字、SRAM 位置并计算分支目标，计数器跟踪进度 |
| [D-cache](../../src/pararisc/D-cache.scala) | 16 项 `CacheOwner` 队列，每项存写方向、MSHR 槽号和行内字号 | 用在途计数器控制容量，读响应以 `addr[31:6]` 匹配 4 个 MSHR，用 `addr[5:2]` 选字。写响应用地址定位缓存 |

无背压时，第 N 拍缓存请求握手并记录来源，第 N+1 拍适配器接受请求并记录方向和地址，第 N+2 拍可在 AXI 侧发出。AW、W 仍可分拍握手，两者都完成才算发出写请求。响应受阻时保留队首，直到 `rsp.valid && rsp.ready` 才出队。地址版没有增加流水级，D-cache 队满时仍不接收新请求。

**地址能定位缓存行，不能唯一标识事务。** 同一行的读缺失合并到一个 MSHR，回包时断言恰好命中一个在用槽。flush 后保留正在排空的槽，抑制旧请求唤醒。同址的两笔 Store 仍由 [StoreBuffer](../../src/pararisc/StoreBuffer.scala) 按授权顺序确认，用最老一笔的掩码和数据更新缓存。Core 的提交授权、MMIO 退出和顶层 AXI 接口均未改变。

## 整机结果

2026-12-19，以 `6fdac8a` 的 [StudentTop](../../src/pararisc/StudentTop.scala) 默认配置做对照。两组 `elaboration.json` 完全相同。双取指、双分派、三发射、双退休，ROB 32 项、generation 2 位、IQ 10 项。I-cache 1 KiB 两路、32 B 行，D-cache 4 KiB 两路、64 B 行、每路 4 个 bank。Load 槽 8 个、Store 槽 16 个，普通 RAM 写缓冲开启，总线最多 16 笔在途请求。

下表使用 Verilator 仿真和课程 `MODE=opt` 展平综合。外存延迟设为 10 拍，时钟目标为 2.0 ns。变化量由未舍入值计算。

| 指标 | 对照组 | 地址版 | 变化 |
| --- | ---: | ---: | ---: |
| 正确性 | 19/19 | 19/19 | 全部通过 |
| IPC 几何平均 | 1.12122587 | 1.12122587 | 0.00% |
| 总面积（μm²） | 17,068.894 | 17,308.866 | +239.972 |
| 组合逻辑（μm²） | 9,454.707 | 9,579.789 | +125.082 |
| 时序逻辑（μm²） | 5,539.525 | 5,654.416 | +114.890 |
| SRAM（μm²） | 2,074.662 | 2,074.662 | 0 |
| 映射后 DFF 数 | 18,997 | 19,391 | +394 |
| 估算 Fmax（MHz） | 544.68 | 519.80 | −24.88 |
| 最小周期（ns） | 1.83594 | 1.92383 | +0.08789 |
| 500 MHz 下最差 setup 余量（ps） | 164.924 | 77.082 | −87.842 |
| IPC × Fmax（百万指令/秒） | 610.71 | 582.81 | −4.57% |

固定在 500 MHz 时两组吞吐量相同。最后一行假设两组各自运行在估算频率上限，外存仍按固定拍数响应。按[课程评分标准](../../README-ZH.md#评分标准与时间安排)，两组本地结果都满足阶段三和 500 MHz 加分条件，地址版没有增加分数。

## 为什么 IPC 没有变化

所有 19 项正确性和 6 项性能测试的周期数逐项相同。下表的 IPC、R 和 B 握手次数两组共用。每项 IPC 用动态指令数除以周期数，几何平均使用六个未舍入的比值。

| 用例 | 动态指令 | 对照周期 | 地址版周期 | 两组 IPC | R 握手 | B 握手 | 响应受阻拍数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| perf_median | 6,961 | 7,179 | 7,179 | 0.969634 | 1,312 | 403 | 0 |
| perf_multiply | 21,722 | 17,273 | 17,273 | 1.257570 | 520 | 108 | 0 |
| perf_qsort | 139,900 | 144,140 | 144,140 | 0.970584 | 9,528 | 13,751 | 0 |
| perf_rsort | 195,719 | 141,995 | 141,995 | 1.378351 | 21,480 | 28,683 | 0 |
| perf_towers | 5,278 | 5,166 | 5,166 | 1.021680 | 424 | 1,621 | 0 |
| perf_vvadd | 4,524 | 3,795 | 3,795 | 1.192095 | 1,288 | 301 | 0 |

**课程整机测试没有触发响应等待。** 独立观察器复用各组的 Verilator 模型和[课程内存模型](../../scripts/sim.cpp)，在非复位上升沿前采样，核对退出值和周期数。每组共 319,548 拍，34,552 次 R 握手、44,867 次 B 握手。`rvalid && !rready`、`bvalid && !bready` 和 R、B 同时有效的计数均为零。两组五个通道上有效事务的周期、载荷和握手逐项相同。

[总线](../modules/bus.md)每拍最多发出一笔事务。按观察器在 `Memory.step` 前读取的周期号，第 N 拍握手的请求在下一拍才可被服务，此时 `step` 已将计数推进至 N+2，响应到期值为 `N+2+LATENCY`。在这些轨迹中，从 AR 握手或 AW、W 均完成，到相应 R 或 B 握手都相隔 12 拍。读写间隔相同，先发者先到，峰值为 12 笔已发出且未响应的事务。

**改变返回延迟后，队头阻塞仍然存在。** 例如先发读、后发写，若 B 先有效而 R 未到，`directions` 队首仍指向读，适配器保持 `bready=0`。即使保存了写地址，也没有允许 B 越过 R 的通路。

[Bus 独立测试](../../tests/bus/bus.cpp#L134)在深度 16 下执行定向用例和 30,000 拍固定种子随机测试，独立控制 R、B 返回时间和上下游背压。当队首所需通道尚未有效、另一通道已有效时，`blocked` 加一。两版在完整的 30,278 拍测试中都记录到 **4,524 拍**。该计数来自独立压力测试，不能当作整机可节省的周期数。若要评估分离 R/B 交付的收益，需要另做实验，并单独验证同址顺序、旧响应排空和 Store 确认。

## 面积开销来自哪里

方向队列增加 `16 × 32 = 512` 个地址位。原 D-cache 归属队列每项只有 `1 + 2 + 4 = 7` 位，删除它可省 112 个载荷位。两者相抵后仍多 400 位。计入队列指针、在途计数和其他寄存器的变化，`opt` 网表实际净增 394 个 DFF。每个映射到的 `DFFHQNx1` 面积为 0.2916 μm²，乘积 114.8904 μm² 与时序逻辑增量一致。

另用 `MODE=diagnose` 保留层次定位开销。下表各项均含子模块，父子行不能相加。

| 模块 | 对照组面积（μm²） | 地址版面积（μm²） | 变化（μm²） |
| --- | ---: | ---: | ---: |
| `memory/bus` | 128.406 | 398.340 | +269.934 |
| `memory/bus/adapter/directions` | 19.114 | 289.048 | +269.934 |
| `memory/lsu/cache` | 2,791.849 | 2,745.980 | −45.869 |
| `memory/lsu/cache/owners` | 72.900 | 已移除 | −72.900 |
| `memory/frontend/cache` | 1,527.666 | 1,538.091 | +10.425 |

原归属队列占 72.900 μm²。加入行地址匹配、槽号选择和计数等改动后，整个 D-cache 只节省 45.869 μm²，抵消不了加宽方向队列的开销。分层模式下整机面积从 17,672.521 增至 17,907.419 μm²，估算 Fmax 从 352.13 降至 347.35 MHz。该模式限制跨模块优化，整机取舍以前面的 `opt` 结果为准。

## 为什么频率降低

**地址版的最慢路径落在退休与预测器训练逻辑。** [Core](../../src/pararisc/Core.scala#L113) 通过 `sbHead` 选出最老的推测 Store，判断能否交给 LSU。[ROB](../../src/pararisc/ReorderBuffer.scala#L89) 允许获授权的普通 RAM 写在同拍退休。[训练口](../../src/pararisc/Core.scala#L433) 根据退休情况选择分支，驱动 [MultiPredictor](../../src/pararisc/fetch/MultiPredictor.scala#L62) 更新 BHT 计数器。

用原 `opt` 网表、Liberty 和 SDC 重新运行 OpenSTA，固定起止寄存器比较。粗体为两组各自最差的 setup 余量，单位为 ps。

| 路径或起点范围 | 对照组 | 地址版 |
| --- | ---: | ---: |
| `ROB.head[3] → counters[243][1]` | **164.924** | 123.035 |
| `Core.sbHead[2] → counters[236][1]` | 249.701 | **77.082** |
| 从两个 `ResponseOrder` 中任一寄存器出发 | 703.603 | 543.214 |
| 仅从新增的 512 个地址位出发 | 无此路径 | 702.009 |

两版的 Core、ReorderBuffer 和 MultiPredictor RTL 逐字节一致。对同一条 `sbHead[2]` 至 BHT 的路径，映射后的缓冲器从 9 个增至 11 个，缓冲延迟从约 481 ps 增至 598 ps，数据到达时间从 1,690.304 ps 增至 1,863.063 ps。由于最慢路径发生切换，整机最差余量减少的是 87.842 ps。

地址版响应队列的最慢路径从方向队列的读指针到 I-cache SRAM 写数据端。若只看新增地址位，最慢路径到 D-cache SRAM 地址端，仍有 702.009 ps 余量。两组各做了一次展平综合。全局映射和缓冲分布的变化会影响其他模块，无法据此将 24.88 MHz 的频差全部归因于地址比较器，也无法推断其他配置会有同样的频差。

## 复现与核验

实测源码基于 `6fdac8a0c6c323b7a01f35a4e1cf416a170e8401`，带有本地注释。已从该提交的干净源码和文末差异重新生成两版 RTL，`student_top.sv`、`filelist.f` 和 `elaboration.json` 分别与实测输入逐字节相同。清单只包含同目录的 `student_top.sv`。

| 版本 | `student_top.sv` SHA-256 |
| --- | --- |
| 对照组 | `3359a6c085a4100e1bd3a106880b40630b9d33f54f9138dc61df648128f184b3` |
| 地址版 | `9de99ad0fab1b51348cc1c2df9b3dde238f5de956b6ce5dfff169e885f41ee07` |

使用[项目工具链](../environment.md)中的 JDK 21、Mill 1.1.2、Scala 2.13.18、Chisel 7.7.0、firtool 1.139.0，课程 AppImage 中的 Verilator 5.020、Yosys 0.63、ABC、ASAP7 RVT TT 和 OpenSTA 3.1.0。ABC 使用默认驱动单元和 5 fF 负载。两组 OpenSTA 均有相同的标准单元库 `Warning 1212`，约束完整性检查通过。测试集已核对 Git tree，与仓库锁定的 `29f980727f7d99a1842a58f34091c7579ba3fe85` 一致。

在包含本文的仓库根目录用 Bash 运行。若未初始化测试子模块，将 `TESTCASES` 设为同版本测试集的绝对路径。下列命令只在新建的临时目录中应用补丁、生成和测量。

```bash
set -euo pipefail
rev=6fdac8a0c6c323b7a01f35a4e1cf416a170e8401
doc=docs/optimizations/memrsp-address.md
cases=${TESTCASES:-"$PWD/testcases"}
out=$(mktemp -d)
echo "$out"
sed -n '/^```diff$/,/^```$/p' "$doc" | sed '1d;$d' > "$out/address.diff"
for variant in base addr; do
  d="$out/$variant"
  mkdir "$d"
  git archive "$rev" src scripts tests Makefile config.mk build.mill .mill-version \
    cpu2026-tools-x86_64.AppImage | tar -x -C "$d"
  if [[ "$variant" == addr ]]; then
    git -C "$d" apply --check "$out/address.diff"
    git -C "$d" apply "$out/address.diff"
  fi
  make -C "$d" rtl RTL_DIR="$d/rtl"
  sha256sum "$d/rtl/student_top.sv"
done
cmp "$out/base/rtl/elaboration.json" "$out/addr/rtl/elaboration.json"
for variant in base addr; do
  d="$out/$variant"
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

上述命令覆盖整机正确性、性能和两种综合模式。事件采样、指定端点的 STA 和以下定向测试需另外运行。

- 两组都在 1、10、20、65 拍外存延迟下通过[整机定向程序](../../tests/memory_system/run.py)，分别耗时 95、139、189、445 拍，退出值均为 44122。Bus 测试覆盖 AW 先到、W 先到、同时握手、复位和错误注入。地址版的独立驱动还核对了响应地址和方向。
- 地址版通过[前端测试](../../tests/multi_frontend/frontend.cpp)的定向用例和 30,000 拍随机测试，独立驱动用待返回请求队首的地址填入 `rsp.bits.addr`，`write` 置零。[D-cache 联测](../../tests/dcache/run.py)在 1、2、4 路各通过定向用例和 3,000 次随机操作。
- 用 `synth/opt/report.json` 核对 RTL 和库的哈希。用 `mapped.v` 和 `design.json` 匹配单元及引脚连接，再从 `synth.ys` 的 `dfflibmap` 步骤导出 RTLIL 核对寄存器名。在原约束下用 `report_checks -path_delay max` 的 `-from`、`-to` 复查下表。重新映射后实例编号可能变化。
- 复查响应队列时，按 RTLIL 中的 `controller.owners` 和 `adapter.directions` 筛选寄存器，以其时钟引脚为起点。对照组共 58 个，地址版共 570 个。只查地址时取 `directions.entries_0` 至 `entries_15` 的低 32 位，排除方向位、指针和计数器。

| 寄存器 | 对照组实例 | 地址版实例 |
| --- | --- | --- |
| `ROB.head[3]` | `_257218_` | `_262293_` |
| `counters[243][1]` | `_255269_` | `_260227_` |
| `Core.sbHead[2]` | `_246561_` | `_251273_` |
| `counters[236][1]` | `_255283_` | `_260241_` |

<details>
<summary>实验版 Chisel 差异（仅用于在 6fdac8a 的临时副本中复现）</summary>

```diff
--- a/src/pararisc/Bus.scala
+++ b/src/pararisc/Bus.scala
@@ -38,14 +38,14 @@
 }

-/** 每笔事务存一位，分别用于记录来源或读写方向。队尾可以有一笔尚未发出的请求。 */
-private[pararisc] class ResponseOrder(depth: Int) extends Module {  //每个元素1bit的环形FIFO，记录请求的归属或读写方向。队尾可以有一笔尚未发出的请求。
+/** 记录来源，或读写方向和原始地址。尾部可以有一笔尚未发出的请求。 */
+private[pararisc] class ResponseOrder(depth: Int, width: Int = 1) extends Module {
   require(depth > 0, "maxOutstanding must be positive")
   val io = IO(new Bundle {
-    val enq = Flipped(Decoupled(Bool()))
-    val deq = Decoupled(Bool())
+    val enq = Flipped(Decoupled(UInt(width.W)))
+    val deq = Decoupled(UInt(width.W))
     val pending = Input(Bool())
   })

-  val entries = Reg(Vec(depth, Bool()))
+  val entries = Reg(Vec(depth, UInt(width.W)))
   val head = Counter(depth)
   val tail = Counter(depth)
@@ -108,5 +108,5 @@

   // 已送出请求才有资格接收响应。归属由队首决定，不能跟随本拍的仲裁选择。
-  val toData = owners.io.deq.bits
+  val toData = owners.io.deq.bits(0)
   val awaiting = owners.io.deq.valid
   io.instruction.rsp.valid := awaiting && !toData && io.mem.rsp.valid
@@ -132,5 +132,5 @@
   val awSent = RegInit(false.B)
   val wSent = RegInit(false.B)
-  val directions = Module(new ResponseOrder(maxOutstanding))
+  val directions = Module(new ResponseOrder(maxOutstanding, 33))
   directions.io.pending := pending

@@ -154,5 +154,5 @@
   io.mem.req.ready := running && (!pending || launched) && directions.io.enq.ready
   directions.io.enq.valid := io.mem.req.fire
-  directions.io.enq.bits := io.mem.req.bits.write
+  directions.io.enq.bits := Cat(io.mem.req.bits.write, io.mem.req.bits.addr)
   when(io.mem.req.fire) {
     request := io.mem.req.bits
@@ -170,7 +170,9 @@

   val awaiting = directions.io.deq.valid
-  val writing = directions.io.deq.bits
+  val writing = directions.io.deq.bits(32)
   val response = io.mem.rsp
   response.valid := awaiting && Mux(writing, axi.bvalid, axi.rvalid)
+  response.bits.addr := directions.io.deq.bits(31, 0)
+  response.bits.write := writing
   response.bits.data := Mux(writing, 0.U, axi.rdata)
   response.bits.error := Mux(writing, axi.bresp, axi.rresp).orR
--- a/src/pararisc/fetch/FetchTypes.scala
+++ b/src/pararisc/fetch/FetchTypes.scala
@@ -11,5 +11,7 @@
 }

-class MemRsp extends Bundle { //bus 到 cache 的响应，32 位数据、错误标志
+class MemRsp extends Bundle {
+  val addr = UInt(32.W) // 请求的原始字节地址，AXI 对齐前
+  val write = Bool()
   val data = UInt(32.W)
   val error = Bool()
--- a/src/pararisc/fetch/MultiFetchCache.scala
+++ b/src/pararisc/fetch/MultiFetchCache.scala
@@ -84,6 +84,10 @@
   val returning = response.fire
   val last = returning && received === (p.lineWords - 1).U
-  val returnOffset = fillOffset(received)
-  val returnAddress = fillAddress(returnOffset)
+  val returnAddress = response.bits.addr
+  val returnOffset = offsetOf(returnAddress)
+  when(returning) {
+    assert(!response.bits.write && returnAddress === fillAddress(fillOffset(received)))
+    assert(!present(returnOffset))
+  }

   // 直接跳转目标随指令一起缓存，查询时预测器只需选择目标或顺序地址。
--- a/src/pararisc/D-cache.scala
+++ b/src/pararisc/D-cache.scala
@@ -39,6 +39,5 @@
 }

-private[pararisc] class CacheOwner(d: DCacheConfig) extends Bundle {
-  val write = Bool()
+private[pararisc] class RefillChoice(d: DCacheConfig) extends Bundle {
   val slot = UInt(d.slotBits.W)
   val word = UInt(d.wordBits.W)
@@ -60,5 +59,5 @@
 }

-/** MSHR 跟踪缺失，回填时先请求关键字，owner FIFO 按序记录请求归属。使用课程 SRAM，
+/** MSHR 跟踪缺失，回填时先请求关键字，按响应行地址定位 MSHR。使用课程 SRAM，
   * 命中读在握手的下一拍返回。缺失只在相应字到达时广播，LoadQueue 保存等待者。
   */
@@ -94,14 +93,12 @@
   def at[T <: Data](v: Vec[T], idx: UInt): T = if (v.length == 1) v(0) else v(idx)

-  // 1. 总线请求和归属。发送寄存器受阻时不变，真正握手后才把归属压入 FIFO。
-  val owners = Module(new Queue(new CacheOwner(d), credits))
+  // 1. 只计数，沿用原 Queue 满时不接收新请求的规则。
+  require(credits >= 1)
+  val outstanding = RegInit(0.U(log2Ceil(credits + 1).W))
   val pending = RegInit(false.B)
   val request = Reg(new MemReq)
-  val owner = Reg(new CacheOwner(d))
   val send = io.mem.req
-  send.valid := run && pending && owners.io.enq.ready
+  send.valid := run && pending && outstanding < credits.U
   send.bits := request
-  owners.io.enq.valid := send.fire
-  owners.io.enq.bits := owner
   val outFree = !pending || send.fire

@@ -109,9 +106,8 @@
   val storeBusy = active(_.base === d.line(io.store.bits.addr)).orR
   io.store.ready := run && outFree && !storeBusy
-  val arb = Module(new RRArbiter(new CacheOwner(d), d.mshrs))
+  val arb = Module(new RRArbiter(new RefillChoice(d), d.mshrs))
   for ((port, i) <- arb.io.in.zipWithIndex) {
     val miss = misses(i)
     port.valid := busy(i) && miss.sent < d.lineWords.U
-    port.bits.write := false.B
     port.bits.slot := i.U
     port.bits.word := miss.nextWord
@@ -123,6 +119,4 @@
     val miss = at(misses, refill.bits.slot)
     pending := io.store.fire || refill.fire
-    owner := refill.bits
-    owner.write := io.store.fire
     request.write := io.store.fire
     request.data := io.store.bits.data
@@ -131,16 +125,25 @@
   }

-  // 2. 响应与原请求按序匹配。写响应交给写队列，读响应广播给同字的所有等待者。
+  // 2. 同一行最多有一个 MSHR。包含正在排空的行，写仍按序确认。
   val response = io.mem.rsp
-  val front = owners.io.deq
-  response.ready := run && front.valid
-  front.ready := response.fire
-  val returning = response.fire && !front.bits.write
-  val slot = front.bits.slot
+  response.ready := run && outstanding =/= 0.U
+  when(send.fire =/= response.fire) {
+    outstanding := Mux(send.fire, outstanding + 1.U, outstanding - 1.U)
+  }
+  assert(outstanding <= credits.U)
+  val returning = response.fire && !response.bits.write
+  val fillAddr = response.bits.addr
+  val returnMatches = active(_.base === d.line(fillAddr))
+  val slot = if (d.mshrs == 1) 0.U else OHToUInt(returnMatches)
   val row = at(misses, slot)
-  val offset = front.bits.word
+  val offset = d.word(fillAddr)
+  when(returning) {
+    assert(PopCount(returnMatches) === 1.U && fillAddr(1, 0) === 0.U)
+  }
+  when(response.fire && response.bits.write) {
+    assert(response.bits.addr === io.oldest.addr)
+  }
   val wordMask = UIntToOH(offset, d.lineWords)
   val arrived = row.received | wordMask
-  val fillAddr = row.address(offset)
   val fillOK = returning && !response.bits.error
   val publishLine = fillOK && arrived.andR && !row.failed.orR
@@ -149,5 +152,5 @@
   io.fill.bits.data := response.bits.data
   io.fill.bits.error := response.bits.error
-  io.ack.valid := response.fire && front.bits.write
+  io.ack.valid := response.fire && response.bits.write
   io.ack.bits := response.bits.error

@@ -184,9 +187,9 @@
   // 5. 只阻塞读写同一路同一 bank 的请求。出错或撤销的同字回包不能作为新读的旁路。
   val update = io.ack.valid && !io.ack.bits
-  val storeHits = hits(io.oldest.addr)
+  val storeHits = hits(response.bits.addr)
   def conflictsWith(writeAddr: UInt, ways: UInt): Bool =
     d.bank(writeAddr) === d.bank(addr) && (readWays & ways).orR
   val fillConflict = returning && conflictsWith(fillAddr, UIntToOH(row.way, d.ways))
-  val storeConflict = update && conflictsWith(io.oldest.addr, storeHits)
+  val storeConflict = update && conflictsWith(response.bits.addr, storeHits)
   val conflict = (incoming && !bypass) || fillConflict || storeConflict
   io.read.ready := run && !io.flush && !conflict && (io.hit || canMiss)
@@ -201,5 +204,5 @@
     for (b <- 0 until d.banks) {
       val writeFill = fillOK && row.way === w.U && d.bank(fillAddr) === b.U
-      val writeStore = update && storeHits(w) && d.bank(io.oldest.addr) === b.U
+      val writeStore = update && storeHits(w) && d.bank(response.bits.addr) === b.U
       val read = io.read.fire && readWays(w) && d.bank(addr) === b.U
       val ram = Module(new Sram(d.depth / d.banks)).io
@@ -207,5 +210,5 @@
       ram.en := read || writeFill || writeStore
       ram.we := writeFill || writeStore
-      ram.addr := d.bankRow(Mux(writeFill, fillAddr, Mux(writeStore, io.oldest.addr, addr)))
+      ram.addr := d.bankRow(Mux(writeFill, fillAddr, Mux(writeStore, response.bits.addr, addr)))
       ram.wmask := Mux(writeFill, 15.U, io.oldest.mask)
       ram.wdata := Mux(writeFill, response.bits.data, io.oldest.data)
@@ -245,4 +248,4 @@
   }
   when(io.read.fire) { assert(PopCount(matches) +& PopCount(sameLine) <= 1.U) }
-  io.idle := run && !busy.asUInt.orR && !pending && !front.valid
+  io.idle := run && !busy.asUInt.orR && !pending && outstanding === 0.U
 }
```

</details>

[返回多发射优化实验索引](README.md)
