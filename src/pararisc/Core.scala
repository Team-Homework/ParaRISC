package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.{MultiFetchPacket, Training}
import scala.language.reflectiveCalls

/** Core 与取指前端之间的连接端口。 */
class CoreFetchIO(p: BackendConfig) extends Bundle {
  val packets = Input(Vec(p.dispatchWidth, Valid(new MultiFetchPacket)))
  val popCount = Output(UInt(log2Ceil(p.dispatchWidth + 1).W))
  val redirect = Output(Valid(UInt(32.W)))
  val train = Output(Valid(new Training))
}

/** Core 发往访存系统（DCache / LoadQueue）的读请求。 */
class CoreLoadReq(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val addr = UInt(32.W)
  val fn = UInt(3.W)
  val forwarded = new StoreBytes // 比已提交写队列更新的字节
}

/** 访存系统返回给 Core 的 32 位对齐字，Core 内部再做截断和符号扩展。 */
class CoreLoadRsp(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val word = UInt(32.W)
}

/** Core 在 Store 提交授权后发往访存系统的写请求。 */
class CoreStoreReq(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val addr = UInt(32.W)
  val data = UInt(32.W)
  val mask = UInt(4.W)
}

/** Core 与数据访存系统之间的连接端口。 */
class CoreMemIO(p: BackendConfig) extends Bundle {
  val loadReq = Decoupled(new CoreLoadReq(p))
  val loadRsp = Flipped(Decoupled(new CoreLoadRsp(p)))
  val storeReq = Decoupled(new CoreStoreReq(p))
  val storeRsp = Flipped(Valid(new RobTag(p)))
  val flush = Output(Bool())
}

/** 分派后保持到发射的指令信息。等待期间会变化的操作数和年龄掩码单独维护。 */
private[pararisc] class IssueEntry(p: BackendConfig, storeSlots: Int) extends Bundle {
  val tag = new RobTag(p)
  val decoded = new Decoded
  val pc = UInt(32.W)
  val storeIndex = UInt(log2Ceil(storeSlots).W)
}

/** 一条指令的分派结果。iqMask 同时选择指令、操作数和依赖信息，无额外流水级。 */
private[pararisc] class DispatchSlot(p: BackendConfig, storeSlots: Int) extends Bundle {
  val entry = new IssueEntry(p, storeSlots)
  val operands = Vec(2, new Operand(p))
  val iqMask = UInt(p.iqEntries.W)      // 已接收时恰好一位，停顿时为零
  val olderInGroup = UInt(p.iqEntries.W)
  val pushStore = Bool()
  val olderStores = UInt(storeSlots.W)  // 不含本条 Store 自身
}

/** 多发射乱序执行、按序提交 RV32IM 核心。
  * 分派和退休宽度、发射口数、ROB 深度和 IQ 容量均由 BackendConfig 参数驱动。
  */
class Core(p: BackendConfig = BackendConfig(), storeSlots: Int = 8, posted: Boolean = false) extends Module {
  val io = IO(new Bundle {
    val fetch = new CoreFetchIO(p)
    val mem = new CoreMemIO(p)
    val halted = Output(Bool())
  })

  require(storeSlots >= 2 && isPow2(storeSlots))
  private val sbBits = log2Ceil(storeSlots)
  private val memPort = p.issueWidth - 1
  private val dedicatedMemory = p.issueWidth == 3
  private val mulDivPort = if (dedicatedMemory) 1 else 0

  // 1. 子模块例化与全局控制寄存器
  val decoder = Module(new Decoder(p))
  val rename = Module(new Rename(p))
  val rob = Module(new ReorderBuffer(p, posted))
  val sourceOperand = Module(new SourceOperand(p))
  val issueChoice = Module(new IssueChoice(p, dedicatedMemory))
  val execute = Module(new Execute(p))
  val mulDiv = Module(new MulDiv(p))
  val iqOperandA = Seq.fill(p.iqEntries)(Module(new OperandEntry(p)))
  val iqOperandB = Seq.fill(p.iqEntries)(Module(new OperandEntry(p)))
  val loadRspFormatter = Module(new LocalLoadValue)

  val halted = RegInit(false.B)
  val flush = rob.io.redirectValid

  io.halted := halted
  io.fetch.redirect.valid := rob.io.redirectValid
  io.fetch.redirect.bits := rob.io.redirectTarget
  io.mem.flush := flush
  mulDiv.io.kill := flush

  // 在 ROB 退休点执行分支重定向并触发全局冲刷
  rename.io.flush := flush

