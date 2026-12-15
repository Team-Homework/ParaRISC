package pararisc.fetch

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 单 / 双取指前端。取指宽度由生成参数决定，后端每拍可以接收更少的指令。
  * 参考 dual-issue-chisel 的前缀消费协议，内存侧沿用本工程的有序 MemPort。
  */
class MultiFrontend(p: MultiFetchConfig = MultiFetchConfig()) extends Module {
  val io = IO(new Bundle {
    val out = Output(Vec(p.fetchWidth, Valid(new MultiFetchPacket)))
    val popCount = Input(UInt(p.countBits.W))
    val redirect = Flipped(Valid(UInt(32.W)))
    val train = Flipped(Valid(new Training))
    val mem = new MemPort
    val stop = Input(Bool())
    val idle = Output(Bool())
    val miss = Output(Bool())
  })

  val cache = Module(new MultiFetchCache(p))
  val predictor = Module(new MultiPredictor(p))
  val queue = Module(new FetchQueue(p))
  io.mem <> cache.io.mem
  io.idle := cache.io.idle
  io.miss := cache.io.miss
  predictor.io.train <> io.train
  queue.io.flush := io.redirect.valid
  queue.io.popCount := io.popCount
  io.out := queue.io.out

  // 1. 本拍查询上拍送入 SRAM 的 PC。非法 PC 生成故障包，不分配缓存缺失。
  val pc = cache.io.pc
  val blocked = RegInit(false.B)
  val active = !reset.asBool && !io.stop && !io.redirect.valid && !blocked
  val misaligned = pc(1, 0).orR
  val outOfRange = pc(31, 28).orR
  val badAddress = misaligned || outOfRange
  cache.io.allowMiss := active && queue.io.space =/= 0.U && !badAddress

  // 2. 各 lane 并行生成候选包。故障包保留出错 PC，后端不会看到原指令。
  val packets = queue.io.in
  for ((packet, lane) <- packets.zipWithIndex) {
    val word = cache.io.words(lane).bits
    val lanePc = pc + (4 * lane).U
    predictor.io.pc(lane) := lanePc
    predictor.io.words(lane) := word
    val failed = badAddress || word.error
    packet.pc := lanePc
    packet.inst := Mux(failed, 0.U, word.inst)
    packet.history := predictor.io.history(lane)
    packet.next := Mux(failed, lanePc, predictor.io.next(lane))
    packet.fault := MuxCase(FetchFault.none, Seq(
      misaligned -> FetchFault.align,
      outOfRange -> FetchFault.range,
      word.error -> FetchFault.bus
    ))
  }

  // 3. 只能接收连续前缀。前一条没有入队、发生故障或预测跳转都会截断本组。
  val accepted = Wire(Vec(p.fetchWidth, Bool()))
  val sequential = Wire(Vec(p.fetchWidth, Bool()))
  for ((packet, lane) <- packets.zipWithIndex) {
    val enabled = if (lane == 0) active else sequential(lane - 1)
    val available = badAddress || cache.io.words(lane).valid
    accepted(lane) := enabled && queue.io.space > lane.U && available
    sequential(lane) := accepted(lane) && packet.fault === FetchFault.none && !predictor.io.taken(lane)
  }
  queue.io.pushCount := PopCount(accepted)

  // 4. 最后一条入队的指令决定下一次选址。整组停顿时重读 PC，重定向始终优先。
  val advancing = accepted.head // 连续前缀非空时一定包含 lane 0
  val last = PriorityMux(accepted.reverse, packets.reverse)
  cache.io.lookupPc := MuxCase(pc, Seq(
    io.redirect.valid -> io.redirect.bits,
    advancing -> last.next
  ))

  // 故障会截断前缀，故障包必然是最后一条。重定向清空旧队列，缓存继续收完回填。
  when(io.redirect.valid) {
    blocked := false.B
  }.elsewhen(advancing && last.fault =/= FetchFault.none) {
    blocked := true.B
  }
}
