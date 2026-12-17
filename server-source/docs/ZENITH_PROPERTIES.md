# 铁锁七：从每个种子回到原始观测

## 五分钟定位

- 入口是 `tools/zenith_property_runner.py`。先固定一对工程和同轮构建，再准备空的私有证据目录。
  不允许把上一轮的文件拷进来充数。关闭的 SQLite 夹具、输入、进程状态及原始轨迹只留在测试目录。
- `zenith_property_proofs.py` 负责复算索引；十锁在自己的进程里再算一次。它不启动证据文件里的命令。
  普通 JSON 若有重复字段、不合法的数或摘要与实物对不上，都不能作为证明。
- `zenith_property_strikes.py` 对账真实 Java、Lua 及原生产生器的独立参考结果。
  `zenith_property_finance.py` 重建每笔提交、回滚和退款。`zenith_property_sql.py` 仅以只读模式重查
  该次测试创建并关闭的数据库，对应文件下若还有 WAL 等边文件直接拒绝。
- `zenith_property_physics.py` 消费练习室、触控和切面的原始结果。不要把切面正确和切面足够快混为一谈。
- 改完先跑 `python3 -B tools/test_zenith_property_proofs.py` 与 `python3 -B tools/test_zenith_gates.py`，
  再重跑同组输入的生成器和十锁。不要手改回执或用上次通过的种子清单替代新结果。

## 实验入口

在本仓库用 Linux、Python 3.11+、JDK 21、Lua 5.1、C++20、i686 交叉编译器及本项目既有工具链。
环境变量均指向调用者已核实的本地输入，不能传玩家存档或在线服路径。实验先做快照，测试目录不能在仓库内。
游戏资源、原始模型、测试数据库和 SDK 不随源码提供。

```bash
python3 -B tools/zenith_property_runner.py \
  --client "$CLIENT" --resources "$RESOURCE_ROOT" --jar "$BUILD/server.jar" \
  --library "$NATIVE/libkritika_physics_next.so" --catalogue "$STATIC_CATALOGUE" \
  --sha256 "$STATIC_SHA256" --selection "$MAP_SELECTION" --android "$API28_JAR" \
  --legacy "$LEGACY_TEST_INPUT" --parser "$READ_ONLY_MODEL_PARSER" --lua "$LUA51" \
  --evidence "$EVIDENCE"

python3 -B tools/zenith_anti_shortcut_gatekeeper.py \
  --client "$CLIENT" --evidence "$EVIDENCE" --output "$NEW_GATE_REPORT"
```

可分阶段增加 `--phase`：依次执行 `prepare impact prices arena touch slice finance seal`。
阶段间核对输入指纹，已存在的产物不会被覆盖。异常中断要另开证据目录保留现场。
财务阶段编译整个工程，在合成库内跑三组交易；正式核验前须保留这些库，不要发布或寄送。
计时与正确性独立判定：当所有切面属性成立但出现任何一次不低于 500 微秒的样本时，
`slice` 和 `seal` 仍然都返回 1，索引中的 `timing_exit` 与 `late_samples` 必须与原始数组一致。
若崩溃、缺文件或属性检查失败，则不能生成有效索引。

## 每个结论的边界

| 类别 | 原始观测 | 不代表 |
| --- | --- | --- |
| 伤害 | 3 个 JVM、3 个 Lua 进程，全部 70 个等级和 64 组标志，逐击 6 乘区、暴击和整数值 | 全职业已在客户端解锁 |
| 强化 | 3 批独立保底方程及 15 级随机轨迹，另有逐笔 SQLite 升级检查 | 等价于全量 10 万条真实存盘链 |
| 交易、拍卖、分解 | 逐种子事务连续，末段失败回滚、物品 UID 和余额复核 | 实机网络时延或所有物品品类 |
| 商店 | 金币出售与点券结算；静态可售金币报价图逐边检查，带已知正环对照 | 其他币种、玩家市场也无套利 |
| 回溯、顿帧 | 双人练习室、四个后端、32 槽历史、迟到输入修正与错误对照 | 在线 PvP 网络或实机帧率 |
| 触控 | 五指状态机、逐轨迹签名、JVM 与本地练习室 | Android 真机触摸驱动 |
| 切面 | 逐件封口、重复结果、体积、拓扑与数值脏输入 | 所有美术模型均是闭合流形 |

没有货币转移的几何任务不声称测试了货币正环。每份记录的 `not_applicable` 明列这类维度；
共享错误字段仅为旧读取器保留，不能用它们推导跨系统验证结论。
