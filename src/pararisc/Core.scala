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
  val loadRsp = Flipped(Valid(new CoreLoadRsp(p)))
  val storeReq = Decoupled(new CoreStoreReq(p))
  val storeRsp = Flipped(Valid(new RobTag(p)))
  val flush = Output(Bool())
}

/** 多发射乱序执行、按序提交 RV32IM 核心。
  * 分派和退休宽度、发射口数、ROB 深度和 IQ 容量均由 BackendConfig 参数驱动。
  */
class Core(p: BackendConfig = BackendConfig()) extends Module {
  val io = IO(new Bundle {
    val fetch = new CoreFetchIO(p)
    val mem = new CoreMemIO(p)
    val halted = Output(Bool())
  })

  private val storeSlots = 8
  private val memPort = p.issueWidth - 1

  // ---------------------------------------------------------------------------
  // 1. 子模块例化与全局控制寄存器
  // ---------------------------------------------------------------------------
  val decoder = Module(new Decoder(p))
  val rename = Module(new Rename(p))
  val rob = Module(new ReorderBuffer(p))
  val sourceOperand = Module(new SourceOperand(p))
  val issueChoice = Module(new IssueChoice(p))
  val execute = Module(new Execute(p))
  val mulDiv = Module(new MulDiv(p))
  val iqOperandA = Seq.fill(p.iqEntries)(Module(new OperandEntry(p)))
  val iqOperandB = Seq.fill(p.iqEntries)(Module(new OperandEntry(p)))
  val forwardFormatter = Module(new LocalLoadValue)
  val loadRspFormatter = Module(new LocalLoadValue)

  val halted = RegInit(false.B)
  val flush = rob.io.redirect.valid

  io.halted := halted
  io.fetch.redirect := rob.io.redirect
  io.mem.flush := flush
  mulDiv.io.kill := flush

  // 当前在 ROB 退休点执行分支重定向，暂不启用 RAT 检查点早期恢复
  rename.io.flush := flush
  rename.io.save.valid := false.B
  rename.io.save.bits.slot := 0.U
  rename.io.save.bits.lane := 0.U
  rename.io.restore.valid := false.B
  rename.io.restore.bits := 0.U
  rename.io.release := 0.U

  // 每个 ROB 槽位的轻量补充信息：用于分支训练和 Load 字节扩展
  val robHistory = Reg(Vec(p.robEntries, UInt(2.W)))
  val robConditional = Reg(Vec(p.robEntries, Bool()))
  val robJalr = Reg(Vec(p.robEntries, Bool()))
  val loadOffset = Reg(Vec(p.robEntries, UInt(2.W)))
  val loadFn = Reg(Vec(p.robEntries, UInt(3.W)))

  // ---------------------------------------------------------------------------
  // 2. Store Buffer（8 格环形队列：维护写地址/数据、前递给 Load 及按序提交）
  // ---------------------------------------------------------------------------
  val sbHead = RegInit(0.U(3.W))
  val sbTail = RegInit(0.U(3.W))
  val sbCount = RegInit(0.U(4.W))
  val sbValid = RegInit(VecInit(Seq.fill(storeSlots)(false.B)))
  val sbExecuted = RegInit(VecInit(Seq.fill(storeSlots)(false.B)))
  val sbTag = Reg(Vec(storeSlots, new RobTag(p)))
  val sbAddr = Reg(Vec(storeSlots, UInt(32.W)))
  val sbData = Reg(Vec(storeSlots, UInt(32.W)))
  val sbMask = Reg(Vec(storeSlots, UInt(4.W)))

  val sbValidMask = sbValid.asUInt
  val sbExecutedMask = sbExecuted.asUInt
  val sbHasFree0 = sbCount < storeSlots.U
  val sbHasFree1 = sbCount < (storeSlots - 1).U

  val sbPop = rob.io.retire(0).fire && rob.io.retire(0).bits.allocation.isStore
  val sbPopMask = Mux(sbPop, UIntToOH(sbHead, storeSlots), 0.U(storeSlots.W))

  val headStoreReady =
    sbValid(sbHead) &&
    sbExecuted(sbHead) &&
    sbTag(sbHead).matches(rob.io.storeAuthorize.bits)

