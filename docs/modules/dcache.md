# D-Cache 与访存子系统

建议先在 [D-cache.scala](../../src/pararisc/D-cache.scala) 里跟一条 `LW`，再看
[MemorySubsystem.scala](../../src/pararisc/MemorySubsystem.scala) 如何保存指令身份、检查 Store 授权。
最后看 [DCacheHarness](../../src/pararisc/GenerateDCache.scala) 把这些端口接到哪些现有模块。

```mermaid
flowchart LR
    EX[Execute] -->|地址与 tag| Gate
    ROB -->|storeAuthorize| Gate
    ROB -->|redirect| FE
    subgraph MemorySubsystem
        FE[MultiFrontend] <-->|instruction| Bus
        Gate[请求与授权匹配] --> DC[DCache]
        DC <-->|data| Bus
        DC -->|响应| Owner[保存原 tag 并过滤撤销结果]
    end
    Bus <-->|AXI4-Lite| RAM[外部内存]
    Owner -->|storeComplete| ROB
    Owner -->|loadComplete| WB[完成口仲裁]
    WB --> ROB
```

`Bus` 在两端之间仲裁并按请求顺序交付响应。每条访存指令在 D-Cache 中只产生一次
CPU 侧响应。一次读缺失会在总线侧产生多个 32 位读事务。

## 跟踪一次读缺失

默认数据容量 1 KiB，直接映射，16 B 一行。共 64 组，每组有 4 个字。
以 `LW 0x128` 为例，先用组号找到候选行，再比较 tag。

| 地址字段 | 位段 | 示例值 | 作用 |
| --- | --- | --- | --- |
| tag | 31..10 | 0 | 区分映射到同一组的不同内存行 |
| set | 9..4 | 18 | 在各路并行查找第 18 组 |
| word | 3..2 | 2 | 选择行内第 2 号字，从 0 开始编号 |
| offset | 1..0 | 0 | 选择字内第几个字节 |

1. **第 N 拍**，`req.fire` 锁存地址和操作类型。各路的单端口 SRAM 同时读取字索引
   `18 × 4 + 2 = 74`。
2. **第 N+1 拍**，`lookup` 检查 `valid && tag 相等`。命中时选择对应路的读数，
   经 `LocalLoadValue` 扩展后即可交给完成口。若完成口忙，`saved` 保持结果。
   SRAM 的读数只保证这一拍有效。
3. **缺失时**，`miss` 拉高一拍，选一条空路。组满时按组内轮转指针选路。
   先撤销旧行的有效位，下一拍进入 `refill`。
4. **回填时**，依次读 `0x128 → 0x12c → 0x120 → 0x124`。发送一次才增加 `sent`，
   收到一次才增加 `received`。两者可同拍前进，地址受阻时保持不变。
5. **目标字先返回**，第一笔响应握手后，下一拍可交付 Load。其余响应只写 SRAM。
   全行成功才发布新 tag 和 valid。若目标字失败，上报该 Load 的错误。
   若其余字失败，已成功的目标字仍然可用，整行保持无效。

Cache 一次只接收一条访存指令。即使第一条 Load 已经退休，第二条仍要等到整行回填完成且
上一条的响应被取走。命中且没有背压时，N 拍接受，N+1 拍交付，N+2 拍可接受下一条。
这里的命中延迟为一拍，连续命中的吞吐量最多每两拍一条。

```mermaid
stateDiagram-v2
    [*] --> idle
    idle --> lookup: req.fire
    lookup --> idle: Load 命中或非法访问
    lookup --> refill: Load 缺失
    refill --> idle: 收齐整行
    lookup --> sendWrite: 合法 Store
    sendWrite --> waitWrite: Bus 接受写请求
    waitWrite --> idle: 收到写响应
    note right of idle
        pending 仍为 1 时继续等上游接收结果
        状态为 idle 且 pending 为 0 才能接新请求
    end note
```

## 跟踪一次写穿

假设缓存中 `0x100` 的字为 `0x11223344`，执行 `SB` 将 `0xaa` 写到 `0x103`。

| 时刻 | 操作 |
| --- | --- |
| 第 N 拍 | `req` 的 Store tag 与 `storeAuthorize` 的 index 和 generation 都相同，两个端口一起握手 |
| 第 N+1 拍 | `lookup` 检查合法性。无论是否命中，合法 Store 都要写外存 |
| 第 N+2 拍起 | `sendWrite` 保持请求直至 Bus 接收。发送 `data=0xaa000000`，`mask=0b1000` |
| 总线传输 | Bus 对齐为 `awaddr=0x100`，独立处理 AW 与 W。D-Cache 在 `waitWrite` 等响应 |
| 写响应成功 | 命中时用同一掩码更新 SRAM，字变为 `0xaa223344`。未命中时不分配缓存行 |
| 下一拍 | `storeComplete` 用原 tag 通知 ROB。ROB 再下一拍才可退休该项 |

之后 `LB 0x103` 得到 `0xffffffaa`，`LBU 0x103` 得到 `0x000000aa`。
若写响应失败，D-Cache 保留旧值，只报告 `fault`。

## 接入 Core 时的约定

