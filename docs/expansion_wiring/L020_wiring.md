# L020 成就称号与图鉴 S2C 短窗口合帧挂载清单

## 1. 次日总路由 2 行注册代码

在次日统一总路由装配阶段（如 `GameContext` 初始化完成后或 `P12SocialService` 发送器绑定处），挂载 L020 调度器并注册 150ms 合帧刷盘周期任务：

```java
SocialBadgePushDispatcher l020Badges = new SocialBadgePushDispatcher(SocialBadgePushDispatcher.gameContextTransport(gameContext));
scheduler.scheduleAtFixedRate(l020Badges::flushDue, 150L, 150L, java.util.concurrent.TimeUnit.MILLISECONDS);
```

## 2. 只读钩子与会话生命周期接入说明

以下钩子均为单向只读通知，不修改存量数据库事务，不触碰 L019 全服广播或 L021 副本战斗推送：

| 挂载点 | 触发时机 | 调用方法 | 说明 |
| :--- | :--- | :--- | :--- |
| `RoleSelection.selectCharacter` | 角色选中并绑定会话后 | `l020Badges.onCharacterSwitch(session.id(), session.accountId(), session.characterId())` | 自动清空旧角色残留脏位并递增绑定纪元，防止跨角色错投 |
| `SessionGatewayRouter.detachCharacterRuntime` | 会话断线或解绑角色时 | `l020Badges.onSessionUnbind(session.id())` | 立即移除会话绑定与待发缓冲，保证 0 帧残留误投 |
| 称号分组达成回调（只读） | 称号子分组完成 / 阶段奖励推进 | `l020Badges.publishCompleteTitleSubGroup(...)` / `l020Badges.publishChangeTitleSubGroupStepReward(...)` | 写入关键解锁有序队列（`0x297C`、`0xE4FA`），严禁去重或乱序 |
| 称号列表刷新钩子（只读） | 角色活跃称号状态变更 | `l020Badges.markActiveTitlesDirty(...)` | 按 `groupId` 在 150ms 窗口内合并最新 `0xEC12` 快照 |
| 道具/外观/召唤图鉴点亮钩子（只读） | 礼包批量点亮或图鉴计数更新 | `l020Badges.markItemCollectionDirty(...)` / `l020Badges.markAppearanceCollectionDirty(...)` / `l020Badges.markSummonNpcCountDirty(...)` | 150ms 短窗口内同域合帧（`0x9FB5`、`0xE093`、`0xA9EC`），压缩批量推帧冲击 |

## 3. 覆盖的 6 条 S2C 契约（对齐 `p12_s2c_catalog.tsv`）

| Hex | Dec | 协议名 | 合帧策略 |
| :--- | ---: | :--- | :--- |
| `0x297C` | 10620 | `TitleSystem::CompleteTitleSubGroup` | 关键解锁有序队列（不丢弃、不乱序） |
| `0xE4FA` | 58618 | `TitleSystem::ChangeTitleSubGroupStepReward` | 关键解锁有序队列（不丢弃、不乱序） |
| `0xEC12` | 60434 | `(Root)::PartialListPlayersActiveTitles` | 按 `GroupId` 窗口内最新快照合并 |
| `0x9FB5` | 40885 | `CollectionSystem::SyncItemCollectionInfo` | 窗口内脏位合并为单帧全量增量映射 |
| `0xE093` | 57491 | `CollectionSystem::SyncAppearanceChangeCollectionInfo` | 窗口内脏位合并为单帧去重外观数组 |
| `0xA9EC` | 43500 | `CollectionSystem::SummonNpcCollectCountsChanged` | 按 `NpcId` 压缩为窗口内最新计数值 |
