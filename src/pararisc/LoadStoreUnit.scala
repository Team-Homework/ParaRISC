package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.MemPort
import scala.language.reflectiveCalls

class MemoryFault(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val write = Bool()
}

/*
负责：
- Load 请求接收和返回
- 已授权 Store 的管理
- Store-to-Load Forwarding
- D-Cache 访问
- 数据访存异常检查
- MMIO 退出控制
  */
class LoadStoreUnit(p: BackendConfig, d: DCacheConfig, credits: Int, posted: Boolean = true) extends Module {
  val io = IO(new Bundle {
    val cpu = Flipped(new CoreMemIO(p))
    val mem = new MemPort
    val drained = Input(Bool())
    val stop = Output(Bool())
    val idle = Output(Bool())
    val miss = Output(Bool())
    val merge = Output(Bool())
    val fault = Valid(new MemoryFault(p))
  })
  val stores = Module(new StoreBuffer(p, d, posted))
  val loads = Module(new LoadQueue(p, d))
  val cache = Module(new DCache(d, credits))
  val cpu = io.cpu
  io.mem <> cache.io.mem
  cache.io.store <> stores.io.issue
  cache.io.oldest := stores.io.oldest
  stores.io.ack <> cache.io.ack
  cpu.storeRsp <> stores.io.complete
  loads.io.flush := cpu.flush
  cache.io.flush := cpu.flush
  loads.io.fill <> cache.io.fill
  loads.io.word := cache.io.word
  cpu.loadRsp <> loads.io.result
  io.miss := cache.io.miss
  io.merge := cache.io.merge
  io.idle := cache.io.idle && loads.io.empty && stores.io.empty

  // RAM 范围为低 256 MiB。SB、SH、SW 的掩码已由 Core 按地址低两位移位。
  def inRam(addr: UInt): Bool = !addr(31, 28).orR
  def legalStoreMask(addr: UInt, mask: UInt): Bool = {
    val offset = addr(1, 0)
    val byte = mask === (1.U(4.W) << offset)
    val half = !addr(0) && mask === Mux(addr(1), 12.U, 3.U)
    val word = offset === 0.U && mask === 15.U
    byte || half || word
  }

  // 退出只允许已授权的整字 SW。看到退出请求即停止取指和新 Load，等旧事务排空再接收。
  val store = cpu.storeReq
  val write = store.bits
  val exit = write.addr === "h80000000".U && write.mask === 15.U
  val badStore = !exit && !(inRam(write.addr) && legalStoreMask(write.addr, write.mask))
  val exiting = RegInit(false.B)
  val run = !reset.asBool && !cpu.flush && !exiting
  io.stop := exiting || (store.valid && exit && run)
  val canStore = run && (!exit || (io.drained && io.idle))
  stores.io.push.valid := store.valid && canStore && !badStore
  stores.io.push.bits := write
  store.ready := canStore && stores.io.push.ready
  when(store.fire && exit) { exiting := true.B }
  when(stores.io.fault.valid && exiting) { exiting := false.B }

  // Load 的低两位功能码决定读宽度，符号扩展由 Core 在返回时处理。
  val load = cpu.loadReq
  val addr = load.bits.addr
  val fn = load.bits.fn
  val half = fn(1, 0) === 1.U
  val word = fn === 2.U
  val misaligned = (half && addr(0)) || (word && addr(1, 0).orR)
  val badLoad = !inRam(addr) || fn === 3.U || fn > 5.U || misaligned
  val baseMask = Mux(word, 15.U(4.W), Mux(half, 3.U, 1.U))
  val needed = (baseMask << addr(1, 0))(3, 0)

  // 每个字节从最近的旧 Store 取值。推测写更年轻，未覆盖部分再由缓存补齐。
  stores.io.lookup := addr
  val speculative = load.bits.forwarded
  val committed = stores.io.bytes
  val queue = loads.io.push
  val mask = speculative.mask | committed.mask
  val covered = (mask & needed) === needed
  queue.bits := load.bits
  queue.bits.forwarded.mask := mask
  queue.bits.forwarded.data := speculative.overlay(committed.data)
  loads.io.hit := covered || cache.io.hit

  // 同行待确认写禁止新缺失。全覆盖可跳过缓存，否则读口和等待槽必须同拍握手。
  val read = cache.io.read
  val sameLineWrite = store.valid && d.line(write.addr) === d.line(addr)
  cache.io.postedLine := stores.io.sameLine || sameLineWrite
  read.bits := addr
  val canLoad = run && !io.stop
  val request = canLoad && load.valid && !badLoad
  val cacheReady = covered || read.ready
  read.valid := request && !covered && queue.ready
  queue.valid := request && cacheReady
  load.ready := canLoad && (badLoad || (queue.ready && cacheReady))
  when(read.fire) { assert(queue.fire) }

  // 单个错误口的优先级从高到低为写响应、非法写、回填错误、非法读。
  val storeError = stores.io.fault.valid || (store.fire && badStore)
  io.fault.valid := storeError || loads.io.fault.valid || (load.fire && badLoad)
  io.fault.bits.write := storeError
  io.fault.bits.tag := MuxCase(load.bits.tag, Seq(
    stores.io.fault.valid -> stores.io.fault.bits,
    storeError -> write.tag,
    loads.io.fault.valid -> loads.io.fault.bits
  ))
}
