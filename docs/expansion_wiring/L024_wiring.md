# L024 特殊竞速规则引擎与 0x15A9 闭环处理器次日接线文档

## 1. 模块位置（独占包，零存量文件修改）

- `org.jfzr.expansion.l024.L024SpecialTimeAttackConditionEvaluator`：7 类 `SpecialTimeAttackCatalog.Mission` 运行时匹配与累计疲劳判定。
- `org.jfzr.expansion.l024.L024ExplorationBuffGate`：隐藏词缀 `Rule.buffs()` 白名单、等级上限与互斥组并发上限护栏（独占表 `l024_exploration_buff_state`）。
- `org.jfzr.expansion.l024.L024SpecialTimeAttackStore`：独占持久化表 `l024_special_time_attack_state`，绝不修改存量 `P12PreventLeavingTimeAttackStore`。
- `org.jfzr.expansion.l024.L024SpecialTimeAttackService`：零信任 `0x15A9 -> 0x2B70` 单事务领奖闭环与条件 CAS 防重。

## 2. 次日接线代码（2 行）

在 `server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java` 的 `handleWave5` 中替换 `"PreventLeavingSystem"` 分支（第 280-284 行）：

```java
L024SpecialTimeAttackService l024TimeAttack = new L024SpecialTimeAttackService(stageReferences.missions());
l024TimeAttack.handle(stateDao, characterId, clientSession, packet, overrides);
```

## 3. 7 类任务触发源接入说明

在服务端对应权威业务完成回调处调用 `l024TimeAttack.recordMissionEvent(stateDao, characterId, timeAttackId, event)`：

- `START_STAGE`：`MissionEvent.startStage(roleLevel, stage, confirmedTab, nowMs)`
- `CLEAR_STAGE`：`MissionEvent.clearStage(roleLevel, stage, confirmedTab, fatigueDelta, nowMs)`
- `FATIGUE`：`MissionEvent.fatigue(roleLevel, fatigueDelta, nowMs)`
- `ENHANCE`：`MissionEvent.enhance(roleLevel, nowMs)`
- `MARKET`：`MissionEvent.market(roleLevel, nowMs)`
- `FISHING`：`MissionEvent.fishing(roleLevel, nowMs)`
- `AUTOHUNTING`：`MissionEvent.autoHunting(roleLevel, nowMs)`

---

<!-- Merged from PR #1048 -->

# L024 探索目录零信任扫描器与解锁白名单门面 — 次日接线清单

## 1. 模块位置与只读契约
- 独占模块包：`server-source/src/main/java/org/jfzr/expansion/l024/`
  - `L024EffectPathPolicy`：路径规范化与非玩家前缀（Boss/Monster/NPC/GM/Admin/Debug）策略。
  - `L024SafeExplorationCatalogScanner`：`toRealPath().startsWith(realRoot)` 根边界校验、符号链接拒绝计数与不可变玩家白名单扫描器。
  - `L024ExplorationEffectGuard`：带 `characterId` 与只读 SQLite 连接的 `p14_exploration_unlock` (`unlocked = 1`) 零信任解析门面。
- 回归验证：`server-source/src/test/java/org/jfzr/expansion/L024ExplorationCatalogGuardTest.java`
- 不修改《疾风之刃》原版 `FALLBACK_EFFECT`（`Effect/Common/Zenith_SafeFallback_Aura.effectInfo`）及 `p14_exploration_unlock` 表结构。

## 2. 次日挂载至 `ZenithPillarHub` 的 2 行注册代码

在 `server-source/src/main/java/org/jfzr/feature/zenith/ZenithPillarHub.java` 中（参考 `explorationCatalog()` 延迟初始化区域，第 132–165 行）：

```java
private volatile org.jfzr.expansion.l024.L024ExplorationEffectGuard explorationEffectGuard;
public org.jfzr.expansion.l024.L024ExplorationEffectGuard explorationEffectGuard() { return explorationEffectGuard != null ? explorationEffectGuard : (explorationEffectGuard = initL024Guard()); }
```

> 说明：推荐在 `ZenithPillarHub` 的 `synchronized (this)` 预热块中调用 `org.jfzr.expansion.l024.L024ExplorationEffectGuard.scanAndCreate(this.resourceRoot)`（与 `ExplorationEffectCatalogService.scan(this.resourceRoot)` 同生命周期），并在读取路径统一通过 `hub.explorationEffectGuard().resolveForCharacter(readOnlyConn, characterId, entryKey, requestedRef)` 执行鉴权解析；若只需最小 2 行挂载，也可直接使用以下两行在 `explorationCatalog()` 激活后同步绑定：

