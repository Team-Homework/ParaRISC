package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.{MultiFetchConfig, MultiFrontend}
import scala.language.reflectiveCalls

/** 前端按实际分派数出队；数据侧使用独立的 Load 和已授权 Store 接口。
  * 两端共享一条 AXI 总线。重定向只清理推测工作，已接受的总线请求继续排空。
  */
class MemorySubsystem(
    p: BackendConfig,
    d: DCacheConfig = DCacheConfig(),
    f: MultiFetchConfig = MultiFetchConfig(),
    maxOutstanding: Int = Bus.DefaultOutstanding,
    posted: Boolean = true
) extends Module {
  val io = IO(new Bundle {
    val fetch = Flipped(new CoreFetchIO(p))
    val cpu = Flipped(new CoreMemIO(p))
    val stop = Input(Bool())
    val fault = Valid(new MemoryFault(p))
    val axi = new AxiLite
    val idle = Output(Bool())
    val dataIdle = Output(Bool())
    val miss = Output(Bool())
    val merge = Output(Bool())
    val fetchMiss = Output(Bool())
  })
  val frontend = Module(new MultiFrontend(f))
  val lsu = Module(new LoadStoreUnit(p, d, maxOutstanding, posted))
  val bus = Module(new Bus(maxOutstanding))
  bus.io.instruction <> frontend.io.mem
  bus.io.data <> lsu.io.mem
  io.axi <> bus.io.axi
  lsu.io.cpu <> io.cpu
  for ((packet, lane) <- io.fetch.packets.zipWithIndex) {
    if (lane < f.fetchWidth) packet := frontend.io.out(lane)
    else packet := 0.U.asTypeOf(packet)
  }
  frontend.io.popCount := io.fetch.popCount
  frontend.io.train <> io.fetch.train
  frontend.io.redirect <> io.fetch.redirect
  frontend.io.stop := io.stop || lsu.io.stop
  lsu.io.drained := frontend.io.idle && bus.io.idle
  io.dataIdle := lsu.io.idle
  io.miss := lsu.io.miss
  io.merge := lsu.io.merge
  io.fetchMiss := frontend.io.miss
  io.idle := lsu.io.drained && lsu.io.idle && !frontend.io.miss &&
    !io.cpu.loadReq.valid && !io.cpu.storeReq.valid
  io.fault := lsu.io.fault
  assert(io.fetch.popCount <= f.fetchWidth.U)
}
