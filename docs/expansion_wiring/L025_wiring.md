# L025 Expansion Wiring Guide: 迷宫积分饱和累加与空 Buff 池边界守卫

本扩展位于零冲突包 `org.jfzr.expansion.l025.L025MazeMathGuard`，不直接修改核心文件。次日合并接线时按以下单行替换即可完成接入。

## 1. `PartyDungeonSync.java` 积分饱和累加接线

引入：

```java
import org.jfzr.expansion.l025.L025MazeMathGuard;
```

### 1.1 `advanceMazeStage` (`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L376`)

原代码：

```java
int nextPoints = Math.min(rules.maximumPoints(), ms.confirmedPoints + gainedPoints);
```

替换为：

```java
int nextPoints = L025MazeMathGuard.saturatingAddPoints(ms.confirmedPoints, gainedPoints, rules.maximumPoints());
```

### 1.2 `settleMazeRun` (`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L490`)

原代码：

```java
ms.confirmedPoints = Math.min(rules.maximumPoints(), ms.confirmedPoints + clearBonus);
```

替换为：

```java
ms.confirmedPoints = L025MazeMathGuard.saturatingAddPoints(ms.confirmedPoints, clearBonus, rules.maximumPoints());
```

## 2. 空 Buff 池安全抽取接线

### 2.1 调用侧单行替换（推荐，`PartyDungeonSync.java:L386`）

原代码：

```java
List<String> drawnBuffs = collectDrawnBuffs(rules.drawGroup(random));
```

替换为：

```java
List<String> drawnBuffs = collectDrawnBuffs(L025MazeMathGuard.safeDrawGroup(rules, random));
```

### 2.2 规则内部守卫（`server-source/src/main/java/org/jfzr/world/stage/ParallelMazeRules.java:L130`）

若需在 `ParallelMazeRules.drawBuffs` 内部直接兜底，可在 `L130` 顶部条件补充 `buffs.isEmpty()`：

```java
if (buffs.isEmpty() || rank.buffChance() <= 0 || random.nextDouble() >= rank.buffChance()) {
  return List.of();
}
```

## 3. 验证命令

```bash
cd server-source
JAVA_TOOL_OPTIONS=-Xmx2g python3 build.py
javac --release 21 -encoding UTF-8 -cp build/server.jar -d build/test-classes \
  src/test/java/org/jfzr/expansion/L025MazeMathGuardTest.java
java -Xmx256m -cp build/test-classes:build/server.jar org.jfzr.expansion.L025MazeMathGuardTest
```

---

<!-- Merged from PR #1382 -->

# L025 Parallel Maze Runtime & Store 最小接线指南

本文件记录 `org.jfzr.expansion.l025`（`L025ParallelMazeRuntime` 与 `L025ParallelMazeStore`）接入既有服务端主干的 **4 处最小单行接线点**。  
按零冲突独占路径规范，本次交付不直接修改以下既有核心文件；合入主干时仅需在对应位置补齐下述单行委托。

---

## 1. 入图绑定（Route 持久化绑定）

- **目标文件**：`server-source/src/main/java/org/jfzr/world/stage/StageEntryResourceTxn.java:L250-L252`
- **现状问题**：`stageInfos.verifiedMazeBranch(conn, req.mazeCheck().verifiedStep(), 0);` 返回的 `ParallelMazeRules.Route` 被直接丢弃。
- **最小单行接线**：
  ```java
  ParallelMazeRules.Route route = stageInfos.verifiedMazeBranch(conn, req.mazeCheck().verifiedStep(), 0);
  l025MazeRuntime.bindRoute(runId, route, System.nanoTime());
  ```

---

## 2. 过扇区推进（积分累加、秘境彩蛋房路由与非零 StageHash）

- **目标文件**：`server-source/src/main/java/org/jfzr/game/StageBusinessFrames.java:L260-L261`
- **现状问题**：`changeSector` 中 `"StageHashByParallelMaze"` 硬编码为 `0L`，未推进迷宫扇区状态。
- **最小单行接线**：
  ```java
  var mazeAdvance = l025MazeRuntime.advanceSector(clientSession.dungeonRunId(), gainedPoints, random);
  // 将 Map.of(..., "StageHashByParallelMaze", 0L) 替换为：
  "StageHashByParallelMaze", mazeAdvance.stageHashByParallelMaze()
  ```

---

## 3. 通关结算（单事务幂等发奖、AbilityPoint 与超时标记）

- **目标文件**：
  - 单人结算：`server-source/src/main/java/org/jfzr/game/StageSettlementSync.java:L154-L155`
  - 组队结算：`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L476-L505`
- **现状问题**：`StageSettlementSync` 将 `abilityPoint` 硬编码为 `0L`、`mazeTimeOver` 硬编码为 `false`；`PartyDungeonSync.settleMazeRun` 纯内存无落盘且无防重放幂等保护。
- **最小单行接线**：
  ```java
  var mazeSettle = l025MazeRuntime.settleRunAtomic(conn, (int) currentCharacter.id(), localRun.runId(), true, System.nanoTime());
  // 将 StageSettlementCodec.Clear 末两参 0L, false 替换为：
  (long) mazeSettle.abilityPointGranted(), mazeSettle.timedOut()
  ```
  *(组队模式下在 `PartyDungeonSync.settleMazeRun` 对每个参战成员调用同一 `settleRunAtomic`，由 `l025_maze_run_settlement(character_id, run_id)` 主键保证单人/组队全链路 100% 幂等。)*

---

## 4. 登录快照（ParallelMazeInfos 与 NightmareStageSpecificInfo 还原）