  io.mem.storeReq.valid := rob.io.storeAuthorize.valid && headStoreReady && !halted
  io.mem.storeReq.bits.tag := sbTag(sbHead)
  io.mem.storeReq.bits.addr := sbAddr(sbHead)
  io.mem.storeReq.bits.data := sbData(sbHead)
  io.mem.storeReq.bits.mask := sbMask(sbHead)
  rob.io.storeAuthorize.ready := headStoreReady && io.mem.storeReq.ready && !halted
  rob.io.storeComplete := io.mem.storeRsp

  // ---------------------------------------------------------------------------
  // 3. IQ 状态与执行级流水寄存器声明（发射与执行之间隔一拍寄存器，避免组合环）
  // ---------------------------------------------------------------------------
  val iqValid = RegInit(VecInit(Seq.fill(p.iqEntries)(false.B)))
  val iqOlder = RegInit(VecInit(Seq.fill(p.iqEntries)(0.U(p.iqEntries.W))))
  val iqTag = Reg(Vec(p.iqEntries, new RobTag(p)))
  val iqDecoded = Reg(Vec(p.iqEntries, new Decoded))
  val iqPc = Reg(Vec(p.iqEntries, UInt(32.W)))
  val iqStoreIdx = Reg(Vec(p.iqEntries, UInt(3.W)))
  val iqOlderStores = Reg(Vec(p.iqEntries, UInt(storeSlots.W)))

  val execValid = RegInit(VecInit(Seq.fill(p.issueWidth)(false.B)))
  val execReq = Reg(Vec(p.issueWidth, new ExecuteRequest(p)))
  val execStoreIdx = Reg(UInt(3.W))
  val execOlderStores = RegInit(0.U(storeSlots.W))
  val execHold = Wire(Vec(p.issueWidth, Bool()))

  // ---------------------------------------------------------------------------
  // 4. 分派级（2 路前缀译码、重命名、操作数读取、分配 ROB 与 Store Buffer）
  // ---------------------------------------------------------------------------
  val iqValidMask = iqValid.asUInt
  val iqFreeBits0 = ~iqValidMask
  val iqHasFree0 = iqFreeBits0.orR
  val iqFreeSlot0 = PriorityEncoder(iqFreeBits0)
  val iqFreeMask0 = Mux(iqHasFree0, UIntToOH(iqFreeSlot0, p.iqEntries), 0.U(p.iqEntries.W))

  val iqFreeBits1 = iqFreeBits0 & ~iqFreeMask0
  val iqHasFree1 = iqFreeBits1.orR
  val iqFreeSlot1 = PriorityEncoder(iqFreeBits1)
  val iqFreeMask1 = Mux(iqHasFree1, UIntToOH(iqFreeSlot1, p.iqEntries), 0.U(p.iqEntries.W))

  val dispatchFire = Wire(Vec(p.dispatchWidth, Bool()))
  for (lane <- 0 until p.dispatchWidth) {
    val packet = io.fetch.packets(lane)
    val packetFault = packet.bits.fault =/= 0.U
    val d = decoder.io.d(lane)
    decoder.io.inst(lane) := Mux(packetFault, 0.U, packet.bits.inst)

    val canDispatch = Wire(Bool())
    if (lane == 0) {
      val sbOk = !d.store || sbHasFree0
      canDispatch := !halted && !flush && packet.valid && iqHasFree0 && sbOk
    } else {
      val sbOk = !d.store || Mux(decoder.io.d(0).store, sbHasFree1, sbHasFree0)
      canDispatch := dispatchFire(0) && packet.valid && iqHasFree1 && sbOk
    }

    rob.io.allocate(lane).valid := canDispatch
    rob.io.allocate(lane).bits.pc := packet.bits.pc
    rob.io.allocate(lane).bits.predictedNext := packet.bits.next
    rob.io.allocate(lane).bits.rd := d.rd
    rob.io.allocate(lane).bits.writesRd := d.writes && !d.store
    rob.io.allocate(lane).bits.isControl := d.branch || d.jal || d.jalr
    rob.io.allocate(lane).bits.isStore := d.store

    dispatchFire(lane) := rob.io.allocate(lane).valid && rob.io.allocate(lane).ready

    rename.io.rs(lane)(0) := d.rs1
    rename.io.rs(lane)(1) := d.rs2
    rename.io.dispatch(lane).valid := dispatchFire(lane)
    rename.io.dispatch(lane).writes := d.writes && !d.store
    rename.io.dispatch(lane).rd := d.rd
    rename.io.dispatch(lane).tag := rob.io.allocationTag(lane)

    rob.io.lookup(lane)(0) := rename.io.sources(lane)(0).tag
    rob.io.lookup(lane)(1) := rename.io.sources(lane)(1).tag

    sourceOperand.io.used(lane)(0) := d.use1
    sourceOperand.io.used(lane)(1) := d.use2

    when(dispatchFire(lane)) {
      val robIndex = rob.io.allocationTag(lane).index
      robHistory(robIndex) := packet.bits.history
      robConditional(robIndex) := d.branch
      robJalr(robIndex) := d.jalr
    }
  }

