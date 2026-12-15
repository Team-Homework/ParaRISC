package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** valid 表示这条指令在本拍实际分派 / 退休。分支也占一个 lane，但可能不写 rd。 */
class RegisterWrite extends Bundle {
  val valid = Bool()
  val writes = Bool()
  val rd = UInt(5.W)

  def writesRd: Bool = valid && writes && rd =/= 0.U
}

class RATUpdate(p: BackendConfig) extends RegisterWrite {
  val tag = new RobTag(p)
}

class RATMapping(p: BackendConfig) extends Bundle {
  val mapped = Bool()
  val tag = new RobTag(p)
}

class RATSource(p: BackendConfig) extends RATMapping(p) {
  // 同组前一条刚分配的生产者尚未执行，不能沿用被复用的 ROB 槽位中的旧结果。
  val intraGroup = Bool()
}

/** 独立 RAT 和联合 Rename 共用的端口。联合模块的退休记录还携带写回数据。 */
class RATPorts[T <: RATUpdate](p: BackendConfig, retireType: T) extends Bundle {
  val dispatch = Input(Vec(p.dispatchWidth, new RATUpdate(p)))
  val retire = Input(Vec(p.commitWidth, retireType))
  val rs = Input(p.sourceRegisters)
  val sources = Output(p.sources(new RATSource(p)))

  // Core 选择空闲槽和分支所在的 lane，每拍最多保存一个检查点。
  val save = Flipped(Valid(new Bundle {
    val slot = UInt(p.checkpointBits.W)
    val lane = UInt(1.W)
  }))
  val restore = Flipped(Valid(UInt(p.checkpointBits.W)))
  val release = Input(UInt(p.checkpoints.W)) // 预测正确的分支释放对应槽
  val checkpointValid = Output(UInt(p.checkpoints.W))
  val flush = Input(Bool()) // 丢弃所有推测状态，例如在退休时重定向
}

/** 完整的寄存器重命名表。参考 tier3.Rename 的组内旁路和分支快照边界。
  * 源操作数查询为组合逻辑。分派写入、退休清理和分支恢复在上升沿生效。
  */
class RAT(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new RATPorts(p, new RATUpdate(p)))

  val table = Reg(Vec(32, new RATMapping(p)))
  val snapshots = Reg(Vec(p.checkpoints, Vec(32, new RATMapping(p))))
  val live = RegInit(0.U(p.checkpoints.W))
  val clear = reset.asBool || io.flush
  val recovering = clear || io.restore.valid
  io.checkpointValid := live

  // 非二次幂深度会留下未使用的 index 编码，尽早暴露上游分配或退休错误。
  if (!isPow2(p.robEntries)) {
    for (d <- io.dispatch) {
      when(!recovering && d.writesRd) { assert(d.tag.index < p.robEntries.U) }
    }
    for (t <- io.retire) {
      when(!clear && t.writesRd) { assert(t.tag.index < p.robEntries.U) }
    }
  }

  // 1. 查表与组内旁路。读上升沿之前的映射。若生产者本拍正退休，操作数通路仍可读到它的 ROB 结果。
  // lane 1 的两个源都可能依赖 lane 0。旁路直接比较 rd，无需等待整张表更新。
  for (lane <- 0 until p.dispatchWidth; operand <- 0 until 2) {
    val rs = io.rs(lane)(operand)
    val current = table(rs)
    val first = io.dispatch(0)
    val bypass = (lane == 1).B && first.writesRd && first.rd === rs
    val source = io.sources(lane)(operand)
    source.mapped := !recovering && rs =/= 0.U && (bypass || current.mapped)
    source.intraGroup := !recovering && bypass
    source.tag := Mux(source.mapped, Mux(bypass, first.tag, current.tag), 0.U.asTypeOf(current.tag))
  }

  // 2. 检查点生命周期。older(c) 记录保存 c 时仍存活的更老分支。槽号可以乱序复用，不能用编号判断年龄。
  // 释放时同步清掉所有快照的对应位，避免新分支继承同一槽位旧分支的年龄。
  val older = Reg(Vec(p.checkpoints, UInt(p.checkpoints.W)))
  val remaining = live & ~io.release
  // 逐槽译码，3 个检查点时编码 3 不会选中任何槽。
  def slotMask(slot: UInt): UInt = VecInit((0 until p.checkpoints).map(c => slot === c.U)).asUInt
  val restoreMask = slotMask(io.restore.bits) & live
  val restoreOlder = Mux1H(restoreMask.asBools, older.toSeq)
  val survivors = Mux(io.restore.valid, remaining & restoreOlder, remaining)
  val saveMask = Mux(io.save.valid && !recovering, slotMask(io.save.bits.slot), 0.U(p.checkpoints.W))

  when(clear) {
    live := 0.U
  }.otherwise {
    live := survivors | saveMask
    when(io.restore.valid) {
      assert(io.restore.bits < p.checkpoints.U && restoreMask.orR, "Restore requires a live checkpoint")
    }.elsewhen(io.save.valid) {
      assert(io.save.bits.slot < p.checkpoints.U && !(remaining & saveMask).orR,
        "Save requires a free checkpoint")
      val accepted = if (p.dispatchWidth == 1) io.dispatch(0).valid else io.dispatch(io.save.bits.lane).valid
      assert(io.save.bits.lane < p.dispatchWidth.U && accepted, "Save requires an accepted branch lane")
    }
  }
  for (c <- 0 until p.checkpoints) {
    older(c) := Mux(saveMask(c), remaining, older(c) & survivors)
  }

  // 3. 每个 rd 单独更新。较老的写者退休时，只能清除仍指向其完整 tag 的映射。
  def retireFrom(rd: Int, entry: RATMapping): RATMapping = {
    val result = WireDefault(entry)
    val retiring = io.retire.map(t =>
      t.writesRd && t.rd === rd.U && t.tag.matches(entry.tag)).reduce(_ || _)
    when(retiring) { result.mapped := false.B }
    result
  }

  def applyWriter(rd: Int, previous: RATMapping, writer: RATUpdate): RATMapping = {
    val result = WireDefault(previous)
    when(writer.writesRd && writer.rd === rd.U) {
      result.mapped := true.B
      result.tag := writer.tag
    }
    result
  }

  // x0 永远没有生产者。其他寄存器先清除退休映射，再按 lane 顺序覆盖，WAW 时年轻者胜出。
  table(0) := 0.U.asTypeOf(new RATMapping(p))
  for (snapshot <- snapshots) snapshot(0) := 0.U.asTypeOf(new RATMapping(p))
  for (rd <- 1 until 32) {
    val retired = retireFrom(rd, table(rd))
    val afterLane = io.dispatch.scanLeft(retired) { (entry, writer) =>
      applyWriter(rd, entry, writer)
    }.tail

    // 快照包含分支自己的链接寄存器写入，排除同组中更年轻的写入。
    val saveValue = Mux(io.save.bits.lane.asBool, afterLane.last, afterLane.head)
    val cleaned = snapshots.zipWithIndex.map { case (snapshot, slot) =>
      val old = retireFrom(rd, snapshot(rd))
      when(saveMask(slot)) {
        snapshot(rd) := saveValue
      }.otherwise {
        snapshot(rd).mapped := old.mapped
      }
      old
    }

    // 全冲刷优先于恢复，恢复优先于分派。恢复与退休同拍时也要看清理后的快照。
    when(clear) {
      table(rd).mapped := false.B
    }.elsewhen(io.restore.valid) {
      table(rd) := Mux1H(restoreMask.asBools, cleaned)
    }.otherwise {
      table(rd) := afterLane.last
    }
  }
}
