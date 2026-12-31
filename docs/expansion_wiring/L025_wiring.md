# L025 扩展模块统一接线清单（单一权威收口版）

本文档为 `org.jfzr.expansion.l025` 全部子模块接入主干的**唯一权威接线清单**，已基于最新 `main` 逐行核验所有目标文件路径、方法签名、变量来源、受检异常（`SQLException`）与行号，并彻底清除历史 PR（#1382/#1388/#1391/#1395/#1397/#1403/#1405）拼接造成的重复冲突与过时前提。

> **200 路零冲突写锁说明**：未挂载前，L025 全部生产代码严格隔离于 `server-source/src/main/java/org/jfzr/expansion/l025/`，全部单测统一位于 `server-source/src/test/java/org/jfzr/expansion/L025*Test.java`，对存量核心路径零侵入。接线时请忽略历史遗留的 `*_PR1403` 重复类，统一对接主类 `L025ParallelMazeRuntime` 与 `L025ParallelMazeStore`。

---

## 0. 启动期数据库 Schema 幂等初始化（事务外）

在服务端启动引导阶段、数据库就绪之后（**严禁**置于 `BEGIN IMMEDIATE` / `WriteTxn` 写事务内），依次执行一次幂等建表：

```java
try {
  L025PartyMazeAtomicStarter.ensureSchema(ctx.database());
  try (Connection conn = ctx.database().open()) {
    L025ParallelMazeStore.ensureSchema(conn);
    L025ChaosTowerRankService.ensureSchema(conn);
    L025ChaosFirstClearLedger.ensureSchema(conn);
  }
} catch (SQLException ex) {
  throw new IllegalStateException("Failed to initialize L025 schema", ex);
}
new L025ChaosHiddenFloorEngine().ensureSchema(ctx.database());
new L025TowerBuffPoolStore().ensureSchema(ctx.database());
```

共享运行时实例建议由 `GameContext`（或扩展注册器）持有单例：

```java
L025ParallelMazeRuntime l025MazeRuntime = new L025ParallelMazeRuntime();
L025ChaosHiddenFloorEngine l025HiddenFloorEngine = new L025ChaosHiddenFloorEngine();
L025TowerBuffPoolStore l025BuffPoolStore = new L025TowerBuffPoolStore();
L025SyncChaosTowerGuard l025SyncGuard = new L025SyncChaosTowerGuard();
```

---

## 1. 平行迷宫数学守卫（`L025MazeMathGuard`）

- **模块文件**：`server-source/src/main/java/org/jfzr/expansion/l025/L025MazeMathGuard.java`
- **单元测试**：`server-source/src/test/java/org/jfzr/expansion/L025MazeMathGuardTest.java`
- **主干前提同步**：`ParallelMazeRules.<init>`（`server-source/src/main/java/org/jfzr/world/stage/ParallelMazeRules.java:L40-L45`）已在构造期强制拒绝“可抽 Buff 档位（`buffChance > 0 && buffCount.maximum() > 0`）配空 `buffs` 池”的非法配置；因此无需在 `ParallelMazeRules.drawBuffs`（`L142-L152`）额外兜底，`L025MazeMathGuard.safeDrawGroup` 仅保留空参校验并直接委托 `rules.drawGroup(random)`，核心防溢出价值聚焦于 `saturatingAddPoints`。

### 1.1 `PartyDungeonSync.advanceMazeStage`（`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L416, L426`）

```java
// 引入：import org.jfzr.expansion.l025.L025MazeMathGuard;

// L416 替换 Math.min(rules.maximumPoints(), ms.confirmedPoints + gainedPoints)：
int nextPoints = L025MazeMathGuard.saturatingAddPoints(
    ms.confirmedPoints, gainedPoints, rules.maximumPoints());

// L426（可选统一委托）替换 rules.drawGroup(random)：
List<String> drawnBuffs = collectDrawnBuffs(L025MazeMathGuard.safeDrawGroup(rules, random));
```

### 1.2 `PartyDungeonSync.settleMazeRun`（`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L611`）

