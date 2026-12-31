# L024 特殊竞速、探索目录守卫与统一双路 Buff 闸门次日接线文档

## 1. 模块位置（独占包 `org.jfzr.expansion.l024`，零存量文件修改）

| 类 | 职责 |
|---|---|
| `L024SpecialTimeAttackConditionEvaluator` | 7 类 `SpecialTimeAttackCatalog.Mission` 运行时匹配与累计疲劳判定 |
| `L024SpecialTimeAttackStore` | 独占持久化表 `l024_special_time_attack_state`，绝不修改存量 `P12PreventLeavingTimeAttackStore` |
| `L024SpecialTimeAttackService` | 零信任 `0x15A9 -> 0x2B70` 单事务领奖闭环、条件 CAS 防重及可选事务提交后双路同步 `claimRewardAndSync` |
| `L024EffectPathPolicy` | 路径规范化与非玩家前缀（Boss/Monster/NPC/GM/Admin/Debug）策略 |
| `L024SafeExplorationCatalogScanner` | `toRealPath().startsWith(realRoot)` 根边界校验、符号链接拒绝与不可变玩家白名单扫描器 |
| `L024ExplorationEffectGuard` / `L024ExplorationEffectGuard_PR1064` | 角色探索词缀解锁态（`p14_exploration_unlock`, `unlocked = 1`）零信任只读守卫（失败关闭） |
| `L024ExplorationBuffPolicy` | 不可变服务端白名单与跨互斥组全局封顶目录；生产接线通过 `fromCatalogs(...)` 动态加载真实 `Rule.buffs()` 与 `ScanCatalog` |
| `L024ExplorationBuffGate` | **统一权威入口**：事务内写库 `l024_exploration_buff_state` + 按 `actorSerial` 分段加锁的 `CombatModifiers` / `BuffTickScheduler` 双路互斥槽、跨组全局封顶、持久化回放 `hydrateActiveBuffs` 与防泄漏 `evictScope` |
| `L024SpecialTimeAttackCodec` | S2C `0x2B70` 与 `0x2EB7` 逐字节编解码与 `Apple::DateTime` 微秒转换 |
| `L024RoleMissionSnapshotBuilder` | 组装 `RoleDynamicNativeCodec` 对齐的 `SpecialTimeAttackMission` 6 字段快照 |
| `L024TimeAttackExpiryScheduler` | 权威时钟定时过期扫描、C2S `0xE2DB` 幂等清算、`0x2EB7` 推送与 5 级 `Rule.next()` 轮转 |

---

## 2. 统一 L024 持久化与双路 Buff 闸门接线（生产严禁使用 `defaultPolicy()`）

### 2.1 启动期初始化（`GameContext` / `ServerListenerRun` 装配层）

使用真实目录工厂 `L024ExplorationBuffPolicy.fromCatalogs(...)` 合并 `SpecialTimeAttackCatalog.Rule.buffs()` 与 `L024SafeExplorationCatalogScanner.ScanCatalog`，构造单一权威 `L024ExplorationBuffGate`：

```java
L024SafeExplorationCatalogScanner.ScanCatalog scanCatalog =
    L024SafeExplorationCatalogScanner.scan(resourceRoot);

L024ExplorationBuffPolicy l024Policy = L024ExplorationBuffPolicy.fromCatalogs(
    stageReferences.missions().rules(),
    scanCatalog,
    configuredStatDeltasById, // 真实 buffId / effectPath 对应的服务端权威属性增量配置
    L024ExplorationBuffPolicy.DEFAULT_GLOBAL_STAT_CAPS);

L024ExplorationEffectGuard_PR1064 l024UnlockGuard = new L024ExplorationEffectGuard_PR1064();
L024ExplorationBuffGate l024BuffGate = new L024ExplorationBuffGate(
    l024Policy,
    l024UnlockGuard,
    L024ExplorationBuffGate.DEFAULT_MAX_ACTIVE_PER_GROUP,
    L024ExplorationBuffGate.DEFAULT_MAX_TOTAL_ACTIVE);

L024SpecialTimeAttackService l024TimeAttack =
    new L024SpecialTimeAttackService(stageReferences.missions(), l024BuffGate);
```

