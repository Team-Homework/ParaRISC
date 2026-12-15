# 多发射访存路径

整机由 [StudentTop](../../src/pararisc/StudentTop.scala) 连接 [Core](core.md) 和
[MemorySubsystem](../../src/pararisc/MemorySubsystem.scala)。默认每拍最多执行两条整数指令和一条访存或乘除指令。
LSU 可以在同一拍接受一条新 Load 和一条获得退休授权的 Store，两者有独立的握手。
取指、分派、发射和退休宽度可分别配置。具体使用方式和测量结果见[整机实验](memory-results.md)。

```mermaid
flowchart LR
    IQ --> EX[Execute]
    EX --> SB[Core 推测 Store Buffer]
    SB -->|前递快照| L[LoadQueue]
    ROB -->|授权| SB
    SB -->|storeReq| W[已提交写队列]
    W -->|前递| L
    W --> D[DCache]
    L <-->|命中和回填| D
    L -->|loadRsp| ROB
    D <--> B[Bus]
    I[MultiFrontend] <--> B
    B <--> AXI[AXI4-Lite]
```

## 同一地址的读写

下面用一个小端 32 位字跟踪三个 Store 如何共同为一次 Load 提供数据。字节从低到高编号 0、1、2、3。

| 操作 | 在 Load 握手时的状态 |
| --- | --- |
| `SW 0xaabbccdd → 0x100` | 已授权，外存未确认 |
| `SB 0x11 → 0x101` | 已授权，外存未确认 |
| `SB 0x55 → 0x102` | 已执行，尚未退休 |
| `LW 0x100` | 需要全部四个字节 |

1. Core 分派时记录比该 Load 更老的推测 Store。只要其中还有地址或数据未就绪的项，Load 就留在 IQ。
2. [StoreForward](../../src/pararisc/StoreForward.scala) 在各队列中独立按字节选最近的旧写。
   例如 8 个槽的队首在 6，当前有效槽按从老到新的顺序为 6、7、0、1。
   若字节 1 同时命中 7 和 0，`youngest` 选择回绕后的 0。若字节 2 只命中 6 和 7，则选择 7。
3. [LoadStoreUnit](../../src/pararisc/LoadStoreUnit.scala) 把更年轻的推测字节叠加到已授权字节上。
   上例四个字节全部命中，下一拍得到 `0xaa5511dd`。若只覆盖部分字节，保留掩码和数据，等 Cache 补齐。
   前递信息在请求握手时固定，后续写队列出队不改变这次 Load 的结果。
4. Core 收到的仍是对齐字，由 `LocalLoadValue` 根据保存在 ROB 槽旁的原始偏移和 funct3 截取并扩展。

## 端口和时序

| 接口 | 方向及约束 |
| --- | --- |
| `loadReq` | Core 到 LSU。32 位字节地址、3 位 funct3、前递数据与掩码、完整 ROB tag。乱序发射，遇背压保留该指令 |
| `loadRsp` | LSU 到 Core。Decoupled 对齐字及原 tag。命中或全转发时 N 拍握手，N+1 拍可写回。多笔缺失可以乱序完成 |
| `storeReq` | Core 到 LSU。经授权的 32 位地址、已移位数据、4 位字节掩码和原 tag。队满时不能退休 |
| `storeRsp` | LSU 到 Core。普通缓冲写入队后下一拍给出接收通知，已同拍退休的项不会再次退休。严格写入与 MMIO 仅在成功的 B 响应后完成 |
| `flush` | ROB 退休重定向时撤销所有未退休 Load，清空推测写队列。不可撤销的写保留 |
| `fault` | 错位、越界或总线失败给出 tag 和读写方向。错误 Load 没有成功写回。已授权写出错时仿真断言失败 |

## 读返回如何使用同一个完成口

[LoadQueue](../../src/pararisc/LoadQueue.scala) 的每个 `LoadMiss` 记录对齐字地址、原始 ROB tag 和前递快照。
回填按字地址广播，同一个字可以同时唤醒多个 Load。每个 Load 仍用自己的快照合并字节。

| 优先级 | 来源 | 何时让出完成口 |
| --- | --- | --- |
| 1 | `held.valid`，先前因背压锁存的结果 | 保持数据和 tag，直到 Core 接收或发生冲刷 |
| 2 | `hitValid`，上拍命中或完全前递的 Load | 本拍交付，受阻时转入 `held` |
| 3 | `takeMiss`，选中已回填的缺失槽 | 释放原槽。若结果受阻，先保存再等待。回填失败只报告故障 |

例如，若 Core 在第 N 拍拒收一个成功结果，该结果在 N+1 拍仍保留。第 N 拍不能再接收
会在下一拍返回的命中，但有空槽时仍能接收缺失。冲刷同拍抑制交付、清除等待者，
旧 MSHR 继续收完响应，禁止后来的等待者与其未返回的字合并。该规则依赖退休点恢复。

## 写出与退出

[StoreBuffer](../../src/pararisc/StoreBuffer.scala) 的 `entries` 保存已经获得 ROB 授权的完整写请求。
同一个槽从入队到释放要经过三个事件。这三个事件可在同一拍作用于不同的槽。

| 事件 | 指针 | 该槽的状态 |
| --- | --- | --- |
| `push.fire` | `tail` 前进 | 置位 `live` 和 `unsent`，保留 tag、地址、数据、字节掩码 |
| `issue.fire` | `send` 前进 | 清除 `unsent`，继续用 `live` 参与前递 |
| `ack.valid` | `head` 前进 | 最老写收到响应，清除 `live`。若写失败，报告该槽保存的 tag |

普通 RAM 写被接收后不可撤销，默认可在该拍退休。下一拍的接收通知 `postedAck` 不会释放槽位。
若生成整机时设置 `--posted 0`，每笔写都要等成功的 B 响应才产生 `strictAck`。
MMIO 在两种配置下都等待成功响应。

对 `0x80000000` 的整字写单独处理。LSU 阻止新取指和新 Load，等待缓存回填、已提交写和总线全部排空，
再发送唯一一次退出请求。AW 与 W 可以分拍握手。模拟器在对应 B 握手时结束。
同步高电平复位要求从机一起复位。当前课程接口不提供已退休 RAM 写错误的精确异常回滚。

## 检查

- `python3 tests/lsu/run.py` 检查同字节覆盖、部分合并、命中越过缺失、背压、完整 tag 复用、错误回包及 MMIO 排空。
- `python3 tests/dcache/run.py` 通过真实 Decoder、Execute、ROB 验证严格写确认、取指争用、读写错误和复位。
- `python3 tests/memory_system/run.py --profile all` 在三种发射宽度下执行含错误路径退出写的 RV32IM 程序。
