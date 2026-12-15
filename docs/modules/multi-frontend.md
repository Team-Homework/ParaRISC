# 参数化单 / 双取指前端

入口是 [MultiFrontend](../../src/pararisc/fetch/MultiFrontend.scala)。默认每拍最多取两条 RV32 指令，
后端按程序顺序接收 0、1 或 2 条。取指宽度和后端的 issue width 可以独立配置。
[StudentTop](../../src/pararisc/StudentTop.scala) 通过 [MemorySubsystem](../../src/pararisc/MemorySubsystem.scala)
把前端接到 Core 和共享总线。整机默认双取指、双分派、三发射、双退休，使用 1 KiB 两路 I-Cache。

设计参考 ParaRisc 的 `dual-issue-chisel/src/main/scala/tier3/Frontend.scala`（`5018268`）
及同版本 `Core.scala` 中的 `dispatch_count`。本实现沿用奇偶分组、回填时预计算目标、
每条指令独立预测和按数量出队的设计。数据阵列采用课程单口同步 SRAM，接口使用
当前工程的 `MemPort`、`MultiFetchPacket` 和 `Training`，与参考电路存在时序差异。

## 先跟一对指令

假设取指宽度为 2，缓存行长 32 B，后端一开始只剩一个可分派位置。
从 PC `0x04` 开始，连续指令均命中且顺序执行。

| 周期 | 本拍 Cache / 预测器处理 | 队首对后端可见 | 后端 popCount | 上升沿的操作 |
| --- | --- | --- | --- | --- |
| N | 为 `0x04`、`0x08` 选址 | 空 | 0 | 奇 bank 读第 0 行，偶 bank 读第 1 行 |
| N+1 | 对 `0x04`、`0x08` 分别预测 | 空 | 0 | 两条入队，同时启动 `0x0c`、`0x10` 的读 |
| N+2 | 对 `0x0c`、`0x10` 分别预测 | `0x04`、`0x08` | 1 | 只移除 `0x04`，再加入两条 |
| N+3 | 继续取指 | `0x08`、`0x0c` | 2 | 移除两条，`0x10` 成为新队首 |

若 `0x04` 是预测跳转的分支，N+1 只入队这一条，同时用其目标 PC 为 SRAM 选址。
若首地址是行末的 `0x1c`，本组只取一条，顺序路径的 `0x20` 在下一次查找中单独判断命中。
队列可同时呈现来自不同取指组的两条指令。

## 与 Core 的连接约定

| 端口 | 方向 | 行为 |
| --- | --- | --- |
| `out(i)` | 输出 | `Valid[MultiFetchPacket]`。从较老的 lane 0 开始连续有效，含 32 位 `pc/inst/next`、2 位 `history`、4 位 `fault` |
| `popCount` | 输入 | 单取指 1 位、双取指 2 位。来自本拍真正分派的条数，不能超过有效条数。禁止跳过 lane 0 单独接收 lane 1 |
| `redirect` | 输入 | `Valid[UInt(32.W)]`。同拍屏蔽所有输出、禁止入队和新 miss，上升沿清空队列并选择重定向 PC。此拍后端应令 `popCount=0` |
| `train` | 输入 | 每拍至多一条已解析分支。条件分支回传取指时的历史和实际方向。JALR 传入 `conditional=false`、`taken=true` 及实际目标 |
| `stop` | 输入 | 暂停新的取指入队和 miss 分配。已有队列仍可消费，正在回填的行继续发送请求并接收响应 |
| `idle` / `miss` | 输出 | `idle` 表示当前无在途回填，可能与新分配脉冲 `miss` 同拍为高。退出前应先置 `stop`，再等 `idle` 及其他访存模块排空 |
| `mem` | 双向 | 只发 32 位字对齐读，`write/data/mask` 均为零。每个已握手请求按序对应一个响应，双方仅在 `valid && ready` 时前进 |

同步高电平复位将 PC、队列和缓存有效位清零。复位时上游内存系统也要清空旧事务。
日常分支恢复使用 `redirect`，不会丢失未完成请求的归属。后端负责过滤错误路径上的训练事件。

故障包占一个队列位置，`inst=0`，`next=pc`。编码 0 表示成功，2 表示 PC 未按字对齐，
3 表示超出 256 MiB RAM，4 表示对应字的读响应出错。故障入队后暂停取指，直到重定向或复位。
Core 在译码前检查 `fault`，若非零则送入零指令。当前整机没有单独的取指异常处理入口。

## 内部实现