```java
// L611 替换 Math.min(rules.maximumPoints(), ms.confirmedPoints + clearBonus)：
ms.confirmedPoints = L025MazeMathGuard.saturatingAddPoints(
    ms.confirmedPoints, clearBonus, rules.maximumPoints());
```

---

## 2. 平行迷宫运行时与持久化（`L025ParallelMazeRuntime` / `L025ParallelMazeStore`）

- **模块文件**：
  - `server-source/src/main/java/org/jfzr/expansion/l025/L025ParallelMazeRuntime.java`
  - `server-source/src/main/java/org/jfzr/expansion/l025/L025ParallelMazeStore.java`
- **单元测试**：`server-source/src/test/java/org/jfzr/expansion/L025ParallelMazeRuntimeTest.java`
- **数据表**：`l025_parallel_maze_progress`、`l025_maze_run_settlement`、`l025_nightmare_progress`

### 2.1 入图路线绑定（严禁回退 `branchIndex` 为 `0`）

- **目标文件**：
  - `server-source/src/main/java/org/jfzr/world/stage/StageEntryResourceTxn.java:L72, L311-L337`（`L320`、`L327-L328`）
  - `server-source/src/main/java/org/jfzr/game/DungeonEntry.java:L40-L46, L150-L158`
  - `server-source/src/main/java/org/jfzr/handler/StageLifecycleRouter.java:L268-L287`
- **主干现状**：`StageEntryResourceTxn.consumeMazeCosts`（`L320, L327-L328`）已按 `int branchIndex = req.branchIndex();` 调用 `stageInfos.verifiedMazeBranch(conn, req.mazeCheck().verifiedStep(), branchIndex)` 并将结果封装至 `StageEntryResourceTxn.Outcome.mazeRoute()`（`L72`）。
- **接线方式**：
  1. **完整保留 `StageEntryResourceTxn.java:L320, L327-L328` 的 `branchIndex`（切勿改回 `0`）**。
  2. 在 `DungeonEntry.Consumption`（`L40-L46`）补充 `ParallelMazeRules.Route mazeRoute` 字段并透传 `outcome.mazeRoute()`。
  3. 在 `StageLifecycleRouter.deliverCommittedEntry`（`L274-L287`）于 `resetRunState(clientSession)` 分配新 `clientSession.dungeonRunId()` 之后绑定路线：
     ```java
     ParallelMazeRules.Route mazeRoute = accepted.consumption().mazeRoute();
     if (mazeRoute != null && clientSession.dungeonRunId() != null) {
       l025MazeRuntime.bindRoute(clientSession.dungeonRunId(), mazeRoute, System.nanoTime());
     }
     ```

### 2.2 过扇区推进与 `StageHashByParallelMaze`

- **目标文件**：`server-source/src/main/java/org/jfzr/game/StageBusinessFrames.java:L244-L263`（`L260-L261`）
- **接线方式**：当当前局存在已绑定的平行迷宫运行时快照时，推进积分与扇区并回填真实 `StageHashByParallelMaze`（积分必须来自已核验 XML 规则，禁止按物品名猜测）：

```java
// 在 StageBusinessFrames.changeSector (L244-L263) 中，于 NativeScalarCodec.encode 之前：
long mazeStageHash = 0L;
String runId = clientSession.dungeonRunId();
if (runId != null && l025MazeRuntime.getRunSnapshot(runId) != null) {
  L025ParallelMazeRuntime.AdvanceResult mazeAdvance =
      l025MazeRuntime.advanceSector(runId, gainedPoints, ThreadLocalRandom.current());
  mazeStageHash = mazeAdvance.stageHashByParallelMaze();
  // 若 mazeAdvance.routeKind() == L025ParallelMazeRuntime.SectorRouteKind.SECRET_BOSS，
  // 待秘境 Boss 房清场后调用 l025MazeRuntime.markSecretBossCleared(runId)。
}
// L260-L261 将 "StageHashByParallelMaze", 0L 替换为：
"StageHashByParallelMaze", mazeStageHash
```

### 2.3 通关原子结算（`AbilityPoint` / `IsParallelMazeTimeOver`）

- **目标文件**：
  - 单人结算：`server-source/src/main/java/org/jfzr/game/StageSettlementSync.java:L118-L167`（`L154-L155`）
  - 组队结算：`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L597-L625`
