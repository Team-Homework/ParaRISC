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

/** 完整的寄存器重命名表，支持双路分派的组内旁路与退休清理。 源操作数查询为组合逻辑；分派写入、退休清理和全局冲刷在上升沿生效。
  */
class RAT(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val dispatch = Input(Vec(p.dispatchWidth, new RATUpdate(p))) // 接受2条分派
    val retire = Input(Vec(p.commitWidth, new RATUpdate(p))) // 接受2条提交
    val rs = Input(p.sourceRegisters) // lane0 (rs1, rs2), lane1 (rs1, rs2)
    val sources = Output(p.sources(new RATSource(p))) // 每一条指令的两个操作数各会有一个返回的source，如果有操作数intraGroup = true，就代表有组内旁路，也就是知道依赖前一个的rob_tag
    // 不过就是前一个的intraGroup一定是false，这个综合的时候会被优化掉，其实无所谓
    val flush = Input(Bool()) // 分支预测错误直接全冲刷
  })

  // 存储的32个寄存器的映射
  val table = Reg(Vec(32, new RATMapping(p)))
  // 本周期是否冲刷
  val clear = reset.asBool || io.flush

  // 1. 遍历2 * 2共4个源寄存器rs1, rs2，考虑存储的依赖和组内旁路
  for (lane <- 0 until p.dispatchWidth; operand <- 0 until 2) {
    val rs = io.rs(lane)(operand)
    val current = table(rs)
    val first = io.dispatch(0)
    val bypass = (lane == 1).B && first.writesRd && first.rd === rs // 组内旁路：第二条指令的源寄存器是否被第一条指令写了
    val source = io.sources(lane)(operand)
    source.mapped := !clear && rs =/= 0.U && (bypass || current.mapped)
    source.intraGroup := !clear && bypass
    source.tag := Mux(source.mapped, Mux(bypass, first.tag, current.tag), 0.U.asTypeOf(current.tag))
  }

  // 2. 更新每个寄存器的依赖，如果flush就清空，否则根据分派建立依赖，也根据提交消除依赖
  table(0) := 0.U.asTypeOf(new RATMapping(p)) // x0恒为0
  for (rd <- 1 until 32) {
    when(clear) { // flush
      table(rd).mapped := false.B
    }.otherwise {
      val retiring = io.retire.map(t => t.writesRd && t.rd === rd.U && t.tag.matches(table(rd).tag)).reduce(_ || _)
      // 提交rd和rob_tag依赖相同，则消除此依赖
      when(retiring) {
        table(rd).mapped := false.B
      }
      for (w <- io.dispatch) {
        when(w.writesRd && w.rd === rd.U) {
          table(rd).mapped := true.B
          table(rd).tag := w.tag
        }
      }
    }
  }
}
