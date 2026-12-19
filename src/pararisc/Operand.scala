package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 已就绪时使用 data，否则等待完整 tag。 */
class Operand(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val ready = Bool()
  val data = UInt(32.W)
}

object Operand {
  /** 分派和 IQ 使用相同的旁路优先级。ROB 已按 tag 过滤无效广播。 */
  def bypass(tag: RobTag, ports: Vec[Valid[Completion]]): Valid[UInt] = {
    val hits = ports.map(w => w.valid && w.bits.tag.matches(tag))
    val result = Wire(Valid(UInt(32.W)))
    result.valid := hits.reduce(_ || _)
    result.bits := PriorityMux(hits, ports.map(_.bits.data))
    result
  }
}

/** 重命名后并行读取各 lane 的 rs1、rs2，先看同拍广播，再看沿前的 ROB 结果。 */
class SourceOperand(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val used = Input(p.sources(Bool()))
    val sources = Input(p.sources(new RATSource(p)))
    val architectural = Input(p.architecturalValues)
    val results = Input(p.sources(Valid(UInt(32.W))))
    val writebacks = Input(p.writebacks)
    val operands = Output(p.sources(new Operand(p)))
  })

  for (lane <- 0 until p.dispatchWidth; s <- 0 until 2) {
    val used = io.used(lane)(s)
    val source = io.sources(lane)(s)
    val stored = io.results(lane)(s)
    val forwarded = Operand.bypass(source.tag, io.writebacks)
    val out = io.operands(lane)(s)
    val waiting = used && source.mapped
    // 同组生产者刚得到一个槽位，此时任何旧值和同拍广播都不能令它就绪。
    out.tag := source.tag
    out.ready := !waiting || (!source.intraGroup && (stored.valid || forwarded.valid))
    val data = Mux(waiting, Mux(forwarded.valid, forwarded.bits, stored.bits), io.architectural(lane)(s))
    out.data := Mux(used && out.ready, data, 0.U)
  }
}

/** 每个 IQ 源的寄存器。装入沿前仍服务旧指令，沿后由新装入的操作数接管。 */
class OperandEntry(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val prepareValid = Input(Bool())
    val prepare = Input(new Operand(p))
    val writebacks = Input(p.writebacks)
    val clear = Input(Bool())
    val ready = Output(Bool())
    val data = Output(UInt(32.W))
  })

  val current = Reg(new Operand(p))
  val occupied = RegInit(false.B)
  val forwarded = Operand.bypass(current.tag, io.writebacks)
  io.ready := occupied && !io.clear && !reset.asBool && (current.ready || forwarded.valid)
  io.data := Mux(io.ready, Mux(current.ready, current.data, forwarded.bits), 0.U)

  when(io.clear) {
    occupied := false.B
  }.elsewhen(io.prepareValid) {
    current := io.prepare
    occupied := true.B
  }.elsewhen(occupied && !current.ready && forwarded.valid) {
    current.data := forwarded.bits
    current.ready := true.B
  }
}
