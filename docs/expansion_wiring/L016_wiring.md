# L016 清场守卫次日接线说明（`pendingAlive` 阻断）

## 1. 背景与根因

- `StageMonsterRoster.registerAlive`（`server-source/src/main/java/org/jfzr/protocol/StageMonsterRoster.java#L77-L91`）在遇到 `NpcClassifier.kindOf(npcId) == NpcClassifier.Kind.UNKNOWN` 时，仅将实体写入 `pendingAlive`，不计入 `room.sectors.alive` 与 `room.sectors.classified`。
- `StageSectorProgress.checkOrdinarySectorClear`（`server-source/src/main/java/org/jfzr/protocol/StageSectorProgress.java#L249-L266`）仅检查 `cleared`、`knownNpcCount`、`classifiedCount` 与 `livingCount <= clearThreshold`，漏检 `room.roster.pendingAlive`，导致已分类怪清空后提前执行 `rememberClearedSector(session)` 并下发 `0x3D5E + 0x43D1` 开门。
- `StageWaveRuntime.passage`（`server-source/src/main/java/org/jfzr/world/stage/StageWaveRuntime.java#L105-L133`）优先命中 `session.clearedSectors().contains(stage + "/" + sector)`，使 `livePassage` 中基于 `combat.pendingAliveCount() > 0` 的 `Passage.PENDING_ACTORS` 门禁被绕过。

## 2. 独立守卫模块与可见性核对

- 守卫类：`org.jfzr.expansion.l016.L016SectorClearGuard`（声明为 `public final class`，无任何外部状态依赖，线程安全）。
- 目标调用点：`StageSectorProgress` 位于 `org.jfzr.protocol` 包内，与 `StageMonsterRoster` 同包，可直接访问包级字段 `room.roster.pendingAlive`（`final Map<Integer, String>`，已在 `StageSectorProgress.java#L295` 使用）。
- 所需导入：在 `StageSectorProgress.java` 顶部导入 `import org.jfzr.expansion.l016.L016SectorClearGuard;`。

## 3. 次日两行挂载代码（`StageSectorProgress.java#L249-L266`）

在 `StageSectorProgress.checkOrdinarySectorClear` 的 `rememberClearedSector(session);`（当前第 261 行）之前，插入如下 **2 行接线**（核对所有参数名与方法签名完全一致）：

```java
  boolean checkOrdinarySectorClear(Session session, String reason, String sector, int livingCount,
      int clearThreshold, int knownNpcCount, int classifiedCount) {
    if (cleared || knownNpcCount <= 0) {
      return false;
    }
    if (classifiedCount <= 0) {
      log.info("[combat] 清图进度[{}]：已知NPC={} 但尚未分类任何怪（分类表未就绪）⇒ 暂不判清", reason, knownNpcCount);
      return false;
    }
    if (livingCount > clearThreshold) {
      return false;
    }
    // --- L016 两行接线（BEGIN） ---
    if (!L016SectorClearGuard.allowOrdinaryClear(
        cleared, knownNpcCount, classifiedCount, livingCount, clearThreshold, room.roster.pendingAlive.size())) {
      return false;
    }
    // --- L016 两行接线（END） ---
    rememberClearedSector(session);
    cleared = true;
    log.info("[combat] ★★★区域清空{}：存活={} ≤ 门槛={} ⇒ 下发 0x3D5E SectorClear + 0x43D1 EnableWarpGate（开门）",
        sector == null ? "" : " " + sector, livingCount, clearThreshold);
    return true;
  }
```

### 可选：带诊断原因码的写入前二次校验

如需在风控/排障日志中输出精准阻断原因（例如 `PENDING_UNCLASSIFIED_ACTORS`），可直接改用 `evaluateOrdinaryClear` 或在 `rememberClearedSector` 写入前追加 `validateClearedSectorWrite`：

```java
    var decision = L016SectorClearGuard.evaluateOrdinaryClear(
        cleared, knownNpcCount, classifiedCount, livingCount, clearThreshold, room.roster.pendingAlive.size());
    if (decision.isBlocked()) {
      log.info("[combat] 清图阻断[{}]：reason={} pendingAlive={}",
          reason, decision.rejectReason(), room.roster.pendingAlive.size());
      return false;
    }
```

或在写入 `session.clearedSectors()` 前进行二次校验：

```java
    if (!L016SectorClearGuard.canRememberClearedSector(
        session == null ? null : session.currentStage(),
        session == null ? null : session.combatSector(),
        session == null ? null : session.clearedSectors(),
        room.roster.pendingAlive.size(),
        livingCount,
        clearThreshold)) {
      return false;
    }
```

## 4. 可选：`StageWaveRuntime.passage` 双重防御（`StageWaveRuntime.java#L105-L120`）

为防止其他路径误写 `session.clearedSectors()` 后绕过 `PENDING_ACTORS` 门禁，可在 `StageWaveRuntime.passage` 命中 `session.clearedSectors().contains(...)` 分支前增加防线：

```java
    if (!L016SectorClearGuard.allowClearedSectorBypass(combat.pendingAliveCount())) {
      return Passage.PENDING_ACTORS;
    }
    if (session.clearedSectors().contains(stage + "/" + sector)) {
      ...
    }
```

`combat.pendingAliveCount()` 在 `StageCombatState` 中为 `public int` 方法（`StageCombatState.java#L244`），`L016SectorClearGuard.allowClearedSectorBypass` 为 `public static boolean`，跨包调用无任何可见性阻碍。

## 5. 接线后验证清单

1. `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 编译 0 错误。
2. 运行确定性回归：`L016PendingAliveClearGuardTest`、`SectorActionScopeSmoke`、`PhysicsAuthorityRegressionTest`、`StageIntrusionSummonTransformRegression`、`MovementValidationIsolationTest` 全绿。
3. 确认存在 `Kind.UNKNOWN` 未分类存活怪时，扇区不记入 `session.clearedSectors()` 且不下发 `0x3D5E/0x43D1`，发送 `0xD753` 过门稳定返回 `Passage.PENDING_ACTORS`；待全部存活怪分类清空后正常开门。
