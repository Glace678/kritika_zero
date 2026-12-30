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
