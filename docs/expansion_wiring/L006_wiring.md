# L006 原子赛程锁死引擎接入指南（Expansion Wiring）

## 1. 模块清单（200 路零冲突写锁交付物）

- `server-source/src/main/java/org/jfzr/expansion/l006/L006TournamentGuardService.java`
  - 公开原子守卫入口：`handleUpdateCancel`、`handleFinalsForfeitAndAdvance`、`crownWinnerAtomic`、`loadCrownedWinner`、`encodeUpdateCancelS2c`、`decodeUpdateCancelS2c`。
- `server-source/src/main/java/org/jfzr/expansion/l006/L006TournamentStore.java`
  - 内部 SQLite 事务读写辅助，托管独立唯一冠军锁表 `l006_tourn_crown_lock`。
- `server-source/src/test/java/L006TournamentAntiCheatTest.java`
  - 5 组独立反作弊回归 + 16 线程并发加冕/取消交错压测。

## 2. 独立锁表 Schema

由 `L006TournamentStore.ensureCrownLockTable(Connection)` 幂等创建，无需改动 `data/*Migration.java`：

```sql
CREATE TABLE IF NOT EXISTS l006_tourn_crown_lock (
  season_id INTEGER PRIMARY KEY,
  winner_oid INTEGER NOT NULL CHECK(winner_oid > 0),
  winner_name TEXT NOT NULL CHECK(length(winner_name) > 0),
  crowned_at INTEGER NOT NULL
);
```

## 3. 核心路由接入点（集成阶段按需挂载）

### 3.1 `PvpPacketHandler.java` — 拦截 `0x65F4` (`OP_TOURN_UPDATE_CANCEL`) 并下发 S2C `0x2BB2`

定位 `PvpPacketHandler.handleTournamentOps` (原 L421-425)：将 `OP_TOURN_UPDATE_CANCEL (0x65F4)` 与 `OP_CANCEL_APPLY_TOURN (0x6F63)` 拆分：

```java
if (op == PvpMatchService.OP_TOURN_UPDATE_CANCEL) {
  var res = L006TournamentGuardService.handleUpdateCancel(
      dao, season, characterId, System.currentTimeMillis());
  overrides.put("Result", res.resultCode());
  overrides.put("IsCancel", res.cancelled());
  // 将 res.s2cPacket() (0x2BB2, 1-byte bool8 IsCancel) 推送至客户端 Session
  return true;
}
```

协议对照（源自 `native_structured_schema.xml` L70 与 `opcodes.csv` L299）：
- Opcode: `0x2BB2` (`11186`, `Apple::Protocol::FromServer::PvpSystem::UpdatePvpTournamentCancel`)
- Payload: 1 字节 `bool8` (`IsCancel`: `1` = 允许取消，`0` = 拒绝取消)

### 3.2 `PvpMatchService.java` — 决赛 `WAITING`/`PLAYING` 离房/断线自动弃权推进

定位 `PvpMatchService.leaveActiveRoomAtomic` (原 L889-930)：
当 `MODE_TOURN_FINALS.equals(room.mode())` 且 `room.state()` 为 `WAITING` 或 `PLAYING` 时，委托至：

```java
L006TournamentGuardService.handleFinalsForfeitAndAdvance(
    dao, seasonId, roomSerial, characterId, System.currentTimeMillis());
```

无论对手是否已进入决赛房（即使 `WAITING` 态房内仅 1 人），均依据 `pvp_tournament_match` 原子判离房者 `ELIMINATED`、将房间与对局置为 `SETTLED`、推进对手进入下一轮并自动配对（或若为最终场且无未结算对局则直接原子加冕）。

### 3.3 `PvpMatchService.java` & `PvpMatchViews.java` — 唯一冠军原子加冕与 `0x658E` 查询

1. 定位 `PvpMatchService.advanceOrCrownWinner` (原 L1339-1354)：当 `remaining <= 1` 时改为调用：

```java
L006TournamentGuardService.crownWinnerAtomic(
    dao, seasonId, round, winnerId, winnerName, now);
```

该方法在单一 `BEGIN IMMEDIATE` 写事务内核验无未结算对局、以 `INSERT OR IGNORE` 抢占 `l006_tourn_crown_lock(season_id)` 主键，严格阻断双冠军与空冠军脏写。

2. 定位 `PvpMatchViews` 的 `OP_TOURN_WINNER (0x658E)` 查询路径：优先读取 `L006TournamentGuardService.loadCrownedWinner(dao, seasonId)` 作为权威冠军来源。

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d server-source/build/test-classes \
  server-source/src/test/java/L006TournamentAntiCheatTest.java
java -Xmx256m \
  -cp "server-source/build/test-classes:server-source/build/server.jar:app/lib/*" \
  L006TournamentAntiCheatTest
```
