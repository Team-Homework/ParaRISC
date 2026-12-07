# MulDiv 乘除法器

`src/pararisc/MulDiv.scala` 实现独立、多周期的 RV32M 乘除法模块，支持全部 8 条 M 扩展指令（`MUL/MULH/MULHSU/MULHU` 与 `DIV/DIVU/REM/REMU`）。
模块接收实际操作数、功能码和指令的 ROB 编号，完成计算后返回结果与对应 ROB 编号，供后续 Core 写回。一次只处理一条指令，尚未接入 Core。

结构以 single-issue-chisel v110 冻结源码的 `MulDiv` 主路径为基线（每拍 1 位除法，不启用默认关闭的 `divResultCache`）。
与原参考代码的差异：
- 接口改为显式 `Input/Output` 嵌套 `Bundle`，握手直接写 `valid && ready`，不使用 `Flipped/Decoupled/Valid` 或 `.fire`。
- 编号字段统一命名为 `rob_id` 和 `active_rob_id`。
- 除法余数寄存器 `rem` 改为 32 位（32 位除以 32 位时每次减法后的余数均不超过 32 位，消除未使用的第 33 位寄存器及综合/仿真告警）。
- 原先独立学习的 `src/pararisc/Multiplier.scala` 保持未改动。

## 接口

构造参数 `robEntries` 表示 ROB 容量，默认 32，要求大于 1。
编号位宽 `R = log2Ceil(robEntries)`，默认 5 位；后续由 Core 传入实际容量。

下表方向均相对 `MulDiv`；除表中端口外，`Module` 自带 `clock/reset`。

| 端口 | 方向、位宽 | 含义及连接关系 |
| --- | --- | --- |
| `req.valid` | 输入，1 位 | Core 提供的请求有效信号 |
| `req.ready` | 输出，1 位 | 空闲（`state === idle`）时为 1，可接收乘除法请求 |
| `req.bits.rob_id` | 输入，R 位 | Core 提供的 ROB 编号，不是目标寄存器号 `rd` |
| `req.bits.a` | 输入，32 位 | Core 读取或转发的第一个操作数（被乘数/被除数） |
| `req.bits.b` | 输入，32 位 | Core 读取或转发的第二个操作数（乘数/除数） |
| `req.bits.fn` | 输入，3 位 | Decoder 生成的功能编码（即 `funct3`） |
| `rsp.valid` | 输出，1 位 | 本周期结果有效，交给 Core 写回路径 |
| `rsp.bits.rob_id` | 输出，R 位 | 原样返回已接收请求的 ROB 编号 |
| `rsp.bits.data` | 输出，32 位 | 计算结果（商、余数或高/低 32 位乘积） |
| `kill` | 输入，1 位 | Core 分支恢复取消信号，当前上升沿使状态返回 `idle` |
| `active_rob_id` | 输出，R 位 | 当前运算编号，忙碌时有效，供 Core 判断是否落入取消范围 |

- `req` 仅在上升沿 `req.valid && req.ready` 时接收；发送方在握手前保持请求稳定。忙碌期间不接收新请求。
- `rsp` 没有 `rsp.ready`，结果只有效 1 个周期，Core 必须在有效拍采样。
- `x0` 屏蔽、写回仲裁、恢复边界过滤和按序提交由 Core 负责。

### `fn` 编码表

| `fn` | 指令 | 语义 |
| --- | --- | --- |
| `000` | `MUL` | 乘积低 32 位 |
| `001` | `MULH` | 有符号 `a ×` 有符号 `b`，取高 32 位 |
| `010` | `MULHSU` | 有符号 `a ×` 无符号 `b`，取高 32 位 |
| `011` | `MULHU` | 无符号 `a ×` 无符号 `b`，取高 32 位 |
| `100` | `DIV` | 有符号除法，向零取整，取商 |
| `101` | `DIVU` | 无符号除法，取商 |
| `110` | `REM` | 有符号除法，取余数（非零余数与 `a` 同号） |
| `111` | `REMU` | 无符号除法，取余数 |

