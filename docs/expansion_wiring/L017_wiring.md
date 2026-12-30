# L017 Expansion Wiring Guide: CAS 原子尾刀仲裁、冻结排位快照与双通道幂等领奖账本

## 1. 模块清单（`org.jfzr.expansion.l017`）

| 类 | 职责 | 写入表（惰性建表） |
| --- | --- | --- |
| `L017AtomicFinisherArbiter` | 进程内 `ConcurrentHashMap<Long, AtomicLong>` CAS 尾刀锁 + `WriteTxn.withFiveSecondWait` 条件守卫落库 + 提交后单次触发 `GloryBroadcastHook` | `l017_wb_finisher_claims`（以及 `wb_instances`/`wb_damage_log` 条件守卫更新） |
| `L017EffectiveContributionFilter` | 结算排位快照冻结时的个人/公会有效贡献过滤策略（默认最小伤害 `>= 1`，支持自定义阈值与谓词） | 只读策略对象，无表 |
| `L017RankSnapshotStore` | Boss 击杀或超时逃逸瞬间一次性冻结不可变个人与公会排位快照；所有只读查询先查 `sqlite_master`，空库零建表 | `l017_wb_rank_snapshot_meta`、`l017_wb_rank_snapshots` |
| `L017IdempotentRewardLedger` | 在 `WriteTxn.withFiveSecondWait` 内按 `(instance_id, character_id, channel)` 隔离发放 `DAMAGE_TIER` / `RANK_SETTLEMENT` / `FINISHER_EASTER_EGG`，并调用 `RewardInventory.give`（满包整事务回滚） | `l017_wb_reward_ledger` |
| `L017Schema` | 包内惰性建表与 `sqlite_master` 存在性只读守卫 | — |

## 2. 协议与调用点接线映射（供后续集成阶段使用）

1. **实时记伤与残血抢尾刀**（替代 `WorldBossService.recordDamage`）：
   - 实例化单例 `L017AtomicFinisherArbiter`，注入全服荣耀播报实现 `GloryBroadcastHook`。
   - 战斗命中回调调用 `arbiter.recordDamageAndArbitrate(db, instanceId, characterId, playerName, guildId, classType, rawDamage, now)`。
   - 当返回 `result.killedNow() == true` 时：
     - `GloryBroadcastHook.onFinisherCrowned(claim)` 已在事务提交后严格触发 1 次。
     - 立即调用 `L017RankSnapshotStore.freezeSnapshot(db, instanceId, filter, now)` 冻结个人与公会排位快照。
     - 可同步或由玩家触发 `L017IdempotentRewardLedger.claimReward(db, instanceId, winnerId, RewardChannel.FINISHER_EASTER_EGG, catalog, filter, now)` 发放唯一尾刀彩蛋。

2. **伤害档位领奖（C2S `0xB3CB` `ReceiveWorldBossDamageReward` -> S2C `0x138C`）**：
   - 调用 `L017IdempotentRewardLedger.claimReward(db, instanceId, characterId, RewardChannel.DAMAGE_TIER, catalog, filter, now)`。
   - 返回 `claimed == true` -> `RESULT_OK`；`alreadyClaimed == true` -> `ERR_ALREADY_CLAIMED`；`reason == "inventory_full"` -> `ERR_INVENTORY_FULL`。

3. **排位结算领奖（C2S `0xE45A` `GetWorldBossReward` -> S2C `0x9ED3`）**：
   - 调用 `L017IdempotentRewardLedger.claimReward(db, instanceId, characterId, RewardChannel.RANK_SETTLEMENT, catalog, filter, now)`。
   - 严格基于 `l017_wb_rank_snapshots` 冻结排位发放个人排名奖、百分比奖与公会排名奖，与 `0xB3CB` 完全隔离互不干扰。

4. **排行榜与结果查询**：
   - 已结算实例优先读取 `L017RankSnapshotStore.individualLeaderboard` / `guildLeaderboard` / `individualRank` / `guildRank`，避免动态聚合漂移。

## 3. 不变量与约束

- **零 `SQLITE_BUSY`**：全部写入口统一使用 `WriteTxn.withFiveSecondWait(conn)`（`PRAGMA busy_timeout=5000` + `BEGIN IMMEDIATE`）。
- **零冲突文件锁**：本模块未修改 `WorldBossService`、`WorldBossRewards`、`WriteTxn`、`Database`、`RewardInventory`、`P12WaveRouter`、`P12WaveHandlers` 或任何邮件系统文件。
- **空库零建表**：所有只读查询先查 `sqlite_master`，无表时直接返回空结果，不执行任何 DDL。
- **满包原子回滚**：`RewardInventory.give` 抛 `RewardInventory.Full` 时退出 `try-with-resources`，`WriteTxn.close()` 自动回滚 `l017_wb_reward_ledger` 与 `character_inventory`。

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/classes:app/lib/*" \
  -d /tmp/l017-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L017ConcurrencyAndIdempotencyTest.java
java -Xmx2g -cp "/tmp/l017-test-classes:server-source/build/classes:app/lib/*" \
  org.jfzr.expansion.L017ConcurrencyAndIdempotencyTest
```
