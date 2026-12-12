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

结果状态下 `rsp.valid` 拉高一拍，`rsp.bits` 提供原始 tag 和数据。
接口没有返回反压，集成时须保证本拍有完成口可用。复位或 `kill` 会同时禁止接收和返回，
即使取消与完成同拍也不广播，下一拍回到空闲。恢复控制应只取消被撤销的工作。

```sh
make muldiv BACKEND_ARGS="--rob 32 --generation-bits 8"
python3 tests/multi_backend/run.py
```

乘法和除法共用此实现，原 `make multiplier` 入口已移除。
