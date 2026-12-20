//整个 CPU 连接内部访存系统和外部内存的桥梁
package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.{MemPort, MemReq}
import scala.language.reflectiveCalls

/** 负责：
- I-Cache 和 D-Cache 请求仲裁
- 记录在途请求归属
- 将内部请求转换为 AXI4-Lite
- 将外部响应送回对应模块 */

/* 与 CourseTop 同名、同宽的五个 AXI4-Lite 通道，方向从主机看。 */
class AxiLite extends Bundle { //定义外部 AXI 接口
  val araddr = Output(UInt(32.W))
  val arvalid = Output(Bool())
  val arready = Input(Bool())

  val rdata = Input(UInt(32.W))
  val rresp = Input(UInt(2.W))
  val rvalid = Input(Bool())
  val rready = Output(Bool())

  val awaddr = Output(UInt(32.W))
  val awvalid = Output(Bool())
  val awready = Input(Bool())

  val wdata = Output(UInt(32.W))
  val wstrb = Output(UInt(4.W))
  val wvalid = Output(Bool())
  val wready = Input(Bool())

  val bresp = Input(UInt(2.W))
  val bvalid = Input(Bool())
  val bready = Output(Bool())
}

/** 每笔事务存一位，分别用于记录来源或读写方向。队尾可以有一笔尚未发出的请求。 */
private[pararisc] class ResponseOrder(depth: Int) extends Module {  //每个元素1bit的 环形FIFO ，记录请求的归属或读写方向。队尾可以有一笔尚未发出的请求。
  require(depth > 0, "maxOutstanding must be positive")
  val io = IO(new Bundle {
    val enq = Flipped(Decoupled(Bool()))
    val deq = Decoupled(Bool())
    val pending = Input(Bool())
  })

  val entries = Reg(Vec(depth, Bool()))
  val head = Counter(depth)
  val tail = Counter(depth)
  val count = RegInit(0.U(log2Ceil(depth + 1).W))

  // 预留的尾项也计入容量，但只有真正发出的请求可以接收响应。
  io.deq.valid := !reset.asBool && count > io.pending.asUInt
  io.deq.bits := entries(head.value)
  io.enq.ready := !reset.asBool && (count < depth.U || io.deq.fire)
  when(io.enq.fire) {
    entries(tail.value) := io.enq.bits
    tail.inc()
  }
  when(io.deq.fire) { head.inc() }
  when(io.enq.fire =/= io.deq.fire) {
    count := Mux(io.enq.fire, count + 1.U, count - 1.U)
  }
  assert(count <= depth.U && (!io.pending || count =/= 0.U))
}

/** I-Cache、D-Cache 各提供一个有序 MemPort。每拍最多接收一个请求。 */
class MemoryController(maxOutstanding: Int = Bus.DefaultOutstanding) extends Module { //opt:轮流仲裁 Round-Robin 可以防止饥饿
  val io = IO(new Bundle {
    val instruction = Flipped(new MemPort)
    val data = Flipped(new MemPort)
    val mem = new MemPort
    val idle = Output(Bool())
  })

  val running = !reset.asBool
  val fetch = io.instruction.req
  val data = io.data.req
  val preferData = RegInit(false.B)
  val chooseData = data.valid && (!fetch.valid || preferData)
  val requesting = fetch.valid || data.valid

  // 接受时就预留一个归属位，包含尚未送往适配器的请求。队满时允许同拍出入。
  val owners = Module(new ResponseOrder(maxOutstanding))
  val pending = RegInit(false.B)
  val request = Reg(new MemReq)
  owners.io.pending := pending
  io.mem.req.valid := running && pending
  io.mem.req.bits := request
  val canAccept = running && (!pending || io.mem.req.ready) && owners.io.enq.ready
  fetch.ready := canAccept && !chooseData
  data.ready := canAccept && chooseData

  val accepted = fetch.fire || data.fire
  owners.io.enq.valid := accepted
  owners.io.enq.bits := chooseData
  when(accepted) {
    request := Mux(chooseData, data.bits, fetch.bits)
    request.write := chooseData && data.bits.write
    preferData := !chooseData
    pending := true.B
  }.elsewhen(io.mem.req.fire) {
    pending := false.B
  }
  when(fetch.fire) { assert(!fetch.bits.write, "Instruction fetch must be read-only") }

