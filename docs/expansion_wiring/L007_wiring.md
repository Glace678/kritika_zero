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
