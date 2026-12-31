# L017 世界 Boss 伤害风控网关接线说明

## 1. 模块定位与文件边界
- **新增业务文件**：
  - `server-source/src/main/java/org/jfzr/expansion/l017/L017WorldBossDamageGuard.java`
  - `server-source/src/main/java/org/jfzr/expansion/l017/L017DpsWindowTracker.java`
- **新增回归测试**：
  - `server-source/src/test/java/org/jfzr/expansion/L017AntiOneShotTest.java`
- **只读调用存量模块（零修改）**：
  - `org.jfzr.fairplay.CombatConsistencyValidator`（`ceiling`、`damage`）
  - `org.jfzr.combat.HitFeedbackValidator`（`claimBasic`、`claim`）
  - `org.jfzr.combat.DamageFormulaEngine`
  - `org.jfzr.world.zenithboss.WorldBossService`（`findById`、`recordDamage`）

## 2. 风控流水线与 Fail-Closed 策略
在伤害进入 `WorldBossService.recordDamage` 共享血池前，`L017WorldBossDamageGuard.guardAndRecordDamage(db, ctx)` 严格按以下顺序裁决：

1. **权威入参校验（Fail-Closed）**：
   - 拒绝空上下文、非正角色/实例 ID、非正原始伤害、负时间戳、非有限或非正倍率/DPS。
   - 要求攻击者具备服务端权威正数 `AttackPower`，且攻防双方属性表无 `NaN`/`Infinity`/负数。
   - 任意异常或非法输入均返回 `REJECTED_INVALID_INPUT`，不吞错、不扣血。
2. **实例活性只读检查**：
   - 通过 `WorldBossService.findById` 只读获取 `BossInstance`；实例不存在或非 `ACTIVE`/超出窗口时返回 `REJECTED_BOSS_UNAVAILABLE`。
3. **单击封顶 + Boss 血量占比安全阀**：
   - 只读调用 `CombatConsistencyValidator.ceiling(engine, attacker, bossActor, attack, externalMultiplier)` 计算理论单击上界。
   - 叠加 Boss 单次最大血量占比安全阀：`effectiveCap = min(formulaCeiling, bossMaxHp * maxSingleHitRatio)`（默认 `maxSingleHitRatio = 0.25`）。
   - 调用 `CombatConsistencyValidator.damage(rawDamage, effectiveCap)`，越界或超过 `bossMaxHp * maxSingleHitRatio` 即返回 `REJECTED_SINGLE_HIT_CAP`，不扣血且不污染命中与 DPS 窗口。
4. **命中频率与技能段重放拦截**：
   - 按 `characterId` 维护独立 `HitFeedbackValidator` 实例，普攻调用 `claimBasic(targetId, hitTimestampNanos)` 拦截 `< 100ms` 超频包，技能段调用 `claim(castId, segment, targetId, hitTimestampNanos)` 拦截同 `(cast, segment, target)` 重放包；拒绝返回 `REJECTED_HIT_RATE_OR_REPLAY`。
5. **5 秒滑动窗口 DPS 限流**：
   - `L017DpsWindowTracker` 使用显式纳秒时钟维护每角色 5 秒滑动窗口累计伤害，超出 `authoritativeMaxDps * 5s` 预算或发生时钟回拨时返回 `REJECTED_DPS_WINDOW_CAP` / `REJECTED_INVALID_INPUT`。
6. **放行入账与只读审计快照**：
   - 全部通过后调用 `WorldBossService.recordDamage(...)` 扣血并记榜。
   - 通过 `guard.snapshot()` 暴露不可变 `GuardStatsSnapshot`（总检查数、放行/拒绝数、按原因计数、最近违规角色 ID 与结构化 `AuditEvent`）。

## 3. 集成阶段接线方式
在后续统一接线 PR 中，将世界 Boss 伤害上报入口（原直接调用 `WorldBossService.recordDamage` 或 `WorldBossQueries.recordDamage` 处）替换为持有单例或房间级 `L017WorldBossDamageGuard` 实例并调用：

```java
L017WorldBossDamageGuard.AttackContext ctx = new L017WorldBossDamageGuard.AttackContext(
    instanceId,
    characterId,
    playerName,
    guildId,
    classType,
    authoritativePlayerActor,
    authoritativeBossActor,
    serverAttackDescriptor,
    serverExternalMultiplier,
    authoritativeMaxDps,
    rawDamage,
    now,
    hitTimestampNanos,
    hitIdentity);
L017WorldBossDamageGuard.GuardResult result = worldBossDamageGuard.guardAndRecordDamage(db, ctx);
```

- 仅当 `result.allowed()` 为 `true` 时视为有效伤害并向客户端广播扣血与排名。
- 当 `result.allowed()` 为 `false` 时，直接拒收并可将 `result.auditEvent()` 写入反作弊审计通道。

## 4. 本地验证命令
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l017-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L017AntiOneShotTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l017-test-classes:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L017AntiOneShotTest
```

---

<!-- Merged from PR #889 -->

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
