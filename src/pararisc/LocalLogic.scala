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

/** 开关掩码 */
class LocalMask(width: Int = 32) extends Module {
  require(width > 0)

  val io = IO(new Bundle {
    val selected = Input(Bool())
    val word = Input(UInt(width.W))
    val value = Output(UInt(width.W))
  })

  io.value := io.word & Fill(width, io.selected)
}

/** 带写使能的寄存器 */
class LocalWord(width: Int = 32) extends Module {
  require(width > 0)

  val io = IO(new Bundle {
    val prepare = Input(Bool())
    val data = Input(UInt(width.W))
    val value = Output(UInt(width.W))
  })

  val value = Reg(UInt(width.W))

  when(io.prepare) {
    value := io.data
  }

  io.value := value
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

/** 用来记录当前rob_head */
class LocalCounter(width: Int = 5) extends LocalLogic {
  require(width > 0)

  val io = IO(new Bundle {
    val step = Input(Bool())
    val clear = Input(Bool())
    val value = Output(UInt(width.W))
  })

  val value = RegInit(0.U(width.W))

  when(io.step) {
    value := value + 1.U
  }

  when(io.clear) {
    value := 0.U
  }

  io.value := value
}

/** 计算base + imm，结果下周期才拿到 */
class LocalAddress extends LocalLogic {
  val io = IO(new Bundle {
    val prepare = Input(Bool())
    val base = Input(UInt(32.W))
    val immediate = Input(UInt(32.W))
    val value = Output(UInt(32.W))
  })

  val value = Reg(UInt(32.W))
  val adder = Module(new Adder32)

  adder.io.a := io.base
  adder.io.b := io.immediate
  adder.io.cin := false.B

  when(io.prepare) {
    value := adder.io.sum
  }

  io.value := value
}

/** ROB 单表项寄存器，监听旁路是否命中，结果下周期才拿到 */
class LocalResultWord(
  index: Int = 0,
  robEntries: Int = 32
) extends LocalLogic {
  require(robEntries > 1)
  require(index >= 0 && index < robEntries)

  val io = IO(new Bundle {
    val completions = Input(Vec(3, new Completion(robEntries)))
    val completed = Output(Bool())
    val value = Output(UInt(32.W))
  })

  val value = Reg(UInt(32.W))

  val match0 = io.completions(0).valid && io.completions(0).rob_id === index.U
  val match1 = io.completions(1).valid && io.completions(1).rob_id === index.U
  val match2 = io.completions(2).valid && io.completions(2).rob_id === index.U

  when(match0) {
    value := io.completions(0).data
  }.elsewhen(match1) {
    value := io.completions(1).data
  }.elsewhen(match2) {
    value := io.completions(2).data
  }

  io.completed := match0 || match1 || match2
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
