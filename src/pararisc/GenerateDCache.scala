package pararisc

import chisel3._
import chisel3.util.{Cat, Decoupled, Valid}
import circt.stage.ChiselStage
import java.nio.file.{Files, Paths}
import pararisc.fetch.{MultiFetchConfig, MultiFetchPacket}
import scala.language.reflectiveCalls

/** 串行访存协议测试。驱动直接指定分配与发射时刻，整机多发射通路另由 StudentTop 验证。
  * 地址、Load 结果、Store 授权和分支重定向都由真实模块产生。
  */
class DCacheHarness(d: DCacheConfig, maxOutstanding: Int) extends Module {
  private val p = BackendConfig(dispatchWidth = 1, commitWidth = 1, issueWidth = 1,
    robEntries = 8, generationBits = 2)
  val io = IO(new Bundle {
    val allocate = Flipped(Decoupled(new RobAllocation))
    val allocationTag = Output(new RobTag(p))
    val issue = Flipped(Decoupled(new Bundle {
      val tag = new RobTag(p)
      val inst = UInt(32.W)
      val pc = UInt(32.W)
      val a = UInt(32.W)
      val b = UInt(32.W)
    }))
    val branch = Flipped(Valid(new RobCompletion(p)))
    val allowLoad = Input(Bool())
    val load = Valid(new RobCompletion(p))
    val writeback = Valid(new Completion(p))
    val authorize = Output(Bool())
    val storeComplete = Valid(new RobTag(p))
    val fault = Valid(new MemoryFault(p))
    val retire = Decoupled(new RobRetirement(p))
    val redirect = Valid(UInt(32.W))
    val stop = Input(Bool())
    val fetch = Valid(new MultiFetchPacket)
    val pop = Input(Bool())
    val axi = new AxiLite
    val idle = Output(Bool())
    val dataIdle = Output(Bool())
    val miss = Output(Bool())
  })

  val decoder = Module(new Decoder(p))
  val execute = Module(new Execute(p))
  val rob = Module(new ReorderBuffer(p))
  val memory = Module(new MemorySubsystem(p, d, MultiFetchConfig(fetchWidth = 1), maxOutstanding, posted = false))
  val op = io.issue.bits
  decoder.io.inst(0) := op.inst
  val decoded = decoder.io.d(0)
  execute.io.in(0).d := decoded
  execute.io.in(0).tag := op.tag
  execute.io.in(0).pc := op.pc
  execute.io.in(0).a := op.a
  execute.io.in(0).b := op.b
  val result = execute.io.out(0)
  // 联测直接驱动访存口，用 ROB 的实际授权模拟 Core 中的推测 Store Buffer。
  val cpu = memory.io.cpu
  val allowed = rob.io.storeAuthorizeValid && rob.io.storeAuthorize.matches(op.tag)
  val loadReq = cpu.loadReq
  val storeReq = cpu.storeReq
  loadReq.valid := io.issue.valid && decoded.load
  loadReq.bits.tag := result.tag
  loadReq.bits.addr := result.addr
  loadReq.bits.fn := decoded.fn
  loadReq.bits.forwarded := 0.U.asTypeOf(loadReq.bits.forwarded)
  storeReq.valid := io.issue.valid && decoded.store && allowed
  storeReq.bits.tag := result.tag
  storeReq.bits.addr := result.addr
  storeReq.bits.data := (op.b << Cat(result.addr(1,0), 0.U(3.W)))(31,0)
  storeReq.bits.mask := (Mux(decoded.fn === 0.U, 1.U(4.W),
    Mux(decoded.fn === 1.U, 3.U(4.W), 15.U(4.W))) << result.addr(1,0))(3,0)
  rob.io.storeAuthorizeReady := storeReq.fire
  io.issue.ready := Mux(decoded.store, allowed && storeReq.ready, loadReq.ready)
  val meta = Reg(Vec(p.robEntries, new Bundle {
    val offset = UInt(2.W)
    val fn = UInt(3.W)
    val next = UInt(32.W)
  }))
  when(loadReq.fire) {
    val info = meta(op.tag.index)
    info.offset := result.addr(1,0)
    info.fn := decoded.fn
    info.next := result.actualNext
  }

  rob.io.allocateValid(0) := io.allocate.valid
  rob.io.allocate(0) := io.allocate.bits
  io.allocate.ready := rob.io.allocateReady(0)
  io.allocationTag := rob.io.allocationTag(0)
  rob.io.lookup := 0.U.asTypeOf(rob.io.lookup)
  io.retire.valid := rob.io.retireValid(0)
  io.retire.bits := rob.io.retire(0)
  rob.io.retireReady(0) := io.retire.ready
  rob.io.storeCompleteValid := cpu.storeRsp.valid
  rob.io.storeComplete := cpu.storeRsp.bits
  io.authorize := rob.io.storeAuthorizeValid && rob.io.storeAuthorizeReady
  io.storeComplete := cpu.storeRsp
  io.fault := RegNext(memory.io.fault, 0.U.asTypeOf(memory.io.fault))
  io.redirect.valid := rob.io.redirectValid
  io.redirect.bits := rob.io.redirectTarget
  memory.io.fetch.redirect.valid := rob.io.redirectValid
  memory.io.fetch.redirect.bits := rob.io.redirectTarget
  cpu.flush := rob.io.redirectValid

