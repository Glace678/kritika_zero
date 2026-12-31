# L007 组队小游戏多模式彩蛋与 06:00 快照协议次日接线清单

本清单仅在次日合入窗口修改存量共享文件；当前分支严格保持零共享文件修改，所有逻辑均封装在 `org.jfzr.expansion.l007` 内。

## 1. 角色动态快照 `PartyMiniGameCountInfoList` 填充（2 行）
- **目标文件**：`server-source/src/main/java/org/jfzr/protocol/RoleDynamicNativeCodec.java:L315` 与角色动态快照构造处
- **接线动作**：
  1. 在 `RoleDynamicNativeCodec.java:L315` 将 `empty(wire, "PartyMiniGameCountInfoList", 52878);` 替换为 `intMap(wire, "PartyMiniGameCountInfoList");`。
  2. 在登录动态快照填充处写入 `dynamicInfo.put("PartyMiniGameCountInfoList", L007MiniGameProtocolSnapshot.toDynamicSnapshotEntries(ledger.queryCounts(characterId, nowMs)));`。

## 2. `0x52B8` (`PartyMiniGameSystem::End`) 替换编码（2 行）
- **目标文件**：`server-source/src/main/java/org/jfzr/pvp/PartyMiniGameService.java:L1179`（原调用 `PartyMiniGameBroadcaster.encodeEnd` 处）
- **接线动作**：
  1. 结算完成时调用 `MatchSettlement settlement = L007MiniGameEasterEggSettler.settle(modeConfig, runRecords, nowMs);`。
  2. 将 `Packet endPush = PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_NORMAL);` 替换为 `Packet endPush = L007MiniGameProtocolSnapshot.encodeEndPacket(PartyMiniGameBroadcaster.END_TYPE_NORMAL, settlement);`。

## 3. 跨日 `Asia/Shanghai 06:00` 推送 `0xE230` (`Reset`)（2 行）
- **目标文件**：组队小游戏定时巡检入口（严禁修改 `DailyTimer.java`，复用小游戏自有调度循环）
- **接线动作**：
  1. 在周期巡检中调用 `L007MiniGameProtocolSnapshot.DailyCountLedger#pollCrossDayReset(lastTickMs, nowMs)`，按 `DailyGrants.businessDay(Instant.ofEpochMilli(nowMs))` 判定是否跨越北京时间 `06:00`。
  2. 若返回非空 `Packet resetPacket`，向在线会话广播 `0xE230` (`Reset`)，并在小游戏日上限查询处以 `L007MiniGameProtocolSnapshot.businessDayStartMs(nowMs)` 替换原 UTC 00:00 的 `dayStart`。

---

<!-- Merged from PR #952 -->

# L007 Expansion Wiring Guide: 格子道具托管结算与 0x63BE 动作抗刷盾

## 1. 模块清单

- `org.jfzr.expansion.l007.L007ActionAntiCheatShield`: `0x63BE` (`Action`) / `0x7391` (`GoalEventStage`) / `0xB86D` (`EndEventStage`) 前置抗刷防火墙，执行载荷长度与动作枚举白名单校验、400ms 最小动作冷却与滑动窗口限流、`P12WaveStateDao.runRead` + 内存索引零写锁查房，以及 `SecureRandom` 权威掷骰。
- `org.jfzr.expansion.l007.L007TileRewardEscrow`: 格子道具托管状态机，将 `{0, 6, 12, 18}` 格的 `Event_Bind_EnhanceStone` 暂存至 `l007_minigame_tile_escrow`，生成真实 `0x76AE` (`S2C_TILE_REWARD`) 载荷（彻底废弃虚假 `"Gold"` 推送），仅在合法结算且满足 `started_at > 0L && (now - started_at) >= 10_000L`、同账号互斥、60s 冷却与每日 10 次上限后原子兑现入包，否则全部作废。

## 2. 2 行注册接入代码

在 `PartyMiniGameService.dispatchPacket` / `dispatchActiveMatchPacket` 中接入抗刷盾与托管结算器仅需以下 2 行注册调用：

