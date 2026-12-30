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
