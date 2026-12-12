# Execute

[Execute](../../src/pararisc/Execute.scala) 按 `BackendConfig.issueWidth` 生成 1 到 3 个组合执行口。
每个 `in(i)` 携带完整 ROB tag、[译码结果](../decoder.md)、PC 和两个寄存器值。
同拍输出 `out(i)`，保留输入 tag。调用方必须按该口的实际发射和指令类型产生完成有效位。

| 指令 | `data` | `actualNext` |
| --- | --- | --- |
| 普通 ALU、AUIPC | 运算结果 | PC + 4 |
| LUI | 立即数 | PC + 4 |
| JAL | PC + 4 | PC + 立即数 |
| JALR | PC + 4 | 基址加立即数后清零最低位 |
| 条件分支 | 不写回 | `taken` 为真时取 PC + 偏移，否则取 PC + 4 |

每个口的三个 [Adder32](adder.md) 并行计算 ALU 加减、访存地址和分支目标。
条件分支直接比较寄存器操作数，`fn(2,1)` 区分相等、有符号小于和无符号小于，`fn(0)` 决定是否取反。
例如比较 `0xffffffff` 和 `1` 时，BLT 成立，BLTU 不成立。

访存指令使用 `addr`，它等于原始基址加立即数。Load 等待访存结果，Store 由队首授权并确认。
RV32M 指令等候 [MulDiv](muldiv.md) 返回。上述指令都不能直接把组合 ALU 输出当成完成结果。

```sh
make execute BACKEND_ARGS="--issue-width 3"
python3 tests/multi_backend/run.py
```
