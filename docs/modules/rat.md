# RAT 重命名表项（RATEntry）

`src/pararisc/RAT.scala` 实现单发射乱序核的寄存器重命名表项 `RATEntry`，负责维护**单个架构寄存器**（`x1～x31`，由上层各实例化 1 份；`x0` 恒为 0，不需要表项）当前的依赖关系，以及最多 4 个分支检查点的快照与早期恢复。模块继承 `LocalLogic`（保留 `keep_hierarchy = 1` 综合边界），尚未接入 `Core`。

结构以 `single-issue-chisel v110` 冻结源码 `Rename.scala` 中的 `RenameEntry` 为基线。与参考源码的差异：
- 模块命名为 `RATEntry`；端口按来源分组组织为 `dispatch`、`retire`、`checkpoint` 嵌套 `Bundle`，输出 `mapped` 和 `rob_id` 放顶层。
- 参考源码中的 `tag` 字段统一命名为 `rob_id`。
- 固定启用检查点早期恢复，不保留提交时全清分支。

## 接口

构造参数：
- `index`：对应架构寄存器编号，默认 `1`，要求 `1 <= index < 32`。
- `robEntries`：ROB 容量，默认 `32`，要求大于 `1`；编号位宽 `R = log2Ceil(robEntries)`（默认 5 位）。
- `checkpoints`：分支检查点槽数，默认 `4`，要求大于 `1`；槽编号位宽 `C = log2Ceil(checkpoints)`（默认 2 位）。

下表方向均相对 `RATEntry`；除表中端口外，`Module` 自带 `clock/reset`。

| 端口 | 方向、位宽 | 来源 / 去向与含义 |
| --- | --- | --- |
| `dispatch.valid` | 输入，1 位 | 来自 Core，表示本拍是否有效分派指令 |
| `dispatch.writes` | 输入，1 位 | 来自 Decoder，表示当前指令是否写回寄存器 |
| `dispatch.rd` | 输入，5 位 | 来自 Decoder，目标寄存器编号 |
| `dispatch.rob_id` | 输入，R 位 | 来自 ROB（`tail`），分配给新指令的 ROB 编号 |
| `retire.valid` | 输入，1 位 | 来自 Core，表示本拍 ROB 队头是否有效提交 |
| `retire.writes` | 输入，1 位 | 来自 ROB（`head`），提交指令是否写寄存器 |
| `retire.rd` | 输入，5 位 | 来自 ROB（`head`），提交指令的目标寄存器编号 |
| `retire.rob_id` | 输入，R 位 | 来自 ROB（`head`），提交指令的 ROB 编号 |
| `checkpoint.heads` | 输入，4×R 位 | 来自 Core，4 份提交编号副本（即 `retire.rob_id`），用于分散扇出 |
| `checkpoint.valid` | 输入，4 位 | 来自 Core，各槽位占用状态（`0` 空闲可预写，`1` 已冻结） |
| `checkpoint.free` | 输入，C 位 | 来自 Core，当前指定的空闲预写槽编号 |
| `checkpoint.restore` | 输入，4 位 | 来自 Core，独热码，`squash` 时选中恢复的槽位 |
| `checkpoint.squash` | 输入，1 位 | 来自 Core，分支预测错误触发的恢复信号（即分支 `flush`） |
| `mapped` | 输出，1 位 | 去向 Core / 操作数读取，`0` 表示读 ARF，`1` 表示等 ROB |
| `rob_id` | 输出，R 位 | 去向 Core / 操作数读取，最新写入该寄存器的指令编号 |

## 实现思路

### 1. 内部寄存器与组合判断

- **主表寄存器**：`mapped`（1 位，复位为 `false.B`）与 `rob_id`（R 位）。
- **4 份快照寄存器**：`saved_mapped(0..3)` 与 `saved_rob_id(0..3)`。
- **2 个组合判断**：
  - `newWriter = dispatch.writes && dispatch.rd === index.U`：本拍译码口指令打算写本寄存器（预写快照时直接用它，以涵盖分派分支/`JALR` 自身写 `rd` 且不引入暂停扇出）。
  - `committing = retire.valid && retire.writes && retire.rd === index.U`：本拍队头正在把结果提交写回本寄存器。

### 2. 主表更新（优先级：`retire` < `dispatch` < `squash`）

