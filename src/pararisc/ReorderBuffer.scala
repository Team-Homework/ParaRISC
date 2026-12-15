package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 按分派顺序写入的元数据，Store 必须等到队首授权后才能对外生效。 */
class RobAllocation extends Bundle {
  val pc = UInt(32.W)
  val predictedNext = UInt(32.W)
  val rd = UInt(5.W)
  val writesRd = Bool()
  val isControl = Bool()
  val isStore = Bool()
}

class RobCompletion(p: BackendConfig) extends Completion(p) {
  val actualNext = UInt(32.W)
  val taken = Bool()
}

class RobRetirement(p: BackendConfig) extends RobCompletion(p) {
  val allocation = new RobAllocation
}

/** 环形 ROB。分配、退休只接受从 lane 0 开始的连续前缀，完成可以乱序。
  * 读口和退休观察沿前状态。同拍完成由 writebacks 旁路，下一拍才可退休。
  */
class ReorderBuffer(p: BackendConfig = BackendConfig(), posted: Boolean = false) extends Module {
  val io = IO(new Bundle {
    val allocate = Flipped(Vec(p.dispatchWidth, Decoupled(new RobAllocation)))
    val allocationTag = Output(Vec(p.dispatchWidth, new RobTag(p)))
    val complete = Input(Vec(p.issueWidth, Valid(new RobCompletion(p))))
    val writebacks = Output(p.writebacks)
    val lookup = Input(p.sources(new RobTag(p)))
    val results = Output(p.sources(Valid(UInt(32.W))))
    // 仅当写入不可撤销的 RAM 写队列时启用。MMIO 仍要等待独立完成响应。
    val postable = if (posted) Some(Input(Bool())) else None
    val storeAuthorize = Decoupled(new RobTag(p))
    val storeComplete = Flipped(Valid(new RobTag(p)))
    val retire = Vec(p.commitWidth, Decoupled(new RobRetirement(p)))
    val redirect = Valid(UInt(32.W))
  })

  val depth = p.robEntries
  val head = RegInit(0.U(p.indexBits.W))
  val tail = RegInit(0.U(p.indexBits.W))
  val count = RegInit(0.U(log2Ceil(depth + 1).W))
  val valid = RegInit(VecInit(Seq.fill(depth)(false.B)))
  val done = Reg(Vec(depth, Bool()))
  val allocation = Reg(Vec(depth, new RobAllocation))
  // 完成时比较预测目标。退休级只读一位，避免将 32 位比较和全局 flush 串联。
  val mispredicted = Reg(Vec(depth, Bool()))
  val result = Reg(Vec(depth, new RobCompletion(p)))
  // 重定向时保留各槽位代际。回绕到相同 tag 前上游仍须排空或取消旧工作。
  val generation = RegInit(VecInit(Seq.fill(depth)(0.U(p.generationBits.W))))
  val running = !reset.asBool

  // 一拍前进至多 depth 项，减一次就能回绕，也适用于非二次幂深度。
  def advance(pointer: UInt, steps: UInt): UInt = {
    val sum = pointer +& steps
    Mux(sum >= depth.U, sum - depth.U, sum)(p.indexBits - 1, 0)
  }

  def live(tag: RobTag): Bool = {
    val i = tag.index
    running && i < depth.U && valid(i) && generation(i) === tag.generation
  }

  // 每拍最多授权一条写。若 lane 0 可以退休且不会重定向，lane 1 的
  // 普通 Store 也可在同一个沿进入不可撤销队列。不能跨越旧分支或其他写。
  val authorized = RegInit(false.B)
  val headStore = running && count =/= 0.U && allocation(head).isStore
  def redirects(i: UInt): Bool = mispredicted(i)
  val firstDone = running && count =/= 0.U && done(head) && io.retire(0).ready
  val next = advance(head, 1.U)
  val mayPost = io.postable.getOrElse(false.B)
  val secondStore = if (posted && p.commitWidth == 2) {
    firstDone && !headStore && !redirects(head) && count > 1.U && allocation(next).isStore &&
      io.retire(1).ready && mayPost
  } else false.B
  val storeIndex = Mux(secondStore, next, head)
  io.storeAuthorize.valid := (headStore || secondStore) && !authorized
  io.storeAuthorize.bits.index := storeIndex
  io.storeAuthorize.bits.generation := generation(storeIndex)
  val postedNow = io.storeAuthorize.fire && mayPost
  when(io.storeAuthorize.fire) { authorized := true.B }
  when(headStore && authorized && io.storeComplete.valid &&
      io.storeComplete.bits.matches(io.storeAuthorize.bits)) {
    done(head) := true.B
  }
  when(io.retire(0).fire) { authorized := false.B }

