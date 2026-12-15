package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.{MultiFetchConfig, MultiFetchPacket, MultiFrontend, Training}
import scala.language.reflectiveCalls

/** 上游按访存指令的程序顺序提交，addr、tag、actualNext 来自 ExecuteResult。 */
class MemoryRequest(p: BackendConfig) extends DCacheRequest {
  val tag = new RobTag(p)
  val actualNext = UInt(32.W)
}

class MemoryFault(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val write = Bool()
}

/** 一条有序的 Load/Store 通路，和取指端共用 Bus。各自独立排空旧响应。
  * 使用现有 ROB 的退休时重定向语义：redirect 当拍，所有未退休 Load 都要撤销。
  */
class MemorySubsystem(
    p: BackendConfig,
    d: DCacheConfig = DCacheConfig(),
    f: MultiFetchConfig = MultiFetchConfig(fetchWidth = 1),
    maxOutstanding: Int = Bus.DefaultOutstanding
) extends Module {
  val io = IO(new Bundle {
    val fetch = Output(Vec(f.fetchWidth, Valid(new MultiFetchPacket)))
    val popCount = Input(UInt(f.countBits.W))
    val train = Flipped(Valid(new Training))
    val redirect = Flipped(Valid(UInt(32.W)))
    val stop = Input(Bool())

    val req = Flipped(Decoupled(new MemoryRequest(p)))
    val storeAuthorize = Flipped(Decoupled(new RobTag(p)))
    val storeComplete = Valid(new RobTag(p))
    val loadComplete = Decoupled(new RobCompletion(p))
    val fault = Valid(new MemoryFault(p))
    val axi = new AxiLite
    val idle = Output(Bool())
    val dataIdle = Output(Bool())
    val miss = Output(Bool())
  })

  val frontend = Module(new MultiFrontend(f))
  val cache = Module(new DCache(d))
  val bus = Module(new Bus(maxOutstanding))
  bus.io.instruction <> frontend.io.mem
  bus.io.data <> cache.io.mem
  io.axi <> bus.io.axi
  io.fetch := frontend.io.out
  frontend.io.popCount := io.popCount
  frontend.io.train <> io.train
  frontend.io.redirect <> io.redirect
  io.dataIdle := cache.io.idle
  io.miss := cache.io.miss

  // 只有 ROB 队首的完整 tag 与当前 Store 相等，才让两个输入同拍握手。
  // 单独看到授权不能消耗它，地址或数据可能还没算好。
  val op = io.req.bits
  val auth = io.storeAuthorize
  val permitted = !op.write || (auth.valid && auth.bits.matches(op.tag))
  val exiting = RegInit(false.B)
  val active = !reset.asBool && !io.redirect.valid && !exiting
  val wantExit = active && io.req.valid && permitted && op.exit

  // stop 只停止新取指；正在回填的 I-Cache 仍会继续发请求。等它和 Bus
  // 都排空，再让退出写进入 D-Cache。成功后保持停止，直到课程从机结束仿真。
  frontend.io.stop := io.stop || wantExit || exiting
  val drained = frontend.io.idle && bus.io.idle
  val allow = active && permitted && (!op.exit || drained)
  cache.io.req.valid := io.req.valid && allow
  cache.io.req.bits := op
  io.req.ready := cache.io.req.ready && allow
  auth.ready := io.req.fire && op.write
  when(io.req.fire && op.exit) { exiting := true.B }
  io.idle := drained && !frontend.io.miss && cache.io.idle && !io.req.valid

  // 阻塞式 Cache 保证这笔响应被消费前不会接受下一笔。保存原始 tag，
  // 不从当前 ROB 槽位反查 generation，以免把迟到的回包交给新指令。
  val tag = RegEnable(op.tag, io.req.fire)
  val next = RegEnable(op.actualNext, io.req.fire)
  val store = RegEnable(op.write, io.req.fire)
  val killed = RegInit(false.B)
  when(io.req.fire) { killed := false.B }
  when(io.redirect.valid) { killed := true.B }
  // 同拍重定向也要屏蔽 Load。已授权的写不可撤销，必须等到 B 响应。
  val discard = !store && (killed || io.redirect.valid)
  val rsp = cache.io.rsp
  rsp.ready := discard || store || rsp.bits.error || io.loadComplete.ready
  io.loadComplete.valid := rsp.valid && !discard && !store && !rsp.bits.error
  io.loadComplete.bits.tag := tag
  io.loadComplete.bits.data := rsp.bits.data
  io.loadComplete.bits.actualNext := next
  io.loadComplete.bits.taken := false.B
  io.storeComplete.valid := rsp.fire && store && !rsp.bits.error
  io.storeComplete.bits := tag

  // 当前 ROB 没有异常口。单独报告错误，不写回错误数据也不伪造 Store 成功。
  io.fault.valid := rsp.fire && !discard && rsp.bits.error
  io.fault.bits.tag := tag
  io.fault.bits.write := store
  when(io.fault.valid && store) { exiting := false.B }
  when(auth.fire) { assert(io.req.fire && op.write && auth.bits.matches(op.tag)) }
  when(io.req.fire && op.write) { assert(auth.fire) }
}