阅读 `MultiFrontend` 时，可以沿着 `packets → accepted → last.next` 跟踪下一次查找地址。
各 lane 并行准备候选包，`accepted` 决定本拍实际写入队列的连续前缀。
只要有一条入队，`accepted.head` 就为真，此时 `last` 选出最后一条入队的指令。
如果没有指令入队且没有重定向，缓存会重读当前 PC。
例如 lane 0 顺序执行、lane 1 预测跳转时，只有两条都被接收，下一次查找才使用 lane 1 的目标。
如果队列只剩一个位置，lane 1 下一次仍需取回。若同拍发生重定向，旧包全部失效，下一次查找使用重定向地址。

- [FetchQueue](../../src/pararisc/fetch/FetchQueue.scala) 在时钟沿同时更新头尾和占用量。
  本拍空间等于容量减去当前占用量再加 `popCount`。满队列也能同拍出入，输出只读寄存器。
  后端的接收数量因此会参与下一次取指选址。
- [MultiFetchCache](../../src/pararisc/fetch/MultiFetchCache.scala) 同时跟踪一条回填行，
  先发关键字，再按偏移回绕。以 32 B 行和 PC `0x14` 为例，字序为 5、6、7、0、1、2、3、4。
  已返回的字可直接从回填缓冲读取。最后一笔返回后再旁路一拍，避开 SRAM 写周期的无效读数。
  `lookupPc` 选择本拍 SRAM 读地址，`pc` 对应当前读数，`fillPc` 固定在本次缺失的原始地址。
  重定向只改变查找路径。旧响应始终写入原来的行，只有当前 PC 对应的有效字才能入队。
  其他行可命中，若目标路刚写过则等待有效读。第二个 miss 需等上一行完成。
- [MultiPredictor](../../src/pararisc/fetch/MultiPredictor.scala) 在两条指令上共享预测表。
  JAL 直接跳转，条件分支用二位饱和计数器，初值为弱不跳转。JALR 查带标签的 BTB，
  未命中时预测顺序执行。每个 `BtbEntry` 保存源 PC 的标签和按字对齐的目标。当前没有返回地址栈。
  条件分支用取指包携带的历史更新原计数器，用真实方向更新当前历史。每拍最多训练一次，下一拍查询可见。
  两条需要训练的指令同拍退休时，Core 优先选择较老的一条。

## 生成与验证

在仓库根目录执行以下命令。生成器会写出独立的 RTL、`filelist.f` 及 `elaboration.json`。

```sh
mill --no-server chisel.compile
make frontend
make frontend BUILD=build/single FRONTEND_ARGS="--fetch-width 1 --icache-ways 2"
python3 tests/multi_frontend/run.py
```

[配置定义](../../src/pararisc/fetch/MultiFetchConfig.scala) 和 [生成器](../../src/pararisc/fetch/GenerateMultiFrontend.scala)
使用下列独立生成参数。`make frontend` 默认 I-Cache 为一路，整机的 `make rtl` 默认为两路。
两者都默认双取指。整机用 `--fetch-queue` 设置取指队列深度，I-Cache 的行长固定为 32 B。
整机参数 `--line-bytes` 设置的是 D-Cache 行长。
I-Cache 容量按指令字节计算，每个 SRAM 字另外保存 32 位直接目标和 1 位错误标志，
实际存储成本还包括 tag、有效位及回填缓冲。

| 命令行参数 | 默认值 | 合法配置 |
| --- | --- | --- |
| `--fetch-width` | 2 | 1、2 |
| `--icache-bytes` / `--icache-ways` | 1024 / 1 | 容量为 2 的幂，1、2、4 路，至少两组，每个 bank 满足课程 SRAM 容量限制 |
| `--line-bytes` / `--queue-entries` | 32 / 8 | 均为 2 的幂，分别至少 8 B 和 2 项 |
| `--bht-entries` / `--btb-entries` / `--history-entries` | 256 / 32 / 64 | 均为 2 的幂，至少 2 项 |
| `--history-bits` | 1 | 0、1、2，且小于 BHT 索引位数。0 表示只用 PC 选计数器 |

[回归脚本](../../tests/multi_frontend/run.py) 在独立临时目录生成四组 RTL，启用 Chisel 断言，
用 Verilator 和课程 SRAM 模型运行 [逐拍测试](../../tests/multi_frontend/frontend.cpp)。
覆盖连续双取、部分消费、同组替换、训练、故障、延迟回填、重定向和复位。
每组另跑 30,000 周期固定种子随机背压和重定向。整机 IPC、面积和频率见[整机实验](memory-results.md)。
