package pararisc.fetch

import chisel3._
import chisel3.util._

class MemReq extends Bundle {
  val addr = UInt(32.W)
  val data = UInt(32.W)
  val mask = UInt(4.W)
  val write = Bool()
}

class MemRsp extends Bundle {
  val data = UInt(32.W)
  val error = Bool()
}

class MemPort extends Bundle {
  val req = Decoupled(new MemReq)
  val rsp = Flipped(Decoupled(new MemRsp))
}

/** The course supplies both the behavioral model and the counted SRAM Liberty. */
class Sram(depth: Int, width: Int = 32, granularity: Int = 8)
  extends BlackBox(Map(
    "DEPTH" -> depth,
    "WIDTH" -> width,
    "WRITE_GRANULARITY" -> granularity
  )) {
  override def desiredName = "sram_fakeram"

  val io = IO(new Bundle {
    val clk = Input(Clock())
    val en = Input(Bool())
    val we = Input(Bool())
    val wmask = Input(UInt((width / granularity).W))
    val addr = Input(UInt(log2Ceil(depth).W))
    val wdata = Input(UInt(width.W))
    val rdata = Output(UInt(width.W))
  })
}

/** 后端每次消费完整的预测结果。故障包与普通指令保持相同的顺序。 */
class MultiFetchPacket extends Bundle {
  val pc = UInt(32.W)
  val inst = UInt(32.W)
  val next = UInt(32.W)
  val history = UInt(2.W)
  val fault = UInt(4.W)
}

/** 条件分支训练方向表，JALR 训练目标表。每拍最多更新一条。 */
class Training extends Bundle {
  val pc = UInt(32.W)
  val target = UInt(32.W)
  val taken = Bool()
  val conditional = Bool()
  val history = UInt(2.W)
}
