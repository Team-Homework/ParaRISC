package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.{MemPort, MemReq, Sram}
import scala.language.reflectiveCalls

/** 数据容量不含 tag。每路按字划分同步 1RW SRAM，缺失槽各锁住一个物理行。 */
//MSHR（Miss Status Holding Register，缺失状态保持寄存器）是 CPU 中 Cache 用来记录尚未处理完成的 Cache Miss 请求的硬件结构。
case class DCacheConfig(bytes: Int = 2048, ways: Int = 2, lineBytes: Int = 64, mshrs: Int = 4, loadSlots: Int = 8, storeSlots: Int = 8) {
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
  val lineBits = log2Ceil(lineBytes)
  val wordBits = lineBits - 2
  val wayBits = log2Ceil(ways) max 1
  val tagLow = lineBits + log2Ceil(sets)
  val slotBits = log2Ceil(mshrs) max 1
  // 字节地址分为 tag、组号、行内字号和字节偏移。bank 由字号低位选择。
  def tag(a: UInt): UInt = a(31, tagLow)
  def line(a: UInt): UInt = a(31, lineBits)
  def set(a: UInt): UInt = a(tagLow - 1, lineBits)
  def word(a: UInt): UInt = a(lineBits - 1, 2)
  def bank(a: UInt): UInt = a(bankBits + 1, 2)
  def bankRow(a: UInt): UInt = a(tagLow - 1, bankBits + 2)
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
  val draining = Bool() // 冲刷后继续接收总线响应，不再唤醒等待者

  // 从需要的字开始取，字号截断实现行内回绕。
  def nextWord: UInt = first + sent(d.wordBits - 1, 0)
  def address(word: UInt): UInt = Cat(base, word, 0.U(2.W))
  def locks(set: UInt, w: Int): Bool = base(log2Ceil(d.sets) - 1, 0) === set && way === w.U
}

