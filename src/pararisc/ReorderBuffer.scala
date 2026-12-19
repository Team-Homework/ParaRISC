package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 按分派顺序写入的元数据，Store 必须位于可退休的连续前缀并获得授权后才能对外生效。 */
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
    val allocateValid = Input(Vec(p.dispatchWidth, Bool()))
    val allocateReady = Output(Vec(p.dispatchWidth, Bool()))
    val allocate = Input(Vec(p.dispatchWidth, new RobAllocation))
    val allocationTag = Output(Vec(p.dispatchWidth, new RobTag(p)))
    val complete = Input(Vec(p.issueWidth, Valid(new RobCompletion(p))))
    val writebacks = Output(p.writebacks)
    val lookup = Input(p.sources(new RobTag(p)))
    val results = Output(p.sources(Valid(UInt(32.W))))
    // 仅当写入不可撤销的 RAM 写队列时启用。MMIO 仍要等待独立完成响应。
    val postable = if (posted) Some(Input(Bool())) else None
    val storeAuthorizeValid = Output(Bool())
    val storeAuthorizeReady = Input(Bool())
    val storeAuthorize = Output(new RobTag(p))
    val storeCompleteValid = Input(Bool())
    val storeComplete = Input(new RobTag(p))
    val retireValid = Output(Vec(p.commitWidth, Bool()))
    val retireReady = Input(Vec(p.commitWidth, Bool()))
    val retire = Output(Vec(p.commitWidth, new RobRetirement(p)))
    val redirectValid = Output(Bool())
    val redirectTarget = Output(UInt(32.W))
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

  // 1. Store 授权。每拍至多一笔，通常来自队首。仅在双退休且写可缓冲时，
  // 已完成的非 Store 可以和紧随其后的普通写同拍退休，误预测分支禁止此旁路。
  val authorized = RegInit(false.B)
  val headValid = running && count =/= 0.U
  val headStore = headValid && allocation(head).isStore
  val mayPost = io.postable.getOrElse(false.B)
  val next = advance(head, 1.U)
  val secondStore = if (posted && p.commitWidth == 2) {
    val firstCanRetire = headValid && done(head) && io.retireReady(0)
    val safeToPass = firstCanRetire && !headStore && !mispredicted(head)
    safeToPass && count > 1.U && allocation(next).isStore && io.retireReady(1) && mayPost
  } else false.B

  val storeIndex = Mux(secondStore, next, head)
  io.storeAuthorizeValid := (headStore || secondStore) && !authorized
  io.storeAuthorize.index := storeIndex
  io.storeAuthorize.generation := generation(storeIndex)
  val authorizeFire = io.storeAuthorizeValid && io.storeAuthorizeReady
  val postedNow = authorizeFire && mayPost

  // 同拍授权并退休时，下拍的队首仍需重新授权。严格写只接受已授权队首的确认。
  val retireFire = VecInit((0 until p.commitWidth).map(i => io.retireValid(i) && io.retireReady(i)))
  when(retireFire(0)) {
    authorized := false.B
  }.elsewhen(authorizeFire) {
    authorized := true.B
  }
  val confirmed = io.storeCompleteValid && io.storeComplete.matches(io.storeAuthorize)
  when(headStore && authorized && confirmed) { done(head) := true.B }

  // 2. 按序退休。两个前缀只在本拍新入队的写上有区别：
  // 此写可立即退休，但其后的误预测要等下一拍，避免 Store ready 与全局 flush 形成组合环。
  io.redirectValid := false.B
  io.redirectTarget := 0.U
  var mayRetire = running
  var completedPrefix = running
  for (i <- 0 until p.commitWidth) {
    val slot = advance(head, i.U)
    val present = count > i.U
    val redirect = mispredicted(slot)
    val completed = done(slot) || (postedNow && storeIndex === slot)
    io.retireValid(i) := mayRetire && present && completed && (!redirect || completedPrefix)
    io.retire(i).allocation := allocation(slot)
    io.retire(i).tag.index := slot
    io.retire(i).tag.generation := generation(slot)
    io.retire(i).data := result(slot).data
    io.retire(i).actualNext := result(slot).actualNext
    io.retire(i).taken := result(slot).taken
    when(retireFire(i)) { valid(slot) := false.B }

    val retiredDone = completedPrefix && present && done(slot) && io.retireReady(i)
    when(retiredDone && redirect) {
      io.redirectValid := true.B
      io.redirectTarget := result(slot).actualNext
    }
    completedPrefix = retiredDone && !redirect
    mayRetire = retireFire(i) && !redirect
  }

  // 3. 分配。本拍退休释放的槽位从下一拍可分配，避免与旧结果的最后一次读取冲突。
  val allocateFire = VecInit((0 until p.dispatchWidth).map(i => io.allocateValid(i) && io.allocateReady(i)))
  var mayAllocate = running && !io.redirectValid
  for (i <- 0 until p.dispatchWidth) {
    val slot = advance(tail, i.U)
    val tag = io.allocationTag(i)
    tag.index := slot
    tag.generation := generation(slot) + 1.U
    io.allocateReady(i) := mayAllocate && count < (depth - i).U
    when(allocateFire(i)) {
      valid(slot) := true.B
      done(slot) := false.B
      mispredicted(slot) := false.B
      allocation(slot) := io.allocate(i)
      allocation(slot).writesRd := io.allocate(i).writesRd && io.allocate(i).rd =/= 0.U && !io.allocate(i).isStore
      generation(slot) := tag.generation
      result(slot) := 0.U.asTypeOf(result(slot))
    }
    mayAllocate = allocateFire(i)
  }

  // 4. 乱序完成。先过滤冲刷、迟到及重复结果，再广播给分派和 IQ。相同 tag 只接受最小端口号。
  for ((port, i) <- io.complete.zipWithIndex) {
    val tag = port.bits.tag
    val slot = tag.index
    val duplicate = io.complete.take(i).foldLeft(false.B) { (seen, earlier) =>
      seen || (earlier.valid && earlier.bits.tag.matches(tag))
    }
    val accept = port.valid && live(tag) && !io.redirectValid && !duplicate &&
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

  // 5. 重定向保留本拍退休结果，丢弃剩余所有推测项，下一拍从新的 head 开始分配。
  val retired = PopCount(retireFire)
  val allocated = PopCount(allocateFire)
  val newHead = advance(head, retired)
  head := newHead
  when(io.redirectValid) {
    valid.foreach(_ := false.B)
    tail := newHead
    count := 0.U
  }.otherwise {
    tail := advance(tail, allocated)
    count := count - retired + allocated
  }
  assert(count <= depth.U)
}
