# Decoder

[Decoder](../src/pararisc/Decode.scala) 为每个分派口生成相同的组合译码逻辑。
`inst(i)` 输入一条 RV32 指令，`d(i)` 在同拍输出 `Decoded`。下游按前端的有效位和分派握手决定是否使用。
取指故障优先于普通译码。指令格式见[指令速查](../instructions.md)。

| 字段 | 用途 |
| --- | --- |
| `rs1/rs2`、`use1/use2` | 查询 Rename。未使用的源无需等候写回 |
| `rd`、`writes` | 目的寄存器与写使能。Rename 和 ROB 会过滤 x0 |
| `imm`、`pcA`、`immB` | 32 位立即数和 ALU 输入选择 |
| `fn`、`sub` | 运算或访问类型。减法和算术右移使用 `sub` |
| `lui/branch/jal/jalr` | 结果和下一 PC 选择 |
| `load/store/muldiv` | 执行单元选择 |
| `illegal` | 当前译码规则不支持的指令。此标志不覆盖所有保留编码 |

[Common.scala](../src/pararisc/Common.scala) 中的 `jumpOffset`、`branchOffset` 同时供取指回填和译码使用。
例如 `0xffdff0ef` 译出 `jal x1, -4`，执行时跳到原 PC 减 4，写回原 PC 加 4。

```sh
make decoder BACKEND_ARGS="--dispatch-width 2"
python3 tests/multi_backend/run.py
```
