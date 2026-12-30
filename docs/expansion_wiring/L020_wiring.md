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
