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

---

<!-- Merged from PR #1000 -->

# L007 扩展包接线指南（竞猜选项白名单、赔率封顶与零误差总账守恒）

## 1. 背景与定位

L007 扩展包（`org.jfzr.expansion.l007`）在不修改存量共享文件（`P12EconomyService.java`、`P12MarketAudit.java`、`P12StockSaveBridge.java`）的前提下，提供了三个独立可验证的核心组件：

- `L007BettingOddsAndOptionGuard`：轮次正整数选项白名单（拒绝 `<= 0`、`-1` / `0xFFFFFFFF` 及未注册选项）与精确 `BigInteger` 封顶赔率（默认 `maxOddsBps = 1_000_000`，即 100x），区分实时展示赔率与结算派彩。
- `L007BettingConservationEngine`：零误差结算/流局引擎，结算时原子记账划转抽水至 `system:betting_fee`、向下取整粉尘至 `system:betting_dust`、赔率封顶超额部分至 `system:betting_reserve`，流局（`VOID`）全额退本且 `fee = dust = 0`。账户命名严格保持 `betting:round:<id>`，与 `OrdinaryMailJournal.java:L234-L236` 的满钱包邮件回退校验兼容。
- `L007BettingAuditPatrol`：严格等式守恒巡检（仅汇总 `PLACED`/`CLAIMED`/`LOST`/`REFUNDED` 有效状态票据），验证 `totalStake == claimed + unclaimedPlanned + feeTransferred + dustTransferred + reserveTransferred + refunded` 与 `roundAccountNet == unclaimedPlanned`，并专门扫描 `economy_double_entry_journal` 中来源为 `system:betting` 的非授权退本分录。

## 2. 次日最小接线建议

### 2.1 将 `L007BettingAuditPatrol` 接入 `P12MarketAudit.runConservationPatrol`

在 `P12MarketAudit.runConservationPatrol(P12WaveStateDao stateDao)` 中，将原有基于 `<=` 不等式且未过滤票据状态的 `inspectBettingConservation(conn)` 替换为调用 `L007BettingAuditPatrol.runPatrol(conn)`：

```java
L007BettingAuditPatrol.AuditPatrolReport l007Report = L007BettingAuditPatrol.runPatrol(conn);
int bettingChecked = l007Report.roundsChecked();
int bettingViolations = l007Report.violations();
if (!l007Report.legacyBypassAlerts().isEmpty()) {
  for (var alert : l007Report.legacyBypassAlerts()) {
    LOG.error("[market-audit] Legacy system:betting bypass detected: txId={} sink={} amount={} opcode={}",
        alert.txId(), alert.sinkAccount(), alert.amount(), alert.reasonOpcode());
  }
}
```

### 2.2 将白名单与封顶引擎接入 `P12EconomyService`

1. **开盘阶段**（`P12EconomyService.openBettingRound`）：新增重载或通过配置传入场次允许的正整数选项集合，调用 `L007BettingOddsAndOptionGuard.registerRoundOptionsInTx(conn, roundId, allowedOptions)` 落库。
2. **下注阶段**（`P12EconomyService.handleBettingRequest`）：将 `PacketReader(body).u32()` 原始无符号值直接交由 `L007BettingOddsAndOptionGuard.requireAllowedRawOptionU32(conn, rawOptionU32, roundId)` 校验，杜绝 `0xFFFFFFFF` 强转为 `-1` 碰撞未结算默认 `winning_option = -1`。
3. **展示赔率**（`P12EconomyService.populateBettingInfoInTx`）：使用 `L007BettingOddsAndOptionGuard.computeDisplayOdds(...)` 输出实时展示赔率，对 `0xBCE9` 的 `u32` 字段仅在展示层调用 `clampForU32Display(...)` 而不影响结算真实派彩。
4. **结算与领奖**（`P12EconomyService.settleBettingRound` / `claimSettledBettingPayoutAtomic`）：委托 `L007BettingConservationEngine.settleRound(...)`、`voidRound(...)` 与 `claimRoundOutcome(...)`，确保抽水、粉尘与超限赔率储备在结算时原子离开 `betting:round:<id>`，全部领取后 `roundAccountNet == 0`。

### 2.3 废弃/收紧 `P12StockSaveBridge.claimBettingRewardAtomic`

`P12StockSaveBridge.java:L319-L352` 的 `public static claimBettingRewardAtomic` 不检查 `p12_betting_round.state = 'SETTLED'`，且直接从 `system:betting` 记账退本，构成竞猜未结算套现旁路。建议分两步收紧：

