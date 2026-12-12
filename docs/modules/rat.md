# RAT 寄存器重命名表

[实现入口](../../src/pararisc/RAT.scala) 为 `new RAT(BackendConfig())`。一个实例维护全部 32 个架构寄存器的依赖关系。默认每拍最多分派两条、退休两条，提供四个组合源查询口和三个分支检查点。`make rat` 直接生成整表 `RAT.sv`。

RAT 只记录最近一个尚未退休的写者。以 `x5` 为例，`mapped=false` 时从已提交的 ARF 读数，`mapped=true` 时按 `tag` 查 ROB 或等待对应的写回。RAT 不存储寄存器数值，也不负责分配 ROB、PRF 或 IQ 的槽位。

## 先看一个会同时遇到 RAW 和 WAW 的例子

假设分派前 `x5` 的写者是 A，以下两条指令同拍分派，新分配的 ROB tag 分别为 B、C。

```asm
addi x5, x5, 1     # lane 0，读 A，写 B
add  x5, x5, x5    # lane 1，两个源都读 B，写 C
```

| 时刻 | 读到的依赖 | 原因 |
| --- | --- | --- |
| 上升沿前，lane 0 查询 | A | 源操作数读取本拍写入前的映射 |
| 上升沿前，lane 1 查询 | B、B | 同组 RAW 旁路，两个 `intraGroup` 均为 1 |
| 分派上升沿后 | C | 两条都写 `x5`，按程序顺序保留较年轻的 C |
| A、B 退休后 | C | 退休必须同时匹配目的寄存器和当前完整 tag |
| C 退休后 | 无映射 | C 的值已写入 ARF |

如果 lane 1 因背压未能分派，只对 lane 0 置 `valid`，下一拍主表指向 B。
如果 lane 0 是写链接寄存器的 JALR，保存 `lane=0` 的检查点会包含 B，排除 C。
预测错误后恢复该快照即可保留 JALR 自己的结果。

## 接口与上升沿行为

分派和退休分别按程序顺序排列，lane 0 最老。Core 用实际的握手结果驱动 `valid`。
RAT 没有反压端口，Core 需要先确认 ROB、IQ 和分支检查点等资源可用。

| 接口 | 方向 | 语义 |
| --- | --- | --- |
| `dispatch(i)` | 输入 | `valid` 表示本拍接受该指令，`writes` 表示写寄存器。目的 `rd` 为 5 位，`tag` 为该指令新分配的 ROB 标识 |
| `retire(i)` | 输入 | 同样的字段，表示本拍实际退休的指令。匹配的主表和所有快照映射都会清除 |
| `rs(i)(s)` | 输入 | 每 lane 两个 5 位源编号，`s=0/1` 对应 rs1/rs2。未使用的源可接 0 |
| `sources(i)(s)` | 输出 | `mapped`、`tag`、`intraGroup`。无映射时 tag 输出零，合法的全零 tag 仍由 `mapped` 区分 |
| `save` | 输入 | `Valid`，每拍至多一条实际分派的分支。指定空闲的 `slot` 和分支所在的 `lane`，非写回分支也应保存 |
| `release` | 输入 | 每个检查点一位。分支预测正确时释放对应槽，允许同拍重新分配该槽 |
| `restore` | 输入 | `Valid`，指定预测错误的分支槽。恢复其快照，消费本槽并撤销所有更年轻的检查点 |
| `checkpointValid` | 输出 | 各槽本拍开始时的有效位。Core 可以从有效位和本拍 `release` 推导可分配槽 |
| `flush` | 输入 | 清除所有推测映射和检查点，用于不需要保留任何在途指令的恢复 |

- **正常周期**。查询看到沿前的状态及本组更老写者的旁路。退休与查询相遇时，仍可读取正在退休的 ROB 结果。上升沿先按退休 tag 清理旧映射，再依次应用分派写入。对 `x0` 的写入和旁路始终无效。
- **保存与恢复**。检查点保存到分支自身为止的映射。恢复优先于分派和保存，同拍退休仍会清理恢复值。恢复槽必须有效。同步复位与 `flush` 优先级最高。复位、全清或恢复当拍查询均输出无依赖，Core 须禁止发布新指令。
- **乱序释放**。每个槽记录保存时尚未解决的更老分支集合 `older`。释放槽时，同步从所有集合中移除该位。例如先存槽 0、再存槽 1，之后释放并重用槽 0，此时槽 0 比槽 1 年轻。恢复槽 1 时不能保留新槽 0。
- **资源不足**。若同组有两条需要检查点的分支，Core 需将后一条留到下一拍。所有槽都满且无释放时，应在需要新检查点的分支处停止分派。

## 参数与集成边界

| Scala 参数 | 命令行 | 默认 | 范围 |
| --- | --- | --- | --- |
| `dispatchWidth` | `--dispatch-width` | 2 | 1、2 |
| `commitWidth` | `--commit-width` | 2 | 1、2，独立于分派宽度 |
| `robEntries` | `--rob` | 32 | 至少 2，允许非二次幂 |
| `generationBits` | `--generation-bits` | 8 | 至少 1 |
| `checkpoints` | `--checkpoints` | 3 | 1 到 ROB 深度，槽号至少 1 位 |

分派、退休和检查点边界参考 `dual-issue-chisel/src/main/scala/tier3/Rename.scala` 及 `Core.scala`（ParaRisc `5018268`）。
本实现采用 [RobTag](../../src/pararisc/Common.scala) 的 `index + generation`，并在 RAT 内记录检查点占用和年龄。
默认 tag 为 5 + 8 位。更宽的 tag 增加快照存储和退休比较逻辑，有限代际计数回绕之前仍需排空旧事务。

独立 RAT 和 [RAT 与 ARF 的联合模块 Rename](arf.md) 共用 `RATPorts`。独立端口保持不变。
`Rename` 在每个 `retire(i)` 中增加 32 位 `data`，并为每个源并行输出 `architectural(i)(s)`。
恢复时仅清理推测映射，同拍获准退休的指令仍更新 ARF。

[ROB](rob.md) 与 Rename 使用同一组分派宽度、退休宽度和 tag 参数。分派写入对应各口的
`allocate(i).fire`，退休清理对应 `retire(i).fire`。当前 ROB 在退休时重定向，集成时用 `flush` 清理年轻映射。
RAT 支持的提前恢复还需要全局分支控制与 ROB、IQ 等模块配合。
[Operand](operand.md) 使用完整 tag 匹配广播，并强制 `intraGroup` 源等待同组生产者。

## 生成与逐拍验证

```sh
mill --no-server chisel.compile
make rat
make rat BUILD=build/rat-small RAT_ARGS="--dispatch-width 1 --commit-width 1 --rob 7 --generation-bits 2 --checkpoints 1"
make rename
python3 tests/multi_rat/run.py
python3 tests/multi_arf/run.py
```

[生成器](../../src/pararisc/Generate.scala) 在 `$BUILD/rat/rtl/` 下写入 `RAT.sv`、`filelist.f` 和 `elaboration.json`。
[回归脚本](../../tests/multi_rat/run.py) 使用独立临时目录，检查参数后启用 Verilator `-Wall --assert` 及 Chisel 断言层。
[参考模型](../../tests/multi_rat/rat.cpp) 用按时间排序的快照列表跟踪年龄，在上升沿前检查源查询和旁路，沿后检查检查点有效位并遍历 32 个寄存器。
四种分派和退休宽度组合各包含定向用例及 10,000 拍固定种子随机测试。
