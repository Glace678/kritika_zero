# L025 平行迷宫零信任准入与组队原子扣费网关接线说明

## 1. 概述

本模块位于独占包 `org.jfzr.expansion.l025`，包含：

- `L025ParallelMazeEntryGuard`：单人与组队共用的平行迷宫零信任准入校验、持久化 `MaxClearStep` 读取与 `RandomSector_Enable` 豁免判定。
- `L025PartyMazeAtomicStarter`：组队全员 `setReady` 后的二次权威战力复核、单事务全队原子扣费（疲劳/金币/门票）与 `run_id` 路线/词缀锁。

## 2. 启动期 Schema 幂等初始化（必须在写事务外部）

在 `GameContext` 或服务端启动引导阶段（**禁止**置于 `WriteTxn` 内）调用一次：

```java
L025PartyMazeAtomicStarter.ensureSchema(ctx.database());
```

## 3. 挂载至 `PartyRuntimeService` 默认资格提供器

替换 `PartyRuntimeService.java:L243-L251` 中硬编码 `MemberMazeEligibility.UNLIMITED_STEP` 的默认提供器，改为从数据库读取持久化 `max_clear_step` 并计算服务端权威战力：

```java
private static Function<Session, MemberMazeEligibility> buildDefaultEligibility(GameContext ctx) {
  StageReferences.Maze maze = extractMaze(ctx);
  return org.jfzr.expansion.l025.L025ParallelMazeEntryGuard
      .createAuthoritativeEligibilityProvider(ctx, maze);
}
```

并在 `PartyRuntimeService.validateMazeEntryLocked`（`L922-L960`）中将 `if (maze == null) return null;` 的 fail-open 逻辑替换为调用 `L025ParallelMazeEntryGuard.verifyEntryStrict(...)`：

```java
int persistedMaxClear = L025ParallelMazeEntryGuard.readMaxClearStep(db, m.charId);
var decision = L025ParallelMazeEntryGuard.verifyEntryStrict(
    state.maze, p.stageId, parallelMazeStep, elig.combatPower(), persistedMaxClear);
if (!decision.allowed()) {
  return new ActionResult(
      Status.INVALID_STATE, 9, "MAZE_ENTRY_DENIED:" + decision.code(), p.snapshot());
}
```

## 4. 挂载至 `PartyRuntimeService.tryCompleteEnterWaitingLocked`

在 `PartyRuntimeService.java:L1189-L1229` 全员 `ready` 校验通过之后、调用 `state.dungeonSync.registerRunIfAbsent(...)` 之前，接入 `L025PartyMazeAtomicStarter` 执行二次权威战力复核与全队单事务原子扣费（注意：**不要**在持有 `synchronized(state)` 锁期间执行慢 SQL，应先在锁内切入 `LAUNCHING` 中间态或按项目锁边界约定在锁外完成原子事务后再注册运行态）：

```java
var starter = new org.jfzr.expansion.l025.L025PartyMazeAtomicStarter(ctx.database());
var req = new L025PartyMazeAtomicStarter.PartyStartRequest(
    launchSnap.partySerial(),
    launchSnap.stageId(),
    launchSnap.parallelMazeStep(),
    candidates);
var outcome = starter.tryStartAtomic(
    state.maze,
    req,
    charId -> L025ParallelMazeEntryGuard.resolveAuthoritativePower(
        ctx, state.findSessionByCharId((int) charId)));
if (!outcome.started()) {
  resetEnterWaitingLocked(p);
  return new EnterCompletion(p.snapshot(), null, pruned, leaderChanged, true);
}
// outcome.lockedRoute().runId() 与路线/词缀已原子落库，随后同步注册至 PartyDungeonSync
```

副本正常通关或中止时，回调：

```java
starter.updateRunLockStatus(runId, L025PartyMazeAtomicStarter.STATUS_COMPLETED);
// 或 STATUS_ABORTED
```

## 5. 挂载至单人入口 `DungeonEntry` 与 `RandomSector_Enable` 豁免

1. 在 `DungeonEntry.java:L125-L129` 替换仅豁免 `ChaosTower.ID` 的判断，防止加载 `ParallelMazeInfo.xml` 后合法平行迷宫被误判为 `BLOCK_STAGE`：

```java
var maze = gameContext.stageInfos().catalog().references().maze();
boolean blockRandom = org.jfzr.expansion.l025.L025ParallelMazeEntryGuard
    .shouldBlockRandomSectorStage(
        maze, stage.id(), inputResult.parallelMazeStep(), hasRandomSectors(gameContext, stage.id()));
if (blockRandom) {
  return reject(gameContext, clientSession, character, StageLicenseCodec.BLOCK_STAGE,
      "random-sector stage requires persisted route plan");
}
```

2. 在 `DungeonEntry.java:L409-L419` 的 `verifyMaze` 中切换为 `L025ParallelMazeEntryGuard.verifyEntryStrict(...)`：

```java
int persistedMaxClear = L025ParallelMazeEntryGuard.readMaxClearStep(
    game.database(), character.id());
var decision = L025ParallelMazeEntryGuard.verifyEntryStrict(
    maze, stageId, request.parallelMazeStep(), combatPower, persistedMaxClear);
return decision.toLegacyEntryCheck();
```

## 6. 必须保留的既有安全防线

接线时严禁移除或绕过以下既有防线：

- `DevEnvSystem`（`0x3BCE` / `0x0C98`）全量遥测丢弃防线，防止客户端注入作弊积分。
- 单人入场 `ENTRY_IN_PROGRESS` 并发锁，防止同一角色并发重入双倍发包。

## 7. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l025_test_classes \
  server-source/src/test/java/org/jfzr/expansion/l025/L025ParallelMazeEntryGuardTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l025_test_classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.l025.L025ParallelMazeEntryGuardTest
```