`fn(2) = 0` 走乘法路径，`fn(2) = 1` 走除法路径；除法路径中 `!fn(0)` 表示有符号，`fn(1)` 表示输出余数。

## 实现思路

### 1. 乘法路径

与 `Multiplier` 一致：
- 接收沿按无符号计算 4 个 16×16 部分积（`low/high/cross0/cross1`），并按 `a(31)`、`b(31)` 与 `fn` 计算 32 位高半修正项 `correction`。
- `mulSum` 周期合并 64 位无符号乘积：`product := Cat(high, low) + ((Cat(0.U(1.W), cross0) +& cross1) << 16)`。
- `mulFinish` 周期根据 `fn` 输出 `product(31, 0)` 或 `product(63, 32) - correction`。

### 2. 除法路径（基-2 恢复余数 / 移位减法）

核心循环只做无符号竖式除法，前后分别处理绝对值与符号恢复：

1. **接收沿预处理（`idle -> divide`）**：
   - `signed = !fn(0)`，`an = signed && a(31)`，`bn = signed && b(31)`。
   - `quotient` 存入 `|a|`（`an` 时取补码 `(~a) + 1.U`），`divisor` 存入 `|b|`。
   - `rem`、`count` 清零；记录 `qnegative := (an ^ bn) && b.orR`、`rnegative := an`。
2. **迭代 32 拍（`divide`）**：
   - 组合逻辑将 32 位 `rem` 与 `quotient(31)` 拼成 33 位 `shifted`，与零扩展的 `divisor` 比较得到商位 `ge`。
   - 上升沿：`ge` 为真时 `rem` 存 `(shifted - divisor)(31, 0)`，否则存 `shifted(31, 0)`；`quotient` 左移并在最低位填入 `ge`；`count` 加 1。
   - 当本周期 `count === 31.U`（正在完成第 32 位），上升沿切到 `divFinish`。
3. **符号恢复与输出（`divFinish -> idle`）**：
   - 组合逻辑按 `qnegative`、`rnegative` 决定是否做补码取反 `(~x) + 1.U`，再按 `fn(1)` 选余数或商输出。

两个 RISC-V 边界无需额外状态：
- **除零（`b = 0`）**：每拍 `shifted >= 0` 恒成立，32 拍后 `quotient` 自动全为 1（`0xffffffff`），`|a|` 原样移进 `rem`；`qnegative` 中的 `&& b.orR` 保证负数除零的商不会被取反，而 `rnegative = an` 会把 `|a|` 还原回原值 `a`。
- **最小负数除以 `-1`（`0x80000000 / 0xffffffff`）**：对 `0x80000000` 求补码仍为 `0x80000000`（无符号看即 `2³¹`），除数绝对值为 `1`，无符号 `2³¹ ÷ 1` 得商 `0x80000000`、余数 `0`；且 `qnegative = 0`，直接输出商 `0x80000000` 与余数 `0`。

### 3. 状态机、周期边界与控制

模块共 5 个状态：`idle`、`mulSum`、`mulFinish`、`divide`、`divFinish`。

- **乘法时间线**：
  - E0（`valid && ready` 且 `fn(2) = 0`）：保存部分积和 `correction`，进入 `mulSum`。
  - E1：保存 `product`，进入 `mulFinish`（E1 后 `rsp.valid = 1`）。
  - E2：Core 采样结果，回到 `idle`；E3 最早接收下一条请求（接收沿到采样沿 2 周期，最短请求间隔 3 周期）。
- **除法时间线**：
  - E0（`valid && ready` 且 `fn(2) = 1`）：保存绝对值与符号标志，进入 `divide`。
  - E0～E32：`divide` 跑 32 拍（`count` 从 `0` 到 `31`），E32 进入 `divFinish`（E32 后 `rsp.valid = 1`）。
  - E33：Core 采样结果，回到 `idle`；E34 最早接收下一条请求（接收沿到采样沿 33 周期，最短请求间隔 34 周期）。
