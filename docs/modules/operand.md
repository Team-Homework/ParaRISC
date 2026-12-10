# 操作数读取与唤醒（Operand）

`src/pararisc/Operand.scala` 负责单发射乱序核操作数的**分派读取**与后续 **IQ 等待唤醒**。当前已实现公共广播通道类型 `Completion` 与分派端纯组合读取模块 `SourceOperand`；`OperandEntry` 将在下一步补充，整体尚未接入 `Core`。

结构以 `single-issue-chisel v110` 冻结源码 `Operand.scala` 为基线。与参考源码的差异：
- 参考源码中的 `tag` 统一命名为 `rob_id`，3 条写回广播通道使用自定义 `Completion`（显式字段 `valid`、`rob_id`、`data`，不使用 `Valid` 包装）。
- 当前 `SourceOperand` 暂未包含 `bankedReturnMatch`、`separateOperandReady` 与 `parallelDispatchAddress` 可选优化端口（`manifest.json` 中 `parallel-dispatch-address = 0`、`separate-operand-ready = 0`）。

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

## 实现思路

`SourceOperand` 全部由组合逻辑构成，不含寄存器：

1. **三通道比对**：对 `k = 0, 1, 2` 计算 `matches(k) = completions(k).valid && completions(k).rob_id === rob_id`。
2. **判断就绪**：满足 `!waiting`（不用寄存器、`x0` 或无未提交依赖）、`completed`（ROB 已有结果）或 `matches` 任意一位为 `1`（本拍刚好广播）即输出 `ready = 1`。
3. **选择数据**：
   - `used = 0` 直接输出 `0`；
   - `used = 1` 且 `waiting = 0` 输出 ARF 的 `architectural`；
   - `used = 1` 且 `waiting = 1` 时，若任意通道命中则优先截胡对应通道的 `data`（优先级 0 > 1 > 2），否则输出 ROB 的 `producer`。

## 简单例子

假设待分派指令使用 `rs1`、ARF 中旧值为 `100`、ROB `#7` 的结果槽值为 `200`：

| 场景 | 关键输入 | 输出 `(ready, data)` | 说明 |
| --- | --- | --- | --- |
| 不用寄存器 / 读 `x0` | `used = 0, waiting = 0` | `(1, 0)` | 直接就绪并输出 0 |
| 无未提交依赖 | `used = 1, waiting = 0` | `(1, 100)` | 直接取 ARF 的旧值 |
| 依赖已在 ROB 完成 | `used = 1, waiting = 1, completed = 1`，无旁路命中 | `(1, 200)` | 直接取 ROB 已有结果 |
| 依赖当拍刚好广播 | `used = 1, waiting = 1, completed = 0`，通道 0 命中 `(#7, 300)` | `(1, 300)` | 当拍旁路截胡，无需多等一拍 |
| 依赖仍在计算 | `used = 1, waiting = 1, completed = 0`，无旁路命中 | `(0, 200)` | 未就绪，送入 IQ 等待唤醒（`data` 无效） |

## 当前完成情况

2026-12-09 已执行并通过：

```sh
mill --no-server chisel.compile
make source-operand
```

- 生成 RTL 位于 `build/source-operand/rtl/SourceOperand.sv` 与 `build/source-operand/rtl/filelist.f`，已核对 `SourceOperand` 带有 `(* keep_hierarchy = 1 *)` 综合属性。
- Verilator 测试位于 `build/source-operand/tests/source_operand_test.cpp`（被 `build/` 规则忽略），开启 `-Wall -Wno-UNUSEDSIGNAL --assert`（仅屏蔽纯组合模块自带未用 `clock/reset` 端口的提示）构建并运行通过，共完成 **4016 项检查**：
  - 覆盖 `used = 0` 输出 0、无依赖读 ARF、ROB 已完成读 `producer`、三条写回通道分别旁路命中、无效通道（`valid = 0`）不误唤醒、多通道优先级与旁路覆盖 `producer`，以及 2000 组固定种子随机输入比对。

复现命令：

```sh
verilator --cc --exe --build --assert -Wall -Wno-UNUSEDSIGNAL \
  --top-module SourceOperand \
  --Mdir /home/tangz/ParaRISC/build/source-operand/obj \
  -o /home/tangz/ParaRISC/build/source-operand/test \
  /home/tangz/ParaRISC/build/source-operand/rtl/SourceOperand.sv \
  /home/tangz/ParaRISC/build/source-operand/tests/source_operand_test.cpp
/home/tangz/ParaRISC/build/source-operand/test
```

尚未完成项：`OperandEntry` 尚未实现，未做形式等价证明与综合评估，尚未接入 `Core`。
