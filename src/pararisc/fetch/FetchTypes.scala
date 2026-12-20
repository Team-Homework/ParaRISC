package pararisc.fetch

import chisel3._
import chisel3.util._

/** 定义了整个前端和访存系统中的数据结构、通信接口以及底层存储器接口 */

class MemReq extends Bundle { //cache 到 bus 的请求，32 位地址、32 位数据、4 位字节掩码、读写方向
  val addr = UInt(32.W)
  val data = UInt(32.W)
  val mask = UInt(4.W) // 4 位字节掩码，1 表示对应字节有效
  val write = Bool() // true 表示写，false 表示读
}

class MemRsp extends Bundle { //bus 到 cache 的响应，32 位数据、错误标志
  val data = UInt(32.W)
  val error = Bool()
}

class MemPort extends Bundle { //cache 与 bus 之间的接口，包含请求和响应两个方向
  val req = Decoupled(new MemReq)
  val rsp = Flipped(Decoupled(new MemRsp))
}

/** The course supplies both the behavioral model and the counted SRAM Liberty. */
class Sram(depth: Int, width: Int = 32, granularity: Int = 8)  //封装课程提供的 SRAM 存储器
  extends BlackBox(Map(
    "DEPTH" -> depth,  //存储多少个字
    "WIDTH" -> width, //每个字多少位bit
    "WRITE_GRANULARITY" -> granularity  //每个写掩码控制多少 bit
  )) {
  override def desiredName = "sram_fakeram"

  val io = IO(new Bundle {
    val clk = Input(Clock())
    val en = Input(Bool()) //SRAM访问使能
    val we = Input(Bool()) //写使能，0 读，1 写
    val wmask = Input(UInt((width / granularity).W))  //局部写使能
    val addr = Input(UInt(log2Ceil(depth).W))  //SRAM 内部存储字索引
    val wdata = Input(UInt(width.W))
    val rdata = Output(UInt(width.W))
  })
}

/** 后端每次消费完整的预测结果。故障包与普通指令保持相同的顺序。 */
class MultiFetchPacket extends Bundle { //前端发送给后端的指令包
  val pc = UInt(32.W)
  val inst = UInt(32.W)
  val next = UInt(32.W)
  val history = UInt(2.W)
  val fault = UInt(4.W)
}

/** 条件分支训练方向表，JALR 训练目标表。每拍最多更新一条。 */
class Training extends Bundle {  //后端发送给前端的分支预测训练信息
  val pc = UInt(32.W)
  val target = UInt(32.W)
  val taken = Bool()
  val conditional = Bool()
  val history = UInt(2.W)
}
