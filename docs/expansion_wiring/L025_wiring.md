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

<!-- Unified Authoritative Parallel Maze Runtime & Store Wiring (consolidated PR #1382 & PR #1403) -->

# L025 Parallel Maze Runtime & Store 单一权威最小接线指南

本文件记录统一后的 `org.jfzr.expansion.l025`（`L025ParallelMazeRuntime`、`L025ParallelMazeStore` 与 `L025ParallelMazeEntryGuard`）接入既有服务端主干的 **5 处最小接线点**（已废弃 `L025ParallelMazeRuntime_PR1403` / `L025ParallelMazeStore_PR1403` 双副本与独立表 `l025_character_maze_progress`）。
按零冲突独占路径规范，本次交付不直接修改既有核心文件；合入主干时仅需在对应位置补齐下述委托。

---

## 0. 启动期 Schema 初始化（必须在写事务外部）

在 `GameContext` 启动引导阶段（**禁止**置于 `WriteTxn` 或 `BEGIN IMMEDIATE` 写事务内）调用一次：

```java
L025ParallelMazeStore.ensureSchema(ctx.database());
```

---

## 1. 入图绑定（不可变成员白名单 + `putIfAbsent` 防重绑）

- **目标文件**：`server-source/src/main/java/org/jfzr/world/stage/StageEntryResourceTxn.java:L250-L252`
- **现状问题**：`stageInfos.verifiedMazeBranch(conn, req.mazeCheck().verifiedStep(), 0);` 返回的 `ParallelMazeRules.Route` 被直接丢弃。
- **最小接线**：
  ```java
  ParallelMazeRules.Route route = stageInfos.verifiedMazeBranch(conn, req.mazeCheck().verifiedStep(), 0);
  l025MazeRuntime.bindRoute(runId, Set.of((int) req.characterId()), route, System.nanoTime());
  // 组队模式传入全队合法成员 ID 集合 Set<Integer> partyMemberCharIds；重复 runId 将由 putIfAbsent 拒绝。
  ```

---

## 2. 过扇区推进（成员校验、`RouteSession` 状态机、秘境彩蛋与非零 StageHash）

- **目标文件**：`server-source/src/main/java/org/jfzr/game/StageBusinessFrames.java:L260-L261`
- **现状问题**：`changeSector` 中 `"StageHashByParallelMaze"` 硬编码为 `0L`，未推进迷宫扇区状态。
- **最小接线**：
  ```java
  var mazeAdvance = l025MazeRuntime.advanceSectorByRank(
      clientSession.dungeonRunId(), clientSession.characterId(), clearedRankId, random);
  // 将 Map.of(..., "StageHashByParallelMaze", 0L) 替换为：
  "StageHashByParallelMaze", mazeAdvance.stageHashByParallelMaze()
  ```
  - 统一秘境规则：积分达到 `openingPoints` 后，若命中 `SecretBossConfig` 条件且尚未触发，则先进入 `SECRET_BOSS`，击杀后调用 `l025MazeRuntime.markSecretBossCleared(runId, characterId)`，下一次推进经 `ParallelMazeRules.RouteSession` 进入 `FINAL_BOSS` 并置 `finalBossUnlocked = true`。

---

## 3. 通关结算（成员校验、Boss 前置锁、`BEGIN IMMEDIATE` 原子幂等与封顶能力点）

- **目标文件**：
  - 单人结算：`server-source/src/main/java/org/jfzr/game/StageSettlementSync.java:L154-L155`
  - 组队结算：`server-source/src/main/java/org/jfzr/party/PartyDungeonSync.java:L476-L505`
- **现状问题**：`StageSettlementSync` 将 `abilityPoint` 硬编码为 `0L`、`mazeTimeOver` 硬编码为 `false`；`PartyDungeonSync.settleMazeRun` 纯内存无落盘且无防重放幂等保护。
- **最小接线**：
  ```java
  var mazeSettle = l025MazeRuntime.settleRunAtomic(
      conn, (int) currentCharacter.id(), localRun.runId(), true, System.nanoTime());
  // 将 StageSettlementCodec.Clear 末两参 0L, false 替换为：
  (long) mazeSettle.abilityPointGranted(), mazeSettle.timedOut()
  ```
  - 当 `cleared == true` 时强制校验 `allowedCharacterIds.contains(characterId)`、`confirmedPoints >= openingPoints` 且 `finalBossUnlocked && routeSession.bossEntered()`；结算后置 `settled = true` 禁止篡改扇区状态。
  - `abilityPointGranted` 返回受 `maximumPoints` 封顶后的真实增量；同 `(character_id, run_id)` 重放及重启后重放均读取 `l025_maze_run_settlement` 真实持久化记录并返回 `duplicateReplay = true`、`abilityPointGranted = 0`、`drops = List.of()`。

---

## 4. 登录快照（只读 `ParallelMazeInfos` 与 `NightmareStageSpecificInfo` 还原）

- **目标文件**：`server-source/src/main/java/org/jfzr/protocol/RoleSaveProjection.java:L209-L210`
- **现状问题**：`dynamicValues(...)` 返回前未回填 `ParallelMazeInfos` 与 `NightmareStageSpecificInfo`，导致客户端始终读到空列表与默认 `-1`。
- **最小单行接线**：
  ```java
  lookup2.putAll(L025ParallelMazeStore.buildRoleDynamicOverrides(connection, (int) inputCharacter.id()));
  ```
  *(全程严格只读不触发建表写锁，输出结构严格对齐 `RoleDynamicNativeCodec.java:L233-L237` 与 `L324-L334`。)*

---

## 5. 统一进度表与主干 `party_maze_progress` 桥接点

- **L025 内部统一进度源**：`L025ParallelMazeEntryGuard` 与 `L025ParallelMazeStore` 已共享同一张 `l025_parallel_maze_progress(character_id, maze_type_key, max_clear_step, ability_point, updated_at)` 表；`L025ParallelMazeEntryGuard.readMaxClearStep` 直接聚合 `MAX(max_clear_step)`，通关落库后入场守卫立即可见最新阶梯。
- **与主干 `party_maze_progress`（`server-source/src/main/java/org/jfzr/party/PartyMazeProgressStore.java`）桥接点**：
  1. 在 `PartyMazeProgressStore.loadFromDatabase(...)`（`L95-L114`）读取 `party_maze_progress.max_unlocked_step` 后，可聚合 `L025ParallelMazeEntryGuard.maxAllowedStep(maze.rules(), L025ParallelMazeEntryGuard.readMaxClearStep(database, characterId))` 取 `Math.max`，实现单人/组队阶梯解锁无缝互通。
  2. 在主干 `PartyDungeonSync.settleMazeRun(...)` 切入 `L025ParallelMazeRuntime.settleRunAtomic(...)` 后，同步回调 `partyMazeProgressStore.recordClear(characterId, maze, mazeSettle.step(), !mazeSettle.timedOut(), System.currentTimeMillis())`，保证既有 `PartyLifecycleObserverAndMazeRegression` 与新运行时双向一致。

### 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -cp "server-source/build/server.jar:app/lib/*" -d /tmp/l025-rt-test \
  server-source/src/test/java/org/jfzr/expansion/L025ParallelMazeRuntimeTest.java \
  server-source/src/test/java/org/jfzr/expansion/l025/L025ParallelMazeEntryGuardTest.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l025-rt-test:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L025ParallelMazeRuntimeTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l025-rt-test:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.l025.L025ParallelMazeEntryGuardTest
```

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

<!-- Consolidated into the unified section above; PR #1403 duplicate runtime/store removed -->
