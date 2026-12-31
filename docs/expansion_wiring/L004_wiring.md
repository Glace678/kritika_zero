# L004 统一路由门面与 6+1 协议权威接线指南

## 1. 模块清单（独占包 `org.jfzr.expansion.l004`）

| 模块 | 核心类 | 职责 |
| --- | --- | --- |
| 统一路由门面 | `L004RankRouter` | 唯一权威入口（`tryHandle` / `dispatchDetailed`），统一受 `-Djfzr.expansion.l004.enabled` 控制，按协议号直连 L004 内部安全模块，不再透传旧 `RankingPersistenceService.handlePacket`。 |
| 操作码与编解码 | `L004OpcodeRegistry`、`L004WireCodec`、`L004RankS2cCodec`、`L004WirePrimitives`、`L004ProtocolModels` | 唯一 6+1 双哈希注册表（含启动期 `OpcodeHash` 自检与 `0xE727` 冲突隔离元数据）与逐字节容错编解码器。 |
| 奇雷诺斯发奖 | `L004KirenosRewardService`、`L004KirenosTierTable`、`L004KirenosEligibilityGuard`、`L004KirenosRewardLedgerStore`、`L004KirenosKnightsPush` | 原版 NO.1~NO.100 档位实发、封禁/删角/职业守卫、跨赛季追溯、SQLite `BEGIN IMMEDIATE` 幂等账本 `l004_kirenos_reward_ledger` 与提交后 `0x08EA` 推送。 |
| 世界 Boss 快照 | `L004WorldBossSnapshotReader`、`L004WorldBossSnapshotStore`、`L004WorldBossModels`、`L004WorldBossRankQuery` | 严格按 `wb_damage_log.guild_id` 历史归属与 `total_damage DESC, first_achieved_at ASC, guild_id ASC` 排序；结算后惰性冻结 `l004_wb_guild_snapshot`，战后退会/换会 0 迁移。 |
| 公会/师徒隔离与分页防 DoS | `L004GuildScoreAttributionStore`、`L004GuildRankQueryService`、`L004GuildRankQuery`、`L004MentorRankQueryService`、`L004MentorRankQuery`、`L004PageGuard` | 得分归属账本 `l004_guild_score_attribution`、封禁/删角/解除关系过滤、统一分页钳制器（`MAX_PAGE_SIZE=50`、`MAX_ALLOWED_PAGE=200`）与 SQL `LIMIT/OFFSET` 下推。 |

## 2. 6+1 协议权威映射与隔离规则

| 协议 | 权威 C2S (`opcodes.csv`) | 历史别名 C2S | 权威 S2C | 历史 S2C | 内部承接模块与隔离说明 |
| --- | --- | --- | --- | --- | --- |
| `RankSystem::ReceiveKirenosReward` | `0x2359` | `0x9914` | `0xBEA6` | `0xBEA6` | `L004KirenosRewardService`；仅事务提交成功（`Result == 0`）后追加推送 `0x08EA` |
| `RankSystem::GetWorldBossResult` | `0x1018` | `0xB010` | `0xA1D7` | `0xA1D7` | `L004WorldBossSnapshotReader` |
| `RankSystem::RequestMentorRankList` | `0x1E48` | `0x7FA3` | `0x2152` | `0x2152` | `L004MentorRankQueryService` + `L004PageGuard` |
| `RankSystem::ListWorldBossContribution` | `0x385F` | `0x8C25` | `0xE727` | `0xCF54` | `L004WorldBossSnapshotReader`；`0x385F -> 0xE727`、`0x8C25 -> 0xCF54`；`0xE727` 严禁与 `InventorySystem::OpenItemPackageResult` 共用发包通道 |
| `RankSystem::RequestGuildBossRankList` | `0x6CDA` | `0xBFF5` | `0xD532` | `0xD532` | `L004GuildRankQueryService` + `L004PageGuard` |
| `RankSystem::RequestGuildCompetitionRankList` | `0x73E9` | `0x5D80` | `0xEAA6` | `0xEAA6` | `L004GuildRankQueryService` + `L004PageGuard`（战积分仅按当前页+本公会 `<= 51` 批量查询） |
| `ActorSystem::SyncKirenosKnightsInfo` (Push) | — | — | `0x08EA` | `0x08EA` | 单字段 `KirenosKnightsLevel`（`u32`，4 字节小端） |

## 3. 次日一键挂载（唯一 2 行代码）

在 `server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java` 的 `tryHandle(GameContext, Session, Packet)` 方法中，位于 `int opcode = packet.opcode();` 之后、`if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode))` 之前，插入以下唯一 2 行代码：

```java
if (!isRedlineOpcode(opcode) && org.jfzr.expansion.l004.L004RankRouter.tryHandle(context, clientSession, packet)) {
  return true;
}
```

## 4. 唯一热开关与回滚方式

- **运行期热关闭（无需重新编译）**：JVM 启动参数添加 `-Djfzr.expansion.l004.enabled=false`（默认 `true`），`L004RankRouter.tryHandle(...)` 立即返回 `false` 并安全回退至原有路径。
- **代码回滚**：删除 `P12WaveRouter.java` 中的上述 2 行注册代码即可完整还原。

## 5. 验收命令

```bash
# 1. 全量构建服务端（0 错误）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行全部 L004 专项测试与既有榜单回归
mkdir -p /tmp/l004_tc
CP="server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')"
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java -cp "$CP" -d /tmp/l004_tc \
  server-source/src/test/java/org/jfzr/expansion/L004ProtocolWireTest.java \
  server-source/src/test/java/org/jfzr/expansion/L004KirenosRewardSecurityTest.java \
  server-source/src/test/java/org/jfzr/expansion/L004PaginationDosDefenseTest.java \
  server-source/src/test/java/org/jfzr/expansion/l004/L004GuildMentorIsolationTest.java \
  server-source/src/test/java/org/jfzr/expansion/l004/L004WorldBossSnapshotTest.java \
  server-source/src/test/java/WorldBossMentorKirenosRankRegression.java

LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l004_tc:$CP" org.jfzr.expansion.L004ProtocolWireTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l004_tc:$CP" org.jfzr.expansion.L004KirenosRewardSecurityTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l004_tc:$CP" org.jfzr.expansion.L004PaginationDosDefenseTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l004_tc:$CP" org.jfzr.expansion.l004.L004GuildMentorIsolationTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l004_tc:$CP" org.jfzr.expansion.l004.L004WorldBossSnapshotTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l004_tc:$CP" WorldBossMentorKirenosRankRegression
```