```java
private volatile org.jfzr.expansion.l024.L024ExplorationEffectGuard l024ExplorationGuard;
public org.jfzr.expansion.l024.L024ExplorationEffectGuard l024ExplorationGuard() throws java.io.IOException { if (l024ExplorationGuard == null) { synchronized (this) { if (l024ExplorationGuard == null) l024ExplorationGuard = org.jfzr.expansion.l024.L024ExplorationEffectGuard.scanAndCreate(this.resourceRoot); } } return l024ExplorationGuard; }
```

## 3. 接线后验收检查
1. 编译服务端：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`（预期 0 错误）。
2. 运行 L024 回归测试：编译并执行 `org.jfzr.expansion.L024ExplorationCatalogGuardTest`。
3. 检查 `AdminControlPlane` `/api/view?view=zenith` 中 Pillar II 状态保持 `ACTIVE` 且日志无服务器绝对路径泄露。

## 4. 快速回滚方式
1. 从 `ZenithPillarHub.java` 删除上述 2 行字段与访问器方法（或 `git revert <wiring-commit>`）。
2. 将调用方切回只读 `hub.explorationCatalog().resolveEffectOrFallback(...)`。
3. 由于 L024 模块纯只读、无 DDL 变更且不修改原版资源文件，回滚无需任何数据库迁移或资源恢复，重新执行 `python3 server-source/build.py` 即可生效。

---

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

---

<!-- Merged from r4-wt-4 -->

# L024 特殊竞速规则引擎与 0x15A9 闭环处理器次日接线文档

## 1. 模块位置（独占包，零存量文件修改）

- `org.jfzr.expansion.l024.L024SpecialTimeAttackConditionEvaluator`：7 类 `SpecialTimeAttackCatalog.Mission` 运行时匹配与累计疲劳判定。
- `org.jfzr.expansion.l024.L024ExplorationBuffGate`：隐藏词缀 `Rule.buffs()` 白名单、等级上限与互斥组并发上限护栏（独占表 `l024_exploration_buff_state`）。
- `org.jfzr.expansion.l024.L024SpecialTimeAttackStore`：独占持久化表 `l024_special_time_attack_state`，绝不修改存量 `P12PreventLeavingTimeAttackStore`。
- `org.jfzr.expansion.l024.L024SpecialTimeAttackService`：零信任 `0x15A9 -> 0x2B70` 单事务领奖闭环与条件 CAS 防重。

## 2. 次日接线代码（2 行）

在 `server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java` 的 `handleWave5` 中替换 `"PreventLeavingSystem"` 分支（第 280-284 行）：

```java
L024SpecialTimeAttackService l024TimeAttack = new L024SpecialTimeAttackService(stageReferences.missions());
l024TimeAttack.handle(stateDao, characterId, clientSession, packet, overrides);
```

## 3. 7 类任务触发源接入说明

在服务端对应权威业务完成回调处调用 `l024TimeAttack.recordMissionEvent(stateDao, characterId, timeAttackId, event)`：

- `START_STAGE`：`MissionEvent.startStage(roleLevel, stage, confirmedTab, nowMs)`
- `CLEAR_STAGE`：`MissionEvent.clearStage(roleLevel, stage, confirmedTab, fatigueDelta, nowMs)`
- `FATIGUE`：`MissionEvent.fatigue(roleLevel, fatigueDelta, nowMs)`
- `ENHANCE`：`MissionEvent.enhance(roleLevel, nowMs)`
- `MARKET`：`MissionEvent.market(roleLevel, nowMs)`
- `FISHING`：`MissionEvent.fishing(roleLevel, nowMs)`
- `AUTOHUNTING`：`MissionEvent.autoHunting(roleLevel, nowMs)`

---

<!-- Merged from PR #1048 -->

# L024 探索目录零信任扫描器与解锁白名单门面 — 次日接线清单

## 1. 模块位置与只读契约
- 独占模块包：`server-source/src/main/java/org/jfzr/expansion/l024/`
  - `L024EffectPathPolicy`：路径规范化与非玩家前缀（Boss/Monster/NPC/GM/Admin/Debug）策略。
  - `L024SafeExplorationCatalogScanner`：`toRealPath().startsWith(realRoot)` 根边界校验、符号链接拒绝计数与不可变玩家白名单扫描器。
  - `L024ExplorationEffectGuard`：带 `characterId` 与只读 SQLite 连接的 `p14_exploration_unlock` (`unlocked = 1`) 零信任解析门面。
- 回归验证：`server-source/src/test/java/org/jfzr/expansion/L024ExplorationCatalogGuardTest.java`
- 不修改《疾风之刃》原版 `FALLBACK_EFFECT`（`Effect/Common/Zenith_SafeFallback_Aura.effectInfo`）及 `p14_exploration_unlock` 表结构。

## 2. 次日挂载至 `ZenithPillarHub` 的 2 行注册代码

在 `server-source/src/main/java/org/jfzr/feature/zenith/ZenithPillarHub.java` 中（参考 `explorationCatalog()` 延迟初始化区域，第 132–165 行）：

```java
private volatile org.jfzr.expansion.l024.L024ExplorationEffectGuard explorationEffectGuard;
public org.jfzr.expansion.l024.L024ExplorationEffectGuard explorationEffectGuard() { return explorationEffectGuard != null ? explorationEffectGuard : (explorationEffectGuard = initL024Guard()); }
```

> 说明：推荐在 `ZenithPillarHub` 的 `synchronized (this)` 预热块中调用 `org.jfzr.expansion.l024.L024ExplorationEffectGuard.scanAndCreate(this.resourceRoot)`（与 `ExplorationEffectCatalogService.scan(this.resourceRoot)` 同生命周期），并在读取路径统一通过 `hub.explorationEffectGuard().resolveForCharacter(readOnlyConn, characterId, entryKey, requestedRef)` 执行鉴权解析；若只需最小 2 行挂载，也可直接使用以下两行在 `explorationCatalog()` 激活后同步绑定：

```java
private volatile org.jfzr.expansion.l024.L024ExplorationEffectGuard l024ExplorationGuard;
public org.jfzr.expansion.l024.L024ExplorationEffectGuard l024ExplorationGuard() throws java.io.IOException { if (l024ExplorationGuard == null) { synchronized (this) { if (l024ExplorationGuard == null) l024ExplorationGuard = org.jfzr.expansion.l024.L024ExplorationEffectGuard.scanAndCreate(this.resourceRoot); } } return l024ExplorationGuard; }
```

## 3. 接线后验收检查
1. 编译服务端：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`（预期 0 错误）。
2. 运行 L024 回归测试：编译并执行 `org.jfzr.expansion.L024ExplorationCatalogGuardTest`。
3. 检查 `AdminControlPlane` `/api/view?view=zenith` 中 Pillar II 状态保持 `ACTIVE` 且日志无服务器绝对路径泄露。

