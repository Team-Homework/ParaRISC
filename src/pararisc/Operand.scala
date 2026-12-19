package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

// 一个操作数，是否ready，否则在等哪个rob_tag
class Operand(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val ready = Bool()
  val data = UInt(32.W)
}

object Operand {
  // 查旁路里有没有tag，如果有返回对应操作数
  def bypass(tag: RobTag, ports: Vec[Valid[Completion]]): Valid[UInt] = {
    val result = Wire(Valid(UInt(32.W)))
    result.valid := false.B
    result.bits := 0.U
    for (w <- ports.reverse) {
      when(w.valid && w.bits.tag.matches(tag)) {
        result.valid := true.B
        result.bits := w.bits.data
      }
    }
    result
  }
}

// 接受RAT依赖，ARF里的值，ROB里的值，旁路，输出此操作数有没有准备好，分派前检查一下
class SourceOperand(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val used = Input(p.sources(Bool())) // 是否写寄存器
    val sources = Input(p.sources(new RATSource(p))) // RAT查到的依赖
    val architectural = Input(p.architecturalValues) // ARF里存的信息
    val results = Input(p.sources(Valid(UInt(32.W)))) // ROB里查到的信息
    val writebacks = Input(p.writebacks)
    val operands = Output(p.sources(new Operand(p)))
  })

  for (lane <- 0 until p.dispatchWidth; s <- 0 until 2) {
    val used = io.used(lane)(s)
    val source = io.sources(lane)(s)
    val stored = io.results(lane)(s)
    val forwarded = Operand.bypass(source.tag, io.writebacks) // 查旁路是否命中
    val out = io.operands(lane)(s)
    val waiting = used && source.mapped
    // 组内有旁路，此时不能就绪，但是组内旁路发生也不会误命中
    out.tag := source.tag
    out.ready := !waiting || (!source.intraGroup && (stored.valid || forwarded.valid))
    val data = Mux(waiting, Mux(forwarded.valid, forwarded.bits, stored.bits), io.architectural(lane)(s))
    out.data := Mux(used && out.ready, data, 0.U)
  }
}

// 存 occupied, operand(value, rob_tag, ready)，在IQ里一直监听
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
  val forwarded = Operand.bypass(current.tag, io.writebacks) // 查旁路
  io.ready := occupied && !io.clear && !reset.asBool && (current.ready || forwarded.valid) // 旁路命中当周期就输出
  io.data := Mux(io.ready, Mux(current.ready, current.data, forwarded.bits), 0.U)

  when(io.clear) {
    occupied := false.B
  }.elsewhen(io.prepareValid) { // 装填
    current := io.prepare
    occupied := true.B
  }.elsewhen(occupied && !current.ready && forwarded.valid) { // 更新操作数值
    current.data := forwarded.bits
    current.ready := true.B
  }
}
