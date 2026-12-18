package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

// 发给寄存器的指令
class RegisterWrite extends Bundle {
  val valid = Bool() // 这条有没有效
  val writes = Bool() // 是否要写寄存器
  val rd = UInt(5.W) // 写哪个

  def writesRd: Bool = valid && writes && rd =/= 0.U
}

// 写寄存器的时候发给RAT的，RAT需要知道被写的寄存器是被哪个rob_tag写了，因为可能之后又给这rd添加了依赖，所以不一定能消除掉，需要rob_tag匹配
class RATUpdate(p: BackendConfig) extends RegisterWrite {
  val tag = new RobTag(p)
}

// RAT 对于每个寄存器存的映射
class RATMapping(p: BackendConfig) extends Bundle {
  val mapped = Bool() // 是否有依赖
  val tag = new RobTag(p) // 依赖哪个rob_tag
}

class RATSource(p: BackendConfig) extends RATMapping(p) {
  // 同一周期ROB可能会需要为两条指令lane0, lane1建立依赖，如果后一条指令依赖前一条，那么分派的时候是查不到的
  // 所以我们需要就是告诉分派lane1的操作数是有组内依赖的，不要查旧的依赖，然后去ROB里面找
  val intraGroup = Bool()
}

/** 独立 RAT 和联合 Rename 共用的端口。联合模块的退休记录还携带写回数据。 */
class RATPorts[T <: RATUpdate](p: BackendConfig, retireType: T) extends Bundle {
  val dispatch = Input(Vec(p.dispatchWidth, new RATUpdate(p)))
  val retire = Input(Vec(p.commitWidth, retireType))
  val rs = Input(p.sourceRegisters)
  val sources = Output(p.sources(new RATSource(p))) // 每一条指令的两个操作数各会有一个返回的source，如果有操作数intraGroup = true，就代表有组内旁路，也就是知道依赖前一个的rob_tag
                                                    // 不过就是前一个的intraGroup一定是false，这个综合的时候会被优化掉，其实无所谓
  val flush = Input(Bool()) // 丢弃所有推测状态，例如在退休时重定向
}

/** 完整的寄存器重命名表，支持双路分派的组内旁路与退休清理。
  * 源操作数查询为组合逻辑；分派写入、退休清理和全局冲刷在上升沿生效。
  */
class RAT(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new RATPorts(p, new RATUpdate(p)))

  val table = Reg(Vec(32, new RATMapping(p)))
  val clear = reset.asBool || io.flush

  // 非二次幂深度会留下未使用的 index 编码，尽早暴露上游分配或退休错误。
  if (!isPow2(p.robEntries)) {
    for (d <- io.dispatch) {
      when(!clear && d.writesRd) { assert(d.tag.index < p.robEntries.U) }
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
    source.mapped := !clear && rs =/= 0.U && (bypass || current.mapped)
    source.intraGroup := !clear && bypass
    source.tag := Mux(source.mapped, Mux(bypass, first.tag, current.tag), 0.U.asTypeOf(current.tag))
  }

  // 2. 每个 rd 单独更新。较老的写者退休时，只能清除仍指向其完整 tag 的映射。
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
  for (rd <- 1 until 32) {
    val retired = retireFrom(rd, table(rd))
    val afterLane = io.dispatch.scanLeft(retired) { (entry, writer) =>
      applyWriter(rd, entry, writer)
    }.tail

    // 全局冲刷时清空所有推测映射；否则按程序顺序更新分派结果。
    when(clear) {
      table(rd).mapped := false.B
    }.otherwise {
      table(rd) := afterLane.last
    }
  }
}
