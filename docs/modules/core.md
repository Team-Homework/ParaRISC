# Core 多发射乱序执行核心

[Core](../../src/pararisc/Core.scala) 是参数化的 RV32IM 乱序核心。整机默认 **双分派、三发射、双退休**。
分派、发射和退休操作的指令可以来自不同周期。例如，两个整数口和一个访存口可以在同一拍
发射三条已经就绪的指令，即使这一拍前端只送来了两条。三种宽度由 `BackendConfig` 分别配置。

## 1. 模块职责

| 阶段 | 默认整机每拍做什么 | 读代码时关注的信号 |
| --- | --- | --- |
| 分派 | 按程序顺序接收至多两条指令，为它们分配 ROB 和 IQ 槽。Store 还要占用推测写槽 | `allocate.fire`、`slot.iqMask`、`popCount` |
| 发射 | 从 10 项 IQ 中选择至多三条指令，先检查操作数和执行口，再按年龄选择 | `iqReadyBits`、`iqOlder`、`iqOlderStores`、`grant` |
| 执行 | 端口 0、1 处理整数运算和分支，端口 2 处理访存和乘除。执行寄存器隔开发射逻辑与写回唤醒路径 | `execReq`、`execHold`、`rob.io.complete` |
| 退休 | ROB 按序退休至多两条指令，更新 ARF 与 RAT，授权 Store，遇误预测时清空推测状态 | `retire`、`storeAuthorize`、`redirect` |

## 2. 接口说明

| 端口组 | 信号名 | 方向 | 位宽 | 含义与对接模块 |
| --- | --- | --- | --- | --- |
| `io.fetch` | `packets(0..1)` | Input | `Valid(MultiFetchPacket)` | 来自前端 `MultiFrontend.io.out`，包含 `pc/inst/next/history/fault` |
| `io.fetch` | `popCount` | Output | `log2Ceil(dispatchWidth + 1)` | 本拍 ROB 实际接收的指令数，默认可取 `0/1/2` |
| `io.fetch` | `redirect` | Output | `Valid(UInt(32))` | 预测失败时的正确跳转目标，送往前端 `redirect` |
| `io.fetch` | `train` | Output | `Valid(Training)` | 退休条件分支或 `JALR` 时训练前端预测器 |
| `io.mem` | `loadReq` | Output | `Decoupled(CoreLoadReq)` | 发往 DCache / LoadQueue 的读请求（带 `RobTag`、地址、`fn`、前递数据和掩码） |
| `io.mem` | `loadRsp` | Input | `Decoupled(CoreLoadRsp)` | 来自 DCache / LoadQueue 的 32 位对齐字返回，内部用 `LocalLoadValue` 扩展 |
| `io.mem` | `storeReq` | Output | `Decoupled(CoreStoreReq)` | 队首 Store 授权后发往访存系统的写请求（地址、对齐数据、4 位字节掩码） |
| `io.mem` | `storeRsp` | Input | `Valid(RobTag)` | 缓冲写的接收通知，或严格写和 MMIO 的成功确认 |
| `io.mem` | `flush` | Output | `1` | 撤销推测 Load，继续排空总线请求并保留已授权写 |
| `io.halted` | `halted` | Output | `1` | 核心向 `0x80000000` 完成停机写操作并退休后拉高 |

## 3. 简单实现思路

1. **分派与占槽**
   - 每个 lane 的 `DispatchSlot` 在本拍组合计算。只有 lane 0 的 `allocate.fire` 成立，lane 1 才能分派。
     `Rename` 通过 `intraGroup` 标记同组写后读依赖。
   - `slot.iqMask` 选出本条指令占用的 IQ 空位，未被接收时为零。每个空位只选择一次分派来源
     `incoming`，指令信息和两个操作数都来自这个 lane。本拍释放的 IQ 和 Store 空位从下一拍起可用。
   - 上升沿写入 `iqOlder` 时，保留仍在队中的指令，再加上同组更老的 `olderInGroup`。
     `olderStores` 同样包含同组较早分派的 Store，排除本拍已退休的写。
