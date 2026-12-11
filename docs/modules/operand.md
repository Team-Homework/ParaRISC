# 操作数读取与唤醒（Operand）

`src/pararisc/Operand.scala` 负责单发射乱序核操作数的**分派读取**与 **IQ 等待唤醒**，包含公共广播通道类型 `Completion`、分派端纯组合读取模块 `SourceOperand` 与发射队列操作数单元 `OperandEntry`，目前均尚未接入 `Core`。

结构以 `single-issue-chisel v110` 冻结源码 `Operand.scala` 为基线。与参考源码的差异：
- 参考源码中的 `tag` 统一命名为 `rob_id`（`OperandEntry` 的装填端口统一为 `initial_data`、`initial_rob_id`、`initial_ready`），3 条写回广播通道使用自定义 `Completion`（显式字段 `valid`、`rob_id`、`data`，不使用 `Valid` 包装）。
- 暂未包含 `bankedReturnMatch`、`separateOperandReady` 与 `parallelDispatchAddress` 可选优化端口（`manifest.json` 中 `parallel-dispatch-address = 0`、`separate-operand-ready = 0`）。

## 接口

### `Completion`

表示一条写回广播通道（3 条分别对应 ALU、Load、MulDiv），构造参数 `robEntries` 默认 `32`（`R = log2Ceil(robEntries)` 默认 `5` 位）：

| 字段 | 位宽 | 含义 |
| --- | --- | --- |
| `valid` | 1 位 | 本拍该写回通道是否广播有效结果 |
| `rob_id` | R 位 | 本拍完成指令的 ROB 编号 |
| `data` | 32 位 | 本拍广播的 32 位运算/访存结果 |

### `SourceOperand`

构造参数 `robEntries` 默认 `32`，要求大于 `1`；继承 `LocalLogic`（保留 `keep_hierarchy = 1` 综合边界）。下表方向均相对 `SourceOperand`；因继承 `Module`，生成的 RTL 另带未使用的 `clock/reset` 端口。

| 端口 | 方向、位宽 | 来源 / 去向与含义 |
| --- | --- | --- |
| `used` | 输入，1 位 | 来自 Core/Decoder，本条指令是否用到该源操作数（且 `rs != 0`） |
| `waiting` | 输入，1 位 | 来自 Core/RAT，是否存在未提交依赖（`used && mapped`） |
| `completed` | 输入，1 位 | 来自 ROB，当前 `rob_id` 对应指令是否已计算完成 |
| `rob_id` | 输入，R 位 | 来自 RAT，当前依赖指令的 ROB 编号 |
| `architectural` | 输入，32 位 | 来自 ARF（架构寄存器堆），该寄存器的已提交旧值 |
| `producer` | 输入，32 位 | 来自 ROB 第 `rob_id` 项，已算完写回 ROB 的结果 |
| `completions` | 输入，3×`Completion` | 来自三条写回广播通道，用于分派当拍截胡旁路 |
| `ready` | 输出，1 位 | 去向 Core / IQ，本拍结束后操作数是否已就绪 |
| `data` | 输出，32 位 | 去向 Core / IQ，若就绪则给出 32 位操作数值 |

### `OperandEntry`

构造参数 `robEntries` 默认 `32`，要求大于 `1`；继承 `LocalLogic`（保留 `keep_hierarchy = 1` 综合边界）。在 `Core` 的 8 项 IQ 中为每个操作数各实例化 1 份（共 16 份）。下表方向均相对 `OperandEntry`；内部寄存器不复位，生成的 RTL 另带未使用的 `reset` 端口。

