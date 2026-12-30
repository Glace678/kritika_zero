# L018 权威过场锁与战斗入口硬隔离 — 挂载说明（Wiring Guide）

本文件提供次日人工合并时将 `org.jfzr.expansion.l018` 一键挂载到主干路由的最小 2 行注册代码片段。当前 PR 遵循 200 路零冲突写锁，未修改任何存量共享 `.java` 文件。

## 1. 战斗入口拦截挂载（`CombatActionRouter.applySkillAndPublishMana`）

文件：`server-source/src/main/java/org/jfzr/handler/CombatActionRouter.java`  
位置：`applySkillAndPublishMana` 方法入口解析完 `payload` 之后、`StageCombatState.useSkill` 之前：

```java
if (!org.jfzr.expansion.l018.L018CutsceneCombatGuard.shared().allowCombatPacket(clientSession.characterId(), packet.opcode(), System.currentTimeMillis())) return;
```

> 可选扩展：如需同步拦截弹道命中与伤害上报入口，可在 `onProjectileHit` 与 `onCombatReport` 入口复用同一行校验。

## 2. 过场触发状态登记挂载（`QuestCinematicDispatcher`）

文件：`server-source/src/main/java/org/jfzr/world/quest/QuestCinematicDispatcher.java`  
位置：`emitSafely(QuestCinematicSink.Context ctx, DispatchCue cue)` 方法内 `sink.emit(ctx, cue)` 旁：

```java
org.jfzr.expansion.l018.L018CutsceneLockManager.shared().asCinematicSink().emit(ctx, cue);
```

## 3. 生命周期清理与定时巡检建议（可选）

- **断线 / 离房 / 切扇区清理**：在会话断线或退房回调处调用 `L018CutsceneLockManager.shared().onDisconnectOrStageExit(session.characterId())`，切扇区时调用 `onSectorChange(session.characterId(), session.dungeonRunId(), nextGeneration)`。
- **周期巡检**：服务端启动时可调用 `L018CutsceneLockManager.shared().startPeriodicSweep(5_000L)`，停服时调用 `close()`；即使未启动定时线程，`isInvincible(...)` 与 `allowCombatPacket(...)` 也会执行惰性硬超时回收。
- **回滚方式**：移除上述 2 行挂载代码即可完全恢复原路径，无数据库或协议结构变更。
