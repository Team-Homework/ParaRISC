package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

class ExecuteRequest(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val d = new Decoded
  val pc = UInt(32.W)
  val a = UInt(32.W)
  val b = UInt(32.W)
}

class ExecuteResult(p: BackendConfig) extends RobCompletion(p) {
  val addr = UInt(32.W)
}

/** 组合执行。发射控制决定各口是否有效，访存与乘除法还需等待对应单元完成。 */
class Execute(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val in = Input(Vec(p.issueWidth, new ExecuteRequest(p)))
    val out = Output(Vec(p.issueWidth, new ExecuteResult(p)))
  })

  for ((op, result) <- io.in.zip(io.out)) {
    val d = op.d
    val a = Mux(d.pcA, op.pc, op.a)
    val b = Mux(d.immB, d.imm, op.b)
    val sum = Adder32(a, Mux(d.sub, ~b, b), d.sub)
    val shift = b(4, 0)
    // 右移前补一个符号位，逻辑右移与算术右移共享移位器。
    val right = Cat(d.sub && a(31), a).asSInt >> shift
    val alu = MuxLookup(d.fn, sum)(Seq(
      1.U -> (a << shift)(31, 0),
      2.U -> (a.asSInt < b.asSInt).asUInt,
      3.U -> (a < b).asUInt,
      4.U -> (a ^ b),
      5.U -> right(31, 0),
      6.U -> (a | b),
      7.U -> (a & b)
    ))

    // 条件分支用原始寄存器比较。最低位区分 EQ/NE、LT/GE、LTU/GEU。
    val comparison = MuxLookup(d.fn(2, 1), false.B)(Seq(
      0.U -> (op.a === op.b),
      2.U -> (op.a.asSInt < op.b.asSInt),
      3.U -> (op.a < op.b)
    ))
    val branchTaken = d.branch && d.fn(2, 1) =/= 1.U && (comparison ^ d.fn(0))
    val jump = d.jal || d.jalr
    val sequential = op.pc + 4.U
    val target = Adder32(op.pc, d.imm)
    val address = Adder32(op.a, d.imm)

    result.tag := op.tag
    result.data := Mux(jump, sequential, Mux(d.lui, d.imm, alu))
    result.addr := address
    result.taken := jump || branchTaken
    result.actualNext := Mux(!result.taken, sequential, Mux(d.jalr, Cat(address(31, 1), 0.U), target))
  }
}