  // 每个 ROB 槽位的轻量补充信息：用于分支训练和 Load 字节扩展
  val robHistory = Reg(Vec(p.robEntries, UInt(2.W)))
  val robConditional = Reg(Vec(p.robEntries, Bool()))
  val robJalr = Reg(Vec(p.robEntries, Bool()))
  val loadOffset = Reg(Vec(p.robEntries, UInt(2.W)))
  val loadFn = Reg(Vec(p.robEntries, UInt(3.W)))

  // 2. 推测 Store Buffer。分派顺序决定位置，执行可乱序，只有退休能授权写出。
  val sbHead = RegInit(0.U(sbBits.W))
  val sbTail = RegInit(0.U(sbBits.W))
  val sbCount = RegInit(0.U((sbBits + 1).W))
  val sbValid = RegInit(VecInit(Seq.fill(storeSlots)(false.B)))
  val sbExecuted = RegInit(VecInit(Seq.fill(storeSlots)(false.B)))
  // 仅复位控制位。分派时写 tag，执行时填入地址、数据和掩码，退休时整项交给 LSU。
  val storeBuffer = Reg(Vec(storeSlots, new CoreStoreReq(p)))
  val headStore = storeBuffer(sbHead)
  val sbValidMask = sbValid.asUInt
  val sbExecutedMask = sbExecuted.asUInt
  val retireFire = VecInit((0 until p.commitWidth).map(i => rob.io.retireValid(i) && rob.io.retireReady(i)))
  val sbPop = (0 until p.commitWidth).map(i => retireFire(i) && rob.io.retire(i).allocation.isStore).reduce(_ || _)
  val sbPopMask = Mux(sbPop, UIntToOH(sbHead, storeSlots), 0.U(storeSlots.W))

  // 每拍最多授权一笔。严格模式的 Store 会在已授权后继续等待 B 响应。
  val canSendStore = !halted && sbValid(sbHead) && sbExecuted(sbHead) &&
    headStore.tag.matches(rob.io.storeAuthorize)
  rob.io.postable.foreach(_ := headStore.addr(31, 28) === 0.U)
  io.mem.storeReq.valid := rob.io.storeAuthorizeValid && canSendStore
  io.mem.storeReq.bits := headStore
  rob.io.storeAuthorizeReady := canSendStore && io.mem.storeReq.ready
  rob.io.storeCompleteValid := io.mem.storeRsp.valid
  rob.io.storeComplete := io.mem.storeRsp.bits

  // 3. IQ 与执行级之间隔一拍。只有执行口能接收下一条时，才移除选中的 IQ 项。
  val iqValid = RegInit(VecInit(Seq.fill(p.iqEntries)(false.B)))
  val iqOlder = RegInit(VecInit(Seq.fill(p.iqEntries)(0.U(p.iqEntries.W))))
  val iq = Reg(Vec(p.iqEntries, new IssueEntry(p, storeSlots)))
  val iqOlderStores = Reg(Vec(p.iqEntries, UInt(storeSlots.W)))

  val execValid = RegInit(VecInit(Seq.fill(p.issueWidth)(false.B)))
  val execReq = Reg(Vec(p.issueWidth, new ExecuteRequest(p)))
  val execStoreIdx = Reg(UInt(sbBits.W))
  val execOlderStores = RegInit(0.U(storeSlots.W))
  val execHold = Wire(Vec(p.issueWidth, Bool()))

