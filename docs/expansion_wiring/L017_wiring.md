# L017 接线说明：世界领主反划水最低有效贡献门槛与有效参战分母清洗

## 1. 模块边界与文件清单

本模块严格隔离在 `org.jfzr.expansion.l017` 命名空间，不修改任何存量共享类及原版 `WorldBossInfo_CN.xml`：

- `server-source/src/main/java/org/jfzr/expansion/l017/L017AntiLeechEligibilityGate.java`
  - 不可变反划水策略：`minShareBps = 10`（占 Boss `maxHp` 的 `0.1%`）、`minAbsoluteDamage = 1000`（极小 `maxHp` 自动钳制为 `Math.min(minAbsoluteDamage, Math.max(2, maxHp / 100))`）、`minValidHits = 3`（单人一击/残血击杀且达伤害门槛时豁免命中次数）。
  - 错误码：`ERR_INSUFFICIENT_CONTRIBUTION = 10`，错误原因：`insufficient_contribution`。
- `server-source/src/main/java/org/jfzr/expansion/l017/L017EffectiveContributionFilter.java`
  - 只读读取 `wb_instances` 与 `wb_damage_log`（含 `total_damage`、`hit_count`），过滤未达标记录，输出 `EffectiveSnapshot`（纯净排位 `rank`、纯净有效参战总人数 `effectiveContributorCount`、清洗后 `percentile` 与纯净公会排位 `guilds`）。
  - 空库零建表、零写入。
- `server-source/src/main/java/org/jfzr/expansion/l017/L017GatedRewardClaimService.java`
  - 在 `WriteTxn` 内执行资格门控与有效分母清洗，未达标直接返回 `insufficient_contribution` 且绝不写 `wb_reward_claims` 或调用 `RewardInventory.give`；达标角色按原版 `WorldBossCatalog.Rewards`（`finish`、`rank`、`guild`、`damage`、`percentile`）100% 发放应得奖励。

## 2. 后续合入主干的推荐接线点（仅在集成窗口实施）

1. **领奖事务入口（`WorldBossService.claimReward` / `WorldBossRewards.claimTx`）**
   - 将领奖逻辑委托至 `L017GatedRewardClaimService.claimTx(conn, instanceId, characterId, catalog, now, L017AntiLeechEligibilityGate.DEFAULT)`。
2. **协议错误码映射（`WorldBossQueries` / `WorldBossRankAssembly.mapClaimErrorCode`）**
   - 在 `WorldBossQueries` 暴露 `ERR_INSUFFICIENT_CONTRIBUTION = L017AntiLeechEligibilityGate.ERR_INSUFFICIENT_CONTRIBUTION`（值 `10`）。
   - 在 `WorldBossRankAssembly.mapClaimErrorCode(reason)` 中接入 `L017AntiLeechEligibilityGate.mapClaimErrorCode(reason)`。
3. **排位与可领状态查询（`WorldBossQueries.rewardPacket` / `WorldBossRankAssembly`）**
   - `rewardPacket` 计算 `receivable` 前增加 `L017EffectiveContributionFilter.evaluateCharacter(conn, inst.instanceId(), characterId, gate).eligible()`，避免划水小号客户端收到可领红点。
   - `fillIndividualRankPage` / `fillIndividualMyRank` / `fillWorldBossResult` 的 `TotalCount` / `TotalRank_11` 可切换为 `EffectiveSnapshot.effectiveContributorCount()`，与发奖百分位分母完全一致。

## 3. 回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l017-tc server-source/src/test/java/org/jfzr/expansion/L017AntiLeechingTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l017-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L017AntiLeechingTest
```
