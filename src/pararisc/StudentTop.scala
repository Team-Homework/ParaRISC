package pararisc

import chisel3._
import pararisc.fetch.MultiFetchConfig
import scala.language.reflectiveCalls

/** Flat ports required by the course simulator and synthesis framework. */
abstract class CourseTop extends RawModule {
  override def desiredName: String = "student_top"

  val clock = IO(Input(Clock()))
  val reset = IO(Input(Bool()))
  val araddr = IO(Output(UInt(32.W)))
  val arvalid = IO(Output(Bool()))
  val arready = IO(Input(Bool()))
  val rdata = IO(Input(UInt(32.W)))
  val rresp = IO(Input(UInt(2.W)))
  val rvalid = IO(Input(Bool()))
  val rready = IO(Output(Bool()))
  val awaddr = IO(Output(UInt(32.W)))
  val awvalid = IO(Output(Bool()))
  val awready = IO(Input(Bool()))
  val wdata = IO(Output(UInt(32.W)))
  val wstrb = IO(Output(UInt(4.W)))
  val wvalid = IO(Output(Bool()))
  val wready = IO(Input(Bool()))
  val bresp = IO(Input(UInt(2.W)))
  val bvalid = IO(Input(Bool()))
  val bready = IO(Output(Bool()))
}

/** 整机实测配置。独立模块仍可使用较小的测试参数。 */
object StudentTop {
  val backend = BackendConfig(iqEntries = 10, generationBits = 2)
  val dataCache = DCacheConfig(bytes = 4096, storeSlots = 16)
  val frontend = MultiFetchConfig(icacheWays = 2)
}

/** 整机只在此处展开课程要求的平坦 AXI 端口。 */
class StudentTop(p: BackendConfig = StudentTop.backend, d: DCacheConfig = StudentTop.dataCache,
                 f: MultiFetchConfig = StudentTop.frontend, credits: Int = Bus.DefaultOutstanding,
                 posted: Boolean = true) extends CourseTop {
  withClockAndReset(clock, reset) {
    val core = Module(new Core(p, d.storeSlots, posted))
    val memory = Module(new MemorySubsystem(p, d, f, credits, posted))
    core.io.fetch <> memory.io.fetch
    core.io.mem <> memory.io.cpu
    memory.io.stop := core.io.halted
    // 退休后的写错误不能作为成功的 MMIO 退出，保留故障直至复位。
    val failed = RegInit(false.B)
    when(memory.io.fault.valid && memory.io.fault.bits.write) { failed := true.B }
    assert(!failed, "Committed store failed")

    val axi = memory.io.axi
    araddr := axi.araddr
    arvalid := axi.arvalid
    axi.arready := arready
    axi.rdata := rdata
    axi.rresp := rresp
    axi.rvalid := rvalid
    rready := axi.rready
    awaddr := axi.awaddr
    awvalid := axi.awvalid
    axi.awready := awready
    wdata := axi.wdata
    wstrb := axi.wstrb
    wvalid := axi.wvalid
    axi.wready := wready
    axi.bresp := bresp
    axi.bvalid := bvalid
    bready := axi.bready
  }
}
