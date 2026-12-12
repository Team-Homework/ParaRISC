# IssueChoice 发射选择

[IssueChoice](../../src/pararisc/IssueChoice.scala) 在一个周期内为每个发射口选择至多一项。
`iqEntries` 控制候选槽数量，`issueWidth` 控制发射口数量。上游调度器维护槽位有效性、年龄和功能单元可用性。

- `ready` 每位表示一项有效且两个操作数都已就绪。
- `older(i)` 的第 j 位为 1 表示 j 比 i 老。有效项之间必须有唯一的先后顺序。
- `allowed(k)` 给出第 k 口能接收的槽位，端口忙时置零。
- `grant(k)` 为 one-hot 掩码，零表示本口没有选中指令。调用方据此读出指令和操作数。

端口依次从剩余候选中选取最老的一项，选中过的槽会从后续端口的候选中移除。
例如三个就绪槽从老到新排列为 2、0、1，端口 0 允许所有槽，端口 1 只允许槽 2 和 1。
两个端口依次得到槽 2 和 1。优先级固定，端口限制可能使某些周期无法发满。
选择逻辑没有内部队列或保持寄存器。IQ 应按执行单元真正接受的结果移除表项。

```sh
make issue-choice BACKEND_ARGS="--issue-width 3 --iq-entries 8"
python3 tests/multi_backend/run.py
```