  val load = cpu.loadRsp
  val info = meta(load.bits.tag.index)
  val format = Module(new LocalLoadValue)
  format.io.word := load.bits.word
  format.io.offset := info.offset
  format.io.fn := info.fn
  load.ready := io.allowLoad && !io.branch.valid
  io.load.valid := load.valid
  io.load.bits.tag := load.bits.tag
  io.load.bits.data := format.io.value
  io.load.bits.actualNext := info.next
  io.load.bits.taken := false.B
  rob.io.complete(0).valid := io.branch.valid || load.fire
  rob.io.complete(0).bits := Mux(io.branch.valid, io.branch.bits, io.load.bits)
  io.writeback := rob.io.writebacks(0)
  memory.io.stop := io.stop
  memory.io.fetch.train := 0.U.asTypeOf(memory.io.fetch.train)
  memory.io.fetch.popCount := io.pop.asUInt
  io.fetch := memory.io.fetch.packets(0)
  io.axi <> memory.io.axi
  io.idle := memory.io.idle
  io.dataIdle := memory.io.dataIdle
  io.miss := memory.io.miss
}

/** 独立生成，避免覆盖课程的 student_top 和文件清单。 */
object GenerateDCache {
  def main(args: Array[String]): Unit = {
    require(args.length % 2 == 0, "Expected --name value pairs")
    val options = args.grouped(2).map(pair => pair(0) -> pair(1)).toMap
    require(options.size * 2 == args.length, "Duplicate option")
    val module = options.getOrElse("--module", "dcache")
    val system = module == "memory" || module == "lsu"
    val keys = Set("--out", "--module", "--dcache-bytes", "--dcache-ways", "--line-bytes",
      "--max-outstanding", "--mshrs", "--load-slots", "--store-slots") ++
      (if (system) Set("--rob", "--generation-bits") else Set.empty[String]) ++
      (if (module == "memory") Set("--fetch-width", "--dispatch-width") else Set.empty[String])
    require(options.keySet.subsetOf(keys), s"Unknown options: ${options.keySet -- keys}")
    def n(key: String, default: Int): Int = options.get(key).fold(default)(_.toInt)
    val defaults = if (system) StudentTop.dataCache else DCacheConfig()
    val backend = StudentTop.backend
    val rob = n("--rob", backend.robEntries)
    val p = backend.copy(robEntries = rob,
      dispatchWidth = n("--dispatch-width", backend.dispatchWidth),
      generationBits = n("--generation-bits", backend.generationBits))
    val f = StudentTop.frontend.copy(fetchWidth = n("--fetch-width", p.dispatchWidth))
    val d = DCacheConfig(n("--dcache-bytes", defaults.bytes), n("--dcache-ways", defaults.ways),
      n("--line-bytes", defaults.lineBytes), n("--mshrs", defaults.mshrs),
      n("--load-slots", defaults.loadSlots), n("--store-slots", defaults.storeSlots))
    val depth = n("--max-outstanding", Bus.DefaultOutstanding)
    require(module != "dcache" || !options.contains("--max-outstanding"),
      "--max-outstanding requires memory or harness, which instantiate Bus")
    val dir = Paths.get(options.getOrElse("--out", s"build/$module/rtl")).toAbsolutePath.normalize()
    Files.createDirectories(dir)
    def design: RawModule = module match {
      case "dcache" => new DCache(d)
      case "memory" => new MemorySubsystem(p, d, f, depth)
      case "lsu" => new LoadStoreUnit(p, d, depth)
      case "harness" => new DCacheHarness(d, depth)
      case _ => throw new IllegalArgumentException(s"Unknown module: $module")
    }
    ChiselStage.emitSystemVerilogFile(design, Array("--target-dir", dir.toString), Array(
      "--disable-all-randomization", "--strip-debug-info",
      "--lowering-options=disallowLocalVariables,disallowPackedArrays"
    ))
    val fields = d.productElementNames.zip(d.productIterator).toList ++
      (if (module == "dcache") Nil else List("maxOutstanding" -> depth)) ++
      (if (system) List("robEntries" -> p.robEntries, "generationBits" -> p.generationBits) else Nil) ++
      (if (module == "memory") List("fetchWidth" -> f.fetchWidth, "dispatchWidth" -> p.dispatchWidth) else Nil)
    Files.writeString(dir.resolve("elaboration.json"),
      fields.map { case (key, value) => s"""  "$key": $value""" }.mkString("{\n", ",\n", "\n}\n"))
  }
}
