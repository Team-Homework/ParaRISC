# ParaRISC 本地 Chisel 开发环境

已在 Ubuntu 24.04 / WSL2 x86-64 上配置。Chisel 工程使用本机 JDK 21、
Mill 1.1.2、Scala 2.13.18、Chisel 7.7.0 和配套 firtool 1.139.0。
版本由 `.mill-version` 和 `build.mill` 固定；依赖已通过实际生成过程验证。
构建方式参考 [Chisel 官方安装指南](https://www.chisel-lang.org/docs/installation)。

整机源代码位于 `src/pararisc/`。默认配置为双取指、双分派、三发射、双退休。
参数和性能记录见[整机实验](modules/memory-results.md)。

## 用仓库链接提交 OJ

OJ 提供 Verilator。仓库中的 `verilog/filelist.f` 用相对路径列出已生成的
`verilog/student_top.sv`。直接运行 `make` 或 `make code` 会用这份 RTL 编译
`build/sim`，再复制成根目录的 `./code`。这一过程无需 Mill、JDK、网络或本地生成目录。
默认优先使用 PATH 中的 Verilator，找不到时才使用仓库附带的课程 AppImage。
框架自动提供 `sram_fakeram` 模型。可在干净的检出目录中复测提交版。

```sh
make
make test SIM=./code LATENCY=10 MAX_CYCLES=20000000
make perf SIM=./code LATENCY=10 MAX_CYCLES=20000000
```

后两条命令需要测试子模块。若用另一份同版本测试集，可追加 `TESTCASES=/path/to/testcases`。
显式指定的周期上限用于运行 `correctness_pi` 等长程序。OJ 运行时的上限与延迟由输入提供。

### 更新提交版

修改 CPU 时编辑 Chisel 源码。先在干净的源码版本运行 `make check-rtl`，
它会重新生成默认配置，逐字节比较清单和 RTL，保留已提交的文件。
若不一致，检查差异并按[整机实验](modules/memory-results.md)在同一份新 RTL 上完成验收。
确认要发布该配置后，从已验收的输出目录复制文件，例如使用默认输出目录时执行

```sh
cp verilog/generated/student_top.sv verilog/student_top.sv
make check-rtl
```

将发布版 RTL 和对应源码一起提交。不要提交可执行文件、构建目录、工具包或手改生成的 RTL。
如果改动源码注释导致断言行号变化，逐字节检查也会报告差异。

## 本地工具链

课程工具包位于项目根目录 `cpu2026-tools-x86_64.AppImage`，包含：

- Verilator 5.020
- Yosys 0.63 和 ABC（课程固定提交）
- OpenSTA 3.1.0（课程固定提交）
- ASAP7 7.5-track r28 RVT TT 的五个 NLDM 单元库

工具包从本机已有课程环境复制，SHA-256：

```text
49d9180387701ab2d35d0f706b153dbf06ac81defd22c39e010cd9c7a2020fa6
```

WSL 没有 `/dev/fuse`，因此 `config.mk` 已启用
`APPIMAGE_EXTRACT_AND_RUN=1`。无需安装 Docker 或修改全局 shell 配置。
直接运行工具包时也需要该环境变量，例如：

```sh
APPIMAGE_EXTRACT_AND_RUN=1 ./cpu2026-tools-x86_64.AppImage --version
```

## 开发入口

在项目根目录运行：

```sh
make rtl          # Chisel -> verilog/generated/student_top.sv
make build        # 有 Mill 时从当前 Chisel 生成，再构建 build/sim
make check-rtl    # 从当前源码生成，并与提交版对比
make              # 从已提交的 RTL 构建 OJ 需要的 ./code
make env-check    # 独立验证完整工具链，产物在 build/env-check/
make decoder      # 独立生成 Decoder，产物在 build/decoder/rtl/
```

`src/pararisc/StudentTop.scala` 将乱序核、前端、访存子系统连接到平铺 AXI4-Lite 端口。
以下命令用于开发和整机验证。

```sh
make test Case=correctness_add_to_100
make test MAX_CYCLES=20000000
make perf
make synth
make synth MODE=diagnose
```

`make build`、`make test`、`make perf` 和 `make synth` 在能找到 Mill 时自动从
Chisel 生成并使用 `verilog/generated/filelist.f`，找不到 Mill 时使用提交版。
指定 `FILELIST=verilog/filelist.f` 可在本地明确选择提交版。
显式提供任意 `FILELIST` 都直接使用该清单。未指定清单时，传入 `TOP_ARGS`
要求运行 Mill，缺少工具会报错。单独执行 `mill --no-server chisel.compile` 可以检查 Scala 编译。

## 环境自检的含义

`make env-check` 用独立的 Chisel 小模块读取 RAM 地址 0 的值 42，再经
AXI4-Lite 写入课程退出 MMIO。它验证 Verilog 生成、C++ 仿真器编译、
总线读写、退出结果比较、波形和日志输出，并分别验证 opt 和 diagnose
模式下的 ASAP7/ABC 综合及 OpenSTA 时序报告。

该自检使用 `build/env-check/rtl/`，不会替换 CPU 的生成文件；它不是
官方 CPU 正确性测试。报告位于 `build/env-check/synth/{opt,diagnose}/report.txt`。

## 官方测试用例

主仓库将 `testcases` 子模块锁定到以下提交。

```text
29f980727f7d99a1842a58f34091c7579ba3fe85
```

测试集包含 19 个正确性测试和 6 个性能测试。在新检出的仓库中可运行

```sh
git submodule update --init --recursive
```

`build/`、`out/`、`verilog/generated/` 已加入忽略规则。
根目录已有的课程 AppImage 已被 Git 跟踪，忽略规则只影响新增的工具包。
`make clean` 清除仿真及综合产物；`mill --no-server clean` 清除 Mill 编译缓存。
本地开发可提供课程 AppImage，或按 `config.mk` 指定原生工具路径。
从 Chisel 重新生成 RTL 时需要 JDK 和 Mill。
