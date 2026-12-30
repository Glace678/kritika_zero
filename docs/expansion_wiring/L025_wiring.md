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