- **目标文件**：`server-source/src/main/java/org/jfzr/protocol/RoleSaveProjection.java:L209-L210`
- **现状问题**：`dynamicValues(...)` 返回前未回填 `ParallelMazeInfos` 与 `NightmareStageSpecificInfo`，导致客户端始终读到空列表与默认 `-1`。
- **最小单行接线**：
  ```java
  lookup2.putAll(L025ParallelMazeStore.buildRoleDynamicOverrides(connection, (int) inputCharacter.id()));
  ```
  *(输出结构严格对齐 `RoleDynamicNativeCodec.java:L233-L237` 与 `L324-L334`，可直接通过 `RoleDynamicNativeCodec.encode` 序列化。)*

---

<!-- Merged from PR #1388 -->

# L025 混沌之塔选档与入塔双轨硬校验接线指南

## 1. 模块位置与职责

- 独占实现：`server-source/src/main/java/org/jfzr/expansion/l025/L025ChaosTowerDifficultyGate.java`
- 单元测试：`server-source/src/test/java/org/jfzr/expansion/L025ChaosTowerDifficultyGateTest.java`
- 核心职责：
  - 统一 `0x2438` 选档复核（`validateSelection`）与 `0xD20F` 入塔解析授权（`resolveAndAuthorizeEntry`）。
  - 缺 `ChaosTowerInfo_CN.xml` 时选档白名单采用《疾风之刃》原版 `{4, 109, 1009}`（消除 `[1..10]` 漂移），入塔严格 fail-closed 拒绝。
  - 入塔强制核验 `p12_progression_state.chaos_tower_max_difficulty` 并调用 5 参 `ChaosTower.create(db, resourceRoot, characterId, resolvedDifficulty, rng)`。
  - 通过 `syncSessionDifficulty(clientSession, preparedTower)` 将解析后的真实难度同步至 `clientSession.dungeonDifficulty`，保证后续 `SyncChaosTower (0x73D2)` 与 `StageSettlementSync` / `TowerSettlement` 难度严格一致。

## 2. 最小 2 行挂载接线（次日一键挂载）

### 接线点 A：`StageLifecycleRouter.java`（入塔预构建与会话难度同步）

1. 在 `handleStartStage`（`StageLifecycleRouter.java:L198`）将 `clientSession` 传入 `buildChaosTowerPrebuilder`，并将 `buildChaosTowerPrebuilder`（`StageLifecycleRouter.java:L214-L227`）的 4 参 `ChaosTower.create` 替换为委派 `L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry`：

```java
// StageLifecycleRouter.java:L198
Runnable beforeDebit = buildChaosTowerPrebuilder(game, clientSession, request, preparedTower);

// StageLifecycleRouter.java:L214-L227
private static Runnable buildChaosTowerPrebuilder(
    GameHandler game,
    Session clientSession,
    StartStagePacket.Result request,
    org.jfzr.combat.ChaosTower[] preparedTower) {
  if (request == null
      || request.handle() != org.jfzr.protocol.ItemHash.of(org.jfzr.combat.ChaosTower.ID)) {
    return null;
  }
  return () ->
      preparedTower[0] =
          org.jfzr.expansion.l025.L025ChaosTowerDifficultyGate.resolveAndAuthorizeEntry(
              game.ctx.database(),
              Path.of(game.ctx.config().effectiveResourceRoot()),
              clientSession.characterId(),
              request.difficulty(),
              ThreadLocalRandom.current());
}
```

> 注：`DungeonEntry.runBeforeDebit` 已捕获 `IllegalArgumentException | IllegalStateException` 并在扣费前拒绝入塔，因此 `resolveAndAuthorizeEntry` 抛出异常时会自动阻断建房、不扣资源、不写 `p12_progression_state`。

2. 在 `prepareStageEntry`（`StageLifecycleRouter.java:L451`）同步解析后的真实混沌之塔难度到会话：

```java
// StageLifecycleRouter.java:L451
if (route != null) {
  org.jfzr.expansion.l025.L025ChaosTowerDifficultyGate.syncSessionDifficulty(clientSession, route);
} else {
  clientSession.dungeonDifficulty(request.difficulty());
}
```

### 接线点 B（可选统一选档）：`StageLobbyStateStore.java`（`0x2438` 选档复核）

保留 `StageLobbyStateStore.handleSelectChaosDifficulty`（`StageLobbyStateStore.java:L617-L646`）对畸形短包（`packet.bodyLength() < 4`）的静默拦截后，可将档位与解锁上限校验委派至：

```java
var verdict =
    org.jfzr.expansion.l025.L025ChaosTowerDifficultyGate.validateSelection(
        dao.database(), characterId, difficulty);
if (!verdict.allowed()) {
  return;
}
```

## 3. 挂载前/后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
mkdir -p /tmp/l025-test-classes
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" -d /tmp/l025-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L025ChaosTowerDifficultyGateTest.java \
  server-source/src/test/java/org/jfzr/combat/ChaosTowerDifficultyBuffSyncRegression.java
