# Multiplier 乘法器

`src/pararisc/Multiplier.scala` 实现独立、多周期乘法模块，支持
`MUL/MULH/MULHSU/MULHU`。它接收实际操作数，返回结果和指令的 ROB 编号，
供后续 Core 写回。一次只处理一条指令，尚未接入 Core，也未实现除法。

结构以 single-issue-chisel v110 冻结源码的 MulDiv 乘法路径为基线，
本步独立命名为 `Multiplier`，不引入除法状态和数据通路。
原编号字段统一改为 `rob_id` 和 `active_rob_id`。

## 接口

参数 `robEntries` 表示 ROB 容量，默认 32，要求大于 1。
编号位宽 `R = log2Ceil(robEntries)`，默认 5 位；非二次幂容量的越界编号由 Core 避免。
当前没有公共 Config，后续由 Core 将实际 ROB 容量传入。

下表方向均相对 Multiplier；除表中端口外，Module 自带 `clock/reset`。

| 端口 | 方向、位宽 | 含义及连接关系 |
| --- | --- | --- |
| `req.valid` | 输入，1 位 | Core 提供有效请求 |
| `req.ready` | 输出，1 位 | 空闲且 `fn(2)=0` 时可以接收 |
| `req.bits.rob_id` | 输入，R 位 | Core 提供的 ROB 编号，不是 rd |
| `req.bits.a` | 输入，32 位 | Core 读取或转发的第一个操作数 |
| `req.bits.b` | 输入，32 位 | Core 读取或转发的第二个操作数 |
| `req.bits.fn` | 输入，3 位 | Decoder 的乘法功能编码，由 Core 随请求送入 |
| `rsp.valid` | 输出，1 位 | 本周期结果有效，交给 Core 写回路径 |
| `rsp.bits.rob_id` | 输出，R 位 | 原样返回已接收请求的 ROB 编号 |
| `rsp.bits.data` | 输出，32 位 | 所选乘法结果 |
| `kill` | 输入，1 位 | Core 请求取消，当前时钟沿使状态返回空闲 |
| `active_rob_id` | 输出，R 位 | 当前运算编号，忙碌时才有意义，供 Core 判断恢复范围 |

`req` 用普通 Bundle 和显式 Input/Output 定义，采用 valid/ready 握手，
仅在上升沿 `valid && ready` 时接收，不使用 Flipped、Decoupled 或 `.fire`。
发送方在接收前保持有效请求和数据不变。忙碌时不接收其他请求。
`rsp` 同样显式声明输出，只有 valid 和 bits，没有 `rsp.ready`，
Core 必须在结果有效周期及时采样。
Core 负责 x0、写回仲裁、恢复筛选和按序提交。

| fn | 指令 | 输出 |
| --- | --- | --- |
| `000` | MUL | 乘积低 32 位 |
| `001` | MULH | 有符号 a × 有符号 b 的高 32 位 |
| `010` | MULHSU | 有符号 a × 无符号 b 的高 32 位 |
| `011` | MULHU | 无符号乘积高 32 位 |

与完整参考 MulDiv 的接口行为有一个范围差异：本模块对 `100～111` 的除法编码
保持 `req.ready=0`，不接收、不产生响应。后续添加除法时再统一分派。
合法乘法请求的状态边界和计算方式保持参考行为。

## 实现思路

四个组合乘法器并行计算，接收沿保存四个 32 位部分积：

```text
low    = a低16位 × b低16位
high   = a高16位 × b高16位
cross0 = a高16位 × b低16位
cross1 = a低16位 × b高16位
```

下一阶段合并并保存 64 位无符号乘积：

```text
product = (high << 32) + low + ((cross0 + cross1) << 16)
```

交叉项先扩宽再相加，保留进位，然后左移；不能先用 32 位截断交叉项之和。
源码中的 `Cat(high, low)` 直接拼出高、低部分积所在的位置。

符号修正项也在接收沿保存，计算只保留 32 位：

```text
correction = 0
如果 a(31)=1 且为 MULH 或 MULHSU：加上 b
如果 b(31)=1 且为 MULH：再加上 a
```

负的 32 位补码按无符号理解，会比其有符号值多出 `2^32`。
因此 a 为负时，乘积多出 `b × 2^32`，需要从高半减去 b；b 为负同理。
两者为负时展开式中额外的 `2^64` 超出结果位宽，会被丢弃。

