# L007 组队小游戏生命周期守护接线指南

> 目标：在次日合入主线时，通过 **2 行注册代码** 将 `org.jfzr.expansion.l007` 接入服务端启动流程与组队退队/踢人事件路径，零侵入启用 `PartyMiniGameService` 全部 5 项生产钩子与防逃逸闭环。

## 1. 启动装配（1 行）

**挂载位置**：`server-source/src/main/java/org/jfzr/Bootstrap.java` 的 `installCoreServices(GameContext gameContext)` 末尾（第 328 行之后）。

```java
org.jfzr.expansion.l007.L007PartyMiniGameBootstrap.install(gameContext, new org.jfzr.data.dao.P12WaveStateDao(db));
```

该调用严格幂等，按以下顺序完成装配：
1. 初始化逃逸防重置账本表 `l007_pmg_escape_ledger`（事务外幂等建表）；
2. 调用 `PartyMiniGameService.cleanupStaleMatchesOnStartup(dao, nowMillis)` 清理残留 `LOBBY`/`PLAYING` 僵尸局；
3. 调用 `PartyMiniGameService.bindSessionWalletSync(ctx)` 绑定结算全员钱包同步；
4. 调用 `PartyMiniGameService.bindOnlineSessionChecker(ctx)` 绑定在线会话检查；
5. 调用 `PartyMiniGameService.setTileRewardPushHook(...)` 通过 `ctx.sendPacket` 推送真实格子道具包 `0x76AE`；
6. 调用 `PartyMiniGameService.startTimeoutScheduler(dao, 1000L)` 启动 15s 回合超时 / 60s 大厅超时 / 180s 整局超时自动调度。

**停机回收（可选，置于 `Bootstrap.run(...)` 的 `finally` 块中）**：
```java
org.jfzr.expansion.l007.L007PartyMiniGameBootstrap.shutdown();
```

## 2. 退队 / 踢人联动回调（1 行）

**挂载位置**：`server-source/src/main/java/org/jfzr/party/PartyRuntimeService.java` 的 `leaveInternal(...)`（第 729 行 `finishEnterWaiting(completed);` 之后）及 `kick(...)`（第 638 行 `finishEnterWaiting(completed);` 之后），在释放 `synchronized (state)` 锁后调用：

```java
org.jfzr.expansion.l007.L007PartySyncLifecycleGuard.onPartyMemberLeft(new org.jfzr.data.dao.P12WaveStateDao(state.database()), this, removed.charId, kicked);
```

- 严格在 `PartyRuntimeService` 内部锁释放后执行，只读复用 `getMyPartyInfo` 与 `memberIdsOf`，不破坏锁顺序。
- 若成员正处于 `LOBBY`，立即移除并平滑迁移宿主（`host_id`）及广播 `Leave (0xD776)`。
- 若成员正处于 `PLAYING`，先写入 `l007_pmg_escape_ledger`（按 `DailyGrants.businessDay` 计入当日次数 + 60s 冷却），再离场并广播 `Leave (0xD776)`；若为 2 人局且留局队友已完成有效操作并达到保底时长，则自动触发保底参与档位结算。

## 3. 验收与回滚

- **编译验证**：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py --build-dir /tmp/build-l007`
- **回归验证**：运行 `L007PartyMiniGameLifecycleTest` 与 `PhaseEPvpRaidRegression`
- **回滚方案**：移除上述 2 行注册代码并调用 `L007PartyMiniGameBootstrap.shutdown()`，不影响存量 `minigame_*` 表结构与原版协议。