java -Xmx1g -cp "/tmp/l025-test-classes:server-source/build/classes:app/lib/*" org.jfzr.expansion.L025ChaosTowerDifficultyGateTest
java -Xmx1g -cp "/tmp/l025-test-classes:server-source/build/classes:app/lib/*" org.jfzr.combat.ChaosTowerDifficultyBuffSyncRegression
```

## 4. 瞬时回滚路径

- 未挂载接线前：仅新增 `org.jfzr.expansion.l025` 包与测试文件，对存量路径零影响。
- 挂载接线后如遇异常：
  1. 将 `StageLifecycleRouter.buildChaosTowerPrebuilder` 恢复为原 4 参 `ChaosTower.create(...)` 调用；
  2. 将 `StageLifecycleRouter.prepareStageEntry:L451` 恢复为 `clientSession.dungeonDifficulty(request.difficulty())`；
  3. （如已接接线点 B）恢复 `StageLobbyStateStore.handleSelectChaosDifficulty` 原内联判断。

---

<!-- Merged from PR #1391 -->

# L025 分难度混沌之塔排行榜最小接线指南

## 1. 目标与隔离边界

- 独立实现位于 `server-source/src/main/java/org/jfzr/expansion/l025/L025ChaosTowerRankService.java`。
- 独立数据表：`l025_chaos_tower_rank`，主键 `PRIMARY KEY (difficulty, character_id)`，包含列：
  `difficulty`, `character_id`, `clear_floor`, `score_point`, `clear_time_ms`, `dps`, `level`, `class_type`, `player_name`, `updated_at`。
- 合法难度枚举：`{4, 109, 1009}`（缺省回退 `4`），层数防伪边界 `1 <= clearFloor <= 20`，通关耗时防伪边界 `1000 <= clearTimeMs <= 86_400_000`，同难度仅优胜成绩覆盖（`clear_floor DESC -> score_point DESC -> clear_time_ms ASC -> dps DESC`）。
- 严格零修改 `StageRankingStore.java`、`TowerSettlement.java`、`StageG12LifecycleBridge.java`、`RankingPersistenceService.java`，保持既有 `BOARD_ARENA` 与 `StageRankingHardeningRegression`（337 断言）100% 不变。

## 2. 两处最小单行委派接线

### 接线点 ①：混沌之塔终层结算回写排行榜

- 目标文件：`server-source/src/main/java/org/jfzr/combat/TowerSettlement.java`
- 目标位置：`TowerSettlement.prepare(...)`（`L74-L76`，在 `prepareTransaction(...)` 成功提交之后）
- 单行委派示例：

```java
// 在 TowerSettlement.prepare(...) 的 prepareTransaction(...) 提交成功后追加：
L025ChaosTowerRankService.recordClearAtomic(
    new P12WaveStateDao(db),
    clearedTier,
    owner,
    clientSession.playerName(),
    clientSession.classType(),
    Math.max(1, level),
    L025ChaosTowerRankService.MAX_CLEAR_FLOOR,
    metrics == null ? 0 : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, metrics.score())),
    elapsed,
    elapsed > 0L && metrics != null ? (metrics.score() * 1000L) / Math.max(1000L, elapsed) : 0L);
```

> 说明：`recordClearAtomic` 内部经 `P12WaveStateDao.runAtomic(true, ...)` 执行原子优胜写入，自动拦截非法难度、越界层数与亚秒耗时（`< 1000ms`），不会污染原结算事务，也不会把混沌之塔写入 `BOARD_ARENA`。

### 接线点 ②：`0x5E0B` / `0x86CA` 排行榜查询委派

- 目标文件：`server-source/src/main/java/org/jfzr/pvp/RankingPersistenceService.java`
- 目标位置：`RankingPersistenceService.handlePacket(...)`（`L582-L585`）
- 替换原 `fillChaosTowerOverrides(dao, characterId, op, overrides);` 为单行委派：

```java
if (op == OP_CHAOS_TOP100 || op == OP_CHAOS_MY) {
  L025ChaosTowerRankService.fillChaosTowerOverrides(
      dao, characterId, op, packet.body(), overrides);
  return;
}
```

> 说明：`fillChaosTowerOverrides` 安全解析可选小端参数 `(difficulty @ 0, page @ 4, pageSize @ 8)`，对缺省/截断/非法难度安全回退至难度 `4`，裁剪 `page >= 1` 与 `1 <= pageSize <= 100`，复用 `StageRankingStore.encodeChaosTowerEntry` 线格式输出 `Ranks`（`0x5E0B`）/`Rank`（`0x86CA`）及 `Result = 0`，空库时严格只读且不报错。

## 3. 验证入口

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" \
  -d /tmp/test-classes \
  server-source/src/test/java/org/jfzr/expansion/l025/L025ChaosTowerRankServiceTest.java \
  server-source/src/test/java/StageRankingHardeningRegression.java
java -Xmx2g -cp "/tmp/test-classes:server-source/build/classes:app/lib/*" \
  org.jfzr.expansion.l025.L025ChaosTowerRankServiceTest
java -Xmx2g -cp "/tmp/test-classes:server-source/build/classes:app/lib/*" \
  StageRankingHardeningRegression
```

---

<!-- Merged from PR #1395 -->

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

---

<!-- Merged from PR #1397 -->

# L025 混沌之塔分难度首通宝箱与里程碑原子账本挂载指南

## 1. 设计背景与隔离边界

- **独占包路径**：`org.jfzr.expansion.l025`（`L025ChaosFirstClearLedger`、`L025RewardGrantHelper`）。
- **独立数据表**：
  - `l025_chaos_difficulty_progress(character_id, difficulty, cleared_floor, updated_at)`，复合主键 `(character_id, difficulty)`。
  - `l025_chaos_first_clear_claim(character_id, difficulty, floor, reward_id, claimed_at)`，复合主键 `(character_id, difficulty, floor)`。
- **合法难度集合**：`{4, 109, 1009}`（对应 `ChaosTowerInfo_CN.xml` 三档合法混沌之塔难度）。
- **兼容性保障**：不改动既有 `g12_graded_reward_claim`、`g12_graded_stage_progress` 与 `ARENA_GRADED` 竞技场语义，`StageGradedRewardAtomicityRegression` 与 `StageRankingHardeningRegression` 保持 100% 兼容。

---

## 2. 挂载点清单

### 挂载点 A：`TowerSettlement`（终层/过层写入分难度进度）