| 接口 | 生产者和使用方式 |
| --- | --- |
| `req` | 调度器按访存程序顺序提供地址、原始 rs2（各 32 位）、3 位 funct3、写标志、完整 ROB tag 和 32 位 actualNext。请求握手前保持，redirect 撤销尚未接受的年轻指令 |
| `storeAuthorize` | [ROB](rob.md) 只授权队首 Store。若地址或操作数未就绪，授权保持待接收。只有匹配的请求能消耗授权 |
| `loadComplete` | 可背压的 `RobCompletion`。写回仲裁器只在握手时送入 ROB 的 Valid 完成口。背压时保留，redirect 时撤销 |
| `storeComplete` | 成功写响应对应一个 Valid 脉冲，携带原始 tag，不占普通写回口 |
| `fault` | 错位、非法类型、越界或目标事务出错时给出一拍 Valid、原 tag 和读写方向。Core 需接收该事件，现有 ROB 暂无异常处理接口 |
| `fetch / popCount / train / redirect / stop` | 沿用 [MultiFrontend](multi-frontend.md) 语义。redirect 来自 ROB 退休，stop 暂停发起新取指，仍能排空原有回填 |
| `dataIdle / idle / miss` | 分别表示 D-Cache 可接受新操作、整个访存通路没有在途工作且没有新请求、一次 Load 缺失的分配脉冲。idle 不保证取指队列为空 |

**顺序保证**依赖调度器只送最老的未发射访存指令，不能绕过地址未知或尚未授权的旧 Store。
独立 ALU 指令仍可由后端乱序发射。当前没有并行 Load 队列、Store Buffer 或 Store-to-Load
转发，代价是每次写都要等外存响应。

**恢复**使用当前 ROB 的退休时重定向。此时所有在途 Load 都比重定向指令年轻。
子系统同拍屏蔽结果，用 `killed` 记住撤销，并接收迟到的响应。即使槽位已复用，
旧响应也不能唤醒新指令。已授权写必须完成。同步复位要求 AXI 从机同时复位。
若将来改为分支执行时提前恢复，需要改为按年龄选择性撤销。

**退出**只接受地址精确等于 `0x80000000` 的已授权 SW。先暂停新取指，等 I-Cache、
D-Cache 和 [Bus](bus.md) 排空，再发出掩码为 `0xf` 的写。该地址不分配缓存行。
课程模拟器在 B 握手时结束，联测从机还会继续运行以检查 ROB 的确认和退休。

## 生成与回归

在仓库根目录运行。每条生成命令都输出独立的 `filelist.f` 和 `elaboration.json`。

```sh
mill --no-server chisel.compile
mill --no-server chisel.runMain pararisc.GenerateDCache --module dcache --out build/dcache/rtl
mill --no-server chisel.runMain pararisc.GenerateDCache --module memory --out build/memory/rtl
python3 tests/dcache/run.py
```

可用 `--dcache-bytes`、`--dcache-ways`、`--line-bytes` 配置数据容量、路数和行大小。
容量和行大小均为 2 的幂，路数为 1、2 或 4，至少两组，每行至少 8 B。
`memory` 和 `harness` 可用 `--max-outstanding` 设置共享总线深度。

[回归脚本](../../tests/dcache/run.py) 生成 `harness`，启用 Chisel 断言，使用课程
`sram_fakeram` 和 [C++ 从机](../../tests/dcache/dcache.cpp)。三组配置分别为
1 KiB / 1 路 / 16 B 行 / 16 笔，128 B / 2 路 / 8 B 行 / 1 笔，
256 B / 4 路 / 32 B 行 / 3 笔。每组包含定向检查和 3,000 笔固定种子随机访存，
随机阶段的从机延迟为 1 至 17 拍，同时随机施加 AXI、写回及退休背压。

联测顶层实例化真实的 Decoder、Execute、ReorderBuffer 和 MemorySubsystem。
测试驱动提供分配与发射事件、操作数和分支完成事件，取指结果由测试检查。
课程入口 `StudentTop` 尚未接入 Core，联测周期数不能用来推算整机 IPC。

## 从联测到整机

| 还需完成的部分 | 可复用的现有逻辑 |
| --- | --- |
| 分派控制 | 将前端实际出队、Decoder、Rename、ROB 分配和 IQ 入队绑定到同一接收事件 |
| IQ 与调度 | 用 OperandEntry 保存操作数，维护槽位、年龄和端口可用性，交给 IssueChoice 选择。访存指令另需保证程序顺序 |
| 执行与写回 | 在 Execute、MulDiv、Load 之间仲裁完成口，保存冲突结果，将 ROB 的广播送回操作数通路 |
| 退休与恢复 | 用退休事件更新 RAT 和 ARF，保存预测元数据并训练前端，重定向时同步清理 IQ、映射和未完成工作 |
| Core 与课程顶层 | 接入 MemorySubsystem，处理错误事件，把 Bus 的五通道接到 StudentTop 的平坦端口 |

当前推测结果随 ROB 槽位存储。课程要求的 PRF 容量参数化还要核对。
独立的 Load 队列、Store Buffer 和转发可用于提高访存并行度，现有串行方案能通过等待保持顺序。
