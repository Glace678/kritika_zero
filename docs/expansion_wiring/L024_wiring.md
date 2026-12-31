# L024 特殊竞速规则引擎与 0x15A9 闭环处理器次日接线文档

## 1. 模块位置（独占包，零存量文件修改）

- `org.jfzr.expansion.l024.L024SpecialTimeAttackConditionEvaluator`：7 类 `SpecialTimeAttackCatalog.Mission` 运行时匹配与累计疲劳判定。
- `org.jfzr.expansion.l024.L024ExplorationBuffGate`：隐藏词缀 `Rule.buffs()` 白名单、等级上限与互斥组并发上限护栏（独占表 `l024_exploration_buff_state`）。
- `org.jfzr.expansion.l024.L024SpecialTimeAttackStore`：独占持久化表 `l024_special_time_attack_state`，绝不修改存量 `P12PreventLeavingTimeAttackStore`。
- `org.jfzr.expansion.l024.L024SpecialTimeAttackService`：零信任 `0x15A9 -> 0x2B70` 单事务领奖闭环与条件 CAS 防重。

## 2. 次日接线代码（2 行）

在 `server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java` 的 `handleWave5` 中替换 `"PreventLeavingSystem"` 分支（第 280-284 行）：

```java
L024SpecialTimeAttackService l024TimeAttack = new L024SpecialTimeAttackService(stageReferences.missions());
l024TimeAttack.handle(stateDao, characterId, clientSession, packet, overrides);
```

## 3. 7 类任务触发源接入说明

在服务端对应权威业务完成回调处调用 `l024TimeAttack.recordMissionEvent(stateDao, characterId, timeAttackId, event)`：

- `START_STAGE`：`MissionEvent.startStage(roleLevel, stage, confirmedTab, nowMs)`
- `CLEAR_STAGE`：`MissionEvent.clearStage(roleLevel, stage, confirmedTab, fatigueDelta, nowMs)`
- `FATIGUE`：`MissionEvent.fatigue(roleLevel, fatigueDelta, nowMs)`
- `ENHANCE`：`MissionEvent.enhance(roleLevel, nowMs)`
- `MARKET`：`MissionEvent.market(roleLevel, nowMs)`
- `FISHING`：`MissionEvent.fishing(roleLevel, nowMs)`
- `AUTOHUNTING`：`MissionEvent.autoHunting(roleLevel, nowMs)`
