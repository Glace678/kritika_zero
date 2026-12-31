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
