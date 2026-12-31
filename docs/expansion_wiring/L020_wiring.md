# L020 统一社交实时推帧与隐私门禁接线清单

> **200 路并发写锁声明**：L020 全部生产代码收敛于 `server-source/src/main/java/org/jfzr/expansion/l020/`，测试位于 `server-source/src/test/java/org/jfzr/expansion/L020*Test.java`，本文件为唯一权威集成接线文档，所有引用的存量类、方法签名、可见性与行号均核对自基线 `c76e293b7`。

## 1. 总路由 2 行注册清单（集成入口）

### 1.1 启动装配与统一刷出（`org.jfzr.Bootstrap` / `GameContext` 初始化完成后）

```java
org.jfzr.expansion.l020.L020SocialPushFacade l020Push = org.jfzr.expansion.l020.L020SocialPushFacade.install(gameContext);
scheduler.scheduleAtFixedRate(l020Push::flushDue, 50L, 50L, java.util.concurrent.TimeUnit.MILLISECONDS);
```

- `L020SocialPushFacade.install(gameContext)` 内部创建单一权威 `L020FramePrivacyGuard`，并自动装配全部 4 套推送子模块（称号/图鉴 `SocialBadgePushDispatcher`、每日待办/战令 `L020DailyBattlePassPushModule`、公会 `L020GuildPushModule`、好友/师徒 `L020FriendMentorPushModule`），所有出队帧统一经 `gameContext::sendPacket`（公开方法 `GameContext.java:L170`，不直接访问 package-private 的 `GameMessageDelivery.sendPacket`）与同一 `L020FramePrivacyGuard` 校验后下发。
- 停机阶段调用 `l020Push.close()` 统一释放调度资源、卸载 `P12SocialService`/`P12FriendMentorService` 静态钩子并解绑全部会话。

### 1.2 诊断日志脱敏委派（`server-source/src/main/java/org/jfzr/protocol/FramePrivacy.java`）

在 `FramePrivacy.sensitive(int op)`（`FramePrivacy.java:L12-L25`）顶部加入 1 行前置委派：

```java
if (org.jfzr.expansion.l020.L020FramePrivacyGuard.isSensitive(op)) return true;
```

- 接入后，`GameContext.java:L312`、`GameFrameJournal.java:L48`、`SessionPreparation.java:L48` 与 `ConnectionHandler.java:L509,L536` 均经由 `FramePrivacy.sensitive` / `FramePrivacy.preview` 自动覆盖全部 **23 条** L020 及关联敏感帧；开启 `jfzr.diagnostics.frames=true` 后一律输出 `[redacted]`。
- 原有 `FramePrivacy.java:L12-L25` 中的 **18 条**基线敏感协议（登录认证/频道交接 4 条、账号选项 3 条、二级密码 4 条、邮件 7 条）保持不变，与 L020 23 条集合交集为 0。

---

## 2. 会话生命周期统一接线（单入口联动 4 套子模块）

| 存量位置 | 可见性与签名 | 触发时机 | 接线代码 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `org/jfzr/handler/RoleSelection.java:L133,L174` | `static void onSelectPlayer(GameHandler game, Session clientSession, Packet packet)` | 第 174 行 `clientSession.selectCharacter(currentCharacter);` 之后 | `l020Push.onCharacterSwitch(clientSession);` | 先 fail-closed 撤销旧纪元并清空 4 套子模块缓冲，再绑定新角色纪元；首登与切角均可直接调用 |
| `org/jfzr/handler/RoleSelection.java:L174` 之后（好友上线广播） | `P12SocialService.onCharacterOnline(...)` | 角色完成进服绑定后 | `org.jfzr.feature.P12SocialService.onCharacterOnline(new org.jfzr.data.dao.P12WaveStateDao(game.ctx.database()), clientSession);` | 经已挂载的 `L020FriendMentorPushModule` 零信任推送 `0x11B4` / `0xFE6F` / `0x9E66` |
| `org/jfzr/handler/SessionGatewayRouter.java:L446,L450` | package-private `static void detachCharacterRuntime(GameHandler game, Session session[, boolean persistSharedState])` | 角色解绑或连接断开时（**必须在 `org.jfzr.handler` 包内调用**） | `l020Push.onSessionUnbind(session);` | 立即撤销隐私门禁纪元并清空 4 套子模块待发缓冲，保证 0 帧残留误投 |

