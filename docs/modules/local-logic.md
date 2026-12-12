# 核心基础小构件（LocalLogic）

`src/pararisc/LocalLogic.scala` 提供综合边界基类 `LocalLogic` 以及面向 `Core` 的 7 个基础小构件，目前均尚未接入 `Core`。

结构以 `single-issue-chisel v110` 冻结源码 `LocalLogic.scala` 为基线：
- **层次保留约定**：`LocalArchWord`、`LocalCounter`、`LocalAddress`、`LocalResultWord`、`LocalLoadValue` 继承 `LocalLogic`（保留 `(* keep_hierarchy = 1 *)`）；`LocalMask` 与 `LocalWord` 直接继承 `Module`，允许跨层综合优化。
- **与参考基线的差异**：`LocalAddress` 直接实例化本仓库的 `Adder32`（固定 `cin = false.B`），暂未包含未启用的 `directBypass` 可选分支；`LocalResultWord` 使用本仓库的 `Vec(3, Completion)`，暂未包含未启用的 `resultSliceBits < 32` 切片、`preparedLoadResult` 与 `bankedReturnMatch` 分支。

## 模块职责与接口

除下表端口外，各模块自带 `clock/reset`。

### 1. `LocalMask(width = 32)`（纯组合，继承 `Module`）

按选通开关放行或清零数据，配合按位或树实现高速多路读表。

| 端口 | 方向、位宽 | 含义 |
| --- | --- | --- |
| `selected` | 输入，1 位 | 选通信号（`1` 放行，`0` 输出全 `0`） |
| `word` | 输入，W 位 | 输入数据 |
| `value` | 输出，W 位 | `word & Fill(width, selected)` |

### 2. `LocalWord(width = 32)`（时序，继承 `Module`）

带写使能 `prepare` 的通用不复位锁存寄存器，用于存放执行级/队列字段。

| 端口 | 方向、位宽 | 含义 |
| --- | --- | --- |
| `prepare` | 输入，1 位 | 写使能 |
| `data` | 输入，W 位 | 待锁存数据 |
| `value` | 输出，W 位 | 当前寄存值 |

### 3. `LocalArchWord(index = 1, commitWidth = 2)`（时序，继承 `LocalLogic`）

[ARF](arf.md) 为 `x1` 至 `x31` 各实例化一行，`x0` 直接接零。每行同步复位为零，复位优先于写入。
退休宽度可选 1 或 2。各行独立判断命中，同拍两路都写本行时保留较年轻的 lane 1 的值。

| 端口 | 方向、位宽 | 含义 |
| --- | --- | --- |
| `retire(i).valid` | 输入，1 位 | 本拍实际退休，lane 0 最老 |
| `retire(i).writes` | 输入，1 位 | 该指令写架构寄存器 |
| `retire(i).rd` | 输入，5 位 | 目的寄存器编号，非零且等于 `index` 才命中 |
| `retire(i).data` | 输入，32 位 | 提交写回结果 |
| `value` | 输出，32 位 | 本行当前值，写入在上升沿后可见 |

### 4. `LocalCounter(width = 5)`（时序，继承 `LocalLogic`）

同步计数器，复位为 `0`；用于为 4 个 `RAT` 检查点各自提供独立的 ROB `head` 副本以分散扇出。

| 端口 | 方向、位宽 | 含义 |
| --- | --- | --- |
| `step` | 输入，1 位 | 递增使能（连接 ROB 提交 `retire`） |
| `clear` | 输入，1 位 | 清零信号（优先级高于 `step`） |
| `value` | 输出，W 位 | 当前计数值（`width = 5` 时从 `31` 自动环绕到 `0`） |

### 5. `LocalAddress`（时序，继承 `LocalLogic`）

发射时用 `Adder32` 计算并锁存 32 位访存/跳转地址，使下一拍进入访存阶段时无需等待加法器延迟。

| 端口 | 方向、位宽 | 含义 |
| --- | --- | --- |
| `prepare` | 输入，1 位 | 锁存使能（连接 Core 发射信号 `issue`） |
| `base` | 输入，32 位 | 基址操作数（`rs1`） |
| `immediate` | 输入，32 位 | 偏移立即数 |
| `value` | 输出，32 位 | 锁存后的 32 位地址 |

### 6. `LocalResultWord(index = 0, robEntries = 32)`（时序，继承 `LocalLogic`）

