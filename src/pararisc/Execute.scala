package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

// 执行需求发送结构体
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

// 3发射，执行3条指令
class Execute(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val in = Input(Vec(p.issueWidth, new ExecuteRequest(p)))
    val out = Output(Vec(p.issueWidth, new ExecuteResult(p)))
  })
  // 遍历每一条发射的指令，硬件上三条并行
  for ((op, result) <- io.in.zip(io.out)) {
    val d = op.d
    val a = Mux(d.pcA, op.pc, op.a)
    val b = Mux(d.immB, d.imm, op.b)
    val sum = Adder32(a, Mux(d.sub, ~b, b), d.sub) // 加减法
    val shift = b(4, 0)
    // 右移前补一个符号位，逻辑右移与算术右移共享移位器。
    val right = Cat(d.sub && a(31), a).asSInt >> shift
    // ALU 运算（默认 fn=0: ADD/SUB/ADDI/AUIPC，sub=1 时做减法）
    val alu = MuxLookup(d.fn, sum)(Seq(
      1.U -> (a << shift)(31, 0),            // SLL / SLLI（逻辑左移）
      2.U -> (a.asSInt < b.asSInt).asUInt,   // SLT / SLTI（有符号小于）
      3.U -> (a < b).asUInt,                 // SLTU / SLTIU（无符号小于）
      4.U -> (a ^ b),                        // XOR / XORI（按位异或）
      5.U -> right(31, 0),                   // SRL / SRLI / SRA / SRAI（sub=1 算术右移）
      6.U -> (a | b),                        // OR / ORI（按位或）
      7.U -> (a & b)                         // AND / ANDI（按位与）
    ))

    // 条件分支判断（fn=2/3 为非法编码，默认 false）
    val eq = op.a === op.b
    val lt = op.a.asSInt < op.b.asSInt
    val ltu = op.a < op.b
    val comparison = MuxLookup(d.fn, false.B)(Seq(
      0.U -> eq,   // BEQ
      1.U -> !eq,  // BNE
      4.U -> lt,   // BLT（有符号）
      5.U -> !lt,  // BGE（有符号）
      6.U -> ltu,  // BLTU（无符号）
      7.U -> !ltu  // BGEU（无符号）
    ))
    val branchTaken = d.branch && comparison
    val jump = d.jal || d.jalr
    val sequential = op.pc + 4.U
    val target = Adder32(op.pc, d.imm)
    val address = Adder32(op.a, d.imm)

    result.tag := op.tag
    result.data := Mux(jump, sequential, Mux(d.lui, d.imm, alu)) // jump要将pc + 4写进寄存器
    result.addr := address
    result.taken := jump || branchTaken
    result.actualNext := Mux(!result.taken, sequential, Mux(d.jalr, Cat(address(31, 1), 0.U), target)) // jalr需要跳到rs1 + imm(最后一位变0), 其他的跳转都是跳到pc + imm
  }
}