- **复位与取消**：
  - 复位在时钟沿将 `state` 置回 `idle`，数据寄存器不复位。
  - `kill` 优先级高于普通状态转移，在时钟沿直接把 `state` 置回 `idle`，不会延迟产生原运算响应。
  - `kill` 不组合屏蔽 `rsp.valid`：若 `kill` 与 `mulFinish`/`divFinish` 重合，该周期 `rsp.valid` 仍为 1，Core 需按恢复边界丢弃。

## 简单例子

### 例子 1：有符号除法 `−13 ÷ 3`（`a = 0xfffffff3`、`b = 3`、`rob_id = 5`）

1. E0 接收：`signed = 1`、`an = 1`、`bn = 0`；保存 `quotient = 13`、`divisor = 3`、`rem = 0`、`count = 0`、`qnegative = 1`、`rnegative = 1`，进入 `divide`。
2. E0～E32 跑完 32 拍无符号移位减法：得到 `quotient = 4`、`rem = 1`，进入 `divFinish`。
3. E32～E33 输出：
   - 若为 `DIV`（`fn = 100`）：`qnegative = 1`，输出 `(~4) + 1 = 0xfffffffc`（`-4`）。
   - 若为 `REM`（`fn = 110`）：`rnegative = 1`，输出 `(~1) + 1 = 0xffffffff`（`-1`）。
4. E33 时 Core 采样结果与 `rob_id = 5`，模块回到 `idle`。

### 例子 2：有符号负数除零 `−3 ÷ 0`（`a = 0xfffffffd`、`b = 0`）

1. E0 接收：`quotient = 3`、`divisor = 0`、`qnegative = 0`（因 `b.orR = 0`）、`rnegative = 1`。
2. 32 拍中每拍 `ge = 1`：结束时 `quotient = 0xffffffff`、`rem = 3`。
3. `divFinish` 输出：`DIV` 输出 `0xffffffff`；`REM` 对 `3` 取补码输出 `0xfffffffd`（即原 `a`）。

## 当前完成情况

2026-12-07 已执行并通过：

```sh
mill --no-server chisel.compile
make muldiv
```

生成的 RTL 位于 `build/muldiv/rtl/MulDiv.sv` 和 `build/muldiv/rtl/filelist.f`。

Verilator 测试位于 `build/muldiv/tests/muldiv_test.cpp`（被 `build/` 规则忽略），直接读取当前生成的 `MulDiv.sv`，使用 C++ 原生 64 位乘法和带边界处理的 32 位除法作为参考模型，开启 `-Wall` **零警告**构建通过：
- 共完成 **3010 次独立运算**、**114780 项断言**全部通过。
- 覆盖全部 8 条指令（`MUL/MULH/MULHSU/MULHU/DIV/DIVU/REM/REMU`）、15×15 边界值全组合（含 `0`、正负数、`16` 位分界、`0x7fffffff`、`0x80000000`、`0x80000001`、`-1`、除零、`0x80000000 ÷ -1`）、1200 次固定种子随机运算（含随机除零）、全部 32 个 `rob_id`、忙碌期间干扰请求隔离、无效请求忽略、乘除法各阶段 `kill`、忙碌复位以及乘除交替的等待握手。

构建和运行日志保存在 `build/muldiv/verilator-build.log` 与 `build/muldiv/test.log`。复现命令：

```sh
cd /home/tangz/ParaRISC/build/muldiv/rtl
verilator --cc --exe --build --assert -Wall \
  --top-module MulDiv -f filelist.f \
  --Mdir /home/tangz/ParaRISC/build/muldiv/obj \
  -o /home/tangz/ParaRISC/build/muldiv/test -j 4 \
  /home/tangz/ParaRISC/build/muldiv/tests/muldiv_test.cpp
/home/tangz/ParaRISC/build/muldiv/test
```

尚未完成项：未做与参考 RTL 的形式等价证明，未单独做综合面积与频率评估，尚未接入 `Core` 与整机评测。