> 若仅需单向手动受众校验下发（不经由合帧器），可直接调用 `l020Push.privacyGuard().guardedSend(targetSession, expectedSubject, packet, gameContext::sendPacket)`；严禁引用 `GameMessageDelivery.sendPacket`（`GameMessageDelivery.java:L87`，package-private）。

---

## 3. 各业务域只读挂钩点（核对自 `c76e293b7` 实码）

### 3.1 称号与图鉴（`l020Push.badges()`，6 条 S2C）

| 触发时机 | 接线代码 | 协议与合帧策略 |
| :--- | :--- | :--- |
| 称号子分组达成（只读） | `l020Push.badges().publishCompleteTitleSubGroup(session.id(), session.accountId(), session.characterId(), subGroupId);` | `0x297C` 关键解锁有序队列（不丢弃、不乱序） |
| 称号阶段奖励推进（只读） | `l020Push.badges().publishChangeTitleSubGroupStepReward(session.id(), session.accountId(), session.characterId(), subGroupId, newStep);` | `0xE4FA` 关键解锁有序队列（不丢弃、不乱序） |
| 角色活跃称号刷新（只读） | `l020Push.badges().markActiveTitlesDirty(session.id(), session.accountId(), session.characterId(), accountId, playerId, groupId, titles);` | `0xEC12` 按 `GroupId` 150ms 窗口合并最新快照 |
| 道具/外观/召唤图鉴点亮（只读） | `l020Push.badges().markItemCollectionDirty(...)` / `markAppearanceCollectionDirty(...)` / `markSummonNpcCountDirty(...)` | `0x9FB5` / `0xE093` / `0xA9EC` 150ms 短窗口合帧 |

### 3.2 每日待办与战令（`l020Push.dailyBattlePass()`，4 条 S2C）

| 存量位置 | 触发时机 | 接线代码 | 契约说明 |
| :--- | :--- | :--- | :--- |
| `org/jfzr/feature/DailyMissionSync.java:L60-L70`（`forStageSettlement`，由 `StageSettlementSync.java:L79` 与 `StageClearRewards.java:L148` 调用）及 `stageCleared`（`:L256-L275`） | 副本结算提交 `DailyMissionService.record(...)` 后 | `l020Push.dailyBattlePass().onStageCleared(gameContext, clientSession, playerId, changedStates, newlyCompletedIds, pointsChanged);` | 事务提交后只读查询战令，合帧窗口内严格保证 `0x8F32 -> 0x0E58 -> 0x5584 -> 0xF95E` 顺序 |
| `org/jfzr/feature/DailyMissionSync.java:L84-L115`（`claimDailyMissions`） | 第 114 行发送 `achievementPacket` 之后（`!complete.isEmpty()`） | `l020Push.dailyBattlePass().onDailyTodoClaimed(gameContext, clientSession, playerId, changedStates, java.util.List.of(), missions.now());` | 第 113 行已发送 `DailyMissionWire.complete(complete, missions.now())`（`0x5584`），此处 `completedIds` 传 `List.of()` 避免重复下发 `0x5584` |

### 3.3 公会轻量实时推帧与防窃听撤销屏障（`l020Push.guild()`，4 条 S2C）

| 存量位置 | 真实变量与触发时机 | 接线代码 |
| :--- | :--- | :--- |
| `org/jfzr/game/GuildHandler.java:L263-L280`（`editGuildNoticeOrPromotion`） | `if (change5.changed() && handleIndex == 28561)` | `l020Push.guild().publishGuildNoticeChanged(change5.guild().oid(), change5.guild().id(), writerName, text(lookup, "Title"), text(lookup, "Content"));` |
| `org/jfzr/game/GuildHandler.java:L282-L297`（`disbandGuild`） | `GuildDao.Dissolution dissolution = this.dao.breakup(characterId, text(lookup, "GuildId"));` 且 `dissolution.changed()` | `l020Push.guild().onGuildDisbanded(dissolution.guild().oid(), dissolution.members().stream().map(GuildDao.DissolvedMember::character).toList());` |
| `org/jfzr/game/GuildHandler.java:L303-L321`（`expelGuildMember`） | `if (change9.changed())` 踢出提交后 | 先调用 `l020Push.guild().onMemberKicked(change9.guild().oid(), change9.target());` 递增撤销纪元并清队，再对在籍成员发布 `0x2926` |
| `org/jfzr/game/GuildHandler.java:L332-L355`（`leaveGuild`） | `if (change10.changed())` 主动退会提交后 | 先调用 `l020Push.guild().onMemberLeft(change10.guild().oid(), characterId);` 递增撤销纪元并清队，再对在籍成员发布 `0x2926` |
| `org/jfzr/feature/SoloGuildProgress.java:L71-L80`（`p3_guild_level_I/U` 触发器路径） | 登录基线 `primeGuildProgress(guildOid)`；消耗疲劳或签到事务提交后 | `l020Push.guild().observeGuildProgress(guildOid, actorCharacterId, actorPlayerId);` 自动侦测等级/XP 差值并推送 `0x3C05` 与 `0xBE91` |

