# 非阻塞 D-Cache

[DCache](../../src/pararisc/D-cache.scala) 管理 SRAM、缓存行、缺失状态和数据侧总线请求。
[LSU](lsu.md) 保存各条 Load 的 ROB tag 和已经授权的 Store。
一条缓存行只需一个缺失槽（MSHR），同一个字可以有多条等待指令。

## 读命中与缺失

[StudentTop](../../src/pararisc/StudentTop.scala) 默认使用 4 KiB、2 路、每行 64 B 的数据缓存。
每路有 32 组，每行有 16 个字，连续的字交错分布在 4 个单端口 SRAM bank 上。
以 `LW 0x128` 为例，地址按下表拆分。

| 字段 | 位段 | 值 |
| --- | --- | --- |
| tag | 31..11 | 0 |
| set | 10..6 | 4 |
| 行内字号 | 5..2 | 10 |
| bank | 3..2 | 2 |
| 字节偏移 | 1..0 | 0 |

1. 在第 N 拍组合比较 tag 和有效位。命中且目标 bank 可读时，`read.fire` 启动同步读。
   第 N+1 拍，LoadQueue 合并前递字节并提供结果。无冲突时每拍能接收一个命中读。
2. 新缺失需要空闲 MSHR 和未被锁定的物理行。优先选空路，再尝试组内轮转指针，若该路在回填就选其他可用路。
   握手时撤销旧行的有效位，记录行号、路号和起始字号，`miss` 脉冲一次。
3. 多个 MSHR 轮转发出请求，各自先取关键字。示例按 `0x128, 0x12c, …, 0x13c, 0x100, …, 0x124` 的顺序读完。
   同行未到达的字可共享已有 MSHR，此时 `merge` 脉冲一次。
4. 每次总线接收请求，`owners` FIFO 记录读写方向、缺失槽和字号。
   [Bus](bus.md) 按数据端请求顺序交付响应。返回的字写入 SRAM 并广播给等待该字的 Load。
   正好同拍请求该字时可以直接旁路返回数据。已经收到的有效字也可提前命中。
5. 收齐所有字才释放该槽和行锁。仅当全部成功时发布整行的 tag 和有效位。
   某个字失败会通知相应等待者，其他成功返回的字仍可供本次等待者使用。

同一路同一 bank 的写优先于 SRAM 读。冲突时拉低 `read.ready`，不同 bank 仍能并行工作。
每个 SRAM 端口都有断言禁止同拍读写，读数只在对应的读请求握手后一拍使用。

## 写穿、恢复与退出

- Store 先由 ROB 授权，然后进入已提交写队列。待发送的写优先使用总线，但同一行正在回填时必须等待。
  反过来，同一行已有待确认写时禁止发起新的读缺失，命中读和全覆盖前递仍可执行。
- B 响应成功时，使用写队列最老项的地址、数据和字节掩码更新命中的 SRAM。
  例如 `SB 0xaa → 0x103` 使用 `mask=0b1000`，将 `0x11223344` 更新为 `0xaa223344`。
  写未命中不分配缓存行，失败响应不更新缓存。
- 退休重定向清空 Load 等待者，将旧 MSHR 标为 `draining`。
  旧请求继续排空，未返回的字不再接受新等待者，迟到的返回禁止广播给复用 tag 的指令。
  已授权写保留。复位时要求总线从机一起复位。
- 已授权的 MMIO 退出写由 LSU 排空取指、访存和总线后单独发出，详见[写出与退出](lsu.md#写出与退出)。

## 生成与测试

```sh
make dcache MEMORY_ARGS="--dcache-bytes 4096 --dcache-ways 2 --line-bytes 64"
make lsu MEMORY_ARGS="--mshrs 4 --load-slots 8 --store-slots 16"
make memory MEMORY_ARGS="--max-outstanding 16"
python3 tests/dcache/run.py
python3 tests/lsu/run.py
```

容量和行大小为 2 的幂，路数支持 1、2、4，至少两组且每行至少 8 B。
每路 bank 数为行内字数与 4 的较小值。独立的 `make dcache` 默认用 2 KiB。
`make memory`、`make lsu` 和整机使用 StudentTop 的默认数据缓存参数。
各次生成的实际参数见输出目录的 `elaboration.json`。

[DCacheHarness](../../src/pararisc/GenerateDCache.scala) 串行驱动真实 Decoder、Execute、ROB 和 MemorySubsystem，
逐笔等待 B 响应，便于检查错误、冲刷和授权。三组定向测试各附加 3,000 笔随机访存。
[LSU 测试](../../tests/lsu/lsu.cpp) 另行覆盖多笔并发缺失、写队列与返回背压。
整机性能由 [student_top 全量测试](memory-results.md) 测量。
