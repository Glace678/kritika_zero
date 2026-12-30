# L025 分难度混沌之塔排行榜最小接线指南

## 1. 目标与隔离边界

- 独立实现位于 `server-source/src/main/java/org/jfzr/expansion/l025/L025ChaosTowerRankService.java`。
- 独立数据表：`l025_chaos_tower_rank`，主键 `PRIMARY KEY (difficulty, character_id)`，包含列：
  `difficulty`, `character_id`, `clear_floor`, `score_point`, `clear_time_ms`, `dps`, `level`, `class_type`, `player_name`, `updated_at`。
- 合法难度枚举：`{4, 109, 1009}`（缺省回退 `4`），层数防伪边界 `1 <= clearFloor <= 20`，通关耗时防伪边界 `1000 <= clearTimeMs <= 86_400_000`，同难度仅优胜成绩覆盖（`clear_floor DESC -> score_point DESC -> clear_time_ms ASC -> dps DESC`）。
- 严格零修改 `StageRankingStore.java`、`TowerSettlement.java`、`StageG12LifecycleBridge.java`、`RankingPersistenceService.java`，保持既有 `BOARD_ARENA` 与 `StageRankingHardeningRegression`（337 断言）100% 不变。

## 2. 两处最小单行委派接线

### 接线点 ①：混沌之塔终层结算回写排行榜

- 目标文件：`server-source/src/main/java/org/jfzr/combat/TowerSettlement.java`
- 目标位置：`TowerSettlement.prepare(...)`（`L74-L76`，在 `prepareTransaction(...)` 成功提交之后）
- 单行委派示例：

```java
// 在 TowerSettlement.prepare(...) 的 prepareTransaction(...) 提交成功后追加：
L025ChaosTowerRankService.recordClearAtomic(
    new P12WaveStateDao(db),
    clearedTier,
    owner,
    clientSession.playerName(),
    clientSession.classType(),
    Math.max(1, level),
    L025ChaosTowerRankService.MAX_CLEAR_FLOOR,
    metrics == null ? 0 : (int) Math.min(Integer.MAX_VALUE, Math.max(0L, metrics.score())),
    elapsed,
    elapsed > 0L && metrics != null ? (metrics.score() * 1000L) / Math.max(1000L, elapsed) : 0L);
```

> 说明：`recordClearAtomic` 内部经 `P12WaveStateDao.runAtomic(true, ...)` 执行原子优胜写入，自动拦截非法难度、越界层数与亚秒耗时（`< 1000ms`），不会污染原结算事务，也不会把混沌之塔写入 `BOARD_ARENA`。

### 接线点 ②：`0x5E0B` / `0x86CA` 排行榜查询委派

- 目标文件：`server-source/src/main/java/org/jfzr/pvp/RankingPersistenceService.java`
- 目标位置：`RankingPersistenceService.handlePacket(...)`（`L582-L585`）
- 替换原 `fillChaosTowerOverrides(dao, characterId, op, overrides);` 为单行委派：

```java
if (op == OP_CHAOS_TOP100 || op == OP_CHAOS_MY) {
  L025ChaosTowerRankService.fillChaosTowerOverrides(
      dao, characterId, op, packet.body(), overrides);
  return;
}
```

> 说明：`fillChaosTowerOverrides` 安全解析可选小端参数 `(difficulty @ 0, page @ 4, pageSize @ 8)`，对缺省/截断/非法难度安全回退至难度 `4`，裁剪 `page >= 1` 与 `1 <= pageSize <= 100`，复用 `StageRankingStore.encodeChaosTowerEntry` 线格式输出 `Ranks`（`0x5E0B`）/`Rank`（`0x86CA`）及 `Result = 0`，空库时严格只读且不报错。

## 3. 验证入口

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" \
  -d /tmp/test-classes \
  server-source/src/test/java/org/jfzr/expansion/l025/L025ChaosTowerRankServiceTest.java \
  server-source/src/test/java/StageRankingHardeningRegression.java
java -Xmx2g -cp "/tmp/test-classes:server-source/build/classes:app/lib/*" \
  org.jfzr.expansion.l025.L025ChaosTowerRankServiceTest
java -Xmx2g -cp "/tmp/test-classes:server-source/build/classes:app/lib/*" \
  StageRankingHardeningRegression
```
