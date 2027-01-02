# L056 零冲突场景迁移空窗防御胶囊与 1 行接线手册

- **基线提交**：`Glace678/kritika_zero` `main@c76e293b7`
- **缺陷编号**：`L056`（三条场景迁移主链路未开启 `LoadingGate` / 选角后未入场空窗跨态走私）
- **交付模式**：严格遵守 200 路全并发零冲突硬文件锁（0 存量 `src/main/` 改动、0 存量 `src/test/` 改动、0 Astra 禁区改动），仅新增 3 个独占路径文件：
  1. `server-source/src/main/java/org/jfzr/redteam/guards/L056_TransitionWindowGuard.java`
  2. `server-source/src/test/java/org/jfzr/redteam/fuzz/L056_TransitionWindowSmuggleTest.java`
  3. `docs/redteam_audit/L056_transition_window_dossier.md`（本文档）

---

## 1. 三条未开闸空窗根因与 `c76e293b7` 精确坐标

在 `c76e293b7` 中，`GameHandler.dispatchTarget()`（`GameHandler.java:L899-L965`）在角色选定后（`characterId > 0`）仅当 `session.gate().isOpen()` 为 `true` 时触发加载门禁拦截；若门禁未开启，则按 `OpcodeCatalog.scenePolicyFor(op, target.name())` 与 `session.villageEntry()` 判定放行。以下三条场景迁移主链路均存在 `gateOpen == false` 的空窗：

| 空窗类型 | 触发链路与协议 | `c76e293b7` 精确代码坐标 | 根因说明 |
| :--- | :--- | :--- | :--- |
| **`UNENTERED_POST_SELECT`**（选角完成至首次进图前） | `0x8CAF SelectPlayer` → 暂不发 `0x67EE StageEnter` | `RoleSelection.java:L174-L197`<br>`Session.java:L369-L395`<br>`StageLifecycleRouter.java:L658-L660`<br>`GameHandler.java:L933-L945` | `Session.selectCharacter` 置 `characterId > 0`，但此时 `currentStage == null`、`villageEntry == false`、`gate.isOpen() == false`。直到客户端发送 `0x67EE` 才在 `StageLifecycleRouter.java:L658-L660` 首次开闸。空窗期内 `GameHandler` 将未入场角色按 `!villageEntry` 归类为 `DUNGEON_ONLY` / `ANY`，放行高危业务与战斗协议。 |
| **`VILLAGE_TRAVEL_PENDING`**（城镇间传送重置后） | `0xEE28` / `0xE760` 城镇传送 → 等待客户端加载握手 | `TownTravelSync.java:L197-L228`（关键行 `L224-L227`）<br>对照：`TownServiceRouter.java:L217-L219` | `TownTravelSync.resetVillageTravelState` 在 `L225` 调用 `clientSession.gate().discard("village travel")` 丢弃旧门禁后未调用 `gate().open(...)`，导致传送完成后角色已 `leaveStageRoom()` 但 `gateOpen == false`。对照 `TownServiceRouter.onReturnVillage`（`L217-L219`），标准回城路径在重置状态后明确调用 `clientSession.gate().open("ReturnVillage(0x943F)")`。 |
| **`RECHALLENGE_PENDING`**（副本再战重置后） | `0xBDD4` 副本再战 → 重置战斗房间与门禁 | `StageLobbyStateStore.java:L880-L956`（关键行 `L884`、`L953-L955`） | `resetSessionCombatRoomForRechallenge`（`L884`）调用 `clearRechallengeTransfersAndGate`（`L939-L956`），在 `L954` 执行 `clientSession.gate().discard("rechallenge reset")` 后未重开 `LoadingGate`，随后在 `L898` 执行 `clientSession.leaveStageRoom()`，形成无房间、未开闸的再战悬挂空窗。 |

### 与 `CrossStageTransfer` 契约的边界区分

- `server-source/src/main/java/org/jfzr/handler/CrossStageTransfer.java:L462-L464` 在 `applyCrossStageSessionState` 完成跨图数据库落盘与会话状态切换后、下发跨图数据帧（`emitCrossStagePackets`）前，**已经**按标准契约调用：
  ```java
  if (session.gate() != null) {
    session.gate().open("CrossStageTransfer(0x16B4)");
  }
  ```
- 因此 `CrossStageTransfer`（`0x16B4` 跨图传送门）不属于本缺陷覆盖的三条未开闸空窗，无需在 `CrossStageTransfer.java` 重复插入 `ensureGateOpenedAfterReset`。
- 另一方面，`LoadingGate.open(String)`（`LoadingGate.java:L97-L110`）当前仅检查 `MODE == OFF || this.overflowed`，**未检查 `this.expired`**。若对已超时终态门禁直接裸调 `gate.open(...)`，会错误重新打开窗口；`L056_TransitionWindowGuard.ensureGateOpenedAfterReset` 在 `synchronized (gate)` 内显式检查 `gate.overflowed()` 与 `gate.expired()`，确保终态门禁绝不被错误重开。

