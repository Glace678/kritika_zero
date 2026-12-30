# L008 旁路反黑装备状态机与投票活性协调器次日接线清单

## 1. 路由拦截与事件监听（2 行接线）

1. 在 `PartyAndRankActivity.handlePartyAndRaid(...)` 委派 `RaidInstanceService.handlePacket(...)` 之前插入 1 行前置拦截（覆盖 `0x4701`/`0x7227`/`0x97F0`/`0x7CF9`/`0xD9CF`）：

```java
if (org.jfzr.expansion.l008.L008AntiKickPolicyEngine.tryIntercept(stateDao, characterId, clientSession, packet, overrides)) return;
```

2. 在服务端启动初始化（已持有共享 `P12WaveStateDao` 实例处）注册 1 行事件监听器，链式订阅 `LEFT`/`KICKED`/`DISBANDED`/`FAILED`：

```java
org.jfzr.expansion.l008.L008TimeoutAndVoteCoordinator.installEventListener(stateDao);
```

## 2. 上游战斗模块 Boss HP 与结算锁上报（可选 1 行回调）

- Boss 掉血回调（`hpRatioBps` 范围 `0..10000`，默认 `<= 3000` 即 30% 自动单向锁死反黑装备锁）：

```java
org.jfzr.expansion.l008.L008RaidGuardStore.updateBossHpRatio(stateDao, raidSerial, hpRatioBps, System.currentTimeMillis());
```

- 通关结算倒计时防飞人锁（可选）：

```java
org.jfzr.expansion.l008.L008RaidGuardStore.engageSettlementLock(stateDao, raidSerial, durationMs, System.currentTimeMillis());
```

- **降级兜底**：若上游战斗房间暂未接入 `updateBossHpRatio`，引擎会在 `l008_raid_guard_state` 无上报记录时自动按 `current_phase >= max_phases - 1` 触发最终阶段硬锁（`FINAL_PHASE`），确保残血/结算防飞人仍生效。

## 3. 回退与运行时调参

- **一键回退开关**（立即关闭 L008 拦截并回退至既有路径，不影响存量表可读性）：
  `-Djfzr.l008.antikick.enabled=false`
- **可选调参**：
  - `-Djfzr.l008.disconnectGraceMs=180000`（服务端强制下限 `>= 180_000L` ms，彻底忽略客户端 `thresholdMs`）
  - `-Djfzr.l008.minContribDamage=1000`（托管分账最低有效伤害阈值，过滤 1 伤害挂机号）