1. **提交（`retire`）**：当 `committing && mapped && rob_id === retire.rob_id` 时清 `mapped := false.B`。若主表早已指向更年轻的指令，则保留不动。
2. **分派（`dispatch`）**：当 `dispatch.valid && newWriter` 时置 `mapped := true.B` 并更新 `rob_id := dispatch.rob_id`。同拍提交与分派命中同一寄存器时，分派胜出。
3. **分支恢复（`squash`）**：`checkpoint.squash` 为 1 时优先级最高，用 `Mux1H` 按独热码 `checkpoint.restore` 取回对应槽的 `saved_rob_id` 与 `saved_mapped`；若恢复同拍恰好提交该指令（`committing && restored === retire.rob_id`），则直接清 `mapped` 为 `false.B`。

### 3. 检查点快照更新

- **提交清理**：所有槽 `c` 只要满足 `committing && saved_rob_id(c) === checkpoint.heads(c)`，就将 `saved_mapped(c)` 清 `false.B`，避免冻结快照指向已提交出队的旧指令。
- **空闲槽预写与冻结**：当 `!checkpoint.valid(c) && checkpoint.free === c.U` 时，预写本拍结束后的最新归属：
  `next_id = Mux(newWriter, dispatch.rob_id, rob_id)`，
  `saved_rob_id(c) := next_id`，
  `saved_mapped(c) := (newWriter || mapped) && !(committing && next_id === checkpoint.heads(c))`。
  当分支指令分派时，Core 在该拍看到的 `checkpoint.valid(c)` 仍为 `0`（允许本拍写入），并在同一个时钟上升沿将 `checkpoint.valid(c)` 置 `1`，下一拍起该槽自动冻结。

## 简单例子

以 `x1`（`RATEntry(index = 1)`）为例，初始主表 `mapped = 0`，0 号槽空闲（`checkpoint.valid = 0000`、`free = 0`）：

1. **第 1 拍**：分派 `#3: DIV x1, x2, x3`（`newWriter = 1`）。上升沿后主表变为 `(1, #3)`，0 号槽预写为 `(1, #3)`。
2. **第 2 拍**：分派 `#4: BEQ x4, x5, target`（不写 `x1`，Core 在本拍上升沿置 `checkpoint.valid(0) = 1`）。上升沿后主表仍为 `(1, #3)`，0 号槽锁死在 `(1, #3)`。
3. **第 3 拍**：错路分派 `#5: ADD x1, x6, x7`（`newWriter = 1`）。上升沿后主表被改写为 `(1, #5)`，已锁住的 0 号槽保持 `(1, #3)` 不受影响。
4. **第 4 拍**：`#4` 发现预测错误，Core 拉高 `checkpoint.squash = 1`、`checkpoint.restore = 0001`：
   - 若 `#3` 尚未提交，上升沿后主表 1 拍恢复为 `(1, #3)`；
   - 若 `#3` 恰好在本拍提交（`committing = 1` 且 `retire.rob_id = 3`），边界保护生效，上升沿后主表直接恢复为 `(0, #3)`，后续指令直接从 ARF 读取 `#3` 的结果。

## 当前完成情况

2026-12-09 已执行并通过：

```sh
mill --no-server chisel.compile
make rat
```

- 生成 RTL 位于 `build/rat/rtl/RATEntry.sv` 与 `build/rat/rtl/filelist.f`，已核对 `RATEntry` 模块带有 `(* keep_hierarchy = 1 *)` 综合属性。
- Verilator 测试位于 `build/rat/tests/rat_test.cpp`（被 `build/` 规则忽略），开启 `-Wall --assert` **零警告**构建并运行通过，共完成 **1617 项检查**：
  - 覆盖复位清零、无关 `rd` / 非写回 / 无效分派过滤、覆盖写与陈旧 `retire` 忽略、匹配 `retire` 清零；
  - 覆盖同拍 `retire` 与 `dispatch` 优先级（分派胜出）；
  - 覆盖 4 槽预写、冻结、`JAL/JALR` 自身写 `rd`、多分支切换、`squash + restore` 恢复及覆盖同拍 `dispatch`；
  - 覆盖冻结期间老指令提交清理快照、同拍 `squash + retire` 边界、空闲槽预写同拍命中 `retire` 边界；
  - 覆盖 1000 拍固定种子随机输入与 C++ 参考模型逐拍比对。

复现命令：

```sh
verilator --cc --exe --build --assert -Wall \
  --top-module RATEntry \
  --Mdir /home/tangz/ParaRISC/build/rat/obj \
  -o /home/tangz/ParaRISC/build/rat/test \
  /home/tangz/ParaRISC/build/rat/rtl/RATEntry.sv \
  /home/tangz/ParaRISC/build/rat/tests/rat_test.cpp
/home/tangz/ParaRISC/build/rat/test
```

尚未完成项：未做与参考 RTL 的形式等价证明，未单独做综合面积与频率评估，尚未在 `Core` 中实例化 31 份 `RATEntry` 并集成评测。