- **目标文件**：`server-source/src/main/java/org/jfzr/combat/TowerSettlement.java`
- **挂载位置**：`persistEarnedRun(...)` 内 `advanceDifficultyUnlock(connection, owner, nextUnlockedDifficulty)` 之后、`tx.execute("COMMIT")` 之前（`BEGIN IMMEDIATE` 事务内）。
- **前置建表**：在 `prepareTransaction(...)` 进入 `BEGIN IMMEDIATE` 之前，确保已调用 `L025ChaosFirstClearLedger.ensureSchema(connection)`（或在服务端启动建表阶段执行），避免业务回滚波及 DDL。
- **调用示例**：
  ```java
  // clearedTier 为当前通关的混沌之塔难度档位（4 / 109 / 1009），clearedFloor 为当前结算楼层号
  L025ChaosFirstClearLedger.recordClearedFloorInTx(
      connection, owner, clearedTier, clearedFloor, System.currentTimeMillis());
  ```
- **事务不变量**：与 `stage_settlement_run`、`p12_progression_state` 处于同一 SQLite `BEGIN IMMEDIATE` 事务，单调递增 `cleared_floor = MAX(cleared_floor, excluded.cleared_floor)`。

### 挂载点 B：`StageVisitRequests`（混沌之塔首通领奖分支路由）

- **目标文件**：`server-source/src/main/java/org/jfzr/feature/StageVisitRequests.java`
- **挂载位置**：`handleStageMisc(...)` 中 `opcode == OP_REQUEST_GRADED_REWARD` 分支。
- **路由条件**：当请求 `stageId` 或当前会话关卡属于混沌之塔（如 `ChaosTower.ID` 或包含 `CHAOS` / `TOWER` 且解析出合法难度档位 `{4, 109, 1009}`）时，路由至 `L025ChaosFirstClearLedger.claimFirstClearAtomic(...)`；纯竞技场请求继续沿用 `StageGradedRewardStore.handleGradedReward(...)`。
- **调用示例**：
  ```java
  L025ChaosFirstClearLedger.ClaimResult result =
      L025ChaosFirstClearLedger.claimFirstClearAtomic(
          stateDao,
          characterId,
          difficulty,
          requestedFloor,
          rewardId,
          itemId,
          itemCount,
          expGranted);
  ```
- **事务不变量**：
  - 建表在业务事务外提交，业务领奖全部收束于单次 `dao.runAtomic(true, conn -> ...)`（`BEGIN IMMEDIATE`）。
  - 严禁回退读取 `BOARD_ARENA` 进度；任一校验失败（非法难度、未通关楼层、重复领奖、`ItemInfo` 缺失、背包满或超持有上限）整单回滚，无事务外状态更新窗口。
  - 经验幂等键固定为 `"l025:chaos_first:" + difficulty + ":" + floor`。

### 挂载点 C：`RoleSaveProjection` 与 `StageRankingStore`（登录态快照与主动查询回填）

- **目标文件**：
  - `server-source/src/main/java/org/jfzr/protocol/RoleSaveProjection.java`（`dynamicValues(...)`，L146-L211）
  - `server-source/src/main/java/org/jfzr/feature/StageRankingStore.java`（`handleArenaInfo(...)`，L332-L345）
- **调用示例（登录态只读回填）**：
  ```java
  L025ChaosFirstClearLedger.SectorProjection projection =
      L025ChaosFirstClearLedger.projectArenaAndTowerSectorState(
          connection, (int) inputCharacter.id(), activeChaosDifficulty);
  Map<String, Object> arenaInfo =
      new LinkedHashMap<>((Map<String, Object>) lookup2.get("ArenaStageSpecificInfo"));
  arenaInfo.putAll(projection.toArenaStageSpecificInfoMap());
  lookup2.put("ArenaStageSpecificInfo", arenaInfo);
  ```
- **投影语义**：
  - `OneTimeRewardSector` 与 `OneTimeRewardSectorWhenStarted` 精确反映**从第 1 层起的连续已领边界**（`contiguousClaimedFloor`），不再误用 `MAX(reward_tier)` 覆盖未领前序楼层。
  - `claimedBitmapLow64` 与 `claimedFloors` 精确记录跳领集合，供界面高亮已领/未领宝箱并在重登与主动查询间保持 100% 一致。
  - `projectArenaAndTowerSectorState` 全程只读，缺表时安全返回默认零值投影，不触发写锁或建表。

---

## 3. 验证入口

- 单元测试与并发压测：`server-source/src/test/java/L025ChaosFirstClearLedgerTest.java`
- 既有分级奖励兼容回归：`server-source/src/test/java/StageGradedRewardAtomicityRegression.java`
- 既有排位加固兼容回归：`server-source/src/test/java/StageRankingHardeningRegression.java`

---

<!-- Merged from PR #1405 -->

# L025 混沌之塔隐藏楼层、持久化 Buff 池与同步帧去重挂载指南

## 1. 模块清单（零冲突独占包 `org.jfzr.expansion.l025`）

