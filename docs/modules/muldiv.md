# MulDiv 共享乘除单元

[MulDiv](../../src/pararisc/MulDiv.scala) 接收多个发射口仲裁后的一条请求。
`req.fire` 在上升沿接收 `a`、`b`、`fn` 和完整的 `RobTag`。忙期间 `req.ready=0`，
`activeTag` 标识当前操作。空闲时不应使用 `activeTag`。

| `fn` | 运算 | 数据通路 |
| --- | --- | --- |
| 0 | MUL | 乘积低 32 位 |
| 1、2、3 | MULH、MULHSU、MULHU | 有符号、混合符号、无符号乘积高 32 位 |
| 4、5 | DIV、DIVU | 有符号、无符号商 |
| 6、7 | REM、REMU | 有符号、无符号余数 |

乘法在接收沿锁存四个 16×16 部分积及符号修正量，再用一拍合并并进入结果状态。
除法先取绝对值，再做 32 拍移位试减。除数为零时商为全 1，余数为原被除数。
有符号最小值除以 -1 时商保留原位型，余数为零。

一次试除同时产生商和余数。`dividendKey`、`divisorKey` 和 `unsignedKey`
保存最近一次试除的两个原始操作数与有无符号类型。三者都匹配时，
新请求锁存自己的 tag 和 fn，下一拍直接从 `divFinish` 返回。
例如 `DIVU` 后紧跟相同输入的 `REMU` 可以省掉第二次 32 拍试除，
改用有符号 `REM` 则必须重新计算。乘法不会覆盖商余寄存器。

开始一次新试除时立即清除 `cached`。只有未被取消的 `divFinish` 可以发布新结果。
中途冲刷不会留下可复用的部分商。已经算完的商和余数只依赖操作数，可以跨冲刷保留，
被冲刷的 tag 不会用于下一条请求。

结果状态下 `rsp.valid` 拉高一拍，`rsp.bits` 提供原始 tag 和数据。
接口没有返回反压，集成时须保证本拍有完成口可用。复位或 `kill` 会同时禁止接收和返回，
即使取消与完成同拍也不广播，下一拍回到空闲。恢复控制应只取消被撤销的工作。

```sh
make muldiv BACKEND_ARGS="--rob 32 --generation-bits 8"
python3 tests/multi_backend/run.py
```

[后端回归](../../tests/multi_backend/backend.cpp) 同时检查返回数据、tag 和延迟，
覆盖全部八个 RV32M 操作、除零、溢出、跨乘法复用、切换符号类型和试除中途取消。