- **符号与异常修正**：`StageSettlementSync.publishClear` 未接收 `Connection` 且未声明 `throws SQLException`，必须显式从 `this.context.database().open()` 获取连接并捕获 `SQLException`：

```java
// 在 StageSettlementSync.publishClear (L118-L167) 构造 StageSettlementCodec.Clear 之前：
long abilityPointGranted = 0L;
boolean mazeTimeOver = false;
if (localRun.runId() != null && l025MazeRuntime.getRunSnapshot(localRun.runId()) != null) {
  try (Connection conn = this.context.database().open()) {
    L025ParallelMazeRuntime.SettlementResult mazeSettle =
        l025MazeRuntime.settleRunAtomic(
            conn, (int) currentCharacter.id(), localRun.runId(), true, System.nanoTime());
    abilityPointGranted = mazeSettle.abilityPointGranted();
    mazeTimeOver = mazeSettle.timedOut();
  } catch (SQLException ex) {
    LoggerFactory.getLogger(StageSettlementSync.class)
        .warn("[settlement] l025 maze settle failed char={} run={}: {}",
            currentCharacter.id(), localRun.runId(), ex.getMessage());
  }
}
// L154-L155 将 0L, false 替换为：
abilityPointGranted,
mazeTimeOver
```

> 组队模式下可在 `PartyDungeonSync.settleMazeRun`（`L597-L625`）锁外遍历参战成员调用同一 `settleRunAtomic`，由主键 `(character_id, run_id)` 保证单人/组队全链路幂等防重放。

### 2.4 登录态动态快照投影（`ParallelMazeInfos` & `NightmareStageSpecificInfo`）

- **目标文件**：`server-source/src/main/java/org/jfzr/protocol/RoleSaveProjection.java:L147-L220`（`L219` `return lookup2;` 之前）
- **线格式对齐**：`server-source/src/main/java/org/jfzr/protocol/RoleDynamicNativeCodec.java:L233-L237`、`L324-L334`
- **最小单行接线**（`dynamicValues` 已声明 `throws SQLException`，直接调用静态方法）：

```java
// RoleSaveProjection.java:L219（return lookup2; 之前）
lookup2.putAll(
    L025ParallelMazeStore.buildRoleDynamicOverrides(connection, (int) inputCharacter.id()));
```

---

## 3. 平行迷宫零信任准入与组队原子扣费（`L025ParallelMazeEntryGuard` / `L025PartyMazeAtomicStarter`）

- **模块文件**：
  - `server-source/src/main/java/org/jfzr/expansion/l025/L025ParallelMazeEntryGuard.java`
  - `server-source/src/main/java/org/jfzr/expansion/l025/L025PartyMazeAtomicStarter.java`
- **单元测试**：`server-source/src/test/java/org/jfzr/expansion/L025ParallelMazeEntryGuardTest.java`

### 3.1 `PartyRuntimeService` 零信任资格与 `validateMazeEntryLocked`

- **目标文件**：`server-source/src/main/java/org/jfzr/party/PartyRuntimeService.java`
  - 构造与上下文注入：`L120-L142`（建议在服务实例保存 `private final GameContext gameContext;` 以便读取 `Database` 与在线会话权威战力）
  - 默认资格提供器：`L400-L422`（主干已改为 `buildDefaultEligibility(GameContext ctx, PartyMazeProgressStore progressStore)`；残留的 `MemberMazeEligibility.UNLIMITED_STEP` 兜底位于 `resolveMemberEligibility` `L1699-L1706` 中的 `L1705`）
  - 入场校验：`validateMazeEntryLocked`（`L1636-L1676`）
