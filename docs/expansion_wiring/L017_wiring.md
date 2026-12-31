# L017 唯一权威世界 Boss 战斗伤害流水线接线说明（`L017WorldBossCombatPipeline`）

> **重要收口说明**：`org.jfzr.expansion.l017.L017WorldBossCombatPipeline` 是 L017 世界 Boss 战斗伤害的**唯一对外权威接线入口**。
> 原先分散的 `L017CombatDamageBridge.submitDamage`、`L017WorldBossDamageGuard.guardAndRecordDamage` 与 `L017AtomicFinisherArbiter.recordDamageAndArbitrate` 均为内部组件或历史兼容入口，集成窗口**禁止**直接挂接旧分支，以免绕过风控、CAS 尾刀仲裁或终态快照冻结。

## 统一流水线执行顺序
每一笔世界 Boss 伤害经 `L017WorldBossCombatPipeline.submitDamage(request)` 严格按以下顺序执行：
1. **风控网关（`L017WorldBossDamageGuard.evaluate`）**：输入 fail-closed 校验、`HitFeedbackValidator` 普攻 100ms 频控（含 `castId=0`）与技能段重放去重、`CombatConsistencyValidator` 公式封顶与 Boss 血量占比安全阀、5 秒 `L017DpsWindowTracker` 滑动窗口 DPS 限流。被拒绝伤害零落库。
2. **原子扣血与 CAS 唯一尾刀仲裁（`L017AtomicFinisherArbiter.recordDamageAndArbitrate`）**：在 `WriteTxn.withFiveSecondWait` 5 秒忙等待事务内完成条件守卫扣血与内存 CAS + `l017_wb_finisher_claims` 主键双保险尾刀仲裁；提交后严格触发 1 次 `GloryBroadcastHook`。
3. **狂暴阶段与限频血量广播（`L017EnragePhaseTracker` + `L017WorldBossLifecycleEngine`）**：按 70%/40%/15% 单调递增推进狂暴阶段，按 `UpdateInterval` 节流推送共享血量（首推、狂暴跃迁、终态穿透节流必推）。
4. **终态自动冻结排位快照（`L017RankSnapshotStore.freezeSnapshot`）**：进入 `KILLED` 或 `ESCAPED` 终态（含击杀、超时命中或 `tick` 超时）时，自动使用基于 `L017AntiLeechEligibilityGate` 构建的反划水过滤策略幂等冻结不可变个人与公会排位快照。

## 单一 1 行伤害挂钩与心跳挂钩
1. **单一 1 行战斗伤害挂钩**（在世界 Boss 场景伤害结算处调用）：
```java
L017WorldBossCombatPipeline.PipelineResult wbResult = l017CombatPipeline.submitDamage(damageRequest);
```
2. **周期心跳挂钩**（在服务端定时器中推进状态机，并在超时逃逸时自动冻结排位快照）：
```java
L017WorldBossLifecycleEngine.LifecycleSnapshot wbSnap = l017CombatPipeline.tick(now, onlinePlayerCount);
```

## 全链路端到端验证命令
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l017-e2e-tc \
  server-source/src/test/java/org/jfzr/expansion/L017CombatPipelineEndToEndTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l017-e2e-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L017CombatPipelineEndToEndTest
```

---

# L017 世界 Boss 伤害风控网关接线说明（内部组件参考）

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

---

<!-- Merged from PR #890 -->

# L017 世界 Boss 全周期状态机、狂暴阶段与实时血量同步接入指南

本模块位于独立扩展包 `org.jfzr.expansion.l017`，对存量 `WorldBossService`、`WorldBossQueries`、`WorldBossCatalog`、`CombatConsistencyValidator`、`HitFeedbackValidator` 保持严格只读调用，不改动原版 `WorldBossInfo_CN.xml` 赛程与档位定义。

## 2 行核心接入说明

1. **周期心跳挂接**（在服务端定时心跳/调度器中按显式时钟推进 `IDLE -> PREVIEW -> ACTIVE -> KILLED/ESCAPED`）：

```java
L017WorldBossLifecycleEngine.LifecycleSnapshot snapshot =
    l017WorldBossEngine.tick(now, onlinePlayerCount);
```

2. **战斗命中挂接**（在世界 Boss 场景的战斗伤害结算完成后，经统一桥接入口执行风控校验、扣血、按 `UpdateInterval` 节流广播与击杀/逃逸结算通知）：

```java
L017CombatDamageBridge.BridgeResult wbResult =
    l017DamageBridge.submitDamage(new L017CombatDamageBridge.DamageSubmission(
        characterId, playerName, guildId, classType, settledDamage, damageCeiling,
        castId, segment, targetId, basicAttack, now));