- **双重防窃听屏障 + 统一隐私门禁**：入队过滤 `guild_member JOIN game_guild` 并加盖 `(guildOid, revocationEpoch, audienceSubject)`；出队二次校验撤销纪元、实时只读 SQL 在籍状态，并经共享 `L020FramePrivacyGuard.guardedSend(...)` 下发，前成员在任何竞态窗口严格 0 帧泄露。

### 3.4 好友与师徒零信任推帧桥接（`l020Push.friendMentor()`，4 条目标 + 关联 `0x9E66`）

由 `L020SocialPushFacade.install(gameContext)` 自动调用 `L020FriendMentorPushModule.mount()` 完成以下静态注册，无需手工重复接线：

| 目标服务 | 注册方法 | 注入能力 |
| :--- | :--- | :--- |
| `org.jfzr.feature.P12SocialService` | `setSocialPresenceLookup(...)` | 基于 `SessionManager` 的在线视图，自动屏蔽隐身目标，防止 `ChannelId`/`ChannelName`/`CurrentStageHash` 泄露 |
| `org.jfzr.feature.P12SocialService` | `setSocialPacketPusher(...)` | 双向好友 + 双向账号黑名单（`p12_social_block` + `p12_friend_relation`）+ 隐身校验 + 10s 滑动冷却消抖 + 共享 `L020FramePrivacyGuard` |
| `org.jfzr.feature.P12FriendMentorService` | `setPushHook(...)` | 接管师徒推帧钩子（`0xEBEA` 走 `L020MentoringInfoChangeCodec`，双向黑名单拦截 + 共享 `L020FramePrivacyGuard`） |

---

## 4. L020 权威 23 条敏感 Opcode 清单（`L020FramePrivacyGuard.sensitiveOpcodes()`）

全部 23 条协议（**18 条 L020 目标协议 + 5 条关联保留协议**）均核对自 `p12_s2c_catalog.tsv`，与 `FramePrivacy.java:L12-L25` 既有 18 条基线协议交集为 0：