1. **第一步（立即止血）**：将 `claimBettingRewardAtomic` 标记 `@Deprecated(forRemoval = true)` 并收窄可见性为包私有（或直接拒绝存在 `p12_betting_round` 记录的任意轮次调用，仅在无轮次历史测试夹具中显式放行）。
2. **第二步（彻底移除）**：迁移 `ZenithLedgerRegression.bettingLegacyNoRoundLedger` 至 `L007BettingConservationEngine.voidRound` + `claimRoundOutcome` 后，删除 `P12StockSaveBridge.claimBettingRewardAtomic` 及其 `StockLedgerRows.claimPlacedTicketInTx` 遗留方法。

## 3. 兼容与回滚保障

- **邮件回退链路不变**：`L007BettingConservationEngine.bettingPoolAccount(roundId)` 继续使用 `"betting:round:" + roundId`，满足 `OrdinaryMailJournal.java:L234-L236` 正则 `betting:round:[1-9][0-9]{0,18}`，玩家钱包满额时发往 `escrow:mail:<charId>:<mailId>` 的审计验证保持 100% 兼容。
- **表结构增量隔离**：新增表均以 `l007_betting_*` 命名，不修改 `p12_betting_round`、`p12_betting_ticket` 或 `economy_double_entry_journal` 既有列定义。
- **验证入口**：接线完成后运行 `python3 server-source/build.py --build-dir /tmp/build-l007`、`L007BettingConservationTest` 及 `LoopG11BettingClosureRegression`。

---

# L007 竞猜三模块统一守恒账本、流局状态与封盘赔率契约

为消除并行合入的三组竞猜模块（`L007BettingRiskGateway`、`L007BettingLifecycleEngine`、`L007BettingConservationEngine`）在组合接入时的口径冲突，L007 包内已统一为单一权威契约（零共享存量文件修改）：

1. **守恒出账口径统一**：
   - `L007BettingStore.queryRoundJournalPayout` 仅统计 `sink_account LIKE 'character:%' OR sink_account LIKE 'mail:%' OR sink_account LIKE 'escrow:mail:%'` 的玩家派彩出账，排除 `system:betting_fee`、`system:betting_dust`、`system:betting_reserve` / `system:betting_odds_cap_reserve` 系统划转。
   - `L007BettingRiskGateway.settleBettingRound` 与 `L007BettingLifecycleEngine.settleRound` 统一委托 `L007BettingConservationEngine.settleClosedRoundInTx` 执行四项零误差守恒划转（抽水、粉尘、超限储备、玩家派彩），`RiskGateway` 领奖统一复用 `L007BettingOddsAndOptionGuard.computeCappedTicketPayout`（默认 100.0x 封顶）。
2. **流局状态机统一**：
   - `VOID` 为权威流局终态，同时全链路兼容 `VOID_REFUNDING` 过渡态：`L007BettingProtocolHandler.hasAcquireableRewardInTx`、`L007BettingLifecycleEngine`、`L007BettingRiskGateway`、`L007BettingConservationEngine` 与 `L007BettingAuditPatrol` 均识别 `VOID` 与 `VOID_REFUNDING`，全员退完后自动收口至 `VOID`，0 死锁、0 巡检误报。
3. **封盘与防提前开奖铁闸统一**：
   - 三组模块统一禁止 `closeAtMillis <= openAtMillis`（不再放行 `close_at = 0`），开奖强制校验 `close_at > 0 && txNow >= close_at` 且开奖前处于 `CLOSED`（`LifecycleEngine` / `ConservationEngine` 在 `txNow >= close_at` 时先原子 `OPEN -> CLOSED` 再结算，`RiskGateway` 严格要求显式 `CLOSED`）。
4. **展示与结算赔率统一**：
   - `L007BettingProtocolHandler.computeOptionOdds` 复用 `L007BettingOddsAndOptionGuard.DEFAULT_MAX_ODDS_BPS`（100.0x）对 `0x5C6E` 实时赔率封顶，与实际派彩严格一致。
5. **跨模块回归入口**：
   - `org.jfzr.expansion.L007BettingUnifiedIntegrationTest`
   - `org.jfzr.expansion.l007.L007BettingConservationTest`
   - `org.jfzr.expansion.l007.L007BettingCloseLockSecurityTest`
   - `org.jfzr.expansion.L007BettingLifecycleTest`