### 2.2 角色进图：解锁同步 + 持久化 Buff 双路回放

在角色进入副本房间时，同步 `p14_exploration_unlock` 解锁态并调用 `hydrateActiveBuffs(...)` 将 `l024_exploration_buff_state` 中未过期的真实词缀按剩余有效期与跨组全局封顶回放到双路战斗引擎：

```java
String scopeKey = "char:" + characterId + ":room:" + roomId;
long nowMs = System.currentTimeMillis();
long nowNanos = System.nanoTime();

try (Connection conn = database.open()) {
  l024UnlockGuard.syncFromCatalog(conn, characterId, zenithHub.explorationCatalog());
  l024BuffGate.hydrateActiveBuffs(
      conn,
      characterId,
      scopeKey,
      playerSerial,
      roomModifiers,
      buffTickScheduler,
      nowMs,
      nowNanos,
      TimeUnit.NANOSECONDS);
}
```

### 2.3 实时战斗双路施加（强制显式纳秒时基）

注意：`CombatModifiers` 在实时战斗房间（`StageProjectileContact`）使用 `System.nanoTime()`（`TimeUnit.NANOSECONDS`），而 `BuffTickScheduler` 使用毫秒时基（`System.currentTimeMillis()`）。所有写入 `CombatModifiers` 的公开入口均强制要求显式传入 `modifierNow` 与 `modifierClockUnit`，且内部使用 4 参 `CombatModifiers.put(..., until, now)` 与 `Long.MAX_VALUE - 1L` 封顶以杜绝永久 Buff 溢出：

```java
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

单路写入（均需显式时基）：
- `CombatModifiers` 单路：`l024BuffGate.applyToCombatModifiers(req, roomModifiers, nowNanos, TimeUnit.NANOSECONDS)`
- `BuffTickScheduler` 单路：`l024BuffGate.applyToBuffScheduler(req, buffTickScheduler)`

### 2.4 切区 / 退房 / 断线清理（同步清双路 + 零内存泄漏）

在 `StageCombatLoadout` 重置房间或角色离房时调用带 `CombatModifiers` 的 7 参 `evictScope(...)`，同步卸载 `BuffTickScheduler`、以 0 增量立即过期条目覆写 L024 槽位（绝不调用 `CombatModifiers.clear()`，不影响 `ChaosTower` 等其他系统）并彻底回收 `actorStates` 与 `scopeActors` 内存索引：

```java
l024BuffGate.evictScope(
    scopeKey,
    playerSerial,
    roomModifiers,
    buffTickScheduler,
    System.currentTimeMillis(),
    System.nanoTime(),
    TimeUnit.NANOSECONDS);
