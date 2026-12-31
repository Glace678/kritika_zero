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