| 文件 | 职责 | 持久化表 |
| --- | --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l025/L025ChaosHiddenFloorEngine.java` | 隐藏楼层/秘境 Boss 彩蛋判定器与秘境掉落原子幂等落盘 | `l025_hidden_floor_settlement` |
| `server-source/src/main/java/org/jfzr/expansion/l025/L025TowerBuffPoolStore.java` | 按层锁定 SQLite 候选祝福池与单次领取校验 | `l025_tower_buff_pool` |
| `server-source/src/main/java/org/jfzr/expansion/l025/L025TowerBuffCatalogLoader.java` | Buff 配置 XML 安全解析、脚本/延迟型 Buff 显式白名单映射与结构化记录 | 无（只读 XML） |
| `server-source/src/main/java/org/jfzr/expansion/l025/L025SyncChaosTowerGuard.java` | `0x73D2 (SyncChaosTower)` 按 `(run_id, floor, change_type)` 去重守卫与真实运行时字段构建 | 内存有界映射（按 `run_id` 回收） |

> 本次交付严格遵守零冲突独占路径，未修改 `ChaosTower.java`、`ChaosTowerPlanFiles.java`、`TowerBuffs.java`、`StageTowerSession.java` 或任何既有核心文件。

---

## 2. 数据库初始化挂载点

在服务端启动完成数据库就绪后（事务外、幂等调用）：

```java
new L025ChaosHiddenFloorEngine().ensureSchema(db);
new L025TowerBuffPoolStore().ensureSchema(db);
```

对应表结构：
- `l025_tower_buff_pool(character_id, run_id, floor, candidate_buff_ids, claimed_buff_id, updated_at)`，主键 `(character_id, run_id, floor)`。
- `l025_hidden_floor_settlement(character_id, run_id, difficulty, boss_type, special_type, affix_level, reward_table_id, reward_payload, settled_at)`，主键 `(character_id, run_id)`。

---

## 3. 核心挂载点清单

### 挂载点 A：进图包真实词缀/特殊房字段（`ChaosTower.java:L173-L187`）
- **现状**：`ChaosTower.start(...)` 将 `IntrusionType`、`SpecialType`、`AffixLevel` 硬编码为 `0L`。
- **接入方式**：在构建 `36249` 开局包前调用 `L025ChaosHiddenFloorEngine.evaluate(runCtx, planSummary)`，将返回的 `decision.intrusionType()`、`decision.specialType()`、`decision.affixLevel()` 填入对应字段；保持原版 20 层基础倍率与第 5/10/15/19 层里程碑节点不变。

### 挂载点 B：`0x82C2` 随机祝福候选池锁定与防断线重摇（`TowerBuffs.java:L54-L92, L120-L144` & `StageTowerSession.java:L45-L51`）
- **现状**：`TowerBuffs` 静默丢弃 `ConditionFunc` 非空或 `StartTime != 0` 的 Buff 且未持久化候选池；`StageTowerSession.claimTowerBuff` 仅发计数不回传具体 Buff ID。
- **接入方式**：
  1. 启动/加载阶段调用 `L025TowerBuffPoolStore.loadCatalog(resourceRoot)` 替代静默过滤，脚本型 Buff 按白名单显式映射、延迟型 Buff 保留延迟元数据、未知脚本记录至 `recordedUnsupported()`。
  2. 收到 `0x82C2` 时：
     - 首次请求调用 `buffPoolStore.drawOrLoadPool(db, charId, runId, floor, 3, catalog)` 锁定候选池并下发 `candidateBuffIds`。
     - 玩家选定后调用 `buffPoolStore.claimBuff(db, charId, runId, floor, requestedBuffId, catalog, room.modifiers, System.nanoTime())`，仅当 `result.accepted()` 时下发真实 `result.claimedBuffId()` 并通过 `L025SyncChaosTowerGuard` 发送 `SYNC_BUFF`。

### 挂载点 C：第 20 层 `0x73D2 (SYNC_CLEAR)` 去重与真实字段填充（`StageTowerSession.java:L65-L88`、`ChaosTower.java:L108-L115`、`ChaosTowerPlanFiles.java:L133-L141`、`CombatActionRouter.java:L510-L519`）
- **现状**：`StageTowerSession.checkTowerClear:L82` 下发第 1 次 `SYNC_CLEAR`，随后 `CombatActionRouter.settleOnOwner:L513` 调用 `ChaosTower.prepareSettlement:L113` 再次下发第 2 次 `SYNC_CLEAR`；且 `Season=1L`、`BossType=0L`、`Players=List.of()` 为硬编码占位。
- **接入方式**：
  1. 两处发送 `0x73D2` 统一经由共享的 `L025SyncChaosTowerGuard.emitIfAllowed(clientSession, syncContext)` 发出。
  2. `syncContext` 填充真实运行时 `season`、`decision.bossType()` 与 `L025SyncChaosTowerGuard.collectOnlinePlayers(partySessions)`。
  3. 同一 `(run_id, 20, SYNC_CLEAR)` 仅首次生效，第二次调用返回 `DUPLICATE_SUPPRESSED` 不再写通道；本局退出/结算收尾时调用 `syncGuard.clearRun(runId)` 释放去重键。
  4. 当 `decision.hiddenTriggered()` 为真且隐藏 Boss 房清场后，调用 `hiddenFloorEngine.settleHiddenBossReward(db, charId, runId, decision, difficulty, grants)` 原子幂等落盘彩蛋掉落。

> **协议表兼容说明**：当前 `server-source/src/main/resources/native_structured_schema.xml:L12` 中 `SyncChaosTower.Info.Players` 的值类型 `Apple::ChaosTowerPlayerInfo`（writer `014cc470`）标记为 `kind="unsupported"`。`L025SyncChaosTowerGuard` 在 `SyncContext.players()` 完整保留真实在线队伍列表，并在 wire 编码时对 `Players` 暂传 `List.of()` 以确保 `NativeStructuredCodec` 编解码稳定；待后续导出 `014cc470` 结构定义后，直接将 `SyncContext.players()` 映射写入 `info.put("Players", ...)` 即可。

---

## 4. 验证与回滚

- **构建验证**：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
- **新增单测**：`org.jfzr.expansion.l025.L025HiddenFloorAndBuffPoolTest`
- **回归验证**：`org.jfzr.combat.ChaosTowerDifficultyBuffSyncRegression`
- **回滚方式**：删除 `server-source/src/main/java/org/jfzr/expansion/l025/`、`server-source/src/test/java/org/jfzr/expansion/l025/` 与本文件即可零副作用回退。

---

<!-- Merged PR #1403 -->

# L025 Parallel Maze Runtime & Persistence — 最小单行接线说明

本文档标明 `org.jfzr.expansion.l025`（`L025ParallelMazeStore` / `L025ParallelMazeRuntime`）挂载至既有生产链路时的 4 处最小单行接线点。
当前 PR 严格遵守独占包约束，未改动下列任何核心文件；合并集成阶段按以下 4 处单行接线即可完成全链路闭环。

## 共享实例建议

在 `GameContext`（或集中扩展注册器）持有单例：

```java
L025ParallelMazeStore l025Store = new L025ParallelMazeStore();
L025ParallelMazeRuntime l025MazeRuntime = new L025ParallelMazeRuntime(l025Store);
```

---

## 1. 入图路线绑定（Stage Entry）

- **目标文件**：`server-source/src/main/java/org/jfzr/world/stage/StageEntryResourceTxn.java:L250-L252`
- **现状问题**：调用 `stageInfos.verifiedMazeBranch(conn, req.mazeCheck().verifiedStep(), 0)` 后直接丢弃返回的 `ParallelMazeRules.Route`。
- **最小单行接线**：

```java
ParallelMazeRules.Route route = stageInfos.verifiedMazeBranch(conn, req.mazeCheck().verifiedStep(), 0);
l025MazeRuntime.bindRun(runId, (int) req.characterId(), route, System.nanoTime());
```

---

## 2. 过扇区推进与 `StageHashByParallelMaze`（Sector Transition）

- **目标文件**：
  - `server-source/src/main/java/org/jfzr/game/StageBusinessFrames.java:L260-L261`
  - （组队同步参考：`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L362-L405`）
- **现状问题**：`StageBusinessFrames.changeSector` 硬编码 `"StageHashByParallelMaze", 0L`，未推进迷宫积分或切换秘境 Boss / 终局 Boss 扇区。
- **最小单行接线**：

```java
// 过扇区积分与路由推进（使用 XML 核验的 Rank.points()，禁止按物品名猜测积分）：
L025ParallelMazeRuntime.AdvanceResult adv = l025MazeRuntime.advanceSectorByRank(clientSession.dungeonRunId(), clearedRank, random);
// StageBusinessFrames.java:L260-L261 将 0L 替换为真实迷宫关卡哈希：
"StageHashByParallelMaze", l025MazeRuntime.stageHashByParallelMaze(clientSession.dungeonRunId())
```

若 `adv.sectorType() == L025ParallelMazeRuntime.SectorType.SECRET_BOSS` 且秘境 Boss 击杀完成，记录彩蛋通关标记：

```java
l025MazeRuntime.markSecretBossCleared(clientSession.dungeonRunId());
```

---

## 3. 通关原子结算与 `AbilityPoint` / `IsParallelMazeTimeOver`（Stage Settlement）

- **目标文件**：
  - `server-source/src/main/java/org/jfzr/game/StageSettlementSync.java:L154-L155`
  - （组队同步参考：`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L476-L505`）
- **现状问题**：`StageSettlementSync.publishClear` 构造 `StageSettlementCodec.Clear` 时硬编码 `abilityPoint = 0L` 与 `isParallelMazeTimeOver = false`，且无 SQLite 幂等落盘。
- **最小单行接线**：

```java
L025ParallelMazeRuntime.SettlementResult res =
    l025MazeRuntime.settleRunAtomic(conn, (int) currentCharacter.id(), localRun.runId(), true, System.nanoTime());
