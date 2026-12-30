# L008 旁路反黑装备与投票活性协调器 — 次日 2 行接线清单

## 1. 概述
L008 模块完全位于独占包 `org.jfzr.expansion.l008`，不改动任何存量共享表结构。
上线接线仅需 **2 行核心注册**（外加 1 行可选 Boss 血量实时上报回调）。

## 2. 次日 2 行核心接线

### 接线 1：路由拦截（`PartyAndRankActivity.handlePartyAndRaid` / `P12WaveRouter` 调用 `RaidInstanceService.handlePacket` 之前）
```java
if (org.jfzr.expansion.l008.L008AntiKickPolicyEngine.tryIntercept(
    stateDao, characterId, clientSession, packet, overrides,
    notice -> context.sendPacket(clientSession, notice))) {
  return;
}
```
> 说明：当 `-Djfzr.l008.antikick.enabled=false` 时，`tryIntercept` 立即返回 `false` 并 100% 透传至存量 `RaidInstanceService.handlePacket`。
> 拦截覆盖 `0x4701`/`0x7227`（发起踢人）、`0x97F0`/`0x7CF9`（投票响应）与 `0xD9CF`（移除超时成员）。

### 接线 2：事件监听器挂载（服务启动阶段注册 `RaidInstanceService.setEventListener`）
```java
org.jfzr.pvp.RaidInstanceService.setEventListener(
    org.jfzr.expansion.l008.L008TimeoutAndVoteCoordinator.createEventListener(
        stateDao, org.jfzr.pvp.RaidInstanceService.eventListener()));
```
> 说明：订阅 `LEFT` / `KICKED` / `DISBANDED` / `FAILED` / `CLEARED` 事件，在目标离队或团本结束时原子清理 `raid_kick_vote`，在已投票成员离队时剔除幽灵票。

## 3. 上游战斗模块 Boss HP 上报（可选 1 行回调）

### 3.1 Boss 血量实时上报
在 Boss 掉血回调处插入：
```java
org.jfzr.expansion.l008.L008RaidGuardStore.updateBossHpRatio(
    stateDao, raidSerial, bossHpRatioBps, System.currentTimeMillis());
```
- `bossHpRatioBps`：万分比整数（`0..10000`，`3000` 表示 30% 血量）。
- 一旦降至 `<= 3000` bps，自动置位 `antikick_locked = 1` 且同场战斗不可逆解锁（仅在失败重开时由 `resetOnRaidRetry` 重置）。
- **降级兜底**：若战斗房间尚未接入上述上报，引擎自动按 `current_phase >= max_phases - 1` 触发最终阶段防踢硬锁。

### 3.2 通关结算窗口锁（可选）
```java
org.jfzr.expansion.l008.L008RaidGuardStore.engageSettlementLock(
    stateDao, raidSerial, 30_000L, System.currentTimeMillis());
```

### 3.3 贡献托管与反套利分账上限查询（可选）
```java
org.jfzr.expansion.l008.L008RaidGuardStore.LootCapQuote cap =
    org.jfzr.expansion.l008.L008RaidGuardStore.computeAntiArbitrageLootCap(
        stateDao, raidSerial, goldPool, diaPool,
        org.jfzr.expansion.l008.L008RaidGuardStore.configuredMinContribDamage());
```

## 4. 开关与紧急回退参数

| JVM 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l008.antikick.enabled` | `true` | 设为 `false` 立即关闭 L008 路由拦截，100% 回退至基线逻辑，且不影响存量表可读性。 |
| `-Djfzr.l008.disconnectGraceMs` | `180000` | `0xD9CF` 服务端强制断线宽限期（毫秒），下限硬钳制为 `>= 180_000L` ms，客户端传入值一律忽略。 |
| `-Djfzr.l008.minContribDamage` | `1000` | 托管分账有效贡献最低伤害阈值（过滤 1 伤害挂机号，呼应 `PROBE8`）。 |
