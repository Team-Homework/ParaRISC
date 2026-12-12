# 取指前端

单取指和双取指共用 [MultiFrontend](../src/pararisc/fetch/MultiFrontend.scala)。
默认每拍最多取两条。单取指使用同一生成入口，设置 `--fetch-width 1`。

```sh
make frontend FRONTEND_ARGS="--fetch-width 1"
python3 tests/multi_frontend/run.py
```

原来使用 `Frontend` 的调用方应读取 `out(i).valid/bits`，并用 `popCount` 表示本拍接受的指令数。
前端使用一条分支训练通道，预测 JALR 时查询 BTB。旧版 RAS、通用可写 Cache 和独立生成入口已移除。

详见[参数、周期示例和回填协议](modules/multi-frontend.md)。
