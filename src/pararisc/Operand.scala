package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 一条写回广播通道。 */
class Completion(robEntries: Int = 32) extends Bundle {
  require(robEntries > 1)
  private val robIdBits = log2Ceil(robEntries)

  val valid = Bool()
  val rob_id = UInt(robIdBits.W)
  val data = UInt(32.W)
}

/** 分派当拍的源操作数读取与三通道旁路选择。 */
class SourceOperand(robEntries: Int = 32) extends LocalLogic {
  require(robEntries > 1)
  private val robIdBits = log2Ceil(robEntries)

  val io = IO(new Bundle {
    val used = Input(Bool())
    val waiting = Input(Bool())
    val completed = Input(Bool())
    val rob_id = Input(UInt(robIdBits.W))
    val architectural = Input(UInt(32.W))
    val producer = Input(UInt(32.W))
    val completions = Input(Vec(3, new Completion(robEntries)))
    val ready = Output(Bool())
    val data = Output(UInt(32.W))
  })

  // 检查三条写回通道本拍是否广播了目标 rob_id
  val match0 = io.completions(0).valid && io.completions(0).rob_id === io.rob_id
  val match1 = io.completions(1).valid && io.completions(1).rob_id === io.rob_id
  val match2 = io.completions(2).valid && io.completions(2).rob_id === io.rob_id

  // 无需等待、ROB 已完成或本拍命中写回旁路即就绪
  io.ready := !io.waiting || io.completed || match0 || match1 || match2

  // 优先截取本拍写回旁路数据，否则回退到 ROB 保存结果
  val forwarded = WireDefault(io.producer)
  when(match0) {
    forwarded := io.completions(0).data
  }.elsewhen(match1) {
    forwarded := io.completions(1).data
  }.elsewhen(match2) {
    forwarded := io.completions(2).data
  }

  // 未使用或 x0 直接输出 0，无依赖取 ARF中值，有依赖取 ROB/旁路的值
  val selected = Mux(io.waiting, forwarded, io.architectural)
  io.data := Mux(io.used, selected, 0.U)
}

/** 发射队列中单个操作数的等待与三通道旁路唤醒单元。 */
class OperandEntry(robEntries: Int = 32) extends LocalLogic {
  require(robEntries > 1)
  private val robIdBits = log2Ceil(robEntries)

  val io = IO(new Bundle {
    val prepare = Input(Bool())
    val initial_data = Input(UInt(32.W))
    val initial_rob_id = Input(UInt(robIdBits.W))
    val initial_ready = Input(Bool())
    val completions = Input(Vec(3, new Completion(robEntries)))
    val ready = Output(Bool())
    val data = Output(UInt(32.W))
  })

  // 操作数数值、等待目标 rob_id 与寄存器就绪标志
  val value = Reg(UInt(32.W))
  val rob_id = Reg(UInt(robIdBits.W))
  val ready = Reg(Bool())

  // 检查三条写回通道本拍是否命中当前等待的 rob_id
  val match0 = io.completions(0).valid && io.completions(0).rob_id === rob_id
  val match1 = io.completions(1).valid && io.completions(1).rob_id === rob_id
  val match2 = io.completions(2).valid && io.completions(2).rob_id === rob_id
  val matched = match0 || match1 || match2

  // 优先截取本拍命中的写回数据，否则保持寄存器原值
  val forwarded = WireDefault(value)
  when(match0) {
    forwarded := io.completions(0).data
  }.elsewhen(match1) {
    forwarded := io.completions(1).data
  }.elsewhen(match2) {
    forwarded := io.completions(2).data
  }

  // 上升沿更新优先级：唤醒捕获 < 新指令装填
  when(!ready && matched) {
    value := forwarded
    ready := true.B
  }

  when(io.prepare) {
    value := io.initial_data
    rob_id := io.initial_rob_id
    ready := io.initial_ready
  }

  // 未就绪时允许当拍旁路直接唤醒并输出数据；已就绪则锁死输出寄存器值
  io.ready := ready || matched
  io.data := Mux(ready, value, forwarded)
}
