# L006 Wiring Guide: Tournament Finalist Snapshot & Cross-Season Hall of Fame

## 1. Overview
`org.jfzr.expansion.l006.L006TournamentArchiveService` and `org.jfzr.expansion.l006.L006TournamentWireCodec` provide:
- Immutable per-round tournament finalist snapshots (`l006_tourn_final_snapshot`) keyed by `(season_id, round_number, slot_index)` with character OIDs (`red_oid`, `blue_oid`) and frozen player names (`red_name_frozen`, `blue_name_frozen`).
- Cross-season Hall of Fame archive (`l006_tourn_hall_of_fame`) with a display window `[crowned_at, display_until]` supporting fallback to the most recent prior champion while `nowMs <= display_until`.
- Byte-exact wire codecs for `0x8515` (`GetPvpTournamentFinalPlayerIds`) and `0x9758` (`GetPvpTournamentWinner`).

Under the 200-way zero-conflict write lock, existing files (`PvpMatchViews.java`, `PvpMatchStore.java`, `data/*Migration.java`) are untouched. Apply the minimal wiring below during integration.

## 2. Read-Path Wiring (`PvpMatchViews.java`)

### 2.1 `0x2F1A -> 0x8515` (`populateTournamentFinalPlayerIds`)
In `server-source/src/main/java/org/jfzr/pvp/PvpMatchViews.java` (L832-853):
1. Prefer frozen snapshot from `L006TournamentArchiveService.queryLatestFinalSnapshot(dao.database(), seasonId)`.
2. Only fall back to live `pvp_tournament_match` when no frozen snapshot exists yet for `seasonId`.

```java
var frozen = L006TournamentArchiveService.queryLatestFinalSnapshot(dao.database(), seasonId);
if (frozen.isPresent()) {
  L006TournamentArchiveService.populateFinalPlayerIdsOverrides(dao.database(), seasonId, overrides);
  return;
}
```

### 2.2 `0x658E -> 0x9758` (`populateTournamentWinner`)
In `server-source/src/main/java/org/jfzr/pvp/PvpMatchViews.java` (L855-883):
1. Query `L006TournamentArchiveService.queryDisplayChampion(dao.database(), seasonId, System.currentTimeMillis())`.
2. If present, populate `WinnerPlayerId` from the archived champion (which automatically returns the current season's champion once crowned, or falls back to the previous season's champion within `nowMs <= display_until`).
3. If empty (window expired and current season has no champion yet), fall back to live `pvp_tournament_entry` / `pvp_tournament_schedule` or return `""`.

```java
long nowMs = System.currentTimeMillis();
if (L006TournamentArchiveService.queryDisplayChampion(dao.database(), seasonId, nowMs).isPresent()) {
  L006TournamentArchiveService.populateWinnerOverrides(dao.database(), seasonId, nowMs, overrides);
  return;
}
```

## 3. Write-Path Wiring (Tournament Settlement Hooks)

1. **Finals Round Freeze**: When a finals round concludes in `PvpMatchService` (after updating `pvp_tournament_match`), invoke:
   ```java
   L006TournamentArchiveService.freezeRoundFromLiveMatches(
       dao.database(), seasonId, roundNumber, System.currentTimeMillis());
   ```
   (or call `freezeMatchSnapshot(...)` per settled match slot).
2. **Champion Archival**: When the finals winner is crowned in `PvpMatchService`, invoke:
   ```java
   long nowMs = System.currentTimeMillis();
   long displayUntilMs = nowMs + java.time.Duration.ofDays(14).toMillis();
   L006TournamentArchiveService.archiveSeasonChampion(
       dao.database(), seasonId, winnerOid, winnerName, finalsWins, finalsLosses, nowMs, displayUntilMs);
   ```

## 4. Wire Protocol Reference (`p12_s2c_catalog.tsv`)
- `0x8515` (`34069`, L652): `PrevFinalPlayerIds|struct_hdr|32084|45978;key|wstring;value|wstring`
- `0x9758` (`38744`, L654): `WinnerPlayerId|wstring`

