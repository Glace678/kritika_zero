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

---

<!-- Merged from PR #945 -->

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

---

<!-- Merged from PR #965 -->

# L004 奇雷诺斯骑士团原版档位实发、跨赛季追溯与并发幂等账本接线说明

## 1. 模块范围与零侵入隔离

本扩展完全位于独立包 `org.jfzr.expansion.l004`，严格遵守零触碰核心/禁区文件约束（未修改 `Database.java`、`data/*Migration.java`、`MailService.java`、`MailEscrow.java`、`RankingPersistenceService.java`）：

- `server-source/src/main/java/org/jfzr/expansion/l004/L004KirenosTierTable.java`：原版奇雷诺斯骑士团赛季结算排名档位表（NO.1~NO.100，严禁零积分或超百名保底）。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004KirenosEligibilityGuard.java`：活跃且未封禁角色守卫（`game_character.delete_at IS NULL AND account.banned = 0`）与 `stage_group_id = 'KIRENOS' AND dps > 0` 专属归档排位查询。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004KirenosRewardLedgerStore.java`：独立幂等账本表 `l004_kirenos_reward_ledger`（惰性建表，主键 `(character_id, season_key)`）及存量 `rank_kirenos_reward_claim` 只读交叉核验。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004KirenosRewardService.java`：结构化 `0x2359` 解析、职业枚举一致性校验、跨赛季未领追溯、单事务实发奖励与 `0x08EA` 骑士团等级同步推送。

## 2. 独立账本表结构（惰性创建）

由 `L004KirenosRewardLedgerStore.ensureSchema()` 在独立连接且写事务外幂等创建，避免业务拒绝回滚导致 DDL 丢失：

```sql
CREATE TABLE IF NOT EXISTS l004_kirenos_reward_ledger (
    character_id INTEGER NOT NULL,
    season_key TEXT NOT NULL,
    tier_id TEXT NOT NULL,
    knights_level INTEGER NOT NULL,
    reward_payload_json TEXT NOT NULL,
    claimed_at INTEGER NOT NULL,
    PRIMARY KEY (character_id, season_key)
);
```

## 3. 原版奇雷诺斯骑士团档位对照表

| 档位 ID | 原版称号 | 排名区间 | 骑士团等级 (`0x08EA`) | 金币实发 | 原版道具清单 |
| --- | --- | --- | --- | --- | --- |
| `GOLD_KNIGHTS` | 黄金骑士团 | 1 ~ 1 | 10 | 500,000 | `CN_Reward_Box_Kirenos_01_Bind` x1, `CN_Emblem_Kirenos_01_Bind` x1 |
| `SAPPHIRE_KNIGHTS` | 蓝宝石骑士团 | 2 ~ 2 | 9 | 350,000 | `CN_Reward_Box_Kirenos_02_Bind` x1, `CN_Emblem_Kirenos_02_Bind` x1 |
| `EMERALD_KNIGHTS` | 绿宝石骑士团 | 3 ~ 3 | 8 | 250,000 | `CN_Reward_Box_Kirenos_03_Bind` x1, `CN_Emblem_Kirenos_03_Bind` x1 |
| `SILVER_KNIGHTS` | 银色骑士团 | 4 ~ 50 | 6 | 120,000 | `CN_Reward_Box_Kirenos_04_Bind` x1, `CN_Emblem_Kirenos_04_Bind` x1, `CN_Kirenos_RankTitle_Item_Top50` x1 |
| `BRONZE_KNIGHTS` | 青铜骑士团 | 51 ~ 100 | 4 | 50,000 | `CN_Reward_Box_Kirenos_05_Bind` x1, `CN_Emblem_Kirenos_05_Bind` x1, `CN_Kirenos_RankTitle_Item_Top100` x1 |

> 排名 `<= 0`、排名 `> 100` 或 `dps <= 0` 的角色均返回 `RESULT_INELIGIBLE (3)`，不发放任何保底奖励。

## 4. 协议与后续接线方式

- **C2S 请求**：`0x2359`（`ToServer::RankSystem::ReceiveKirenosReward`，兼容既有占位路由 `0x9914`）。请求体支持空体（触发跨赛季最早未领追溯）、仅 UTF-16LE `seasonKey`，或 `seasonKey + u32 classType`。
- **S2C 回包**：`0xBEA6`（`FromServer::RankSystem::ReceiveKirenosReward`，字段 `Result|i32`）。
- **S2C 骑士团等级同步推送**：`0x08EA`（`FromServer::ActorSystem::SyncKirenosKnightsInfo`，字段 `KirenosKnightsLevel|u32`，仅在领奖事务提交成功后下发）。
- **接线入口**：后续在 `RankingPersistenceService.handleKirenosReward` 或上层 `P12WaveRouter` 接入时，仅需将 `Database`、`session.characterId()`、`packet.body()` 与包下发回调 `Consumer<Packet>` 委派给 `new L004KirenosRewardService(db).handleReceiveReward(characterId, body, sink)`。

## 5. 本地验证命令

```bash
# 1. 全量构建服务端（0 错误）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L004 红队安全与跨赛季回归测试
mkdir -p /tmp/tc
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')"
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L004KirenosRewardSecurityTest.java \
  server-source/src/test/java/WorldBossMentorKirenosRankRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:$CP" org.jfzr.expansion.L004KirenosRewardSecurityTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:$CP" WorldBossMentorKirenosRankRegression
