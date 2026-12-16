# 离线过门回放：怎样核查一整轮

**用途**：将服务端导出的门表、客户端全表盘点及四组有时钟的受控回放串成一条证据链。
它只能回答「在指定时间点，哪部分目标数据已经就绪」，不是原游戏首帧、真人路线或硬件基准。

## 跑一次

1. 先在客户端对整个门表执行 `preload --portal-audit`，保留完整 JSON。
   即使盘点返回 1 也保留报告。按门表中的关卡分批，单批 1 至 400 个方向，不拆分同一关卡。
2. 以同一门表、素材目录、预热包和内存预算，对每批用 `tools/zenith_portal_scenarios.py`
   的 `--exercise` 参数依序列出关卡，生成 JSONL，再交给 `preload --portal-events`。
   每批每轮独立启动程序。输入可以复用，测量报告不能复用。务必保留进程和机器记录。
3. 建立 UTF-8 计划文件。下例是格式演示，不是实测数据；各路径相对于计划目录，不接受符号链接。

```json
{
  "rounds": [
    [{"stages": ["demo"], "events": "demo.jsonl", "report": "round1.json"}],
    [{"stages": ["demo"], "events": "demo.jsonl", "report": "round2.json"}],
    [{"stages": ["demo"], "events": "demo.jsonl", "report": "round3.json"}]
  ]
}
```

4. 在服务端仓库根运行（Python 3.10 或更新版）。使用最初导出时记录的门表摘要和新的报告文件名：

```sh
python3 -B tools/test_zenith_portal_replay_evidence.py
python3 -B tools/zenith_portal_replay_evidence.py --table table.json --sha256 "$TABLE_SHA" \
  --audit audit.json --plan plan.json --output findings.json
```

## 哪些数字能作证

- 每轮必须独立覆盖所有已规划方向，包括未命中的门。四组分别是接近出口、低敌方血量、立即过门、
  无触发。前两组各提前 150 毫秒。后两组没有提前时间，不能把迟到数据算成提前命中。
- 地图已到、已声明键全部到齐、且不存在未解析的初始演员，是三个不同的条件。
  只按最后一项计算正样本中的完整入口比例。任何一轮不严格大于 95% 时仍写出报告并返回 1。
  字段、散列或覆盖范围不符时拒绝生成正常报告。不要只依据退出码判断原因。
- 报告核对每批的有向门、到达入口、控制条件、键目录、依赖摘要、字节预算、计数和重复到齐的净荷。
  它不能独立证实没有伪造时间戳、进程之间完全隔离或原生引擎确实使用了这些资源。
  因此即便受控目标达到，`formal_acceptance` 依然为 false。
