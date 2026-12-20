# Posted Store 能减少多少退休等待？

**建议在三发射整机上保留默认的 Posted Store。** 普通 RAM 写在授权入队当拍退休后，六项 IPC 几何平均从 **0.44718 提高到 1.12123（2.51 倍）**。含 SRAM 面积增加 **109.437 μm²（+0.65%）**。两组估算频率都超过 540 MHz，主要收益来自减少 ROB 队首等待。

## 整机对照

2026-12-20，使用同一份 [StudentTop](../../src/pararisc/StudentTop.scala#L48) 和 10 拍外存延迟，只切换 [`--posted`](../../src/pararisc/Generate.scala#L68)。两组都保留 16 项推测写队列、16 项已授权写队列和字节前递。普通组必须等 AXI B 通道返回成功响应后才能退休。所有变化均以普通组为基准，用未舍入值计算。

| 指标 | 普通 Store（`--posted 0`） | Posted Store（`--posted 1`） | 变化 |
| --- | ---: | ---: | ---: |
| 正确性 | 19/19 | 19/19 | 全部通过 |
| 六项 IPC 几何平均 | 0.44718195 | 1.12122587 | **+150.73%** |
| 含 SRAM 总面积（μm²） | 16,959.457 | 17,068.894 | **+0.65%** |
| 组合逻辑（μm²） | 9,347.603 | 9,454.707 | +107.105 |
| 时序逻辑（μm²） | 5,537.192 | 5,539.525 | +2.333 |
| SRAM（μm²） | 2,074.662 | 2,074.662 | 0 |
| 估算 Fmax（MHz） | 541.51 | 544.68 | **+0.59%** |
| 最小周期（ns） | 1.84668 | 1.83594 | −0.01074 |
| 500 MHz 下最差 setup 余量（ps） | +154.133 | +164.924 | +10.791 |
| IPC × Fmax（百万指令/秒） | 242.15 | 610.71 | +152.20% |

面积和时序取课程 `MODE=opt` 展平综合，目标周期 2.0 ns。最后一行假设两组分别运行在各自的估算 Fmax，外存延迟仍为 10 拍。按[课程评分标准](../../README-ZH.md#评分标准与时间安排)，普通组 IPC 低于阶段一的 0.6000。Posted 组超过阶段三的 1.0985，面积和频率也达到阶段三及 500 MHz 加分条件。

## 哪些程序受益

每项 IPC 等于动态指令数除以仿真周期数。汇总时取六项 IPC 的几何平均。

| 用例 | 动态指令 | 普通周期 | Posted 周期 | 普通 IPC | Posted IPC | IPC 变化 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| perf_median | 6,961 | 12,688 | 7,179 | 0.548629 | 0.969634 | +76.74% |
| perf_multiply | 21,722 | 18,587 | 17,273 | 1.168666 | 1.257570 | +7.61% |
| perf_qsort | 139,900 | 363,916 | 144,140 | 0.384429 | 0.970584 | +152.47% |
| perf_rsort | 195,719 | 593,932 | 141,995 | 0.329531 | 1.378351 | +318.28% |
| perf_towers | 5,278 | 31,416 | 5,166 | 0.168004 | 1.021680 | +508.13% |
| perf_vvadd | 4,524 | 7,720 | 3,795 | 0.586010 | 1.192095 | +103.43% |

**`perf_towers` 的相对收益最大。** 普通组的 31,416 拍中有 25,924 拍（82.52%）存在未确认写，这些拍都没有指令退休。Posted 组最多同时保留 10 笔写，在队列非空时仍有 3,501 拍能退休至少一条指令。最终 IPC 达到普通组的 6.08 倍。

**`perf_rsort` 节省的周期最多，少跑 451,937 拍。** 两组都向 RAM 写了 28,682 次，其中 Posted 组有 15,648 次（54.56%）在第二个退休位置完成。相比之下，`perf_multiply` 仅写 107 次，IPC 提升 7.61%。

### 写队列逐拍统计

两组普通 RAM 写次数逐项相同。下表的占用峰值单位为笔，第二路写按退休次数统计。

| 用例 | RAM 写次数 | 普通非空拍数 | Posted 非空拍数 | Posted 非空且有退休的拍数 | Posted 峰值 | Posted 第二路写 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| perf_median | 402 | 6,437 | 4,952 | 2,683 | 3 | 14 |
| perf_multiply | 107 | 1,714 | 1,642 | 1,114 | 4 | 0 |
| perf_qsort | 13,750 | 220,081 | 98,835 | 54,563 | 6 | 6,762 |
| perf_rsort | 28,682 | 458,996 | 124,825 | 95,259 | 10 | 15,648 |
| perf_towers | 1,620 | 25,924 | 4,571 | 3,501 | 10 | 379 |
| perf_vvadd | 300 | 4,830 | 2,214 | 1,376 | 3 | 17 |

独立观察器复用两组 Verilator 模型和[课程内存模型](../../scripts/sim.cpp#L99)，在非复位上升沿前采样，排除退出写。两组逐项退出值和周期数都与课程脚本一致。

- **写次数**按普通 RAM 的 `storeReq.fire` 计数，与外部 AXI AW 握手数、写确认数和退休的普通 Store 数逐项核对。
- **队列占用**取 [StoreBuffer](../../src/pararisc/StoreBuffer.scala#L28) 中 `live` 位的置位数，包含尚未发出和已经发出但尚未确认的写。普通组六项的峰值均为 1，非空时均无退休。
- **退休重叠**统计队列非空且 `retireFire(0)` 为真的拍数。第二路写统计 `postedNow && secondStore`，同时检查 `retireFire(1)`。多笔写可以同时等待确认，因此非空拍数不能直接当作节省的周期数。

## 退休时机怎样改变

假设普通 RAM 写在第 N 拍获得授权并被 LSU 接收，第 K 拍 [StoreBuffer 收到成功的写确认](../../src/pararisc/StoreBuffer.scala#L50)。两组都要求 [Core](../../src/pararisc/Core.scala#L127) 的推测写队首有效、已执行、完整 tag 匹配，且 LSU 能接收。每拍最多授权一笔写。

| 时刻 | 普通 Store | Posted Store |
| --- | --- | --- |
| N 拍 | 仅 ROB 队首能获授权。入队后置 `authorized`，保留 ROB 项 | `postedNow` 允许该写同拍退休，已授权队列接管后续发送和确认 |
| N+1 拍 | 后续指令仍能乱序执行，退休被队首写挡住 | `postedAck` 仅通知接收，不会重复退休。后续指令可继续按序退休 |
| K 拍 | 写队列释放槽位，`strictAck` 携带原 tag，ROB 匹配后置 `done` | 写队列释放槽位，先前的退休结果不变 |
| K+1 拍 | 退休口就绪时，该写最早在这一拍退休 | 无须再次处理该 ROB 项 |

[双退休逻辑](../../src/pararisc/ReorderBuffer.scala#L78)还允许一条已完成、不会重定向的非 Store 与紧随其后的普通 RAM 写同拍退休。若新入队的写排在误预测分支之前，分支重定向推迟到下一拍，避免将 Store 的 `ready` 接入同拍 flush 的组合反馈。`--posted` 同时改变确认等待和第二路授权，两组实验无法单独拆出各自的 IPC 贡献。

[早期迭代记录](../modules/memory-results.md#迭代记录)中的 0.9509 → 1.0347 比较的是已有写缓冲下提前到入队当拍退休的效果。这里的对照组要等待外部写响应，两次实验的起点不同。

### 提前退休后的约束

- 已授权写无法撤销，分支冲刷不清空它。等待确认时，[LSU](../../src/pararisc/LoadStoreUnit.scala#L87) 继续按字节前递，较新的推测写优先。同一缓存行有待确认写时阻止新读缺失，避免取回旧数据。
- [退出写](../../src/pararisc/LoadStoreUnit.scala#L61)仍要求地址为 `0x80000000`、掩码为 `0xf`。两组都先排空旧事务，再接收退出写，并等待成功的 B 响应。
- 普通 RAM 写提前退休后，如果外部返回写错误，[顶层](../../src/pararisc/StudentTop.scala#L69)会记录故障并触发断言。现有实现无法精确回滚已退休的写。

## 面积与关键路径

两组的 63 个 RTL 模块中，只有 `Core`、`ReorderBuffer` 和 `StoreBuffer` 内容不同。两组复用相同容量的写队列。Posted 组多保存了[下一拍的接收通知和 tag](../../src/pararisc/StoreBuffer.scala#L58)，共 8 位（1 位通知、5 位 ROB 索引、2 位 generation）。按展平网表的源位置统计，StoreBuffer 的触发器从 1,244 个增至 1,252 个。组合逻辑占整机新增面积的 **97.9%**，SRAM 面积不变。

| 退休方式 | `MODE=opt` 最差路径 | 起止寄存器所在模块 |
| --- | --- | --- |
| 普通 Store | `_256530_/QN → _243455_/D` | ReorderBuffer → Core |
| Posted Store | `_257218_/QN → _255269_/D` | ReorderBuffer → MultiPredictor |

用 `mapped.v` 和 `design.json` 的单元类型、引脚连接及 RTL 源码位置核对路径端点。本次 Fmax 相差 3.17 MHz，两组各做一次展平综合，采用理想时钟且未计布线寄生。这个差值不足以证明提前退休能稳定提频。

另用 `MODE=diagnose` 保留层次检查模块面积。ROB 从 3,670.165 增至 3,683.229 μm²，已授权写队列（含前递）从 951.753 增至 958.168 μm²，D-cache 均为 2,791.849 μm²。分层和展平综合的跨模块优化范围不同，分层增量不能用来分摊上表的整机净增量。

## 复现与核验

| 模块 | 两组共同配置 |
| --- | --- |
| 乱序核心 | 双分派、三发射、双退休，ROB 32 项，generation 2 位，IQ 10 项 |
| 前端 | 双取指，8 项取指队列，I-cache 1 KiB 两路、32 B 行，BHT 256 项，BTB 32 项，64 项 1 位局部历史 |
| 访存 | D-cache 4 KiB 两路、64 B 行、每路 4 个 bank，4 项 MSHR，8 个 Load 槽，两级写队列各 16 项，总线在途上限 16 |

两组都通过了[整机定向测试](../../tests/memory_system/run.py#L31)，覆盖同址部分写前递、错误路径退出写、Load 与除法写回竞争。外存延迟依次为 1、10、20、65 拍时，普通组耗时 133、197、251、611 拍，Posted 组耗时 95、139、189、445 拍。八次退出值均为 44122。

实测基于 `6b7ee68aef19938c924afb3fc6b802c61664431a`，工作树另有 `Bus.scala`、`D-cache.scala` 和 `fetch/FetchTypes.scala` 的注释及排版改动。两组均从该工作树生成 RTL，分别运行完整正确性、性能测试和两种综合。随后从干净提交重新生成两组 RTL，各有 10 处差异，均为 `D-cache.scala` 断言消息里的行号。干净版重跑定向和性能测试，周期逐项一致。

| `student_top.sv` 来源 | SHA-256 |
| --- | --- |
| 普通，实测工作树 | `f2fd368e3519da97272ca3d85f8a12a79507a945e5c1f34a33fde19b05423833` |
| Posted，实测工作树 | `90207b12abd8cfdee58c734470ab535e9d69e027c9f84ec263789f0178a9bf97` |
| 普通，干净提交 | `851b7f66bb51a982b89abd9494b183e8d2a3d14b5c8345ea641b9e8f7af12e63` |
| Posted，干净提交 | `3359a6c085a4100e1bd3a106880b40630b9d33f54f9138dc61df648128f184b3` |

使用[项目工具链](../environment.md)中的 Mill 1.1.2、Scala 2.13.18、Chisel 7.7.0 和课程 AppImage 中的 Verilator 5.020、Yosys 0.63、ABC、ASAP7 RVT TT、OpenSTA 3.1.0。两组使用相同的时序约束和库文件。ABC 驱动单元为 `INVx1_ASAP7_75t_R`，负载为 5 fF。仓库锁定的测试集提交是 `29f980727f7d99a1842a58f34091c7579ba3fe85`，实测使用独立副本，已核对 Git tree 为 `0469c11443a9e61d2daa52bc0f6e6abdef5faba6`。

<details>
<summary>从干净提交复现两组整机测试和综合</summary>

在仓库根目录用 Bash 执行。若使用独立测试集，先将 `TESTCASES` 设为其绝对路径。命令把源码和产物放在临时目录，仿真与综合显式使用各自生成的 `filelist.f`。

```bash
set -euo pipefail
cases=$(realpath "${TESTCASES:-$PWD/testcases}")
test -d "$cases/perf_median"
test -d "$cases/correctness_pi"
out=$(mktemp -d)
echo "$out"
rev=6b7ee68aef19938c924afb3fc6b802c61664431a
git archive "$rev" .mill-version Makefile config.mk build.mill src scripts \
  tests/memory_system cpu2026-tools-x86_64.AppImage | tar -x -C "$out"
cd "$out"
for posted in 0 1; do
  d="$out/p$posted"
  make rtl RTL_DIR="$d/rtl" TOP_ARGS="--issue-width 3 --posted $posted"
  filelist="$d/rtl/filelist.f"
  test "$(cat "$filelist")" = student_top.sv
  grep -q '^module student_top(' "$d/rtl/student_top.sv"
  sha256sum "$d/rtl/student_top.sv"
  make build FILELIST="$filelist" BUILD="$d/simulation" JOBS=3
  python3 - "$d" <<'PY'
from pathlib import Path
import runpy, sys
d = Path(sys.argv[1])
runpy.run_path("tests/memory_system/run.py")["directed"](d, d / "simulation/sim")
PY
  for target in perf test; do
    make "$target" SIM="$d/simulation/sim" BUILD="$d/simulation" \
      TESTCASES="$cases" LATENCY=10 MAX_CYCLES=20000000 | tee "$d/$target.log"
  done
  for mode in diagnose opt; do
    make synth FILELIST="$filelist" SYNTH_OUT="$d/synth" MODE="$mode" CLOCK_PERIOD_NS=2.0
  done
done
python3 - <<'PY'
import json, math, re
from pathlib import Path
params = [json.loads(Path(f"p{i}/rtl/elaboration.json").read_text()) for i in (0, 1)]
assert params[0]["posted"] == 0 and params[1] == dict(params[0], posted=1)
for i in (0, 1):
    d = Path(f"p{i}")
    rows = re.findall(r"^perf_\S+\s+(\d+)\s+(\d+)", (d / "perf.log").read_text(), re.M)
    assert len(rows) == 6
    ipc = math.exp(sum(math.log(int(n) / int(c)) for n, c in rows) / len(rows))
    print(f"posted={i} IPC={ipc:.8f}")
PY
```

最后一步核对两组参数并按 `perf.log` 复算 IPC。各组的 `synth/opt/report.json` 包含综合输入哈希、面积和时序。逐拍统计来自独立观察器，课程脚本默认不输出这些计数。

</details>

[返回多发射优化实验索引](README.md)
