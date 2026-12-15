# Core 多发射乱序执行核心

[Core](../../src/pararisc/Core.scala) 将译码、重命名、操作数收集、发射队列、乱序执行、Store Buffer 和重排序缓冲串接起来，实现单核内部的 **2 路分派、3 路发射、2 路按序提交** RV32IM 处理器核心（参数由 `BackendConfig` 控制）。

## 1. 模块职责

- **分派与重命名**：接收取指前端最多 2 条指令，按前缀顺序完成译码、`Rename`（含同组依赖旁路 `intraGroup`）、`SourceOperand` 操作数收集、`ReorderBuffer` 分配与 Store Buffer 占槽。
- **发射队列与乱序调度**：维护 8 格发射队列、`OperandEntry` 写回唤醒以及精确的指令间年龄矩阵（`iqOlder`）和 Store 依赖掩码（`iqOlderStores`），交给 `IssueChoice` 每拍最多挑选 3 条指令发射。
- **执行与写回**：在发射与执行之间隔一拍流水寄存器避免组合环；端口 0/1 执行整数算术、逻辑、移位与分支，端口 2 负责 Load / Store / `MulDiv`；Load 支持按字节从 Store Buffer 全量前递，部分重叠时暂停重试，不重叠时发往外部访存。
- **按序提交、分支冲刷与停机**：由 `ReorderBuffer` 按序退休并更新 `ARF` 与 `RAT`；Store 经过 `storeAuthorize / storeComplete` 握手后从 Store Buffer 按序写回外部内存；分支或跳转预测失败时通过 `redirect` 清空推测状态并训练前端分支预测器；向 `0x80000000` 提交 Store 后置位 `halted`。

## 2. 接口说明

| 端口组 | 信号名 | 方向 | 位宽 | 含义与对接模块 |
| --- | --- | --- | --- | --- |
| `io.fetch` | `packets(0..1)` | Input | `Valid(MultiFetchPacket)` | 来自前端 `MultiFrontend.io.out`，包含 `pc/inst/next/history/fault` |
| `io.fetch` | `popCount` | Output | `2`（`countBits`） | 通知前端本拍实际收走的指令数（`0/1/2`） |
| `io.fetch` | `redirect` | Output | `Valid(UInt(32))` | 预测失败时的正确跳转目标，送往前端 `redirect` |
| `io.fetch` | `train` | Output | `Valid(Training)` | 退休条件分支或 `JALR` 时训练前端预测器 |
| `io.mem` | `loadReq` | Output | `Decoupled(CoreLoadReq)` | 发往 DCache / LoadQueue 的读请求（带 `RobTag`、地址、`fn`） |
| `io.mem` | `loadRsp` | Input | `Valid(CoreLoadRsp)` | 来自 DCache / LoadQueue 的 32 位对齐字返回，内部用 `LocalLoadValue` 扩展 |
| `io.mem` | `storeReq` | Output | `Decoupled(CoreStoreReq)` | 队首 Store 授权后发往访存系统的写请求（地址、对齐数据、4 位字节掩码） |
| `io.mem` | `storeRsp` | Input | `Valid(RobTag)` | 外部确认 Store 写入完成后返回对应 `RobTag` |
| `io.mem` | `flush` | Output | `1` | 发生分支重定向时通知外部访存取消在途错误路径请求 |
| `io.halted` | `halted` | Output | `1` | 核心向 `0x80000000` 完成停机写操作并退休后拉高 |

## 3. 简单实现思路

1. **分派级（当前周期组合逻辑 + 上升沿分配）**：
   - 先用编码器在未占用（`!iqValid`）的槽位里找出最多 2 个空位，同时检查 Store Buffer 是否有足够空位；
   - 按前缀顺序决定 lane 0、lane 1 是否有效分派，并由 `Rename` 检测同拍 `lane 0 -> lane 1` 写后读依赖（`intraGroup`）；
   - 时钟上升沿将指令信息写入 `iqValid / iqDecoded / iqTag / iqPc`，新入队指令的 `iqOlder` 设为所有仍在队中的更老槽位（lane 1 还要加上 lane 0）。