## 5. Verification
- Build: `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
- Dedicated test: `org.jfzr.expansion.l006.L006TournamentArchiveTest`

---

<!-- Merged from PR #917 -->

# L006 锦标赛备战态（0x6DB9）次日接线与互斥守卫挂载指引

## 1. 模块与数据表清单

本批次严格遵守 200 路零冲突写锁，所有新增代码完全隔离在 `org.jfzr.expansion.l006` 包下，未修改任何存量业务类与 Astra 禁区文件：

- `server-source/src/main/java/org/jfzr/expansion/l006/L006PvpAwaitingStore.java`
  - 维护独立 SQLite 表 `l006_pvp_awaiting_state(character_id PRIMARY KEY, season_id, awaiting, locked_at, last_toggle_at, toggle_window_start, toggle_count)`。
  - 只读核验 `pvp_season_state`、`pvp_tournament_entry`、`pvp_tournament_schedule`、`pvp_tournament_match`，只读路径绝不建表或写入。
- `server-source/src/main/java/org/jfzr/expansion/l006/L006PvpAwaitingService.java`
  - 实现 0x6DB9 持久化状态机、参赛资格核验（仅允许 `REGISTERED` / `QUALIFIED_FINALS` + 活跃 `season_id` + 有效赛程阶段/场次）、同态重放幂等免广播、1500ms 最小冷却与 60 秒窗口 6 次切换限流。
- `server-source/src/main/java/org/jfzr/expansion/l006/L006AwaitingMutexGuard.java`
  - 暴露跨系统静态互斥守卫：`canEnterDungeon`、`canInitiateTrade`、`canEnterAutoBattle`（及带错误码的 `check*` 重载），以及 `onDisconnect`、`onFinalsRoomEntered` 自动解锁入口。

---

## 2. 次日接线挂载点（按文件逐项核对）

### 2.1 拆离 0x6DB9（`RequestSetPvpAwaiting`）处理入口
- **目标文件**：`server-source/src/main/java/org/jfzr/pvp/PvpPacketHandler.java`（L358-362）
- **现状问题**：当前将 `OP_SET_AWAITING`（0x6DB9）与 `OP_READY` 合并为 `updateMemberReady(dao, characterId, false)` 且恒返 `Result=0`。
- **次日接线方式**：
  1. 保留 `if (op == PvpMatchService.OP_READY)` 分支不变。
  2. 新增独立 `if (op == PvpMatchService.OP_SET_AWAITING)` 分支：
     - 从请求包解析目标布尔值 `targetAwaiting`、请求赛季 `requestedSeasonId`（缺省取 `PvpMatchService.activeSeasonId(dao)`）与可选赛程 `requestedMatchId`。
     - 调用 `L006PvpAwaitingService.setAwaiting(dao, characterId, requestedSeasonId, requestedMatchId, targetAwaiting, System.currentTimeMillis())`。
     - 将 `res.toReplyOverrides()` 写入 `overrides`（含 `Result`、`IsPvpAwaiting`、`SeasonId`）。
     - **仅当 `res.broadcastRequired()` 为 `true` 时**，向同村/相关在线会话下发 `PartialListPlayersDynamicInfo`（携带 `res.toDynamicSyncPayload()` 中的 `IsPvpAwaiting`），彻底消除同态重放与高频刷包广播洪泛。

### 2.2 角色动态态 `IsPvpAwaiting` 登录/进村同步
- **目标文件**：
  - `server-source/src/main/java/org/jfzr/protocol/RoleDynamicNativeCodec.java`（L189 `IsPvpAwaiting` 字段编码位）
  - `server-source/src/main/java/org/jfzr/protocol/RoleProtocolDefaults.java`（L148 默认位）
- **次日接线方式**：
  - 在角色动态信息装配处（发送 `PartialListPlayersDynamicInfo`，`p12_s2c_catalog.tsv` L11）调用 `L006PvpAwaitingService.isPvpAwaiting(dao, characterId)` 填充 `IsPvpAwaiting`，确保断线重连或服务端重启后客户端显示与持久化状态一致。

### 2.3 副本进入互斥守卫
- **目标文件**：`server-source/src/main/java/org/jfzr/handler/StageLifecycleRouter.java`（`onStageEnterMid` L179 / `prepareStageEntry` L431）
- **次日接线方式**：
  - 在扣除疲劳/创建副本实例前，增加守卫判断：
    ```java
    if (!L006AwaitingMutexGuard.canEnterDungeon(dao, characterId)) {
      rejectEntry(game, clientSession, "PVP_AWAITING_LOCKED");
      return;
    }
    ```

### 2.4 玩家交易发起互斥守卫
- **目标文件**：`server-source/src/main/java/org/jfzr/feature/P12SocialService.java`（`handleTrade` L208-226 `TradeOfferEdits.handleTradeBegin` 之前）
- **次日接线方式**：
  - 在发起或接受交易前校验双方备战锁：
    ```java
    if (!L006AwaitingMutexGuard.canInitiateTrade(stateDao, characterId)) {
      SocialBody.reject(packet, overrides);
      return;
    }
    ```
  - 若目标角色 ID 已解析，可调用双边重载 `L006AwaitingMutexGuard.canInitiateTrade(stateDao, characterId, targetCharacterId)`。

### 2.5 自动战斗进入互斥守卫
- **目标文件**：`server-source/src/main/java/org/jfzr/feature/P12ProgressionMiscService.java`（`handleAutoBattle` L226-247）
- **次日接线方式**：
  - 在委派 `AutoBattleRooms.apply(...)` 前校验：
    ```java
    if (!L006AwaitingMutexGuard.canEnterAutoBattle(stateDao, characterId)) {
      SocialBody.reject(packet, overrides);
      return;
    }
    ```

### 2.6 断线自动解锁
- **目标文件**：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`cleanupOnlineModesOnDisconnect` L714-721）
- **次日接线方式**：
  - 在 `runDisconnectCleanup("pvp", ...)` 之后追加一行：
    ```java
    runDisconnectCleanup(
        "l006_pvp_awaiting",
        characterId,
        () -> L006AwaitingMutexGuard.onDisconnect(dao, characterId));
    ```

### 2.7 决赛房间拉入/进入自动解锁
- **目标文件**：`server-source/src/main/java/org/jfzr/pvp/PvpPacketHandler.java`（`OP_JOIN_FINALS_ROOM` L440-444）或 `PvpMatchService.java`（`joinFinalsRoomAtomic` L1116-1151 成功返回后）
- **次日接线方式**：
  - 当 `joinTournamentFinalsRoom` 返回 `res.success() == true` 时，调用：
    ```java
    L006AwaitingMutexGuard.onFinalsRoomEntered(dao, characterId);
    ```
  - 若返回 `released() == true`，可顺带触发一次 `IsPvpAwaiting=false` 动态状态同步。

---

## 3. 错误码约定

| 常量 | 数值 | 含义 |
| --- | --- | --- |
| `RESULT_OK` | `0` | 切换成功或同态幂等重放（重放时 `broadcastRequired=false`） |
| `ERR_INVALID_REQUEST` | `1` | 非法参数（空 DAO、非法角色 ID 或负时间戳） |
| `ERR_NOT_ELIGIBLE` | `2` | 未报名、已取消、已淘汰或非 `REGISTERED`/`QUALIFIED_FINALS` 状态 |
| `ERR_SEASON_MISMATCH` | `3` | 请求 `season_id` 与当前活跃赛季不匹配或非法 |
| `ERR_INVALID_SCHEDULE` | `4` | 赛程已结束/已取消或伪造 `match_id` |
| `ERR_COOLDOWN_ACTIVE` | `5` | 距上次有效切换不足 `1500ms` 最小冷却 |
| `ERR_RATE_LIMITED` | `6` | 60 秒窗口内有效切换已达上限（6 次） |
| `ERR_BLOCKED_BY_PVP_AWAITING` | `10` | 互斥守卫拦截（副本/交易/自动战斗） |

---

## 4. 独立验收命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l006-test server-source/src/test/java/org/jfzr/expansion/l006/L006PvpAwaitingTest.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l006-test:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.l006.L006PvpAwaitingTest
```

