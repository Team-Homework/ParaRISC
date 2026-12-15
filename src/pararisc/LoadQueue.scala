package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 命中走一拍旁路，缺失用独立槽位记录字地址、原始 ROB tag 和前递快照。
  * 同一个回填字可以同时唤醒多条 Load。已就绪的结果可乱序送回唯一的 LSU 完成口。
  */
class LoadQueue(p: BackendConfig, d: DCacheConfig) extends Module {
  val io = IO(new Bundle {
    val push = Flipped(Decoupled(new CoreLoadReq(p)))
    val hit = Input(Bool())
    val word = Input(UInt(32.W))
    val fill = Flipped(Valid(new FillWord))
    val flush = Input(Bool())
    val result = Decoupled(new CoreLoadRsp(p))
    val fault = Valid(new RobTag(p))
    val empty = Output(Bool())
  })
  val n = d.loadSlots
  val valid = RegInit(VecInit(Seq.fill(n)(false.B)))
  val ready = Reg(Vec(n, Bool()))
  val failed = Reg(Vec(n, Bool()))
  val tags = Reg(Vec(n, new RobTag(p)))
  val addresses = Reg(Vec(n, UInt(30.W)))
  val forwarded = Reg(Vec(n, new StoreBytes))
  val words = Reg(Vec(n, UInt(32.W)))
  val clear = reset.asBool || io.flush
  val free = PriorityEncoderOH(~valid.asUInt)
  val done = PriorityEncoderOH(ready.asUInt & valid.asUInt)

  // 若完成口本拍不能接收，先保存选中的结果，后续到达的命中不能改变它。
  val held = RegInit(false.B)
  val saved = Reg(new CoreLoadRsp(p))
  val fast = RegNext(io.push.fire && io.hit, false.B)
  val fastReq = RegEnable(io.push.bits, io.push.fire && io.hit)
  val completing = !clear && !held
  val pick = completing && !fast && done.orR
  val fail = pick && Mux1H(done, failed)
  val bypass = Mux(fast, fastReq.forwarded, Mux1H(done, forwarded))
  val selected = Wire(new CoreLoadRsp(p))
  selected.tag := Mux(fast, fastReq.tag, Mux1H(done, tags))
  selected.word := bypass.overlay(Mux(fast, io.word, Mux1H(done, words)))
  io.fault.valid := fail
  io.fault.bits := selected.tag
  io.result.valid := !clear && (held || fast || (pick && !fail))
  io.result.bits := Mux(held, saved, selected)
  when(clear || io.result.ready) {
    held := false.B
  }.elsewhen(io.result.valid && !held) {
    saved := selected
    held := true.B
  }
  io.push.ready := !clear && Mux(io.hit, !io.result.valid || io.result.ready, free.orR)
  io.empty := !valid.asUInt.orR && !held && !fast
  for (i <- 0 until n) {
    when(clear || (pick && done(i))) {
      valid(i) := false.B
    }.elsewhen(io.push.fire && !io.hit && free(i)) {
      valid(i) := true.B
      ready(i) := false.B
      addresses(i) := io.push.bits.addr(31, 2)
      tags(i) := io.push.bits.tag
      forwarded(i) := io.push.bits.forwarded
    }.elsewhen(io.fill.valid && valid(i) && !ready(i) && addresses(i) === io.fill.bits.addr(31, 2)) {
      words(i) := io.fill.bits.data
      failed(i) := io.fill.bits.error
      ready(i) := true.B
    }
  }
}
