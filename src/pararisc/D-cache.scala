package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.{MemPort, MemReq, Sram}
import scala.language.reflectiveCalls

/** 数据容量不含 tag。每路按字划分同步 1RW SRAM，缺失槽各锁住一个物理行。 */
case class DCacheConfig(bytes: Int = 2048, ways: Int = 2, lineBytes: Int = 64, mshrs: Int = 4, loadSlots: Int = 8, storeSlots: Int = 8) {
  require(Set(1, 2, 4)(ways))
  require(bytes > 0 && isPow2(bytes) && lineBytes >= 8 && isPow2(lineBytes))
  require(mshrs >= 1 && loadSlots >= 1 && storeSlots >= 2 && isPow2(storeSlots))

  // depth 按每路的 32 位字数计算，分成多个 bank 后，每个 SRAM 的深度为 depth / banks。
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

  // 字节地址从高到低依次为 tag、组号、行内字号和字节偏移。line 保留 tag 和组号。
  def tag(a: UInt): UInt = a(31, tagLow)
  def line(a: UInt): UInt = a(31, lineBits)
  def set(a: UInt): UInt = a(tagLow - 1, lineBits)
  def word(a: UInt): UInt = a(lineBits - 1, 2)

  // 字号低位选 bank，组号与字号高位拼成 bank 内的行号。
  // 例如每行 16 个字、每路 4 个 bank 时，set = 4、word = 10 对应 bank = 2、bankRow = 18。
  def bank(a: UInt): UInt = a(bankBits + 1, 2)
  def bankRow(a: UInt): UInt = a(tagLow - 1, bankBits + 2)
}

class FillWord extends Bundle {
  val addr = UInt(32.W)
  val data = UInt(32.W)
  val error = Bool()
}

/** 每笔 MemPort 请求占一项。读响应靠 slot 和 word 定位，写响应由 StoreBuffer 的队首认领。 */
private[pararisc] class CacheOwner(d: DCacheConfig) extends Bundle {
  val write = Bool()
  val slot = UInt(d.slotBits.W)
  val word = UInt(d.wordBits.W)
}

/** 一个 MSHR（Miss Status Holding Register）跟踪一条正在回填的缓存行。
  * 同行的 Load 共享这一项，各自的 ROB tag 和前递字节保存在 LoadQueue 中。
  */
private[pararisc] class CacheMiss(d: DCacheConfig) extends Bundle {
  val base = UInt((32 - d.lineBits).W)  //正在回填的缓存行地址
  val way = UInt(d.wayBits.W)   //回填到哪一路
  val first = UInt(d.wordBits.W)  //最初发生miss的行内字号
  val sent = UInt((d.wordBits + 1).W)  // 已发送总线请求的字数
  val received = UInt(d.lineWords.W) // 已接收返回的字
  val failed = UInt(d.lineWords.W) // 已接收返回的字中出错的字
  val draining = Bool() // 冲刷后继续接收总线响应，不再唤醒等待者

  // 先取触发缺失的字。普通 + 只保留 wordBits 位，例如 16 字行从字号 10 开始按 10…15、0…9 回绕。
  def nextWord: UInt = first + sent(d.wordBits - 1, 0)
  def address(word: UInt): UInt = Cat(base, word, 0.U(2.W))

  // base 的低位就是组号。即使整行 valid 仍为假，回填占用的这一路也不能被替换。
  def locks(set: UInt, w: Int): Bool = base(log2Ceil(d.sets) - 1, 0) === set && way === w.U
}

