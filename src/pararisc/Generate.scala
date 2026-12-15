package pararisc

import chisel3.RawModule
import circt.stage.ChiselStage
import java.nio.file.{Files, Path, Paths}

/** 课程顶层与各模块共用一份生成入口，模块回归始终输出到独立目录。 */
object Generate {
  private val registerKeys = Set("--dispatch-width", "--commit-width", "--rob", "--generation-bits", "--checkpoints")
  private val backendKeys = registerKeys ++ Set("--issue-width", "--iq-entries")
  private val registerModules = Set("rat", "arf", "rename")

  // 只在此处处理命令行和默认值。模块测试沿用各模块默认配置，整机以 StudentTop 为准。
  private final class Options(args: Array[String]) {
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

    private def n(key: String, default: Int): Int = params.get(key).fold(default)(_.toInt)
    val maxOutstanding = n("--max-outstanding", Bus.DefaultOutstanding)
    val defaults = if (module == "top") StudentTop.backend else BackendConfig()
    val backend = defaults.copy(
      dispatchWidth = n("--dispatch-width", defaults.dispatchWidth),
      commitWidth = n("--commit-width", defaults.commitWidth),
      robEntries = n("--rob", defaults.robEntries),
      generationBits = n("--generation-bits", defaults.generationBits),
      checkpoints = n("--checkpoints", defaults.checkpoints),
      issueWidth = n("--issue-width", defaults.issueWidth),
      iqEntries = n("--iq-entries", defaults.iqEntries)
    )

    private val dc = StudentTop.dataCache
    val dataCache = dc.copy(
      bytes = n("--dcache-bytes", dc.bytes),
      ways = n("--dcache-ways", dc.ways),
      lineBytes = n("--line-bytes", dc.lineBytes),
      mshrs = n("--mshrs", dc.mshrs),
      loadSlots = n("--load-slots", dc.loadSlots),
      storeSlots = n("--store-slots", dc.storeSlots)
    )
    private val fe = StudentTop.frontend
    val fetch = fe.copy(
      fetchWidth = n("--fetch-width", backend.dispatchWidth),
      icacheBytes = n("--icache-bytes", fe.icacheBytes),
      icacheWays = n("--icache-ways", fe.icacheWays),
      queueEntries = n("--fetch-queue", fe.queueEntries),
      bhtEntries = n("--bht-entries", fe.bhtEntries),
      btbEntries = n("--btb-entries", fe.btbEntries),
      historyBits = n("--history-bits", fe.historyBits)
    )
    val posted = n("--posted", 1)
    require(posted == 0 || posted == 1, "--posted must be 0 or 1")

    // 联合生成 backend 时会多次写入同一份参数，因此保留可重复遍历的列表。
    private def fields(config: Product): List[(String, Any)] =
      config.productElementNames.zip(config.productIterator).toList

    val settings = module match {
      case _ if smoke || allowed.isEmpty => Nil
      case "bus" => List("maxOutstanding" -> maxOutstanding)
      case "top" =>
        val front = fields(fetch).map {
          case ("lineBytes", value) => "icacheLineBytes" -> value
          case field => field
        }
        fields(backend) ++ fields(dataCache) ++ front ++
          List("maxOutstanding" -> maxOutstanding, "posted" -> posted)
      case name if registerModules(name) =>
        fields(backend).filterNot { case (key, _) => key == "issueWidth" || key == "iqEntries" }
      case _ => fields(backend)
    }
  }

  private val flags = Array(
    "--disable-all-randomization", "--strip-debug-info",
    "--lowering-options=disallowLocalVariables,disallowPackedArrays"
  )

  // 课程入口只列出一个 student_top.sv，把仿真断言放回各自模块。独立回归沿用分文件输出。
  private def emit(options: Options, dir: Path, design: => RawModule): Unit = {
    Files.createDirectories(dir)
    if (options.module == "top" && !options.smoke) {
      val rtl = ChiselStage.emitSystemVerilog(design, firtoolOpts =
        flags :+ "--default-layer-specialization=enable")
      Files.writeString(dir.resolve("student_top.sv"), rtl)
      Files.writeString(dir.resolve("filelist.f"), "student_top.sv\n")
    } else {
      ChiselStage.emitSystemVerilogFile(design, Array("--target-dir", dir.toString), flags)
    }
    if (options.settings.nonEmpty) {
      val lines = options.settings.map { case (key, value) => s"""  "$key": $value""" }
      Files.writeString(dir.resolve("elaboration.json"), lines.mkString("{\n", ",\n", "\n}\n"))
    }
    println(s"Generated $dir")
  }

  def main(args: Array[String]): Unit = {
    val options = new Options(args)
    val p = options.backend
    val out = options.out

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
      "bus" -> (() => new Bus(options.maxOutstanding)),
      "core" -> (() => new Core(p)),
      "rat" -> (() => new RAT(p)),
      "arf" -> (() => new ARF(p)),
      "rename" -> (() => new Rename(p))
    )

    options.module match {
      case "top" if options.smoke => emit(options, out, new EnvironmentSmokeTop)
      case "top" =>
        emit(options, out, new StudentTop(p, options.dataCache, options.fetch, options.maxOutstanding, options.posted == 1))
      case "backend" => for ((name, gen) <- backend) emit(options, out.resolve(name), gen())
      case "local-logic" =>
        emit(options, out.resolve("arch-word"), new LocalArchWord(commitWidth = p.commitWidth))
        emit(options, out.resolve("load-value"), new LocalLoadValue)
      case name if modules.contains(name) => emit(options, out, modules(name)())
      case _ => throw new IllegalArgumentException(s"Unknown module: ${options.module}")
    }
  }
}
