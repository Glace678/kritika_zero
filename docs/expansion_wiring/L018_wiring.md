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
