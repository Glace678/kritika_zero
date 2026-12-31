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

---

<!-- Merged from PR #886 -->

# L020 只读挂载清单：公会 4 条轻量实时推帧与退会防窃听撤销屏障

> 本文件为只读挂载登记清单，遵循 200 路并发零冲突写锁约定，不直接修改任何存量共享 `.java` 文件。

## 1. 扩展模块归属

| 文件路径 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l020/L020GuildPushCodec.java` | 逐字节编解码 `0x3C05`、`0x2926`、`0xBE91`、`0xE33B`，严格对齐 `p12_s2c_catalog.tsv` |
| `server-source/src/main/java/org/jfzr/expansion/l020/L020GuildPushQueue.java` | 每会话短窗口合帧队列、脏位管理与撤销纪元（`revocationEpoch`）隔离状态 |
| `server-source/src/main/java/org/jfzr/expansion/l020/L020GuildPushModule.java` | 触发器升级/贡献差值侦测、双阶段防窃听撤销屏障与在线在籍成员实时推帧编排 |
| `server-source/src/test/java/org/jfzr/expansion/L020GuildIsolationPushTest.java` | 确定性红队测试：字节契约、触发器升级实时推送、短窗口合帧、踢出/退会/解散及竞态窗口 0 帧泄露 |

## 2. 协议字节契约（对齐 `p12_s2c_catalog.tsv`）

| Opcode (Hex / Dec) | 目录行 | 消息名 | 字段顺序与线类型 |
| --- | --- | --- | --- |
| `0x3C05` / `15365` | L393 | `GuildSystem::MyGuildInfoChanged` | `ChangeType(i32)`, `ChangeName(i32)`, `StrValue(wstring)`, `BoolValue(bool)`, `IntValue(u32)` |
| `0x2926` / `10534` | L388 | `GuildSystem::MemberInfoChanged` | `GuildId(wstring)`, `PlayerId(wstring)`, `ChangeName(i32)`, `ChangeValue(wstring)`, `CauseEnum(u32)` |
| `0xBE91` / `48785` | L428 | `GuildSystem::NoticeGuildContribution` | `PlayerId(wstring)`, `DeltaPoint(u32)` |
| `0xE33B` / `58171` | L438 | `GuildSystem::GuildNoticeChanged` | `guildId(wstring)`, `playerId(wstring)`, `title(wstring)`, `content(wstring)` |

## 3. 存量入口只读挂载点（集成阶段接线）

| 存量位置 | 触发时机 | 建议接入调用 |
| --- | --- | --- |
| `GuildHandler.editGuildNoticeOrPromotion` (`GuildHandler.java:262-279`) | `change5.changed()` 且 `handleIndex == 28561`（修改公告） | `l020.publishGuildNoticeChanged(guild.oid(), guild.id(), writerName, title, content)` |
| `GuildHandler.expelGuildMember` (`GuildHandler.java:304-322`) | `change9.changed()` 踢出成员事务提交后 | 先调用 `l020.onMemberKicked(change9.guild().oid(), change9.target())` 递增撤销纪元并清空队列，再对在籍成员发布 `0x2926` |
| `GuildHandler.leaveGuild` (`GuildHandler.java:333-356`) | `change10.changed()` 主动退会事务提交后 | 先调用 `l020.onMemberLeft(change10.guild().oid(), characterId)` 递增撤销纪元并清空队列，再对在籍成员发布 `0x2926` |
| `GuildHandler.disbandGuild` (`GuildHandler.java:281-298`) | `change8.changed()` 公会解散事务提交后 | 调用 `l020.onGuildDisbanded(guild2.oid(), formerMemberIds)` 失效全部前成员订阅纪元并清理水位 |
| `SoloGuildProgress` 触发器升级路径 (`SoloGuildProgress.java:71-80`, `attend`) | 角色登录初始化基线时 `primeGuildProgress(guildOid)`；消耗疲劳或签到事务提交后 | 调用 `l020.observeGuildProgress(guildOid, actorCharacterId, actorPlayerId)` 捕获 `p3_guild_level_I/U` 触发后的等级/XP 差值，自动推送 `0x3C05` 与 `0xBE91` |
| `SocialBadgePushDispatcher` 每会话短窗口合帧周期 | 周期性/窗口到期刷新会话推帧批次 | 调用 `l020.dispatchCoalescedBatch(characterId, nowMs)` 或 `l020.flushDue()`；连续 `0xBE91` 贡献增量自动累加合帧，`0x3C05` 与 `0xE33B` 关键状态无损保留 |

## 4. 双重防窃听撤销屏障不变量

1. **屏障 1（入队前 + 即时撤销）**：入队时只读查询 `guild_member JOIN game_guild` 过滤非在籍会话，并为每帧打上 `(guildOid, revocationEpoch)` 邮戳；退会、被踢或解散时立即递增 `revocationEpoch`、清零会话公会脏位并清除全部待发帧。
2. **屏障 2（出队前二次断言）**：每帧出队写入网络前，再次校验 `frame.revocationEpoch == session.revocationEpoch`，并执行只读 SQL `SELECT 1 FROM guild_member m JOIN game_guild g ON g.id = m.guild_id WHERE m.character_id = ? AND m.guild_id = ? LIMIT 1`；即使撤销回调晚于数据库提交，前成员收到的后续推帧数仍严格为 `0`。

---

<!-- Merged from PR #895 -->

# L020 好友师徒零信任推帧桥接挂载清单

> **零冲突写锁声明**：本模块全部生产代码仅位于 `server-source/src/main/java/org/jfzr/expansion/l020/`，测试仅位于 `server-source/src/test/java/org/jfzr/expansion/L020FriendPrivacyAndStormTest.java`，挂载清单仅记录于本文件；不修改任何存量共享 `.java` 文件及禁区文件。

## 1. 生产启动期挂载调用行

在服务启动组装 `GameContext` 之后（例如 `org.jfzr.Bootstrap` 启动完成并持有 `GameContext gameContext` 时）执行：

```java
// 挂载好友/师徒零信任推帧桥接（内部只读调用 P12SocialService 与 P12FriendMentorService 静态注册口）
org.jfzr.expansion.l020.L020FriendMentorPushModule l020PushModule =
    org.jfzr.expansion.l020.L020FriendMentorPushModule.install(gameContext);