```

---

## 3. 特殊竞速 0x15A9 / 0xE2DB 与 7 类条件接入

### 3.1 `P12EventSessionService.handleWave5`（`PreventLeavingSystem` 分支）

```java
l024TimeAttack.handle(stateDao, characterId, clientSession, packet, overrides);
```

若领奖时角色已在副本房间内且需事务提交后立即生效，可调用 `l024TimeAttack.claimRewardAndSync(...)`（仅在 SQLite 事务提交成功后同步双路，回滚零污染）。

### 3.2 7 类任务触发源接入

在服务端对应权威业务完成回调处调用 `l024TimeAttack.recordMissionEvent(stateDao, characterId, timeAttackId, event)`：

- `START_STAGE`：`MissionEvent.startStage(roleLevel, stage, confirmedTab, nowMs)`
- `CLEAR_STAGE`：`MissionEvent.clearStage(roleLevel, stage, confirmedTab, fatigueDelta, nowMs)`
- `FATIGUE`：`MissionEvent.fatigue(roleLevel, fatigueDelta, nowMs)`
- `ENHANCE`：`MissionEvent.enhance(roleLevel, nowMs)`
- `MARKET`：`MissionEvent.market(roleLevel, nowMs)`
- `FISHING`：`MissionEvent.fishing(roleLevel, nowMs)`
- `AUTOHUNTING`：`MissionEvent.autoHunting(roleLevel, nowMs)`

---

## 4. `ZenithPillarHub` 探索目录只读守卫挂载

在 `server-source/src/main/java/org/jfzr/feature/zenith/ZenithPillarHub.java` 中延迟初始化 `L024ExplorationEffectGuard`：

```java
private volatile org.jfzr.expansion.l024.L024ExplorationEffectGuard l024ExplorationGuard;
public org.jfzr.expansion.l024.L024ExplorationEffectGuard l024ExplorationGuard() throws java.io.IOException {
  if (l024ExplorationGuard == null) {
    synchronized (this) {
      if (l024ExplorationGuard == null) {
        l024ExplorationGuard = org.jfzr.expansion.l024.L024ExplorationEffectGuard.scanAndCreate(this.resourceRoot);
      }
    }
  }
  return l024ExplorationGuard;
}
```

---

## 5. 全生命周期定时过期与登录动态体快照接线

### 5.1 启动与停机（`GameContext` / `ServerEntry`）

```java
L024SpecialTimeAttackStore l024Store = L024SpecialTimeAttackStore.sqlite(gameContext.database());
L024TimeAttackExpiryScheduler l024Scheduler =
    new L024TimeAttackExpiryScheduler(
        l024Store,
        gameContext.stageReferences().missions(),
        Clock.systemUTC(),
        (characterId, packet) -> gameContext.sendToCharacter(characterId, packet),
        characterId -> gameContext.onlineRoleLevel(characterId),
        () -> gameContext.onlineCharacterIds());
l024Scheduler.start(5_000L, 5_000L);
Runtime.getRuntime().addShutdownHook(new Thread(l024Scheduler::close, "l024-shutdown"));
```

### 5.2 登录动态体快照（`RoleSaveProjection.java:156`）

```java
L024RoleMissionSnapshotBuilder.applyToDynamicInfo(
    dynamicInfo,
    gameContext.l024TimeAttackStore(),
    (int) inputCharacter.id(),
    System.currentTimeMillis());
```

---

## 6. 安全不变量与验收命令

- **零信任原则**：所有 `maxStacks`、`maxDurationMs`、单属性增量与跨互斥组全局上限完全取自 `L024ExplorationBuffPolicy`。
- **锁序与防泄漏**：按 `actorSerial` 分段加锁，锁序固定为 `ActorBuffState -> CombatModifiers / BuffTickScheduler`，空槽位与 `evictScope` 同步回收 `actorStates` 与 `scopeActors`。
- **验收命令**：
  ```bash
  JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
  javac --release 21 -encoding UTF-8 \
    -cp "server-source/build/server.jar:app/lib/*" \
    -d server-source/build/test-classes \
    server-source/src/test/java/org/jfzr/expansion/L024ExplorationBuffGuardTest.java \
    server-source/src/test/java/org/jfzr/expansion/L024SpecialTimeAttackTest.java
  java -ea -Xmx256m \
    -cp "server-source/build/test-classes:server-source/build/server.jar:app/lib/*" \
    org.jfzr.expansion.L024ExplorationBuffGuardTest
  java -ea -Xmx256m \
    -cp "server-source/build/test-classes:server-source/build/server.jar:app/lib/*" \
    org.jfzr.expansion.L024SpecialTimeAttackTest
  ```
- **快速回滚**：全部变更封闭在 `org.jfzr.expansion.l024`、`L024*Test.java` 与本文档，且 `l024_exploration_buff_state` 表结构向后兼容；执行 `git revert <commit>` 并重跑 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 即可零数据迁移完整回滚。