| 端口 | 方向、位宽 | 来源 / 去向与含义 |
| --- | --- | --- |
| `prepare` | 输入，1 位 | 来自 Core，表示本拍向本行 IQ 装填新指令 |
| `initial_data` | 输入，32 位 | 来自 `SourceOperand.data`，分派当拍取得的初始值 |
| `initial_rob_id` | 输入，R 位 | 来自 RAT，需要等待的目标指令 `rob_id` |
| `initial_ready` | 输入，1 位 | 来自 `SourceOperand.ready`，分派当拍是否已经就绪 |
| `completions` | 输入，3×`Completion` | 来自三条写回广播通道，用于每拍监听唤醒与当拍旁路 |
| `ready` | 输出，1 位 | 去向 Core / 发射调度，本拍是否就绪（含当拍唤醒） |
| `data` | 输出，32 位 | 去向 Core / 执行单元，操作数值（含当拍旁路） |

## 实现思路

### 1. `SourceOperand`（分派当拍读取，纯组合）

1. **三通道比对**：分别计算 `match0 / match1 / match2 = completions(k).valid && completions(k).rob_id === rob_id`。
2. **判断就绪**：满足 `!waiting`（不用寄存器、`x0` 或无未提交依赖）、`completed`（ROB 已有结果）或任意 `matchk` 为 `1`（本拍刚好广播）即输出 `ready = 1`。
3. **选择数据**：
   - `used = 0` 直接输出 `0`；
   - `used = 1` 且 `waiting = 0` 输出 ARF 的 `architectural`；
   - `used = 1` 且 `waiting = 1` 时，用 `when / .elsewhen` 按 0 > 1 > 2 优先级截胡命中通道的 `data`，未命中则输出 ROB 的 `producer`。

### 2. `OperandEntry`（IQ 蹲守唤醒，带寄存器）

内部含 3 个不复位的寄存器：`value`（32 位）、`rob_id`（R 位）、`ready`（1 位）。行有效性由外部 Core 的 `qvalid` 管理（复位或分支 `squash` 时清 `qvalid`，复用槽位时通过 `prepare` 覆盖重写），因此本模块不接 `reset/squash`。

1. **当前周期组合逻辑**：
   - 拿寄存器 `rob_id` 与 3 条通道比对得到 `match0 / match1 / match2` 与 `matched`，并用 `when / .elsewhen` 从 3 条通道或 `value` 中选出 `forwarded`。
   - 对外输出：`io.ready := ready || matched`、`io.data := Mux(ready, value, forwarded)`。未就绪时允许当拍直接旁路输出以消除气泡；一旦寄存器 `ready = 1`，输出端锁定 `value`，避免 `rob_id` 复用时误覆盖。
2. **时钟上升沿更新（优先级：监听唤醒 < `prepare`）**：
   - 低优先级（`!ready && matched`）：锁存 `value := forwarded`、`ready := true.B`。
   - 高优先级（`io.prepare`）：无条件覆盖写入 `initial_data`、`initial_rob_id`、`initial_ready`，防止旧指令残留的 `rob_id` 撞上本拍广播而污染新指令。

## 简单例子

### 例子 1：`SourceOperand` 分派当拍选择

假设待分派指令使用 `rs1`、ARF 中旧值为 `100`、ROB `#7` 的结果槽值为 `200`：

| 场景 | 关键输入 | 输出 `(ready, data)` | 说明 |
| --- | --- | --- | --- |
| 不用寄存器 / 读 `x0` | `used = 0, waiting = 0` | `(1, 0)` | 直接就绪并输出 0 |
| 无未提交依赖 | `used = 1, waiting = 0` | `(1, 100)` | 直接取 ARF 的旧值 |
| 依赖已在 ROB 完成 | `used = 1, waiting = 1, completed = 1`，无旁路命中 | `(1, 200)` | 直接取 ROB 已有结果 |
| 依赖当拍刚好广播 | `used = 1, waiting = 1, completed = 0`，通道 0 命中 `(#7, 300)` | `(1, 300)` | 当拍旁路截胡，无需多等一拍 |
| 依赖仍在计算 | `used = 1, waiting = 1, completed = 0`，无旁路命中 | `(0, 200)` | 未就绪，送入 IQ 等待唤醒（`data` 无效） |

