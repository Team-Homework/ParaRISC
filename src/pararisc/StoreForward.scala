package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 对齐字中的若干有效字节。合并时，较年轻写入的字节优先。 */
class StoreBytes extends Bundle {
  val data = UInt(32.W)
  val mask = UInt(4.W)

  def byteAt(i: Int): UInt = data(8 * i + 7, 8 * i)

  // 小端字的第 0 个字节在最低位。掩码为零的字节保留旧值。
  def overlay(old: UInt): UInt = {
    val previous = old.asTypeOf(Vec(4, UInt(8.W)))
    VecInit((0 until 4).map(i => Mux(mask(i), byteAt(i), previous(i)))).asUInt
  }
}

class WriteWord extends StoreBytes {
  val addr = UInt(32.W)
}

/** 按字节选择最近的旧写。多个 SB / SH 可以共同提供同一个 LW 所需的字节。
  * 调用方用 live 排除无效、未执行或比该 Load 年轻的写。
  */
class StoreForward(depth: Int) extends Module {
  val io = IO(new Bundle {
    val live = Input(UInt(depth.W))
    val head = Input(UInt(log2Ceil(depth).W))
    val rows = Input(Vec(depth, new WriteWord))
    val addr = Input(UInt(32.W))
    val bytes = Output(new StoreBytes)
  })

  val sameWord = VecInit(io.rows.map(_.addr(31, 2) === io.addr(31, 2))).asUInt & io.live
  val wrapped = VecInit((0 until depth).map(i => i.U < io.head)).asUInt
  // head 是最老的项。回绕后 [0, head) 内的写更晚，每段内编号最大的命中项优先。
  def youngest(hits: UInt): UInt = {
    val afterWrap = hits & wrapped
    val segment = Mux(afterWrap.orR, afterWrap, hits)
    Reverse(PriorityEncoderOH(Reverse(segment)))
  }

  val lanes = Wire(Vec(4, UInt(8.W)))
  val mask = Wire(Vec(4, Bool()))
  for (i <- 0 until 4) {
    val hits = sameWord & VecInit(io.rows.map(_.mask(i))).asUInt
    lanes(i) := Mux1H(youngest(hits), io.rows.map(_.byteAt(i)))
    mask(i) := hits.orR
  }
  io.bytes.data := lanes.asUInt
  io.bytes.mask := mask.asUInt
}
