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
