package pararisc.fetch

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 多入多出的环形队列。入队和出队都只能选择从 lane 0 开始的连续前缀。
  * 例如队首为 A、B，后端只接收 A，则下一拍 lane 0 必须是 B。
  */
class FetchQueue(p: MultiFetchConfig) extends Module {
  val io = IO(new Bundle {
    val flush = Input(Bool())
    val in = Input(Vec(p.fetchWidth, new MultiFetchPacket))
    val pushCount = Input(UInt(p.countBits.W))
    val space = Output(UInt(log2Ceil(p.queueEntries + 1).W))
    val out = Output(Vec(p.fetchWidth, Valid(new MultiFetchPacket)))
    val popCount = Input(UInt(p.countBits.W))
  })

  private val indexBits = log2Ceil(p.queueEntries)
  val entries = Reg(Vec(p.queueEntries, new MultiFetchPacket))
  val head = RegInit(0.U(indexBits.W))
  val tail = RegInit(0.U(indexBits.W))
  val count = RegInit(0.U(log2Ceil(p.queueEntries + 1).W))
  val clear = io.flush || reset.asBool

  // 同拍可以复用已出队的位置。后端只读寄存器里的旧值，不依赖本拍入队内容。
  io.space := Mux(clear, 0.U, p.queueEntries.U - count + io.popCount)
  for (lane <- 0 until p.fetchWidth) {
    val read = (head + lane.U)(indexBits - 1, 0)
    val write = (tail + lane.U)(indexBits - 1, 0)
    io.out(lane).valid := !clear && count > lane.U
    io.out(lane).bits := entries(read)
    when(!clear && io.pushCount > lane.U) {
      entries(write) := io.in(lane)
    }
  }

  when(clear) {
    head := 0.U
    tail := 0.U
    count := 0.U
  }.otherwise {
    assert(io.popCount <= p.fetchWidth.U && io.popCount <= count, "Invalid fetch pop count")
    assert(io.pushCount <= p.fetchWidth.U && io.pushCount <= io.space, "Invalid fetch push count")
    head := head + io.popCount
    tail := tail + io.pushCount
    count := count - io.popCount + io.pushCount
  }
}
