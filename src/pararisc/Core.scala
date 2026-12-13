package pararisc

import chisel3._
import chisel3.util._
import scala.collection.mutable.ArrayBuffer
import scala.language.reflectiveCalls

/** 送往分支预测器的训练与提交信息。 */
class BranchTrain extends Bundle {
  val pc = UInt(32.W)
  val target = UInt(32.W)
  val taken = Bool()
  val conditional = Bool()
  val call = Bool()
  val ret = Bool()
  val history = UInt(2.W)
}

/** 单发射乱序执行、按序提交的 RV32IM 处理器核心。 */
class Core(
  robEntries: Int = 32,
  iqEntries: Int = 8,
  checkpoints: Int = 4,
  storeSlots: Int = 8,
  loadEntries: Int = 8
) extends Module {
  require(robEntries > 1 && isPow2(robEntries))
  require(iqEntries > 1)
  require(checkpoints > 1)
  require(storeSlots > 1)
  require(loadEntries > 1)

  private val robIdBits = log2Ceil(robEntries)
  private val checkpointBits = log2Ceil(checkpoints)
  private val loadCountBits = log2Ceil(loadEntries + 1)

  val io = IO(new Bundle {
    val fetch = new Bundle {
      val valid = Input(Bool())
      val ready = Output(Bool())
      val pc = Input(UInt(32.W))
      val inst = Input(UInt(32.W))
      val next = Input(UInt(32.W))
      val history = Input(UInt(2.W))
      val redirect = new Bundle {
        val valid = Output(Bool())
        val pc = Output(UInt(32.W))
      }
      val train = new Bundle {
        val valid = Output(Bool())
        val bits = Output(new BranchTrain)
      }
      val commit = new Bundle {
        val valid = Output(Bool())
        val bits = Output(new BranchTrain)
      }
    }
    val mem = new Bundle {
      val load_req = new Bundle {
        val valid = Output(Bool())
        val ready = Input(Bool())
        val addr = Output(UInt(32.W))
        val offset = Output(UInt(2.W))
        val fn = Output(UInt(3.W))
        val rob_id = Output(UInt(robIdBits.W))
      }
      val load_free_count = Input(UInt(loadCountBits.W))
      val load_rsp = new Bundle {
        val valid = Input(Bool())
        val data = Input(UInt(32.W))
        val offset = Input(UInt(2.W))
        val fn = Input(UInt(3.W))
        val rob_id = Input(UInt(robIdBits.W))
      }
      val store = new Bundle {
        val valid = Output(Bool())
        val ready = Input(Bool())
        val addr = Output(UInt(32.W))
        val data = Output(UInt(32.W))
        val mask = Output(UInt(4.W))
      }
      val squash = Output(Bool())
      val boundary = Output(UInt(robIdBits.W))
      val squash_mask = Output(UInt(robEntries.W))
      val wrapped = Output(UInt(robEntries.W))
      val live = Output(UInt(robEntries.W))
      val head = Output(UInt(robIdBits.W))
      val stores = Output(UInt(robEntries.W))
    }
    val halted = Output(Bool())
  })

  // ==================== 分区共享控制线 ====================
  val dispatch = WireDefault(false.B)
  val dispatchWrites = WireDefault(false.B)
  val dispatchRd = WireDefault(0.U(5.W))
  val iqFull = WireDefault(false.B)
  val storeSpace = WireDefault(true.B)
  val mulDivReady = WireDefault(true.B)
  val bypassLoad = WireDefault(false.B)
  val forwardValue = WireDefault(0.U(32.W))
  val execSurvives = WireDefault(true.B)
  val loadRspSurvives = WireDefault(true.B)
  val mulDivRspSurvives = WireDefault(true.B)
  val mulDivKill = WireDefault(false.B)
  val flush = WireDefault(false.B)
  val completions = WireDefault(0.U.asTypeOf(Vec(3, new Completion(robEntries))))
  val retiredStoreAddress = WireDefault(0.U(32.W))

  // 分支检查点状态
  val checkpointValid = RegInit(VecInit(Seq.fill(checkpoints)(false.B)))
  val checkpointOwner = Reg(Vec(checkpoints, UInt(robIdBits.W)))
  val freeCheckpoint = PriorityEncoder(~checkpointValid.asUInt)
  val checkpointAvailable = !checkpointValid.asUInt.andR
  val recoveryCheckpoint = RegInit(0.U(checkpoints.W))

  // ==================== 1. ROB（环形队列与按序提交） ====================
  val head = RegInit(0.U(robIdBits.W))
  val tail = RegInit(0.U(robIdBits.W))
  val headSelect = RegInit(1.U(robEntries.W))
  val wrapped = RegInit(0.U(robEntries.W))
  val count = RegInit(0.U((robIdBits + 1).W))
  val halted = RegInit(false.B)

  // 比较哪个 rob_id 更老
  def before(a: UInt, b: UInt): Bool =
    Mux(wrapped(a) === wrapped(b), a < b, !wrapped(a))

  // ROB 每格保存的指令信息
  val live = RegInit(VecInit(Seq.fill(robEntries)(false.B)))
  val done = RegInit(VecInit(Seq.fill(robEntries)(false.B)))
  val fault = Reg(Vec(robEntries, Bool()))
  val rd = Reg(Vec(robEntries, UInt(5.W)))
  val writes = Reg(Vec(robEntries, Bool()))
  val stores = Reg(Vec(robEntries, Bool()))
  val control = Reg(Vec(robEntries, Bool()))
  val conditional = Reg(Vec(robEntries, Bool()))
  val taken = Reg(Vec(robEntries, Bool()))
  val calls = Reg(Vec(robEntries, Bool()))
  val returns = Reg(Vec(robEntries, Bool()))
  val branchCheckpoint = Reg(Vec(robEntries, UInt(checkpointBits.W)))

  // 每格监听写回旁路，保存计算结果
  val resultWords = Seq.tabulate(robEntries)(i => Module(new LocalResultWord(i, robEntries)))
  val values = Wire(Vec(robEntries, UInt(32.W)))
  for(i <- 0 until robEntries) {
    resultWords(i).io.completions := completions
    values(i) := resultWords(i).io.value
  }

  // 用独热码 headSelect 直接选出队头各项字段
  val headDone = Mux1H(headSelect, done)
  val headFault = Mux1H(headSelect, fault)
  val headRd = Mux1H(headSelect, rd)
  val headWrites = Mux1H(headSelect, writes)
  val headStores = Mux1H(headSelect, stores)
  val headControl = Mux1H(headSelect, control)
  val headConditional = Mux1H(headSelect, conditional)
  val headTaken = Mux1H(headSelect, taken)
  val headCalls = Mux1H(headSelect, calls)
  val headReturns = Mux1H(headSelect, returns)
  val retiredValue = Mux1H(headSelect, values)

  // 队头算完即可提交；Store 需等访存 ready
  val headStore = count =/= 0.U && headDone && headStores && !halted
  val retire = count =/= 0.U && headDone && !halted && (!headStores || io.mem.store.ready)

  // 队首提交更新 live、head、headSelect、wrapped
  when(retire) {
    assert(!headFault, "Retiring faulting instruction")
    live(head) := false.B
    head := head + 1.U
    headSelect := Cat(headSelect(robEntries - 2, 0), headSelect(robEntries - 1))
    wrapped := Mux(headSelect(robEntries - 1), 0.U, wrapped | headSelect)
    // 写入 0x80000000 停机
    when(headStores && retiredStoreAddress === "h80000000".U) {
      halted := true.B
    }
  }

  // 更新 ROB 指令数
  when(dispatch =/= retire) {
    count := Mux(dispatch, count + 1.U, count - 1.U)
  }

  // ==================== 2. Register（ARF 架构寄存器堆） ====================
  // x0 恒为 0，与 31 个 LocalArchWord 构成 32 个寄存器
  val archWords = (1 until 32).map(i => Module(new LocalArchWord(i)))
  val arch = Wire(Vec(32, UInt(32.W)))
  arch(0) := 0.U

  // 每周期监听 ROB 提交是否需要写入对应寄存器
  for(r <- 1 until 32) {
    archWords(r - 1).io.commit := retire && headWrites
    archWords(r - 1).io.rd := headRd
    archWords(r - 1).io.data := retiredValue
    arch(r) := archWords(r - 1).io.value
  }

  // ==================== 3. RAT（重命名表与检查点头指针副本） ====================
  // 4 个 rob_head 副本供检查点使用
  val checkpointHeads = Seq.fill(checkpoints)(Module(new LocalCounter(robIdBits)))
  val checkpointHeadValues = Wire(Vec(checkpoints, UInt(robIdBits.W)))
  for(c <- 0 until checkpoints) {
    checkpointHeads(c).io.step := retire
    checkpointHeads(c).io.clear := false.B
    checkpointHeadValues(c) := checkpointHeads(c).io.value
  }

  val ratEntries = (1 until 32).map(i => Module(new RATEntry(i, robEntries, checkpoints)))
  val mapped = Wire(Vec(32, Bool()))
  val mapping = Wire(Vec(32, UInt(robIdBits.W)))
  mapped(0) := false.B
  mapping(0) := 0.U

  for(r <- 1 until 32) {
    val ratIo = ratEntries(r - 1).io
    ratIo.dispatch.valid := dispatch
    ratIo.dispatch.writes := dispatchWrites
    ratIo.dispatch.rd := dispatchRd
    ratIo.dispatch.rob_id := tail
    ratIo.retire.valid := retire
    ratIo.retire.writes := headWrites
    ratIo.retire.rd := headRd
    ratIo.retire.rob_id := head
    ratIo.checkpoint.heads := checkpointHeadValues
    ratIo.checkpoint.valid := checkpointValid.asUInt
    ratIo.checkpoint.free := freeCheckpoint
    ratIo.checkpoint.restore := recoveryCheckpoint
    ratIo.checkpoint.squash := flush
    mapped(r) := ratIo.mapped
    mapping(r) := ratIo.rob_id
  }

  // ==================== 4. Dispatch（译码、读操作数与写入 ROB） ====================
  val decoder = Module(new Decoder)
  decoder.io.inst := io.fetch.inst
  val decoded = decoder.io.d

  dispatchWrites := decoded.writes
  dispatchRd := decoded.rd

  // 确定能否分派
  val isBranch = decoded.branch || decoded.jal || decoded.jalr
  io.fetch.ready := count < robEntries.U && !iqFull && !flush && !halted &&
    (!isBranch || checkpointAvailable) && (!decoded.store || storeSpace)
  dispatch := io.fetch.valid && io.fetch.ready

  // 分派当拍用 SourceOperand 组合监听两个操作数是否就绪
  val srcA = Module(new SourceOperand(robEntries))
  val robIdA = mapping(decoded.rs1)
  srcA.io.used := decoded.use1 && decoded.rs1 =/= 0.U
  srcA.io.waiting := decoded.use1 && decoded.rs1 =/= 0.U && mapped(decoded.rs1)
  srcA.io.completed := done(robIdA)
  srcA.io.rob_id := robIdA
  srcA.io.architectural := arch(decoded.rs1)
  srcA.io.producer := values(robIdA)
  srcA.io.completions := completions

  val srcB = Module(new SourceOperand(robEntries))
  val robIdB = mapping(decoded.rs2)
  srcB.io.used := decoded.use2 && decoded.rs2 =/= 0.U
  srcB.io.waiting := decoded.use2 && decoded.rs2 =/= 0.U && mapped(decoded.rs2)
  srcB.io.completed := done(robIdB)
  srcB.io.rob_id := robIdB
  srcB.io.architectural := arch(decoded.rs2)
  srcB.io.producer := values(robIdB)
  srcB.io.completions := completions

  when(dispatch) {
    live(tail) := true.B
    done(tail) := false.B
    tail := tail + 1.U
  }

  // ROB 未满时持续预写入队尾，分派成功时生效
  for(i <- 0 until robEntries) {
    when(!live(i) && tail === i.U) {
      fault(i) := decoded.illegal
      rd(i) := decoded.rd
      writes(i) := decoded.writes && decoded.rd =/= 0.U
      control(i) := isBranch
      conditional(i) := decoded.branch
      stores(i) := decoded.store
      calls(i) := (decoded.jal || decoded.jalr) && (decoded.rd === 1.U || decoded.rd === 5.U)
      returns(i) := decoded.jalr && (decoded.rs1 === 1.U || decoded.rs1 === 5.U) && decoded.rd =/= decoded.rs1
      branchCheckpoint(i) := freeCheckpoint
    }
  }

  // ==================== 5. IQ 与执行级锁存（发射队列、选择与执行级寄存器） ====================
  val iqValid = RegInit(VecInit(Seq.fill(iqEntries)(false.B)))
  val iqDecoded = Reg(Vec(iqEntries, new Decoded))
  val iqPc = Reg(Vec(iqEntries, UInt(32.W)))
  val iqNext = Reg(Vec(iqEntries, UInt(32.W)))
  val iqHistory = Reg(Vec(iqEntries, UInt(2.W)))
  val iqRobId = Reg(Vec(iqEntries, UInt(robIdBits.W)))

  // 每个 IQ 槽配备两个 OperandEntry 监听写回通道
  val operandsA = Seq.fill(iqEntries)(Module(new OperandEntry(robEntries)))
  val operandsB = Seq.fill(iqEntries)(Module(new OperandEntry(robEntries)))
  val iqA = Wire(Vec(iqEntries, UInt(32.W)))
  val iqB = Wire(Vec(iqEntries, UInt(32.W)))
  val iqReadyA = Wire(Vec(iqEntries, Bool()))
  val iqReadyB = Wire(Vec(iqEntries, Bool()))

  iqFull := iqValid.asUInt.andR
  val iqFree = PriorityEncoder(~iqValid.asUInt)

  // 未满时把分派口输入预写入空闲槽位，dispatch 且未直发时再置有效
  for(i <- 0 until iqEntries) {
    val prepareSlot = !iqValid(i) && iqFree === i.U

    operandsA(i).io.prepare := prepareSlot
    operandsA(i).io.initial_data := srcA.io.data
    operandsA(i).io.initial_rob_id := robIdA
    operandsA(i).io.initial_ready := srcA.io.ready
    operandsA(i).io.completions := completions
    iqA(i) := operandsA(i).io.data
    iqReadyA(i) := operandsA(i).io.ready

    operandsB(i).io.prepare := prepareSlot
    operandsB(i).io.initial_data := srcB.io.data
    operandsB(i).io.initial_rob_id := robIdB
    operandsB(i).io.initial_ready := srcB.io.ready
    operandsB(i).io.completions := completions
    iqB(i) := operandsB(i).io.data
    iqReadyB(i) := operandsB(i).io.ready

    when(prepareSlot) {
      iqDecoded(i) := decoded
      iqPc(i) := io.fetch.pc
      iqRobId(i) := tail
      iqNext(i) := io.fetch.next
      iqHistory(i) := io.fetch.history
    }
  }

  // 执行级锁存寄存器：保存本拍选中发射或直发进入执行级的指令负载
  val execValid = RegInit(false.B)
  val execDecodedWord = Module(new LocalWord((new Decoded).getWidth))
  val execPcWord = Module(new LocalWord(32))
  val execRobIdWord = Module(new LocalWord(robIdBits))
  val execAWord = Module(new LocalWord(32))
  val execBWord = Module(new LocalWord(32))
  val execNextWord = Module(new LocalWord(32))
  val execHistoryWord = Module(new LocalWord(2))
  val addressWord = Module(new LocalAddress)

  val execDecoded = execDecodedWord.io.value.asTypeOf(new Decoded)
  val execPc = execPcWord.io.value
  val execRobId = execRobIdWord.io.value
  val execA = execAWord.io.value
  val execB = execBWord.io.value
  val execNext = execNextWord.io.value
  val execHistory = execHistoryWord.io.value
  val execAddr = addressWord.io.value

  // 为执行级正在执行的 Load 预留 1 个 Load 队列名额
  val loadCredit = io.mem.load_free_count > Mux(execValid && execDecoded.load, 1.U, 0.U)

  // 判断各 IQ 槽位结构资源与操作数是否同时满足发射条件
  val issueAllowed = Wire(Vec(iqEntries, Bool()))
  val eligible = Wire(Vec(iqEntries, Bool()))
  for(i <- 0 until iqEntries) {
    val olderStoreVec = Wire(Vec(robEntries, Bool()))
    for(j <- 0 until robEntries) {
      olderStoreVec(j) := live(j) && stores(j) && !done(j) && before(j.U(robIdBits.W), iqRobId(i))
    }
    val olderStore = olderStoreVec.asUInt.orR

    issueAllowed(i) := iqValid(i) &&
      (!iqDecoded(i).load || (!olderStore && loadCredit)) &&
      (!iqDecoded(i).muldiv || (mulDivReady && !(execValid && execDecoded.muldiv)))
    eligible(i) := issueAllowed(i) && iqReadyA(i) && iqReadyB(i)
  }

  // 构造 IQ 年龄矩阵：olderMasks(i)(j) 为真表示槽 j 比槽 i 更老
  val olderMasks = Wire(Vec(iqEntries, UInt(iqEntries.W)))
  for(i <- 0 until iqEntries) {
    val row = Wire(Vec(iqEntries, Bool()))
    for(j <- 0 until iqEntries) {
      if(i == j) {
        row(j) := false.B
      } else {
        row(j) := before(iqRobId(j), iqRobId(i))
      }
    }
    olderMasks(i) := row.asUInt
  }

  // 选出最老的合格 IQ 槽位（独热码）
  val picked = Wire(Vec(iqEntries, Bool()))
  for(i <- 0 until iqEntries) {
    picked(i) := eligible(i) && !(olderMasks(i) & eligible.asUInt).orR
  }
  val hasIssue = eligible.asUInt.orR
  val issueSlot = OHToUInt(picked.asUInt)

  // 用 16 位切片的 IssueChoice 选择载荷；无 IQ 可发射时自动切到分派口直发数据
  def pickIssueWord(words: Vec[UInt], fallback: UInt): UInt = {
    val width = fallback.getWidth
    val sliceBits = 16
    val parts = ArrayBuffer.empty[UInt]
    for(low <- 0 until width by sliceBits) {
      val high = math.min(width - 1, low + sliceBits - 1)
      val sliceWidth = high - low + 1
      val choice = Module(new IssueChoice(sliceWidth, iqEntries))
      val sliceWords = Wire(Vec(iqEntries, UInt(sliceWidth.W)))
      for(i <- 0 until iqEntries) {
        sliceWords(i) := words(i)(high, low)
      }
      choice.io.allowed := issueAllowed.asUInt
      choice.io.readyA := iqReadyA.asUInt
      choice.io.readyB := iqReadyB.asUInt
      choice.io.older := olderMasks
      choice.io.words := sliceWords
      choice.io.fallback := fallback(high, low)
      parts += choice.io.value
    }
    Cat(parts.reverse.toSeq)
  }

  val iqDecodedBits = Wire(Vec(iqEntries, UInt((new Decoded).getWidth.W)))
  for(i <- 0 until iqEntries) {
    iqDecodedBits(i) := iqDecoded(i).asUInt
  }

  val preparedDecoded = pickIssueWord(iqDecodedBits, decoded.asUInt).asTypeOf(new Decoded)
  val preparedA = pickIssueWord(iqA, srcA.io.data)

  execDecodedWord.io.prepare := true.B
  execDecodedWord.io.data := preparedDecoded.asUInt
  execPcWord.io.prepare := true.B
  execPcWord.io.data := pickIssueWord(iqPc, io.fetch.pc)
  execRobIdWord.io.prepare := true.B
  execRobIdWord.io.data := pickIssueWord(iqRobId, tail)
  execAWord.io.prepare := true.B
  execAWord.io.data := preparedA
  execBWord.io.prepare := true.B
  execBWord.io.data := pickIssueWord(iqB, srcB.io.data)
  execNextWord.io.prepare := true.B
  execNextWord.io.data := pickIssueWord(iqNext, io.fetch.next)
  execHistoryWord.io.prepare := true.B
  execHistoryWord.io.data := pickIssueWord(iqHistory, io.fetch.history)

  addressWord.io.prepare := true.B
  addressWord.io.base := preparedA
  addressWord.io.immediate := preparedDecoded.imm

  // 正常发射或直发快车道控制
  val issue = hasIssue && !flush && !halted
  val unknownStoreVec = Wire(Vec(robEntries, Bool()))
  for(i <- 0 until robEntries) {
    unknownStoreVec(i) := live(i) && stores(i) && !done(i)
  }
  val unknownStore = unknownStoreVec.asUInt.orR
  val direct = dispatch && !hasIssue && srcA.io.ready && srcB.io.ready &&
    (!decoded.load || (!unknownStore && loadCredit)) &&
    (!decoded.muldiv || (mulDivReady && !(execValid && execDecoded.muldiv)))

  // execValid 为总开关，决定下一拍执行级是否有效
  execValid := issue || direct
  when(issue) {
    iqValid(issueSlot) := false.B
  }
  when(dispatch && !direct) {
    iqValid(iqFree) := true.B
  }

  // ==================== 6. Execute / MulDiv / CDB（执行、乘除、Load 与写回广播） ====================
  val alu = Module(new Execute)
  alu.io.d := execDecoded
  alu.io.pc := execPc
  alu.io.a := execA
  alu.io.b := execB

  val mulDiv = Module(new MulDiv(robEntries))
  mulDivReady := mulDiv.io.req.ready
  mulDiv.io.req.valid := execValid && execDecoded.muldiv && execSurvives
  mulDiv.io.req.bits.rob_id := execRobId
  mulDiv.io.req.bits.a := execA
  mulDiv.io.req.bits.b := execB
  mulDiv.io.req.bits.fn := execDecoded.fn
  mulDiv.io.kill := mulDivKill

  // 访存地址范围与对齐检查（0x80000000 仅允许作为 Store 停机地址）
  val badAddress =
    (execAddr >= "h10000000".U && !(execDecoded.store && execAddr === "h80000000".U)) ||
    (execDecoded.fn(1, 0) === 2.U && execAddr(1, 0) =/= 0.U) ||
    (execDecoded.fn(1, 0) === 1.U && execAddr(0))

  // 未被完整转发的合法 Load 发出访存请求
  io.mem.load_req.valid := execValid && execDecoded.load && !badAddress && !bypassLoad && execSurvives
  io.mem.load_req.addr := execAddr
  io.mem.load_req.offset := execAddr(1, 0)
  io.mem.load_req.fn := execDecoded.fn
  io.mem.load_req.rob_id := execRobId

  // 对内存返回的 32 位整字按偏移对齐并做符号/零扩展
  val loadFormatter = Module(new LocalLoadValue)
  loadFormatter.io.word := io.mem.load_rsp.data
  loadFormatter.io.offset := io.mem.load_rsp.offset
  loadFormatter.io.fn := io.mem.load_rsp.fn
  val loadValue = loadFormatter.io.value

  // 三条 CDB 写回广播通道：0=单拍执行/转发 Load，1=内存 Load 返回，2=乘除法返回
  completions(0).valid := execValid && (!execDecoded.load || badAddress || bypassLoad) &&
    !execDecoded.muldiv && !execDecoded.store && execSurvives
  completions(0).rob_id := execRobId
  completions(0).data := Mux(bypassLoad, forwardValue, alu.io.result)

  completions(1).valid := io.mem.load_rsp.valid && loadRspSurvives
  completions(1).rob_id := io.mem.load_rsp.rob_id
  completions(1).data := loadValue

  completions(2).valid := mulDiv.io.rsp.valid && mulDivRspSurvives
  completions(2).rob_id := mulDiv.io.rsp.bits.rob_id
  completions(2).data := mulDiv.io.rsp.bits.data

  // 根据三条写回通道、Store/分支执行结果和访存异常更新 ROB 状态
  for(i <- 0 until robEntries) {
    when(resultWords(i).io.completed) {
      done(i) := true.B
    }
    when(execValid && execRobId === i.U && !execDecoded.load && !execDecoded.muldiv) {
      done(i) := true.B
      taken(i) := alu.io.taken
    }
    when(execValid && execRobId === i.U && (execDecoded.load || execDecoded.store) && badAddress) {
      fault(i) := true.B
    }
  }

  // ==================== 7. Checkpoint / Squash（4 槽检查点与早期分支恢复） ====================
  val recoveryRobId = Reg(UInt(robIdBits.W))
  val recoveryPc = Reg(UInt(32.W))
  val recoveryValid = RegInit(false.B)
  val recoveryMask = RegInit(0.U(robEntries.W))

  // 提前算好所有rob_id的recoveryMask, 提前算好哪些rob_id更年轻
  val boundaryDistance = (execRobId - head)(robIdBits - 1, 0)
  val nextRecoveryMask = Wire(Vec(robEntries, Bool()))
  for(i <- 0 until robEntries) {
    nextRecoveryMask(i) := (i.U(robIdBits.W) - head)(robIdBits - 1, 0) > boundaryDistance
  }
  recoveryMask := nextRecoveryMask.asUInt

  def younger(id: UInt): Bool = recoveryMask(id)
  def survives(id: UInt): Bool = !flush || !younger(id)

  // 计算执行层的指令是否要flush
  flush := recoveryValid
  execSurvives := survives(execRobId)
  loadRspSurvives := survives(io.mem.load_rsp.rob_id)
  mulDivRspSurvives := survives(mulDiv.io.rsp.bits.rob_id)
  mulDivKill := flush && younger(mulDiv.io.active_rob_id)

  val execIsBranch = execDecoded.branch || execDecoded.jal || execDecoded.jalr
  val branchMiss = execValid && execIsBranch && alu.io.next =/= execNext && execSurvives
  recoveryValid := branchMiss
  when(execValid) {
    recoveryRobId := execRobId
    recoveryPc := alu.io.next
  }
  when(execValid && execIsBranch) {
    recoveryCheckpoint := UIntToOH(branchCheckpoint(execRobId), checkpoints)
  }

  // 发现预测错误当拍即给fetch发redirect
  io.fetch.redirect.valid := branchMiss
  io.fetch.redirect.pc := alu.io.next

  // Core记录的4个检查点信息占用与回收：分派时占位、猜对释放、冲刷释放恢复点及更年轻分支
  for(c <- 0 until checkpoints) {
    when(dispatch && isBranch && freeCheckpoint === c.U) {
      checkpointValid(c) := true.B
      checkpointOwner(c) := tail
    }
    when(execValid && execIsBranch && alu.io.next === execNext && branchCheckpoint(execRobId) === c.U) {
      checkpointValid(c) := false.B
    }
    when(flush && (younger(checkpointOwner(c)) || checkpointOwner(c) === recoveryRobId)) {
      checkpointValid(c) := false.B
    }
  }

  // flush时把比rob_id年轻的指令都清除
  when(flush) {
    // 重算tail, count
    tail := recoveryRobId + 1.U
    count := ((recoveryRobId - head)(robIdBits - 1, 0) +& 1.U) - retire.asUInt
    when(younger(execRobId)) {
      execValid := false.B
    }
    // 清除rob中比rob_id更年轻的指令
    for(i <- 0 until robEntries) {
      when(younger(i.U(robIdBits.W))) {
        live(i) := false.B
        done(i) := false.B
      }
    }
    // 清除IQ中比rob_id更年轻的指令
    for(i <- 0 until iqEntries) {
      when(younger(iqRobId(i))) {
        iqValid(i) := false.B
      }
    }
  }

  // ==================== 8. Store Buffer（8 格暂存、转发与队头提交） ====================
  val storeValid = RegInit(VecInit(Seq.fill(storeSlots)(false.B)))
  val storeRobId = Reg(Vec(storeSlots, UInt(robIdBits.W)))
  val storeAddr = Reg(Vec(storeSlots, UInt(32.W)))
  val storeData = Reg(Vec(storeSlots, UInt(32.W)))
  val storeMask = Reg(Vec(storeSlots, UInt(4.W))) // 4个字节哪个会被写
  val storeHeadSelect = RegInit(0.U(storeSlots.W))

  val storeFreeSlot = PriorityEncoder(~storeValid.asUInt)
  storeSpace := !storeValid.asUInt.andR

  retiredStoreAddress := Mux1H(storeHeadSelect, storeAddr)
  val retiredStoreData = Mux1H(storeHeadSelect, storeData)
  val retiredStoreMask = Mux1H(storeHeadSelect, storeMask)

  // 提前准备好可以选出最年轻的store的独热码
  val nextHeadRobId = Mux(retire, head + 1.U, head)
  val nextStoreHeadSelect = Wire(Vec(storeSlots, Bool()))
  for(i <- 0 until storeSlots) {
    nextStoreHeadSelect(i) := storeValid(i) && storeRobId(i) === nextHeadRobId
  }
  storeHeadSelect := nextStoreHeadSelect.asUInt

  // store指令不同位处理
  val baseStoreMask = WireDefault(15.U(4.W))
  when(execDecoded.fn === 0.U) {
    baseStoreMask := 1.U(4.W)
  }.elsewhen(execDecoded.fn === 1.U) {
    baseStoreMask := 3.U(4.W)
  }

  for(i <- 0 until storeSlots) {
    // 计算地址
    when(execValid && execDecoded.store && storeValid(i) && storeRobId(i) === execRobId) {
      storeAddr(i) := execAddr
      storeData(i) := (execB << Cat(execAddr(1, 0), 0.U(3.W)))(31, 0)
      storeMask(i) := (baseStoreMask << execAddr(1, 0))(3, 0)
    }
    // rob队头提交时清除store buffer中此格
    when(retire && headStores && storeRobId(i) === head) {
      storeValid(i) := false.B
    }
    // 分发时填入free格
    when(dispatch && decoded.store && storeFreeSlot === i.U) {
      storeValid(i) := true.B
      storeRobId(i) := tail
    }
    // flush时清除比rob_id年轻的指令
    when(flush && storeValid(i) && younger(storeRobId(i))) {
      storeValid(i) := false.B
    }
  }

  // 按字节查找比当前 Load 更老且同addr的最年轻 Store
  // 看每一格是否更老且addr对齐
  val matchingStore = Wire(Vec(storeSlots, Bool()))
  for(i <- 0 until storeSlots) {
    matchingStore(i) := storeValid(i) && done(storeRobId(i)) &&
      before(storeRobId(i), execRobId) && storeAddr(i)(31, 2) === execAddr(31, 2)
  }

  // 对于每个被写入字节，找其中最年轻的store，最后拼起来
  val forwardMaskBits = Wire(Vec(4, Bool()))
  val forwardBytes = Wire(Vec(4, UInt(8.W)))
  for(b <- 0 until 4) {
    val byteMatch = Wire(Vec(storeSlots, Bool()))
    val youngestByte = Wire(Vec(storeSlots, Bool()))
    val slotBytes = Wire(Vec(storeSlots, UInt(8.W)))

    for(i <- 0 until storeSlots) {
      byteMatch(i) := matchingStore(i) && storeMask(i)(b)
      slotBytes(i) := storeData(i)(8 * b + 7, 8 * b)
    }

    for(i <- 0 until storeSlots) {
      val hasNewerVec = Wire(Vec(storeSlots, Bool()))
      for(j <- 0 until storeSlots) {
        if(i == j) {
          hasNewerVec(j) := false.B
        } else {
          hasNewerVec(j) := byteMatch(j) && before(storeRobId(i), storeRobId(j))
        }
      }
      youngestByte(i) := byteMatch(i) && !hasNewerVec.asUInt.orR
    }

    forwardMaskBits(b) := byteMatch.asUInt.orR
    forwardBytes(b) := Mux1H(youngestByte, slotBytes)
  }

  // Store buffer能提供哪些字节
  val forwardMask = forwardMaskBits.asUInt
  val forwardWord = Cat(forwardBytes(3), forwardBytes(2), forwardBytes(1), forwardBytes(0))

  // 检查store buffer是否都能提供load需要读的字节
  val baseReadMask = WireDefault(15.U(4.W))
  when(execDecoded.fn(1, 0) === 0.U) {
    baseReadMask := 1.U(4.W)
  }.elsewhen(execDecoded.fn(1, 0) === 1.U) {
    baseReadMask := 3.U(4.W)
  }
  val readMask = (baseReadMask << execAddr(1, 0))(3, 0)
  val fullyForwarded = (forwardMask & readMask) === readMask

  // 将32位结果转化为load需要的结果
  val forwardFormatter = Module(new LocalLoadValue)
  forwardFormatter.io.word := forwardWord
  forwardFormatter.io.offset := execAddr(1, 0)
  forwardFormatter.io.fn := execDecoded.fn

  // 总结load是否命中store buffer
  bypassLoad := execValid && execDecoded.load && !badAddress && fullyForwarded
  forwardValue := forwardFormatter.io.value

  // ==================== 9. 前端分支训练与对外接口连接 ====================
  val committedTrain = Wire(new BranchTrain)
  committedTrain.pc := retiredValue - 4.U
  committedTrain.target := retiredStoreAddress
  committedTrain.taken := headTaken
  committedTrain.conditional := headConditional
  committedTrain.call := headCalls
  committedTrain.ret := headReturns
  committedTrain.history := 0.U

  val trainCommit = retire && headControl
  io.fetch.commit.valid := RegNext(trainCommit, false.B)
  io.fetch.commit.bits := RegNext(committedTrain)

  val executedTrain = Wire(new BranchTrain)
  executedTrain.pc := execPc
  executedTrain.target := Mux(execDecoded.branch || execDecoded.jal, execPc + execDecoded.imm, execAddr)
  executedTrain.taken := alu.io.taken
  executedTrain.conditional := execDecoded.branch
  executedTrain.call := (execDecoded.jal || execDecoded.jalr) && (execDecoded.rd === 1.U || execDecoded.rd === 5.U)
  executedTrain.ret := execDecoded.jalr && (execDecoded.rs1 === 1.U || execDecoded.rs1 === 5.U) && execDecoded.rd =/= execDecoded.rs1
  executedTrain.history := execHistory

  val trainExecution = execValid && execIsBranch && execSurvives
  io.fetch.train.valid := RegNext(trainExecution, false.B)
  io.fetch.train.bits := RegNext(executedTrain)

  io.mem.store.valid := headStore
  io.mem.store.addr := retiredStoreAddress
  io.mem.store.data := retiredStoreData
  io.mem.store.mask := retiredStoreMask
  io.mem.squash := flush
  io.mem.boundary := recoveryRobId
  io.mem.squash_mask := recoveryMask
  io.mem.wrapped := wrapped
  io.mem.live := live.asUInt
  io.mem.head := head
  io.mem.stores := stores.asUInt

  io.halted := halted
}
