# 正常副本链杀任务：GV-85 单路回归

启用国服规则 `Ep03Stage01_002_Uh` 要求在 `Ep03Stage01` 中完成 4 组至少 10 杀的链杀。
原版静态二进制的相同 ID、前置与链杀阈值也一致。旧生产代码接受该任务，但真实的链杀计数
即使达标也不能使其进入可交付状态。此次改动只把现有 3 秒链杀组送入原任务结算；
原有 350ms 多杀、评分计算、公告与掉落不变。链杀使用独立进度键，避免历史的其他成绩
或缺行被误当作达标，不改变协议结构或已有 CLEAR/ENTER 计数的快照。

## 复跑

在仓外为测试开一个空目录，只给原版只读 `Resource/Common/Database` 目录，
不可提供真实存档。将冻结服务 JAR 和原构建依赖加入类路径编译：

```bash
CP="$FROZEN_SERVER_JAR:$SERVER/app/lib/*"
javac --release 21 -encoding UTF-8 -cp "$CP" -d "$TEST_DIR" \
  server-source/src/test/java/org/jfzr/data/QuestChainProgressRegression.java
java -Xms256m -Xmx768m -XX:ActiveProcessorCount=2 \
  -Djava.io.tmpdir="$TEST_DIR" -Djfzr.log.dir="$TEST_DIR/logs" \
  -cp "$TEST_DIR:$CP" org.jfzr.data.QuestChainProgressRegression "$DATABASE_ROOT" "$TEST_DIR"
```

测试以原版规则与职业数据构建只含自有合成账号的数据库，准备真实前置已经完成的存档起点。
它调用生产 `QuestRuntimeDao.accept`、`RunMetrics.kill` 和 `QuestRuntimeDao.stageEvent`；
独立 JVM 中检查缺旧计数、错图、组数或组内数量不足、只入场、重复结算、没有证据等不会推进，
以及正确结算关闭重开后任务仍可交付、没有无请求的发奖。未以实机战斗喂入时间或测 TCP，
也没有运行正式提交奖励流程。

22 份 XML 中仅启用清单的 9 份可以定义任务；实际合并后 2,067 条。忽略非前置字段时有
2,065 条结构可达，旧运行时条件白名单把该上界降为 1,516，叠加奖励字段再降为 1,496。
此次 7 条链杀任务的条件获得实现，相同方法估计为 1,523/1,503，**不能当成
1,503 条已完整可玩**。该估计不证明等级、职业、时间、资源与奖励都实际可获。

当前留存的 QuestList.db 401 条可由生产参考读取器读取，与 2,067 个启用 ID 只重合 322；
共享行中 38 条前置 AND 与 10 条前置 OR 存在差异，不能把二进制独有或不一致的行直接拼入启用规则。
7 条链杀记录中，3 条二进制同样要求链杀、3 条无同名行、1 条同名但没有链杀条件。
这不是把 XML 和二进制强行当作同版，更不是整个 GV-85 门禁通过。
