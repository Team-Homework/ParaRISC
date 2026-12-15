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
  // 三个指针独立前进，入队、发出和确认可以同拍发生。槽数为 2 的幂，自然截断即回绕。
  val width = log2Ceil(d.storeSlots)
  val head = RegInit(0.U(width.W))
  val send = RegInit(0.U(width.W))
  val tail = RegInit(0.U(width.W))
  val live = RegInit(VecInit(Seq.fill(d.storeSlots)(false.B)))
  val unsent = RegInit(VecInit(Seq.fill(d.storeSlots)(false.B)))
  val entries = Reg(Vec(d.storeSlots, new CoreStoreReq(p)))
  val oldest = entries(head)
  io.empty := !live.asUInt.orR

  // 入队时保留完整请求。对缓存只发送写数据、地址和掩码，tag 留给完成与报错。
  io.push.ready := !reset.asBool && !live(tail)
  when(io.push.fire) {
    entries(tail) := io.push.bits
    live(tail) := true.B
    unsent(tail) := true.B
    tail := tail + 1.U
  }

  io.issue.valid := !reset.asBool && unsent(send)
  io.issue.bits := entries(send)
  when(io.issue.fire) {
    unsent(send) := false.B
    send := send + 1.U
  }

  // 写已发出仍需给较年轻的 Load 前递，直到最老一笔写的 B 响应到达才清 live。
  io.oldest := oldest
  when(io.ack.valid) {
    assert(live(head) && !unsent(head))
    live(head) := false.B
    head := head + 1.U
  }

  // 缓冲 RAM 写可在入队时退休，下一拍回送接收通知。严格写和 MMIO 必须等 B。
  def canPost(addr: UInt): Bool = posted.B && addr(31, 28) === 0.U
  val postedAck = RegNext(io.push.fire && canPost(io.push.bits.addr), false.B)
  val postedTag = RegEnable(io.push.bits.tag, io.push.fire)
  val strictAck = io.ack.valid && !io.ack.bits && !canPost(oldest.addr)
  io.complete.valid := !reset.asBool && (postedAck || strictAck)
  io.complete.bits := Mux(postedAck, postedTag, oldest.tag)
  io.fault.valid := io.ack.valid && io.ack.bits
  io.fault.bits := oldest.tag
  assert(!(postedAck && strictAck))

  // 前递比较字地址，阻止同一行启动新缺失时则比较行地址。
  val bypass = Module(new StoreForward(d.storeSlots))
  bypass.io.head := head
  for ((row, entry) <- bypass.io.rows.zip(entries)) row := entry
  bypass.io.addr := io.lookup
  bypass.io.live := live.asUInt
  io.bytes := bypass.io.bytes
  io.sameLine := entries.zip(live).map { case (entry, valid) =>
    valid && d.line(entry.addr) === d.line(io.lookup)
  }.reduce(_ || _)
}