---

<!-- Merged from PR #926 -->

# L006 接线指南：自动对战实时频道聚合引擎、三路 AOI 广播编解码与防探测风控

## 1. 交付范围（200 路零冲突写锁）

本批次严格隔离于独立扩展包与测试目录，未修改任何存量业务文件：

- `server-source/src/main/java/org/jfzr/expansion/l006/L006ChannelCatalog.java`
  - 受控公开频道目录（频道 ID、名称、门槛战力、房间上限、白名单 `stageId`），按 `channelId` 升序排列。
  - 房间可见性守卫：强制剔除 `TEST_` / `GM_` / `HIDDEN_` / `PRIVATE_` 前缀（不区分大小写、忽略首尾空白）、非白名单 `stageId`、含控制字符与无有效房主的幽灵房。
- `server-source/src/main/java/org/jfzr/expansion/l006/L006ChannelRequestGuard.java`
  - `0xF9C3`（`ToServer::AutoBattleSystem::GetAutoBattleChannelList`）解析守卫：载荷上限 `256B`（支持 `0B` 默认查询与 `20B` 五字段结构化筛选）、公开频道白名单校验、战力范围 `[0, 10_000_000]`、分页边界 `[1, 100]` / `[1, 50]` 及每角色 `500ms` 频控窗口。