  sourceOperand.io.sources := rename.io.sources
  sourceOperand.io.architectural := rename.io.architectural
  sourceOperand.io.results := rob.io.results
  sourceOperand.io.writebacks := rob.io.writebacks
  io.fetch.popCount := PopCount(dispatchFire)

  // 计算每条分派 Store 对应的 Store Buffer 槽位和掩码，并更新队列状态
  val lane0Store = dispatchFire(0) && decoder.io.d(0).store
  val lane1Store =
    if (p.dispatchWidth == 2) dispatchFire(1) && decoder.io.d(1).store else false.B

  val sbSlot0 = sbTail
  val sbSlot1 = sbTail + lane0Store.asUInt
  val sbAlloc0Mask = Mux(lane0Store, UIntToOH(sbSlot0, storeSlots), 0.U(storeSlots.W))

  val sbSnapshot0 = sbValidMask & ~sbPopMask
  val sbSnapshot1 = sbSnapshot0 | sbAlloc0Mask

  when(flush) {
    for (i <- 0 until storeSlots) {
      sbValid(i) := false.B
      sbExecuted(i) := false.B
    }
    sbHead := 0.U
    sbTail := 0.U
    sbCount := 0.U
  }.otherwise {
    when(sbPop) {
      sbValid(sbHead) := false.B
      sbExecuted(sbHead) := false.B
      sbHead := sbHead + 1.U
      when(sbAddr(sbHead) === "h80000000".U) {
        halted := true.B
      }
    }

    when(lane0Store) {
      sbValid(sbSlot0) := true.B
      sbExecuted(sbSlot0) := false.B
      sbTag(sbSlot0) := rob.io.allocationTag(0)
    }

    if (p.dispatchWidth == 2) {
      when(lane1Store) {
        sbValid(sbSlot1) := true.B
        sbExecuted(sbSlot1) := false.B
        sbTag(sbSlot1) := rob.io.allocationTag(1)
      }
    }

    val sbPushCount = lane0Store.asUInt +& lane1Store.asUInt
    sbTail := sbTail + sbPushCount
    sbCount := sbCount - sbPop.asUInt + sbPushCount
  }

  // ---------------------------------------------------------------------------
  // 5. IQ 唤醒、年龄矩阵与多口发射仲裁
  // ---------------------------------------------------------------------------
  val iqReadyBits = Wire(Vec(p.iqEntries, Bool()))
  val unresolvedOlderStore = Wire(Vec(p.iqEntries, Bool()))

  for (i <- 0 until p.iqEntries) {
    val alloc0Hit = dispatchFire(0) && (iqFreeSlot0 === i.U)
    val alloc1Hit =
      if (p.dispatchWidth == 2) dispatchFire(1) && (iqFreeSlot1 === i.U) else false.B
    val allocHit = alloc0Hit || alloc1Hit

    iqOperandA(i).io.writebacks := rob.io.writebacks
    iqOperandA(i).io.clear := flush
    iqOperandA(i).io.prepare.valid := allocHit
    iqOperandA(i).io.prepare.bits := Mux(
      alloc1Hit,
      sourceOperand.io.operands(1)(0),
      sourceOperand.io.operands(0)(0)
    )

    iqOperandB(i).io.writebacks := rob.io.writebacks
    iqOperandB(i).io.clear := flush
    iqOperandB(i).io.prepare.valid := allocHit
    iqOperandB(i).io.prepare.bits := Mux(
      alloc1Hit,
      sourceOperand.io.operands(1)(1),
      sourceOperand.io.operands(0)(1)
    )

    iqReadyBits(i) := iqValid(i) && iqOperandA(i).io.ready && iqOperandB(i).io.ready
    unresolvedOlderStore(i) := (iqOlderStores(i) & sbValidMask & ~sbPopMask & ~sbExecutedMask).orR
  }

  issueChoice.io.ready := iqReadyBits.asUInt
  issueChoice.io.older := iqOlder