```

### 内部接线明细（由 `L020FriendMentorPushModule.mount()` 自动完成）

| 目标服务 | 调用方法 | 注入能力 |
| :--- | :--- | :--- |
| `org.jfzr.feature.P12SocialService` | `setSocialPresenceLookup(...)` | 基于 `SessionManager` 的在线角色/账号视图，自动屏蔽隐身目标，防止 `ChannelId`/`ChannelName`/`CurrentStageHash` 泄露 |
| `org.jfzr.feature.P12SocialService` | `setSocialPacketPusher(...)` | 零信任校验（双向现存好友 + 双向账号黑名单 + 隐身检查）+ 每角色 10 秒滑动冷却消抖 + 尾部状态合并 |
| `org.jfzr.feature.P12FriendMentorService` | `setPushHook(...)` | 接管师徒推帧钩子：`0xEBEA` 走逐字节编码器，`48288`/`57063` 走 `P12BinaryWireCodec`，并校验双向账号黑名单 |

### 角色上线与停机钩子

1. **角色进入游戏并完成会话绑定后**：
   ```java
   org.jfzr.feature.P12SocialService.onCharacterOnline(
       new org.jfzr.data.dao.P12WaveStateDao(gameContext.database()), session);
   ```
2. **定时刷新尾部合并态（可选，建议每 1 秒调度一次）**：
   ```java
   l020PushModule.flushDue();
   ```
3. **优雅停机清理**：
   ```java
   l020PushModule.uninstall();
   ```

## 2. S2C 协议闭环与零信任策略矩阵

| Opcode (Hex / Dec) | 协议名称 | 编解码来源 | 零信任过滤与消抖策略 |
| :--- | :--- | :--- | :--- |
| `0xFE6F` / `65135` | `FriendSystem::UpdateBestFriendOnLine` | `P12BinaryWireCodec` | 双向现存挚友 + 双向账号黑名单（`p12_social_block` + `p12_friend_relation`）+ 隐身拦截 + 每角色 10s 滑动冷却消抖 |
| `0x11B4` / `4532` | `FriendSystem::ChangeFriendInfo` | `P12BinaryWireCodec` | 双向现存好友 + 双向账号黑名单 + 隐身拦截 + `OnLine`/`Memo` 每角色 10s 滑动冷却消抖 |
| `0x6F0E` / `28430` | `FriendSystem::ChangeFriendApplyInfo` | `P12BinaryWireCodec` | 双向账号黑名单拦截 |
| `0xEBEA` / `60394` | `FriendSystem::MentoringInfoChange` | `L020MentoringInfoChangeCodec` (`Type:i32` + `Value:wstring`) | 双向账号黑名单拦截 + 逐字节对齐 `p12_s2c_catalog.tsv` 第 370 行 |
| `0x9E66` / `40550` | `FriendSystem::InitFriend` | `P12BinaryWireCodec` | 双向现存好友 + 双向账号黑名单 + 隐身拦截，严防泄露 `ChannelId`/`ChannelName`/`CurrentStageHash` |

## 3. 验证入口

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l020-tc server-source/src/test/java/org/jfzr/expansion/L020FriendPrivacyAndStormTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l020-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L020FriendPrivacyAndStormTest
```

