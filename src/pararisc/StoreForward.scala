package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 对齐字中的若干有效字节。合并时，较年轻写入的字节优先。 */
class StoreBytes extends Bundle {
  val data = UInt(32.W)
  val mask = UInt(4.W)

  def overlay(old: UInt): UInt =
    Cat((0 until 4).reverse.map(i => Mux(mask(i), data(8*i+7, 8*i), old(8*i+7, 8*i))))
}

class WriteWord extends StoreBytes {
  val addr = UInt(32.W)
}

/** 环形队列按字节前递。有效范围分为 [head, end) 和回绕后的 [0, head)。
  * 后一段更新，每段编号最大的命中项更新。避免逐对比较所有槽位的年龄。
  */
class StoreForward(depth: Int) extends Module {
  val io = IO(new Bundle {
    val live = Input(UInt(depth.W))
    val head = Input(UInt(log2Ceil(depth).W))
    val rows = Input(Vec(depth, new WriteWord))
    val addr = Input(UInt(32.W))
    val bytes = Output(new StoreBytes)
  })

  val same = VecInit(io.rows.map(_.addr(31, 2) === io.addr(31, 2))).asUInt & io.live
  val wrapped = VecInit((0 until depth).map(i => i.U < io.head)).asUInt
  val lanes = Wire(Vec(4, UInt(8.W)))
  val mask = Wire(Vec(4, Bool()))
  for (b <- 0 until 4) {
    val hits = same & VecInit(io.rows.map(_.mask(b))).asUInt
    val newer = hits & wrapped
    val selected = Reverse(PriorityEncoderOH(Reverse(Mux(newer.orR, newer, hits))))
    lanes(b) := Mux1H(selected, io.rows.map(_.data(8*b+7, 8*b)))
    mask(b) := hits.orR
  }
  io.bytes.data := lanes.asUInt
  io.bytes.mask := mask.asUInt
}
