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

  // pc 是上拍送入同步 SRAM 的地址。停顿时继续读同一个 PC，命中时为下一拍选址。
  val pc = cache.io.pc
  val nextPc = WireDefault(pc)
  val blocked = RegInit(false.B)
  val active = !reset.asBool && !io.stop && !io.redirect.valid && !blocked
  val misaligned = pc(1, 0) =/= 0.U
  val outOfRange = pc(31, 28) =/= 0.U
  val badAddress = misaligned || outOfRange
  cache.io.allowMiss := active && queue.io.space =/= 0.U && !badAddress

  // 只有前一条真正入队、没有故障且预测顺序执行，才允许发布后一条。
  // 多条同时入队时，最后一条的预测决定下一次取指地址。
  val accepted = Wire(Vec(p.fetchWidth, Bool()))
  for (lane <- 0 until p.fetchWidth) {
    val word = cache.io.words(lane)
    val packet = queue.io.in(lane)
    val lanePc = pc + (4 * lane).U
    predictor.io.pc(lane) := lanePc
    predictor.io.words(lane) := word.bits
    val fault = Mux(misaligned, FetchFault.align, Mux(outOfRange, FetchFault.range,
      Mux(word.bits.error, FetchFault.bus, FetchFault.none)))
    val failed = fault =/= FetchFault.none
    packet.pc := lanePc
    packet.inst := Mux(failed, 0.U, word.bits.inst)
    packet.history := predictor.io.history(lane)
    packet.next := Mux(failed, lanePc, predictor.io.next(lane))
    packet.fault := fault

    val canPublish = if (lane == 0) active else {
      val previous = lane - 1
      accepted(previous) && queue.io.in(previous).fault === FetchFault.none && !predictor.io.taken(previous)
    }
    accepted(lane) := canPublish && queue.io.space > lane.U && (badAddress || word.valid)
    when(accepted(lane)) {
      nextPc := packet.next
      // 每次故障只入队一次。若来自错误路径，之后的 redirect 会解除阻塞。
      when(failed) { blocked := true.B }
    }
  }
  queue.io.pushCount := PopCount(accepted)

  // redirect 同拍屏蔽旧输出并清空队列，已有回填继续交给 cache 排空。
  when(io.redirect.valid) {
    nextPc := io.redirect.bits
    blocked := false.B
  }
  cache.io.lookupPc := nextPc
}