---

# L020 日常待办与战令实时推帧挂钩清单

本清单登记 `org.jfzr.expansion.l020.L020DailyBattlePassPushModule` 在共享链路中的只读挂钩点与会话生命周期接线。按照 200 路并发零冲突写锁约束，本批次不修改存量共享 `.java` 文件及任何 Astra 禁区文件（如 `DailyTimer.java`），集成阶段仅需按以下真实符号接入只读调用。

## 启动期装配与统一调度（禁止在定时器线程同步读 SQLite）

```java
// 默认 autoSchedule = false，不自建隐藏守护线程；由外部统一调度器周期调用 flushDue()
// 可选注入独立只读 Executor（例如 battlePassReadExecutor），将 0xF95E 的 SQLite 只读查询与定时器刷出彻底解耦
org.jfzr.expansion.l020.L020DailyBattlePassPushModule l020Push =
    new org.jfzr.expansion.l020.L020DailyBattlePassPushModule(
        org.jfzr.expansion.l020.L020DailyBattlePassCoalescer.DEFAULT_WINDOW_MILLIS,
        java.time.Clock.systemUTC(),
        gameContext::sendPacket,
        new org.jfzr.expansion.l020.L020FramePrivacyGuard(),
        false,
        battlePassReadExecutor,
        org.jfzr.expansion.l020.L020DailyBattlePassPushModule::buildBattlePassSyncPacket);
scheduler.scheduleAtFixedRate(l020Push::flushDue, 50L, 50L, java.util.concurrent.TimeUnit.MILLISECONDS);
```

## 挂钩点 1：副本结算提交后实时推送（上游真实调用 `DailyMissionSync.forStageSettlement`）

生产链路不调用 `DailyMissionSync.stageCleared`（零调用死入口），实际副本结算通过 `DailyMissionSync.forStageSettlement` 在事务内写入日常进度，存在两处真实上游入口：

1. **`server-source/src/main/java/org/jfzr/game/StageSettlementSync.java`**
   - **上游调用链**：`prepareAtomicOpen(...)` 第 79 行调用 `DailyMissionSync.forStageSettlement(context)` 并在 `rewards.prepareOpen(...)` 事务中提交日常进度。
   - **挂钩位置**：`open(Session session)` 第 66 行 `var character = context.characters().findById(role);` 之后（事务已提交）。
   - **可编译只读挂钩代码（仅引用真实在域变量 `context`、`session`、`character`）**：