## 4. 快速回滚方式
1. 从 `ZenithPillarHub.java` 删除上述 2 行字段与访问器方法（或 `git revert <wiring-commit>`）。
2. 将调用方切回只读 `hub.explorationCatalog().resolveEffectOrFallback(...)`。
3. 由于 L024 模块纯只读、无 DDL 变更且不修改原版资源文件，回滚无需任何数据库迁移或资源恢复，重新执行 `python3 server-source/build.py` 即可生效。

---

<!-- PR #1065 -->

# L024 特殊竞速全生命周期接线清单 (`PreventLeavingSystem`)

本文档列出次日将独占包 `org.jfzr.expansion.l024` 挂载到主干服务端的精确注册位置与代码片段。所有核心逻辑已在 `org.jfzr.expansion.l024` 独立实现并通过 `L024TimeAttackLifecycleTest` 验收。

## 1. 模块清单

| 类名 | 路径 | 职责 |
| --- | --- | --- |
| `L024SpecialTimeAttackCodec` | `org/jfzr/expansion/l024/L024SpecialTimeAttackCodec.java` | S2C `0x2B70` 与 `0x2EB7` 逐字节编解码与 `Apple::DateTime` 微秒转换 |
| `L024SpecialTimeAttackStore` | `org/jfzr/expansion/l024/L024SpecialTimeAttackStore.java` | 角色竞速状态原子缓存与独立表 `l024_special_time_attack_state` 持久化 |
| `L024RoleMissionSnapshotBuilder` | `org/jfzr/expansion/l024/L024RoleMissionSnapshotBuilder.java` | 组装 `RoleDynamicNativeCodec` 对齐的 `SpecialTimeAttackMission` 6 字段快照 |
| `L024TimeAttackExpiryScheduler` | `org/jfzr/expansion/l024/L024TimeAttackExpiryScheduler.java` | 权威时钟定时过期扫描、C2S `0xE2DB` 幂等清算、`0x2EB7` 推送与 5 级 `Rule.next()` 轮转 |