### 例子 2：`OperandEntry` 3 拍唤醒与防复用覆盖

| 周期 | 发生的事 | 上升沿前输出 `(io.ready, io.data)` | 上升沿后寄存器 `(ready, rob_id, value)` |
| --- | --- | --- | --- |
| 第 1 拍 | 新指令装填等待 `#7`：`prepare = 1, initial_ready = 0, initial_rob_id = 7` | — | `(0, #7, -)` |
| 第 2 拍 | 通道 0 广播 `(#7, 300)`（假设本拍未抢到发射口） | `(1, 300)`（当拍即可唤醒发射） | `(1, #7, 300)`（捕获存好） |
| 第 3 拍 | ROB 环绕复用 `#7`，通道 0 广播 `(#7, 999)` | `(1, 300)`（`ready = 1` 锁死输出 `value`） | `(1, #7, 300)`（`!ready` 为假，不被覆盖） |

## 当前完成情况

### `SourceOperand`（2026-12-09 验证通过）

- 运行 `mill --no-server chisel.compile` 与 `make source-operand`，生成 `build/source-operand/rtl/SourceOperand.sv`（含 `(* keep_hierarchy = 1 *)`）。
- Verilator 测试 `build/source-operand/tests/source_operand_test.cpp`（被 `build/` 规则忽略）使用 `-Wall -Wno-UNUSEDSIGNAL --assert`（仅屏蔽纯组合模块未用的 `clock/reset` 端口提示）通过 **4016 项检查**，覆盖各类读写场景、三通道旁路、多通道优先级与 2000 组随机输入。

### `OperandEntry`（2026-12-11 验证通过）

- 运行 `mill --no-server chisel.compile` 与 `make operand-entry`，生成 `build/operand-entry/rtl/OperandEntry.sv`（含 `(* keep_hierarchy = 1 *)`）。
- Verilator 测试 `build/operand-entry/tests/operand_entry_test.cpp`（被 `build/` 规则忽略）使用 `-Wall -Wno-UNUSEDSIGNAL --assert`（仅屏蔽故意未接复位的 `reset` 端口提示）构建并运行通过，共完成 **1910 项检查**：
  - 覆盖 `initial_ready = 1` 防覆盖、`initial_ready = 0` 忽略无效/错号广播、3 条通道各自当拍旁路唤醒与上升沿锁存持久性、`rob_id` 复用免疫、多通道优先级（0 > 1 > 2）、同拍旧残留唤醒与新指令 `prepare` 冲突（`prepare` 胜出），以及 1000 拍随机测试与 C++ 参考模型逐拍比对。

复现命令：

```sh
mill --no-server chisel.compile
make source-operand
make operand-entry

verilator --cc --exe --build --assert -Wall -Wno-UNUSEDSIGNAL \
  --top-module SourceOperand \
  --Mdir /home/tangz/ParaRISC/build/source-operand/obj \
  -o /home/tangz/ParaRISC/build/source-operand/test \
  /home/tangz/ParaRISC/build/source-operand/rtl/SourceOperand.sv \
  /home/tangz/ParaRISC/build/source-operand/tests/source_operand_test.cpp
/home/tangz/ParaRISC/build/source-operand/test

verilator --cc --exe --build --assert -Wall -Wno-UNUSEDSIGNAL \
  --top-module OperandEntry \
  --Mdir /home/tangz/ParaRISC/build/operand-entry/obj \
  -o /home/tangz/ParaRISC/build/operand-entry/test \
  /home/tangz/ParaRISC/build/operand-entry/rtl/OperandEntry.sv \
  /home/tangz/ParaRISC/build/operand-entry/tests/operand_entry_test.cpp
/home/tangz/ParaRISC/build/operand-entry/test
```

尚未完成项：未做形式等价证明与综合面积/频率评估，尚未接入 `Core`。