```

## 回调与策略说明

- **准入策略**：构造 `L017WorldBossLifecycleEngine` 时默认传入 `AdmissionPolicy.STRICT_ORIGINAL`（忠于原版 `NeedMembers`）；单人或低活跃私服环境可显式切换为 `AdmissionPolicy.SOLO_ALLOW_LOW_ACTIVITY`，仅放行准入，不篡改原版 `WorldBossCatalog` 血量与阶梯奖励表。
- **狂暴阶段挂钩**：`L017EnragePhaseTracker` 按剩余血量百分比单调递增触发 Phase 1（`<=70%`）、Phase 2（`<=40%`）、Phase 3（`<=15%`），通过 `phaseListener` 通知场景广播与 Boss 战斗 Buff 挂钩点。
- **共享血量节流与必推**：`L017CombatDamageBridge` 按 `WorldBossCatalog.updateInterval()` 秒节流触发 `hpSnapshotListener`；首次推送、狂暴阶段跃迁以及击杀/超时逃逸结算自动穿透节流强制推送。
- **全服荣耀播报与结算挂钩**：击杀瞬间锁定 `KILLED` 状态并触发 `settlementListener`（`killed == true`）；到达 `windowEnd` 未击杀时自动调用 `WorldBossService.expireOverdue` 冻结血量并触发 `ESCAPED` 结算回调。

---

<!-- Merged from PR #905 -->

# L017 世界 Boss 统一 7 协议路由次日接线指南

## 1. 权威协议映射与 L004 隔离边界

| 协议名 | 权威 C2S (`opcodes.csv`) | 历史兼容 C2S | 权威 S2C | 归属 |
| :--- | :--- | :--- | :--- | :--- |
| `RankSystem::GetWorldBossInfo` | `0xB804` | `0xC356` | `0xD479` | L017 (`P4ReadOnlyQueries`) |
| `RankSystem::GetWorldBossReward` | `0xE45A` | `0x4BB9` | `0x9ED3` | L017 (`P4ReadOnlyQueries`) |
| `RankSystem::GetWorldBossIndividualRank` | `0x0547` | — | `0x979A` | L017 (`P12WaveRouter`) |
| `RankSystem::GetWorldBossGuildRank` | `0x0806` | — | `0x921A` | L017 (`P12WaveRouter`) |
| `RankSystem::GetWorldBossIndividualMyRank` | `0x1032` | — | `0xCDCA` | L017 (`P12WaveRouter`) |
| `RankSystem::ReceiveWorldBossDamageReward` | `0xB3CB` | `0x7C2B` | `0x138C` | L017 (`P12WaveRouter`) |
| `RaidSystem::RefreshWorldBoss` | `0x1ABF` | — | 推送 `0xD479` + `0x9ED3` | L017 (`P12WaveRouter`) |
| `RankSystem::GetWorldBossResult` | `0x1018` | `0xB010` | `0xA1D7` | **L004 专属（L017 严禁拦截）** |
| `RankSystem::ListWorldBossContribution` | `0x385F` | `0x8C25` | `0xE727` | **L004 专属（L017 严禁拦截）** |

## 2. 次日一键挂载（精确 2 行注册代码）

### 2.1 挂载到 `P12WaveRouter.java`

文件：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`  
位置：`tryHandle(GameContext context, Session clientSession, Packet packet)` 中 `if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode))` **之前**（确保权威上行码 `0xB3CB` 不被 `p12_wire_schemas.tsv` 旧码过滤拦截）：

```java
    if (org.jfzr.expansion.l017.L017WorldBossProtocolRouter.tryHandleP12(context, clientSession, packet)) {
      return true;
    }
```

### 2.2 挂载到 `P4ReadOnlyQueries.java`

文件：`server-source/src/main/java/org/jfzr/feature/P4ReadOnlyQueries.java`  
位置：`handle(GameContext context, Session session, Packet packet)` 入口最顶部（`if (!SHAPES.containsKey(...))` **之前**，承接权威码 `0xB804`/`0xE45A` 及历史兼容码 `0xC356`/`0x4BB9`，且保持角色已选中校验）：

```java
    if (WearSync.selected(context, session)
        && org.jfzr.expansion.l017.L017WorldBossProtocolRouter.tryHandleReadOnlyQuery(context, session, packet)) {
      return true;
    }
```

## 3. 回滚说明

1. **零改代码热回滚（JVM 启动参数）**：启动服务端时追加 `-Djfzr.l017.router=false`，`L017WorldBossProtocolRouter.tryHandleP12` 与 `tryHandleReadOnlyQuery` 会立即返回 `false`，100% 退回既有 `P12WaveRouter` / `P4ReadOnlyQueries` 逻辑。
2. **源码彻底回滚**：撤销上述 2 处挂载调用即可完全解除接线；`org.jfzr.expansion.l017.*` 为独立包，不会影响其他模块编译或运行。

## 4. 接线后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/tc_l017 server-source/src/test/java/org/jfzr/expansion/L017ProtocolRoutingTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/tc_l017:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L017ProtocolRoutingTest
```

---

<!-- Merged PR #901 -->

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