```

---

<!-- Merged from PR #966 -->

# L004 统一分页钳制器与 5 榜 SQL LIMIT/OFFSET 下推接驳说明

## 1. 模块清单（独占目录）

- `server-source/src/main/java/org/jfzr/expansion/l004/L004PageGuard.java`
  - 不可变 `L004PageRequest(requestedPageIndex, requestedPageSize)` 与 `PageWindow(pageIndex, pageSize, offset, rankStart)`。
  - 常量边界：`DEFAULT_PAGE_SIZE = 10`、`MAX_PAGE_SIZE = 50`、`MAX_ALLOWED_PAGE = 200`。
  - 全程采用 `long` 运算与 `Math.clamp` / `Math.toIntExact`，彻底消除 `Integer.MIN_VALUE`、`-1`、`0`、`Integer.MAX_VALUE` 与 `pageCount = 1_000_000` 引发的慢查询及 `(int) offset + 1` 整数溢出。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004WorldBossSnapshotReader.java` / `L004WorldBossSnapshotStore.java`
  - `0x1018` / `0xB010`（`GetWorldBossResult`）：唯一返回标准 `0xA1D7` 战果快照（`FinishData`、`Player`、个人与公会双名次/贡献），不再错绑为个人分页榜。
  - `0x385F` / `0x8C25`（`ListWorldBossContribution`）：接入 `L004PageGuard` 分页窗口（支持 `type=0/1/2`），个人榜 `COUNT(*)` + `LIMIT ? OFFSET ?` 下推，公会榜基于冻结快照或 `wb_damage_log.guild_id` 历史归属下推 `LIMIT ? OFFSET ?`，严禁 `LEFT JOIN guild_member`。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004GuildRankQueryService.java` / `L004GuildRankSqlHelper.java` / `L004RankPayloadEncoder.java`
  - `0x6CDA`（公会 Boss 榜）与 `0x73E9`（公会争霸榜）：接入 `L004PageGuard` `LIMIT ? OFFSET ?` + `COUNT` 分页下推与线协议载荷编码；全程保留 `L004GuildScoreAttributionStore` 归属账本、`delete_at IS NULL AND banned = 0` 过滤、`first_achieved_at ASC, g.id ASC` 确定性排序，战积分 `warPoints` 严格限定当前页与本公会（最多 51 个 ID）。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004MentorRankQueryService.java`
  - `0x1E48`（师徒榜）：接入 `L004PageGuard` `LIMIT ? OFFSET ?` + `COUNT` 分页下推与线协议载荷编码，保留 `b.status IN ('ACTIVE','GRADUATED') AND c.delete_at IS NULL AND a.banned = 0` 过滤与 `MIN(b.updated_at) ASC, b.mentor_id ASC` 排序。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004RankRouter.java`
  - 统一分发入口 `L004RankRouter.supports(opcode)` / `L004RankRouter.handlePacket(dao, characterId, packet, overrides)`（已移除重复含漏洞的 `L004WorldBossRankQuery`、`L004GuildRankQuery`、`L004MentorRankQuery` 与 `L004RankingRouter`）。

## 2. 路由映射与接驳点

在后续合流阶段（非本独立分支修改范围），可在 `RankingPersistenceService.handlePacket(...)` 顶部或对应分支接入 `L004RankRouter`：

| L004 路由 | 榜单名称 | S2C 协议 / 字段 | 权威查询器入口 |
| :--- | :--- | :--- | :--- |
| `0x1018` / `0xB010` | 世界 Boss 战果 | `0xA1D7` (`GetWorldBossResult`) | `L004WorldBossSnapshotReader.fillWorldBossResultOverrides` |
| `0x385F` / `0x8C25` | 世界 Boss 贡献/公会榜 | `0xCF54` (`ListWorldBossContribution`) | `L004WorldBossSnapshotReader.fillContributionOverrides` |
| `0x6CDA` | 公会 Boss 榜 | `0xD532` (`GuildRanks` / `MemberRanks`) | `L004GuildRankQueryService.fillGuildBossOverrides` |
| `0x73E9` | 公会争霸榜 | `0xEAA6` (`Infos` / `MyRank`) | `L004GuildRankQueryService.fillGuildCompetitionOverrides` |
| `0x1E48` | 师徒榜 | `0x2152` (`Rank` / `MyRank`) | `L004MentorRankQueryService.fillMentorRankOverrides` |

示例接驳代码（仅供合流阶段参考，本分支不修改 `RankingPersistenceService.java`）：

```java
if (L004RankRouter.supports(op)) {
  L004RankRouter.handlePacket(dao, characterId, packet, overrides);
  return;
}
```

## 3. 内存与复杂度契约

- 所有分页榜单单次 SQL 查询返回行数严格满足 `<= MAX_PAGE_SIZE (50)`，最大有效偏移 `<= (200 - 1) * 50 = 9950`，堆分配严格为 `O(pageSize)`。
- 公会争霸榜战积分查询 `warPoints` 集合大小严格 `<= MAX_PAGE_SIZE + 1 (51)`。

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l004-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L004PaginationAndIsolationTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l004-test-classes:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L004PaginationAndIsolationTest
```