  // 退休重定向只取决于沿前已完成的前缀，消除经由 Store READY 的组合反馈。
  // 当第一条本拍才入写队列，后一条重定向分支留待下一拍单独退休。
  io.redirect.valid := false.B
  io.redirect.bits := 0.U
  var mayRetire = running
  var completedPrefix = running
  for ((lane, i) <- io.retire.zipWithIndex) {
    val slot = advance(head, i.U)
    val redirect = redirects(slot)
    val ready = done(slot) || (postedNow && storeIndex === slot)
    lane.valid := mayRetire && count > i.U && ready && (!redirect || completedPrefix)
    lane.bits.allocation := allocation(slot)
    lane.bits.tag.index := slot
    lane.bits.tag.generation := generation(slot)
    lane.bits.data := result(slot).data
    lane.bits.actualNext := result(slot).actualNext
    lane.bits.taken := result(slot).taken
    when(lane.fire) { valid(slot) := false.B }
    val retiredDone = completedPrefix && count > i.U && done(slot) && lane.ready
    when(retiredDone && redirect) {
      io.redirect.valid := true.B
      io.redirect.bits := result(slot).actualNext
    }
    completedPrefix = retiredDone && !redirect
    mayRetire = lane.fire && !redirect
  }

  // 本拍退休释放的槽位从下一拍可分配，避免与旧结果的最后一次读取冲突。
  var mayAllocate = running && !io.redirect.valid
  for ((lane, i) <- io.allocate.zipWithIndex) {
    val slot = advance(tail, i.U)
    val tag = io.allocationTag(i)
    tag.index := slot
    tag.generation := generation(slot) + 1.U
    lane.ready := mayAllocate && count < (depth - i).U
    when(lane.fire) {
      valid(slot) := true.B
      done(slot) := false.B
      mispredicted(slot) := false.B
      allocation(slot) := lane.bits
      allocation(slot).writesRd := lane.bits.writesRd && lane.bits.rd =/= 0.U && !lane.bits.isStore
      generation(slot) := tag.generation
      result(slot) := 0.U.asTypeOf(result(slot))
    }
    mayAllocate = lane.fire
  }

  // 先过滤冲刷、迟到及重复结果，再广播给分派和 IQ。相同 tag 只接受最小端口号。
  for ((port, i) <- io.complete.zipWithIndex) {
    val tag = port.bits.tag
    val slot = tag.index
    val earlier = io.complete.take(i).map(x => x.valid && x.bits.tag.matches(tag))
    val unique = !earlier.foldLeft(false.B)(_ || _)
    val accept = port.valid && live(tag) && !io.redirect.valid && unique &&
      !done(slot) && !allocation(slot).isStore
    when(accept) {
      result(slot) := port.bits
      mispredicted(slot) := allocation(slot).isControl && allocation(slot).predictedNext =/= port.bits.actualNext
      done(slot) := true.B
    }
    io.writebacks(i).valid := accept && allocation(slot).writesRd
    io.writebacks(i).bits := port.bits
  }

  for (lane <- 0 until p.dispatchWidth; operand <- 0 until 2) {
    val tag = io.lookup(lane)(operand)
    val out = io.results(lane)(operand)
    out.valid := live(tag) && done(tag.index) && allocation(tag.index).writesRd
    out.bits := result(tag.index).data
  }

  val retired = PopCount(io.retire.map(_.fire))
  val allocated = PopCount(io.allocate.map(_.fire))
  val newHead = advance(head, retired)
  head := newHead
  when(io.redirect.valid) {
    valid.foreach(_ := false.B)
    tail := newHead
    count := 0.U
  }.otherwise {
    tail := advance(tail, allocated)
    count := count - retired + allocated
  }
  assert(count <= depth.U)
}