- **接线方式（含 `SQLException` fail-closed 处理）**：
  1. 若统一切换至 L025 进度表，可在 `buildDefaultEligibility`（`L400-L407`）返回 `L025ParallelMazeEntryGuard.createAuthoritativeEligibilityProvider(ctx, extractMaze(ctx))`。
  2. 在 `validateMazeEntryLocked`（`L1636-L1676`）移除 `if (maze == null) return null;` 的 fail-open 逻辑，对每个成员捕获 `SQLException` 并严格 fail-closed：
     ```java
     // 需通过 PartyRuntimeService 保存的 GameContext 获取 Database（单测无 ctx 时视为 null -> fail-closed）
     Database db = this.gameContext == null ? null : this.gameContext.database();
     int persistedMaxClear;
     try {
       persistedMaxClear = L025ParallelMazeEntryGuard.readMaxClearStep(db, m.charId);
     } catch (SQLException ex) {
       log.warn("[party-maze] failed to read max_clear_step char={}: {}", m.charId, ex.getMessage());
       return new ActionResult(
           Status.INVALID_STATE, 9, "MAZE_ENTRY_DENIED:MAZE_PROGRESS_READ_FAILED", p.snapshot());
     }
     var decision = L025ParallelMazeEntryGuard.verifyEntryStrict(
         state.maze, p.stageId, parallelMazeStep, elig.combatPower(), persistedMaxClear);
     if (!decision.allowed()) {
       return new ActionResult(
           Status.INVALID_STATE, 9, "MAZE_ENTRY_DENIED:" + decision.code(), p.snapshot());
     }
     ```

### 3.2 `PartyRuntimeService.tryCompleteEnterWaitingLocked` 全队原子扣费与防重摇锁

- **目标文件**：`server-source/src/main/java/org/jfzr/party/PartyRuntimeService.java:L2102-L2160`（`L2137-L2138` 调用 `state.dungeonSync.registerRunIfAbsent(...)` 之前）
- **锁边界与异常处理**：**禁止**在持有 `synchronized (state)` 锁期间执行慢 SQL；应在锁内完成成员快照与 `candidates` 收集、切入启动中态后，在**锁外**执行 `tryStartAtomic`（显式捕获 `SQLException`），成功后再注册 `PartyDungeonSync`：

```java
// candidates 由锁内快照构建：
// List<L025PartyMazeAtomicStarter.MemberCandidate> candidates = launchSnap.members().stream()
//     .map(m -> new L025PartyMazeAtomicStarter.MemberCandidate(
//         m.charId(), m.name(), true, null, fatigueCost, LocalDate.now(ZoneOffset.ofHours(8))))
//     .toList();
L025PartyMazeAtomicStarter starter = new L025PartyMazeAtomicStarter(this.gameContext.database());
L025PartyMazeAtomicStarter.PartyStartRequest startReq =
    new L025PartyMazeAtomicStarter.PartyStartRequest(
        launchSnap.partySerial(),
        launchSnap.stageId(),
        launchSnap.parallelMazeStep(),
        candidates);
L025PartyMazeAtomicStarter.StartOutcome outcome;
try {
  outcome = starter.tryStartAtomic(
      state.maze,
      startReq,
      charId -> L025ParallelMazeEntryGuard.resolveAuthoritativePower(
          this.gameContext, state.findSessionByCharId((int) charId)));
} catch (SQLException ex) {
  log.warn("[party-maze] atomic start sql error party={}: {}", launchSnap.partySerial(), ex.getMessage());
  outcome = null;
}
if (outcome == null || !outcome.started()) {
  // 重新加锁回退 enterWaiting 状态并返回失败 EnterCompletion
}
// 副本结束或中止时（锁外）：
try {
  starter.updateRunLockStatus(runId, L025PartyMazeAtomicStarter.STATUS_COMPLETED); // 或 STATUS_ABORTED
} catch (SQLException ex) {
  log.warn("[party-maze] failed to update run lock status runId={}: {}", runId, ex.getMessage());
}
```

### 3.3 单人入口 `DungeonEntry` 与 `RandomSector_Enable` 豁免

- **目标文件**：`server-source/src/main/java/org/jfzr/game/DungeonEntry.java:L129-L133, L413-L423`
- **接线点 1（`L129-L133`）**：替换仅豁免 `ChaosTower.ID` 的判断，允许合法平行迷宫通过随机扇区检查：
  ```java
  var maze = gameContext.stageInfos().catalog().references().maze();
  boolean blockRandom = L025ParallelMazeEntryGuard.shouldBlockRandomSectorStage(
      maze, stage.id(), inputResult.parallelMazeStep(), hasRandomSectors(gameContext, stage.id()));
  if (blockRandom) {
    return reject(gameContext, clientSession, character, StageLicenseCodec.BLOCK_STAGE,
        "random-sector stage requires persisted route plan");
  }
  ```