// StageSettlementSync.java:L154-L155 替换 0L 与 false：
(long) res.abilityPointGranted(), res.timedOut()
```

- 当同 `(character_id, run_id)` 重放结算包时，`res.newlySettled()` 为 `false`、`res.abilityPointGranted()` 为 `0`、`res.drops()` 为空，100% 幂等防双领。

---

## 4. 登录动态快照投影（Role Dynamic Projection）

- **目标文件**：`server-source/src/main/java/org/jfzr/protocol/RoleSaveProjection.java:L210`
- **现状问题**：`dynamicValues(...)` 从未读写 `ParallelMazeInfos` 与 `NightmareStageSpecificInfo`，导致重启或重登后全部退回默认值。
- **最小单行接线**（在 `return lookup2;` 之前增加一行）：

```java
lookup2.putAll(l025Store.buildRoleDynamicOverrides(connection, (int) inputCharacter.id()));
```

输出结构严格对齐 `RoleDynamicNativeCodec.java:L233-L237`（`NightmareStageSpecificInfo`）与 `L324-L334`（`ParallelMazeInfos`）。

---

# L025 生产准入加固与角色级活跃锁无编译错误接线指南（2026-12 更新）

本节汇总针对当前主干源码精确行号与签名的 **4 处生产入口无编译错误挂载代码**，配合 `L025PartyMazeAtomicStarter`（双表角色级活跃锁 + 同连接 `TransactionalPowerResolver` + `CODE_NON_MAZE` 拦截）与 `L025MazeMathGuard.saturatingAddPoints` 彻底关闭卸装绕过、`maze == null` Fail-Open、6 参 `verifyEntry` 跳阶及 32 位积分溢出。

> **前置初始化**：在 `GameContext` 启动引导阶段（写事务外）幂等执行一次：
> ```java
> org.jfzr.expansion.l025.L025PartyMazeAtomicStarter.ensureSchema(ctx.database());
> ```

---

## 1. `PartyRuntimeService.validateMazeEntryLocked`（`maze == null` Fail-Closed）与 `resolveMemberEligibility`

- **目标文件**：`server-source/src/main/java/org/jfzr/party/PartyRuntimeService.java`（`L1636-L1676`、`L1699-L1706`）
- **现状问题**：
  - `L1642-L1644` 当 `maze == null` 直接 `return null`（Fail-Open），缺失 `ParallelMazeInfo.xml` 时放行任意阶梯；
  - `L1699-L1706` 当 `precomputed` 缺键时回退至 `new MemberMazeEligibility(member.dps, MemberMazeEligibility.UNLIMITED_STEP)`，导致陈旧战力与无限阶梯绕过。
- **无编译错误替换代码**：

```java
// 引入：
// import org.jfzr.expansion.l025.L025ParallelMazeEntryGuard;