2. **从 IQ 到执行级**
   - 可以沿着 `slot.entry → iq(i) → issued` 追踪一条指令。等待发射期间，
     `IssueEntry` 中的完整 ROB tag、译码结果、PC 和 Store 槽号保持不变。
     发射时，前三项随两个操作数进入 `execReq(port)`，访存口另将 Store 槽号锁存到 `execStoreIdx`。
   - 两个 `OperandEntry` 监听 ROB 写回，允许在写回当拍唤醒。年龄矩阵和 Store 依赖随旧指令离队而更新。
   - 默认配置下，端口 0、1 共用 `integerCandidates`。端口 2 用 `lastPortCandidates`，
     只选 Load、Store 和乘除。即使两个源都就绪，Load 仍要等依赖的 Store 算出地址和数据，
     乘除要等 `mulDiv.io.req.ready`。改为单发射或双发射时，最后一口也能接收整数指令。
   - `IssueChoice` 给每个端口选择最老的合格项。`grant` 只是选择结果。
     只有执行口未停顿，才在上升沿锁存新请求并从 IQ 移除该项。
3. **访存与完成**
   - Store 分派时把 ROB 的完整 tag 写入 `storeBuffer(slot.entry.storeIndex).tag`。执行时用 `execStoreIdx`
     定位同一项，填入 `addr`、`data`、`mask` 并置位 `sbExecuted`。此时不会产生外部写。
   - Load 在执行级按字节选择比自己老且最近的 Store。LSU 接收请求时保存前递快照和完整 tag。
     数据返回时，Core 依据保存的偏移和 funct3 通过 `LocalLoadValue` 完成截取与符号扩展。
   - 三发射时乘除使用完成口 1，双发射时使用完成口 0。
     单发射时若乘除与 Load 同拍返回，LoadQueue 保持结果到下一次握手。
   - 例如，默认配置下端口 1 正在执行 ADD，若较早发出的 MUL 恰好返回，完成口 1 写回 MUL 自己的 tag 和结果。
     `execHold(1)` 保留 ADD，端口 1 本拍新选中的指令也留在 IQ。下一拍没有冲突时 ADD 才写回。
     若同时发生分支恢复，冲刷优先于上述所有操作。
4. **退休与恢复**
   - `ReorderBuffer` 在指令完成时比较预测地址和实际地址，将误预测标志保存至退休。
     退休遇到误预测时提交该指令并重定向，撤销所有更年轻的工作。
   - 每拍最多授权一次 Store。队首 `headStore` 的 index 和 generation 都与授权 tag 匹配，
     且该项有效、已执行时，Core 才能把整项交给 LSU。`storeAuthorize.fire` 和 `storeReq.fire` 是同一个接收事件。
   - 整机默认启用 `posted`。普通 RAM 写进入不可撤销队列即可同拍退休。若第 0 路是已完成且不会重定向的非 Store，
     第 1 路也可用此次授权。任一路退休 Store 都会弹出推测队首。后一拍的入队通知不会触发重复退休。
   - 若第 0 路刚刚入队退休，第 1 路需要重定向，则该重定向留到下一拍。这样全局冲刷信号不依赖写队列的 ready。
     MMIO 和 `--posted 0` 下的写必须等成功响应才能完成。

## 4. 同组 Store 后接 Load

假设同拍分派 `SW x1, 4(x29)` 和 `LW x2, 4(x29)`。

1. SW 占用推测槽 0。LW 的 `iqOlderStores` 包含槽 0，地址未就绪时留在 IQ。
2. SW 执行后，槽 0 中包含地址、x1 的值和掩码 `1111`。LW 可以发射。
3. 若 SW 已退休但写响应尚未返回，LSU 仍能从已授权写队列取到 x1。若 SW 尚未退休，Core 在请求中附上该值。
   两种情况下四个字节都被覆盖，握手的下一拍即可返回结果，无需读取 SRAM。
4. 若将 SW 换成 SB，LSU 只覆盖命中的字节，从缓存或回填获得其余字节。

## 5. 生成与验证

- `make core` 独立生成 Core，使用 BackendConfig 默认值，严格等待写确认。
- `make rtl` 通过 [StudentTop](../../src/pararisc/StudentTop.scala) 连接 Core、MultiFrontend、LSU 和共享 Bus。
  默认双取指、双分派、三发射、双退休。可用 `TOP_ARGS` 设置端口数量和队列深度。
- `python3 tests/memory_system/run.py --profile all` 检查 1、2、3 个发射口及不同 ROB、队列和 Cache 参数。
  [整机实验](memory-results.md) 记录课程测试与综合数据。