2. **发射与执行流水边界**：
   - `OperandEntry` 监听 `ROB.io.writebacks(0..2)`，与 `iqValid` 一起给出就绪掩码；Load 在还有未执行完的更老 Store（`unresolvedOlderStore`）时不参与发射，保证不会读到未计算地址的旧写；
   - `IssueChoice` 选出各口最老的合格槽位后，在时钟上升沿锁存进执行级寄存器 `execValid / execReq`，从而彻底断开 `IssueChoice -> Execute -> ROB.complete -> OperandEntry` 之间的组合环。
3. **Store Buffer 前递与外部提交**：
   - Store 在执行级写入自己的 `sbAddr / sbData / sbMask` 并置位 `sbExecuted`；
   - Load 在执行级按 4 个字节分别寻找匹配高地址的最年轻已执行更老 Store：若读掩码全部命中则直接经 `forwardFormatter` 写回；若完全不重叠则发给 `io.mem.loadReq`；若仅部分字节命中则置高 `execHold` 等待重叠的旧 Store 退休后再重试；
   - Store 到达 ROB 队首时，`ReorderBuffer` 通过 `storeAuthorize` 与 Store Buffer 对齐并由 `io.mem.storeReq` 发出，收到 `io.mem.storeRsp` 后完成退休并释放 Store Buffer 队头。

## 4. 一个简单例子

假设同拍分派两条指令：
- **lane 0**：`SW x1, 4(x29)`（写 `0x104`，分到 `sbSlot = 0`、`RobTag = 4`）
- **lane 1**：`LW x2, 4(x29)`（读 `0x104`，分到 `RobTag = 5`）

执行过程：
1. 分派时，lane 1 在 `iqOlderStores` 中记下了第 0 号 Store 槽位；此时 Store 还没算出地址，`unresolvedOlderStore = 1`，所以 `LW` 先留在 IQ 里等待，端口 2 先发射 `SW`。
2. `SW` 到达执行级，算出地址 `0x104`、写数据和掩码 `1111` 并写入 Store Buffer 0 号槽，同时把 `sbExecuted(0)` 置 `1`。
3. 下一拍 `LW` 的 `unresolvedOlderStore` 变为 `0` 并获得发射；在执行级对比发现 0 号槽高地址和 4 个字节掩码完全覆盖本次读请求，当拍直接通过 `forwardFormatter` 把 `x1` 前递写入 `ROB.complete(2)`，无需访问外部内存。

## 5. 当前完成情况

- **已完成**：
  - [Core.scala](../../src/pararisc/Core.scala) 编写完成，可通过 [Generate.scala](../../src/pararisc/Generate.scala) 与 `make core` 独立生成 `Core.sv`。
  - 在被 Git 忽略的 `build/core/tests/` 下完成 Verilator 联合仿真（`verilator --assert -Wall -Wno-UNUSEDSIGNAL` 含 Chisel 断言层）：覆盖 2 路 ALU 与同组 `intraGroup` RAW/WAW/`x0` 保护、RV32M 全部 8 条乘除及边界条件、条件分支/`JAL`/`JALR` 误预测重定向与错误路径 Store 冲刷、多周期 Load 延迟 + Store Buffer 全量前递 + 部分字节重叠等待 + `0x80000000` 停机，4 组测试全部通过。
- **待联调**：
  - 分支重定向当前接在 ROB 退休点；待搭档的 `DCache` 与 `LoadQueue` 完成后，在 [StudentTop.scala](../../src/pararisc/StudentTop.scala) 中将 `MultiFrontend`、`Core`、`DCache` 与 [Bus.scala](../../src/pararisc/Bus.scala) 接入整机，运行 `make test`、`make perf` 和 `make synth`（如需要更高 IPC，可在后续联调时启用 `RAT` 的检查点早期分支恢复）。
