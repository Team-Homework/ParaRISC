package pararisc.fetch

import pararisc.Util
import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 同步读 I-Cache。lookupPc 在上升沿进入各 bank，下一拍 pc 和 words 同时有效。
  * 最多保留一条正在回填的 cache line，行内允许多笔按序返回的读请求在途。
  */
class MultiFetchCache(p: MultiFetchConfig) extends Module {
  val io = IO(new Bundle {
    val lookupPc = Input(UInt(32.W))
    val pc = Output(UInt(32.W))
    val words = Output(Vec(p.fetchWidth, Valid(new CachedInstruction)))
    val allowMiss = Input(Bool())
    val miss = Output(Bool())
    val idle = Output(Bool())
    val mem = new MemPort
  })

  private val offsetBits = log2Ceil(p.lineBytes)
  private val wordBits = offsetBits - 2
  private val tagLow = offsetBits + log2Ceil(p.sets)
  private val wayBits = log2Ceil(p.icacheWays) max 1
  private val bankLow = 2 + log2Ceil(p.fetchWidth)
  private val dataBits = (new CachedInstruction).getWidth
  private def tagOf(addr: UInt): UInt = addr(31, tagLow)
  private def lineOf(addr: UInt): UInt = addr(31, offsetBits)
  private def setOf(addr: UInt): UInt = addr(tagLow - 1, offsetBits)
  private def offsetOf(addr: UInt): UInt = addr(offsetBits - 1, 2)
  private def rowOf(addr: UInt): UInt = addr(tagLow - 1, bankLow)

  // 1. lookupPc 选择本拍的 SRAM 行，pc 与上拍请求的读数对齐。
  val pc = RegNext(io.lookupPc, 0.U(32.W))
  io.pc := pc
  val set = setOf(pc)
  val valid = RegInit(VecInit(Seq.fill(p.icacheWays)(VecInit(Seq.fill(p.sets)(false.B)))))
  val tags = Reg(Vec(p.icacheWays, Vec(p.sets, UInt((32 - tagLow).W))))
  val hits = VecInit(valid.zip(tags).map { case (occupied, wayTags) =>
    occupied(set) && wayTags(set) === tagOf(pc)
  })
  val busy = RegInit(false.B)
  io.idle := !busy
  io.miss := io.allowMiss && !busy && !hits.asUInt.orR && !reset.asBool

  // 优先填空路。组满后按组内轮转指针替换，避免冲突地址总是驱逐同一路。
  val victim = if (p.icacheWays == 1) 0.U(wayBits.W) else {
    val replace = RegInit(VecInit(Seq.fill(p.sets)(0.U(wayBits.W))))
    val empty = VecInit(valid.map(v => !v(set))).asUInt
    val choice = Mux(empty.orR, PriorityEncoder(empty), replace(set))
    when(io.miss) { replace(set) := choice + 1.U }
    choice
  }

  // 2. 回填始终沿用分配时的 PC 和路。即使重定向，也要按原顺序收齐整行。
  val fillPc = Reg(UInt(32.W))
  val fillWay = Reg(UInt(wayBits.W))
  val sent = RegInit(0.U((wordBits + 1).W))
  val received = RegInit(0.U((wordBits + 1).W))
  val buffer = Reg(Vec(p.lineWords, new CachedInstruction))
  val present = RegInit(VecInit(Seq.fill(p.lineWords)(false.B)))
  when(io.miss) {
    busy := true.B
    fillPc := pc
    fillWay := victim
    sent := 0.U
    received := 0.U
    present.foreach(_ := false.B)
  }

  // 请求和响应从同一缺失字开始回绕，分别在各自的握手沿前进。
  def fillOffset(count: UInt): UInt = (offsetOf(fillPc) + count)(wordBits - 1, 0)
  def fillAddress(offset: UInt): UInt = Cat(lineOf(fillPc), offset, 0.U(2.W))
  val filling = busy && !reset.asBool
  val request = io.mem.req
  request.valid := filling && sent < p.lineWords.U
  request.bits := 0.U.asTypeOf(request.bits)
  request.bits.addr := fillAddress(fillOffset(sent))
  when(request.fire) { sent := sent + 1.U }

