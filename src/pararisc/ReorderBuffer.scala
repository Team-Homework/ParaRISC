package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** ROB 项的身份。`index` 定位槽位，`generation` 在每次分配该槽位时递增，
  * 用于区分复用前后的指令并过滤延迟到达的旧完成事件。
  */
class RobTag(entries: Int, generationBits: Int) extends Bundle {
  val index = UInt(log2Ceil(entries).W)
  val generation = UInt(generationBits.W)
}

/** 分配握手时写入 ROB 的指令元数据。
  * `predictedNext` 用于控制流指令退休时检查预测，`writesRd` 和 `rd` 描述目的寄存器，
  * `isStore` 标记需要经过 LSQ 写入授权和完成确认的指令。
  */
class RobAllocation extends Bundle {
  val pc = UInt(32.W)
  val predictedNext = UInt(32.W)
  val rd = UInt(5.W)
  val writesRd = Bool()
  val isControl = Bool()
  val isStore = Bool()
}

/** 非 Store 指令的完成事件，由 `tag` 指定要更新的 ROB 项。
  * `result` 是执行或 Load 的结果，`actualNext` 和 `taken` 供控制流指令退休时使用。
  */
class RobCompletion(entries: Int, generationBits: Int) extends Bundle {
  val tag = new RobTag(entries, generationBits)
  val result = UInt(32.W)
  val actualNext = UInt(32.W)
  val taken = Bool()
}

/** 队首指令已完成时提供的退休信息，退休握手后该项出队。
  * `allocation.writesRd` 指示是否使用 `result` 更新架构寄存器，
  * `actualNext` 和 `taken` 对控制流指令有意义。
  */
class RobRetirement(entries: Int, generationBits: Int) extends Bundle {
  val tag = new RobTag(entries, generationBits)
  val allocation = new RobAllocation
  val result = UInt(32.W)
  val actualNext = UInt(32.W)
  val taken = Bool()
}

/** 每拍最多分配和退休各一项的 ROB。完成事件按 tag 写回，只有已完成的队首项可以退休。
  * 普通完成最早在分配后的下一拍到达。Store 到达队首才向 LSQ 授权，授权握手后的下一拍
  * 起可以接收对应的完成确认。控制流指令退休时若实际下一 PC 与预测不同，则同拍重定向、
  * 阻止新分配，并在该时钟沿清除所有年轻项。
  */
class ReorderBuffer(entries: Int, generationBits: Int = 8) extends Module {
  require(entries >= 2)
  require(generationBits >= 1)

  val io = IO(new Bundle {
    val allocate = Flipped(Decoupled(new RobAllocation))
    val allocationTag = Output(new RobTag(entries, generationBits))
    val complete = Flipped(Valid(new RobCompletion(entries, generationBits)))
    val storeAuthorize = Decoupled(new RobTag(entries, generationBits))
    val storeComplete = Flipped(Valid(new RobTag(entries, generationBits)))
    val retire = Decoupled(new RobRetirement(entries, generationBits))
    val redirect = Valid(UInt(32.W))
  })

  val indexBits = log2Ceil(entries)
  val head = RegInit(0.U(indexBits.W))
  val tail = RegInit(0.U(indexBits.W))
  val count = RegInit(0.U(log2Ceil(entries + 1).W))
  val valid = RegInit(VecInit(Seq.fill(entries)(false.B)))
  val completed = Reg(Vec(entries, Bool()))
  val allocation = Reg(Vec(entries, new RobAllocation))
  val result = Reg(Vec(entries, UInt(32.W)))
  val actualNext = Reg(Vec(entries, UInt(32.W)))
  val taken = Reg(Vec(entries, Bool()))

  // Generations survive redirects. A producer must drain or cancel its work
  // before the same slot wraps its finite generation counter.
  val generation = RegInit(VecInit(Seq.fill(entries)(0.U(generationBits.W))))
  val storeAuthorized = RegInit(false.B)

  /** 环形指针前进一项，到达最后一个槽位后回到 0，也适用于非二次幂深度。 */
  def advance(index: UInt): UInt = Mux(index === (entries - 1).U, 0.U, index + 1.U)

  io.allocationTag.index := tail
  io.allocationTag.generation := generation(tail) + 1.U

  val headValid = count =/= 0.U
  val headAllocation = allocation(head)
  val headStore = headValid && headAllocation.isStore
  val headTag = Wire(new RobTag(entries, generationBits))
  headTag.index := head
  headTag.generation := generation(head)
  io.storeAuthorize.valid := headStore && !storeAuthorized
  io.storeAuthorize.bits := headTag

  io.retire.valid := headValid && completed(head)
  io.retire.bits.tag := headTag
  io.retire.bits.allocation := headAllocation
  io.retire.bits.result := result(head)
  io.retire.bits.actualNext := actualNext(head)
  io.retire.bits.taken := taken(head)

  io.redirect.valid := io.retire.fire && headAllocation.isControl &&
    headAllocation.predictedNext =/= actualNext(head)
  io.redirect.bits := actualNext(head)
  io.allocate.ready := count =/= entries.U && !io.redirect.valid

  when(io.storeAuthorize.fire) {
    storeAuthorized := true.B
  }
  when(io.storeComplete.valid && headStore && storeAuthorized &&
      io.storeComplete.bits.index === head && io.storeComplete.bits.generation === generation(head)) {
    completed(head) := true.B
  }

  when(io.complete.valid && !io.redirect.valid) {
    val completion = io.complete.bits
    for(i <- 0 until entries) {
      when(completion.tag.index === i.U && completion.tag.generation === generation(i) &&
          valid(i) && !completed(i) && !allocation(i).isStore) {
        completed(i) := true.B
        result(i) := completion.result
        actualNext(i) := completion.actualNext
        taken(i) := completion.taken
      }
    }
  }

  when(io.retire.fire) {
    valid(head) := false.B
    head := advance(head)
    storeAuthorized := false.B
  }
  when(io.allocate.fire) {
    valid(tail) := true.B
    completed(tail) := false.B
    allocation(tail) := io.allocate.bits
    allocation(tail).writesRd := io.allocate.bits.writesRd &&
      io.allocate.bits.rd =/= 0.U && !io.allocate.bits.isStore
    result(tail) := 0.U
    actualNext(tail) := 0.U
    taken(tail) := false.B
    generation(tail) := io.allocationTag.generation
    tail := advance(tail)
  }
  when(io.allocate.fire =/= io.retire.fire) {
    count := Mux(io.allocate.fire, count + 1.U, count - 1.U)
  }

  when(io.redirect.valid) {
    valid.foreach(_ := false.B)
    tail := advance(head)
    count := 0.U
  }
}
