package pararisc

import chisel3._
import chisel3.util._
import chisel3.experimental.annotate
import scala.language.reflectiveCalls

/** 综合时保留模块边界。 */
abstract class LocalLogic extends Module {
  private val owner = this

  annotate(owner)(Seq(
    firrtl.AttributeAnnotation(owner.toNamed, "keep_hierarchy = 1")
  ))
}

/** 单个已提交架构寄存器。x0 由 ARF 直接接零，只为 x1 至 x31 实例化。 */
class LocalArchWord(index: Int = 1, commitWidth: Int = 2) extends LocalLogic {
  require(index >= 1 && index < 32)
  require(Set(1, 2)(commitWidth))

  val io = IO(new Bundle {
    val retire = Input(Vec(commitWidth, new ARFUpdate))
    val value = Output(UInt(32.W))
  })

  val value = RegInit(0.U(32.W))

  // 按程序顺序连接写口。两路都命中本行时，Chisel 后连接优先，保留年轻指令的值。
  for (writer <- io.retire) {
    when(writer.writesRd && writer.rd === index.U) {
      value := writer.data
    }
  }

  io.value := value
}

/** 将读取的 32 位整字按地址偏移对齐并完成字节/半字扩展 */
class LocalLoadValue extends LocalLogic {
  val io = IO(new Bundle {
    val word = Input(UInt(32.W))
    val offset = Input(UInt(2.W))
    val fn = Input(UInt(3.W))
    val value = Output(UInt(32.W))
  })

  val shifted = io.word >> Cat(io.offset, 0.U(3.W))

  io.value := MuxLookup(io.fn, shifted)(Seq(
    0.U -> Util.sext(shifted(7, 0)),
    1.U -> Util.sext(shifted(15, 0)),
    4.U -> Cat(0.U(24.W), shifted(7, 0)),
    5.U -> Cat(0.U(16.W), shifted(15, 0))
  ))
}