| # | 分组 | Opcode (Hex) | Opcode (Dec) | 协议名称 | 归属模块 |
|---:|------|--------------|-------------:|----------|----------|
| 1 | L020 目标·好友/师徒 | `0x11B4` | 4532 | `FriendSystem::ChangeFriendInfo` | `L020FriendMentorPushModule` |
| 2 | L020 目标·好友/师徒 | `0x6F0E` | 28430 | `FriendSystem::ChangeFriendApplyInfo` | `L020FriendMentorPushModule` |
| 3 | L020 目标·好友/师徒 | `0xFE6F` | 65135 | `FriendSystem::UpdateBestFriendOnLine` | `L020FriendMentorPushModule` |
| 4 | L020 目标·好友/师徒 | `0xEBEA` | 60394 | `FriendSystem::MentoringInfoChange` | `L020FriendMentorPushModule` |
| 5 | L020 目标·公会 | `0x2926` | 10534 | `GuildSystem::MemberInfoChanged` | `L020GuildPushModule` |
| 6 | L020 目标·公会 | `0x3C05` | 15365 | `GuildSystem::MyGuildInfoChanged` | `L020GuildPushModule` |
| 7 | L020 目标·公会 | `0xBE91` | 48785 | `GuildSystem::NoticeGuildContribution` | `L020GuildPushModule` |
| 8 | L020 目标·公会 | `0xE33B` | 58171 | `GuildSystem::GuildNoticeChanged` | `L020GuildPushModule` |
| 9 | L020 目标·待办/战令 | `0x0E58` | 3672 | `DailyTodoSystem::ActiveDailyTodoChanged` | `L020DailyBattlePassPushModule` |
| 10 | L020 目标·待办/战令 | `0x5584` | 21892 | `DailyTodoSystem::DailyTodoComplete` | `L020DailyBattlePassPushModule` |
| 11 | L020 目标·待办/战令 | `0x8F32` | 36658 | `DailyTodoSystem::AcceptedDailyTodo` | `L020DailyBattlePassPushModule` |
| 12 | L020 目标·待办/战令 | `0xF95E` | 63838 | `BattlePassSystem::SyncBattlePass` | `L020DailyBattlePassPushModule` |
| 13 | L020 目标·称号/图鉴 | `0x297C` | 10620 | `TitleSystem::CompleteTitleSubGroup` | `SocialBadgePushDispatcher` |
| 14 | L020 目标·称号/图鉴 | `0xE4FA` | 58618 | `TitleSystem::ChangeTitleSubGroupStepReward` | `SocialBadgePushDispatcher` |
| 15 | L020 目标·称号/图鉴 | `0xEC12` | 60434 | `(Root)::PartialListPlayersActiveTitles` | `SocialBadgePushDispatcher` |
| 16 | L020 目标·称号/图鉴 | `0x9FB5` | 40885 | `CollectionSystem::SyncItemCollectionInfo` | `SocialBadgePushDispatcher` |
| 17 | L020 目标·称号/图鉴 | `0xE093` | 57491 | `CollectionSystem::SyncAppearanceChangeCollectionInfo` | `SocialBadgePushDispatcher` |
| 18 | L020 目标·称号/图鉴 | `0xA9EC` | 43500 | `CollectionSystem::SummonNpcCollectCountsChanged` | `SocialBadgePushDispatcher` |
| 19 | 关联保留·好友 | `0x18E8` | 6376 | `FriendSystem::UpdateBestFriendGiftCount` | `L020FramePrivacyGuard` |
| 20 | 关联保留·好友 | `0x5538` | 21816 | `FriendSystem::BestFriendList` | `L020FramePrivacyGuard` |
| 21 | 关联保留·好友 | `0x9E66` | 40550 | `FriendSystem::InitFriend` | `L020FriendMentorPushModule` |
| 22 | 关联保留·公会 | `0x3D42` | 15682 | `GuildSystem::GuildMasterChanged` | `L020FramePrivacyGuard` |
| 23 | 关联保留·成就 | `0x4233` | 16947 | `(Root)::PartialListPlayersDailyTodoAchievement` | `L020FramePrivacyGuard` |

---

## 5. 编译与全量回归验证命令

```bash
python3 server-source/build.py --build-dir /tmp/build_l020
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "/tmp/build_l020/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l020-tests \
  server-source/src/test/java/org/jfzr/expansion/L020FramePrivacyGuardTest.java \
  server-source/src/test/java/org/jfzr/expansion/L020TitleCollectionPushTest.java \
  server-source/src/test/java/org/jfzr/expansion/L020DailyBattlePassPushTest.java \
  server-source/src/test/java/org/jfzr/expansion/L020GuildIsolationPushTest.java \
  server-source/src/test/java/org/jfzr/expansion/L020FriendPrivacyAndStormTest.java

for cls in \
  L020FramePrivacyGuardTest \
  L020TitleCollectionPushTest \
  L020DailyBattlePassPushTest \
  L020GuildIsolationPushTest \
  L020FriendPrivacyAndStormTest; do
  LC_ALL=C.UTF-8 java -Xmx512m \
    -cp "/tmp/l020-tests:/tmp/build_l020/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
    "org.jfzr.expansion.${cls}"
done
```

## 6. 回滚方案

- 生产主流程当前对 `org.jfzr.expansion.l020` 零静态依赖；集成后如需回滚，仅需移除第 1 节中的总路由 2 行注册与 `FramePrivacy.sensitive` 1 行委派（以及业务挂钩调用）即可完全恢复原状，不影响存量数据库 Schema 与登录/凭据脱敏。