```java
l020Push.onStageSettlementCommitted(context, session, character != null ? character.name() : "", true);
```

2. **`server-source/src/main/java/org/jfzr/handler/StageClearRewards.java`**
   - **上游调用链**：`commitStageClear(...)` 第 148 行调用 `var daily = DailyMissionSync.forStageSettlement(game.ctx);` 并在 `commit(...)` 事务中记录 `STAGE_CLEAR` 日常进度。
   - **挂钩位置**：`publishClearUpdates(GameHandler game, Session session, CharacterDao.Character character, String stageId, String runId, ClearCommitResult result)` 第 426 行 `dispatchPostClearRankingAndMentorHooks(...)` 之后（仅在 `result.committed()` 为 `true` 时触发）。
   - **可编译只读挂钩代码（仅引用真实在域变量 `game`、`session`、`character`）**：

```java
l020Push.onStageSettlementCommitted(game.ctx, session, character.name(), true);
```

- **契约与不变量**：
  - 仅在副本进度事务已提交后调用，对 SQLite 保持 100% 只读（`BattlePassRewardService.buildSyncBattlePassPush` 在业务工作线程或独立只读 `Executor` 执行，绝不在 `flushDue()` 定时线程同步读库）。
  - 内部经无竞态 `L020DailyBattlePassCoalescer`（`batches.compute` 同桶原子临界区）按会话 50ms 短窗口合帧，并经 `L020FramePrivacyGuard` 校验 `(sessionId, accountId, characterId, bindingEpoch)` 与 `!session.isRevoked()`，单会话严格保序 `0x8F32 -> 0x0E58 -> 0x5584 -> 0xF95E`。

## 挂钩点 2：日常待办领奖后仅刷新战令（严禁重复下发 `0x5584`）

- **目标文件**：`server-source/src/main/java/org/jfzr/feature/DailyMissionSync.java`
- **位置**：`claimDailyMissions(GameContext gameContext, Session clientSession, DailyMissionService missions, long owner, int missionType, java.util.List<String> ids)`（第 84-115 行），第 114 行 `gameContext.sendPacket(clientSession, achievementPacket(missions.achievement(owner)));` 之后。
- **可编译只读挂钩代码（仅引用真实在域变量 `complete`、`gameContext`、`clientSession`）**：

```java
if (!complete.isEmpty()) {
  l020Push.onDailyTodoClaimed(gameContext, clientSession);
}
```

- **契约与不变量**：
  - `claimDailyMissions` 第 113 行已直发 `DailyMissionWire.complete(complete, missions.now())`（`0x5584`），因此 `l020Push.onDailyTodoClaimed(...)` 内部强制传入 `completedIds = List.of()`，**仅入队 `0xF95E` 战令刷新**（必要时附带变更后的 `0x0E58`），彻底消除重复 `0x5584`。
  - 短窗口内连续领取多条待办时，多次 `0xF95E` 自动合并为最新单帧，不阻塞定时刷出线程。

## 职责边界：`onDailyAccepted`（`0x8F32`）与 `DailyMissionSync.tryHandle:L235-L237`

- `DailyMissionSync.tryHandle` 第 235-237 行在收到客户端 `0xff4c` 接取请求时，已直接执行 `gameContext.sendPacket(clientSession, DailyMissionWire.accepted(accepted))` 下发 `0x8F32`。
- 因此**严禁**在第 237 行之后重复挂载 `l020Push.onDailyAccepted(...)`；`onDailyAccepted` 仅用于服务端自动接取/周期激活等未直发 `0x8F32` 的增量推帧场景（或未来显式替换直发路径时使用）。

## 会话生命周期、隐私门禁与回滚