`product` 始终保存无符号乘积。输出阶段，MUL 直接取低半；
其余三条输出 `product(63,32) - correction`，减法保留 32 位。

状态为 `idle → mulSum → mulFinish → idle`：

| 时间 | 动作 |
| --- | --- |
| 接收沿 E0 | 保存部分积、correction、fn、rob_id，进入 mulSum |
| E0～E1 | 组合电路合并部分积 |
| E1 | 保存 product，进入 mulFinish |
| E1～E2 | rsp.valid=1，输出结果及编号；req.ready=0 |
| E2 | Core 采样结果，模块回到 idle |
| E3 | 最早接收下一条请求 |

从接收沿 E0 到结果采样沿 E2 为两个周期，E1 后结果已有效。
最短请求接收间隔是三个周期；这不是可每周期接收的流水乘法器。

复位在时钟沿将状态设为 idle。数据寄存器不复位，无效周期的结果和
空闲时的 active_rob_id 没有含义。kill 优先于普通状态更新，使状态返回 idle；
取消后不会延迟产生原运算的响应。

kill 不直接屏蔽组合的 rsp.valid：若 kill 与 mulFinish 重合，
该周期 rsp.valid 仍为 1，Core 必须按恢复边界屏蔽被取消的指令结果。
若接收沿同时出现 kill，状态保持 idle，该请求不会产生后续响应，
Core 必须把同沿握手视为已取消。

## 简单例子

请求 `a=0xffffffff`、`b=2`、`fn=010`、`rob_id=7`，表示 MULHSU 的 `−1 × 2`：

1. E0 保存四个无符号部分积，同时保存 `correction=2`、编号 7。
2. E1 保存无符号乘积 `0x00000001_fffffffe`。
3. 输出高半减修正项：`1−2` 保留 32 位，得到 `0xffffffff`。
4. E2 时 Core 采样 `rsp.bits.data=0xffffffff`、`rsp.bits.rob_id=7`。

## 当前完成情况

2026-11-17 已执行并通过：

```sh
mill --no-server chisel.compile
make multiplier
```

RTL 位于 `build/multiplier/rtl/`，其中 `filelist.f` 的路径相对于该目录。
已检查生成 RTL 含四个 16×16 乘法表达式、部分积寄存器、product 寄存器
和输出高半修正逻辑。

Verilator 测试直接读取上述当前生成 RTL，使用原生 64 位乘法计算期望值，
不重复硬件的部分积算法。测试完成 2489 次独立乘积检查及握手、取消、复位检查，
共 17449 项断言通过；另验证了持续等待的下一请求及其结果。
覆盖四种 fn、零、最大无符号数、最小/最大有符号数、16 位分界、
交叉项进位、符号组合、固定种子的 2000 个随机输入、全部 32 个 ROB 编号、
忙碌请求隔离、无效请求、除法编码拒绝、各阶段 kill、忙碌复位及后续重新接收。

测试源码位于 `build/multiplier/tests/multiplier_test.cpp`，已由 build/ 忽略规则覆盖。
编译、生成、仿真构建和结果日志分别为 `build/multiplier/` 下的
`compile.log`、`generate.log`、`verilator-build.log`、`test.log`。
复现仿真构建与运行：

```sh
cd /home/tangz/ParaRISC/build/multiplier/rtl
verilator --cc --exe --build --assert -Wall -Wno-fatal \
  --top-module Multiplier -f filelist.f \
  --Mdir /home/tangz/ParaRISC/build/multiplier/obj \
  -o /home/tangz/ParaRISC/build/multiplier/test -j 4 \
  /home/tangz/ParaRISC/build/multiplier/tests/multiplier_test.cpp
/home/tangz/ParaRISC/build/multiplier/test
```

尚未验证与参考 RTL 的形式等价，未进行综合、面积或频率测量。
除法、Core 接入及整机正确性、IPC 验收均不在本步范围内。

同日将接口改为显式 Input/Output，并将 `.fire` 改为 `valid && ready`。
重新运行 `make multiplier`、Verilator 构建和原有测试，17449 项断言全部通过。
与修改前 RTL 对照，唯一差异是握手与运算的操作数顺序从
`ready & valid` 变成 `valid & ready`，端口、计算和寄存器逻辑一致。
日志为 `explicit-io-generate.log`、`explicit-io-verilator.log`、
`explicit-io-test.log`，保存在 `build/multiplier/`。
