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
class Multiplier(robEntries: Int = 32) extends Module {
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

  // 第一周期算四个部分乘积 cur: idle, next: mulSum
  // 第二周期合并部分积生成product cur: mulSum, next: mulFinish
  // 第三周期完成高半修正，并输出结果 cur: mulFinish, next: idle
  val idle :: mulSum :: mulFinish :: Nil = Enum(3)
  val state = RegInit(idle)
  val rob_id = Reg(UInt(robIdBits.W))
  val fn = Reg(UInt(3.W))

  val low = Reg(UInt(32.W))
  val high = Reg(UInt(32.W))
  val cross0 = Reg(UInt(32.W))
  val cross1 = Reg(UInt(32.W))
  val correction = Reg(UInt(32.W))
  val product = Reg(UInt(64.W))

  // 只有cur == idle且是乘法时才能接受req
  io.req.ready := state === idle && !io.req.bits.fn(2)
  io.active_rob_id := rob_id
  // 只有cur == mulFinish才能输出合法结果
  io.rsp.valid := state === mulFinish
  io.rsp.bits.rob_id := rob_id
  // cur == mulFinish 时根据fn选取高半和低半
  io.rsp.bits.data := Mux(fn === 0.U, product(31, 0), product(63, 32) - correction)

  val a = io.req.bits.a
  val b = io.req.bits.b
  val requestFn = io.req.bits.fn

  // 合法传入，此时 cur == idle，第一周期部分
  when(io.req.valid && io.req.ready) {
    rob_id := io.req.bits.rob_id
    fn := requestFn
    low := a(15, 0) * b(15, 0)
    high := a(31, 16) * b(31, 16)
    cross0 := a(31, 16) * b(15, 0)
    cross1 := a(15, 0) * b(31, 16)

    // 计算correction
    correction := Mux(
      a(31) && (requestFn === 1.U || requestFn === 2.U), b, 0.U(32.W)
    ) + Mux(b(31) && requestFn === 1.U, a, 0.U(32.W))
    state := mulSum
  }

  when(state === mulSum) {
    // 交叉项先扩宽一位，用+&保留相加的进位，再左移对齐
    product := Cat(high, low) + ((Cat(0.U(1.W), cross0) +& cross1) << 16)
    state := mulFinish
  }

  when(state === mulFinish) {
    state := idle
  }

  // 取消则更新状态为 idle, 如果cur = mulFinish，结果以及发出，需要core那里舍弃
  when(io.kill) {
    state := idle
  }
}
