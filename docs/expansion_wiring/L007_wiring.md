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