```java
// 1) 在 0x63BE / 0x7391 / 0xB86D 进入写事务前执行前置防火墙（零写锁拦截 + SecureRandom 权威掷骰）
L007ActionAntiCheatShield.ShieldDecision shield = L007ActionAntiCheatShield.shared().guardPacket(dao, characterId, op, body, now);

// 2) 在 0x63BE 落格与 0xB86D 结算/断线处替换即时发奖为托管暂存与原子兑现（started_at <= 0 一律作废）
L007TileRewardEscrow.SettlementOutcome escrow = L007TileRewardEscrow.settleAndRedeemInConn(conn, matchId, playerIds, startedAt, nowMillis);
```

### 配套接入点说明

1. **进房/离房同步活跃索引**：`autoMatch` 成功时调用 `L007ActionAntiCheatShield.shared().registerActiveMatch(characterId, matchId)`；`onDisconnect` / `kickPlayer` / `endEventStage` 关房时调用 `unregisterActiveMatch(characterId)` / `clearMatchIndex(matchId)` 与 `L007TileRewardEscrow.voidForPlayerInConn(conn, matchId, characterId, now)`。
2. **动作落格暂存与真实 `0x76AE` 广播**：在 `actionAtomic` 中使用 `shield.authoritativeDice()` 替代 `nowMillis ^ (characterId * 31L)`，调用 `L007TileRewardEscrow.stageTileRewardInConn(conn, matchId, characterId, serial, newPos, timedOut, nowMillis)`，仅在 `stageResult.staged()` 时广播 `stageResult.tileRewardPacket()`，移除原 `publishTileRewardIfEarned` 中的虚假 `"Gold"` 推送。
3. **结算时长守卫**：在 `applyRewardCaps` 中使用 `L007TileRewardEscrow.computeMatchDurationMs(startedAt, nowMillis)` 替换 `startedAt > 0L ? nowMillis - startedAt : MIN_REWARD_DURATION_MS`，保证 `started_at <= 0L` 时严格返回 `0L` 并拒绝发奖。

## 3. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py --build-dir /tmp/build-l007
```

---

<!-- Merged from PR #983 -->

# L007 竞猜封盘锁与防重放网关接入说明

## 1. 接入目标

将既有竞猜下注（`0x30A2` / `OP_BETTING_REQUEST`）与领奖/流局退款（`0xAB57` / `OP_BETTING_REWARD`）路由切入 `org.jfzr.expansion.l007.L007BettingRiskGateway`，在不改动存量表迁移文件的前提下启用：

1. 事务内（`P12WaveStateDao.runAtomic(true, ...)` 写锁临界区内）毫秒级权威时钟封盘判定（`close_at > 0` 且 `txNow < close_at` 且 `state == 'OPEN'`）。
2. 轮次单向严格状态机：`OPEN -> CLOSED -> SETTLED`（禁止跳过 `CLOSED` 或提前开奖）以及 `OPEN/CLOSED -> VOID`（冻结退款快照）。
3. 会话级 256 位环回滑动窗口 + 持久化 `l007_betting_idempotency(character_id, opcode, round_id, client_nonce)` 双层防重放。

## 2. 2 行路由挂载代码

在 `server-source/src/main/java/org/jfzr/feature/P12EconomyService.java` 的 `handleBettingAndLucky(...)`（约 `L408-L413`）中，将原 `0x30A2` 与 `0xAB57` 分派替换为以下 2 行：

```java
if (opcode == OP_BETTING_REQUEST) { return org.jfzr.expansion.l007.L007BettingRiskGateway.routeBettingRequest(stateDao, characterId, clientSession, packet, overrides); }
if (opcode == OP_BETTING_REWARD) { return org.jfzr.expansion.l007.L007BettingRiskGateway.routeBettingReward(stateDao, characterId, clientSession, packet, overrides); }
```

## 3. 运维/调度侧状态机调用对应关系

| 原入口 | L007 网关入口 | 新增不变量 |
| --- | --- | --- |
| `P12EconomyService.openBettingRound(...)` | `L007BettingRiskGateway.defaultGateway().openBettingRound(...)` | 强制 `closeAt > openAt > 0`，拒绝 `closeAt == 0` |
| `P12EconomyService.closeBettingRound(...)` | `L007BettingRiskGateway.defaultGateway().closeBettingRound(...)` | 仅允许 `OPEN -> CLOSED` |
| `P12EconomyService.settleBettingRound(...)` | `L007BettingRiskGateway.defaultGateway().settleBettingRound(...)` | 仅允许 `state = 'CLOSED' AND close_at <= txNow` |
| 异常流局退款（新增） | `L007BettingRiskGateway.defaultGateway().voidBettingRound(...)` | 仅允许 `OPEN/CLOSED -> VOID`，原子冻结退款池快照 |

## 4. 校验与回滚

- 编译验证：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py --build-dir /tmp/build-l007`
- 安全回归：运行 `org.jfzr.expansion.l007.L007BettingCloseLockSecurityTest`
- 回滚方式：移除上述 2 行路由挂载即可恢复原 `P12EconomyService` 分派，独立表 `l007_betting_idempotency` 不影响存量表结构。

