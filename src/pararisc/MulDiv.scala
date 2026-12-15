package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

class MulDivRequest(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val a = UInt(32.W)
  val b = UInt(32.W)
  val fn = UInt(3.W)
}

/** 多个发射口共享一个多周期执行单元。按 funct3 顺序支持
  * MUL、MULH、MULHSU、MULHU、DIV、DIVU、REM、REMU。
  */
class MulDiv(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val req = Flipped(Decoupled(new MulDivRequest(p)))
    val rsp = Valid(new Completion(p))
    val kill = Input(Bool())
    val activeTag = Output(new RobTag(p))
  })

  // 乘法：idle -> mulSum -> mulFinish -> idle
  // 除法：idle -> divide (32 拍) -> divFinish -> idle
  val idle :: mulSum :: mulFinish :: divide :: divFinish :: Nil = Enum(5)
  val state = RegInit(idle)
  val tag = Reg(new RobTag(p))
  val fn = Reg(UInt(3.W))

  // 乘法数据寄存器
  val low = Reg(UInt(32.W))
  val high = Reg(UInt(32.W))
  val cross0 = Reg(UInt(32.W))
  val cross1 = Reg(UInt(32.W))
  val correction = Reg(UInt(32.W))
  val product = Reg(UInt(64.W))

  // 除法数据寄存器
  val quotient = Reg(UInt(32.W))
  val divisor = Reg(UInt(32.W))
  val rem = Reg(UInt(32.W))
  val count = Reg(UInt(5.W))
  val qnegative = Reg(Bool())
  val rnegative = Reg(Bool())

  // DIV 和 REM 共享一次试除。乘法不覆盖 quotient/rem，故只需保存输入和符号类型。
  // 新试除在开始时撤销旧命中，完成时才发布，kill 不会留下部分商。
  val cached = RegInit(false.B)
  val dividendKey = Reg(UInt(32.W))
  val divisorKey = Reg(UInt(32.W))
  val unsignedKey = Reg(Bool())

  // 恢复与完成同拍时也不能广播被撤销的结果。
  val cancel = reset.asBool || io.kill
  val finished = state === mulFinish || state === divFinish
  io.req.ready := state === idle && !cancel
  io.activeTag := tag
  io.rsp.valid := finished && !cancel
  io.rsp.bits.tag := tag

  val a = io.req.bits.a
  val b = io.req.bits.b
  val requestFn = io.req.bits.fn

  val reuse = cached && dividendKey === a && divisorKey === b && unsignedKey === requestFn(0)
  when(state === divFinish && !cancel) { cached := true.B }
  when(io.req.fire) {
    tag := io.req.bits.tag
    fn := requestFn

    // idle -> mulSum || divide
    when(!requestFn(2)) {
      // 乘法第一周期：计算四个无符号部分积和符号修正项
      low := a(15, 0) * b(15, 0)
      high := a(31, 16) * b(31, 16)
      cross0 := a(31, 16) * b(15, 0)
      cross1 := a(15, 0) * b(31, 16)
      correction := Mux(
        a(31) && (requestFn === 1.U || requestFn === 2.U), b, 0.U(32.W)
      ) + Mux(b(31) && requestFn === 1.U, a, 0.U(32.W))
      state := mulSum
    }.elsewhen(reuse) {
      state := divFinish
    }.otherwise {
      cached := false.B
      dividendKey := a
      divisorKey := b
      unsignedKey := requestFn(0)
      // 除法第一周期：转成无符号绝对值，并保存商和余数的最终符号
      val signed = !requestFn(0)
      val an = signed && a(31)
      val bn = signed && b(31)

      quotient := Mux(an, (~a) + 1.U, a)
      divisor := Mux(bn, (~b) + 1.U, b)
      rem := 0.U
      count := 0.U
      // 除数为 0 时 b.orR 为 0，保证全 1 的商不会被取反
      qnegative := (an ^ bn) && b.orR
      rnegative := an
      state := divide
    }
  }

  // mulSum -> mulFinish
  when(state === mulSum) {
    // 用 +& 保留交叉项相加的进位，再左移对齐
    product := Cat(high, low) + ((cross0 +& cross1) << 16)
    state := mulFinish
  }

  // divide -> divide || divFinish
  when(state === divide) {
    // 余数左移并拉入被除数最高位，够减则减除数并商 1
    val shifted = Cat(rem, quotient(31))
    val extendedDivisor = Cat(0.U(1.W), divisor)
    val ge = shifted >= extendedDivisor
    rem := Mux(ge, shifted - extendedDivisor, shifted)(31, 0)
    quotient := Cat(quotient(30, 0), ge)
    count := count + 1.U

    when(count === 31.U) {
      state := divFinish
    }
  }

  when(finished || io.kill) { state := idle }

  // 按当前完成状态与 fn 选择最终输出，并完成符号修正
  val mulData = Mux(fn === 0.U, product(31, 0), product(63, 32) - correction)

  // 除法符号修正，最终输出结果
  val divQuotient = Mux(qnegative, (~quotient) + 1.U, quotient)
  val divRemainder = Mux(rnegative, (~rem) + 1.U, rem)
  val divData = Mux(fn(1), divRemainder, divQuotient)
  io.rsp.bits.data := Mux(state === mulFinish, mulData, divData)
}
