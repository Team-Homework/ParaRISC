# 发射选择器（IssueChoice）

`src/pararisc/IssueChoice.scala` 实现发射队列（IQ）的纯组合最老就绪选择器 `IssueChoice`，在多个候选槽位中挑出最老且具备发射条件的指令数据；若所有槽位均不可发射，则输出兜底值 `fallback`（例如直发路径的新分派指令数据）。模块继承 `LocalLogic`（保留 `keep_hierarchy = 1` 综合边界），尚未接入 `Core`。

结构以 `single-issue-chisel v110` 冻结源码 `IssueChoice.scala` 为基线。与参考源码的差异：
- 按当前目标配置默认将本地资格计算（`allowed & readyA & readyB`）固定纳入模块内部，去掉了 `localEligibility` 与外部冗余 `eligible` 端口，减少最晚到达的就绪信号对外的扇出。

## 接口

构造参数：
- `width`：单路候选数据位宽，默认 `16`（`Core` 可将 32 位操作数/PC 切成多个 16 位片分别选择以降低布线负载）。
- `entries`：发射队列槽位数，默认 `8`，要求大于 `1`。

下表方向均相对 `IssueChoice`；因继承 `Module`，生成的 RTL 另带未使用的 `clock/reset` 端口。

| 端口 | 方向、位宽 | 来源 / 去向与含义 |
| --- | --- | --- |
| `allowed` | 输入，E 位 | 来自 Core，各槽位是否满足结构许可（`qvalid`、Load 防Store乱序/空位、MulDiv 空闲） |
| `readyA` | 输入，E 位 | 来自各槽 `OperandEntry(rs1).ready`，第一源操作数是否就绪 |
| `readyB` | 输入，E 位 | 来自各槽 `OperandEntry(rs2).ready`，第二源操作数是否就绪 |
| `older` | 输入，E×E 位 | 来自 Core 的年龄矩阵，`older(i)(j) = 1` 表示槽位 `j` 比槽位 `i` 更老 |
| `words` | 输入，E×W 位 | 来自 Core / IQ，各槽位待选的数据切片（操作数、`pc`、`rob_id` 等） |
| `fallback` | 输入，W 位 | 来自 Core，所有槽位都不合格时的兜底输出 |
| `value` | 输出，W 位 | 去向 Core / 执行单元，最老合格槽位的数据（无合格槽位时为 `fallback`） |

## 实现思路

模块全部为纯组合逻辑，不含寄存器：

1. **本地合并发射资格**：`eligible = allowed & readyA & readyB`，每个槽位只有同时满足结构许可和双操作数就绪才算合格。
2. **选出最老合格槽位**：对每个槽位 `i` 计算 `picked(i) = eligible(i) && !(older(i) & eligible).orR`——即自己合格、且不存在任何比自己更老的合格槽位。由于指令严格全序，`picked` 中最多只有 1 位为 `1`（天然独热码）。
3. **选择输出或兜底**：使用 `Mux1H(picked, words)` 选出胜出槽位数据；当 `eligible.orR` 为 `0` 时，改输出 `fallback`。

## 简单例子

以 4 槽为例（`entries = 4`），假设从老到年轻的顺序为 **`2 -> 0 -> 3 -> 1`**，本拍 `eligible = 4'b1001`（0 号和 3 号合格）：

| 槽位 `i` | `eligible(i)` | 比 `i` 老的 `older(i)` | `older(i) & eligible` | `picked(i)` |
| --- | --- | --- | --- | --- |
| `0` | `1` | `0100`（仅 2 号） | `0000` | **`1`（胜出）** |
| `1` | `0` | `1101`（2、0、3 号） | `1001` | `0` |
| `2` | `0` | `0000`（全局最老） | `0000` | `0` |
| `3` | `1` | `0101`（2、0 号） | `0001`（0 号更老且合格） | `0` |

此时 `value` 输出 `words(0)`；若本拍 `eligible = 4'b0000`，则 `value` 输出 `fallback`。

## 当前完成情况

2026-12-11 已执行并通过：

```sh
mill --no-server chisel.compile
make issue-choice
```

- 生成 RTL 位于 `build/issue-choice/rtl/IssueChoice.sv` 与 `build/issue-choice/rtl/filelist.f`，已核对 `IssueChoice` 带有 `(* keep_hierarchy = 1 *)` 综合属性。
- Verilator 测试位于 `build/issue-choice/tests/issue_choice_test.cpp`（被 `build/` 规则忽略），开启 `-Wall -Wno-UNUSEDSIGNAL --assert`（仅屏蔽纯组合模块自带未用 `clock/reset` 端口的提示）构建并运行通过，共完成 **2012 项检查**：
  - 覆盖无合格槽位（全 0 与三掩码交集为空）返回 `fallback`、8 个槽位各自单独合格、非单调年龄顺序下多槽位竞争选最老、全部合格选全局最老，以及 2000 组随机年龄排列与输入向量的参考模型比对。

复现命令：

```sh
verilator --cc --exe --build --assert -Wall -Wno-UNUSEDSIGNAL \
  --top-module IssueChoice \
  --Mdir /home/tangz/ParaRISC/build/issue-choice/obj \
  -o /home/tangz/ParaRISC/build/issue-choice/test \
  /home/tangz/ParaRISC/build/issue-choice/rtl/IssueChoice.sv \
  /home/tangz/ParaRISC/build/issue-choice/tests/issue_choice_test.cpp
/home/tangz/ParaRISC/build/issue-choice/test
```

尚未完成项：未做形式等价证明与综合面积/频率评估，尚未接入 `Core`。
