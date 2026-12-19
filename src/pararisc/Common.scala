package pararisc

import chisel3._
import chisel3.util._

// 各种参数
case class BackendConfig(
    dispatchWidth: Int = 2, // 一周期分发多少条指令
    commitWidth: Int = 2, // 一周期提交多少条指令
    robEntries: Int = 32, // ROB大小
    generationBits: Int = 8, // ROB 每格 generation上限
    issueWidth: Int = 3, // 一周期发射多少条指令
    iqEntries: Int = 10 // Issue Queue大小
) {
  require(Set(1, 2)(dispatchWidth), "dispatchWidth must be 1 or 2")
  require(Set(1, 2)(commitWidth), "commitWidth must be 1 or 2")
  require(issueWidth >= 1 && issueWidth <= 3, "issueWidth must be in 1..3")
  require(robEntries >= 2 && generationBits >= 1 && iqEntries >= 2)
  val indexBits = log2Ceil(robEntries)

  // sources(T) 能构造一个 2 * 2 二维数组，如用于一次分派里两个lane分别各有两个监听寄存器 rs1, rs2
  def sources[T <: Data](gen: => T) = Vec(dispatchWidth, Vec(2, gen))
  def sourceRegisters = sources(UInt(5.W)) // lane0 (rs1, rs2), lane1 (rs1, rs2)
  def architecturalValues = sources(UInt(32.W)) // 从ARF查出来的2个指令的 * 2个寄存器值
  def writebacks = Vec(issueWidth, Valid(new Completion(this))) // 三条写回口
}

// ROBTag由index和generation构成，当一格重新生效，其generation会加一
// 这样可以保证flush之后rob不会受之前的错误指令影响
class RobTag(p: BackendConfig) extends Bundle {
  val index = UInt(p.indexBits.W)
  val generation = UInt(p.generationBits.W)

  def matches(other: RobTag): Bool = index === other.index && generation === other.generation
}

// 广播写回, (tag, data)
class Completion(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val data = UInt(32.W)
}

object Util {
  // 有符号扩展
  def sext(x: UInt, width: Int = 32): UInt =
    Cat(Fill(width - x.getWidth, x(x.getWidth - 1)), x)

  // 拼出JAL的offset
  def jumpOffset(inst: UInt): UInt =
    sext(Cat(inst(31), inst(19, 12), inst(20), inst(30, 21), 0.U(1.W)))
  // 拼出Branch的offset
  def branchOffset(inst: UInt): UInt =
    sext(Cat(inst(31), inst(7), inst(30, 25), inst(11, 8), 0.U(1.W)))
}
