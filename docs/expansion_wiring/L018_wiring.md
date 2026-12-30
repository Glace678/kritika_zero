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