ROB 单表项（编号 `index`）的 32 位结果槽，每拍监听 3 条写回通道 `Completion`。

| 端口 | 方向、位宽 | 含义 |
| --- | --- | --- |
| `completions` | 输入，3×`Completion` | 来自 ALU / Load / MulDiv 三条写回广播通道 |
| `completed` | 输出，1 位（组合） | 本拍是否有通道命中 `index`（通知 Core 上升沿置 `done`） |
| `value` | 输出，32 位（寄存器） | 锁存好的运算结果（命中下一拍生效，供 `SourceOperand` / 提交读出） |

### 7. `LocalLoadValue`（纯组合，继承 `LocalLogic`）

将 D-Cache 返回的 4 字节对齐 32 位整字按地址低 2 位右移对齐，并完成字节/半字的符号或零扩展。

| 端口 | 方向、位宽 | 含义 |
| --- | --- | --- |
| `word` | 输入，32 位 | 4 字节对齐的 32 位整字 |
| `offset` | 输入，2 位 | 访问地址低 2 位 `addr(1, 0)` |
| `fn` | 输入，3 位 | `funct3`（`000 LB`、`001 LH`、`010 LW`、`100 LBU`、`101 LHU`） |
| `value` | 输出，32 位 | 对齐并扩展后的 32 位加载结果 |

## 简单例子

- **`LocalResultWord` 周期边界**：第 1 拍通道 0 广播 `(#0, 0x1234)` 时，`completed` 立即在当拍拉高为 `1`，而 `value` 在第 1 拍结束的时钟上升沿才更新为 `0x1234`（第 2 拍可见）。
- **`LocalLoadValue` 字节对齐**：整字 `word = 0x1234_80ab`，`offset = 1`（右移 8 位后低字节为 `0x80`）：`fn = 000 (LB)` 输出 `0xffff_ff80`，`fn = 100 (LBU)` 输出 `0x0000_0080`。

## 验证记录

当前 `LocalArchWord` 的单路、双路退休接口由 `python3 tests/multi_arf/run.py` 随 ARF 和 Rename 一起验证。
下方历史记录使用改动前的单路 `commit/rd/data` 接口。

2026-12-11 已执行并通过：

```sh
mill --no-server chisel.compile
make local-logic
```

- 在 `build/local-logic/rtl/` 生成全部 7 个模块及 `Adder32.sv`、`CarryPrefix.sv`：
  - 已核对 `LocalArchWord`、`LocalCounter`、`LocalAddress`、`LocalResultWord`、`LocalLoadValue` 均带有 `(* keep_hierarchy = 1 *)`；
  - 已核对 `LocalMask` 与 `LocalWord` 不带 `keep_hierarchy` 属性。
- Verilator 联合测试位于 `build/local-logic/tests/local_logic_top.sv` 与 `build/local-logic/tests/local_logic_test.cpp`（被 `build/` 规则忽略），开启 `-Wall -Wno-UNUSEDSIGNAL -Wno-PINCONNECTEMPTY --assert`（仅屏蔽纯组合/无复位模块未用的 `clock/reset` 端口提示及 `Adder32` 内未连接的组间 `io_p` 提示）构建并运行通过，共完成 **117 项检查**：
  - 覆盖 `LocalMask` 选通与清零、`LocalWord` 写使能与保持、`LocalArchWord` 复位与索引过滤、`LocalCounter` 递增/31→0 环绕/`clear` 优先、`LocalAddress` 锁存与 32 位溢出回绕、`LocalResultWord` 三通道组合 `completed` 与上升沿锁存边界，以及 `LocalLoadValue` 全部 5 种 Load 指令在 4 个字节偏移下的对齐扩展。

复现命令：

```sh
verilator --cc --exe --build --assert \
  -Wall -Wno-UNUSEDSIGNAL -Wno-PINCONNECTEMPTY \
  --top-module local_logic_top \
  -y /home/tangz/ParaRISC/build/local-logic/rtl \
  --Mdir /home/tangz/ParaRISC/build/local-logic/obj \
  -o /home/tangz/ParaRISC/build/local-logic/test \
  /home/tangz/ParaRISC/build/local-logic/tests/local_logic_top.sv \
  /home/tangz/ParaRISC/build/local-logic/tests/local_logic_test.cpp
/home/tangz/ParaRISC/build/local-logic/test
```

尚未完成项：未做形式等价证明与综合面积/频率评估，尚未接入 `Core`。
