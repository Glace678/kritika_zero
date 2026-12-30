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
