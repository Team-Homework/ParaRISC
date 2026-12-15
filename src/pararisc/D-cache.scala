package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.{MemPort, MemRsp, Sram}
import scala.language.reflectiveCalls

/** 容量只计算数据，一个 way 对应一块 32 位宽的单端口 SRAM。 */
case class DCacheConfig(bytes: Int = 1024, ways: Int = 1, lineBytes: Int = 16) {
  require(Set(1, 2, 4)(ways))
  require(bytes > 0 && isPow2(bytes) && lineBytes >= 8 && isPow2(lineBytes))
  val sets = bytes / ways / lineBytes
  val lineWords = lineBytes / 4
  val depth = bytes / ways / 4
  require(sets >= 2, "D-Cache requires at least two sets")
  require(depth <= (1 << 24) / 32, "sram_fakeram capacity exceeded")
}

/** addr 是 Execute 算出的字节地址，data 是未移位的 rs2，fn 是指令的 funct3。
  * 调用者负责按访存顺序送入请求，且只能发送已获 ROB 授权的 Store。
  */
class DCacheRequest extends Bundle {
  val addr = UInt(32.W)
  val data = UInt(32.W)
  val fn = UInt(3.W)
  val write = Bool()

  def exit: Bool = write && addr === "h80000000".U && fn === 2.U
}

/** 阻塞式 D-Cache。每次服务一条访存指令，一次读缺失可发出多笔有序的字请求。
  * Load 命中直接返回，缺失时先取目标字。Store 写穿，未命中时不分配新行。
  * 重定向由 MemorySubsystem 处理，本模块始终收完已接受请求的所有响应。
  */
class DCache(p: DCacheConfig = DCacheConfig()) extends Module {
  val io = IO(new Bundle {
    val req = Flipped(Decoupled(new DCacheRequest))
    val rsp = Decoupled(new MemRsp)
    val mem = new MemPort
    val idle = Output(Bool())
    val miss = Output(Bool())
  })

  // 以 1 KiB、直接映射、16 B 行为例，地址从高到低为
  // tag [31:10] | 组号 [9:4] | 行内字 [3:2] | 字内字节 [1:0]。
  // 组号和行内字索引拼起来就是该 way 的 SRAM 行号。
  private val lineBits = log2Ceil(p.lineBytes)
  private val wordBits = lineBits - 2
  private val tagLow = lineBits + log2Ceil(p.sets)
  private val wayBits = log2Ceil(p.ways) max 1
  val idle :: lookup :: refill :: sendWrite :: waitWrite :: Nil = Enum(5)
  val state = RegInit(idle)
  val running = !reset.asBool
  val req = RegEnable(io.req.bits, io.req.fire)
  val set = req.addr(tagLow - 1, lineBits)
  val tag = req.addr(31, tagLow)
  val offset = req.addr(1, 0)
  val inRam = req.addr(31, 28) === 0.U

  // 不允许把越界或错位地址截成一个合法的字地址，尤其不能误触发退出。
  val byteOp = req.fn === 0.U || (!req.write && req.fn === 4.U)
  val halfOp = req.fn === 1.U || (!req.write && req.fn === 5.U)
  val legal = req.exit || (inRam && (byteOp || (halfOp && !offset(0)) ||
    (req.fn === 2.U && offset === 0.U)))

  // SRAM 无复位端口。只需清 valid，未写过的 tag 和数据永远不会被当成命中。
  val valid = RegInit(VecInit(Seq.fill(p.ways)(VecInit(Seq.fill(p.sets)(false.B)))))
  val tags = Reg(Vec(p.ways, Vec(p.sets, UInt((32 - tagLow).W))))
  val hits = VecInit((0 until p.ways).map(w => inRam && valid(w)(set) && tags(w)(set) === tag))
  val hit = hits.asUInt.orR
  io.miss := running && state === lookup && legal && !req.write && !hit
  val victim = if (p.ways == 1) 0.U(wayBits.W) else {
    // 先填空路，组满后按组轮转。路数是 2 的幂，指针加一会自然回绕。
    val next = RegInit(VecInit(Seq.fill(p.sets)(0.U(wayBits.W))))
    val empty = VecInit(valid.map(v => !v(set))).asUInt
    val choice = Mux(empty.orR, PriorityEncoder(empty), next(set))
    when(io.miss) { next(set) := choice + 1.U }
    choice
  }
  val fillWay = RegEnable(victim, io.miss)

