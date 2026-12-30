# L005 远征结算计分风控与有界榜单查询接线清单

## 1. 接入范围与前提

- **新增扩展模块（零存量改动）**：
  - `server-source/src/main/java/org/jfzr/expansion/l005/L005ExpeditionAntiFarmGuard.java`
  - `server-source/src/main/java/org/jfzr/expansion/l005/L005BoundedExpeditionRankQuery.java`
- **不变量**：
  - 不修改 `guild_expedition_claim_lock` 主键 `(character_id, stage_hash, week_key)` 与钻石周锁语义。
  - 所有只读榜单查询严格不建表、不改表；写路径 `L005ExpeditionAntiFarmGuard.ensureSchema(conn)` 幂等补充 `guild_expedition_run.week_key` 列与复合索引。

## 2. 次日一键替换委派（2 行核心接线）

待窗口开放解锁 `server-source/src/main/java/org/jfzr/pvp/GuildExpeditionService.java` 后，按以下 2 处委派替换即可生效：

### 接线 1：伤害上报去保底通胀 + 结算收口周锁计分

将 `GuildExpeditionService.java` 的伤害累加（`L486`）与结算收口（`L605` 之前）替换为：

```java
L005ExpeditionAntiFarmGuard.upsertDamageOnly(conn, runId, characterId, playerName, effective, now);
L005ExpeditionAntiFarmGuard.finalizeSettledClearPoints(conn, runId, guildId, stageHash, weekKey, now);
```

### 接线 2：有界排行榜与 `stageHash` 白名单风控

将 `GuildExpeditionService.java` 的榜单分发（`L736-L747`：`0x2773`、`0x6E65`、`0xD65A`）委派到 `L005BoundedExpeditionRankQuery`：

```java
// 0x2773 / 0x6E65 / 0xD65A 入口委派：
L005BoundedExpeditionRankQuery.fillMyRankListOverrides(dao, characterId, packet, null, L005BoundedExpeditionRankQuery.DEFAULT_ALLOWED_STAGE_HASHES, overrides);
L005BoundedExpeditionRankQuery.fillMyRankInfoOverrides(dao, characterId, packet, null, L005BoundedExpeditionRankQuery.DEFAULT_ALLOWED_STAGE_HASHES, overrides);
L005BoundedExpeditionRankQuery.fillStageTopRecordOverrides(dao, packet, null, L005BoundedExpeditionRankQuery.DEFAULT_ALLOWED_STAGE_HASHES, overrides);
```

## 3. 接线后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
java -cp "server-source/build/classes:app/lib/*" org.jfzr.expansion.L005ExpeditionAntiFarmTest
java -cp "server-source/build/classes:app/lib/*" org.jfzr.game.GuildExpeditionLifecycleRegression
java -cp "server-source/build/classes:app/lib/*" org.jfzr.handler.GuildExpeditionQueryRegression /tmp/l005-query-check.db
```
