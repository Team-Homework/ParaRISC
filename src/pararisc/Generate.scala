package pararisc

import circt.stage.ChiselStage
import java.nio.file.{Files, Paths}

object Generate {
  def main(args: Array[String]): Unit = {
    var output: Option[String] = None
    var module = "top"
    var smoke = false
    val ratKeys = Set("--dispatch-width", "--commit-width", "--rob", "--generation-bits", "--checkpoints")
    var ratOptions = Map.empty[String, Int]
    var rest = args.toList
    while(rest.nonEmpty) {
      rest match {
        case "--out" :: directory :: tail =>
          output = Some(directory)
          rest = tail
        case "--module" :: name :: tail =>
          module = name
          rest = tail
        case "--smoke" :: tail =>
          smoke = true
          rest = tail
        case key :: value :: tail if ratKeys(key) =>
          require(!ratOptions.contains(key), s"Duplicate option: $key")
          ratOptions += key -> value.toInt
          rest = tail
        case _ => throw new IllegalArgumentException(
          "Usage: Generate [--module top|decoder|adder|execute|multiplier|muldiv|rat|arf|rename|source-operand|operand-entry|issue-choice|local-logic] [--out directory] [--smoke]" +
            "\nRAT/ARF/Rename options: --dispatch-width N --commit-width N --rob N --generation-bits N --checkpoints N")
      }
    }
    val registerModule = Set("rat", "arf", "rename")(module)
    require(registerModule || Set("top", "decoder", "adder", "execute", "multiplier", "muldiv", "source-operand", "operand-entry", "issue-choice", "local-logic")(module), s"Unknown module: $module")
    require(!smoke || module == "top", "--smoke requires --module top")
    require(ratOptions.isEmpty || registerModule, "Register parameters require --module rat, arf or rename")
    lazy val ratConfig = {
      val defaults = RATConfig()
      RATConfig(
        dispatchWidth = ratOptions.getOrElse("--dispatch-width", defaults.dispatchWidth),
        commitWidth = ratOptions.getOrElse("--commit-width", defaults.commitWidth),
        robEntries = ratOptions.getOrElse("--rob", defaults.robEntries),
        generationBits = ratOptions.getOrElse("--generation-bits", defaults.generationBits),
        checkpoints = ratOptions.getOrElse("--checkpoints", defaults.checkpoints)
      )
    }
    val topName = module match {
      case "decoder" => "Decoder"
      case "adder" => "Adder32"
      case "execute" => "Execute"
      case "multiplier" => "Multiplier"
      case "muldiv" => "MulDiv"
      case "rat" => "RAT"
      case "arf" => "ARF"
      case "rename" => "Rename"
      case "source-operand" => "SourceOperand"
      case "operand-entry" => "OperandEntry"
      case "issue-choice" => "IssueChoice"
      case "local-logic" => "LocalLogic"
      case _ => "student_top"
    }
    val defaultOutput = module match {
      case "decoder" => "build/decoder/rtl"
      case "adder" => "build/adder/rtl"
      case "execute" => "build/execute/rtl"
      case "multiplier" => "build/multiplier/rtl"
      case "muldiv" => "build/muldiv/rtl"
      case _ if registerModule => s"build/$module/rtl"
      case "source-operand" => "build/source-operand/rtl"
      case "operand-entry" => "build/operand-entry/rtl"
      case "issue-choice" => "build/issue-choice/rtl"
      case "local-logic" => "build/local-logic/rtl"
      case _ => "verilog/generated"
    }
    val directory = Paths.get(output.getOrElse(defaultOutput)).toAbsolutePath.normalize()
    Files.createDirectories(directory)
    val firtoolOpts = Array("--disable-all-randomization", "--strip-debug-info",
      "--lowering-options=disallowLocalVariables,disallowPackedArrays")
    if(module == "local-logic") {
      val helpers: Seq[() => chisel3.RawModule] = Seq(
        () => new LocalMask,
        () => new LocalWord,
        () => new LocalArchWord,
        () => new LocalCounter,
        () => new LocalAddress,
        () => new LocalResultWord,
        () => new LocalLoadValue
      )
      for(gen <- helpers) {
        ChiselStage.emitSystemVerilogFile(gen(), Array("--target-dir", directory.toString), firtoolOpts)
      }
      println(s"Generated LocalLogic modules in $directory")
    } else {
      ChiselStage.emitSystemVerilogFile(
        module match {
          case "decoder" => new Decoder
          case "adder" => new Adder32
          case "execute" => new Execute
          case "multiplier" => new Multiplier
          case "muldiv" => new MulDiv
          case "rat" => new RAT(ratConfig)
          case "arf" => new ARF(ratConfig)
          case "rename" => new Rename(ratConfig)
          case "source-operand" => new SourceOperand
          case "operand-entry" => new OperandEntry
          case "issue-choice" => new IssueChoice
          case _ => if(smoke) new EnvironmentSmokeTop else new StudentTop
        },
        Array("--target-dir", directory.toString),
        firtoolOpts
      )
      // 不修改生成器的 filelist.f，另存共享的 RATConfig 供仿真核对。
      if(registerModule) {
        val fields = ratConfig.productElementNames.zip(ratConfig.productIterator).map { case (name, value) =>
          s"""  "$name": $value"""
        }
        Files.writeString(directory.resolve("elaboration.json"), fields.mkString("{\n", ",\n", "\n}\n"))
      }
      println(s"Generated ${directory.resolve(s"$topName.sv")}")
    }
  }
}