  // 已送出请求才有资格接收响应。归属由队首决定，不能跟随本拍的仲裁选择。
  val toData = owners.io.deq.bits
  val awaiting = owners.io.deq.valid
  io.instruction.rsp.valid := awaiting && !toData && io.mem.rsp.valid
  io.data.rsp.valid := awaiting && toData && io.mem.rsp.valid
  io.instruction.rsp.bits := io.mem.rsp.bits
  io.data.rsp.bits := io.mem.rsp.bits
  io.mem.rsp.ready := awaiting && Mux(toData, io.data.rsp.ready, io.instruction.rsp.ready)
  owners.io.deq.ready := io.mem.rsp.fire
  io.idle := running && !requesting && !pending && !awaiting
}

/** 将有序请求转为 AXI4-Lite。读响应和写响应可以交错到达，按请求顺序交付。 */
class AxiAdapter(maxOutstanding: Int = Bus.DefaultOutstanding) extends Module {
  val io = IO(new Bundle {
    val mem = Flipped(new MemPort)
    val axi = new AxiLite
  })

  val running = !reset.asBool
  val axi = io.axi
  val pending = RegInit(false.B)
  val request = Reg(new MemReq)
  val awSent = RegInit(false.B)
  val wSent = RegInit(false.B)
  val directions = Module(new ResponseOrder(maxOutstanding))
  directions.io.pending := pending

  // 上游已根据字节偏移移好数据和写掩码，AXI 只传输对齐的整字地址。
  val address = Cat(request.addr(31, 2), 0.U(2.W))
  axi.araddr := address
  axi.awaddr := address
  axi.wdata := request.data
  // 不能把 0x80000001..3 的异常写对齐成合法的退出。零掩码让课程从机返回 SLVERR。
  val exitAlias = address === "h80000000".U && request.addr(1, 0).orR
  axi.wstrb := Mux(exitAlias, 0.U, request.mask)
  axi.arvalid := running && pending && !request.write
  axi.awvalid := running && pending && request.write && !awSent
  axi.wvalid := running && pending && request.write && !wSent

  // 一半写请求握手后，保持另一半的 VALID 和载荷。两半都送出才能换下一笔。
  val arFire = axi.arvalid && axi.arready
  val awFire = axi.awvalid && axi.awready
  val wFire = axi.wvalid && axi.wready
  val launched = arFire || ((awSent || awFire) && (wSent || wFire))
  io.mem.req.ready := running && (!pending || launched) && directions.io.enq.ready
  directions.io.enq.valid := io.mem.req.fire
  directions.io.enq.bits := io.mem.req.bits.write
  when(io.mem.req.fire) {
    request := io.mem.req.bits
    pending := true.B
  }.elsewhen(launched) {
    pending := false.B
  }
  when(launched) {
    awSent := false.B
    wSent := false.B
  }.otherwise {
    when(awFire) { awSent := true.B }
    when(wFire) { wSent := true.B }
  }

  val awaiting = directions.io.deq.valid
  val writing = directions.io.deq.bits
  val response = io.mem.rsp
  response.valid := awaiting && Mux(writing, axi.bvalid, axi.rvalid)
  response.bits.data := Mux(writing, 0.U, axi.rdata)
  response.bits.error := Mux(writing, axi.bresp, axi.rresp).orR
  axi.rready := awaiting && !writing && response.ready
  axi.bready := awaiting && writing && response.ready
  directions.io.deq.ready := response.fire
}

object Bus {
  val DefaultOutstanding = 16  // 默认最大在途事务数，超过这个数就会阻塞上游请求
}

/** 组合入口。重定向不会取消已接受的事务，取指和访存端各自排空旧响应。 */
class Bus(maxOutstanding: Int = Bus.DefaultOutstanding) extends Module {
  val io = IO(new Bundle {
    val instruction = Flipped(new MemPort)  //连接I-cache
    val data = Flipped(new MemPort)   //连接D-cache
    val axi = new AxiLite     //连接外部内存
    val idle = Output(Bool())  //指令端口和数据端口都空闲时为真，对接core
  })

  val controller = Module(new MemoryController(maxOutstanding))
  val adapter = Module(new AxiAdapter(maxOutstanding))
  controller.io.instruction <> io.instruction
  controller.io.data <> io.data
  adapter.io.mem <> controller.io.mem
  io.axi <> adapter.io.axi
  io.idle := controller.io.idle
}
