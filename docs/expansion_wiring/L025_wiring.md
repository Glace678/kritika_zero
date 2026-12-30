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