- **角色绑定 / 切角**：角色选中完成（`accountId > 0 && characterId > 0`）后调用 `l020Push.bindSession(session)`；切角时调用 `l020Push.onCharacterSwitch(session)`（清空旧角色待发批次并递增 `bindingEpoch`，防止 50ms 窗口内跨角色错投）。
- **会话断开 / 解绑**：断线或解绑角色时调用 `l020Push.onSessionUnbind(session)`（同时解除 `L020FramePrivacyGuard` 活跃绑定并清空未刷出脏位）。
- **回滚方式**：移除上述只读调用并执行 `git revert` 即可完全恢复至挂钩前状态，无任何数据库 Schema 或存量共享 `.java` 文件副作用。

---

<!-- Merged from r4-wt-6 -->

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

---

<!-- Merged from PR #886 -->

# L020 只读挂载清单：公会 4 条轻量实时推帧与退会防窃听撤销屏障

> 本文件为只读挂载登记清单，遵循 200 路并发零冲突写锁约定，不直接修改任何存量共享 `.java` 文件。

## 1. 扩展模块归属

| 文件路径 | 职责 |
| --- | --- |
| `server-source/src/main/java/org/jfzr/expansion/l020/L020GuildPushCodec.java` | 逐字节编解码 `0x3C05`、`0x2926`、`0xBE91`、`0xE33B`，严格对齐 `p12_s2c_catalog.tsv` |
| `server-source/src/main/java/org/jfzr/expansion/l020/L020GuildPushQueue.java` | 每会话短窗口合帧队列、脏位管理与撤销纪元（`revocationEpoch`）隔离状态 |
| `server-source/src/main/java/org/jfzr/expansion/l020/L020GuildPushModule.java` | 触发器升级/贡献差值侦测、双阶段防窃听撤销屏障与在线在籍成员实时推帧编排 |
| `server-source/src/test/java/org/jfzr/expansion/L020GuildIsolationPushTest.java` | 确定性红队测试：字节契约、触发器升级实时推送、短窗口合帧、踢出/退会/解散及竞态窗口 0 帧泄露 |

## 2. 协议字节契约（对齐 `p12_s2c_catalog.tsv`）

| Opcode (Hex / Dec) | 目录行 | 消息名 | 字段顺序与线类型 |
| --- | --- | --- | --- |
| `0x3C05` / `15365` | L393 | `GuildSystem::MyGuildInfoChanged` | `ChangeType(i32)`, `ChangeName(i32)`, `StrValue(wstring)`, `BoolValue(bool)`, `IntValue(u32)` |
| `0x2926` / `10534` | L388 | `GuildSystem::MemberInfoChanged` | `GuildId(wstring)`, `PlayerId(wstring)`, `ChangeName(i32)`, `ChangeValue(wstring)`, `CauseEnum(u32)` |
| `0xBE91` / `48785` | L428 | `GuildSystem::NoticeGuildContribution` | `PlayerId(wstring)`, `DeltaPoint(u32)` |
| `0xE33B` / `58171` | L438 | `GuildSystem::GuildNoticeChanged` | `guildId(wstring)`, `playerId(wstring)`, `title(wstring)`, `content(wstring)` |

## 3. 存量入口只读挂载点（集成阶段接线）

