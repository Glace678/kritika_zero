# L018 组队过场协调器一键挂载片段

## 2 行注册代码片段（人工合并到总路由 / PartyRuntimeService 时使用）

```java
private final org.jfzr.expansion.l018.L018PartyCutsceneCoordinator partyCutsceneCoordinator =
    new org.jfzr.expansion.l018.L018PartyCutsceneCoordinator();
```

```java
// 在主循环定时 tick（如每 1s）中挂入硬超时兜底回收，并向相关队员下发过场解除帧：
partyCutsceneCoordinator.pollAllTimeouts(System.currentTimeMillis()).forEach(this::broadcastCutsceneRelease);
```

## 生命周期对接点

- **开场触发**：`partyCutsceneCoordinator.beginPartyCutscene(runId, partySerial, onlineMemberIds, scriptId, nowMs, hardTimeoutMs)`
- **跳过/完成上报**：`partyCutsceneCoordinator.recordMemberReady(runId, characterId, nowMs)`
- **成员断线回调**：`partyCutsceneCoordinator.onMemberDisconnected(runId, characterId, nowMs)`
- **单局超时轮询**：`partyCutsceneCoordinator.pollTimeout(runId, nowMs)`

---

<!-- Merged from PR #884 -->

# L018 接线清单：0x1B6D (`QuestIdsActivatedByEventUpdated`) 权威校验挂载

本文件提供次日人工合并时将 `L018EventQuestActivationGuard` 一键挂载到 Wave 4 路由的最小 2 行注册片段，避免在 200 路并行扩展期修改任何存量共享 `.java` 文件。

## 1. `QuestWave4AuxiliaryService.handleEventActivatedQuests(...)` 挂载点

目标文件：`server-source/src/main/java/org/jfzr/feature/QuestWave4AuxiliaryService.java`（在 `handleEventActivatedQuests` 传入 `clientSession`，替换仅校验 `quest_rule_definition` 存在性的逻辑）：

```java
L018ActivationResult guardResult = L018EventQuestActivationGuard.validateAndConsume(conn, characterId, clientSession, requested, STATE_KEY_EVENT_ACTIVATED);
SocialBody.require(guardResult.accepted(), guardResult.errorCode() + ": " + guardResult.reason());
```

（需在顶部新增导入 `import org.jfzr.expansion.l018.L018ActivationResult;` 与 `import org.jfzr.expansion.l018.L018EventQuestActivationGuard;`。）

## 2. `P12WaveHandlers` / 上游路由直挂（可选）

若在 `P12WaveHandlers.applyBusinessLogic(...)` 或 `P12ProgressionMiscService.handleWave4(...)` 中针对 `OP_QUEST_EVENT_ACTIVATED (0x1B6D)` 前置拦截：

```java
L018ActivationResult guardResult = L018EventQuestActivationGuard.validateAndConsume(stateDao, characterId, clientSession, questIds, eventTriggerKey);
if (!guardResult.accepted()) { overrides.put("Result", guardResult.errorCode().code()); return; }
```

## 3. 配置与持久化说明

- **默认 NPC 交互半径**：`L018EventQuestActivationGuard.MAX_NPC_INTERACT_RADIUS = 600.0f`（可通过 `new L018EventQuestActivationGuard(customRadius)` 覆盖）。
- **独立只增幂等键**：`p12_progression_state` 表的 `state_key = "l018_event_activated:<questId>"`，采用 `INSERT OR IGNORE` 原子判重，不修改 `QuestObjectiveStore.java` 或任何既有任务表结构。
- **验证命令**：
  ```sh
  JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
  javac --release 21 -encoding UTF-8 -cp "server-source/build/server.jar:app/lib/*" -d /tmp/l018-test \
    server-source/src/test/java/org/jfzr/expansion/L018EventActivationGuardTest.java
  java -cp "/tmp/l018-test:server-source/build/server.jar:app/lib/*" org.jfzr.expansion.L018EventActivationGuardTest
  ```

---

<!-- Merged from PR #891 -->

# L018 人工合并挂载说明（总路由 2 行注册片段）

本模块遵循 200 路零冲突写锁规范，未修改任何存量共享 `.java` 文件。次日人工合并时，只需在服务端启动与清扇区影片查询处挂载以下 2 行代码：