---

# L004 6+1 协议双哈希编解码与 0x08EA 推送模块挂载说明

## 1. 模块清单（独占写锁路径）

- 生产代码目录：`server-source/src/main/java/org/jfzr/expansion/l004/`
  - `L004ProtocolModels.java`：6 条 C2S 请求、6+1 条 S2C 响应及 `L004ErrorCode` / `L004DecodeResult` 不可变模型。
  - `L004OpcodeRegistry.java`：双哈希协议号注册表、启动期 `OpcodeHash.of(...)` 自检与 `0xE727` 冲突隔离元数据。
  - `L004WirePrimitives.java`：小端数值、UTF-16LE 宽字符串、结构体/数组头安全读写原语。
  - `L004RankS2cCodec.java`：6 条 RankSystem S2C 响应的独立逐字节编解码器。
  - `L004WireCodec.java`：6+1 协议统一编解码入口（畸形/截断载荷返回明确 `L004ErrorCode`，不抛未捕获异常）。
  - `L004KirenosKnightsPush.java`：`ActorSystem::SyncKirenosKnightsInfo`（`0x08EA`）包体/NetStream 帧编解码与领奖后推送触发器。
  - `L004RankRouter.java`：双哈希路由器（`tryHandle` / `dispatch` / `dispatchDetailed`）。
- 单测文件：`server-source/src/test/java/org/jfzr/expansion/L004ProtocolWireTest.java`

## 2. 6+1 协议权威映射与 `0xE727` 隔离规则

| 协议 | 权威 C2S (`opcodes.csv`) | 历史别名 C2S | 权威 S2C | 历史 S2C | 隔离/推送说明 |
|---|---|---|---|---|---|
| `RankSystem::ReceiveKirenosReward` | `0x2359` | `0x9914` | `0xBEA6` | `0xBEA6` | `Result == 0` 时追加下发 `0x08EA` |
| `RankSystem::GetWorldBossResult` | `0x1018` | `0xB010` | `0xA1D7` | `0xA1D7` | — |
| `RankSystem::RequestMentorRankList` | `0x1E48` | `0x7FA3` | `0x2152` | `0x2152` | — |
| `RankSystem::ListWorldBossContribution` | `0x385F` | `0x8C25` | `0xE727` | `0xCF54` | `0x385F -> 0xE727`；`0x8C25 -> 0xCF54`；`0xE727` 严禁与 `InventorySystem::OpenItemPackageResult` 共用发包通道 |
| `RankSystem::RequestGuildBossRankList` | `0x6CDA` | `0xBFF5` | `0xD532` | `0xD532` | — |
| `RankSystem::RequestGuildCompetitionRankList` | `0x73E9` | `0x5D80` | `0xEAA6` | `0xEAA6` | — |
| `ActorSystem::SyncKirenosKnightsInfo` (Push) | — | — | `0x08EA` | `0x08EA` | 单字段 `KirenosKnightsLevel` (`u32`，4 字节小端) |

