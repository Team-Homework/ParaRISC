package pararisc.fetch

import chisel3._
import chisel3.util._

/** 取指宽度独立于后端的发射宽度。所有容量都在 elaboration 时确定。 */
case class MultiFetchConfig(
    fetchWidth: Int = 2,
    icacheBytes: Int = 1024,
    icacheWays: Int = 1,
    lineBytes: Int = 32,
    queueEntries: Int = 8,
    bhtEntries: Int = 256,
    btbEntries: Int = 32,
    historyEntries: Int = 64,
    historyBits: Int = 1
) {
  require(Set(1, 2)(fetchWidth))
  require(Set(1, 2, 4)(icacheWays))
  require(lineBytes >= 8 && isPow2(lineBytes))
  require(icacheBytes > 0 && isPow2(icacheBytes) && icacheBytes / icacheWays / lineBytes >= 2)
  require(queueEntries >= 2 && isPow2(queueEntries))
  require(Seq(bhtEntries, btbEntries, historyEntries).forall(n => n >= 2 && isPow2(n)))
  // 复用已有 FetchPacket 和 Training，二者均预留两位局部历史。
  require(historyBits >= 0 && historyBits <= 2 && historyBits < log2Ceil(bhtEntries))

  val countBits = log2Ceil(fetchWidth + 1)
  val sets = icacheBytes / icacheWays / lineBytes
  val lineWords = lineBytes / 4
  val bankDepth = icacheBytes / icacheWays / (4 * fetchWidth)
  require(bankDepth <= (1 << 24) / (new CachedInstruction).getWidth, "sram_fakeram capacity exceeded")
}

/** 与 tier3 的取指错误编码保持一致。错误也占一个队列位置，由后端按序处理。 */
object FetchFault {
  val none = 0.U(4.W)
  val align = 2.U(4.W)
  val range = 3.U(4.W)
  val bus = 4.U(4.W)
}

class MultiFetchPacket extends FetchPacket {
  val fault = UInt(4.W)
}

/** 回填时计算直接跳转目标，命中时无需再串联立即数拼接和地址加法。 */
class CachedInstruction extends Bundle {
  val inst = UInt(32.W)
  val target = UInt(32.W)
  val error = Bool()
}
