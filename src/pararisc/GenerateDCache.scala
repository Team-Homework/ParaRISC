package pararisc

import chisel3._
import chisel3.util.{Decoupled, Valid}
import circt.stage.ChiselStage
import java.nio.file.{Files, Paths}
import pararisc.fetch.MultiFetchPacket
import scala.language.reflectiveCalls

/** 单发射联测顶层。测试驱动代替尚未集成的分派和 IQ，分别指定分配与发射时刻。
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
  val memory = Module(new MemorySubsystem(p, d, maxOutstanding = maxOutstanding))
  val op = io.issue.bits
  decoder.io.inst(0) := op.inst
  val decoded = decoder.io.d(0)
  execute.io.in(0).d := decoded
  execute.io.in(0).tag := op.tag
  execute.io.in(0).pc := op.pc
  execute.io.in(0).a := op.a
  execute.io.in(0).b := op.b
  val result = execute.io.out(0)
  val req = memory.io.req
  req.valid := io.issue.valid
  io.issue.ready := req.ready
  req.bits.addr := result.addr
  req.bits.actualNext := result.actualNext
  req.bits.tag := result.tag
  req.bits.data := op.b
  req.bits.fn := decoded.fn
  req.bits.write := decoded.store
  when(req.fire) { assert(decoded.load || decoded.store) }

  rob.io.allocate(0) <> io.allocate
  io.allocationTag := rob.io.allocationTag(0)
  rob.io.lookup := 0.U.asTypeOf(rob.io.lookup)
  io.retire <> rob.io.retire(0)
  memory.io.storeAuthorize <> rob.io.storeAuthorize
  rob.io.storeComplete <> memory.io.storeComplete
  io.authorize := rob.io.storeAuthorize.fire
  io.storeComplete := memory.io.storeComplete
  io.fault := memory.io.fault
  io.redirect := rob.io.redirect
  memory.io.redirect <> rob.io.redirect

  // 只有一个完成口，分支占用该口时 Load 必须保持结果，除非被 redirect 撤销。
  val load = memory.io.loadComplete
  load.ready := io.allowLoad && !io.branch.valid
  io.load.valid := load.valid
  io.load.bits := load.bits
  rob.io.complete(0).valid := io.branch.valid || load.fire
  rob.io.complete(0).bits := Mux(io.branch.valid, io.branch.bits, load.bits)
  io.writeback := rob.io.writebacks(0)

  memory.io.stop := io.stop
  memory.io.train := 0.U.asTypeOf(memory.io.train)
  memory.io.popCount := io.pop.asUInt
  io.fetch := memory.io.fetch(0)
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
    val keys = Set("--out", "--module", "--dcache-bytes", "--dcache-ways", "--line-bytes", "--max-outstanding")
    require(options.keySet.subsetOf(keys), s"Unknown options: ${options.keySet -- keys}")
    def n(key: String, default: Int): Int = options.get(key).fold(default)(_.toInt)
    val defaults = DCacheConfig()
    val d = DCacheConfig(n("--dcache-bytes", defaults.bytes), n("--dcache-ways", defaults.ways),
      n("--line-bytes", defaults.lineBytes))
    val depth = n("--max-outstanding", Bus.DefaultOutstanding)
    val module = options.getOrElse("--module", "dcache")
    require(module != "dcache" || !options.contains("--max-outstanding"),
      "--max-outstanding requires memory or harness, which instantiate Bus")
    val dir = Paths.get(options.getOrElse("--out", s"build/$module/rtl")).toAbsolutePath.normalize()
    Files.createDirectories(dir)
    def design: RawModule = module match {
      case "dcache" => new DCache(d)
      case "memory" => new MemorySubsystem(
        BackendConfig(dispatchWidth = 1, commitWidth = 1, issueWidth = 1), d, maxOutstanding = depth)
      case "harness" => new DCacheHarness(d, depth)
      case _ => throw new IllegalArgumentException(s"Unknown module: $module")
    }
    ChiselStage.emitSystemVerilogFile(design, Array("--target-dir", dir.toString), Array(
      "--disable-all-randomization", "--strip-debug-info",
      "--lowering-options=disallowLocalVariables,disallowPackedArrays"
    ))
    val fields = d.productElementNames.zip(d.productIterator).toList ++
      (if (module == "dcache") Nil else List("maxOutstanding" -> depth))
    Files.writeString(dir.resolve("elaboration.json"),
      fields.map { case (key, value) => s"""  "$key": $value""" }.mkString("{\n", ",\n", "\n}\n"))
  }
}