## 3. 次日一键挂载到 `P12WaveRouter`（精确 2 行代码）

在 `server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java` 的 `tryHandle(...)` 方法中，位于 `int opcode = packet.opcode();` 之后、`if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode))`（第 141 行）之前，插入以下精确 2 行：

```java
if (!isRedlineOpcode(opcode) && org.jfzr.expansion.l004.L004RankRouter.tryHandle(context, clientSession, packet)) {
  return true;
}
```

说明：
- 仅当 `L004RankRouter.isEnabled()` 为 `true`（默认开启）且 `opcode` 命中 6 条权威 C2S 或 6 条历史别名时接管；其余 476+ 条 P12 路由零影响。
- `L004RankRouter` 内部继续复用了 `RankingPersistenceService.handlePacket(...)`，保证数据库语义与既有逻辑 100% 一致。

## 4. 挂载后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l004_tc \
  server-source/src/test/java/org/jfzr/expansion/L004ProtocolWireTest.java \
  server-source/src/test/java/WorldBossMentorKirenosRankRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l004_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" org.jfzr.expansion.L004ProtocolWireTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l004_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" WorldBossMentorKirenosRankRegression
```

## 5. 回滚说明

1. **运行期热关闭（无需重新编译）**：在 JVM 启动参数增加 `-Djfzr.expansion.l004.enabled=false`，`L004RankRouter.tryHandle(...)` 立即返回 `false`，完全回退到原有 `P12WaveRouter` 路径。
2. **代码彻底回滚**：删除 `P12WaveRouter.java` 中上述 2 行调用即可恢复原状；`org.jfzr.expansion.l004` 为零耦合独占模块，不影响任何既有代码编译与运行。

---

# L004 双哈希编解码与 0x08EA 推送模块挂载指南

## 1. 模块概览
本模块位于独占包 `org.jfzr.expansion.l004`，无侵入承接 `opcodes.csv` 中 6 条冷门 `RankSystem` C2S 真实协议、对应 6 条历史测试别名以及 `ActorSystem::SyncKirenosKnightsInfo`（`0x08EA`）S2C 推送：

| 协议名 | 真实 C2S (`opcodes.csv`) | 历史别名 C2S | 真实 S2C | 历史别名 S2C | 备注 |
| --- | --- | --- | --- | --- | --- |
| `ReceiveKirenosReward` | `0x2359` | `0x9914` | `0xBEA6` | `0xBEA6` | `0x2359` 领奖成功（`Result == 0`）后追加推送 `0x08EA` |
| `GetWorldBossResult` | `0x1018` | `0xB010` | `0xA1D7` | `0xA1D7` | 个人/公会双段摘要独立编码 |
| `RequestMentorRankList` | `0x1E48` | `0x7FA3` | `0x2152` | `0x2152` | 师徒榜数组元素类型 `Apple::MentorRankInfo` |
| `ListWorldBossContribution` | `0x385F` | `0x8C25` | `0xE727` | `0xCF54` | `0xE727` 与 `InventorySystem::OpenItemPackageResult` 同号，仅在 `0x385F` 回复上下文下发 |
| `RequestGuildBossRankList` | `0x6CDA` | `0xBFF5` | `0xD532` | `0xD532` | 公会/成员双数组 |
| `RequestGuildCompetitionRankList` | `0x73E9` | `0x5D80` | `0xEAA6` | `0xEAA6` | `Infos` 数组 + `MyRank` 结构体 |
| `SyncKirenosKnightsInfo` (Push) | — | — | `0x08EA` | `0x08EA` | `KirenosKnightsLevel|u32|0|0`（4 字节小端） |

## 2. 次日一键挂载（精确 2 行注册代码）
在 `server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java` 的 `tryHandle(GameContext, Session, Packet)` 方法中，在 `if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode))` **之前**（约第 141 行前）插入以下精确 2 行：

```java
    if (org.jfzr.expansion.l004.L004RankRouter.tryHandle(context, clientSession, packet)) {
      return true;
    }
