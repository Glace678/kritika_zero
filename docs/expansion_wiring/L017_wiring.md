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
