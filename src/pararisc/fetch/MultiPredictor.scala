package pararisc.fetch

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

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
  private def historyIndex(pc: UInt): UInt = pc(log2Ceil(p.historyEntries) + 1, 2)
  private def counterIndex(pc: UInt, history: UInt): UInt = {
    val index = pc(bhtBits - p.historyBits + 1, 2)
    if (p.historyBits == 0) index else Cat(index, history(p.historyBits - 1, 0))
  }

  val counters = RegInit(VecInit(Seq.fill(p.bhtEntries)(1.U(2.W)))) // 弱不跳转
  val histories = if (p.historyBits == 0) None else
    Some(RegInit(VecInit(Seq.fill(p.historyEntries)(0.U(p.historyBits.W)))))
  val valid = RegInit(VecInit(Seq.fill(p.btbEntries)(false.B)))
  val tags = Reg(Vec(p.btbEntries, UInt((30 - btbBits).W)))
  val targets = Reg(Vec(p.btbEntries, UInt(30.W)))

  for (lane <- 0 until p.fetchWidth) {
    val pc = io.pc(lane)
    val opcode = io.words(lane).inst(6, 0)
    val index = pc(btbBits + 1, 2)
    val hit = valid(index) && tags(index) === pc(31, btbBits + 2)
    val history = histories.map(_(historyIndex(pc))).getOrElse(0.U)
    val direction = counters(counterIndex(pc, history))(1)
    val indirect = opcode === "h67".U
    val taken = opcode === "h6f".U || (opcode === "h63".U && direction) || (indirect && hit)
    val target = Mux(indirect, Cat(targets(index), 0.U(2.W)), io.words(lane).target)
    io.history(lane) := history
    io.taken(lane) := taken
    io.next(lane) := Mux(taken, target, pc + 4.U)
  }

  val t = io.train.bits
  when(io.train.valid && t.conditional) {
    // 更新当初预测时查的计数器。训练到达时，同一 PC 的历史可能已经变过。
    val i = counterIndex(t.pc, t.history)
    val old = counters(i)
    when(t.taken && old =/= 3.U) { counters(i) := old + 1.U }
    when(!t.taken && old =/= 0.U) { counters(i) := old - 1.U }
    histories.foreach { table =>
      val h = historyIndex(t.pc)
      table(h) := Cat(table(h), t.taken)(p.historyBits - 1, 0)
    }
  }
  // 后端仅需训练条件分支与 JALR。无效的间接目标不能覆盖上一次的合法预测。
  when(io.train.valid && !t.conditional && t.taken &&
      t.target(31, 28) === 0.U && t.target(1, 0) === 0.U) {
    val i = t.pc(btbBits + 1, 2)
    valid(i) := true.B
    tags(i) := t.pc(31, btbBits + 2)
    targets(i) := t.target(31, 2)
  }
}
