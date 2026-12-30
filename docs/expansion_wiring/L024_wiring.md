# L024 双路探索 Buff 互斥组唯一槽与叠层硬上限闸门接线说明

## 1. 模块清单（独占包 `org.jfzr.expansion.l024`）

| 类 | 职责 |
|---|---|
| `L024ExplorationBuffPolicy` | 不可变服务端白名单、互斥组（`mutexGroup`）、权威 `maxStacks`、`maxDurationMs`、单属性/全局封顶目录及 Boss 专用 ID 阻断表 |
| `L024ExplorationEffectGuard` | 角色探索词缀解锁态缓存与 `ExplorationEffectCatalogService`（`p14_exploration_unlock`）只读同步守卫（失败关闭） |
| `L024ExplorationBuffGate` | 按 `scopeKey` 分段加锁的互斥组唯一槽索引，提供 `CombatModifiers` 与 `BuffTickScheduler` 双路安全施加及作用域清理 |

## 2. 推荐挂载入口（只读接入存量类）

### 2.1 启动期初始化（`ServerListenerRun` / `GameContext` 装配层）

```java
L024ExplorationBuffPolicy l024Policy = L024ExplorationBuffPolicy.defaultPolicy();
L024ExplorationEffectGuard l024UnlockGuard = new L024ExplorationEffectGuard();
L024ExplorationBuffGate l024BuffGate = new L024ExplorationBuffGate(l024Policy, l024UnlockGuard);
```

### 2.2 角色进图 / 探索解锁同步（只读调用 `ExplorationEffectCatalogService`）

在角色进入副本或完成探索节点写入 `p14_exploration_unlock` 后同步至守卫：

```java
try (Connection conn = database.openConnection()) {
  l024UnlockGuard.syncFromCatalog(conn, characterId, zenithHub.explorationCatalog());
}
```

### 2.3 双路安全施加（`StageCombatState` + `BuffTickScheduler`）

注意：`StageCombatState.modifiers`（`CombatModifiers`）在实时房间内采用 `System.nanoTime()` 纳秒时基，而 `BuffTickScheduler` 采用毫秒时基（`System.currentTimeMillis()`）。接线时使用带时基参数的 `applyDual` 重载，严格忽略客户端传入的任何 `source`、`maxStacks`、属性数值或持续时间：

```java
String scopeKey = "char:" + characterId + ":room:" + roomId;
long nowMs = System.currentTimeMillis();
long nowNanos = System.nanoTime();

L024ExplorationBuffGate.ActivationRequest req =
    new L024ExplorationBuffGate.ActivationRequest(
        scopeKey, characterId, playerSerial, playerSerial, requestedEffectId, nowMs);

L024ExplorationBuffGate.GateDecision decision =
    l024BuffGate.applyDual(req, roomModifiers, buffTickScheduler, nowNanos, TimeUnit.NANOSECONDS);

if (!decision.allowed()) {
  // 阻断原因：BOSS_ONLY_EFFECT / NOT_WHITELISTED / EXPLORATION_LOCKED / INVALID_REQUEST
  log.warn("[l024] Rejected exploration buff {} for char {}: {}",
      requestedEffectId, characterId, decision.rejectReason());
}
```

若仅需单路写入：
- `CombatModifiers` 单路：`l024BuffGate.applyToCombatModifiers(req, roomModifiers, nowNanos, TimeUnit.NANOSECONDS)`
  - 统一规范化来源键为 `l024:mutex:<mutexGroup>`，同互斥组自动覆写不累加。
- `BuffTickScheduler` 单路：`l024BuffGate.applyToBuffScheduler(req, buffTickScheduler)`
  - 自动 `detachById` 清除同 `mutexGroup` 旧 `buffId`，并以服务端权威 `BuffSpec` 调用 `applyBuff`。

### 2.4 切区 / 退房 / 断线清理

在 `StageCombatLoadout` 重置房间或角色离开副本时同步淘汰互斥槽位：

```java
l024BuffGate.evictScope(scopeKey, playerSerial, buffTickScheduler, System.currentTimeMillis());
```

## 3. 安全不变量与验证命令

- **零信任原则**：所有 `maxStacks`、`maxDurationMs`、单属性增量及上限完全取自 `L024ExplorationBuffPolicy`，彻底忽略客户端/外围消息数值。
- **并发单槽**：按 `scopeKey` 分段加锁，锁序固定为 `ScopeTable -> CombatModifiers / BuffTickScheduler`，无死锁且杜绝多线程并发激活产生竞态双槽。
- **本地验证**：
  ```bash
  JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
  javac --release 21 -encoding UTF-8 \
    -cp "server-source/build/server.jar:app/lib/*" \
    -d server-source/build/test-classes \
    server-source/src/test/java/org/jfzr/expansion/L024ExplorationBuffGuardTest.java
  java -Xmx256m \
    -cp "server-source/build/test-classes:server-source/build/server.jar:app/lib/*" \
    org.jfzr.expansion.L024ExplorationBuffGuardTest
  ```