  // 只在相应通道握手时计数。比如目标字的索引为 2，四个字的顺序为 2、3、0、1。
  // Bus 保证按序返回，故 received 能直接还原回包的 SRAM 位置。
  val sent = RegInit(0.U((wordBits + 1).W))
  val received = RegInit(0.U((wordBits + 1).W))
  val failed = RegInit(false.B)
  def wordAt(count: UInt): UInt = (req.addr(lineBits - 1, 2) + count)(wordBits - 1, 0)
  val readAddr = Cat(req.addr(31, lineBits), wordAt(sent), 0.U(2.W))
  val filling = state === refill
  val send = io.mem.req
  val ret = io.mem.rsp
  send.valid := running && (state === sendWrite || (filling && sent < p.lineWords.U))
  send.bits.write := state === sendWrite
  send.bits.addr := Mux(filling, readAddr, req.addr)
  // 小端 SB 0xaa 到地址 0x103，发送 data=0xaa000000、mask=1000。
  // Bus 负责把 AXI 地址低两位清零，命中行也用同一份数据和掩码更新。
  val storeData = (req.data << Cat(offset, 0.U(3.W)))(31, 0)
  val storeMask = (Mux(byteOp, 1.U, Mux(halfOp, 3.U, 15.U)) << offset)(3, 0)
  send.bits.data := Mux(filling, 0.U, storeData)
  send.bits.mask := Mux(filling, 0.U, storeMask)
  ret.ready := running && (state === waitWrite || (filling && received < sent))
  val returning = filling && ret.fire
  val last = returning && received === (p.lineWords - 1).U
  val writeAck = state === waitWrite && ret.fire

  val words = Wire(Vec(p.ways, UInt(32.W)))
  for (w <- 0 until p.ways) {
    // 回填会覆盖旧数据，所以在第一笔写之前撤销旧 tag 的有效性。
    // 即使目标字成功，只要行内任意一笔出错，就不能让后续访问命中这条残缺的行。
    when(io.miss && victim === w.U) { valid(w)(set) := false.B }
    when(last && fillWay === w.U && !failed && !ret.bits.error) {
      tags(w)(set) := tag
      valid(w)(set) := true.B
    }

    val ram = Module(new Sram(p.depth)).io
    val fill = returning && fillWay === w.U && !ret.bits.error
    val update = writeAck && !ret.bits.error && hits(w)
    val read = io.req.fire && !io.req.bits.write
    ram.clk := clock
    ram.en := read || fill || update
    ram.we := fill || update
    ram.addr := Mux(read, io.req.bits.addr(tagLow - 1, 2),
      Mux(fill, Cat(set, wordAt(received)), req.addr(tagLow - 1, 2)))
    ram.wdata := Mux(fill, ret.bits.data, storeData)
    ram.wmask := Mux(fill, 15.U, storeMask)
    words(w) := ram.rdata
  }

  // 第 N 拍 req.fire 同步读 SRAM，第 N+1 拍 lookup 直接用读数。
  // 缺失时只把第一笔返回的目标字交给 Load，后续各字仅用于补全这一行。
  val load = Module(new LocalLoadValue)
  load.io.word := Mux(filling, ret.bits.data, Mux1H(hits, words))
  load.io.offset := offset
  load.io.fn := req.fn
  val direct = state === lookup && (!legal || (!req.write && hit))
  val critical = returning && received === 0.U

  // 单端口 SRAM 在禁用或写入后不保证 rdata 有效。若命中结果未被接收，
  // 当拍就将它锁存。目标字和写响应也先锁存，避免写回背压堵住共享总线。
  val pending = RegInit(false.B)
  val saved = Reg(new MemRsp)
  io.rsp.valid := running && (direct || pending)
  io.rsp.bits.data := Mux(direct, Mux(legal, load.io.value, 0.U), saved.data)
  io.rsp.bits.error := Mux(direct, !legal, saved.error)
  when(io.rsp.fire) { pending := false.B }
  when(direct && !io.rsp.ready) {
    saved := io.rsp.bits
    pending := true.B
  }
  when(critical || writeAck) {
    saved.data := Mux(critical && !ret.bits.error, load.io.value, 0.U)
    saved.error := ret.bits.error
    pending := true.B
  }

  // Load 可能已完成，但回填仍在继续。只有结果被取走、整行也排空才能换 owner。
  io.idle := running && state === idle && !pending
  io.req.ready := io.idle
  when(io.req.fire) { state := lookup }
  when(state === lookup) {
    when(direct) {
      state := idle
    }.elsewhen(req.write) {
      state := sendWrite
    }.otherwise {
      state := refill
      sent := 0.U
      received := 0.U
      failed := false.B
    }
  }
  when(filling && send.fire) { sent := sent + 1.U }
  when(returning) {
    received := received + 1.U
    failed := failed || ret.bits.error
    when(last) { state := idle }
  }
  when(state === sendWrite && send.fire) { state := waitWrite }
  when(writeAck) { state := idle }

  assert(received <= sent && sent <= p.lineWords.U)
  when(state === lookup) { assert(PopCount(hits) <= 1.U) }
  when(critical || writeAck || direct) { assert(!pending) }
}
