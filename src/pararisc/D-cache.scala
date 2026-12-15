package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.{MemPort, MemReq, Sram}
import scala.language.reflectiveCalls

/** 数据容量不含 tag。每路按字划分同步 1RW SRAM，缺失槽各锁住一个物理行。 */
case class DCacheConfig(bytes: Int = 2048, ways: Int = 2, lineBytes: Int = 64,
                        mshrs: Int = 4, loadSlots: Int = 8, storeSlots: Int = 8) {
  require(Set(1, 2, 4)(ways))
  require(bytes > 0 && isPow2(bytes) && lineBytes >= 8 && isPow2(lineBytes))
  require(mshrs >= 1 && loadSlots >= 1 && storeSlots >= 2 && isPow2(storeSlots))
  val sets = bytes / ways / lineBytes
  val lineWords = lineBytes / 4
  val depth = bytes / ways / 4
  require(sets >= 2 && depth <= (1 << 24) / 32)
  // 相邻字条带化。访问已经返回的字时，允许另一个 bank 同拍回填。
  val banks = lineWords min 4
  val bankBits = log2Ceil(banks)
  def bank(a: UInt): UInt = a(bankBits + 1, 2)
  val lineBits = log2Ceil(lineBytes)
  val wordBits = lineBits - 2
  val wayBits = log2Ceil(ways) max 1
  val tagLow = lineBits + log2Ceil(sets)
  val slotBits = log2Ceil(mshrs) max 1
  def line(a: UInt): UInt = a(31, lineBits)
  def set(a: UInt): UInt = a(tagLow - 1, lineBits)
  def word(a: UInt): UInt = a(lineBits - 1, 2)
}

class FillWord extends Bundle {
  val addr = UInt(32.W)
  val data = UInt(32.W)
  val error = Bool()
}

private[pararisc] class CacheOwner(d: DCacheConfig) extends Bundle {
  val write = Bool()
  val slot = UInt(d.slotBits.W)
  val word = UInt(d.wordBits.W)
}

private[pararisc] class CacheMiss(d: DCacheConfig) extends Bundle {
  val base = UInt((32 - d.lineBits).W)
  val way = UInt(d.wayBits.W)
  val first = UInt(d.wordBits.W)
  val sent = UInt((d.wordBits + 1).W)
  val received = UInt(d.lineWords.W)
  val failed = UInt(d.lineWords.W)
  val draining = Bool()
}

/** 参考 tier3 的 MSHR、关键字优先和 owner FIFO。使用课程 SRAM，
  * 命中读在握手的下一拍返回。缺失只在相应字到达时广播，LoadQueue 保存等待者。
  */
class DCache(d: DCacheConfig = DCacheConfig(), credits: Int = Bus.DefaultOutstanding) extends Module {
  val io = IO(new Bundle {
    val read = Flipped(Decoupled(UInt(32.W)))
    val hit = Output(Bool())
    val word = Output(UInt(32.W))
    val fill = Valid(new FillWord)
    val store = Flipped(Decoupled(new WriteWord))
    val oldest = Input(new WriteWord) // 已发出、等待 B 的最老写
    val ack = Valid(Bool()) // bits 为错误标志
    val postedLine = Input(Bool())
    val flush = Input(Bool())
    val mem = new MemPort
    val idle = Output(Bool())
    val miss = Output(Bool())
    val merge = Output(Bool())
  })
  val run = !reset.asBool
  val valid = RegInit(VecInit(Seq.fill(d.ways)(VecInit(Seq.fill(d.sets)(false.B)))))
  val tags = Reg(Vec(d.ways, Vec(d.sets, UInt((32 - d.tagLow).W))))
  val nextWay = RegInit(VecInit(Seq.fill(d.sets)(0.U(d.wayBits.W))))
  val busy = RegInit(VecInit(Seq.fill(d.mshrs)(false.B)))
  val misses = Reg(Vec(d.mshrs, new CacheMiss(d)))
  def active(test: CacheMiss => Bool): UInt =
    VecInit(misses.zip(busy).map { case (m, v) => v && test(m) }).asUInt
  def hits(a: UInt): UInt = VecInit((0 until d.ways).map(w =>
    valid(w)(d.set(a)) && tags(w)(d.set(a)) === a(31, d.tagLow))).asUInt
  def at[T <: Data](v: Vec[T], idx: UInt): T = if (v.length == 1) v(0) else v(idx)

  // 发送寄存器在 Bus 背压期间保持数据和 owner。仅在真正交给 Bus 时压入 FIFO。
  val owners = Module(new Queue(new CacheOwner(d), credits))
  val pending = RegInit(false.B)
  val request = Reg(new MemReq)
  val owner = Reg(new CacheOwner(d))
  val send = io.mem.req
  send.valid := run && pending && owners.io.enq.ready
  send.bits := request
  owners.io.enq.valid := send.fire
  owners.io.enq.bits := owner
  val outFree = !pending || send.fire
  val ret = io.mem.rsp
  val front = owners.io.deq
  ret.ready := run && front.valid
  front.ready := ret.fire
  val returning = ret.fire && !front.bits.write
  val slot = front.bits.slot
  val row = at(misses, slot)
  val offset = front.bits.word
  val arrived = row.received | UIntToOH(offset, d.lineWords)
  val fillAddr = Cat(row.base, offset, 0.U(2.W))
  io.fill.valid := returning && !row.draining
  io.fill.bits.addr := fillAddr
  io.fill.bits.data := ret.bits.data
  io.fill.bits.error := ret.bits.error
  io.ack.valid := ret.fire && front.bits.write
  io.ack.bits := ret.bits.error