- `server-source/src/main/java/org/jfzr/expansion/l006/L006AutoBattleChannelService.java`
  - 只读实时聚合 `p14_auto_room`、`p14_auto_seat` 与 `game_character`（`delete_at IS NULL`），支持冷库零 DDL 与 SQLite `mode=ro` 只读连接。
  - SQL 与 Java 聚合双层纵深过滤，绝不将私密/测试/隐藏/幽灵房计入频道在线人数或活跃房间数。
- `server-source/src/main/java/org/jfzr/expansion/l006/L006AutoBattleBroadcastCodec.java`
  - 严格对齐 `p12_s2c_catalog.tsv` 的四路 S2C 逐字节编解码与反向校验：
    - `0xDB71`（56177）`AutoBattleSystem::GetAutoBattleChannels` -> `Channels|array|14449|14652`
    - `0x5A13`（23059）`AutoBattleSystem::RemovePlayerInStage` -> `PlayerId|wstring;IsRoomOwner|bool`
    - `0x9D9F`（40351）`AutoBattleSystem::SyncBattleResult` -> `result|array|52541|14652`
    - `0xC7A8`（51112）`AutoBattleSystem::RemovePlayerFromRoom` -> `PlayerId|wstring`
- `server-source/src/test/java/org/jfzr/expansion/l006/L006AutoBattleChannelTest.java`

## 2. 次日接线点（供集成阶段按序合入）

### 2.1 启用 `0xF9C3 -> 0xDB71` 频道查询
1. **`ClientUplinkTable.java`（L322-325）**：移除 `63939`（`0xF9C3`）单机无频道占位抑制项，转交 `P12ProgressionMiscService` 路由。
2. **`P12ProgressionMiscService.java`**：持有单例 `L006AutoBattleChannelService`，在收到 `0xF9C3` 时调用：
   ```java
   ChannelQueryResult result = l006ChannelService.handleGetAutoBattleChannelList(
       dao, session.characterId(), businessPacket.body());
   if (result.allowed() && result.s2cPacket() != null) {
     sender.accept(result.s2cPacket());
   }
   ```
   被守卫拒绝（超长/畸形/非法频道/越界战力/越界分页/500ms 频控）时直接记录风控日志并返回，不下发隐藏元数据。
3. **`ServerFrameCatalog.java`（L146-149）**：登录阶段若需下发非空频道视图，可直接复用 `L006AutoBattleChannelService.aggregatePublicChannels` + `L006AutoBattleBroadcastCodec.encodeGetAutoBattleChannels`。

### 2.2 接入三路 AOI 广播编解码
在 `AutoBattleRooms.java` 完成以下事务提交后（事务外发包，禁止在 SQLite 写锁内阻塞 I/O），向同房对手会话下发对应广播帧：
- **房内离场 / 踢人 / 断线**：`L006AutoBattleBroadcastCodec.encodeRemovePlayerFromRoom(leavingPlayerName)`（`0xC7A8`）。
- **战场内离场 / 断线**：`L006AutoBattleBroadcastCodec.encodeRemovePlayerInStage(leavingPlayerName, isRoomOwner)`（`0x5A13`）。
- **单回合 / 战局结算同步**：`L006AutoBattleBroadcastCodec.encodeSyncBattleResult(entries)`（`0x9D9F`）。

## 3. 验证命令

```bash
# 1. 全量构建服务端 JAR
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L006 确定性单测
mkdir -p /tmp/l006-tc
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l006-tc \
  server-source/src/test/java/org/jfzr/expansion/l006/L006AutoBattleChannelTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l006-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.l006.L006AutoBattleChannelTest
```

