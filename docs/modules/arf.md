# ARF 架构寄存器堆与 Rename

[ARF.scala](../../src/pararisc/ARF.scala) 中的 `ARF` 保存 RV32 整数寄存器的已提交值。
`Rename` 把它与 [RAT](rat.md) 并联。每个源只给一次寄存器编号，即可同时读出架构值和在途生产者。
每个退休 lane 也只给一次退休事件，避免两张表在不同拍更新。

## 如何读一个源

| `sources(i)(s)` | 操作数来自哪里 |
| --- | --- |
| `mapped=false` | 直接取 `architectural(i)(s)`。读 `x0` 恒为零 |
| `mapped=true`，`intraGroup=false` | 用完整的 `tag` 查 ROB 或等待对应的写回，架构值可能已经过时 |
| `intraGroup=true` | 等待同组较老指令的结果。刚分配的 ROB 槽可能还留着上一次的值 |

例如，`x5` 的已提交值为 7，指令 A 将写入 8，较年轻的 B 将写入 9。
在 A 和 B 都已分派、尚未退休时，RAT 指向 B，ARF 仍返回 7。

| 时刻 | RAT 对 `x5` 的查询结果 | ARF 读值 |
| --- | --- | --- |
| A 退休的上升沿前 | B | 7 |
| A 退休的上升沿后 | B | 8 |
| B 退休的上升沿后 | 无映射 | 9 |

若 A 和 B 同拍退休，lane 0 送 A，lane 1 送 B。沿后直接读到 9。
若只有 A 在途，本拍正要退休，沿前仍需能从 ROB 读到 A 的结果，ARF 不做退休数据的组合旁路。

## 端口与时序

两个模块共用 [RATConfig](../../src/pararisc/RAT.scala)。`dispatchWidth` 和 `commitWidth` 独立取 1 或 2，
默认均为 2，对应四个组合读口和两个同步写口。ROB 深度、代际位数与检查点数量只影响 RAT。

| 端口 | 方向 | 含义 |
| --- | --- | --- |
| `rs(i)(s)` | 输入 | 第 i 个分派 lane 的 5 位源地址，s 为 0 或 1，依次对应 rs1、rs2 |
| `architectural(i)(s)` | 输出 | 对应源的 32 位已提交值，读地址改变后组合可见 |
| `retire(i)` | 输入 | `valid`、`writes` 各 1 位，`rd` 为 5 位，`data` 为 32 位。联合模块另带 `tag` |

`Rename` 其余端口与 [RAT 的接口](rat.md#接口与上升沿行为) 一致。两个模块均无反压。
上游只对实际退休的指令置 `valid`。例如，接现有单路 [ReorderBuffer](../../src/pararisc/ReorderBuffer.scala)
时，`retire(0).valid` 应接 `rob.io.retire.fire`。从同一份 `bits` 取出 `allocation.writesRd`、
`allocation.rd`、`tag` 和 `result`，依次驱动 `writes`、`rd`、`tag` 和 `data`。
未被接受的队首指令、执行完成广播和错误路径的结果都不能驱动退休写口。

- **写入**。仅当 `valid && writes && rd =/= 0.U` 时更新目的行。
  `x1` 至 `x31` 各实例化一个 [LocalArchWord](../../src/pararisc/LocalLogic.scala)，独立比较所有退休 lane。
  两路写不同地址均生效，写同一地址则较年轻的有效写者胜出。`x0` 直接接零。
- **复位**。同步高有效，在上升沿把所有行清零，优先于两路写入。
- **恢复**。`restore` 和 `flush` 只作用于 RAT，Core 在恢复拍禁止新分派。
  已提交的值保持，同拍获准退休的更老指令继续写入，检查点无需复制 ARF。

## 生成与验证

```sh
make arf
make rename
make arf BUILD=build/arf-small ARF_ARGS="--dispatch-width 2 --commit-width 1"
make rename BUILD=build/rename-small RENAME_ARGS="--dispatch-width 1 --commit-width 2 --rob 8 --generation-bits 3 --checkpoints 2"
python3 tests/multi_arf/run.py
python3 tests/multi_rat/run.py
```

`$BUILD/arf/rtl/` 与 `$BUILD/rename/rtl/` 各有顶层文件、`filelist.f` 和 `elaboration.json`。
编译时使用相应的文件列表，以包含所有寄存器行。联合模块还需要启用 RAT 的断言层，命令见
[回归脚本](../../tests/multi_arf/run.py)。

[逐拍测试](../../tests/multi_arf/arf.cpp) 对 ARF 和 Rename 分别跑四种宽度组合。
每组先测复位、无效写、同址读写、WAW 和恢复等边界，再用固定种子模拟 10,000 拍按序退休。
每拍在上升沿前后核对源值，沿后遍历 32 个寄存器。联合测试同时核对依赖和组内旁路。

现有 ROB 每拍最多分配和退休各一条。联合模块尚未接入整机，双路读写的面积、扇出和时序需在集成后测量。