  for (port <- 0 until p.issueWidth) {
    val allowedBits = Wire(Vec(p.iqEntries, Bool()))
    for (i <- 0 until p.iqEntries) {
      val d = iqDecoded(i)
      val portReady = !flush && !halted && !execHold(port)
      if (port < memPort) {
        allowedBits(i) := portReady && !d.load && !d.store && !d.muldiv
      } else if (p.issueWidth == 3) {
        val isMemOrMulDiv =
          (d.load && !unresolvedOlderStore(i)) ||
          d.store ||
          (d.muldiv && mulDiv.io.req.ready)
        allowedBits(i) := portReady && isMemOrMulDiv
      } else {
        val canRunOnMemPort =
          (!d.load || !unresolvedOlderStore(i)) &&
          (!d.muldiv || mulDiv.io.req.ready)
        allowedBits(i) := portReady && canRunOnMemPort
      }
    }
    issueChoice.io.allowed(port) := allowedBits.asUInt
  }

  val iqConsumedMask = issueChoice.io.grant.reduce(_ | _)
  val survivingIqMask = iqValidMask & ~iqConsumedMask

  val alloc0Mask = Mux(dispatchFire(0), iqFreeMask0, 0.U(p.iqEntries.W))
  val alloc1Mask =
    if (p.dispatchWidth == 2) Mux(dispatchFire(1), iqFreeMask1, 0.U(p.iqEntries.W))
    else 0.U(p.iqEntries.W)

  when(flush) {
    for (i <- 0 until p.iqEntries) {
      iqValid(i) := false.B
      iqOlder(i) := 0.U
      iqOlderStores(i) := 0.U
    }
  }.otherwise {
    for (i <- 0 until p.iqEntries) {
      val alloc0Hit = dispatchFire(0) && (iqFreeSlot0 === i.U)
      val alloc1Hit =
        if (p.dispatchWidth == 2) dispatchFire(1) && (iqFreeSlot1 === i.U) else false.B

      when(alloc0Hit) {
        iqValid(i) := true.B
        iqOlder(i) := survivingIqMask
        iqTag(i) := rob.io.allocationTag(0)
        iqDecoded(i) := decoder.io.d(0)
        iqPc(i) := io.fetch.packets(0).bits.pc
        iqStoreIdx(i) := sbSlot0
        iqOlderStores(i) := sbSnapshot0
      }.elsewhen(alloc1Hit) {
        iqValid(i) := true.B
        iqOlder(i) := survivingIqMask | alloc0Mask
        iqTag(i) := rob.io.allocationTag(1)
        iqDecoded(i) := decoder.io.d(1)
        iqPc(i) := io.fetch.packets(1).bits.pc
        iqStoreIdx(i) := sbSlot1
        iqOlderStores(i) := sbSnapshot1
      }.elsewhen(iqConsumedMask(i)) {
        iqValid(i) := false.B
        iqOlder(i) := 0.U
        iqOlderStores(i) := 0.U
      }.otherwise {
        iqOlder(i) := iqOlder(i) & survivingIqMask
        when(sbPop) {
          iqOlderStores(i) := iqOlderStores(i) & ~sbPopMask
        }
      }
    }
  }

  // ---------------------------------------------------------------------------
  // 6. 执行级、乘除法、Store Buffer 前递与 ROB 完成写回
  // ---------------------------------------------------------------------------
  val iqOperandAData = Wire(Vec(p.iqEntries, UInt(32.W)))
  val iqOperandBData = Wire(Vec(p.iqEntries, UInt(32.W)))
  for (i <- 0 until p.iqEntries) {
    iqOperandAData(i) := iqOperandA(i).io.data
    iqOperandBData(i) := iqOperandB(i).io.data
  }