// 替换 PartyRuntimeService.java:L1636-L1676
private ActionResult validateMazeEntryLocked(
    MutableParty p, int parallelMazeStep, Map<Integer, MemberMazeEligibility> precomputed) {
  if (parallelMazeStep < 0) {
    return new ActionResult(Status.INVALID_STATE, 9, "MAZE_ENTRY_DENIED:negative_step", p.snapshot());
  }
  StageReferences.Maze maze = state.maze;
  boolean mazeExpected =
      (maze != null && maze.id().equals(p.stageId))
          || L025ParallelMazeEntryGuard.isMazeStageIdentifier(p.stageId);
  if (maze == null) {
    if (parallelMazeStep != 0 || mazeExpected) {
      return new ActionResult(
          Status.INVALID_STATE,
          9,
          "MAZE_ENTRY_DENIED:" + L025ParallelMazeEntryGuard.CODE_MAZE_CATALOG_UNAVAILABLE,
          p.snapshot());
    }
    return null;
  }
  if (!maze.id().equals(p.stageId)) {
    ParallelMazeRules.EntryCheck check =
        ParallelMazeRules.verifyEntry(
            maze, p.stageId, mazeExpected, 0, parallelMazeStep, 0, false, 0L);
    if (!check.allowed()) {
      return new ActionResult(
          Status.INVALID_STATE, 9, "MAZE_ENTRY_DENIED:" + check.reason(), p.snapshot());
    }
    return null;
  }
  for (MutableMember m : p.members.values()) {
    Session memberSession = state.findSessionByCharId(m.charId);
    if (memberSession == null) {
      return new ActionResult(
          Status.INVALID_STATE, 9, "MAZE_MEMBER_OFFLINE:" + m.name, p.snapshot());
    }
    MemberMazeEligibility elig = resolveMemberEligibility(m, memberSession, precomputed);
    ParallelMazeRules.EntryCheck check =
        ParallelMazeRules.verifyEntry(
            maze, p.stageId, true, elig.maxUnlockedStep(), parallelMazeStep, 0, false, elig.combatPower());
    if (!check.allowed()) {
      return new ActionResult(
          Status.INVALID_STATE, 9, "MAZE_ENTRY_DENIED:" + m.name + ":" + check.reason(), p.snapshot());
    }
  }
  return null;
}

// 替换 PartyRuntimeService.java:L1699-L1706（严禁回退 member.dps + UNLIMITED_STEP）
private MemberMazeEligibility resolveMemberEligibility(
    MutableMember member, Session memberSession, Map<Integer, MemberMazeEligibility> precomputed) {
  MemberMazeEligibility provided = precomputed == null ? null : precomputed.get(member.charId);
  if (provided != null) {
    return provided;
  }
  if (memberEligibility != null && memberSession != null) {
    MemberMazeEligibility live = memberEligibility.apply(memberSession);
    if (live != null) {
      return live;
    }
  }
  return new MemberMazeEligibility(0L, 0);
}
```

---

## 2. `PartyRuntimeService.tryCompleteEnterWaitingLocked`（禁止传 `Map.of()` 并接入双锁原子开本）

- **目标文件**：`server-source/src/main/java/org/jfzr/party/PartyRuntimeService.java`（`L2102-L2155`）
- **现状问题**：`L2131` 传入 `Map.of()` 触发陈旧 `member.dps` + `UNLIMITED_STEP` 回退，允许成员在 `setReady` 后卸装绕过战力复核。
- **无编译错误替换代码**：

```java
// 1) 在 PartyRuntimeService.java:L2130-L2135，禁止向 validateMazeEntryLocked 传 Map.of()，
//    先为全员构建最新权威资格映射（无提供器时默认 Fail-Closed (0L, 0)）：
Map<Integer, MemberMazeEligibility> freshEligibility = new LinkedHashMap<>();
for (MutableMember m : p.members.values()) {
  Session memberSession = state.findSessionByCharId(m.charId);
  if (memberSession != null && memberEligibility != null) {
    MemberMazeEligibility elig = memberEligibility.apply(memberSession);
    if (elig != null) {
      freshEligibility.put(m.charId, elig);
    }
  }
}
if (!validateAllMembersForEnterLocked(p)
    || validateMazeEntryLocked(p, p.parallelMazeStep, freshEligibility) != null
    || validateAllMembersEntryPrereqsLocked(p, p.parallelMazeStep) != null) {
  resetEnterWaitingLocked(p);
  return new EnterCompletion(p.snapshot(), null, pruned, leaderChanged, true);
}

// 2) 当目标关卡为平行迷宫时，在释放 synchronized(state) 锁后（finishEnterWaiting / 异步开本桥接阶段），
//    调用 L025PartyMazeAtomicStarter 执行角色级+队伍级双锁联动与单事务原子扣费：
var starter = new org.jfzr.expansion.l025.L025PartyMazeAtomicStarter(ctx.database());
var startReq = new org.jfzr.expansion.l025.L025PartyMazeAtomicStarter.PartyStartRequest(
    launchSnap.partySerial(),
    launchSnap.stageId(),
    launchSnap.parallelMazeStep(),
    candidates);
// 推荐使用同连接只读查询回调（或在事务外预计算战力后传入），杜绝在 BEGIN IMMEDIATE 内另开 SQLite 连接：
var outcome = starter.tryStartAtomic(
    state.maze,
    startReq,
    (conn, charId) -> resolveAuthoritativePowerOnConn(conn, ctx, state.findSessionByCharId((int) charId), charId));
if (!outcome.started()) {
  // CODE_CHARACTER_ACTIVE_LOCK / CODE_ACTIVE_LOCK / CODE_NON_MAZE / 战力或资源不足均 0 扣费回滚
  state.broadcast(launchSnap, PartyModels.encodeCancelWaiting(), -1);
  return;
}
// 副本通关或中止收尾时，同步释放队伍锁表与角色锁表：
starter.releaseRunLock(
    outcome.lockedRoute().runId(),
    org.jfzr.expansion.l025.L025PartyMazeAtomicStarter.STATUS_COMPLETED);