| 存量位置 | 触发时机 | 建议接入调用 |
| --- | --- | --- |
| `GuildHandler.editGuildNoticeOrPromotion` (`GuildHandler.java:262-279`) | `change5.changed()` 且 `handleIndex == 28561`（修改公告） | `l020.publishGuildNoticeChanged(guild.oid(), guild.id(), writerName, title, content)` |
| `GuildHandler.expelGuildMember` (`GuildHandler.java:304-322`) | `change9.changed()` 踢出成员事务提交后 | 先调用 `l020.onMemberKicked(change9.guild().oid(), change9.target())` 递增撤销纪元并清空队列，再对在籍成员发布 `0x2926` |
| `GuildHandler.leaveGuild` (`GuildHandler.java:333-356`) | `change10.changed()` 主动退会事务提交后 | 先调用 `l020.onMemberLeft(change10.guild().oid(), characterId)` 递增撤销纪元并清空队列，再对在籍成员发布 `0x2926` |
| `GuildHandler.disbandGuild` (`GuildHandler.java:281-298`) | `change8.changed()` 公会解散事务提交后 | 调用 `l020.onGuildDisbanded(guild2.oid(), formerMemberIds)` 失效全部前成员订阅纪元并清理水位 |
| `SoloGuildProgress` 触发器升级路径 (`SoloGuildProgress.java:71-80`, `attend`) | 角色登录初始化基线时 `primeGuildProgress(guildOid)`；消耗疲劳或签到事务提交后 | 调用 `l020.observeGuildProgress(guildOid, actorCharacterId, actorPlayerId)` 捕获 `p3_guild_level_I/U` 触发后的等级/XP 差值，自动推送 `0x3C05` 与 `0xBE91` |
| `SocialBadgePushDispatcher` 每会话短窗口合帧周期 | 周期性/窗口到期刷新会话推帧批次 | 调用 `l020.dispatchCoalescedBatch(characterId, nowMs)` 或 `l020.flushDue()`；连续 `0xBE91` 贡献增量自动累加合帧，`0x3C05` 与 `0xE33B` 关键状态无损保留 |

## 4. 双重防窃听撤销屏障不变量

1. **屏障 1（入队前 + 即时撤销）**：入队时只读查询 `guild_member JOIN game_guild` 过滤非在籍会话，并为每帧打上 `(guildOid, revocationEpoch)` 邮戳；退会、被踢或解散时立即递增 `revocationEpoch`、清零会话公会脏位并清除全部待发帧。
2. **屏障 2（出队前二次断言）**：每帧出队写入网络前，再次校验 `frame.revocationEpoch == session.revocationEpoch`，并执行只读 SQL `SELECT 1 FROM guild_member m JOIN game_guild g ON g.id = m.guild_id WHERE m.character_id = ? AND m.guild_id = ? LIMIT 1`；即使撤销回调晚于数据库提交，前成员收到的后续推帧数仍严格为 `0`。

---

<!-- Merged from PR #895 -->

# L020 好友师徒零信任推帧桥接挂载清单

> **零冲突写锁声明**：本模块全部生产代码仅位于 `server-source/src/main/java/org/jfzr/expansion/l020/`，测试仅位于 `server-source/src/test/java/org/jfzr/expansion/L020FriendPrivacyAndStormTest.java`，挂载清单仅记录于本文件；不修改任何存量共享 `.java` 文件及禁区文件。

## 1. 生产启动期挂载调用行

在服务启动组装 `GameContext` 之后（例如 `org.jfzr.Bootstrap` 启动完成并持有 `GameContext gameContext` 时）执行：

```java
// 挂载好友/师徒零信任推帧桥接（内部只读调用 P12SocialService 与 P12FriendMentorService 静态注册口）
org.jfzr.expansion.l020.L020FriendMentorPushModule l020PushModule =
    org.jfzr.expansion.l020.L020FriendMentorPushModule.install(gameContext);
```

### 内部接线明细（由 `L020FriendMentorPushModule.mount()` 自动完成）

| 目标服务 | 调用方法 | 注入能力 |
| :--- | :--- | :--- |
| `org.jfzr.feature.P12SocialService` | `setSocialPresenceLookup(...)` | 基于 `SessionManager` 的在线角色/账号视图，自动屏蔽隐身目标，防止 `ChannelId`/`ChannelName`/`CurrentStageHash` 泄露 |
| `org.jfzr.feature.P12SocialService` | `setSocialPacketPusher(...)` | 零信任校验（双向现存好友 + 双向账号黑名单 + 隐身检查）+ 每角色 10 秒滑动冷却消抖 + 尾部状态合并 |
| `org.jfzr.feature.P12FriendMentorService` | `setPushHook(...)` | 接管师徒推帧钩子：`0xEBEA` 走逐字节编码器，`48288`/`57063` 走 `P12BinaryWireCodec`，并校验双向账号黑名单 |

### 角色上线与停机钩子

