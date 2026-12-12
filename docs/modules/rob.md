# ReorderBuffer 与后端参数

[ReorderBuffer](../../src/pararisc/ReorderBuffer.scala) 按分派顺序保存指令，按完整 tag 乱序接收完成结果，
从队首按序退休。分配口、退休口各自按从老到新的顺序编号。所有状态在时钟上升沿更新。

## 同一份配置

[BackendConfig](../../src/pararisc/Common.scala) 供后端各模块复用。单路与多路使用相同的实现。
[前端取指宽度](multi-frontend.md) 可以独立选择。

| 参数 | 默认值 | 范围和作用 |
| --- | --- | --- |
| `dispatchWidth` | 2 | 1 或 2。译码、重命名、ROB 分配，每条指令查询两个源 |
| `commitWidth` | 2 | 1 或 2。控制 ROB 退休和 ARF 写口 |
| `issueWidth` | 3 | 1 到 3。发射选择、组合执行、完成和写回广播的端口数量 |
| `robEntries` | 32 | 至少 2，允许非二次幂 |
| `generationBits` | 8 | 至少 1，标识同一槽位的不同使用周期 |
| `checkpoints` | 3 | 1 到 ROB 深度，控制 RAT 快照数量 |
| `iqEntries` | 8 | 至少 2，控制 [IssueChoice](issue-choice.md) 的候选槽位数 |

## 从分派到退休

1. **分配**。每口给出 `allocationTag(i)`。只有 `allocate(i).fire` 才占用该槽，分派控制应将同一事件和 tag 送入 [Rename](arf.md)。
   后一口仅在前一口被接受时可用。按拍初空位分配，本拍退休的位置从下一拍可用。
2. **查询**。将 `sources(i)(s).tag` 接到 `lookup(i)(s)`。槽位有效、代际一致、指令已完成且确实写寄存器时，
   `results(i)(s).valid` 才有效。分派还要检查 [Operand](operand.md) 中的映射与组内依赖。
3. **完成**。每个 `complete(k)` 是一条无需反压的 `Valid` 事件。可以来自 [Execute](execute.md)、[MulDiv](muldiv.md) 或 Load。
   接收当前活跃、未完成、非 Store 指令的结果。同一 tag 重复到达时取最小端口号。只有需要写寄存器的结果才出现在 `writebacks`。
   当拍可以旁路，下一拍才可通过 `results` 读到或退休。乘除法与其他结果的端口仲裁由上游完成。
4. **退休**。只有已完成且所有更老指令均在本拍退休的项才能置 `retire(i).valid`。
   使用 `retire(i).fire` 驱动 RAT 与 ARF。如果只接受第一条，第二条在下一拍移到端口 0。端口号不表示稳定的指令身份。
5. **重定向**。控制流指令退休时若预测错误，`redirect` 同拍给出正确 PC。该指令和本拍已退休的更老指令正常提交，
   所有更年轻的退休口、分配口和完成广播都被屏蔽。沿后队列为空，槽位保留各自的代际计数。

例如 A、B、C 依次分配，B 和 C 先完成。只要 A 未完成，B 就不能退休。
若 A 完成后的下一拍 A、B 同时退休，且 B 的分支预测错误，A、B 的架构写入都生效，C 被撤销。
若改为 A 预测错误，则只有 A 退休。

## Store 与旧响应

Store 到达队首才拉高 `storeAuthorize.valid`，在握手前保留原 tag。握手后暂停授权，
至少下一拍起才接受匹配该 tag 的 `storeComplete`。完成后即使退休口背压，也不会重复授权。
错误代际、未经授权的确认和普通执行口送来的 Store 结果均无效。

每次分配将目标槽位的 generation 加一。分支恢复后复用同一槽位，旧结果无法命中新指令。
代际位数有限，上游需在相同 tag 再次出现前取消或排空旧事务。同步复位同时清空 ROB 和代际，
与其连接的执行、访存模块也要同步复位或阻止旧事务返回。

## 生成与测试

```sh
make rob
make backend BACKEND_ARGS="--dispatch-width 2 --commit-width 1 --issue-width 2 --rob 7 --generation-bits 3 --checkpoints 2 --iq-entries 4"
python3 tests/multi_backend/run.py
```

`make backend` 将七个后端模块分别生成到 `$BUILD/backend/rtl/<模块>/`，每个目录有独立的
`filelist.f` 和 `elaboration.json`。独立生成 Rename、RAT 和 ARF 时使用各自的参数入口，详见 [RAT](rat.md)。

[回归](../../tests/multi_backend/run.py) 联编七个独立模型，按四种配置检查译码、执行、选择、唤醒、乘除法和 ROB。
[ROB 参考模型](../../tests/multi_backend/rob.cpp) 使用软件队列，每组模拟 10,000 拍。
这些测试未覆盖完整 Core、IQ、独立 PRF、LSU 或 AXI 整机连接。
