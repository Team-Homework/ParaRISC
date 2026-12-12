package pararisc

import chisel3._
import chisel3.util._

/** 同一组参数驱动分派、依赖跟踪、发射、完成和退休。宽度 1 也走相同的数据通路。 */
case class BackendConfig(
    dispatchWidth: Int = 2,
    commitWidth: Int = 2,
    robEntries: Int = 32,
    generationBits: Int = 8,
    checkpoints: Int = 3,
    issueWidth: Int = 3,
    iqEntries: Int = 8
) {
  require(Set(1, 2)(dispatchWidth), "dispatchWidth must be 1 or 2")
  require(Set(1, 2)(commitWidth), "commitWidth must be 1 or 2")
  require(issueWidth >= 1 && issueWidth <= 3, "issueWidth must be in 1..3")
  require(robEntries >= 2 && generationBits >= 1 && iqEntries >= 2)
  require(checkpoints >= 1 && checkpoints <= robEntries)
  val indexBits = log2Ceil(robEntries)
  val checkpointBits = log2Ceil(checkpoints) max 1

  // 每个分派 lane 都有 rs1、rs2。各模块用相同的顺序索引地址、依赖和值。
  def sources[T <: Data](gen: => T) = Vec(dispatchWidth, Vec(2, gen))
  def sourceRegisters = sources(UInt(5.W))
  def architecturalValues = sources(UInt(32.W))
  def writebacks = Vec(issueWidth, Valid(new Completion(this)))
}

/** 槽位复用时递增 generation。所有返回结果必须带原始 tag，不能用当前代际补齐。 */
class RobTag(p: BackendConfig) extends Bundle {
  val index = UInt(p.indexBits.W)
  val generation = UInt(p.generationBits.W)

  def matches(other: RobTag): Bool = index === other.index && generation === other.generation
}

/** 执行结果。ROB 只广播当前仍然有效、需要写寄存器的结果。 */
class Completion(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val data = UInt(32.W)
}

object Util {
  def sext(x: UInt, width: Int = 32): UInt =
    Cat(Fill(width - x.getWidth, x(x.getWidth - 1)), x)

  // I-Cache 回填预计算目标与后端译码共享相同的立即数拼接规则。
  def jumpOffset(inst: UInt): UInt =
    sext(Cat(inst(31), inst(19, 12), inst(20), inst(30, 21), 0.U(1.W)))

  def branchOffset(inst: UInt): UInt =
    sext(Cat(inst(31), inst(7), inst(30, 25), inst(11, 8), 0.U(1.W)))
}