---

<!-- Merged from PR #937 -->

# L006 原子赛程锁死引擎接入指南（Expansion Wiring）

## 1. 模块清单（200 路零冲突写锁交付物）

- `server-source/src/main/java/org/jfzr/expansion/l006/L006TournamentGuardService.java`
  - 公开 `P12WaveStateDao` 级原子守卫入口：`handleUpdateCancel`、`handleFinalsForfeitAndAdvance`、`crownWinnerAtomic`、`loadCrownedWinner`、`encodeUpdateCancelS2c`、`decodeUpdateCancelS2c`。
  - 公开 `Connection` 级事务内重载：`handleUpdateCancelInTxn(Connection, ...)`、`handleFinalsForfeitInTxn(Connection, ...)`、`crownWinnerInTxn(Connection, ...)`、`loadCrownedWinnerInTxn(Connection, ...)`。
- `server-source/src/main/java/org/jfzr/expansion/l006/L006TournamentStore.java`
  - 内部 SQLite 事务读写辅助，托管独立唯一冠军锁表 `l006_tourn_crown_lock`，支持预赛/报名剩余人数统计（`countActivePrelimOrRegistered`）与奇数晋级树轮空对齐配对。
- `server-source/src/test/java/L006TournamentAntiCheatTest.java`
  - 5 组独立反作弊回归 + 16 线程并发加冕/取消交错压测。
- `server-source/src/test/java/org/jfzr/expansion/L006FinalsBracketGuardTest.java`
  - 覆盖预赛期禁误加冕、奇数晋级树轮空自动配对、成员校验与原子回滚、以及外层 `runAtomic` 内调用 `Connection` 重载无死锁提交。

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

> **事务重入禁令（必读）**：SQLite `BEGIN IMMEDIATE` 单写事务不可在同一线程内嵌套重入。凡外层已持有 `dao.runAtomic(...)` 事务连接 `Connection conn` 的调用点（如 `PvpMatchService.leaveActiveRoomAtomic`、`PvpMatchService.advanceOrCrownWinner`），**必须调用 `Connection` 级重载**（`handleFinalsForfeitInTxn(conn, ...)`、`crownWinnerInTxn(conn, ...)`、`handleUpdateCancelInTxn(conn, ...)`），**严禁**在 `runAtomic` 回调内部再次调用 `dao` 级方法，否则会触发 SQLite `BEGIN IMMEDIATE` 自死锁或 `SQLITE_BUSY`。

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
该方法已在外部 `dao.runAtomic` 事务内持有 `Connection conn`。当 `MODE_TOURN_FINALS.equals(room.mode())` 且 `room.state()` 为 `WAITING` 或 `PLAYING` 时，**必须**委托至 `Connection` 级重载：

```java
L006TournamentGuardService.handleFinalsForfeitInTxn(
    conn, seasonId, roomSerial, characterId, System.currentTimeMillis());
```

（仅在事务外独立入口中才调用 `handleFinalsForfeitAndAdvance(dao, ...)`。）
入口先校验 `leaverId` 确为 `pvp_room_member` 成员，再按“先结算 `pvp_tournament_match` 与更新胜败方状态（含胜者 `room_serial = 0`）-> 再移除房内成员并置房间 `SETTLED`”顺序落盘；任意关键写返回 0 行将抛出 `P12WaveStateDao.BusinessRejectionException` 触发完整回滚。同轮未配对人数不足 2 人时自动对齐上一轮轮空晋级者至 `maxRound` 配对，避免奇数决赛树卡死。

### 3.3 `PvpMatchService.java` & `PvpMatchViews.java` — 唯一冠军原子加冕与 `0x658E` 查询

1. 定位 `PvpMatchService.advanceOrCrownWinner` (原 L1339-1354)：该方法同样位于外部 `dao.runAtomic` 事务内，当 `remaining <= 1` 时**必须**调用 `Connection` 级重载：

```java
L006TournamentGuardService.crownWinnerInTxn(
    conn, seasonId, round, winnerId, winnerName, now);
```