- **接线点 2（`verifyMaze`，`L413-L423`）**：`verifyMaze` 未声明 `throws SQLException`，须捕获异常并 fail-closed 拒绝：
  ```java
  int persistedMaxClear;
  try {
    persistedMaxClear = L025ParallelMazeEntryGuard.readMaxClearStep(
        game.database(), character.id());
  } catch (SQLException ex) {
    log.warn("[dungeon-entry] maze progress read failed char={}: {}", character.id(), ex.getMessage());
    return new ParallelMazeRules.EntryCheck(
        false, "parallel maze progress unavailable", null, 0, 0, false);
  }
  var decision = L025ParallelMazeEntryGuard.verifyEntryStrict(
      maze, stageId, request.parallelMazeStep(), combatPower, persistedMaxClear);
  return decision.toLegacyEntryCheck();
  ```
- **必须保留的既有防线**：接线时严禁移除 `DevEnvSystem`（`0x3BCE` / `0x0C98`）遥测丢弃防线与 `StageLifecycleRouter.ENTRY_IN_PROGRESS` 并发入场锁。

---

## 4. 混沌之塔选档与入塔双轨硬校验（`L025ChaosTowerDifficultyGate`）

- **模块文件**：`server-source/src/main/java/org/jfzr/expansion/l025/L025ChaosTowerDifficultyGate.java`
- **单元测试**：`server-source/src/test/java/org/jfzr/expansion/L025ChaosTowerDifficultyGateTest.java`
- **主干前提同步**：`StageLifecycleRouter.buildChaosTowerPrebuilder`（`L211-L228`）在当前 `main` 已升级为 5 参 `ChaosTower.create(...)`；本次接线将其进一步收口至 `L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry` 并补齐会话难度同步。

### 4.1 `StageLifecycleRouter` 入塔预构建与会话难度同步

- **目标文件**：`server-source/src/main/java/org/jfzr/handler/StageLifecycleRouter.java:L195, L211-L228, L465`
- **接线方式**：
  1. 将 `buildChaosTowerPrebuilder`（`L211-L228`）内的 `ChaosTower.create(...)` 替换为 `L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(...)`：
     ```java
     // StageLifecycleRouter.java:L220-L227
     return () ->
         preparedTower[0] =
             org.jfzr.expansion.l025.L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(
                 game.ctx.database(),
                 Path.of(game.ctx.config().effectiveResourceRoot()),
                 clientSession.characterId(),
                 request.difficulty(),
                 ThreadLocalRandom.current());
     ```
     > `DungeonEntry.runBeforeDebit`（`DungeonEntry.java:L201-L214`）已捕获 `IllegalArgumentException | IllegalStateException`，抛出时会在扣费前自动阻断建房。
  2. 在 `prepareStageEntry`（`StageLifecycleRouter.java:L465`）同步解析后的真实混沌之塔难度到会话：
     ```java
     // StageLifecycleRouter.java:L465 替换 clientSession.dungeonDifficulty(request.difficulty());
     if (route != null) {
       org.jfzr.expansion.l025.L025ChaosTowerDifficultyGate.syncSessionDifficulty(clientSession, route);
     } else {
       clientSession.dungeonDifficulty(request.difficulty());
     }
     ```

### 4.2 `StageLobbyStateStore` 选档统一复核（`0x2438`）

- **目标文件**：`server-source/src/main/java/org/jfzr/feature/StageLobbyStateStore.java:L993-L1028`
- **接线方式**：保留 `L995` 对畸形短包（`packet.bodyLength() < 4`）的静默拦截后，将档位与解锁上限校验委派至：

```java
var verdict = org.jfzr.expansion.l025.L025ChaosTowerDifficultyGate.validateSelection(
    dao.database(), characterId, difficulty);
if (!verdict.allowed()) {
  return;
}
```