```java
// 1. 服务端启动（Bootstrap / GameContext 初始化阶段）：强制装配 XML/SDB 双源并记录 Difference 审计摘要
org.jfzr.expansion.l018.L018CinematicVariantDispatcher.installShared(org.jfzr.expansion.l018.L018CinematicVariantDispatcher.load(gameContext.database(), xmlRoot, sdbDir));

// 2. 清扇区影片路径查询（QuestSceneSync.moviePathForSectorClear）：复用已校验共享缓存，拒绝未核验剧本
return org.jfzr.expansion.l018.L018CinematicVariantDispatcher.moviePathForSectorClear(gameContext, characterId, stageId, sectorId, difficulty);
```

## 行为契约

- 启动阶段通过 `QuestCinematics.xml(xmlRoot)`、`QuestCinematics.binary(sdbDir)` 与 `QuestCinematics.compare(xml, binary)` 完成双源一致性核对并输出 `Difference` 审计日志。
- 运行时 `resolve(...)` 与 `moviePathForSectorClear(...)` 严格要求 `QuestSceneIndex.status(xmlLines, binaryLines) == Status.MATCHED`，绝不因 `null` 短路放行未核验剧本。
- 变体解析严格遵循三级优先级：`进阶转职 classCode` → `基础职业 baseClassCode`（支持显式传入或从 `ClassInfo.ActionListId` 自动查询）→ `Line` 默认台词/肖像/语音/说话人/气泡/动画。

---

<!-- Merged PR #869 -->

# L018 权威过场锁与战斗入口硬隔离 — 挂载说明（Wiring Guide）

本文件提供次日人工合并时将 `org.jfzr.expansion.l018` 一键挂载到主干路由的最小 2 行注册代码片段。当前 PR 遵循 200 路零冲突写锁，未修改任何存量共享 `.java` 文件。

## 1. 战斗入口统一前置守卫挂载（`CombatActionRouter` 与 `P12CombatReports`）

`L018CutsceneCombatGuard.isGuardedCombatOpcode(int)` 已覆盖主干全量 36 条战斗写路径操作码（技能释放 `OP_USE_SKILL`、弹道命中 `OP_REQUEST_PROJECTILE_HIT`、清怪开传送门 `OP_STAGE_DESTROY (0x8C56)`、4 条 `OP_COMBAT_REPORT_*`、4 条 `combat.presentation`、复活 `OP_COMBAT_REVIVE (0xBF61)` 及 `P12CombatReports` 全部 24 条战斗状态/地面技/弹道/死亡/DPS 上报），且明确放行心跳、位置同步与过场确认帧。

### 1.1 `CombatActionRouter` 统一前置守卫（含 `onDestroyActors`）

