package pararisc

import chisel3._
import scala.language.reflectiveCalls

/** ARF 只需要退休授权、目的寄存器和提交值，ROB tag 由 RAT 使用。 */
class ARFUpdate extends RegisterWrite {
  val data = UInt(32.W)
}

/** 已提交的 RV32 架构寄存器堆。组合读、同步写，不接分支恢复信号。
  * 读写同址时，上升沿前看到旧值，沿后看到退休值。
  */
class ARF(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val retire = Input(Vec(p.commitWidth, new ARFUpdate))
    val rs = Input(p.sourceRegisters)
    val architectural = Output(p.architecturalValues)
  })

  val words = Wire(Vec(32, UInt(32.W)))
  words(0) := 0.U
  for (r <- 1 until 32) {
    val row = Module(new LocalArchWord(r, p.commitWidth))
    row.io.retire := io.retire
    words(r) := row.io.value
  }

  for (lane <- 0 until p.dispatchWidth; operand <- 0 until 2) {
    io.architectural(lane)(operand) := words(io.rs(lane)(operand))
  }
}

/** 一条实际退休的指令只产生一个事件。tag 用于解除依赖，data 用于更新架构值。 */
class RenameRetirement(p: BackendConfig) extends RATUpdate(p) {
  val data = UInt(32.W)
}

/** 重命名阶段并行查询 RAT 与 ARF。两个输出的 lane 和源编号完全对应。
  * mapped 时由下游选择 ROB / 写回数据，intraGroup 时必须等待同组生产者。
  */
class Rename(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val dispatch = Input(Vec(p.dispatchWidth, new RATUpdate(p)))
    val retire = Input(Vec(p.commitWidth, new RenameRetirement(p)))
    val rs = Input(p.sourceRegisters)
    val sources = Output(p.sources(new RATSource(p)))
    val flush = Input(Bool())
    val architectural = Output(p.architecturalValues)
  })

  val rat = Module(new RAT(p))
  val arf = Module(new ARF(p))
  rat.io.rs := io.rs
  arf.io.rs := io.rs
  io.sources := rat.io.sources
  io.architectural := arf.io.architectural

  // 两个子模块从同一退休记录按字段取值，避免两张表分别判断是否退休。
  rat.io.retire := io.retire
  arf.io.retire := io.retire

  // 恢复只影响推测映射。即使本拍冲刷，较老指令的合法退休仍要写入 ARF。
  rat.io.dispatch := io.dispatch
  rat.io.flush := io.flush
}