---

## 5. 混沌之塔分难度排行榜（`L025ChaosTowerRankService`）

- **模块文件**：`server-source/src/main/java/org/jfzr/expansion/l025/L025ChaosTowerRankService.java`
- **单元测试**：`server-source/src/test/java/org/jfzr/expansion/L025ChaosTowerRankServiceTest.java`
- **数据表**：`l025_chaos_tower_rank`（主键 `(difficulty, character_id)`，合法难度 `{4, 109, 1009}`）

### 5.1 `TowerSettlement.prepare` 终层结算回写排行榜

- **目标文件**：`server-source/src/main/java/org/jfzr/combat/TowerSettlement.java:L34-L76`（在 `L74-L75` `prepareTransaction(...)` 成功提交之后）
- **符号修正**：`Session` 无 `playerName()` 或 `classType()` 方法；须通过 `ctx.characters().findById(owner)` 获取 `CharacterDao.Character`，使用 `character.name()` 与 `character.classId()`：

```java
// TowerSettlement.java:L76 之前（prepareTransaction(...) 提交成功后追加）：
CharacterDao.Character character = ctx.characters().findById(owner);
String playerName = character == null ? "" : character.name();
int classType = character == null ? 0 : character.classId();
long score = metrics == null ? 0L : Math.max(0L, metrics.score());
L025ChaosTowerRankService.recordClearAtomic(
    new P12WaveStateDao(db),
    clearedTier,
    owner,
    playerName,
    classType,
    Math.max(1, level),
    L025ChaosTowerRankService.MAX_CLEAR_FLOOR,
    (int) Math.min(Integer.MAX_VALUE, score),
    elapsed,
    elapsed > 0L ? (score * 1000L) / Math.max(1000L, elapsed) : 0L);
```

### 5.2 `RankingPersistenceService` `0x5E0B` / `0x86CA` 查询委派

- **目标文件**：`server-source/src/main/java/org/jfzr/pvp/RankingPersistenceService.java:L766-L769`
- **最小单行替换**：

```java
// RankingPersistenceService.java:L766-L769
if (op == OP_CHAOS_TOP100 || op == OP_CHAOS_MY) {
  L025ChaosTowerRankService.fillChaosTowerOverrides(
      dao, characterId, op, packet.body(), overrides);
  return;
}
```

---

## 6. 混沌之塔分难度首通宝箱与里程碑原子账本（`L025ChaosFirstClearLedger`）

- **模块文件**：
  - `server-source/src/main/java/org/jfzr/expansion/l025/L025ChaosFirstClearLedger.java`
  - `server-source/src/main/java/org/jfzr/expansion/l025/L025RewardGrantHelper.java`
- **单元测试**：`server-source/src/test/java/org/jfzr/expansion/L025ChaosFirstClearLedgerTest.java`
- **数据表**：`l025_chaos_difficulty_progress`、`l025_chaos_first_clear_claim`

### 6.1 `TowerSettlement` 同事务写入分难度通关层数

- **目标文件**：`server-source/src/main/java/org/jfzr/combat/TowerSettlement.java:L88-L121, L123-L154`
- **接线方式**：
  1. 在 `prepareTransaction`（`L100-L103`）执行 `tx.execute("BEGIN IMMEDIATE")` 之前调用 `L025ChaosFirstClearLedger.ensureSchema(connection);`（或依赖第 0 节启动建表）。
  2. 将 `clearedTier` 透传至 `prepareTransaction` / `persistEarnedRun`，并在 `persistEarnedRun`（`L148-L149`）中 `advanceDifficultyUnlock(...)` 之后、`tx.execute("COMMIT")` 之前调用：
     ```java
     L025ChaosFirstClearLedger.recordClearedFloorInTx(
         connection, owner, clearedTier, L025ChaosTowerRankService.MAX_CLEAR_FLOOR,
         System.currentTimeMillis());
     ```

### 6.2 `StageVisitRequests` 混沌之塔首通领奖分支路由

