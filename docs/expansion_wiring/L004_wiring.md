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