---

## 2. 实弹复现输出（`c76e293b7`）

### 2.1 原始探针基线（`l056_r4_unopened_gate_probe.txt`）

在 `HEAD c76e293b7` 隔离实弹复现中，三条未开闸空窗下均观测到 `gateOpen=false`、`loadingGateBlockedHits` 增量为 `0`，高危业务协议直接穿透并回包：
- Case 1（选角未入场）：`5/5` 穿透回包（`0x4DF6`、`0x1F72`、`0x0C66`、`0xB566`、`0xD20F`）
- Case 2（城镇传送重置）：`3/4` 穿透回包
- Case 3（副本再战重置）：`5/5` 穿透回包

### 2.2 自动化实弹套件 `L056_TransitionWindowSmuggleTest` 实测输出

通过动态反射 `GameHandler.buildRoutes()`（当前 `c76e293b7` 实测活动 C2S 协议数 **730** 条，不硬编码静态常量），在隔离临时 SQLite 与 Netty `EmbeddedChannel` 中执行实弹复现与胶囊自测，实测输出如下：

```text
CASE1_UNENTERED: activeRoutes=730 baselineGateOpen=false baselineBlockedDelta=0 baselineOutbound=5 guardAllowed=5 guardBlocked=725
CASE2_VILLAGE_TRAVEL: baselineBlockedDelta=0 baselineOutbound=3 guardedGateOpen=true guardedBlockedDelta=4/4 guardedOutbound=0
CASE3_RECHALLENGE: baselineBlockedDelta=0 baselineOutbound=4 guardedGateOpen=true guardedBlockedDelta=4/4 guardedOutbound=0
CASE4_TERMINAL_GATES: overflowOutcome=SKIPPED_TERMINAL_OVERFLOWED expiredOutcome=SKIPPED_TERMINAL_EXPIRED terminalSkipped=2
PASS: L056_TransitionWindowSmuggleTest
```

关键断言结论：
1. **Case 1（`UNENTERED_POST_SELECT`）**：现状基线 `gateOpen=false`、`loadingGateBlockedHits` 增量 `0`、`5` 个探测协议全部产生出站回包；接入 `L056_TransitionWindowGuard.evaluateUnenteredStage` 后，原版必需控制帧 `0x67EE`/`0xAA5B`/`0x7B9C`/`0x8CAF`/`0xE3BC`（5/5）100% 放行，其余全部 **725/725** 条活动协议（含 `0x4DF6`、`0x1F72`、`0x0C66`、`0xB566`、`0xD20F`）100% 拦截；入场设置 `currentStage` 后 0 误杀。
2. **Case 2（`VILLAGE_TRAVEL_PENDING`）**：调用 `TownTravelSync.completeVillageTravel` 后现状 `gateOpen=false`、`loadingGateBlockedHits` 增量 `0`；调用 `ensureGateOpenedAfterReset` 后 `session.gate().isOpen() == true`，向 `GameHandler.onPacket` 注入 `0x4DF6`/`0x1F72`/`0x0C66`/`0xB566` 实现 **4/4** 拦截、`loadingGateBlockedHits` 增量 `+4`、出站回包 `0`，心跳 `0xAA5B` 正常放行。
3. **Case 3（`RECHALLENGE_PENDING`）**：调用 `StageLobbyStateStore.resetSessionCombatRoomForRechallenge` 后现状 `gateOpen=false`、`loadingGateBlockedHits` 增量 `0`；调用 `ensureGateOpenedAfterReset` 后 `session.gate().isOpen() == true`，注入 `0x4DF6`/`0x1F72`/`0x0C66`/`0xB566` 实现 **4/4** 拦截、`loadingGateBlockedHits` 增量 `+4`、出站回包 `0`。
4. **Case 4（终态门禁保护）**：对 `overflowed` 与 `expired` 终态门禁调用 `ensureGateOpenedAfterReset` 分别返回 `SKIPPED_TERMINAL_OVERFLOWED` 与 `SKIPPED_TERMINAL_EXPIRED`，均保持 `gate.isOpen() == false`，绝不错误重开。
5. **异常与空安全**：全程 0 次未捕获异常或 NPE，`null` 会话与系统属性紧急旁路开关均验证通过。

---

## 3. 防线胶囊 API 契约：`L056_TransitionWindowGuard`

路径：`server-source/src/main/java/org/jfzr/redteam/guards/L056_TransitionWindowGuard.java`