- **目标文件**：`server-source/src/main/java/org/jfzr/feature/StageVisitRequests.java:L252-L257`
- **接线方式**：在 `opcode == OP_REQUEST_GRADED_REWARD` 分支中，当目标关卡为 `ChaosTower.ID` 且解析出合法难度 `{4, 109, 1009}` 时，路由至 `L025ChaosFirstClearLedger.claimFirstClearAtomic(stateDao, characterId, difficulty, requestedFloor, rewardId, itemId, itemCount, expGranted)`；纯竞技场请求保持原 `StageGradedRewardStore.handleGradedReward(...)` 不变。

### 6.3 `RoleSaveProjection` 与 `StageRankingStore` 登录快照及主动查询回填

- **目标文件**：
  - `server-source/src/main/java/org/jfzr/protocol/RoleSaveProjection.java:L147-L220`（`L219` 之前；`"ArenaStageSpecificInfo"` 由 `RoleProtocolDefaults.java:L269` 初始化）
  - `server-source/src/main/java/org/jfzr/feature/StageRankingStore.java:L391-L405`（`handleArenaInfo`）
- **接线示例（`RoleSaveProjection.dynamicValues`，纯只读不触发建表）**：

```java
int activeChaosDifficulty = L025ChaosTowerRankService.DEFAULT_DIFFICULTY;
L025ChaosFirstClearLedger.SectorProjection projection =
    L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(
        connection, (int) inputCharacter.id(), activeChaosDifficulty);
@SuppressWarnings("unchecked")
Map<String, Object> existingArena =
    (Map<String, Object>) lookup2.get("ArenaStageSpecificInfo");
Map<String, Object> arenaInfo =
    existingArena == null ? new LinkedHashMap<>() : new LinkedHashMap<>(existingArena);
arenaInfo.putAll(projection.toArenaStageSpecificInfoMap());
lookup2.put("ArenaStageSpecificInfo", arenaInfo);
```

---

## 7. 混沌之塔隐藏楼层、持久化 Buff 池与同步帧守卫

- **模块文件**：
  - `server-source/src/main/java/org/jfzr/expansion/l025/L025ChaosHiddenFloorEngine.java`
  - `server-source/src/main/java/org/jfzr/expansion/l025/L025TowerBuffPoolStore.java`
  - `server-source/src/main/java/org/jfzr/expansion/l025/L025TowerBuffCatalogLoader.java`
  - `server-source/src/main/java/org/jfzr/expansion/l025/L025SyncChaosTowerGuard.java`
- **单元测试**：`server-source/src/test/java/org/jfzr/expansion/L025HiddenFloorAndBuffPoolTest.java`
- **数据表**：`l025_tower_buff_pool`、`l025_hidden_floor_settlement`
- **主干前提同步**：当前 `main` 已通过 `StageTowerSession.checkTowerClear`（`L85-L89` `if (current.last())`）与 `ChaosTower.claimClearSync()`（`ChaosTower.java:L136, L157`）修复了第 20 层双发 `SYNC_CLEAR` 问题；`L025SyncChaosTowerGuard` 接线价值聚焦于以真实 `Season`/`BossType`/`Players` 替换 `ChaosTowerPlanFiles.buildSyncPacket`（`L187-L210`）中的占位值并提供按 `(run_id, floor, change_type)` 维度的额外幂等守卫。

### 7.1 进图包真实词缀/特殊房字段

- **目标文件**：`server-source/src/main/java/org/jfzr/combat/ChaosTower.java:L212-L235`（`L220` `IntrusionType`、`L222` `SpecialType`、`L224` `AffixLevel`）
- **接线方式**：在 `ChaosTower.start(...)` 构建开局包前调用 `l025HiddenFloorEngine.evaluate(runCtx, L025ChaosHiddenFloorEngine.PlanSummary.fromPlan(plan))`，将返回的 `decision.intrusionType()`、`decision.specialType()`、`decision.affixLevel()` 写入对应字段。

### 7.2 `0x82C2` 随机祝福候选池锁定与防断线重摇

- **目标文件**：
  - `server-source/src/main/java/org/jfzr/combat/TowerBuffs.java:L53-L57`
  - `server-source/src/main/java/org/jfzr/protocol/StageTowerSession.java:L48-L54`（`claimTowerBuff`）