文件：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`  
位置：以下战斗写路径入口解析完基本会话后、执行状态写操作之前插入同一前置守卫：
- `applySkillAndPublishMana`（`OP_USE_SKILL`）
- `onProjectileHit`（`OP_REQUEST_PROJECTILE_HIT`）
- `onCombatReport`（`OP_COMBAT_REPORT_04B1` / `2F74` / `493E` / `8FBC`）
- `onDestroyActors`（`OP_STAGE_DESTROY` / `0x8C56`，阻断过场锁态下清怪结算与 `sendWarpGateOpen`）
- `onCombatRecordOnly`（`combat.presentation`：`OP_CHANGE_STATUS` / `OP_START_STATUS_DELTA` / `OP_COMBAT_PRESENTATION_BF6A` / `OP_SKILL_ACTION_SYNC`）
- `combat.revive` 路由处理器（`OP_COMBAT_REVIVE` / `0xBF61`，在 `ReviveSync.handle(...)` 之前）

```java
if (!org.jfzr.expansion.l018.L018CutsceneCombatGuard.shared().allowCombatPacket(clientSession.characterId(), packet.opcode(), System.currentTimeMillis())) return;
```

### 1.2 `P12CombatReports` 统一前置守卫（覆盖 24 条 `combat.statusBuffAction` 上报）

文件：`server-source/src/main/java/org/jfzr/feature/P12CombatReports.java`  
位置：`P12CombatReports.handle(GameContext ctx, Session session, Packet packet)` 入口（或 `GameHandler` 中 `combat.statusBuffAction` 路由 lambda 入口），统一前置拦截全部 24 条地面技/弹道/Buff 剥离/觉醒槽/死亡/DPS 上报包：

```java
if (session != null && packet != null && !org.jfzr.expansion.l018.L018CutsceneCombatGuard.shared().allowCombatPacket(session.characterId(), packet.opcode(), System.currentTimeMillis())) return;
```

## 2. 过场触发状态登记挂载（`QuestCinematicDispatcher`）

文件：`server-source/src/main/java/org/jfzr/world/quest/QuestCinematicDispatcher.java`  
位置：`emitSafely(QuestCinematicSink.Context ctx, DispatchCue cue)` 方法内 `sink.emit(ctx, cue)` 旁：

```java
org.jfzr.expansion.l018.L018CutsceneLockManager_PR869.shared().asCinematicSink().emit(ctx, cue);
```

> 单人副本与时长估算说明：当 `session.dungeonRunId()` 为空且 `L018CutsceneLockManager_PR869.isCombatScene(session, cue)` 为真时，自动使用确定性回退键 `solo:<stageId>:<sectorId>` 上锁（城镇非战斗阶段跳过）；并依据已核验剧本台词时长估算 `authoredDurationMs`（受 `MAX_HARD_TIMEOUT_MS` 上限约束）。无敌血量一致性校验请调用 6 参重载 `verifyInvincibilityWindow(charId, nowMs, currentHp, maxHp, shield, damage)`，2 参重载仅作纯时间窗校验。

## 3. 生命周期清理与定时巡检建议（可选）

- **断线 / 离房 / 切扇区清理**：在会话断线或退房回调处调用 `L018CutsceneLockManager_PR869.shared().onDisconnectOrStageExit(session.characterId())`，切扇区时调用 `onSectorChange(session.characterId(), L018CutsceneLockManager_PR869.resolveRunKey(session), nextGeneration)`。
- **周期巡检**：服务端启动时可调用 `L018CutsceneLockManager_PR869.shared().startPeriodicSweep(5_000L)`，停服时调用 `close()`；即使未启动定时线程，`isInvincible(...)` 与 `allowCombatPacket(...)` 也会执行惰性硬超时回收。
- **回滚方式**：移除上述挂载代码即可完全恢复原路径，无数据库或协议结构变更。

---

<!-- Merged PR #874 -->

# L018 Expansion Wiring Guide

本文件提供次日人工合并时将 `org.jfzr.expansion.l018` 一键挂载到存量总路由的最小注册代码片段（无需修改存量 `QuestCinematicDispatcher.java` 与 `QuestCinematicTimeline.java` 内部实现）。

## 1. 挂载 `L018CueQueueManager` 到全局 `QuestCinematicDispatcher`（2 行注册）

```java
L018CueQueueManager l018Queue = new L018CueQueueManager(new L018CutsceneLockManager(), cue -> {});
QuestCinematicDispatcher.installShared(QuestCinematicDispatcher.shared().withSink(l018Queue.asSink(ctx -> ctx.session() == null ? "" : ctx.session().currentStage(), QuestCinematicRecording.INSTANCE)));
```

## 2. 会话断线与重连钩子（挂载到会话生命周期入口）

```java
l018Queue.onDisconnect(characterId); // 断线时立即释放无敌演出锁并将未完成队列置为 RECOVERABLE
l018Queue.onReconnect(characterId);  // 重连时丢弃已过期/战斗过场，仅恢复城镇/非战斗提示
```

## 3. 多轨与 `removals` 时间轴投影调用

```java
L018MultiLaneTimelineProjector.ProjectedTimeline timeline =
    L018MultiLaneTimelineProjector.project(questId, scriptId, scriptLines, classCode);
```

---

<!-- Merged PR #883 -->

# L018 0x90A7 任务授权村庄传送守卫挂载说明

## 目标挂载点

- 文件：`server-source/src/main/java/org/jfzr/feature/QuestWave4AuxiliaryService.java`
- 方法：`handleTeleportToVillage(P12WaveStateDao stateDao, int characterId, Packet business, Map<String, Object> overrides)`（紧接在 `SocialBody.require(active, "quest not active for village teleport");` 之后、`upsertProgressionState(...)` 之前）

## 一键挂载代码片段（2 行）

```java
import org.jfzr.expansion.l018.L018VillageTeleportGuard;
// 在 handleTeleportToVillage 的 runAtomic 事务内、upsertProgressionState 之前插入：
L018VillageTeleportGuard.shared().requireAllowed(conn, characterId, parsed[0], parsed[1], nowMillis);
```

## 联动说明

1. **任务授权目的地白名单**：守卫通过只读 `QuestRulesDao.find(conn, questId)` 提取该任务声明的合法村庄集合，未配置或不在白名单内直接抛出 `BusinessRejectionException`。
2. **过场锁定态互斥**：守卫默认联动 `L018CutsceneLockManager.shared()`（等价于 `L018CutsceneLockManager.isLocked(characterId, nowMs)`），处于过场锁定态期间拒绝村庄瞬移且不消耗传送额度。
3. **重放与冷却限流**：按 `(characterId, questId)` 默认限制单次任务生命周期内最多 1 次传送；若任务配置了 `TeleportMaxCount` / `TeleportCooldownMs`，按配置生效。
