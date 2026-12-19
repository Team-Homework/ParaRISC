package pararisc

import chisel3._
import scala.language.reflectiveCalls

// 写哪个寄存器，写什么值
class ARFUpdate extends RegisterWrite {
  val data = UInt(32.W)
}

// 寄存器堆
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

  // 查询rs的值
  for (lane <- 0 until p.dispatchWidth; operand <- 0 until 2) {
    io.architectural(lane)(operand) := words(io.rs(lane)(operand))
  }
}

// 发给Rename的提交信息
class RenameRetirement(p: BackendConfig) extends RATUpdate(p) {
  val data = UInt(32.W)
}

// 将ARF和RAT打包，做一层转发
class Rename(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val dispatch = Input(Vec(p.dispatchWidth, new RATUpdate(p)))
    val retire = Input(Vec(p.commitWidth, new RenameRetirement(p)))
    val rs = Input(p.sourceRegisters)
    val sources = Output(p.sources(new RATSource(p)))
    val flush = Input(Bool())
    val architectural = Output(p.architecturalValues)
  })
  // 实例化ARF和RAT
  val rat = Module(new RAT(p))
  val arf = Module(new ARF(p))
  rat.io.rs := io.rs
  arf.io.rs := io.rs
  io.sources := rat.io.sources
  io.architectural := arf.io.architectural

  rat.io.retire := io.retire
  arf.io.retire := io.retire

  // 分发给RAT
  rat.io.dispatch := io.dispatch
  rat.io.flush := io.flush
}