- **接线方式**：
  1. 用 `L025TowerBuffPoolStore.loadCatalog(resourceRoot)` 替代 `TowerBuffs.java:L53-L57` 对 `ConditionFunc` / `StartTime` 的静默丢弃。
  2. 收到 `0x82C2` 时先调 `l025BuffPoolStore.drawOrLoadPool(db, charId, runId, floor, 3, catalog)` 锁定候选池，选定后调 `l025BuffPoolStore.claimBuff(db, charId, runId, floor, requestedBuffId, catalog, room.modifiers, System.nanoTime())`，仅在 `result.accepted()` 时下发真实 `result.claimedBuffId()` 并同步 `SYNC_BUFF`。

### 7.3 `0x73D2 (SyncChaosTower)` 真实字段构建与隐藏 Boss 幂等结算

- **目标文件**：
  - `server-source/src/main/java/org/jfzr/protocol/StageTowerSession.java:L68-L92`（`checkTowerClear`）
  - `server-source/src/main/java/org/jfzr/combat/ChaosTower.java:L152-L161`（`prepareSettlement`）
  - `server-source/src/main/java/org/jfzr/combat/ChaosTowerPlanFiles.java:L187-L210`（`buildSyncPacket`，`L196` `Season=1L`、`L197` `BossType=0L`、`L204` `Players=List.of()`）
  - `server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java:L608-L627`（`settleOnOwner`，`L618`）
- **接线方式**：
  1. 将 `0x73D2` 发送统一经由 `l025SyncGuard.emitIfAllowed(clientSession, syncContext)`，填充真实 `season`、`decision.bossType()` 与 `L025SyncChaosTowerGuard.collectOnlinePlayers(partySessions)`；本局收尾时调用 `l025SyncGuard.clearRun(runId)`。
  2. 隐藏 Boss 房清场后调用 `l025HiddenFloorEngine.settleHiddenBossReward(db, charId, runId, decision, difficulty, grants)` 原子幂等落盘。
- **协议表兼容说明**：`server-source/src/main/resources/native_structured_schema.xml:L12` 中 `SyncChaosTower.Info.Players` 的值类型 `Apple::ChaosTowerPlayerInfo`（writer `014cc470`）当前标记为 `kind="unsupported"`，`L025SyncChaosTowerGuard` 在 `SyncContext.players()` 完整保留真实在线队伍列表，wire 编码时暂传 `List.of()` 以确保编解码稳定。

---

## 8. 统一验证命令与外部回归说明

### 8.1 构建与 L025 全部 7 个独占单测

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

mkdir -p /tmp/l025-test-classes
javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l025-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L025*.java

for cls in \
  org.jfzr.expansion.L025MazeMathGuardTest \
  org.jfzr.expansion.L025ParallelMazeRuntimeTest \
  org.jfzr.expansion.L025ParallelMazeEntryGuardTest \
  org.jfzr.expansion.L025ChaosTowerDifficultyGateTest \
  org.jfzr.expansion.L025ChaosTowerRankServiceTest \
  org.jfzr.expansion.L025ChaosFirstClearLedgerTest \
  org.jfzr.expansion.L025HiddenFloorAndBuffPoolTest; do
  LC_ALL=C.UTF-8 java -Xmx1g \
    -cp "/tmp/l025-test-classes:server-source/build/server.jar:app/lib/*" \
    "$cls"
done
```

### 8.2 外部既有回归说明

- `StageRankingHardeningRegression` 与 `LoopG12StageRankingEventRegression` 在当前基线中的失败系 **R4 外部回归**，与 `org.jfzr.expansion.l025`（主干零侵入）无关；L025 验收以 `server-source/build.py` 0 错误及上述 7 个 `org.jfzr.expansion.L025*Test` 100% 通过为准。

### 8.3 瞬时回滚路径

- 未挂载接线前：仅删除 `server-source/src/main/java/org/jfzr/expansion/l025/`、`server-source/src/test/java/org/jfzr/expansion/L025*Test.java` 与本文件即可零副作用回退。
- 挂载接线后：逐节还原对应核心文件的单行委托即可恢复既有行为，不影响存量表数据。
