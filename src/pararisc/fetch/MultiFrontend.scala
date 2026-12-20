package pararisc.fetch

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** I-Cache 返回指令后，各 lane 并行预测，按程序顺序将可接收的指令写入 FetchQueue。
  * 本拍入队的最后一条指令给出下一次查找地址，后端重定向优先。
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

  // 误预测分支退休时可以同时训练和重定向。冲刷队列不影响本拍的训练。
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

    // accepted 表示本条实际入队。只有 sequential 为真，下一条才有资格入队。
    accepted(lane) := enabled && queue.io.space > lane.U && available
    sequential(lane) := accepted(lane) && packet.fault === FetchFault.none && !predictor.io.taken(lane)
  }

  queue.io.pushCount := PopCount(accepted)

  // 4. 从高编号 lane 开始找最后一条入队指令。整组停顿时重读当前 PC。
  // 例如 lane 0 顺序执行、lane 1 预测跳转。若本拍只能入队一条，下次仍取 PC + 4 处的 lane 1 指令。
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