---

<!-- Merged from PR #989 -->

# L007 竞猜扩展包次日挂载清单

本扩展包在严格遵守 200 路全并发硬文件锁的前提下独立交付于 `org.jfzr.expansion.l007`，次日合流阶段仅需在主干挂载以下 2 处注册代码即可接通 `0xC5DB -> 0x5C6E`、`0x00A7` 推送与竞猜轮次生命周期调度。

## 1. 路由层挂载 `0xC5DB` (`RequestActivatedBettingList`)

在 `server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`（`tryHandle` 入口、`!P12BinaryWireCodec.supportsC2s(opcode)` 判定之前）增加 1 行分发：

```java
if (opcode == org.jfzr.expansion.l007.L007BettingProtocolHandler.OP_C2S_ACTIVATED_LIST) {
  return org.jfzr.expansion.l007.L007BettingProtocolHandler.tryHandle(
      new P12WaveStateDao(context.database(), batchEngineFor(context.database())),
      clientSession, packet, reply -> context.sendPacket(clientSession, reply));
}
```

> 可选同步项：在 `server-source/src/main/java/org/jfzr/feature/P12EconomyService.java` 的 `readBettingStake` 中将主体委托给 `L007BettingWireDecoder.readBettingStake(body)`，即可消除原生数组下注包的 12B/16B 长度截断。

## 2. 启动调度器与角色登录 `0x00A7` 推送

### 2.1 服务器启动挂载 `L007BettingLifecycleEngine`

在 `server-source/src/main/java/org/jfzr/Bootstrap.java`（`installCoreServices(GameContext gameContext)` 末尾）增加 1 行启动调用：

```java
new org.jfzr.expansion.l007.L007BettingLifecycleEngine(
    new org.jfzr.data.dao.P12WaveStateDao(db, org.jfzr.feature.P12WaveRouter.batchEngineFor(db)),
    (charId, pkt) -> gameContext.sessions().all().stream()
        .filter(s -> s.characterId() == charId)
        .forEach(s -> gameContext.sendPacket(s, pkt)))
    .start(1000L);
```

### 2.2 角色选角登录推送 `0x00A7` (`OnNoticeBettingRewardStatus`)

在 `server-source/src/main/java/org/jfzr/handler/RoleSelection.java`（`sendSessionPreferenceRestoration(GameHandler game, Session clientSession)` 末尾）增加 1 行推送调用：

```java
org.jfzr.expansion.l007.L007BettingProtocolHandler.pushRewardStatusOnLogin(
    prefDao, clientSession.characterId(),
    pkt -> StagePresentationFrames.sendCapturedPacket(game, clientSession, pkt));
```

