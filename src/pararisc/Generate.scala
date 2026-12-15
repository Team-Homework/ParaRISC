package pararisc

import chisel3.RawModule
import circt.stage.ChiselStage
import java.nio.file.{Files, Path, Paths}

/** 课程顶层与各模块共用一份生成入口，模块回归始终输出到独立目录。 */
object Generate {
  private val registerKeys = Set("--dispatch-width", "--commit-width", "--rob", "--generation-bits", "--checkpoints")
  private val backendKeys = registerKeys ++ Set("--issue-width", "--iq-entries")
  private val registerModules = Set("rat", "arf", "rename")

  def main(args: Array[String]): Unit = {
    val smoke = args.contains("--smoke")
    val pairs = args.filterNot(_ == "--smoke")
    require(pairs.length % 2 == 0, "Expected --name value pairs")
    val options = pairs.grouped(2).map(pair => pair(0) -> pair(1)).toMap
    require(options.size * 2 == pairs.length, "Duplicate option")
    val module = options.getOrElse("--module", "top")
    val defaultDir = if (module == "top") "verilog/generated" else s"build/$module/rtl"
    val out = Paths.get(options.getOrElse("--out", defaultDir)).toAbsolutePath.normalize()
    require(!smoke || module == "top", "--smoke requires --module top")

    val params = options -- Set("--module", "--out")
    val allowed = module match {
      case "top" => backendKeys ++ Set("--max-outstanding", "--mshrs", "--load-slots", "--store-slots",
        "--dcache-bytes", "--dcache-ways", "--line-bytes", "--icache-bytes", "--icache-ways",
        "--fetch-width", "--fetch-queue", "--bht-entries", "--btb-entries", "--history-bits", "--posted")
      case "adder" => Set.empty[String]
      case "bus" => Set("--max-outstanding")
      case name if registerModules(name) => registerKeys
      case _ => backendKeys
    }
    require(params.keySet.subsetOf(allowed), s"Unsupported options for $module: ${params.keySet -- allowed}")
    def n(key: String, default: Int): Int = params.get(key).fold(default)(_.toInt)
    val maxOutstanding = n("--max-outstanding", Bus.DefaultOutstanding)
    val defaults = if (module == "top") StudentTop.backend else BackendConfig()
    val p = BackendConfig(
      dispatchWidth = n("--dispatch-width", defaults.dispatchWidth),
      commitWidth = n("--commit-width", defaults.commitWidth),
      robEntries = n("--rob", defaults.robEntries),
      generationBits = n("--generation-bits", defaults.generationBits),
      checkpoints = n("--checkpoints", defaults.checkpoints),
      issueWidth = n("--issue-width", defaults.issueWidth),
      iqEntries = n("--iq-entries", defaults.iqEntries)
    )

    val base = StudentTop.dataCache
    val d = DCacheConfig(n("--dcache-bytes", base.bytes), n("--dcache-ways", base.ways),
      n("--line-bytes", base.lineBytes), n("--mshrs", base.mshrs),
      n("--load-slots", base.loadSlots), n("--store-slots", base.storeSlots))
    val f = StudentTop.frontend
    val fetch = f.copy(fetchWidth = n("--fetch-width", p.dispatchWidth),
      icacheBytes = n("--icache-bytes", f.icacheBytes), icacheWays = n("--icache-ways", f.icacheWays),
      queueEntries = n("--fetch-queue", f.queueEntries), bhtEntries = n("--bht-entries", f.bhtEntries),
      btbEntries = n("--btb-entries", f.btbEntries), historyBits = n("--history-bits", f.historyBits))
    val posted = n("--posted", 1)
    require(posted == 0 || posted == 1)

    // 用构造函数列表统一独立生成和批量回归，避免为每个模块重复维护目录和顶层名。
    val backend = Map[String, () => RawModule](
      "decoder" -> (() => new Decoder(p)),
      "execute" -> (() => new Execute(p)),
      "muldiv" -> (() => new MulDiv(p)),
      "rob" -> (() => new ReorderBuffer(p)),
      "source-operand" -> (() => new SourceOperand(p)),
      "operand-entry" -> (() => new OperandEntry(p)),
      "issue-choice" -> (() => new IssueChoice(p))
    )
    val modules = backend ++ Map[String, () => RawModule](
      "adder" -> (() => new Adder32),
      "bus" -> (() => new Bus(maxOutstanding)),
      "core" -> (() => new Core(p)),
      "rat" -> (() => new RAT(p)),
      "arf" -> (() => new ARF(p)),
      "rename" -> (() => new Rename(p))
    )

    def emit(dir: Path, design: => RawModule): Unit = {
      Files.createDirectories(dir)
      val flags = Array(
        "--disable-all-randomization", "--strip-debug-info",
        "--lowering-options=disallowLocalVariables,disallowPackedArrays"
      )
      if (module == "top" && !smoke) {
        // 课程的 verilog/filelist.f 只引用 student_top.sv。整机打包为一份 RTL，
        // 把仿真断言放回各自模块，避免 Yosys 对单独 bind 文件的跨层引用。
        val rtl = ChiselStage.emitSystemVerilog(design, firtoolOpts =
          flags ++ Array("--default-layer-specialization=enable"))
        Files.writeString(dir.resolve("student_top.sv"), rtl)
        Files.writeString(dir.resolve("filelist.f"), "student_top.sv\n")
      } else {
        ChiselStage.emitSystemVerilogFile(design, Array("--target-dir", dir.toString), flags)
      }
      if (allowed.nonEmpty && !smoke) {
        val config = if (module == "bus") Iterator("maxOutstanding" -> maxOutstanding)
          else if (module == "top") p.productElementNames.zip(p.productIterator) ++
            d.productElementNames.zip(d.productIterator) ++ fetch.productElementNames.zip(fetch.productIterator)
              .map { case (k, v) => (if (k == "lineBytes") "icacheLineBytes" else k) -> v } ++
            Iterator("maxOutstanding" -> maxOutstanding, "posted" -> posted)
          else p.productElementNames.zip(p.productIterator)
        val fields = config.filterNot { case (key, _) =>
          registerModules(module) && Set("issueWidth", "iqEntries")(key)
        }.map { case (key, value) => s"""  "$key": $value""" }
        Files.writeString(dir.resolve("elaboration.json"), fields.mkString("{\n", ",\n", "\n}\n"))
      }
      println(s"Generated $dir")
    }

    module match {
      case "top" => emit(out, if (smoke) new EnvironmentSmokeTop else new StudentTop(p, d, fetch, maxOutstanding, posted == 1))
      case "backend" => for ((name, gen) <- backend) emit(out.resolve(name), gen())
      case "local-logic" =>
        emit(out.resolve("arch-word"), new LocalArchWord(commitWidth = p.commitWidth))
        emit(out.resolve("load-value"), new LocalLoadValue)
      case name if modules.contains(name) => emit(out, modules(name)())
      case _ => throw new IllegalArgumentException(s"Unknown module: $module")
    }
  }
}