（仅在事务外独立入口中才调用 `crownWinnerAtomic(dao, ...)`。）
加冕门禁严格要求 `pvp_tournament_schedule.phase == 'FINALS'`、`countActivePrelimOrRegistered == 0`、`remaining == 1` 且 `unsettled == 0`，以 `INSERT OR IGNORE` 抢占 `l006_tourn_crown_lock(season_id)` 主键，阻断预赛期误加冕、双冠军与空冠军脏写。

2. 定位 `PvpMatchViews` 的 `OP_TOURN_WINNER (0x658E)` 查询路径：优先读取 `L006TournamentGuardService.loadCrownedWinner(dao, seasonId)`（事务内可调用 `loadCrownedWinnerInTxn(conn, seasonId)`）作为权威冠军来源。

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d server-source/build/test-classes \
  server-source/src/test/java/L006TournamentAntiCheatTest.java \
  server-source/src/test/java/org/jfzr/expansion/L006FinalsBracketGuardTest.java
java -Xmx256m \
  -cp "server-source/build/test-classes:server-source/build/server.jar:app/lib/*" \
  L006TournamentAntiCheatTest
java -Xmx256m \
  -cp "server-source/build/test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L006FinalsBracketGuardTest
```

---

<!-- Merged from PR #947 -->

# L006 协议分发器次日 2 行接线清单

本清单用于在 200 路全并发合入后的次日集成窗口，以**最小 2 行路由代码 + 6 行协议表补录**一键启用 L006 的 5 条目标 C2S 协议（`0x2F1A`、`0x658E`、`0x65F4`、`0x6DB9`、`0xF9C3`）全闭环。

## 1. 独立模块清单（已就绪，零冲突）

- `server-source/src/main/java/org/jfzr/expansion/l006/L006Opcodes.java`
- `server-source/src/main/java/org/jfzr/expansion/l006/L006WireCodec.java`
- `server-source/src/main/java/org/jfzr/expansion/l006/L006PacketDispatcher.java`
- `server-source/src/test/java/org/jfzr/expansion/L006ProtocolRouterTest.java`

## 2. 次日一键挂载：2 行主路由注册代码

### 挂载点 1：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（约 L300，`buildRoutes()`）

将 `index.freeze(...)` 的第 1 个准入谓词从：

```java
        P12BinaryWireCodec::supportsC2s,
```

替换为（**第 1 行**）：

```java
        op -> P12BinaryWireCodec.supportsC2s(op) || org.jfzr.expansion.l006.L006PacketDispatcher.supports(op),
```

### 挂载点 2：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`（约 L141，`tryHandle(...)`）

在 `if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode))` 之前插入（**第 2 行**）：

```java
    if (org.jfzr.expansion.l006.L006PacketDispatcher.tryHandle(context, clientSession, packet)) return true;
```

> 说明：L006 5 条 C2S 均不在红线表内；前置挂载后，`L006PacketDispatcher` 会在 `P12BinaryWireCodec.supportsC2s` 之前直接完成零异常载荷校验、权威业务处理与逐字节 S2C 回包，未知 opcode 返回 `false` 并保持原链路零副作用。

## 3. 协议表补录清单

### 3.1 `server-source/src/main/resources/p12_wire_schemas.tsv`（追加 5 行，Tab 分隔）

表头：`# c2s_op	s2c_op	wave	system	c2s_msg	s2c_msg	route_mode	serialize_va	onpacket_va	field_spec`

```tsv
12058	34069	3	PvpSystem	GetPvpTournamentFinalPlayerIds	GetPvpTournamentFinalPlayerIds	reply	0x014BBDB0	0x01bcc4b0	PrevFinalPlayerIds|struct_hdr|32084|45978;key|wstring|0|0;value|wstring|0|0
25998	38744	3	PvpSystem	GetPvpTournamentWinner	GetPvpTournamentWinner	reply	0x014B1480	0x01c1ee00	WinnerPlayerId|wstring|0|0
26100	11186	3	PvpSystem	UpdatePvpTournamentCancel	UpdatePvpTournamentCancel	reply	0x014B14C0	0x014b1500	IsCancel|bool|0|0
28089	15724	3	PvpSystem	RequestSetPvpAwaiting	PartialListPlayersDynamicInfo	reply	0x0145DCD0	none	NONE
63939	56177	4	AutoBattleSystem	GetAutoBattleChannelList	GetAutoBattleChannels	reply	0x01839940	0x018eee50	Channels|array|14449|14652
```

