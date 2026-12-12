package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

// fn  指令     含义
// 000 MUL      乘积低 32 位
// 001 MULH     有符号 × 有符号，取高 32 位
// 010 MULHSU   有符号 × 无符号，取高 32 位
// 011 MULHU    无符号 × 无符号，取高 32 位
// 100 DIV      有符号除法，取商
// 101 DIVU     无符号除法，取商
// 110 REM      有符号除法，取余数
// 111 REMU     无符号除法，取余数
class MulDiv(robEntries: Int = 32) extends Module {
  require(robEntries > 1)
  private val robIdBits = log2Ceil(robEntries)

  val io = IO(new Bundle {
    val req = new Bundle {
      val ready = Output(Bool())
      val valid = Input(Bool())
      val bits = new Bundle {
        val rob_id = Input(UInt(robIdBits.W))
        val a = Input(UInt(32.W))
        val b = Input(UInt(32.W))
        val fn = Input(UInt(3.W))
      }
    }
    val rsp = new Bundle {
      val valid = Output(Bool())
      val bits = new Bundle {
        val rob_id = Output(UInt(robIdBits.W))
        val data = Output(UInt(32.W))
      }
    }
    val kill = Input(Bool())
    val active_rob_id = Output(UInt(robIdBits.W))
  })

  // 乘法：idle -> mulSum -> mulFinish -> idle
  // 除法：idle -> divide (32 拍) -> divFinish -> idle
  val idle :: mulSum :: mulFinish :: divide :: divFinish :: Nil = Enum(5)
  val state = RegInit(idle)
  val rob_id = Reg(UInt(robIdBits.W))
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
  val count = Reg(UInt(6.W))
  val qnegative = Reg(Bool())
  val rnegative = Reg(Bool())

  // 空闲时可接收乘法或除法请求
  io.req.ready := state === idle
  io.active_rob_id := rob_id
  // 乘法或除法到达完成拍时输出有效结果
  io.rsp.valid := state === mulFinish || state === divFinish
  io.rsp.bits.rob_id := rob_id


  val a = io.req.bits.a
  val b = io.req.bits.b
  val requestFn = io.req.bits.fn

  // core发指令合法，按 fn(2) 分派到乘法或除法路径
  when(io.req.valid && io.req.ready) {
    rob_id := io.req.bits.rob_id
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
    }.otherwise {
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
    // 交叉项先扩宽一位，用 +& 保留相加的进位，再左移对齐
    product := Cat(high, low) + ((Cat(0.U(1.W), cross0) +& cross1) << 16)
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

  when(state === mulFinish || state === divFinish) {
    state := idle
  }

  // 取消优先更新状态为 idle；若与完成拍重合，结果仍输出，由 Core 按恢复边界丢弃
  when(io.kill) {
    state := idle
  }  
  
  // 按当前完成状态与 fn 选择最终输出，并完成符号修正
  val mulData = Mux(fn === 0.U, product(31, 0), product(63, 32) - correction)
  
  // 除法符号修正，最终输出结果
  val divQuotient = Mux(qnegative, (~quotient) + 1.U, quotient)
  val divRemainder = Mux(rnegative, (~rem) + 1.U, rem)
  val divData = Mux(fn(1), divRemainder, divQuotient)
  io.rsp.bits.data := Mux(state === mulFinish, mulData, divData)
}
