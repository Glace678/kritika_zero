# L004 挂载说明：世界 Boss 权威历史快照读模型（0x1018 / 0x385F）

## 1. 模块归属与包路径
- 扩展包：`org.jfzr.expansion.l004`
- 核心类：
  - `L004WorldBossModels`：不可变读模型载体（公会快照项、个人排行项、战果视图、贡献榜视图）。
  - `L004WorldBossSnapshotStore`：独立快照存储封装，惰性建表 `l004_wb_guild_snapshot`，对已结算场次固化不可变公会快照。
  - `L004WorldBossSnapshotReader`：统一供数入口，同时承接 `0x1018`/`0xB010`（`GetWorldBossResult`）与 `0x385F`/`0x8C25`（`ListWorldBossContribution`）。
  - `L004WireCodec`：显式强类型元素编解码器，完整支持含多条元素的非空 `PlayerRank` / `GuildRank` 容器往返编解码，避免触发 `P12ValueFields.readContainerHeader` 无类型容器异常。

## 2. 次日挂载方案与既有路径替代
次日集成窗口挂载时，在 `RankingPersistenceService.handlePacket`（以及 `P12WaveRouter` 对应路由分发入口）中优先委派至 `L004WorldBossSnapshotReader.handlePacket(dao, characterId, packet, overrides)`：

| 协议名 | C2S Opcode（公式 / P12 线表） | S2C Opcode | 次日承接方 | 被替代的既有路径 |
| --- | --- | --- | --- | --- |
| `RankSystem::GetWorldBossResult` | `0x1018` / `0xB010` | `0xA1D7` (`41431`) | `L004WorldBossSnapshotReader` | 替代 `RankingPersistenceService.java:570-573` 提前拦截及 `618-621` 不可达死代码分支 |
| `RankSystem::ListWorldBossContribution` | `0x385F` / `0x8C25` | `0xCF54` (`53076`) | `L004WorldBossSnapshotReader` | 替代 `RankingPersistenceService.java:614-617`、`1687-1711`、`2001-2029` 的 `COALESCE(gm.guild_id, d.guild_id)` 动态重归属与 `g.level DESC` 排序 |

挂载后：
1. `0x1018`/`0xB010` 战果与 `0x385F`/`0x8C25` 贡献榜共用同一份 `L004WorldBossSnapshotStore.readGuildRankings(...)` 结果，彻底消除双轨 SQL 口径漂移。
2. 彻底移除对 `guild_member` 的动态连接与回退查询：玩家战果所属公会与公会贡献聚合均严格以 `wb_damage_log.guild_id` 为唯一历史归属依据，战后退会/换会 0 伤害迁移。
3. 统一公会排序契约为 `total_damage DESC, first_achieved_at ASC, guild_id ASC`（其中 `first_achieved_at = MIN(wb_damage_log.updated_at)`），同分按最早达成时间升序稳定排序。
4. 回归与校验侧对 `0xCF54`（`ListWorldBossContribution`）非空容器改用 `L004WireCodec.decodeContributionReply` 解码，避免触发 `P12ValueFields.readContainerHeader` 无类型容器解码异常。

## 3. 数据库与并发边界
- 既有表（`wb_instances`、`wb_damage_log`、`game_guild`）仅只读访问，不修改 `WorldBossService` 主流程及表结构。
- `l004_wb_guild_snapshot` 严格惰性建表：
  - 空库或 `ACTIVE` 未结算窗口查询时不建表、不写库；
  - 场次进入已结算态（`KILLED` / `EXPIRED` 或到达 `window_end`）后，经 `WriteTxn`（`BEGIN IMMEDIATE`）幂等写入 `l004_wb_guild_snapshot` 并固化，后续读取直接命中不可变快照。

## 4. 验收入口
- 构建验证：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`（0 错误）。
- 专项回归：`org.jfzr.expansion.l004.L004WorldBossSnapshotTest`。
