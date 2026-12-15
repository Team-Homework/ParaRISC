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

以从低到高的字节编号 0、1、2、3 为例，依次执行：

| 操作 | 在 Load 握手时的状态 |
| --- | --- |
| `SW 0xaabbccdd → 0x100` | 已授权，外存未确认 |
| `SB 0x11 → 0x101` | 已授权，外存未确认 |
| `SB 0x55 → 0x102` | 已执行，尚未退休 |
| `LW 0x100` | 需要全部四个字节 |

1. Core 分派时记录比该 Load 更老的推测 Store。只要其中还有地址或数据未就绪的项，Load 就留在 IQ。
2. [StoreForward](../../src/pararisc/StoreForward.scala) 在各队列中独立按字节选最近的旧写。
   环形队列回绕时，队首之前的有效槽更新，同一段中编号较大的槽更新。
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

[LoadQueue](../../src/pararisc/LoadQueue.scala) 给每个等待者保存独立的 tag 和对齐字地址。
回填可以一次唤醒多个等待者，完成口只交付一条。背压时锁存选中结果。
冲刷同拍抑制交付并清除等待者，旧 MSHR 继续收完响应，禁止后来的等待者与其未返回的字合并。
该规则依赖当前的退休点恢复。若改成执行时恢复，须按年龄保留更老的 Load。

## 写出与退出

[StoreBuffer](../../src/pararisc/StoreBuffer.scala) 的 head 等待最早的写响应，send 指向下一个待发送的写，tail 接收新授权。
队列按程序序发出，直到 B 到达才释放对应槽。普通 RAM 写在 ROB 授权并由队列接收时就不可撤销，
可以与后续指令重叠。若要逐笔等待外存确认，生成整机时设置 `--posted 0`。

对 `0x80000000` 的整字写单独处理。LSU 阻止新取指和新 Load，等待缓存回填、已提交写和总线全部排空，
再发送唯一一次退出请求。AW 与 W 可以分拍握手。模拟器在对应 B 握手时结束。
同步高电平复位要求从机一起复位。当前课程接口不提供已退休 RAM 写错误的精确异常回滚。

## 检查

- `python3 tests/lsu/run.py` 检查同字节覆盖、部分合并、命中越过缺失、背压、完整 tag 复用、错误回包及 MMIO 排空。
- `python3 tests/dcache/run.py` 通过真实 Decoder、Execute、ROB 验证严格写确认、取指争用、读写错误和复位。
- `python3 tests/memory_system/run.py --profile all` 在三种发射宽度下执行含错误路径退出写的 RV32IM 程序。