- **无状态与零内存泄漏**：不维护任何静态 `Session` 缓存，不持有 `Session` 引用；仅读取 `Session` 既有公开 getter 并维护 `AtomicLong` 观测计数。
- **核心入口**：
  - `GateOpenResult ensureGateOpenedAfterReset(Session session, String reason)`：在 `synchronized (gate)` 内检查 `overflowed()` / `expired()` / `isOpen()`，仅对非终态已关闭门禁执行 `gate.open(reason)` 并返回结构化 `GateOpenResult`。
  - `EvaluationDecision evaluateUnenteredStage(Session session, int opcode)`：当 `characterId > 0 && !gateOpen && (currentStage == null || currentStage.isBlank())` 时，仅放行 `{0x67EE, 0xAA5B, 0x7B9C, 0x8CAF, 0xE3BC}`，其余全部拒绝并累加 `blockedCount()`。
  - `boolean shouldBlockUnenteredStage(Session session, int opcode)`：供 `GameHandler.dispatchTarget` 使用的 1 行布尔入口。
  - `long blockedCount()` / `DiagnosticsSnapshot snapshot()`：提供线程安全拦截计数与按空窗分类的诊断快照。

---

## 4. 次日统一合并窗口：4 处精确 1 行接线与回滚手册

> 注意：本 PR 严禁改动存量文件，未接线前线上主链路穿透不会自动归零；次日合流窗口按以下 4 处操作即可完成全链路闭环（3 处生产单行接线 + 1 处配置/代码回滚契约）。

### 4.1 接线点 1：`TownTravelSync.java:L226`（城镇传送重置后重开闸）

文件：`server-source/src/main/java/org/jfzr/game/TownTravelSync.java`（`resetVillageTravelState`，`L224-L227`）

```diff
     clientSession.beginVillageTravel(destinationStage, startingSector);
     if (clientSession.gate() != null) {
       clientSession.gate().discard("village travel");
+      org.jfzr.redteam.guards.L056_TransitionWindowGuard.ensureGateOpenedAfterReset(clientSession, "TownTravelSync.resetVillageTravelState(0xEE28/0xE760)");
     }
     clientSession.leaveStageRoom();
```

### 4.2 接线点 2：`StageLobbyStateStore.java:L885`（副本再战重置后重开闸）

文件：`server-source/src/main/java/org/jfzr/feature/StageLobbyStateStore.java`（`resetSessionCombatRoomForRechallenge`，`L883-L886`；统一覆盖 `clearRechallengeTransfersAndGate` 的事件循环内 `resetRun` 与非事件循环 `L954 discard` 两条分支）

```diff
     if (clientSession != null) {
       clearRechallengeTransfersAndGate(clientSession);
+      org.jfzr.redteam.guards.L056_TransitionWindowGuard.ensureGateOpenedAfterReset(clientSession, "StageLobbyStateStore.resetSessionCombatRoomForRechallenge(0xBDD4)");
       clientSession.pendingSectorName(null);
```

### 4.3 接线点 3：`GameHandler.java:L934`（选角后未入场空窗拦截）

文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`dispatchTarget`，`L933-L940`；置于 `blockOrDisconnectLoadingGate` 之后、`OpcodeCatalog.scenePolicyFor` 之前，确保终态超时/溢出断连优先，同时拦截未入场角色被默认归类为 `DUNGEON_ONLY`）

```diff
     boolean loadingOpen = session.gate() != null && session.gate().isOpen();
     if (blockOrDisconnectLoadingGate(session, packet, target)) {
       return !session.isRevoked();
     }
+    if (org.jfzr.redteam.guards.L056_TransitionWindowGuard.shouldBlockUnenteredStage(session, op)) { return true; }
     if (blockDuringLoading(session, packet, target)) {
       return true;
     }
```

### 4.4 接线点 4 / 回滚方案

1. **未接线前（本 PR 独立回滚）**：直接删除以下 3 个新增独占文件并重新运行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 即可 100% 恢复基线：
   - `server-source/src/main/java/org/jfzr/redteam/guards/L056_TransitionWindowGuard.java`
   - `server-source/src/test/java/org/jfzr/redteam/fuzz/L056_TransitionWindowSmuggleTest.java`
   - `docs/redteam_audit/L056_transition_window_dossier.md`
2. **接线后应急零重启旁路**：设置 JVM 系统属性 `-Djfzr.guard.l056.transitionWindow=false` 即可立即关闭胶囊判定，恢复接线前行为。
3. **接线后代码回滚**：撤销上述 3 处单行调用即可无残留回退，不涉及数据库 Schema 或线协议格式变更。

---

## 5. 构建、自测与接线后复测命令

```bash
# 1. 全量编译服务端 JAR（验证 0 编译错误）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L056 空窗实弹复现与胶囊自测套件
mkdir -p /tmp/l056-tc
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l056-tc \
  server-source/src/test/java/org/jfzr/redteam/fuzz/L056_TransitionWindowSmuggleTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l056-tc:server-source/build/server.jar:app/lib/*" \
  org.jfzr.redteam.fuzz.L056_TransitionWindowSmuggleTest

# 3. 接线后复测建议（合入 3 处 1 行调用后执行）
# - 复跑 L056_TransitionWindowSmuggleTest（确认基线断言按接线后闭环口径更新并全绿）
# - 复跑存量加载门禁与选角回归：
#   L056_LoadingGateLifecycleTest / PreCharacterGateRegression / LoadingGatePolicyRegression
```
