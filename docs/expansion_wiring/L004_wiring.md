# L004 公会得分归属账本与榜单路由接入指南

## 1. 模块清单（独占包 `org.jfzr.expansion.l004`）

- `L004GuildScoreAttributionStore`：惰性创建 `l004_guild_score_attribution`，按得分瞬间固化 `(character_id, guild_id, mode, season_key, score, stage_cleared, achieved_at)`，并提供针对存量 `p12_guild_competition` 的只读冷启动回退对齐（强制 `c.updated_at >= gm.joined_at`）。
- `L004GuildRankQueryService`：为 `0x6CDA`（公会 Boss 榜）与 `0x73E9`（公会争霸榜）提供按账本固化 `guild_id` 聚合的只读查询；过滤 `account.banned = 0 AND game_character.delete_at IS NULL`；排序固定为 `total_score DESC, first_achieved_at ASC, guild_id ASC`（成员细榜为 `score DESC, achieved_at ASC, character_id ASC`）。
- `L004MentorRankQueryService`：为 `0x1E48`（师徒榜）只读联表查询 `p12_mentor_binding`（兼容 `p12_mentor_bond`）、`game_character` 与 `account`，强制 `b.status IN ('ACTIVE','GRADUATED') AND c.delete_at IS NULL AND a.banned = 0`，排序固定为 `graduated_count DESC, active_count DESC, MIN(b.updated_at) ASC, b.mentor_id ASC`。
- `L004RankRouter`：统一承接 `0x6CDA` / `0x73E9` / `0x1E48` 的只读分发入口。

## 2. 次日合入接入点（2 行挂载）

在合入日解冻共享路由文件后，于 `RankingPersistenceService.handlePacket(...)`（`server-source/src/main/java/org/jfzr/pvp/RankingPersistenceService.java` 入口处）插入以下 **2 行接入点**，即可将 `0x6CDA`、`0x73E9`、`0x1E48` 挂载至 `L004RankRouter`：

```java
if (org.jfzr.expansion.l004.L004RankRouter.dispatch(dao, characterId, packet.opcode(), overrides)) {
  return;
}
```

## 3. 公会得分写入挂载点（可选同步写入账本）

在公会 Boss / 公会争霸有效得分结算落库时，追加调用以下单行快照接口，即可在得分瞬间固化 `guild_id` 与 `achieved_at`：

```java
org.jfzr.expansion.l004.L004GuildScoreAttributionStore.recordScoreForCurrentGuild(
    dao, characterId, mode, seasonKey, scoreDelta, stageCleared, achievedAtEpochSec);
```

## 4. 验证入口

- `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
- `org.jfzr.expansion.l004.L004GuildMentorIsolationTest`
- `WorldBossMentorKirenosRankRegression`
