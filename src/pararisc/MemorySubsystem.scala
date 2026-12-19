package pararisc

import chisel3._
import chisel3.util._
import pararisc.fetch.{MultiFetchConfig, MultiFrontend}
import scala.language.reflectiveCalls

/* MemorySubsystem 负责整个 CPU 的访存系统，包括：
1. 向 Core 提供指令，包括指令内容、PC、预测结果等。
2. 接收 Core 的访存请求，处理 Load 和已经获得提交授权的 Store。
3. 统一管理外部内存访问，使 I-Cache 和 D-Cache 共享 AXI 总线。
4. 协调分支恢复和程序退出，保证推测执行的安全性。
5. 向外提供状态信息，包括缓存缺失、请求合并、空闲状态和访存错误。
注意：这个module没有定义寄存器和状态机
*/

// we use  Harvard-style Cache Architecture : CPU内部分离指令访问和数据访问，I-cache D-cache 分别访问外部内存，I-cache 只读，D-cache 可读写
class MemorySubsystem( // 参数化Chisel模块，好处是可以在不同的配置下复用同一个模块
    p: BackendConfig, //要和后端交换信息，所以需要传入后端配置参数
    d: DCacheConfig = DCacheConfig(),
    f: MultiFetchConfig = MultiFetchConfig(),
    maxOutstanding: Int = Bus.DefaultOutstanding,
    posted: Boolean = true
) extends Module {
  val io = IO(new Bundle { //定义模块的输入输出接口
    val fetch = Flipped(new CoreFetchIO(p))
    val cpu = Flipped(new CoreMemIO(p))
    val stop = Input(Bool())
    val fault = Valid(new MemoryFault(p))
    val axi = new AxiLite
    val idle = Output(Bool())
    val dataIdle = Output(Bool())
    val miss = Output(Bool())
    val merge = Output(Bool())
    val fetchMiss = Output(Bool())
  })
  //实例化三个核心子模块
  val frontend = Module(new MultiFrontend(f))
  val lsu = Module(new LoadStoreUnit(p, d, maxOutstanding, posted))
  val bus = Module(new Bus(maxOutstanding))

  bus.io.instruction <> frontend.io.mem //连接I-cache和总线(bus)
  bus.io.data <> lsu.io.mem //连接D-cache和总线(bus)
  io.axi <> bus.io.axi
  lsu.io.cpu <> io.cpu
  //通过 MemPort 将内部访问简化成一次请求和一次响应，由 Bus 集中处理 AXI 协议细节。

  //连接前端指令包
  for ((packet, lane) <- io.fetch.packets.zipWithIndex) { //按index依次tuple解包，packet是指令包，lane是索引,每次循环取一个
    if (lane < f.fetchWidth) packet := frontend.io.out(lane)
    else packet := 0.U.asTypeOf(packet)
  }
  //后端反馈信号
  frontend.io.popCount := io.fetch.popCount
  frontend.io.train <> io.fetch.train // 更新预测器
  frontend.io.redirect <> io.fetch.redirect //错误预测恢复
  //协调程序的安全退出
  frontend.io.stop := io.stop || lsu.io.stop //当退出指令到达时，整个访存系统可能还有大量未完成工作
  lsu.io.drained := frontend.io.idle && bus.io.idle //表示 LSU 外部的前端回填和总线事务已经排空，当访存系统空闲时，LSU 才能安全地退出
  //状态输出与调试信号
  io.dataIdle := lsu.io.idle
  io.miss := lsu.io.miss
  io.merge := lsu.io.merge
  io.fetchMiss := frontend.io.miss
  io.idle := lsu.io.drained && lsu.io.idle && !frontend.io.miss && !io.cpu.loadReq.valid && !io.cpu.storeReq.valid
  io.fault := lsu.io.fault
  assert(io.fetch.popCount <= f.fetchWidth.U)
}
