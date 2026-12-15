package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 只保存 ROB 已经授权的写，分支冲刷不清空。head 到 send 等待 B，send 到 tail 尚未送出。
  * 只有收到 B 才释放槽位，期间后续 Load 可按地址查找最新的写入字节。
  */
class StoreBuffer(p: BackendConfig, d: DCacheConfig, posted: Boolean) extends Module {
  val io = IO(new Bundle {
    val push = Flipped(Decoupled(new CoreStoreReq(p)))
    val issue = Decoupled(new WriteWord)
    val oldest = Output(new WriteWord)
    val ack = Flipped(Valid(Bool()))
    val complete = Valid(new RobTag(p))
    val fault = Valid(new RobTag(p))
    val lookup = Input(UInt(32.W))
    val bytes = Output(new StoreBytes)
    val sameLine = Output(Bool())
    val empty = Output(Bool())
  })
  val n = d.storeSlots
  val width = log2Ceil(n)
  val head = RegInit(0.U(width.W))
  val send = RegInit(0.U(width.W))
  val tail = RegInit(0.U(width.W))
  val live = RegInit(VecInit(Seq.fill(n)(false.B)))
  val unsent = RegInit(VecInit(Seq.fill(n)(false.B)))
  val rows = Reg(Vec(n, new WriteWord))
  val tags = Reg(Vec(n, new RobTag(p)))
  io.empty := !live.asUInt.orR
  io.push.ready := !reset.asBool && !live(tail)
  io.issue.valid := !reset.asBool && unsent(send)
  io.issue.bits := rows(send)
  io.oldest := rows(head)
  when(io.push.fire) {
    rows(tail) := io.push.bits
    tags(tail) := io.push.bits.tag
    live(tail) := true.B
    unsent(tail) := true.B
    tail := tail + 1.U
  }
  when(io.issue.fire) {
    unsent(send) := false.B
    send := send + 1.U
  }
  when(io.ack.valid) {
    assert(live(head) && !unsent(head))
    live(head) := false.B
    head := head + 1.U
  }

  // 缓冲 RAM 写可在入队时退休，下一拍回送接收通知。严格写和 MMIO 必须等 B。
  def early(addr: UInt): Bool = posted.B && addr(31, 28) === 0.U
  val accepted = RegNext(io.push.fire && early(io.push.bits.addr), false.B)
  val saved = RegEnable(io.push.bits.tag, io.push.fire)
  val confirmed = io.ack.valid && !io.ack.bits && !early(rows(head).addr)
  io.complete.valid := !reset.asBool && (accepted || confirmed)
  io.complete.bits := Mux(accepted, saved, tags(head))
  io.fault.valid := io.ack.valid && io.ack.bits
  io.fault.bits := tags(head)
  assert(!(accepted && confirmed))

  val bypass = Module(new StoreForward(n))
  bypass.io.head := head
  bypass.io.rows := rows
  bypass.io.addr := io.lookup
  bypass.io.live := live.asUInt
  io.bytes := bypass.io.bytes
  io.sameLine := rows.zip(live).map { case (s, v) => v && d.line(s.addr) === d.line(io.lookup) }.reduce(_ || _)
}