  // 已授权写优先，但不能越过本行正在进行的回填。写响应和回填均始终可被接收。
  val storeBusy = active(_.base === d.line(io.store.bits.addr)).orR
  io.store.ready := run && outFree && !storeBusy
  val arb = Module(new RRArbiter(new CacheOwner(d), d.mshrs))
  for ((port, i) <- arb.io.in.zipWithIndex) {
    val m = misses(i)
    port.valid := busy(i) && m.sent < d.lineWords.U
    port.bits.write := false.B
    port.bits.slot := i.U
    port.bits.word := m.first + m.sent(d.wordBits - 1, 0)
    when(port.fire) { m.sent := m.sent + 1.U }
  }
  arb.io.out.ready := run && outFree && !io.store.fire
  when(outFree) {
    pending := io.store.fire || arb.io.out.fire
    owner := arb.io.out.bits
    owner.write := io.store.fire
    request.write := io.store.fire
    request.data := io.store.bits.data
    request.mask := io.store.bits.mask
    request.addr := Mux(io.store.fire, io.store.bits.addr,
      Cat(at(misses, arb.io.out.bits.slot).base, arb.io.out.bits.word, 0.U(2.W)))
  }

  val a = io.read.bits
  val set = d.set(a)
  val matches = hits(a)
  val merge = active(_.base === d.line(a))
  val merging = merge.orR
  val existing = Mux1H(merge, misses)
  val received = existing.received(d.word(a))
  val incoming = returning && fillAddr(31,2) === a(31,2)
  val bypass = incoming && !row.draining && !ret.bits.error
  val partialHit = merging && received && !existing.failed(d.word(a))
  io.hit := matches.orR || partialHit || bypass

  // 回填途中的路不能被驱逐。先用空路，再按组内轮转指针选未锁定的路。
  val available = VecInit((0 until d.ways).map(w =>
    !active(m => m.base(log2Ceil(d.sets)-1, 0) === set && m.way === w.U).orR)).asUInt
  val empty = available & VecInit(valid.map(v => !v(set))).asUInt
  val victim = if (d.ways == 1) 0.U(d.wayBits.W) else
    Mux(empty.orR, PriorityEncoder(empty),
      Mux(available(nextWay(set)), nextWay(set), PriorityEncoder(available)))
  val free = ~busy.asUInt
  val allocate = if (d.mshrs == 1) 0.U else PriorityEncoder(free)
  val canMiss = Mux(merging, !existing.draining && !received, free.orR && available.orR)
  // 排队的同一行写在 B 成功前可能使外存和 Cache 内容不一致。命中时由 LSU 合并字节。
  // 写 SRAM 的这拍不接受该端口的读，避免使用未定义的同步读数。
  val update = io.ack.valid && !io.ack.bits
  val storeHits = hits(io.oldest.addr)
  val readWays = Mux(partialHit, UIntToOH(existing.way, d.ways), matches)
  val conflict = (incoming && !bypass) ||
    (returning && d.bank(fillAddr) === d.bank(a) && (readWays & UIntToOH(row.way, d.ways)).orR) ||
    (update && d.bank(io.oldest.addr) === d.bank(a) && (readWays & storeHits).orR)
  io.read.ready := run && !io.flush && !conflict &&
    (io.hit || (!io.postedLine && canMiss))
  io.miss := io.read.fire && !io.hit && !merging
  io.merge := io.read.fire && !io.hit && merging
  val readData = Wire(Vec(d.ways, UInt(32.W)))
  val readBank = RegNext(d.bank(a))
  for (w <- 0 until d.ways) {
    val banks = Wire(Vec(d.banks, UInt(32.W)))
    for (b <- 0 until d.banks) {
      val writeFill = returning && row.way === w.U && !ret.bits.error && d.bank(fillAddr) === b.U
      val writeStore = update && storeHits(w) && d.bank(io.oldest.addr) === b.U
      val read = io.read.fire && readWays(w) && d.bank(a) === b.U
      val ram = Module(new Sram(d.depth / d.banks)).io
      ram.clk := clock
      ram.en := read || writeFill || writeStore
      ram.we := writeFill || writeStore
      ram.addr := Mux(writeFill, fillAddr, Mux(writeStore, io.oldest.addr, a))(d.tagLow - 1, d.bankBits + 2)
      ram.wmask := Mux(writeFill, 15.U, io.oldest.mask)
      ram.wdata := Mux(writeFill, ret.bits.data, io.oldest.data)
      banks(b) := ram.rdata
      assert(!(read && ram.we))
    }
    readData(w) := banks(readBank)
    when(io.miss && victim === w.U) { valid(w)(set) := false.B }
    when(returning && arrived.andR && row.way === w.U && !row.failed.orR && !ret.bits.error) {
      valid(w)(d.set(fillAddr)) := true.B
      tags(w)(d.set(fillAddr)) := fillAddr(31, d.tagLow)
    }
  }
  io.word := Mux(RegNext(bypass), RegEnable(ret.bits.data, bypass), Mux1H(RegNext(readWays), readData))

  when(io.flush) { misses.foreach(_.draining := true.B) }
  when(returning) {
    assert(at(busy, slot) && !row.received(offset))
    row.received := arrived
    when(ret.bits.error) { row.failed := row.failed | UIntToOH(offset, d.lineWords) }
    when(arrived.andR) { at(busy, slot) := false.B }
  }
  when(io.miss) {
    val m = at(misses, allocate)
    at(busy, allocate) := true.B
    m.base := d.line(a)
    m.way := victim
    m.first := d.word(a)
    m.sent := 0.U
    m.received := 0.U
    m.failed := 0.U
    m.draining := false.B
    if (d.ways > 1) nextWay(set) := victim + 1.U
  }
  when(io.read.fire) { assert(PopCount(matches) +& PopCount(merge) <= 1.U) }
  io.idle := run && !busy.asUInt.orR && !pending && !front.valid
}
