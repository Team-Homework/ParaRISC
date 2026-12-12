package pararisc.fetch

import circt.stage.ChiselStage
import java.nio.file.{Files, Paths}

/** 单独生成前端 RTL 和对应参数，避免覆盖课程 student_top 入口。 */
object GenerateMultiFrontend {
  def main(args: Array[String]): Unit = {
    require(args.length % 2 == 0, "Expected --name value pairs")
    val options = args.grouped(2).map(pair => pair(0) -> pair(1)).toMap
    require(options.size == args.length / 2, "Duplicate option")
    val supported = Set("--out", "--fetch-width", "--icache-bytes", "--icache-ways",
      "--line-bytes", "--queue-entries", "--bht-entries", "--btb-entries",
      "--history-entries", "--history-bits")
    require(options.keySet.subsetOf(supported), s"Unknown options: ${options.keySet -- supported}")
    def n(key: String, default: Int): Int = options.get(key).map(_.toInt).getOrElse(default)
    val defaults = MultiFetchConfig()
    val config = MultiFetchConfig(
      fetchWidth = n("--fetch-width", defaults.fetchWidth),
      icacheBytes = n("--icache-bytes", defaults.icacheBytes),
      icacheWays = n("--icache-ways", defaults.icacheWays),
      lineBytes = n("--line-bytes", defaults.lineBytes),
      queueEntries = n("--queue-entries", defaults.queueEntries),
      bhtEntries = n("--bht-entries", defaults.bhtEntries),
      btbEntries = n("--btb-entries", defaults.btbEntries),
      historyEntries = n("--history-entries", defaults.historyEntries),
      historyBits = n("--history-bits", defaults.historyBits)
    )
    val dir = Paths.get(options.getOrElse("--out", "build/multi-frontend/rtl")).toAbsolutePath.normalize()
    Files.createDirectories(dir)
    ChiselStage.emitSystemVerilogFile(
      new MultiFrontend(config),
      Array("--target-dir", dir.toString),
      Array("--disable-all-randomization", "--strip-debug-info",
        "--lowering-options=disallowLocalVariables,disallowPackedArrays")
    )
    val fields = config.productElementNames.zip(config.productIterator).map { case (name, value) =>
      s"""  "$name": $value"""
    }
    Files.writeString(dir.resolve("elaboration.json"), fields.mkString("{\n", ",\n", "\n}\n"))
  }
}
