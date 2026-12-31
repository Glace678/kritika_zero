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