  // 4. 按程序序分派。每条指令只看组内排在自己之前的 lane，前一条停顿时后续全部停顿。
  // 不使用本拍刚释放的 IQ / Store 空位，避免把执行和退休反压串到译码级。
  val slots = Wire(Vec(p.dispatchWidth, new DispatchSlot(p, storeSlots)))
  val iqValidMask = iqValid.asUInt
  val survivingStores = sbValidMask & ~sbPopMask
  val allocateFire = VecInit((0 until p.dispatchWidth).map(i => rob.io.allocateValid(i) && rob.io.allocateReady(i)))
  for ((slot, lane) <- slots.zipWithIndex) {
    val packet = io.fetch.packets(lane)
    val d = decoder.io.d(lane)
    val alloc = rob.io.allocate(lane)
    val tag = rob.io.allocationTag(lane)
    val earlier = slots.take(lane)
    val prefixReady = if (lane == 0) !halted && !flush else allocateFire(lane - 1)
    val storesAhead = PopCount(earlier.map(_.pushStore))
    val storeSpace = (sbCount +& storesAhead) < storeSlots.U
    slot.olderInGroup := earlier.foldLeft(0.U(p.iqEntries.W))(_ | _.iqMask)
    val freeIq = ~(iqValidMask | slot.olderInGroup)

    decoder.io.inst(lane) := Mux(packet.bits.fault =/= 0.U, 0.U, packet.bits.inst)
    rob.io.allocateValid(lane) := prefixReady && packet.valid && freeIq.orR && (!d.store || storeSpace)
    alloc.pc := packet.bits.pc
    alloc.predictedNext := packet.bits.next
    alloc.rd := d.rd
    alloc.writesRd := d.writes && !d.store
    alloc.isControl := d.branch || d.jal || d.jalr
    alloc.isStore := d.store

    val writer = rename.io.dispatch(lane)
    writer.valid := allocateFire(lane)
    writer.writes := alloc.writesRd
    writer.rd := d.rd
    writer.tag := tag
    rename.io.rs(lane)(0) := d.rs1
    rename.io.rs(lane)(1) := d.rs2
    for (src <- 0 until 2) rob.io.lookup(lane)(src) := rename.io.sources(lane)(src).tag
    sourceOperand.io.used(lane)(0) := d.use1
    sourceOperand.io.used(lane)(1) := d.use2

    when(allocateFire(lane)) {
      robHistory(tag.index) := packet.bits.history
      robConditional(tag.index) := d.branch
      robJalr(tag.index) := d.jalr
    }

    slot.entry.tag := tag
    slot.entry.decoded := d
    slot.entry.pc := packet.bits.pc
    slot.entry.storeIndex := sbTail + storesAhead
    slot.operands := sourceOperand.io.operands(lane)
    slot.iqMask := Mux(allocateFire(lane), PriorityEncoderOH(freeIq), 0.U)

    // 同组 SW 在本拍末才占用写槽，后面的 LW 分派时就要把它记入依赖掩码。
    slot.pushStore := allocateFire(lane) && d.store
    slot.olderStores := earlier.foldLeft(survivingStores) { (mask, prev) =>
      mask | Mux(prev.pushStore, UIntToOH(prev.entry.storeIndex, storeSlots), 0.U)
    }
  }
  val allocatedIq = slots.map(_.iqMask).reduce(_ | _)
  sourceOperand.io.sources := rename.io.sources
  sourceOperand.io.architectural := rename.io.architectural
  sourceOperand.io.results := rob.io.results
  sourceOperand.io.writebacks := rob.io.writebacks
  io.fetch.popCount := PopCount(allocateFire)

  // ROB 在退休点重定向，剩余推测写全部撤销。已交给 LSU 的写由其独立排空。
  when(flush) {
    sbValid.foreach(_ := false.B)
    sbExecuted.foreach(_ := false.B)
    sbHead := 0.U
    sbTail := 0.U
    sbCount := 0.U
  }.otherwise {
    when(sbPop) {
      sbValid(sbHead) := false.B
      sbExecuted(sbHead) := false.B
      sbHead := sbHead + 1.U
      when(headStore.addr === "h80000000".U) { halted := true.B }
    }
    for (slot <- slots) {
      when(slot.pushStore) {
        val index = slot.entry.storeIndex
        sbValid(index) := true.B
        sbExecuted(index) := false.B
        storeBuffer(index).tag := slot.entry.tag
      }
    }
    val pushed = PopCount(slots.map(_.pushStore))
    sbTail := sbTail + pushed
    sbCount := sbCount - sbPop.asUInt + pushed
  }

  // 5. 发射。只有执行级可以接收时才消耗 grant，保留项比本拍新指令都老。
  val consumed = issueChoice.io.grant.zip(execHold).map { case (grant, hold) =>
    Mux(hold, 0.U, grant)
  }.reduce(_ | _)
  val surviving = iqValidMask & ~consumed
  val iqReadyBits = Wire(Vec(p.iqEntries, Bool()))
  for (i <- 0 until p.iqEntries) {
    // 一个空位至多分给一个 lane。没有选中时 allocatedIq(i) 为低，默认值不会写入。
    val incoming = MuxCase(slots.head, slots.tail.map(s => s.iqMask(i) -> s))
    for ((entry, src) <- Seq(iqOperandA(i), iqOperandB(i)).zipWithIndex) {
      entry.io.writebacks := rob.io.writebacks
      entry.io.clear := flush
      entry.io.prepareValid := allocatedIq(i)
      entry.io.prepare := incoming.operands(src)
    }
    // 两个源均可在写回当拍唤醒。端口和 Store 依赖在下方独立判断。
    iqReadyBits(i) := iqValid(i) && iqOperandA(i).io.ready && iqOperandB(i).io.ready

    // flush 会禁止分派，故新分配、释放和保留三者互斥。
    when(allocatedIq(i)) {
      iqValid(i) := true.B
      iq(i) := incoming.entry
      iqOlder(i) := surviving | incoming.olderInGroup
      iqOlderStores(i) := incoming.olderStores
    }.elsewhen(flush || consumed(i)) {
      iqValid(i) := false.B
      iqOlder(i) := 0.U
      iqOlderStores(i) := 0.U
    }.otherwise {
      iqOlder(i) := iqOlder(i) & surviving
      when(sbPop) { iqOlderStores(i) := iqOlderStores(i) & ~sbPopMask }
    }
  }

