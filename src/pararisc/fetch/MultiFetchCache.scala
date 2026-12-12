package pararisc.fetch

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
  private def setOf(addr: UInt): UInt = addr(tagLow - 1, offsetBits)
  private def offsetOf(addr: UInt): UInt = addr(offsetBits - 1, 2)

  val pc = RegNext(io.lookupPc, 0.U(32.W))
  io.pc := pc
  val set = setOf(pc)
  val valid = RegInit(VecInit(Seq.fill(p.icacheWays)(VecInit(Seq.fill(p.sets)(false.B)))))
  val tags = Reg(Vec(p.icacheWays, Vec(p.sets, UInt((32 - tagLow).W))))
  val hits = VecInit((0 until p.icacheWays).map(w =>
    valid(w)(set) && tags(w)(set) === pc(31, tagLow)))

  // 优先填空路。组满后按组内轮转指针替换，避免冲突地址总是驱逐同一路。
  val victim = if (p.icacheWays == 1) 0.U(wayBits.W) else {
    val replace = RegInit(VecInit(Seq.fill(p.sets)(0.U(wayBits.W))))
    val empty = VecInit(valid.map(v => !v(set))).asUInt
    val choice = Mux(empty.orR, PriorityEncoder(empty), replace(set))
    when(io.miss) { replace(set) := choice + 1.U }
    choice
  }

  // 重定向只改变 lookupPc。已经发出的请求仍属于 fillPc，直至整行收齐。
  val busy = RegInit(false.B)
  val fillPc = Reg(UInt(32.W))
  val fillWay = Reg(UInt(wayBits.W))
  val sent = RegInit(0.U((wordBits + 1).W))
  val received = RegInit(0.U((wordBits + 1).W))
  val buffer = Reg(Vec(p.lineWords, new CachedInstruction))
  val present = RegInit(VecInit(Seq.fill(p.lineWords)(false.B)))
  io.idle := !busy
  io.miss := io.allowMiss && !busy && !hits.asUInt.orR && !reset.asBool

  // 先请求缺失字，再按行内偏移回绕。两个计数器只在各自的握手沿前进。
  def fillOffset(count: UInt): UInt = (offsetOf(fillPc) + count)(wordBits - 1, 0)
  def fillAddress(offset: UInt): UInt = Cat(fillPc(31, offsetBits), offset, 0.U(2.W))
  val returnOffset = fillOffset(received)
  val returnAddress = fillAddress(returnOffset)
  io.mem.req.valid := busy && sent < p.lineWords.U && !reset.asBool
  io.mem.req.bits.addr := fillAddress(fillOffset(sent))
  io.mem.req.bits.write := false.B
  io.mem.req.bits.data := 0.U
  io.mem.req.bits.mask := 0.U
  io.mem.rsp.ready := busy && received < sent && !reset.asBool
  val returning = io.mem.rsp.fire
  val last = returning && received === (p.lineWords - 1).U

  val inst = io.mem.rsp.bits.data
  val jalOffset = Util.sext(Cat(inst(31), inst(19, 12), inst(20), inst(30, 21), 0.U(1.W)))
  val branchOffset = Util.sext(Cat(inst(31), inst(7), inst(30, 25), inst(11, 8), 0.U(1.W)))
  val incoming = Wire(new CachedInstruction)
  incoming.inst := inst
  incoming.target := returnAddress + Mux(inst(6, 0) === "h6f".U, jalOffset, branchOffset)
  incoming.error := io.mem.rsp.bits.error

  when(io.miss) {
    busy := true.B
    fillPc := pc
    fillWay := victim
    sent := 0.U
    received := 0.U
    present.foreach(_ := false.B)
  }
  when(io.mem.req.fire) { sent := sent + 1.U }
  when(returning) {
    buffer(returnOffset) := incoming
    present(returnOffset) := true.B
    received := received + 1.U
    when(last) { busy := false.B }
  }

  val bankData = Wire(Vec(p.fetchWidth, UInt(dataBits.W)))
  val readable = Wire(Vec(p.icacheWays, Bool()))
  val data = Wire(Vec(p.icacheWays, Vec(p.fetchWidth, UInt(dataBits.W))))
  for (way <- 0 until p.icacheWays) {
    // 第一笔写之前撤销旧 tag，最后一笔写完成才发布新 tag。
    when(io.miss && victim === way.U) { valid(way)(set) := false.B }
    when(last && fillWay === way.U) {
      tags(way)(setOf(fillPc)) := fillPc(31, tagLow)
      valid(way)(setOf(fillPc)) := true.B
    }

    val writing = returning && fillWay === way.U
    // 1RW SRAM 写周期后 rdata 未定义。该路其他行的命中需要等一次完整的读。
    readable(way) := hits(way) && RegNext(!writing && !reset.asBool, false.B)
    for (bank <- 0 until p.fetchWidth) {
      val ram = Module(new Sram(p.bankDepth, dataBits, dataBits)).io
      val writeBank = if (p.fetchWidth == 1) writing else writing && returnOffset(0) === bank.U
      // PC + 4 与 PC 在不同 bank。若 PC 落在奇 bank，偶 bank 的行号需要加一。
      val row = io.lookupPc(tagLow - 1, bankLow)
      val readRow = if (p.fetchWidth == 2 && bank == 0) row + io.lookupPc(2) else row
      ram.clk := clock
      ram.en := !reset.asBool
      ram.we := writeBank
      ram.addr := Mux(writeBank, returnAddress(tagLow - 1, bankLow), readRow)
      ram.wdata := incoming.asUInt
      ram.wmask := 1.U
      data(way)(bank) := ram.rdata
    }
  }
  for (bank <- 0 until p.fetchWidth) {
    bankData(bank) := Mux1H((0 until p.icacheWays).map(w => readable(w) -> data(w)(bank)))
  }

  // 最后一次写之后再旁路一拍，覆盖 SRAM 从写恢复到读之间的空拍。
  val fromBuffer = (busy || RegNext(last, false.B)) && pc(31, offsetBits) === fillPc(31, offsetBits)
  for (lane <- 0 until p.fetchWidth) {
    val offset = (offsetOf(pc) + lane.U)(wordBits - 1, 0)
    val sameLine = if (lane == 0) true.B else !offsetOf(pc).andR
    val ramWord = if (p.fetchWidth == 1) bankData(0) else bankData(offset(0))
    io.words(lane).valid := sameLine && Mux(fromBuffer, present(offset), readable.asUInt.orR)
    io.words(lane).bits := Mux(fromBuffer, buffer(offset), ramWord.asTypeOf(new CachedInstruction))
  }
  assert(received <= sent && sent <= p.lineWords.U)
  assert(PopCount(hits) <= 1.U)
}
