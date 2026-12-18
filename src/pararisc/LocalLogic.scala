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

// 单个寄存器（时序逻辑），每周期监听所有提交指令，若有写此寄存器则写入
class LocalArchWord(index: Int = 1, commitWidth: Int = 2) extends LocalLogic {
  require(index >= 1 && index < 32)
  require(Set(1, 2)(commitWidth))

  val io = IO(new Bundle {
    val retire = Input(Vec(commitWidth, new ARFUpdate))
    val value = Output(UInt(32.W))
  })

  val value = RegInit(0.U(32.W))

  // 监听有无写入，若有两个写入者，后者会覆盖前者
  for (writer <- io.retire) {
    when(writer.writesRd && writer.rd === index.U) {
      value := writer.data
    }
  }

  io.value := value
}

// 组合逻辑，将输入的结果按照指令要求扩展，得到最终结果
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
