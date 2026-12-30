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
