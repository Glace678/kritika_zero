# L016 消耗型拾取令牌桶与权威坐标写入门控 — 次日接线手册

本文档记录 L016 扩展模块在主干解除写锁后的最小接线步骤（2 行核心接入 + 合法瞬移重置与登出清理挂点）。

## 1. `GameHandler.java#L423-L428`（权威坐标写入门控）

### 当前代码（漏洞点）
`GameHandler` 丢弃 `villagePositions.onMovementUplink(session, packet)` 的超速拒收与回滚结果，无条件调用 `P12CombatReports.recordVerifiedPositionSync` 将被拒坐标写回 `session.scenePosition`：

```java
    if (villagePositions != null) {
      villagePositions.onMovementUplink(session, packet);
    }
    if (opcode == org.jfzr.net.aoi.VillagePositionStream.OP_POSITION_SYNC && validDecode) {
      org.jfzr.feature.P12CombatReports.recordVerifiedPositionSync(session, pos, clientTs);
    }
```

### 次日接线（2 行替换）
在 `OP_POSITION_SYNC` 分支交由 `L016AuthoritativePositionGate.shared().dispatchAndCommit(...)` 统一执行移动上行与权威坐标门控提交（其余移动操作码仍走 `villagePositions.onMovementUplink`）：

```java
    if (opcode == org.jfzr.net.aoi.VillagePositionStream.OP_POSITION_SYNC && validDecode) {
      org.jfzr.expansion.l016.L016AuthoritativePositionGate.shared()
          .dispatchAndCommit(session, villagePositions, packet, pos, clientTs, System.currentTimeMillis());
    } else if (villagePositions != null) {
      villagePositions.onMovementUplink(session, packet);
    }
```

> 说明：`dispatchAndCommit` 在调用 `villagePositions.onMovementUplink(session, packet)` 后，通过比对 `session.scenePosition()` 与 `pos` 精准区分“单人副本合法放行（`fanout == 0`）”与“超速拒收触发 `rollbackToLastAccepted`”，并在内部叠加 `L016LootMotionTokenBucket` 校验；任一环节拒收均禁止调用 `recordVerifiedPositionSync` 并记录 FairPlay 风控摘要。

## 2. `MonsterLootSync.java#L351-L366`（拾取步进令牌桶校验）

### 当前代码（漏洞点）
`observePlayerPosition` 与 `isPickupMotionAuthorized` 调用 `isPlayerStepPlausible`，每帧无条件叠加 `450.0` 水平 / `300.0` 垂直突发距离，缺少消耗型令牌桶扣减：

```java
    synchronized (guard) {
      if (guard.lastPlayerPos != null
          && !isPlayerStepPlausible(guard.lastPlayerPos, guard.lastPlayerMs, candidate, nowMs)) {
        log.warn("[loot-position] Rejected player teleport observation char={} dist={}",
            session.characterId(), planarDistance(guard.lastPlayerPos, candidate));
        return;
      }
      guard.lastPlayerPos = candidate.clone();
      guard.lastPlayerMs = nowMs;
    }
```

### 次日接线（2 行委托）
1. 在 `MonsterLootSync.observePlayerPosition`（`#L351-L366`）中委托 `L016LootMotionTokenBucket.shared().verifyAndConsumeStep(...)`：

```java
    long sessionKey = org.jfzr.expansion.l016.L016LootMotionTokenBucket.sessionKeyOf(session);
    if (!org.jfzr.expansion.l016.L016LootMotionTokenBucket.shared().verifyAndConsumeStep(sessionKey, candidate, nowMs).accepted()) {
      log.warn("[loot-position] Rejected token-bucket player step char={}", session.characterId());
      return;
    }
```

2. 在 `MonsterLootSync.isPickupMotionAuthorized`（`#L409-L416`）中使用只读预览 `previewStep` 替代无令牌桶的 `isPlayerStepPlausible`：

```java
    long sessionKey = org.jfzr.expansion.l016.L016LootMotionTokenBucket.sessionKeyOf(session);
    if (!org.jfzr.expansion.l016.L016LootMotionTokenBucket.shared().previewStep(sessionKey, position, nowMs).accepted()) {
      return false;
    }
```

## 3. 合法换区 / 复活传送重置与登出会话清理挂点

### 3.1 换区、复活、服务端权威瞬移重置
在服务端执行合法传送门换区、切图、复活重置玩家坐标处（与 `VillagePositionStream.syncAuthoritativePosition` / `FairPlayReportBridge.recordWarp` 同挂点）调用：

```java
org.jfzr.expansion.l016.L016AuthoritativePositionGate.shared()
    .resetAuthoritativePosition(session, authoritativePos, System.currentTimeMillis());
```

### 3.2 登出 / 断线内存清理
在 `GameHandler.onDisconnect(Session session)`（`#L683-L703`）或 `cleanupOnlineModesOnDisconnect(Session session)`（`#L705-L724`）中调用，防止长期运行内存泄漏：

```java
org.jfzr.expansion.l016.L016AuthoritativePositionGate.shared()
    .clearSession(org.jfzr.expansion.l016.L016LootMotionTokenBucket.sessionKeyOf(session));
```

## 4. 接线后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# 运行 L016 回归与既有基线回归（MovementValidationIsolationTest / PhysicsAuthorityRegressionTest）
```
