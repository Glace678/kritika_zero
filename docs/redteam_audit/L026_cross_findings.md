# L026 跨边界审计记录（Cross-Boundary Findings）

- **审计基线提交**：`c76e293b7`（`Glace678/kritika_zero`）
- **文件边界声明**：本任务严格遵守 L026 零冲突写锁，仅修改 `server-source/src/main/java/org/jfzr/feature/zenith/EndlessRiftSessionService.java`、三份 L026 专属测试（`L026AffixAndSlAnticheatTest.java`、`L026DisconnectResumeAnticheatTest.java`、`L026PreviewConsistencyTest.java`）与本记录文档；严禁触碰 `LoopG13ZenithEndgameRegression.java` 及任何边界外文件。

## 1. `LoopG13ZenithEndgameRegression.java:L120` 未移动至 `bossCell` 直接通关导致回归失败

- **位置**：
  - `server-source/src/test/java/org/jfzr/feature/zenith/LoopG13ZenithEndgameRegression.java:L120`（`testEndlessRiftTopologyAndAffixes`）
  - 同文件 `L144-L147`（`testEndlessRiftBlessingsAndResume`）存在相同模式：仅移动一步后即循环发送 `OP_RIFT_PROGRESS(bossDefeated=1)` 通关 7 层。
- **现状与根因**：
  - 主干 `EndlessRiftSessionService.observePlayerDodgeAndAdvance`（`L443-L446`）已强制要求 `bossDefeated == true` 时会话必须处于 `FloorPhase.BOSS_READY` 且 `currentCell == bossCell`（即第 35 号格），以阻断零移动/中途跳层作弊。
  - `LoopG13ZenithEndgameRegression.java` 在 `L99` 启动第 1 层后停留在起点 `currentCell = 0`、`phase = EXPLORING`，随后在 `L120` 直接调用 `rift.observePlayerDodgeAndAdvance(501L, 0, true)`，触发 `IllegalStateException("Cannot clear rift floor before reaching boss cell: phase=EXPLORING, cell=0")` 并以 `EXIT=1` 失败。
  - `L144-L147` 在 `testEndlessRiftBlessingsAndResume` 中仅沿任意开门方向移动 1 步（未抵达 `bossCell`）即循环发送 `OP_RIFT_PROGRESS(bossDefeated=1)`，也会被同一反作弊强校验拦截返回状态码 `1`。
- **未在本任务修改的原因**：
  - `LoopG13ZenithEndgameRegression.java` 属于 G13 回归测试边界外文件；按 L026 零冲突写锁约定，严禁在 L026 PR 中越界修改该文件，且严禁为迁就旧测试而放宽 `EndlessRiftSessionService` 的 `BOSS_READY` 生产安全断言。
- **后续整改建议**：
  - 在后续独立任务中更新 `LoopG13ZenithEndgameRegression.java`：复用与 `L026FloorSkipAnticheatTest` 一致的 BFS 寻路辅助方法，在 `L120` 调用 `observePlayerDodgeAndAdvance(501L, 0, true)` 前先通过 `moveDirection` 沿连通门路径抵达 `bossCell`，并在 `L144-L147` 每层通关前先通过 `OP_RIFT_MOVE` 抵达 `bossCell`，使测试对齐当前主干权威状态机契约。
