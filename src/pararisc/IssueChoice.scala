package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 从发射队列中按选出最老的发射 */
class IssueChoice(
  width: Int = 16,
  entries: Int = 8
) extends LocalLogic {
  require(width > 0)
  require(entries > 1)

  val io = IO(new Bundle {
    val allowed = Input(UInt(entries.W))
    val readyA = Input(UInt(entries.W))
    val readyB = Input(UInt(entries.W))
    val older = Input(Vec(entries, UInt(entries.W)))
    val words = Input(Vec(entries, UInt(width.W)))
    val fallback = Input(UInt(width.W))
    val value = Output(UInt(width.W))
  })

  // 结构允许与双操作数就绪则允许发射
  val eligible = io.allowed & io.readyA & io.readyB

  // 挑出没有更老合格者的槽位
  val picked = VecInit((0 until entries).map(i =>
    eligible(i) && !(io.older(i) & eligible).orR
  ))

  // 有可发射的输出对应word，否则输出兜底值
  val selected = Mux1H(picked, io.words)
  io.value := Mux(eligible.orR, selected, io.fallback)
}