  // 先按指令类型生成两份候选掩码，再按端口状态决定能否参与仲裁。
  def isInteger(d: Decoded): Bool = !d.load && !d.store && !d.muldiv
  val integerCandidates = VecInit(iq.map(entry => isInteger(entry.decoded))).asUInt
  val pendingStores = sbValidMask & ~sbExecutedMask
  val lastPortCandidates = VecInit(iq.zipWithIndex.map { case (entry, i) =>
    val d = entry.decoded
    val unresolvedOlderStore = (iqOlderStores(i) & pendingStores).orR
    if (dedicatedMemory) {
      (d.load && !unresolvedOlderStore) || d.store || (d.muldiv && mulDiv.io.reqReady)
    } else {
      (!d.load || !unresolvedOlderStore) && (!d.muldiv || mulDiv.io.reqReady)
    }
  }).asUInt

  issueChoice.io.ready := iqReadyBits.asUInt
  issueChoice.io.older := iqOlder
  for (port <- 0 until p.issueWidth) {
    // 三发射有独立的访存口，可并行选指，在执行寄存器处处理停顿。
    // 一、二发射的最后一口还可接收整数指令，停顿时必须先退出竞争。
    val candidates = if (port == memPort) lastPortCandidates else integerCandidates
    val portReady = if (dedicatedMemory) !halted else !flush && !halted && !execHold(port)
    issueChoice.io.allowed(port) := Mux(portReady, candidates, 0.U)
  }

  // 6. 执行。最后一个端口共享地址产生、乘除请求和 Load 请求通路。
  execute.io.in := execReq
  val memActive = !flush && execValid(memPort)
  val memReq = execReq(memPort)
  val memOut = execute.io.out(memPort)
  val memAddr = memOut.addr

  // Store 在执行级算好对齐后的地址、数据和字节掩码，写入对应的 Store Buffer 槽位
  val storeExecFire = memActive && memReq.d.store
  val storeFn = memReq.d.fn(1, 0)
  val storeBaseMask = Mux(storeFn === 0.U, 1.U(4.W), Mux(storeFn === 1.U, 3.U(4.W), 15.U(4.W)))
  val storeShift = Cat(memAddr(1, 0), 0.U(3.W))
  when(storeExecFire) {
    sbExecuted(execStoreIdx) := true.B
    val store = storeBuffer(execStoreIdx)
    store.addr := memAddr
    store.data := (memReq.b << storeShift)(31, 0)
    store.mask := (storeBaseMask << memAddr(1, 0))(3, 0)
  }

  // MulDiv 在空闲时接收来自访存/长延迟发射口的乘除请求
  mulDiv.io.reqValid := memActive && memReq.d.muldiv
  mulDiv.io.req.tag := memReq.tag
  mulDiv.io.req.a := memReq.a
  mulDiv.io.req.b := memReq.b
  mulDiv.io.req.fn := memReq.d.fn

  // 只看分派时位于该 Load 之前的 Store。部分覆盖也随请求锁存，未覆盖字节由 LSU 补齐。
  // 这样较年轻的 Load 不会因部分重叠占住端口，阻塞尚未执行的更老访存。
  val forward = Module(new StoreForward(storeSlots))
  forward.io.head := sbHead
  forward.io.live := execOlderStores & sbValidMask & sbExecutedMask
  forward.io.addr := memAddr
  for ((row, store) <- forward.io.rows.zip(storeBuffer)) {
    row.addr := store.addr
    row.data := store.data
    row.mask := store.mask
  }

  io.mem.loadReq.valid := memActive && memReq.d.load
  io.mem.loadReq.bits.forwarded := forward.io.bytes
  // 单完成口时乘除单元无法停顿，让 Load 保持在 LoadQueue 中。
  io.mem.loadRsp.ready := !flush && !((p.issueWidth == 1).B && mulDiv.io.rspValid)
  io.mem.loadReq.bits.tag := memReq.tag
  io.mem.loadReq.bits.addr := memAddr
  io.mem.loadReq.bits.fn := memReq.d.fn
  when(io.mem.loadReq.fire) {
    loadOffset(memReq.tag.index) := memAddr(1, 0)
    loadFn(memReq.tag.index) := memReq.d.fn
  }