1. **角色进入游戏并完成会话绑定后**：
   ```java
   org.jfzr.feature.P12SocialService.onCharacterOnline(
       new org.jfzr.data.dao.P12WaveStateDao(gameContext.database()), session);
   ```
2. **定时刷新尾部合并态（可选，建议每 1 秒调度一次）**：
   ```java
   l020PushModule.flushDue();
   ```
3. **优雅停机清理**：
   ```java
   l020PushModule.uninstall();
   ```

## 2. S2C 协议闭环与零信任策略矩阵

| Opcode (Hex / Dec) | 协议名称 | 编解码来源 | 零信任过滤与消抖策略 |
| :--- | :--- | :--- | :--- |
| `0xFE6F` / `65135` | `FriendSystem::UpdateBestFriendOnLine` | `P12BinaryWireCodec` | 双向现存挚友 + 双向账号黑名单（`p12_social_block` + `p12_friend_relation`）+ 隐身拦截 + 每角色 10s 滑动冷却消抖 |
| `0x11B4` / `4532` | `FriendSystem::ChangeFriendInfo` | `P12BinaryWireCodec` | 双向现存好友 + 双向账号黑名单 + 隐身拦截 + `OnLine`/`Memo` 每角色 10s 滑动冷却消抖 |
| `0x6F0E` / `28430` | `FriendSystem::ChangeFriendApplyInfo` | `P12BinaryWireCodec` | 双向账号黑名单拦截 |
| `0xEBEA` / `60394` | `FriendSystem::MentoringInfoChange` | `L020MentoringInfoChangeCodec` (`Type:i32` + `Value:wstring`) | 双向账号黑名单拦截 + 逐字节对齐 `p12_s2c_catalog.tsv` 第 370 行 |
| `0x9E66` / `40550` | `FriendSystem::InitFriend` | `P12BinaryWireCodec` | 双向现存好友 + 双向账号黑名单 + 隐身拦截，严防泄露 `ChannelId`/`ChannelName`/`CurrentStageHash` |

