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
    val reqValid = Input(Bool())
    val reqReady = Output(Bool())
    val req = Input(new MulDivRequest(p))
    val rspValid = Output(Bool())
    val rsp = Output(new Completion(p))
    val kill = Input(Bool())
    val activeTag = Output(new RobTag(p))
  })

  // 内部状态
  val idle :: mulSum :: mulFinish :: divide :: divFinish :: Nil = Enum(5)
  val state = RegInit(idle)
  val tag = Reg(new RobTag(p))
  val fn = Reg(UInt(3.W))

  // 恢复与完成同拍时也不能广播被撤销的结果。
  val cancel = reset.asBool || io.kill
  val finished = state === mulFinish || state === divFinish
  io.reqReady := state === idle && !cancel // 前一拍算完，这一拍发ready
  io.activeTag := tag
  io.rspValid := finished && !cancel // 结果状态且不flush，可以输出
  io.rsp.tag := tag

  val reqFire = io.reqValid && io.reqReady // 在这周期握手成功
  val a = io.req.a
  val b = io.req.b
  val requestFn = io.req.fn

  val isDivision = requestFn(2)
  val unsigned = requestFn(0) // 仅对 DIV/REM 系列有效
  // 握手成功要存下rob_tag和fn，无论乘除法
  when(reqFire) {
    tag := io.req.tag
    fn := requestFn
  }

  // 乘法
  val low = Reg(UInt(32.W))
  val high = Reg(UInt(32.W))
  val cross0 = Reg(UInt(32.W))
  val cross1 = Reg(UInt(32.W))
  val correction = Reg(UInt(32.W))
  val product = Reg(UInt(64.W))
  // 握手成功且是乘法，说明当周期是乘法第一步
  when(reqFire && !isDivision) {
    low := a(15, 0) * b(15, 0)
    high := a(31, 16) * b(31, 16)
    cross0 := a(31, 16) * b(15, 0)
    cross1 := a(15, 0) * b(31, 16)
    // MULH 的两个输入都有符号，MULHSU 只有 a 有符号
    val signedA = requestFn === 1.U || requestFn === 2.U
    val signedB = requestFn === 1.U
    correction := Mux(signedA && a(31), b, 0.U) + Mux(signedB && b(31), a, 0.U) // 修正项，根据a,b高位是否是1
    state := mulSum // 下一步是将乘积相加
  }
  // 此周期是做乘法结果相加
  when(state === mulSum) {
    product := Cat(high, low) + ((cross0 +& cross1) << 16)
    state := mulFinish
  }
  // 做修正
  val mulData = Mux(fn === 0.U, product(31, 0), product(63, 32) - correction)

  // 2. 除法。试除运算始终使用绝对值。输入与输出共用相同的 32 位补码规则。
  def negateIf(x: UInt, negative: Bool): UInt = Mux(negative, (~x) + 1.U, x)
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

  val reuse = cached && dividendKey === a && divisorKey === b && unsignedKey === unsigned
  when(state === divFinish && !cancel) { cached := true.B }
  when(reqFire && isDivision) {
    when(reuse) {
      state := divFinish
    }.otherwise {
      cached := false.B
      dividendKey := a
      divisorKey := b
      unsignedKey := unsigned
      val negativeA = !unsigned && a(31)
      val negativeB = !unsigned && b(31)
      quotient := negateIf(a, negativeA)
      divisor := negateIf(b, negativeB)
      rem := 0.U
      count := 0.U
      // 除零时商为全 1，不能取反。余数的符号始终随被除数。
      qnegative := (negativeA ^ negativeB) && b.orR
      rnegative := negativeA
      state := divide
    }
  }

  // 每拍移入被除数的一位，并将本次试减结果作为商的最低位。
  when(state === divide) {
    val shifted = Cat(rem, quotient(31))
    val extendedDivisor = Cat(0.U(1.W), divisor)
    val ge = shifted >= extendedDivisor
    rem := Mux(ge, shifted - extendedDivisor, shifted)(31, 0)
    quotient := Cat(quotient(30, 0), ge)
    count := count + 1.U
    when(count === 31.U) { state := divFinish }
  }
  val divData = Mux(fn(1), negateIf(rem, rnegative), negateIf(quotient, qnegative))

  // 结果状态将结果放入completion
  io.rsp.data := Mux(state === mulFinish, mulData, divData)
  when(finished || io.kill) { state := idle }
}
