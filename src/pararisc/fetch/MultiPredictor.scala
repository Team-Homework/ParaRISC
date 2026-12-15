package pararisc.fetch

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** JALR 的索引和标签由源 PC 提供。目标按字对齐，只保存高 30 位。 */
private[fetch] class BtbEntry(indexBits: Int) extends Bundle {
  val tag = UInt((30 - indexBits).W)
  val target = UInt(30.W)
}

/** 每条候选指令独立查表，共享一个分支训练口。与 tier3 一样，JAL 和条件分支
  * 直接使用回填时计算的目标，只有 JALR 需要按 PC 查 BTB。
  */
class MultiPredictor(p: MultiFetchConfig) extends Module {
  val io = IO(new Bundle {
    val pc = Input(Vec(p.fetchWidth, UInt(32.W)))
    val words = Input(Vec(p.fetchWidth, new CachedInstruction))
    val history = Output(Vec(p.fetchWidth, UInt(2.W)))
    val taken = Output(Vec(p.fetchWidth, Bool()))
    val next = Output(Vec(p.fetchWidth, UInt(32.W)))
    val train = Flipped(Valid(new Training))
  })

  private val bhtBits = log2Ceil(p.bhtEntries)
  private val btbBits = log2Ceil(p.btbEntries)
  private def btbIndex(pc: UInt): UInt = pc(btbBits + 1, 2)
  private def btbTag(pc: UInt): UInt = pc(31, btbBits + 2)
  private def historyIndex(pc: UInt): UInt = pc(log2Ceil(p.historyEntries) + 1, 2)
  private def counterIndex(pc: UInt, history: UInt): UInt = {
    val index = pc(bhtBits - p.historyBits + 1, 2)
    if (p.historyBits == 0) index else Cat(index, history(p.historyBits - 1, 0))
  }

  val counters = RegInit(VecInit(Seq.fill(p.bhtEntries)(1.U(2.W)))) // 弱不跳转
  val histories = if (p.historyBits == 0) None else
    Some(RegInit(VecInit(Seq.fill(p.historyEntries)(0.U(p.historyBits.W)))))
  val btbValid = RegInit(VecInit(Seq.fill(p.btbEntries)(false.B)))
  val btb = Reg(Vec(p.btbEntries, new BtbEntry(btbBits)))

  // 查询沿前状态。条件分支查两位计数器，JAL 无条件跳转，JALR 仅在 BTB 命中时跳转。
  for ((pc, lane) <- io.pc.zipWithIndex) {
    val word = io.words(lane)
    val opcode = word.inst(6, 0)
    val branch = opcode === "h63".U
    val jal = opcode === "h6f".U
    val jalr = opcode === "h67".U

    val history = histories.map(_(historyIndex(pc))).getOrElse(0.U)
    val direction = counters(counterIndex(pc, history))(1)
    val index = btbIndex(pc)
    val entry = btb(index)
    val hit = btbValid(index) && entry.tag === btbTag(pc)
    val taken = jal || (branch && direction) || (jalr && hit)
    val target = Mux(jalr, Cat(entry.target, 0.U(2.W)), word.target)
    io.history(lane) := history
    io.taken(lane) := taken
    io.next(lane) := Mux(taken, target, pc + 4.U)
  }

  // 退休时用预测包里的历史找到原计数器，再把真实结果移入当前历史。
  val train = io.train.bits
  when(io.train.valid && train.conditional) {
    val counter = counters(counterIndex(train.pc, train.history))
    when(train.taken && counter =/= 3.U) { counter := counter + 1.U }
    when(!train.taken && counter =/= 0.U) { counter := counter - 1.U }
    histories.foreach { table =>
      val history = table(historyIndex(train.pc))
      history := Cat(history, train.taken)(p.historyBits - 1, 0)
    }
  }
  // 后端仅需训练条件分支与 JALR。无效的间接目标不能覆盖上一次的合法预测。
  val validTarget = train.target(31, 28) === 0.U && train.target(1, 0) === 0.U
  when(io.train.valid && !train.conditional && train.taken && validTarget) {
    val i = btbIndex(train.pc)
    btbValid(i) := true.B
    btb(i).tag := btbTag(train.pc)
    btb(i).target := train.target(31, 2)
  }
}
