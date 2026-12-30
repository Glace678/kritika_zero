# L020 日常待办与战令实时推帧挂钩清单

本清单登记 `org.jfzr.expansion.l020.L020DailyBattlePassPushModule` 在共享链路中的 2 处只读挂钩点。按照 200 路并发零冲突写锁约束，本批次不修改存量共享 `.java` 文件及任何 Astra 禁区文件（如 `DailyTimer.java`），集成阶段仅需在以下 2 个位置接入 1 行只读调用。

## 挂钩点 1：副本通关结算后实时推送（`0x0E58` / `0x5584` / `0xF95E`）

- **目标文件**：`server-source/src/main/java/org/jfzr/feature/DailyMissionSync.java`
- **位置**：`stageCleared(GameContext, Session, String, String)` 第 271 行 `service(gameContext).record(...)` 落库成功之后（同时覆盖 `StageSettlementSync.java:79` 与 `StageClearRewards.java:140` 结算完成回调）。
- **只读挂钩代码（1 行）**：

```java
l020Push.onStageCleared(gameContext, clientSession, playerId, changedStates, newlyCompletedIds, pointsChanged);
```

- **契约与不变量**：
  - 仅在副本进度事务已提交后调用，对 SQLite 保持 100% 只读（复用 `BattlePassRewardService.buildSyncBattlePassPush` 构造 `0xF95E`）。
  - 内部经 `SocialBadgePushDispatcher` 按会话短窗口合帧，同一会话保证 `0x0E58` / `0x5584` 严格先于合并后的 `0xF95E` 送达。

## 挂钩点 2：日常待办领奖/点数变动后实时刷新战令（`0x0E58` / `0x5584` / `0xF95E`）

- **目标文件**：`server-source/src/main/java/org/jfzr/feature/DailyMissionSync.java`
- **位置**：`claimDailyMissions(GameContext, Session, DailyMissionService, long, int, List<String>)` 第 114 行发送 `achievementPacket` 之后（若发生点数变动或待办完成）。
- **只读挂钩代码（1 行）**：

```java
l020Push.onDailyTodoClaimed(gameContext, clientSession, playerId, changedStates, complete, missions.now());
```

- **契约与不变量**：
  - 仅在领奖落库成功且 `complete` 非空时入队，不改写既有 `0x5584` / `0x0069` 协议逻辑。
  - 短窗口内一键连续完成多条待办时，多次 `0x0E58` 与 `0xF95E` 自动合并为最新单帧，同时完整保留全部 `0x5584` 完成列表及顺序。

## 会话生命周期与回滚

- **会话断开清理**：会话关闭时调用 `l020Push.clearSession(session)` 释放未刷出脏位，防止内存滞留。
- **回滚方式**：移除上述 2 行只读调用并删除 `org/jfzr/expansion/l020/` 即可完全恢复至挂钩前状态，无任何数据库 Schema 或共享类副作用。