## 3. 合流后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py --build-dir /tmp/build-l007
java -ea -cp "/tmp/build-l007/test-classes:/tmp/build-l007/server.jar:app/lib/*" org.jfzr.expansion.L007BettingLifecycleTest
java -ea -cp "/tmp/build-l007/test-classes:/tmp/build-l007/server.jar:app/lib/*" org.jfzr.economy.zenith.LoopG11BettingClosureRegression
```

---

<!-- Merged from PR #990 -->

# L007 组队小游戏生命周期守护接线指南

> 目标：在次日合入主线时，通过 **2 行注册代码** 将 `org.jfzr.expansion.l007` 接入服务端启动流程与组队退队/踢人事件路径，零侵入启用 `PartyMiniGameService` 全部 5 项生产钩子与防逃逸闭环。

## 1. 启动装配（1 行）

**挂载位置**：`server-source/src/main/java/org/jfzr/Bootstrap.java` 的 `installCoreServices(GameContext gameContext)` 末尾（第 328 行之后）。

```java
org.jfzr.expansion.l007.L007PartyMiniGameBootstrap.install(gameContext, new org.jfzr.data.dao.P12WaveStateDao(db));
```

该调用严格幂等，按以下顺序完成装配：
1. 初始化逃逸防重置账本表 `l007_pmg_escape_ledger`（事务外幂等建表）；
2. 调用 `PartyMiniGameService.cleanupStaleMatchesOnStartup(dao, nowMillis)` 清理残留 `LOBBY`/`PLAYING` 僵尸局；
3. 调用 `PartyMiniGameService.bindSessionWalletSync(ctx)` 绑定结算全员钱包同步；
4. 调用 `PartyMiniGameService.bindOnlineSessionChecker(ctx)` 绑定在线会话检查；
5. 调用 `PartyMiniGameService.setTileRewardPushHook(...)` 通过 `ctx.sendPacket` 推送真实格子道具包 `0x76AE`；
6. 调用 `PartyMiniGameService.startTimeoutScheduler(dao, 1000L)` 启动 15s 回合超时 / 60s 大厅超时 / 180s 整局超时自动调度。

**停机回收（可选，置于 `Bootstrap.run(...)` 的 `finally` 块中）**：
```java
org.jfzr.expansion.l007.L007PartyMiniGameBootstrap.shutdown();
```

## 2. 退队 / 踢人联动回调（1 行）

**挂载位置**：`server-source/src/main/java/org/jfzr/party/PartyRuntimeService.java` 的 `leaveInternal(...)`（第 729 行 `finishEnterWaiting(completed);` 之后）及 `kick(...)`（第 638 行 `finishEnterWaiting(completed);` 之后），在释放 `synchronized (state)` 锁后调用：

```java
org.jfzr.expansion.l007.L007PartySyncLifecycleGuard.onPartyMemberLeft(new org.jfzr.data.dao.P12WaveStateDao(state.database()), this, removed.charId, kicked);
```

- 严格在 `PartyRuntimeService` 内部锁释放后执行，只读复用 `getMyPartyInfo` 与 `memberIdsOf`，不破坏锁顺序。
- 若成员正处于 `LOBBY`，立即移除并平滑迁移宿主（`host_id`）及广播 `Leave (0xD776)`。
- 若成员正处于 `PLAYING`，先写入 `l007_pmg_escape_ledger`（按 `DailyGrants.businessDay` 计入当日次数 + 60s 冷却），再离场并广播 `Leave (0xD776)`；若为 2 人局且留局队友已完成有效操作并达到保底时长，则自动触发保底参与档位结算。

## 3. 验收与回滚

- **编译验证**：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py --build-dir /tmp/build-l007`
- **回归验证**：运行 `L007PartyMiniGameLifecycleTest` 与 `PhaseEPvpRaidRegression`
- **回滚方案**：移除上述 2 行注册代码并调用 `L007PartyMiniGameBootstrap.shutdown()`，不影响存量 `minigame_*` 表结构与原版协议。
