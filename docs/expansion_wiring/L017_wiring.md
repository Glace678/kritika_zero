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