```

---

## 3. 单人与再挑战 8 参 `ParallelMazeRules.verifyEntry` 接线

### 3.1 `DungeonEntry.verifyMaze`

- **目标文件**：`server-source/src/main/java/org/jfzr/game/DungeonEntry.java`（`L413-L423`）
- **现状问题**：`L421-L422` 调用 6 参 `ParallelMazeRules.verifyEntry`，内部硬编码 `mazeStageExpected=false`、`maxUnlockedStep=Integer.MAX_VALUE`，导致跳阶与 `maze == null` Fail-Open。
- **无编译错误替换代码**：

```java
// 引入：
// import java.sql.SQLException;
// import org.jfzr.expansion.l025.L025ParallelMazeEntryGuard;

private static ParallelMazeRules.EntryCheck verifyMaze(
    GameContext game, Session session, CharacterDao.Character character,
    String stageId, StartStagePacket.Result request) {
  var maze = game.stageInfos().catalog().references().maze();
  boolean mazeExpected =
      (maze != null && maze.id().equals(stageId))
          || L025ParallelMazeEntryGuard.isMazeStageIdentifier(stageId);
  long combatPower = 0L;
  int maxUnlockedStep = 0;
  if (maze != null && maze.id().equals(stageId)) {
    combatPower = serverCombatPower(game, session, character);
    try {
      int persistedMaxClear =
          L025ParallelMazeEntryGuard.readMaxClearStep(game.database(), character.id());
      maxUnlockedStep = L025ParallelMazeEntryGuard.maxAllowedStep(maze.rules(), persistedMaxClear);
    } catch (SQLException failure) {
      log.warn("[dungeon-entry] maze progress read failed char={}: {}", character.id(), failure.getMessage());
      return new ParallelMazeRules.EntryCheck(false, "maze progress unavailable", null, 0, 0, false);
    }
  }
  return ParallelMazeRules.verifyEntry(
      maze,
      stageId,
      mazeExpected,
      maxUnlockedStep,
      request.parallelMazeStep(),
      request.affixLevel(),
      request.intrusionItem(),
      combatPower);
}
```

### 3.2 `StageLobbyStateStore.verifyRechallengeMaze`

- **目标文件**：`server-source/src/main/java/org/jfzr/feature/StageLobbyStateStore.java`（`L751-L764`）
- **现状问题**：`L757-L759` 在 `maze == null` 时直接放行；`L762-L763` 调用 6 参 `ParallelMazeRules.verifyEntry`，缺失阶梯解锁上限校验。
- **无编译错误替换代码**：

```java
// 引入：
// import java.sql.SQLException;
// import org.jfzr.expansion.l025.L025ParallelMazeEntryGuard;

private static ParallelMazeRules.EntryCheck verifyRechallengeMaze(
    GameContext context,
    Session clientSession,
    int characterId,
    String stageContext,
    StageReferences.Maze maze) {
  boolean mazeExpected =
      (maze != null && maze.id().equals(stageContext))
          || L025ParallelMazeEntryGuard.isMazeStageIdentifier(stageContext);
  if (!mazeExpected) {
    return new ParallelMazeRules.EntryCheck(true, "non-maze", null, 0, 0, false);
  }
  if (maze == null || context == null) {
    return ParallelMazeRules.verifyEntry(null, stageContext, true, 0, 0, 0, false, 0L);
  }
  int requestedStep = resolveRechallengeMazeStep(clientSession, maze);
  long combatPower = computeRechallengeCombatPower(context, clientSession, characterId);
  int maxUnlockedStep;
  try {
    int persistedMaxClear =
        L025ParallelMazeEntryGuard.readMaxClearStep(context.database(), characterId);
    maxUnlockedStep = L025ParallelMazeEntryGuard.maxAllowedStep(maze.rules(), persistedMaxClear);
  } catch (SQLException failure) {
    return new ParallelMazeRules.EntryCheck(false, "maze progress unavailable", null, 0, 0, false);
  }
  return ParallelMazeRules.verifyEntry(
      maze, stageContext, true, maxUnlockedStep, requestedStep, 0, false, combatPower);
}
```

---

## 4. `PartyDungeonSync` 32 位积分溢出防护（最新行号对齐）

- **目标文件**：`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java`（`L416`、`L426`、`L611`）
- **引入**：`import org.jfzr.expansion.l025.L025MazeMathGuard;`
- **无编译错误单行替换**：

```java
// PartyDungeonSync.java:L416 (advanceMazeStage)
int nextPoints =
    L025MazeMathGuard.saturatingAddPoints(ms.confirmedPoints, gainedPoints, rules.maximumPoints());

// PartyDungeonSync.java:L426 (advanceMazeStage，防空 Buff 池异常)
List<String> drawnBuffs = collectDrawnBuffs(L025MazeMathGuard.safeDrawGroup(rules, random));

// PartyDungeonSync.java:L611 (settleMazeRun)
ms.confirmedPoints =
    L025MazeMathGuard.saturatingAddPoints(ms.confirmedPoints, clearBonus, rules.maximumPoints());
```

---

## 5. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
mkdir -p /tmp/l025_test_classes
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l025_test_classes \
  server-source/src/test/java/org/jfzr/expansion/l025/L025ParallelMazeEntryGuardTest.java \
  server-source/src/test/java/org/jfzr/expansion/l025/L025PartyMazeAtomicStarterTest.java \
  server-source/src/test/java/org/jfzr/expansion/L025MazeMathGuardTest.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l025_test_classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.l025.L025ParallelMazeEntryGuardTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l025_test_classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.l025.L025PartyMazeAtomicStarterTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l025_test_classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L025MazeMathGuardTest
```
