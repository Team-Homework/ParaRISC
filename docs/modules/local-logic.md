# LocalLogic

[LocalLogic.scala](../../src/pararisc/LocalLogic.scala) 保留综合层次标记和两种实际的寄存器、访存组件。
`LocalLogic` 通过 `keep_hierarchy` 标记 [Adder32](adder.md)、进位节点、架构寄存器行和 Load 数据选择器。

## LocalArchWord

[ARF](arf.md) 为 x1 至 x31 各实例化一行。x0 直接接零。
`retire(i)` 携带 `valid`、`writes`、`rd`、`data`。写使能有效且地址命中该行时，在上升沿写入 32 位值。
同步复位清零，优先于退休。双写同址时保留较年轻的 lane 1。输出 `value` 始终为该行当前值。

## LocalLoadValue

将 `word` 逻辑右移 `offset * 8` 位，然后按 `fn` 选择字节、半字或整字。
LB、LH 做符号扩展，LBU、LHU 做零扩展，LW 取完整的 32 位值。调用方保证访问对齐且编码有效。
例如 `word=0x123480ab`、`offset=1` 时，LB 返回 `0xffffff80`，LBU 返回 `0x00000080`。

```sh
make local-logic BACKEND_ARGS="--commit-width 2"
python3 tests/multi_arf/run.py
```

两个组件各有独立的 `filelist.f`，分别在 `$BUILD/local-logic/rtl/arch-word/` 和 `load-value/`。
推测结果由 [ROB](rob.md) 保存，地址由 [Execute](execute.md) 计算。