  // 外部 Load 响应按原偏移和 fn 做字节/半字扩展
  val loadRspIndex = io.mem.loadRsp.bits.tag.index
  loadRspFormatter.io.word := io.mem.loadRsp.bits.word
  loadRspFormatter.io.offset := loadOffset(loadRspIndex)
  loadRspFormatter.io.fn := loadFn(loadRspIndex)

  // 7. 完成口仲裁。MulDiv 不能反压，Load 只有握手时才占用完成口。
  val loadResult = io.mem.loadRsp
  val memOp = memReq.d
  for ((completion, port) <- rob.io.complete.zipWithIndex) {
    val takeMul = (port == mulDivPort).B && mulDiv.io.rspValid
    val takeLoad = (port == memPort).B && loadResult.fire
    val fromExecute = if (port == memPort) memActive && isInteger(memOp) else true.B

    // 乘除、Load 和整数运算中只选一个。前两者的返回 tag 与本拍执行的指令无关。
    completion.valid := false.B
    completion.bits := 0.U.asTypeOf(completion.bits)
    when(takeMul) {
      completion.valid := !flush
      completion.bits.tag := mulDiv.io.rsp.tag
      completion.bits.data := mulDiv.io.rsp.data
    }.elsewhen(takeLoad) {
      completion.valid := true.B
      completion.bits.tag := loadResult.bits.tag
      completion.bits.data := loadRspFormatter.io.value
    }.elsewhen(fromExecute) {
      completion.valid := !flush && execValid(port)
      completion.bits := execute.io.out(port)
    }

    // 整数运算要等到本拍可写回。Load 和乘除请求被接收后就能让出执行口。
    if (port == memPort) {
      val accepted = MuxCase(!loadResult.valid && !takeMul, Seq(
        memOp.store  -> true.B, // 只需写入已分配的推测槽
        memOp.muldiv -> mulDiv.io.reqReady,
        memOp.load   -> io.mem.loadReq.ready
      ))
      execHold(port) := memActive && !accepted
    } else {
      execHold(port) := execValid(port) && takeMul
    }
  }

  // 等待中的 Load 保留执行寄存器，同时剔除本拍已提交的 Store 位。
  when(flush) {
    for (port <- 0 until p.issueWidth) {
      execValid(port) := false.B
    }
    execOlderStores := 0.U
  }.otherwise {
    for (port <- 0 until p.issueWidth) {
      val grant = issueChoice.io.grant(port)
      val grantAny = grant.orR
      when(!execHold(port)) {
        execValid(port) := grantAny
        when(grantAny) {
          val issued = Mux1H(grant, iq)
          execReq(port).tag := issued.tag
          execReq(port).d := issued.decoded
          execReq(port).pc := issued.pc
          execReq(port).a := Mux1H(grant.asBools, iqOperandA.map(_.io.data))
          execReq(port).b := Mux1H(grant.asBools, iqOperandB.map(_.io.data))
          if (port == memPort) {
            execStoreIdx := issued.storeIndex
            execOlderStores := Mux1H(grant, iqOlderStores) & ~sbPopMask
          }
        }
      }.elsewhen((port == memPort).B && sbPop) {
        execOlderStores := execOlderStores & ~sbPopMask
      }
    }
  }

  // 8. 按序退休并训练预测器
  for (lane <- 0 until p.commitWidth) {
    val retireBits = rob.io.retire(lane)
    rob.io.retireReady(lane) := !halted
    rename.io.retire(lane).valid := retireFire(lane)
    rename.io.retire(lane).writes := retireBits.allocation.writesRd
    rename.io.retire(lane).rd := retireBits.allocation.rd
    rename.io.retire(lane).tag := retireBits.tag
    rename.io.retire(lane).data := retireBits.data
  }

  // 预测器每拍只有一个训练口。逆序连接使较老的 lane 0 在两条分支同时退休时优先。
  io.fetch.train.valid := false.B
  io.fetch.train.bits := 0.U.asTypeOf(io.fetch.train.bits)
  for (i <- (0 until p.commitWidth).reverse) {
    val retireBits = rob.io.retire(i)
    val index = retireBits.tag.index
    when(retireFire(i) && (robConditional(index) || robJalr(index))) {
      io.fetch.train.valid := true.B
      io.fetch.train.bits.pc := retireBits.allocation.pc
      io.fetch.train.bits.target := retireBits.actualNext
      io.fetch.train.bits.taken := retireBits.taken
      io.fetch.train.bits.conditional := robConditional(index)
      io.fetch.train.bits.history := robHistory(index)
    }
  }
}
