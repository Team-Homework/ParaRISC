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

  // MUL 系列经过 mulSum 再返回。DIV/REM 未命中要试除 32 拍，命中直接进入 divFinish。
  val idle :: mulSum :: mulFinish :: divide :: divFinish :: Nil = Enum(5)
  val state = RegInit(idle)
  val tag = Reg(new RobTag(p))
  val fn = Reg(UInt(3.W))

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

  val isDivision = requestFn(2)
  val unsigned = requestFn(0) // 仅对 DIV/REM 系列有效
  when(io.req.fire) {
    tag := io.req.bits.tag
    fn := requestFn
  }

  // 1. 乘法。锁存四个 16×16 无符号部分积，下一拍求和。符号只影响高半部分。
  val low = Reg(UInt(32.W))
  val high = Reg(UInt(32.W))
  val cross0 = Reg(UInt(32.W))
  val cross1 = Reg(UInt(32.W))
  val correction = Reg(UInt(32.W))
  val product = Reg(UInt(64.W))
  when(io.req.fire && !isDivision) {
    low := a(15, 0) * b(15, 0)
    high := a(31, 16) * b(31, 16)
    cross0 := a(31, 16) * b(15, 0)
    cross1 := a(15, 0) * b(31, 16)
    // MULH 的两个输入都有符号，MULHSU 只有 a 有符号。
    val signedA = requestFn === 1.U || requestFn === 2.U
    val signedB = requestFn === 1.U
    correction := Mux(signedA && a(31), b, 0.U) + Mux(signedB && b(31), a, 0.U)
    state := mulSum
  }
  when(state === mulSum) {
    product := Cat(high, low) + ((cross0 +& cross1) << 16)
    state := mulFinish
  }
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
  when(io.req.fire && isDivision) {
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

  // 3. 只在结果状态广播一拍。kill 优先于上述所有状态转移。
  io.rsp.bits.data := Mux(state === mulFinish, mulData, divData)
  when(finished || io.kill) { state := idle }
}
