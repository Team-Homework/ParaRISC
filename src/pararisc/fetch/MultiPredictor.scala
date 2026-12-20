package pararisc.fetch

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** JALR 的索引和标签由源 PC 提供。目标按字对齐，只保存高 30 位。 */
private[fetch] class BtbEntry(indexBits: Int) extends Bundle {
  val tag = UInt((30 - indexBits).W)
  val target = UInt(30.W)
}

/** 每条候选指令独立查表，共享一个分支训练口。JAL 和条件分支
  * 直接使用回填时计算的目标，只有 JALR 需要按 PC 查 BTB。
  */
class MultiPredictor(p: MultiFetchConfig) extends Module {
  val io = IO(new Bundle {
    val pc = Input(Vec(p.fetchWidth, UInt(32.W)))
    val words = Input(Vec(p.fetchWidth, new CachedInstruction))

    // 条件分支的 history 随预测结果进入 ROB，训练时由 train 带回。
    val history = Output(Vec(p.fetchWidth, UInt(2.W)))
    val taken = Output(Vec(p.fetchWidth, Bool()))
    val next = Output(Vec(p.fetchWidth, UInt(32.W)))

    val train = Flipped(Valid(new Training))
  })

  private val bhtBits = log2Ceil(p.bhtEntries)
  private val btbBits = log2Ceil(p.btbEntries)

  // 1. 各表都按字地址索引。直接映射的 BTB 用剩余高位区分落在同一项的 JALR。
  private def btbIndex(pc: UInt): UInt = pc(btbBits + 1, 2)
  private def btbTag(pc: UInt): UInt = pc(31, btbBits + 2)

  // 默认用 PC[7:2] 读取局部历史，再用 Cat(PC[8:2], history) 选择方向计数器。
  // BHT 容量固定时，每增加一位历史，索引就少用一位 PC。关闭历史时只用 PC。
  private def historyIndex(pc: UInt): UInt = pc(log2Ceil(p.historyEntries) + 1, 2)
  private def counterIndex(pc: UInt, history: UInt): UInt = {
    val index = pc(bhtBits - p.historyBits + 1, 2)
    if (p.historyBits == 0) index else Cat(index, history(p.historyBits - 1, 0))
  }

  // 2. 两位饱和计数器复位到 01（弱不跳转）。最高位为 1 时预测跳转。
  val counters = RegInit(VecInit(Seq.fill(p.bhtEntries)(1.U(2.W))))
  val histories = if (p.historyBits == 0) None else
    Some(RegInit(VecInit(Seq.fill(p.historyEntries)(0.U(p.historyBits.W)))))

  // BTB 复位时只清有效位，未训练的项不能提供目标。
  val btbValid = RegInit(VecInit(Seq.fill(p.btbEntries)(false.B)))
  val btb = Reg(Vec(p.btbEntries, new BtbEntry(btbBits)))

  // 3. 各 lane 并行查表。即使本拍训练同一项，查询也要到下一拍才能看到新值。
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

    // JAL 总是跳转，条件分支按计数器选方向。JALR 未命中时先顺序取 PC + 4。
    val taken = jal || (branch && direction) || (jalr && hit)
    val target = Mux(jalr, Cat(entry.target, 0.U(2.W)), word.target)

    io.history(lane) := history
    io.taken(lane) := taken
    io.next(lane) := Mux(taken, target, pc + 4.U)
  }

  // 4. Core 每拍最多送来一条已退休的条件分支或 JALR。错误路径不会参与训练。
  val train = io.train.bits

  when(io.train.valid && train.conditional) {
    // 等待退休期间，同一历史项可能已被更老的分支更新。用取指时的快照定位原计数器。
    val counter = counters(counterIndex(train.pc, train.history))
    when(train.taken && counter =/= 3.U) { counter := counter + 1.U }
    when(!train.taken && counter =/= 0.U) { counter := counter - 1.U }

    // 将真实方向移入表中最新的历史。若用快照移位，可能丢失期间训练的方向。
    histories.foreach { table =>
      val history = table(historyIndex(train.pc))
      history := Cat(history, train.taken)(p.historyBits - 1, 0)
    }
  }

  // 只用 256 MiB RAM 内按字对齐的 JALR 目标更新 BTB，非法目标不会覆盖旧项。
  val validTarget = train.target(31, 28) === 0.U && train.target(1, 0) === 0.U
  when(io.train.valid && !train.conditional && train.taken && validTarget) {
    val i = btbIndex(train.pc)
    btbValid(i) := true.B
    btb(i).tag := btbTag(train.pc)
    btb(i).target := train.target(31, 2)
  }
}
