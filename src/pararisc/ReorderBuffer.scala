package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

class RobTag(entries: Int, generationBits: Int) extends Bundle {
  val index = UInt(log2Ceil(entries).W)
  val generation = UInt(generationBits.W)
}

class RobAllocation extends Bundle {
  val pc = UInt(32.W)
  val predictedNext = UInt(32.W)
  val rd = UInt(5.W)
  val writesRd = Bool()
  val isControl = Bool()
  val isStore = Bool()
}

class RobCompletion(entries: Int, generationBits: Int) extends Bundle {
  val tag = new RobTag(entries, generationBits)
  val result = UInt(32.W)
  val actualNext = UInt(32.W)
  val taken = Bool()
}

class RobRetirement(entries: Int, generationBits: Int) extends Bundle {
  val tag = new RobTag(entries, generationBits)
  val allocation = new RobAllocation
  val result = UInt(32.W)
  val actualNext = UInt(32.W)
  val taken = Bool()
}

/** Single-allocation, single-retirement ROB with out-of-order completion.
  * Stores request authorization at the head and retire after LSQ completion.
  * A mispredicted control instruction redirects when it retires.
  * Completion can arrive from the cycle after allocation (or store authorization).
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
