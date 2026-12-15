package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.MemPort
import scala.language.reflectiveCalls

class MemoryFault(p: BackendConfig) extends Bundle {
  val tag = new RobTag(p)
  val write = Bool()
}

/** 每拍独立接收一条乱序 Load 和一条队首授权 Store，与两个整数口并行。
  * Core 负责未退休的 Store 依赖。这里继续跟踪已授权的写，直至外存确认。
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

  // 精确退出：只允许已授权的整字 SW。阻止新 Load 与新取指，已在途的仍要排空。
  val st = cpu.storeReq
  val s = st.bits
  val exit = s.addr === "h80000000".U && s.mask === 15.U
  val validMask = s.mask === (1.U(4.W) << s.addr(1,0)) ||
    (!s.addr(0) && s.mask === Mux(s.addr(1), 12.U, 3.U)) ||
    (s.addr(1,0) === 0.U && s.mask === 15.U)
  val badStore = !exit && (s.addr(31,28).orR || !validMask)
  val exiting = RegInit(false.B)
  val run = !reset.asBool && !cpu.flush && !exiting
  io.stop := exiting || (st.valid && exit && run)
  val permit = run && (!exit || (io.drained && io.idle))
  stores.io.push.valid := st.valid && permit && !badStore
  stores.io.push.bits := s
  st.ready := permit && stores.io.push.ready
  when(st.fire && exit) { exiting := true.B }
  when(stores.io.fault.valid && exiting) { exiting := false.B }

  val ld = cpu.loadReq
  val a = ld.bits.addr
  val fn = ld.bits.fn
  val half = fn(1, 0) === 1.U
  val word = fn === 2.U
  val badLoad = a(31,28).orR || fn === 3.U || fn > 5.U ||
    (half && a(0)) || (word && a(1,0).orR)
  val needed = (Mux(word, 15.U(4.W), Mux(half, 3.U, 1.U)) << a(1,0))(3,0)
  // 前递顺序为推测 Store、已提交写队列、Cache。未覆盖字节由 SRAM 或回填补足。
  stores.io.lookup := a
  val speculative = ld.bits.forwarded
  val committed = stores.io.bytes
  val mask = speculative.mask | committed.mask
  val covered = (mask & needed) === needed
  val read = cache.io.read
  read.bits := a
  cache.io.postedLine := stores.io.sameLine || (st.valid && d.line(s.addr) === d.line(a))
  val queue = loads.io.push
  queue.bits := ld.bits
  queue.bits.forwarded.mask := mask
  queue.bits.forwarded.data := speculative.overlay(committed.data)
  loads.io.hit := covered || cache.io.hit
  val enable = run && !io.stop
  read.valid := enable && ld.valid && !badLoad && !covered && queue.ready
  queue.valid := enable && ld.valid && !badLoad && (covered || read.ready)
  ld.ready := enable && (badLoad || (queue.ready && (covered || read.ready)))

  // 有错误的读不写回，错误的写不重发。已提交的 RAM 写错误可能晚于退休。
  val storeError = stores.io.fault.valid || (st.fire && badStore)
  io.fault.valid := storeError || loads.io.fault.valid || (ld.fire && badLoad)
  io.fault.bits.write := storeError
  io.fault.bits.tag := Mux(stores.io.fault.valid, stores.io.fault.bits,
    Mux(storeError, s.tag, Mux(loads.io.fault.valid, loads.io.fault.bits, ld.bits.tag)))
  when(read.fire) { assert(queue.fire) }
}