```

### 挂载说明与 `0xE727` 上下文隔离
1. 真实客户端发送 `0x2359`、`0x1018`、`0x1E48`、`0x385F`、`0x6CDA`、`0x73E9` 时，将直接命中 `L004RankRouter.tryHandle(...)`，不再因 `P12BinaryWireCodec.supportsC2s(opcode) == false` 而被丢弃。
2. `ListWorldBossContribution` 严格按来源分流：`0x385F -> 0xE727`，`0x8C25 -> 0xCF54`。`0xE727` 仅在 `RankSystem` 直接回包路径产出，不进入 `InventorySystem::OpenItemPackageResult` 道具开包发包路径。
3. 历史回归用例发送 `0x9914`（`ReceiveKirenosReward` 别名）时仅回发单包 `0xBEA6`，保持 `WorldBossMentorKirenosRankRegression` 零回归；真实客户端 `0x2359` 领奖成功后回发 `0xBEA6` 并立即下发 `0x08EA`。

## 3. 验收命令
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L004ProtocolWireTest.java \
  server-source/src/test/java/WorldBossMentorKirenosRankRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L004ProtocolWireTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  WorldBossMentorKirenosRankRegression
```

## 4. 回滚说明
- **运行期热关闭（无需重新编译）**：JVM 启动参数增加 `-Djfzr.expansion.l004=false`，`L004RankRouter.tryHandle` 立即返回 `false`，完全恢复挂载前行为。
- **代码回滚**：删除 `P12WaveRouter.java` 中插入的 2 行 `L004RankRouter.tryHandle(...)` 调用，或直接移除独占目录 `server-source/src/main/java/org/jfzr/expansion/l004/`、`server-source/src/test/java/org/jfzr/expansion/L004ProtocolWireTest.java` 与本文件即可零残留还原。

---

<!-- Merged from r4-wt-6 -->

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

---

<!-- Merged from PR #945 -->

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

---

<!-- Merged from PR #965 -->

# L004 奇雷诺斯骑士团原版档位实发、跨赛季追溯与并发幂等账本接线说明

## 1. 模块范围与零侵入隔离

本扩展完全位于独立包 `org.jfzr.expansion.l004`，严格遵守零触碰核心/禁区文件约束（未修改 `Database.java`、`data/*Migration.java`、`MailService.java`、`MailEscrow.java`、`RankingPersistenceService.java`）：

