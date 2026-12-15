package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 一个等待回填的 Load。请求握手时保存目的和前递字节，回填只更新后面三个字段。 */
private[pararisc] class LoadMiss(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val wordAddress = UInt(30.W)
  val forwarded = new StoreBytes
  val data = UInt(32.W)
  val error = Bool()
  val ready = Bool()
}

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
  val clear = reset.asBool || io.flush
  val valid = RegInit(VecInit(Seq.fill(d.loadSlots)(false.B)))
  val misses = Reg(Vec(d.loadSlots, new LoadMiss(p)))
  val free = PriorityEncoderOH(~valid.asUInt)
  val done = PriorityEncoderOH(VecInit(misses.map(_.ready)).asUInt & valid.asUInt)

  // 命中只占用下一拍的完成口。若本拍结果会被反压，不能再接收命中，仍可分配缺失槽。
  val resultFree = !io.result.valid || io.result.ready
  io.push.ready := !clear && Mux(io.hit, resultFree, free.orR)
  val acceptHit = io.push.fire && io.hit
  val acceptMiss = io.push.fire && !io.hit
  val hitValid = RegNext(acceptHit, false.B)
  val hitReq = RegEnable(io.push.bits, acceptHit)

  // 完成优先级为已锁存结果、上拍命中、已回填的缺失。取出缺失后即可释放原槽。
  val held = Reg(Valid(new CoreLoadRsp(p)))
  val takeMiss = !clear && !held.valid && !hitValid && done.orR
  val miss = Mux1H(done, misses)
  val missReady = done.orR && !miss.error
  val bypass = Mux(hitValid, hitReq.forwarded, miss.forwarded)
  val selected = Wire(new CoreLoadRsp(p))
  selected.tag := Mux(hitValid, hitReq.tag, miss.tag)
  selected.word := bypass.overlay(Mux(hitValid, io.word, miss.data))

  // 出错的回填只报错，不向 ROB 写回。成功结果遇反压时，连同原始 tag 一起锁存。
  io.fault.valid := takeMiss && miss.error
  io.fault.bits := selected.tag
  io.result.valid := !clear && (held.valid || hitValid || missReady)
  io.result.bits := Mux(held.valid, held.bits, selected)
  when(clear || io.result.ready) {
    held.valid := false.B
  }.elsewhen(io.result.valid && !held.valid) {
    held.bits := selected
    held.valid := true.B
  }
  io.empty := !valid.asUInt.orR && !held.valid && !hitValid

  // 回填按对齐字地址广播。等待同一个字的 Load 各自保留握手时的前递快照。
  for ((entry, i) <- misses.zipWithIndex) {
    val matchesFill = io.fill.valid && entry.wordAddress === io.fill.bits.addr(31, 2)
    when(clear || (takeMiss && done(i))) {
      valid(i) := false.B
    }.elsewhen(acceptMiss && free(i)) {
      valid(i) := true.B
      entry.ready := false.B
      entry.wordAddress := io.push.bits.addr(31, 2)
      entry.tag := io.push.bits.tag
      entry.forwarded := io.push.bits.forwarded
    }.elsewhen(valid(i) && !entry.ready && matchesFill) {
      entry.data := io.fill.bits.data
      entry.error := io.fill.bits.error
      entry.ready := true.B
    }
  }
}