## 3. 验证入口

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l020-tc server-source/src/test/java/org/jfzr/expansion/L020FriendPrivacyAndStormTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l020-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L020FriendPrivacyAndStormTest
```

---

<!-- PR #872 -->

# L020 敏感帧脱敏与受众 OID 零信任门卫接线清单

## 1. 模块位置

- 生产代码：`server-source/src/main/java/org/jfzr/expansion/l020/L020FramePrivacyGuard.java`
- 回归测试：`server-source/src/test/java/org/jfzr/expansion/L020FramePrivacyGuardTest.java`

## 2. 次日 `FramePrivacy.sensitive` 1 行委派接线

在 `server-source/src/main/java/org/jfzr/protocol/FramePrivacy.java` 的 `sensitive(int op)` 中加入以下 1 行前置委派：

```java
if (org.jfzr.expansion.l020.L020FramePrivacyGuard.isSensitive(op)) return true;
```

接入后效果：
- `GameContext.java:308`、`GameFrameJournal.java:46`、`SessionPreparation.java:41` 与 `ConnectionHandler.java:323/342` 均经由 `FramePrivacy.sensitive` / `FramePrivacy.preview` 自动覆盖全部 18 条 L020 敏感帧，在开启 `jfzr.diagnostics.frames` 后一律输出 `[redacted]`。
- 原有 11 条登录/凭据敏感 opcode 保持不变。

## 3. 次日下发链与会话生命周期接线点（供集成阶段按需启用）

1. **会话绑定（`SessionManager` / 角色选择完成处）**：
   - 在角色选择完成且 `accountId > 0 && characterId > 0` 后调用 `guard.bindSession(session)` 获取 `AudienceSubject(accountId, characterId, sessionEpoch)`。
2. **会话解绑（`SessionManager.remove` / 角色切出 / 断线清理处）**：
   - 调用 `guard.unbindSession(session)`，立即令旧 `sessionEpoch` 失效。
3. **受众零信任下发（`GameMessageDelivery` 推帧入口）**：
   - 使用 `guard.guardedSend(targetSession, expectedSubject, packet, delivery::sendPacket)` 执行 fail-closed 拦截，并可通过 `guard.metrics()` 采集只读审计计数。

## 4. L020 全部 18 条敏感 Opcode 清单

全部 18 条 opcode 均核对自 `server-source/src/main/resources/p12_s2c_catalog.tsv` 与 `opcodes.csv`，与既有 `FramePrivacy.sensitive` 11 条鉴权协议交集为 0：

| # | 分类 | Opcode (Dec) | Opcode (Hex) | 系统与消息名 | 主要敏感字段 |
|---|------|--------------|--------------|--------------|--------------|
| 1 | 社交/好友 | 4532 | `0x11B4` | `FriendSystem::ChangeFriendInfo` | `FriendName`, `Value1` |
| 2 | 社交/好友 | 6376 | `0x18E8` | `FriendSystem::UpdateBestFriendGiftCount` | `TargetAccountId`, `RequesterAccountId` |
| 3 | 社交/好友 | 21816 | `0x5538` | `FriendSystem::BestFriendList` | `OidAccount`, `AccountId`, `Memo` |
| 4 | 社交/好友 | 28430 | `0x6F0E` | `FriendSystem::ChangeFriendApplyInfo` | `OidFriend_Apply`, `Value1` |
| 5 | 社交/好友 | 40550 | `0x9E66` | `FriendSystem::InitFriend` | `CharacterName`, `ChannelId`, `ChannelName` |
| 6 | 社交/好友 | 65135 | `0xFE6F` | `FriendSystem::UpdateBestFriendOnLine` | `TargetAccountId`, `IsOnLine` |
| 7 | 公会 | 10534 | `0x2926` | `GuildSystem::MemberInfoChanged` | `GuildId`, `PlayerId`, `ChangeValue` |
| 8 | 公会 | 15365 | `0x3C05` | `GuildSystem::MyGuildInfoChanged` | `StrValue`, `ChangeName` |
| 9 | 公会 | 15682 | `0x3D42` | `GuildSystem::GuildMasterChanged` | `GuildId`, `CurrentMasterId`, `NewMasterId` |
| 10 | 公会 | 48785 | `0xBE91` | `GuildSystem::NoticeGuildContribution` | `PlayerId`, `DeltaPoint` |
| 11 | 公会 | 58171 | `0xE33B` | `GuildSystem::GuildNoticeChanged` | `guildId`, `playerId`, `title`, `content` |
| 12 | 待办 | 3672 | `0x0E58` | `DailyTodoSystem::ActiveDailyTodoChanged` | `PlayerId`, `ChangeConditions` |
| 13 | 待办 | 21892 | `0x5584` | `DailyTodoSystem::DailyTodoComplete` | `CompleteIds`, `CompletedTime` |
| 14 | 待办 | 36658 | `0x8F32` | `DailyTodoSystem::AcceptedDailyTodo` | `AcceptedConditions` |
| 15 | 成就 | 16947 | `0x4233` | `(Root)::PartialListPlayersDailyTodoAchievement` | `AccountId`, `PlayerId`, `DailyTodoAchievement` |
| 16 | 成就/称号 | 58618 | `0xE4FA` | `TitleSystem::ChangeTitleSubGroupStepReward` | `SubGroupId`, `NewStep` |
| 17 | 图鉴 | 40885 | `0x9FB5` | `CollectionSystem::SyncItemCollectionInfo` | `ItemCollectionList` |
| 18 | 图鉴 | 43500 | `0xA9EC` | `CollectionSystem::SummonNpcCollectCountsChanged` | `NpcId`, `Count` |

## 5. 回滚方案

- 若次日接线后需回滚，仅需移除 `FramePrivacy.sensitive(int op)` 中新增的 1 行 `L020FramePrivacyGuard.isSensitive(op)` 委派调用即可恢复原状，不影响存量登录/凭据脱敏。