## 2. 服务端启动与停机接线 (`GameContext` / `ServerEntry`)

在 `GameContext` 初始化完成后创建并启动单例 `L024SpecialTimeAttackStore` 与 `L024TimeAttackExpiryScheduler`，停机钩子中调用 `scheduler.close()`：

```java
// 1. 初始化持久化存储（独立建表 l024_special_time_attack_state，不改动存量表）
L024SpecialTimeAttackStore l024Store = L024SpecialTimeAttackStore.sqlite(gameContext.database());

// 2. 构建权威时钟过期轮转器（复用 StageReferences 已加载的 SpecialTimeAttackCatalog）
L024TimeAttackExpiryScheduler l024Scheduler =
    new L024TimeAttackExpiryScheduler(
        l024Store,
        gameContext.stageReferences().missions(),
        Clock.systemUTC(),
        (characterId, packet) -> gameContext.sendToCharacter(characterId, packet),
        characterId -> gameContext.onlineRoleLevel(characterId),
        () -> gameContext.onlineCharacterIds());

// 3. 启动后台定时过期扫描（例如每 5 秒扫描一次在线角色）
l024Scheduler.start(5_000L, 5_000L);

// 4. 停机阶段优雅关闭（确保零线程泄漏）
Runtime.getRuntime().addShutdownHook(new Thread(l024Scheduler::close, "l024-shutdown"));
```

## 3. 登录角色动态体快照接线 (`RoleSaveProjection.java:156`)

在 `RoleSaveProjection` 读取 `RoleProtocolDefaults.dynamic()` 之后、交由 `RoleBusinessFrames` 调用 `RoleDynamicNativeCodec.encode(...)` 之前，填充 `SpecialTimeAttackMission` 6 字段快照：

```java
// 在 RoleSaveProjection 构建 DynamicInfo 时注入真实竞速快照
L024RoleMissionSnapshotBuilder.applyToDynamicInfo(
    dynamicInfo,
    gameContext.l024TimeAttackStore(),
    (int) inputCharacter.id(),
    System.currentTimeMillis());
```

## 4. C2S `0xE2DB` / `0x15A9` 路由与疲劳进度接线 (`P12EventSessionService.java:280-284`)

在 `P12EventSessionService` 的 `PreventLeavingSystem` 分支中：
- `0xE2DB (ExpireSpecialTimeAttack)` 交由 `l024Scheduler.handleClientExpire(characterId)` 执行幂等清算、推送 `0x2EB7` 并按 `Rule.next()` 轮转下轮窗口。
- `0x15A9 (RequestSpecialTimeAttackReward)` 沿用 `P12PreventLeavingTimeAttackService` 原子发奖后，调用 `l024Scheduler.markRewardClaimedAndRotate(characterId)` 推送 `0x2EB7` 并刷新下一档窗口。

```java
if ("PreventLeavingSystem".equals(systemName)) {
  if (opcode == P12EventSessionService.OP_PREVENT_LEAVING_EXPIRE) {
    gameContext.l024TimeAttackScheduler().handleClientExpire(characterId);
    return;
  }
  P12PreventLeavingTimeAttackService.handle(
      stateDao, characterId, clientSession, packet, overrides);
  if (Integer.valueOf(0).equals(overrides.get("Result"))) {
    gameContext.l024TimeAttackScheduler().markRewardClaimedAndRotate(characterId);
  }
  return;
}
```

副本消耗疲劳结算点（如关卡扣除疲劳后）同步调用：

```java
gameContext.l024TimeAttackScheduler().recordFatigueProgress(characterId, spentFatigueDelta);
```

## 5. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
java -ea -cp "server-source/build/classes:server-source/build/test-classes:server-source/src/main/resources:app/lib/*" \
  org.jfzr.expansion.L024TimeAttackLifecycleTest
```