- `server-source/src/main/java/org/jfzr/expansion/l004/L004KirenosTierTable.java`：原版奇雷诺斯骑士团赛季结算排名档位表（NO.1~NO.100，严禁零积分或超百名保底）。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004KirenosEligibilityGuard.java`：活跃且未封禁角色守卫（`game_character.delete_at IS NULL AND account.banned = 0`）与 `stage_group_id = 'KIRENOS' AND dps > 0` 专属归档排位查询。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004KirenosRewardLedgerStore.java`：独立幂等账本表 `l004_kirenos_reward_ledger`（惰性建表，主键 `(character_id, season_key)`）及存量 `rank_kirenos_reward_claim` 只读交叉核验。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004KirenosRewardService.java`：结构化 `0x2359` 解析、职业枚举一致性校验、跨赛季未领追溯、单事务实发奖励与 `0x08EA` 骑士团等级同步推送。

## 2. 独立账本表结构（惰性创建）

由 `L004KirenosRewardLedgerStore.ensureSchema()` 在独立连接且写事务外幂等创建，避免业务拒绝回滚导致 DDL 丢失：

```sql
CREATE TABLE IF NOT EXISTS l004_kirenos_reward_ledger (
    character_id INTEGER NOT NULL,
    season_key TEXT NOT NULL,
    tier_id TEXT NOT NULL,
    knights_level INTEGER NOT NULL,
    reward_payload_json TEXT NOT NULL,
    claimed_at INTEGER NOT NULL,
    PRIMARY KEY (character_id, season_key)
);
```

## 3. 原版奇雷诺斯骑士团档位对照表

| 档位 ID | 原版称号 | 排名区间 | 骑士团等级 (`0x08EA`) | 金币实发 | 原版道具清单 |
| --- | --- | --- | --- | --- | --- |
| `GOLD_KNIGHTS` | 黄金骑士团 | 1 ~ 1 | 10 | 500,000 | `CN_Reward_Box_Kirenos_01_Bind` x1, `CN_Emblem_Kirenos_01_Bind` x1 |
| `SAPPHIRE_KNIGHTS` | 蓝宝石骑士团 | 2 ~ 2 | 9 | 350,000 | `CN_Reward_Box_Kirenos_02_Bind` x1, `CN_Emblem_Kirenos_02_Bind` x1 |
| `EMERALD_KNIGHTS` | 绿宝石骑士团 | 3 ~ 3 | 8 | 250,000 | `CN_Reward_Box_Kirenos_03_Bind` x1, `CN_Emblem_Kirenos_03_Bind` x1 |
| `SILVER_KNIGHTS` | 银色骑士团 | 4 ~ 50 | 6 | 120,000 | `CN_Reward_Box_Kirenos_04_Bind` x1, `CN_Emblem_Kirenos_04_Bind` x1, `CN_Kirenos_RankTitle_Item_Top50` x1 |
| `BRONZE_KNIGHTS` | 青铜骑士团 | 51 ~ 100 | 4 | 50,000 | `CN_Reward_Box_Kirenos_05_Bind` x1, `CN_Emblem_Kirenos_05_Bind` x1, `CN_Kirenos_RankTitle_Item_Top100` x1 |

> 排名 `<= 0`、排名 `> 100` 或 `dps <= 0` 的角色均返回 `RESULT_INELIGIBLE (3)`，不发放任何保底奖励。

## 4. 协议与后续接线方式

- **C2S 请求**：`0x2359`（`ToServer::RankSystem::ReceiveKirenosReward`，兼容既有占位路由 `0x9914`）。请求体支持空体（触发跨赛季最早未领追溯）、仅 UTF-16LE `seasonKey`，或 `seasonKey + u32 classType`。
- **S2C 回包**：`0xBEA6`（`FromServer::RankSystem::ReceiveKirenosReward`，字段 `Result|i32`）。
- **S2C 骑士团等级同步推送**：`0x08EA`（`FromServer::ActorSystem::SyncKirenosKnightsInfo`，字段 `KirenosKnightsLevel|u32`，仅在领奖事务提交成功后下发）。
- **接线入口**：后续在 `RankingPersistenceService.handleKirenosReward` 或上层 `P12WaveRouter` 接入时，仅需将 `Database`、`session.characterId()`、`packet.body()` 与包下发回调 `Consumer<Packet>` 委派给 `new L004KirenosRewardService(db).handleReceiveReward(characterId, body, sink)`。

## 5. 本地验证命令

```bash
# 1. 全量构建服务端（0 错误）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L004 红队安全与跨赛季回归测试
mkdir -p /tmp/tc
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')"
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L004KirenosRewardSecurityTest.java \
  server-source/src/test/java/WorldBossMentorKirenosRankRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:$CP" org.jfzr.expansion.L004KirenosRewardSecurityTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:$CP" WorldBossMentorKirenosRankRegression
