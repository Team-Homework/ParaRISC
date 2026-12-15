package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

/** 按端口顺序各选一个最老的可发射槽位。调度器负责维护年龄和执行单元可用性。 */
class IssueChoice(p: BackendConfig = BackendConfig(), dedicatedMemory: Boolean = false) extends Module {
  val io = IO(new Bundle {
    val ready = Input(UInt(p.iqEntries.W)) // 有效且两个源都就绪
    val older = Input(Vec(p.iqEntries, UInt(p.iqEntries.W))) // older(i) 中置位的槽比 i 老
    val allowed = Input(Vec(p.issueWidth, UInt(p.iqEntries.W)))
    val grant = Output(Vec(p.issueWidth, UInt(p.iqEntries.W))) // 每口 one-hot，空闲为 0
  })

  var remaining = io.ready
  for (port <- 0 until p.issueWidth) {
    // 独立的访存口与两个整数口并行仲裁，避免级联三个年龄比较器。
    val candidates = if (dedicatedMemory && port == p.issueWidth - 1) io.ready else remaining
    val eligible = candidates & io.allowed(port)
    val picked = VecInit(io.older.zipWithIndex.map { case (older, slot) =>
      eligible(slot) && !(older & eligible).orR
    }).asUInt
    io.grant(port) := picked
    if (dedicatedMemory) { assert(!(picked & ~remaining).orR) }
    remaining = remaining & ~picked
    assert(PopCount(picked) === eligible.orR.asUInt, "Eligible slots require a unique oldest entry")
  }
}
