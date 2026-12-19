package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

// decode之后的结果
class Decoded extends Bundle {
  val rd = UInt(5.W)
  val rs1 = UInt(5.W)
  val rs2 = UInt(5.W)
  val use1 = Bool()
  val use2 = Bool()
  val writes = Bool()
  val imm = UInt(32.W)
  val fn = UInt(3.W) // 运算类型
  val sub = Bool()
  val pcA = Bool()
  val immB = Bool()
  val lui = Bool()
  val branch = Bool()
  val jal = Bool()
  val jalr = Bool()
  val load = Bool()
  val store = Bool()
  val muldiv = Bool()
  val illegal = Bool()
}

// decoder, 输入一个inst, 输出译码之后的结果，一周期译码数和分派数一样，这里是2
class Decoder(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val inst = Input(Vec(p.dispatchWidth, UInt(32.W)))
    val d = Output(Vec(p.dispatchWidth, new Decoded))
  })

  for ((inst, d) <- io.inst.zip(io.d)) {
    // 先清空控制信号，默认标记为非法。
    d := 0.U.asTypeOf(d)
    d.rd := inst(11, 7)
    d.rs1 := inst(19, 15)
    d.rs2 := inst(24, 20)
    d.fn := inst(14, 12)
    d.imm := Util.sext(inst(31, 20))
    d.illegal := true.B

    switch(inst(6, 0)) {
      is("h37".U) { // LUI：加载高位立即数
        d.lui := true.B
        d.imm := Cat(inst(31, 12), 0.U(12.W))
        d.writes := true.B
        d.illegal := false.B
      }
      is("h17".U) { // AUIPC：PC 加立即数
        d.pcA := true.B
        d.immB := true.B
        d.fn := 0.U // 固定走加法器
        d.imm := Cat(inst(31, 12), 0.U(12.W))
        d.writes := true.B
        d.illegal := false.B
      }
      is("h6f".U) { // JAL：直接跳转
        d.jal := true.B
        d.imm := Util.jumpOffset(inst)
        d.writes := true.B
        d.illegal := false.B
      }
      is("h67".U) { // JALR：寄存器地址跳转（仅 fn=0 合法）
        d.jalr := true.B
        d.use1 := true.B
        d.writes := true.B
        d.illegal := inst(14, 12) =/= 0.U
      }
      is("h63".U) { // 条件分支：fn 0=BEQ, 1=BNE, 4=BLT, 5=BGE, 6=BLTU, 7=BGEU（2/3 非法）
        d.branch := true.B
        d.use1 := true.B
        d.use2 := true.B
        d.imm := Util.branchOffset(inst)
        d.illegal := inst(14, 13) === 1.U
      }
      is("h03".U) { // 读内存：fn 0=LB, 1=LH, 2=LW, 4=LBU, 5=LHU（3/6/7 非法）
        d.load := true.B
        d.use1 := true.B
        d.writes := true.B
        d.illegal := inst(14, 12) === 3.U || inst(14, 12) >= 6.U
      }
      is("h23".U) { // 写内存：fn 0=SB, 1=SH, 2=SW（>2 非法）
        d.store := true.B
        d.use1 := true.B
        d.use2 := true.B
        d.imm := Util.sext(Cat(inst(31, 25), inst(11, 7)))
        d.illegal := inst(14, 12) > 2.U
      }
      is("h13".U) { // 寄存器与立即数运算：fn 0=ADDI, 1=SLLI, 2=SLTI, 3=SLTIU, 4=XORI, 5=SRLI/SRAI(inst(30)), 6=ORI, 7=ANDI
        d.use1 := true.B
        d.immB := true.B
        d.writes := true.B
        d.sub := inst(30) && inst(14, 12) === 5.U
        d.illegal := false.B
      }
      is("h33".U) { // 寄存器运算（muldiv=0: 0=ADD/SUB, 1=SLL, 2=SLT, 3=SLTU, 4=XOR, 5=SRL/SRA, 6=OR, 7=AND；
                    //            muldiv=1: 0=MUL, 1=MULH, 2=MULHSU, 3=MULHU, 4=DIV, 5=DIVU, 6=REM, 7=REMU）
        d.use1 := true.B
        d.use2 := true.B
        d.writes := true.B
        d.sub := inst(30)
        d.muldiv := inst(31, 25) === 1.U
        d.illegal := false.B
      }
      is("h0f".U) { // 当前按空操作处理
        d.illegal := false.B
      }
    }
  }
}