```

---

<!-- Merged from PR #966 -->

# L004 统一分页钳制器与 5 榜 SQL LIMIT/OFFSET 下推接驳说明

## 1. 模块清单（独占目录）

- `server-source/src/main/java/org/jfzr/expansion/l004/L004PageGuard.java`
  - 不可变 `L004PageRequest(requestedPageIndex, requestedPageSize)` 与 `PageWindow(pageIndex, pageSize, offset, rankStart)`。
  - 常量边界：`DEFAULT_PAGE_SIZE = 10`、`MAX_PAGE_SIZE = 50`、`MAX_ALLOWED_PAGE = 200`。
  - 全程采用 `long` 运算与 `Math.clamp` / `Math.toIntExact`，彻底消除 `Integer.MIN_VALUE`、`-1`、`0`、`Integer.MAX_VALUE` 与 `pageCount = 1_000_000` 引发的慢查询及 `(int) offset + 1` 整数溢出。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004WorldBossSnapshotReader.java` / `L004WorldBossSnapshotStore.java`
  - `0x1018` / `0xB010`（`GetWorldBossResult`）：唯一返回标准 `0xA1D7` 战果快照（`FinishData`、`Player`、个人与公会双名次/贡献），不再错绑为个人分页榜。
  - `0x385F` / `0x8C25`（`ListWorldBossContribution`）：接入 `L004PageGuard` 分页窗口（支持 `type=0/1/2`），个人榜 `COUNT(*)` + `LIMIT ? OFFSET ?` 下推，公会榜基于冻结快照或 `wb_damage_log.guild_id` 历史归属下推 `LIMIT ? OFFSET ?`，严禁 `LEFT JOIN guild_member`。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004GuildRankQueryService.java` / `L004GuildRankSqlHelper.java` / `L004RankPayloadEncoder.java`
  - `0x6CDA`（公会 Boss 榜）与 `0x73E9`（公会争霸榜）：接入 `L004PageGuard` `LIMIT ? OFFSET ?` + `COUNT` 分页下推与线协议载荷编码；全程保留 `L004GuildScoreAttributionStore` 归属账本、`delete_at IS NULL AND banned = 0` 过滤、`first_achieved_at ASC, g.id ASC` 确定性排序，战积分 `warPoints` 严格限定当前页与本公会（最多 51 个 ID）。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004MentorRankQueryService.java`
  - `0x1E48`（师徒榜）：接入 `L004PageGuard` `LIMIT ? OFFSET ?` + `COUNT` 分页下推与线协议载荷编码，保留 `b.status IN ('ACTIVE','GRADUATED') AND c.delete_at IS NULL AND a.banned = 0` 过滤与 `MIN(b.updated_at) ASC, b.mentor_id ASC` 排序。
- `server-source/src/main/java/org/jfzr/expansion/l004/L004RankRouter.java`
  - 统一分发入口 `L004RankRouter.supports(opcode)` / `L004RankRouter.handlePacket(dao, characterId, packet, overrides)`（已移除重复含漏洞的 `L004WorldBossRankQuery`、`L004GuildRankQuery`、`L004MentorRankQuery` 与 `L004RankingRouter`）。

## 2. 路由映射与接驳点

在后续合流阶段（非本独立分支修改范围），可在 `RankingPersistenceService.handlePacket(...)` 顶部或对应分支接入 `L004RankRouter`：

| L004 路由 | 榜单名称 | S2C 协议 / 字段 | 权威查询器入口 |
| :--- | :--- | :--- | :--- |
| `0x1018` / `0xB010` | 世界 Boss 战果 | `0xA1D7` (`GetWorldBossResult`) | `L004WorldBossSnapshotReader.fillWorldBossResultOverrides` |
| `0x385F` / `0x8C25` | 世界 Boss 贡献/公会榜 | `0xCF54` (`ListWorldBossContribution`) | `L004WorldBossSnapshotReader.fillContributionOverrides` |
| `0x6CDA` | 公会 Boss 榜 | `0xD532` (`GuildRanks` / `MemberRanks`) | `L004GuildRankQueryService.fillGuildBossOverrides` |
| `0x73E9` | 公会争霸榜 | `0xEAA6` (`Infos` / `MyRank`) | `L004GuildRankQueryService.fillGuildCompetitionOverrides` |
| `0x1E48` | 师徒榜 | `0x2152` (`Rank` / `MyRank`) | `L004MentorRankQueryService.fillMentorRankOverrides` |

示例接驳代码（仅供合流阶段参考，本分支不修改 `RankingPersistenceService.java`）：

```java
if (L004RankRouter.supports(op)) {
  L004RankRouter.handlePacket(dao, characterId, packet, overrides);
  return;
}
```

## 3. 内存与复杂度契约