  for (port <- 0 until p.issueWidth) {
    execute.io.in(port) := execReq(port)
  }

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
    sbAddr(execStoreIdx) := memAddr
    sbData(execStoreIdx) := (memReq.b << storeShift)(31, 0)
    sbMask(execStoreIdx) := (storeBaseMask << memAddr(1, 0))(3, 0)
  }

  // MulDiv 在空闲时接收来自访存/长延迟发射口的乘除请求
  mulDiv.io.req.valid := memActive && memReq.d.muldiv
  mulDiv.io.req.bits.tag := memReq.tag
  mulDiv.io.req.bits.a := memReq.a
  mulDiv.io.req.bits.b := memReq.b
  mulDiv.io.req.bits.fn := memReq.d.fn

  // Load 逐字节查找更老 Store Buffer 中最年轻的匹配项，判断是否能全量前递
  val liveOlderStores = execOlderStores & sbValidMask & ~sbPopMask
  val forwardMaskBits = Wire(Vec(4, Bool()))
  val forwardBytes = Wire(Vec(4, UInt(8.W)))
  val sbAges = Wire(Vec(storeSlots, UInt(3.W)))
  for (j <- 0 until storeSlots) {
    sbAges(j) := j.U(3.W) - sbHead
  }

  for (b <- 0 until 4) {
    val byteMatch = Wire(Vec(storeSlots, Bool()))
    val youngestMatch = Wire(Vec(storeSlots, Bool()))
    val slotBytes = Wire(Vec(storeSlots, UInt(8.W)))

    for (j <- 0 until storeSlots) {
      byteMatch(j) :=
        liveOlderStores(j) &&
        sbValid(j) &&
        sbExecuted(j) &&
        sbAddr(j)(31, 2) === memAddr(31, 2) &&
        sbMask(j)(b)
      slotBytes(j) := sbData(j)(8 * b + 7, 8 * b)
    }

    for (j <- 0 until storeSlots) {
      val newerVec = Wire(Vec(storeSlots, Bool()))
      for (k <- 0 until storeSlots) {
        if (j == k) {
          newerVec(k) := false.B
        } else {
          newerVec(k) := byteMatch(k) && (sbAges(k) > sbAges(j))
        }
      }
      youngestMatch(j) := byteMatch(j) && !newerVec.asUInt.orR
    }

    forwardMaskBits(b) := byteMatch.asUInt.orR
    forwardBytes(b) := Mux1H(youngestMatch, slotBytes)
  }

  val forwardMask = forwardMaskBits.asUInt
  val forwardWord = Cat(forwardBytes(3), forwardBytes(2), forwardBytes(1), forwardBytes(0))
  val loadFnLow = memReq.d.fn(1, 0)
  val loadBaseMask = Mux(loadFnLow === 0.U, 1.U(4.W), Mux(loadFnLow === 1.U, 3.U(4.W), 15.U(4.W)))
  val loadReadMask = (loadBaseMask << memAddr(1, 0))(3, 0)
  val loadFullyForwarded = (forwardMask & loadReadMask) === loadReadMask
  val loadNoOverlap = (forwardMask & loadReadMask) === 0.U

  forwardFormatter.io.word := forwardWord
  forwardFormatter.io.offset := memAddr(1, 0)
  forwardFormatter.io.fn := memReq.d.fn

  // 无法前递且不与在途 Store 重叠的 Load，发往外部访存系统
  io.mem.loadReq.valid := memActive && memReq.d.load && loadNoOverlap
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

  // 将各口执行结果、MulDiv 响应和外部 Load 响应接入 ROB.complete
  for (port <- 0 until p.issueWidth) {
    rob.io.complete(port).valid := false.B
    rob.io.complete(port).bits := 0.U.asTypeOf(rob.io.complete(port).bits)
  }

  val mulDivPort = if (p.issueWidth == 3) 1 else 0
  val execDone = Wire(Vec(p.issueWidth, Bool()))

  for (port <- 0 until p.issueWidth) {
    if (port < memPort) {
      val portActive = !flush && execValid(port)
      if (port == mulDivPort) {
        when(mulDiv.io.rsp.valid) {
          rob.io.complete(port).valid := !flush
          rob.io.complete(port).bits.tag := mulDiv.io.rsp.bits.tag
          rob.io.complete(port).bits.data := mulDiv.io.rsp.bits.data
          execDone(port) := false.B
        }.otherwise {
          rob.io.complete(port).valid := portActive
          rob.io.complete(port).bits := execute.io.out(port)
          execDone(port) := true.B
        }
      } else {
        rob.io.complete(port).valid := portActive
        rob.io.complete(port).bits := execute.io.out(port)
        execDone(port) := true.B
      }
    } else {
      val mulDivBlocksMem = (p.issueWidth == 1).B && mulDiv.io.rsp.valid
      val memCompleteBusy = io.mem.loadRsp.valid || mulDivBlocksMem

      when(io.mem.loadRsp.valid) {
        rob.io.complete(port).valid := !flush
        rob.io.complete(port).bits.tag := io.mem.loadRsp.bits.tag
        rob.io.complete(port).bits.data := loadRspFormatter.io.value
      }.elsewhen(mulDivBlocksMem) {
        rob.io.complete(port).valid := !flush
        rob.io.complete(port).bits.tag := mulDiv.io.rsp.bits.tag
        rob.io.complete(port).bits.data := mulDiv.io.rsp.bits.data
      }.elsewhen(memActive && memReq.d.load && loadFullyForwarded) {
        rob.io.complete(port).valid := true.B
        rob.io.complete(port).bits := memOut
        rob.io.complete(port).bits.data := forwardFormatter.io.value
      }.elsewhen(memActive && !memReq.d.load && !memReq.d.store && !memReq.d.muldiv) {
        rob.io.complete(port).valid := true.B
        rob.io.complete(port).bits := memOut
      }

      when(!memActive) {
        execDone(port) := true.B
      }.elsewhen(memReq.d.store) {
        execDone(port) := true.B
      }.elsewhen(memReq.d.muldiv) {
        execDone(port) := mulDiv.io.req.ready
      }.elsewhen(memReq.d.load) {
        when(loadFullyForwarded) {
          execDone(port) := !memCompleteBusy
        }.elsewhen(loadNoOverlap) {
          execDone(port) := io.mem.loadReq.ready
        }.otherwise {
          execDone(port) := false.B
        }
      }.otherwise {
        execDone(port) := !memCompleteBusy
      }
    }
    execHold(port) := execValid(port) && !execDone(port)
  }

  // 更新执行级流水寄存器；部分重叠的 Load 在保持期间同步剔除已提交的 Store 位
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
          execReq(port).tag := Mux1H(grant, iqTag)
          execReq(port).d := Mux1H(grant, iqDecoded)
          execReq(port).pc := Mux1H(grant, iqPc)
          execReq(port).a := Mux1H(grant, iqOperandAData)
          execReq(port).b := Mux1H(grant, iqOperandBData)
          if (port == memPort) {
            execStoreIdx := Mux1H(grant, iqStoreIdx)
            execOlderStores := Mux1H(grant, iqOlderStores) & ~sbPopMask
          }
        }
      }.elsewhen((port == memPort).B && sbPop) {
        execOlderStores := execOlderStores & ~sbPopMask
      }
    }
  }

  // ---------------------------------------------------------------------------
  // 7. 退休级与分支预测器训练
  // ---------------------------------------------------------------------------
  for (lane <- 0 until p.commitWidth) {
    val retirePort = rob.io.retire(lane)
    retirePort.ready := !halted
    rename.io.retire(lane).valid := retirePort.fire
    rename.io.retire(lane).writes := retirePort.bits.allocation.writesRd
    rename.io.retire(lane).rd := retirePort.bits.allocation.rd
    rename.io.retire(lane).tag := retirePort.bits.tag
    rename.io.retire(lane).data := retirePort.bits.data
  }

  val train0Idx = rob.io.retire(0).bits.tag.index
  val train0Valid = rob.io.retire(0).fire && (robConditional(train0Idx) || robJalr(train0Idx))

  io.fetch.train.valid := false.B
  io.fetch.train.bits := 0.U.asTypeOf(io.fetch.train.bits)

  when(train0Valid) {
    io.fetch.train.valid := true.B
    io.fetch.train.bits.pc := rob.io.retire(0).bits.allocation.pc
    io.fetch.train.bits.target := rob.io.retire(0).bits.actualNext
    io.fetch.train.bits.taken := rob.io.retire(0).bits.taken
    io.fetch.train.bits.conditional := robConditional(train0Idx)
    io.fetch.train.bits.history := robHistory(train0Idx)
  }.elsewhen(if (p.commitWidth == 2) {
    val train1Idx = rob.io.retire(1).bits.tag.index
    rob.io.retire(1).fire && (robConditional(train1Idx) || robJalr(train1Idx))
  } else false.B) {
    if (p.commitWidth == 2) {
      val train1Idx = rob.io.retire(1).bits.tag.index
      io.fetch.train.valid := true.B
      io.fetch.train.bits.pc := rob.io.retire(1).bits.allocation.pc
      io.fetch.train.bits.target := rob.io.retire(1).bits.actualNext
      io.fetch.train.bits.taken := rob.io.retire(1).bits.taken
      io.fetch.train.bits.conditional := robConditional(train1Idx)
      io.fetch.train.bits.history := robHistory(train1Idx)
    }
  }
}
