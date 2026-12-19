package pararisc

import chisel3._
import chisel3.util._
import scala.language.reflectiveCalls

// 从IQ里为3个发射口各选出一条发射指令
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
    val candidates = if (dedicatedMemory && port == p.issueWidth - 1) io.ready else remaining // 计算出现在还可以选的槽位，若是单独的访存乘除口，可以单独判断，不需要等前面的
    val eligible = candidates & io.allowed(port) // 选出对于此槽位可选的
    // 选中“自己是候选人，且没有任何候选人比自己更老”的那个槽位
    val isOldest = Wire(Vec(p.iqEntries, Bool()))
    for (slot <- 0 until p.iqEntries) {
      val hasOlderEligible = (io.older(slot) & eligible).orR // 选出比自己老的且还可以发射的
      isOldest(slot) := eligible(slot) && !hasOlderEligible // 自己可以发射且没有比自己老的可以发射
    }
    val picked = isOldest.asUInt
    io.grant(port) := picked
    if (dedicatedMemory) { assert(!(picked & ~remaining).orR) }
    remaining = remaining & ~picked // 去掉已选的
    assert(PopCount(picked) === eligible.orR.asUInt, "Eligible slots require a unique oldest entry")
  }
}