- 所有分页榜单单次 SQL 查询返回行数严格满足 `<= MAX_PAGE_SIZE (50)`，最大有效偏移 `<= (200 - 1) * 50 = 9950`，堆分配严格为 `O(pageSize)`。
- 公会争霸榜战积分查询 `warPoints` 集合大小严格 `<= MAX_PAGE_SIZE + 1 (51)`。

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l004-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L004PaginationAndIsolationTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l004-test-classes:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L004PaginationAndIsolationTest
```

---

<!-- PR #1001 -->

# L004 奇雷诺斯骑士团原版档位实发与幂等账本接线指南

## 1. 模块清单（`org.jfzr.expansion.l004`）

本扩展模块严格隔离在 `server-source/src/main/java/org/jfzr/expansion/l004/`，零修改 Astra 禁区文件（`Database.java`、`data/*Migration.java`、`MailService.java`、`MailEscrow.java`、`RankingPersistenceService.java`）：

| 类名 | 职责 |
|---|---|
| `L004KirenosTierTable` | 原版奇雷诺斯赛季结算档位表（NO.1 黄金 / NO.2 蓝宝石 / NO.3 绿宝石 / NO.4-50 银色 / NO.51-100 青铜），严禁零分或百名外保底发奖。 |
| `L004KirenosEligibilityGuard` | 只读守卫：校验 `game_character.delete_at IS NULL AND account.banned = 0`，并严格按 `stage_group_id = 'KIRENOS' AND dps > 0` 计算排名与归档赛季列表，彻底阻断 `GLOBAL` 榜泄露。 |
| `L004KirenosRewardLedgerStore` | 独立幂等账本 `l004_kirenos_reward_ledger`（主键 `(character_id, season_key)`），在写事务外通过 `CREATE TABLE IF NOT EXISTS` 惰性建表，并对存量 `rank_kirenos_reward_claim` 执行只读交叉核验。 |
| `L004KirenosRewardService` | 权威发奖服务：解析结构化赛季/职业参数、服务端强制校验职业枚举一致、空赛季按时间顺序追溯最早未领归档赛季、单事务实发金币与背包物品并写账本、事务提交后下发 `0x08EA`。 |

## 2. 协议与错误码契约

- **C2S 领奖请求**：`0x2359`（`Apple::Protocol::ToServer::RankSystem::ReceiveKirenosReward`）及兼容路线 `0x9914`。
  - 空载荷：触发跨赛季未领追溯，按 `updated_at ASC, season_key ASC` 领取最早一笔未领归档赛季。
  - 结构化载荷：`[u16 seasonWstrUnits][UTF-16LE seasonKey][可选 i32 classType]`。
- **S2C 骑士团等级同步**：`0x08EA`（`2282`，`ActorSystem::SyncKirenosKnightsInfo`），字段 `KirenosKnightsLevel|u32`，通过 `P12BinaryWireCodec.encodeS2c(0x08EA, Map.of("KirenosKnightsLevel", level))` 编码，且**仅在写事务提交成功后发送**。
- **结果码**：
  - `0` (`RESULT_OK`)：领奖成功并已提交账本与资产。
  - `1` (`RESULT_INVALID_CHARACTER`)：角色不存在、已删除（`delete_at IS NOT NULL`）或账号已封禁（`account.banned != 0`）。
  - `2` (`RESULT_INVALID_SEASON`)：赛季号非法（含 `CURRENT`、非法字符或截断载荷）。
  - `3` (`RESULT_NOT_ELIGIBLE`)：无 `KIRENOS` 参战记录、`dps <= 0` 或排名超出前 100。
  - `4` (`RESULT_ALREADY_CLAIMED`)：已在 `l004_kirenos_reward_ledger` 或存量 `rank_kirenos_reward_claim` 领取过。
  - `5` (`RESULT_CLASS_MISMATCH`)：客户端传入的职业枚举与 `game_character.class_id` 不一致。

## 3. 后续集成接线方式（人工审查后按需合入路由层）

在后续允许修改路由层的集成批次中，可将 `RankingPersistenceService.handleKirenosReward` 或 `P12WaveRouter` 对应分支委托给 `L004KirenosRewardService`：

```java
L004KirenosRewardService kirenosService = new L004KirenosRewardService(dao.database());
L004KirenosRewardService.ClaimOutcome outcome =
    kirenosService.claimReward(characterId, packet.body(), packetSink);
overrides.put("Result", outcome.resultCode());
```

### 接线注意事项
1. `L004KirenosRewardLedgerStore.ensureSchema(db)` 已自动在写事务外惰性执行，无需在 `Database.java` 或任何 `*Migration.java` 中添加 DDL。
2. `packetSink` 仅会在 `tx.commit()` 成功后收到 `0x08EA`，不会因并发冲突或风控拦截产生幽灵同步包。
3. 历史已通过旧表 `rank_kirenos_reward_claim` 领取过的 `(character_id, season_key)` 会被只读交叉核验拦截，不会产生跨版本双领。

## 4. 独立验证入口

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/tc server-source/src/test/java/org/jfzr/expansion/L004KirenosRewardSecurityTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L004KirenosRewardSecurityTest
```
