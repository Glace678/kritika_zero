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