/** MSHR 跟踪缺失，回填时先请求关键字，owner FIFO 按序记录请求归属。使用课程 SRAM，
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
  def hits(addr: UInt): UInt = VecInit((0 until d.ways).map { way =>
    val set = d.set(addr)
    valid(way)(set) && tags(way)(set) === d.tag(addr)
  }).asUInt
  def at[T <: Data](v: Vec[T], idx: UInt): T = if (v.length == 1) v(0) else v(idx)

  // 1. 总线请求和归属。发送寄存器受阻时不变，真正握手后才把归属压入 FIFO。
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

  // 已授权写优先，但写相同行时要等回填结束。其余机会由 MSHR 轮流取字。
  val storeBusy = active(_.base === d.line(io.store.bits.addr)).orR
  io.store.ready := run && outFree && !storeBusy
  val arb = Module(new RRArbiter(new CacheOwner(d), d.mshrs))
  for ((port, i) <- arb.io.in.zipWithIndex) {
    val miss = misses(i)
    port.valid := busy(i) && miss.sent < d.lineWords.U
    port.bits.write := false.B
    port.bits.slot := i.U
    port.bits.word := miss.nextWord
    when(port.fire) { miss.sent := miss.sent + 1.U }
  }
  val refill = arb.io.out
  refill.ready := run && outFree && !io.store.fire
  when(outFree) {
    val miss = at(misses, refill.bits.slot)
    pending := io.store.fire || refill.fire
    owner := refill.bits
    owner.write := io.store.fire
    request.write := io.store.fire
    request.data := io.store.bits.data
    request.mask := io.store.bits.mask
    request.addr := Mux(io.store.fire, io.store.bits.addr, miss.address(refill.bits.word))
  }

  // 2. 响应与原请求按序匹配。写响应交给写队列，读响应广播给同字的所有等待者。
  val response = io.mem.rsp
  val front = owners.io.deq
  response.ready := run && front.valid
  front.ready := response.fire
  val returning = response.fire && !front.bits.write
  val slot = front.bits.slot
  val row = at(misses, slot)
  val offset = front.bits.word
  val wordMask = UIntToOH(offset, d.lineWords)
  val arrived = row.received | wordMask
  val fillAddr = row.address(offset)
  val fillOK = returning && !response.bits.error
  val publishLine = fillOK && arrived.andR && !row.failed.orR
  io.fill.valid := returning && !row.draining
  io.fill.bits.addr := fillAddr
  io.fill.bits.data := response.bits.data
  io.fill.bits.error := response.bits.error
  io.ack.valid := response.fire && front.bits.write
  io.ack.bits := response.bits.error

  // 3. 命中来源有三种：完整行、回填中已经收到的字、本拍刚到达的字。
  val addr = io.read.bits
  val set = d.set(addr)
  val matches = hits(addr)
  val sameLine = active(_.base === d.line(addr))
  val merging = sameLine.orR
  val existing = Mux1H(sameLine, misses)
  val received = existing.received(d.word(addr))
  val partialHit = merging && received && !existing.failed(d.word(addr))
  val incoming = returning && fillAddr(31, 2) === addr(31, 2)
  val bypass = incoming && !row.draining && !response.bits.error
  val readWays = Mux(partialHit, UIntToOH(existing.way, d.ways), matches)
  io.hit := matches.orR || partialHit || bypass

  // 4. 缺失需要空 MSHR 和未锁定的路。先选空路，再看轮转指针，指针被锁时选编号最小的可用路。
  val available = VecInit((0 until d.ways).map(w => !active(_.locks(set, w)).orR)).asUInt
  val empty = available & VecInit(valid.map(v => !v(set))).asUInt
  val victim = if (d.ways == 1) 0.U(d.wayBits.W) else {
    val preferred = nextWay(set)
    MuxCase(PriorityEncoder(available), Seq(
      empty.orR -> PriorityEncoder(empty),
      available(preferred) -> preferred
    ))
  }
  val free = ~busy.asUInt
  val allocate = if (d.mshrs == 1) 0.U else PriorityEncoder(free)
  val canMerge = !existing.draining && !received
  val canAllocate = free.orR && available.orR
  val canMiss = !io.postedLine && Mux(merging, canMerge, canAllocate)

  // 5. 只阻塞读写同一路同一 bank 的请求。出错或撤销的同字回包不能作为新读的旁路。
  val update = io.ack.valid && !io.ack.bits
  val storeHits = hits(io.oldest.addr)
  def conflictsWith(writeAddr: UInt, ways: UInt): Bool =
    d.bank(writeAddr) === d.bank(addr) && (readWays & ways).orR
  val fillConflict = returning && conflictsWith(fillAddr, UIntToOH(row.way, d.ways))
  val storeConflict = update && conflictsWith(io.oldest.addr, storeHits)
  val conflict = (incoming && !bypass) || fillConflict || storeConflict
  io.read.ready := run && !io.flush && !conflict && (io.hit || canMiss)
  io.miss := io.read.fire && !io.hit && !merging
  io.merge := io.read.fire && !io.hit && merging

  // 6. 单端口同步 SRAM。本拍发地址，下一拍用对齐的 bank 和路选择读数。
  val readBank = RegNext(d.bank(addr))
  val readData = Wire(Vec(d.ways, UInt(32.W)))
  for (w <- 0 until d.ways) {
    val banks = Wire(Vec(d.banks, UInt(32.W)))
    for (b <- 0 until d.banks) {
      val writeFill = fillOK && row.way === w.U && d.bank(fillAddr) === b.U
      val writeStore = update && storeHits(w) && d.bank(io.oldest.addr) === b.U
      val read = io.read.fire && readWays(w) && d.bank(addr) === b.U
      val ram = Module(new Sram(d.depth / d.banks)).io
      ram.clk := clock
      ram.en := read || writeFill || writeStore
      ram.we := writeFill || writeStore
      ram.addr := d.bankRow(Mux(writeFill, fillAddr, Mux(writeStore, io.oldest.addr, addr)))
      ram.wmask := Mux(writeFill, 15.U, io.oldest.mask)
      ram.wdata := Mux(writeFill, response.bits.data, io.oldest.data)
      banks(b) := ram.rdata
      assert(!(read && ram.we))
    }
    readData(w) := banks(readBank)
  }
  io.word := Mux(RegNext(bypass), RegEnable(response.bits.data, bypass), Mux1H(RegNext(readWays), readData))

  // 7. 分配时撤销旧 tag，所有字均成功返回后才发布新行。失败的行仍须收齐再释放。
  for (w <- 0 until d.ways) {
    when(io.miss && victim === w.U) { valid(w)(set) := false.B }
    when(publishLine && row.way === w.U) {
      valid(w)(d.set(fillAddr)) := true.B
      tags(w)(d.set(fillAddr)) := d.tag(fillAddr)
    }
  }
  when(io.flush) { misses.foreach(_.draining := true.B) }
  when(returning) {
    assert(at(busy, slot) && !row.received(offset))
    row.received := arrived
    when(response.bits.error) { row.failed := row.failed | wordMask }
    when(arrived.andR) { at(busy, slot) := false.B }
  }
  when(io.miss) {
    val miss = at(misses, allocate)
    at(busy, allocate) := true.B
    miss.base := d.line(addr)
    miss.way := victim
    miss.first := d.word(addr)
    miss.sent := 0.U
    miss.received := 0.U
    miss.failed := 0.U
    miss.draining := false.B
    if (d.ways > 1) nextWay(set) := victim + 1.U
  }
  when(io.read.fire) { assert(PopCount(matches) +& PopCount(sameLine) <= 1.U) }
  io.idle := run && !busy.asUInt.orR && !pending && !front.valid
}