/** 非阻塞 D-Cache。读命中时，word 在握手的下一拍有效。读缺失时，目标字一到就通过 fill 广播。
  * 已授权的 Store 写穿到外存，收到成功的写响应后更新命中的字，写缺失不分配缓存行。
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
    val postedLine = Input(Bool()) // 当前读地址所在行有待确认或本拍申请的写

    val flush = Input(Bool())
    val mem = new MemPort

    val idle = Output(Bool())
    val miss = Output(Bool())
    val merge = Output(Bool())
  })

  val run = !reset.asBool

  // valid 和 tags 按 (way, set) 索引。每组独立轮转，只有分配新行时才推进 nextWay。
  val valid = RegInit(VecInit(Seq.fill(d.ways)(VecInit(Seq.fill(d.sets)(false.B)))))
  val tags = Reg(Vec(d.ways, Vec(d.sets, UInt((32 - d.tagLow).W))))
  val nextWay = RegInit(VecInit(Seq.fill(d.sets)(0.U(d.wayBits.W))))

  val busy = RegInit(VecInit(Seq.fill(d.mshrs)(false.B)))
  val misses = Reg(Vec(d.mshrs, new CacheMiss(d)))

  // 两个掩码的下标含义不同。active 的第 i 位对应 MSHR i，hits 的第 i 位对应第 i 路。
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

  // 旧请求被接收的同一拍就能装入下一笔，连续发送时无需插入空拍。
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

    // port.fire 将读请求装入发送寄存器并递增 sent。该请求稍后在 send.fire 时交给 Bus。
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

  // MemRsp 不带地址。Bus 保证按序交付，因此可用队首的槽号找到行号，再拼回字号。
  val returning = response.fire && !front.bits.write
  val slot = front.bits.slot
  val row = at(misses, slot)
  val offset = front.bits.word
  val wordMask = UIntToOH(offset, d.lineWords)
  val arrived = row.received | wordMask
  val fillAddr = row.address(offset)

  // arrived 包含本拍返回的字。最后一个字到达时，分别检查本拍错误和此前积累的 failed 位图。
  val fillOK = returning && !response.bits.error
  val publishLine = fillOK && arrived.andR && !row.failed.orR

  io.fill.valid := returning && !row.draining
  io.fill.bits.addr := fillAddr
  io.fill.bits.data := response.bits.data
  io.fill.bits.error := response.bits.error

  io.ack.valid := response.fire && front.bits.write
  io.ack.bits := response.bits.error

  // 3. 并行判断完整行命中、回填中的部分命中和本拍回包旁路。
  val addr = io.read.bits
  val set = d.set(addr)
  val matches = hits(addr)

  // 整行尚未置 valid 时，MSHR 的 received 和 failed 逐字标明哪些数据已可从 SRAM 读取。
  val sameLine = active(_.base === d.line(addr))
  val merging = sameLine.orR
  val existing = Mux1H(sameLine, misses)
  val received = existing.received(d.word(addr))
  val partialHit = merging && received && !existing.failed(d.word(addr))

  // 同字回包正占用 SRAM 写端口，直接旁路返回数据，避免在同一端口上再发起读。
  val incoming = returning && fillAddr(31, 2) === addr(31, 2)
  val bypass = incoming && !row.draining && !response.bits.error

  val readWays = Mux(partialHit, UIntToOH(existing.way, d.ways), matches)
  io.hit := matches.orR || partialHit || bypass

  // 4. 新行分配需要空 MSHR 和未锁定的路。优先选空路，轮转指向的路被锁时选编号最小的可用路。
  val available = VecInit((0 until d.ways).map(w => !active(_.locks(set, w)).orR)).asUInt
  val empty = available & VecInit(valid.map(v => !v(set))).asUInt
  val victim = if (d.ways == 1) 0.U(d.wayBits.W) else {
    val preferred = nextWay(set)
    MuxCase(PriorityEncoder(available), Seq(
      empty.orR -> PriorityEncoder(empty),
      available(preferred) -> preferred
    ))
  }

  // 同行合并复用原有槽和路。若同行有待确认写，先等写完成，避免从外存取回旧值。
  val free = ~busy.asUInt
  val allocate = if (d.mshrs == 1) 0.U else PriorityEncoder(free)
  val canMerge = !existing.draining && !received
  val canAllocate = free.orR && available.orR
  val canMiss = !io.postedLine && Mux(merging, canMerge, canAllocate)

  // 5. 检查 SRAM 端口冲突，并阻止新读使用出错或正在排空的同字回包。
  val update = io.ack.valid && !io.ack.bits
  val storeHits = hits(io.oldest.addr)

  // 每个 (way, bank) 只有一个 SRAM 端口，即使读写的行号不同也会冲突。
  def conflictsWith(writeAddr: UInt, ways: UInt): Bool =
    d.bank(writeAddr) === d.bank(addr) && (readWays & ways).orR

  val fillConflict = returning && conflictsWith(fillAddr, UIntToOH(row.way, d.ways))
  val storeConflict = update && conflictsWith(io.oldest.addr, storeHits)
  val conflict = (incoming && !bypass) || fillConflict || storeConflict

  // hit 只说明能找到数据。端口冲突时仍需等待，只有 read.fire 才接受本次请求。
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

      // 回填覆盖整个字。Store 按队首保存的字节掩码更新，保留其余字节。
      ram.wmask := Mux(writeFill, 15.U, io.oldest.mask)
      ram.wdata := Mux(writeFill, response.bits.data, io.oldest.data)
      banks(b) := ram.rdata
      assert(!(read && ram.we))
    }
    readData(w) := banks(readBank)
  }

  // 旁路数据和选择信号也延迟一拍，让两条路径都在命中握手的下一拍向 LoadQueue 提供数据。
  io.word := Mux(RegNext(bypass), RegEnable(response.bits.data, bypass), Mux1H(RegNext(readWays), readData))

  // 7. 分配时撤销旧 tag，所有字均成功返回后才发布新行。失败的行仍须收齐再释放。
  for (w <- 0 until d.ways) {
    when(io.miss && victim === w.U) { valid(w)(set) := false.B }
    when(publishLine && row.way === w.U) {
      valid(w)(d.set(fillAddr)) := true.B
      tags(w)(d.set(fillAddr)) := d.tag(fillAddr)
    }
  }

  // flush 当拍由 LoadQueue 清除等待者。旧 MSHR 继续取完该行，后续回包可写缓存但不再广播。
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

  // 同一内存行至多对应一个有效缓存行或一个在用 MSHR，保证前面的 Mux1H 选择唯一。
  when(io.read.fire) { assert(PopCount(matches) +& PopCount(sameLine) <= 1.U) }
  io.idle := run && !busy.asUInt.orR && !pending && !front.valid
}