  val response = io.mem.rsp
  response.ready := filling && received < sent
  val returning = response.fire
  val last = returning && received === (p.lineWords - 1).U
  val returnOffset = fillOffset(received)
  val returnAddress = fillAddress(returnOffset)

  // 直接跳转目标随指令一起缓存，查询时预测器只需选择目标或顺序地址。
  val inst = response.bits.data
  val displacement = Mux(inst(6, 0) === "h6f".U, Util.jumpOffset(inst), Util.branchOffset(inst))
  val incoming = Wire(new CachedInstruction)
  incoming.inst := inst
  incoming.target := returnAddress + displacement
  incoming.error := response.bits.error
  when(returning) {
    buffer(returnOffset) := incoming
    present(returnOffset) := true.B
    received := received + 1.U
    when(last) { busy := false.B }
  }

  // 3. 每个 bank 只有一个读写端口。双取指从奇数号字起步时，偶 bank 读下一行。
  def accessBank(bank: Int, writing: Bool): UInt = {
    val row = rowOf(io.lookupPc)
    val readRow = if (p.fetchWidth == 2 && bank == 0) row + io.lookupPc(2) else row
    val writeBank = if (p.fetchWidth == 1) writing else writing && returnOffset(0) === bank.U
    val ram = Module(new Sram(p.bankDepth, dataBits, dataBits)).io
    ram.clk := clock
    ram.en := !reset.asBool
    ram.we := writeBank
    ram.addr := Mux(writeBank, rowOf(returnAddress), readRow)
    ram.wdata := incoming.asUInt
    ram.wmask := 1.U
    ram.rdata
  }

  val readable = Wire(Vec(p.icacheWays, Bool()))
  val data = Wire(Vec(p.icacheWays, Vec(p.fetchWidth, UInt(dataBits.W))))
  for (way <- 0 until p.icacheWays) {
    // 第一笔写之前撤销旧 tag，最后一笔写完成才发布新 tag。
    when(io.miss && victim === way.U) { valid(way)(set) := false.B }
    when(last && fillWay === way.U) {
      tags(way)(setOf(fillPc)) := tagOf(fillPc)
      valid(way)(setOf(fillPc)) := true.B
    }

    val writing = returning && fillWay === way.U
    // 1RW SRAM 写周期后 rdata 未定义。该路其他行的命中需要等一次完整的读。
    readable(way) := hits(way) && RegNext(!writing && !reset.asBool, false.B)
    for (bank <- 0 until p.fetchWidth) data(way)(bank) := accessBank(bank, writing)
  }

  // 4. 先选命中的路，再按行内字号选择 bank。行末的第二条留到下次查找。
  // 最后一个字写入后仍旁路一拍，等 SRAM 恢复有效读数。
  val bankData = Mux1H(readable, data)
  val fromBuffer = (busy || RegNext(last, false.B)) && lineOf(pc) === lineOf(fillPc)
  val firstWord = offsetOf(pc)
  for ((word, lane) <- io.words.zipWithIndex) {
    val position = firstWord +& lane.U
    val offset = position(wordBits - 1, 0)
    val sameLine = !position(wordBits) // 保留加法进位，跨行时禁止把行首当成下一条
    val ramWord = if (p.fetchWidth == 1) bankData(0) else bankData(offset(0))
    word.valid := sameLine && Mux(fromBuffer, present(offset), readable.asUInt.orR)
    word.bits := Mux(fromBuffer, buffer(offset), ramWord.asTypeOf(new CachedInstruction))
  }
  assert(received <= sent && sent <= p.lineWords.U)
  assert(PopCount(hits) <= 1.U)
}