### 3.2 `server-source/src/main/resources/p12_s2c_catalog.tsv`（追加 1 行，Tab 分隔）

表头：`# s2c_op	wave	system	s2c_msg	trigger_kind	serialize_va	onpacket_va	field_spec`

```tsv
11186	3	PvpSystem	UpdatePvpTournamentCancel	c2s_direct_reply	0x014B14C0	0x014b1500	IsCancel|bool|0|0
```

> 可选诊断同步：次日接线完成后，可同步更新 `server-source/src/main/java/org/jfzr/protocol/ClientUplinkTable.java`（L305-L307、L322-L325）中的旧版“单机无 PvP / 单机无自动战斗频道”注释为已启用状态。

## 4. 协议映射与字节序核对表

| C2S Opcode | C2S 消息名 | S2C Opcode | S2C 消息名 | 关键字段与原生标签 |
| --- | --- | --- | --- | --- |
| `0x2F1A` (`12058`) | `PvpSystem::GetPvpTournamentFinalPlayerIds` | `0x8515` (`34069`) | `PvpSystem::GetPvpTournamentFinalPlayerIds` | `PrevFinalPlayerIds` (`struct_hdr` `32084\|45978`) + `key` (`wstring`) + `value` (`wstring`) |
| `0x658E` (`25998`) | `PvpSystem::GetPvpTournamentWinner` | `0x9758` (`38744`) | `PvpSystem::GetPvpTournamentWinner` | `WinnerPlayerId` (`wstring`) |
| `0x65F4` (`26100`) | `PvpSystem::UpdatePvpTournamentCancel` | `0x2BB2` (`11186`) | `PvpSystem::UpdatePvpTournamentCancel` | `IsCancel` (`bool` / `u8` 0\|1) |
| `0x6DB9` (`28089`) | `PvpSystem::RequestSetPvpAwaiting` | `0x3D6C` (`15724`) | `PartialListPlayersDynamicInfo` | `AccountId` + `PlayerId` + `DynamicInfo.IsPvpAwaiting` (`bool8`) |
| `0xF9C3` (`63939`) | `AutoBattleSystem::GetAutoBattleChannelList` | `0xDB71` (`56177`) | `AutoBattleSystem::GetAutoBattleChannels` | `Channels` (`array` `14449\|14652`, 元素为 `item_N` + `45978` + `wstring` + `wstring`) |

## 5. 接线后验证命令

```bash
# 1. 全量编译（须 0 错误）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L006 独立协议分发与逐字节编解码测试
CP="server-source/build/classes:server-source/src/main/resources:app/lib/*"
mkdir -p /tmp/l006-test-classes
javac --release 21 -encoding UTF-8 -cp "$CP" -d /tmp/l006-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L006ProtocolRouterTest.java
java -ea -cp "/tmp/l006-test-classes:$CP" org.jfzr.expansion.L006ProtocolRouterTest

# 3. 运行 6 组存量核心回归套件
javac --release 21 -encoding UTF-8 -cp "$CP" -d /tmp/l006-test-classes \
  server-source/src/test/java/P12AllWavesRegression.java \
  server-source/src/test/java/P12DeepeningRegression.java \
  server-source/src/test/java/org/jfzr/pvp/PvpTournamentStateMachineRegression.java \
  server-source/src/test/java/org/jfzr/pvp/arena/autobattle/AutoBattleRoomListRegression.java \
  server-source/src/test/java/org/jfzr/protocol/PacketReaderBoundsRegression.java \
  server-source/src/test/java/PvpLeaveRoomRegression.java

java -ea -cp "/tmp/l006-test-classes:$CP" P12AllWavesRegression
java -ea -cp "/tmp/l006-test-classes:$CP" P12DeepeningRegression
java -ea -cp "/tmp/l006-test-classes:$CP" org.jfzr.pvp.PvpTournamentStateMachineRegression
java -ea -cp "/tmp/l006-test-classes:$CP" org.jfzr.pvp.arena.autobattle.AutoBattleRoomListRegression
java -ea -cp "/tmp/l006-test-classes:$CP" org.jfzr.protocol.PacketReaderBoundsRegression
java -ea -cp "/tmp/l006-test-classes:$CP" PvpLeaveRoomRegression
```
