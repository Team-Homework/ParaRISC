# 操作数读取与唤醒

[Operand.scala](../../src/pararisc/Operand.scala) 使用 [BackendConfig](../../src/pararisc/Common.scala)
统一分派宽度和完成口数量。每个 `Operand` 包含 `ready`、`data` 和完整的 `tag`。
未就绪时数据输出为零。分派与 IQ 只接收 [ROB](rob.md) 过滤后的 `writebacks`。

## SourceOperand

对每个分派 lane 的 rs1、rs2 同时做以下组合判断。

| 情况 | 结果 |
| --- | --- |
| `used=false` | 已就绪，返回零 |
| `mapped=false` | 已就绪，返回 [ARF](arf.md) 的 `architectural` |
| `intraGroup=true` | 等待同组生产者，忽略既有结果和广播 |
| 匹配有效写回 | 直接旁路本拍结果 |
| `results.valid=true` | 取上升沿前已保存的 ROB 结果 |
| 其他 | 等待对应 tag |

`sources` 来自 [Rename](rat.md)，同一位置的 `sources.tag` 送入 ROB 的 `lookup`。
`results` 必须与该查询一一对应。没有映射时不要用 tag 的数值判断依赖，全零 tag 也是合法值。

## OperandEntry

每个 IQ 源使用一个寄存器。将 `SourceOperand` 的输出接到 `prepare.bits`，只在实际装入时置 `prepare.valid`。
正在等待的操作数命中写回时，同拍输出就绪，沿后保存数据。已就绪的值不会被后续广播覆盖。
新装入优先于捕获旧操作数的旁路结果，`clear` 或同步复位优先级最高。
`clear` 会组合屏蔽输出，只用于撤销，不能由同拍依赖 `ready` 的发射选择反向驱动。

```sh
make source-operand BACKEND_ARGS="--dispatch-width 2 --issue-width 3"
make operand-entry BACKEND_ARGS="--issue-width 3"
python3 tests/multi_backend/run.py
```
