# L010 Period Event Reward Hardening — Expansion Wiring Guide

## Overview
`org.jfzr.expansion.l010` provides a self-contained, zero-conflict hardening layer for `EventSystem::RequestPeriodEventsReward` that closes all three baseline gaps without modifying locked P12/P4 core files:

1. **Dual-Opcode & Dual-Format Compatibility (`L010EventWireCodec`)**:
   - Accepts both `0x40B8` (`opcodes.csv:L429` authoritative hash) and `0x566E` (legacy `P12OnTimeAndPeriodEventService` opcode).
   - Decodes both native bounded `EventIds` arrays (`tag=34494`, `type=14652`, `<= 64` items, optional trailing `u32` tier) and legacy single `wstring` (+ optional `u32` tier).
   - Encodes S2C `SendEventsRewardFailed (0x2DA1 / 11681)` strictly matching `p12_s2c_catalog.tsv:L272` (`EventIds|array|34494|14652`).
2. **In-Transaction Window Check & Dual-Scope Deduplication (`L010PeriodEventRewardService` + `L010PeriodEventLedger`)**:
   - Every event claim executes inside `P12WaveStateDao.runAtomic(true, ...)` and calls `P12EventConfigStore.isEventActiveInTx(conn, eventKey, P12EventConfigStore.monotonicNowMillis(clock.millis()))`.
   - Independent ledger table `l010_period_event_claim(scope_key, event_key, reward_tier, business_day_cst, claimed_at, PRIMARY KEY (scope_key, event_key, reward_tier, business_day_cst))` enforces `ACC:<accountId>` (account-wide) or `CHR:<characterId>` (character-scoped) deduplication based on `l010_period_event_scope`.
   - Reward amounts/items are read strictly from `p12_event_reward_config` with zero hardcoded values.
3. **Strict Stock Readiness Pre-Check & Full Rollback**:
   - Verifies `P12StockSaveBridge.isEnabled()`, stock `game_character` row/wallet readiness, and all 5 stock inventory tables prior to committing any claim row.
   - Any missing table, disabled bridge, wallet overflow, or `RewardInventory.Full` throws `BusinessRejectionException`, rolling back the entire transaction (0 dangling claim rows, 0 swallowed rewards).
4. **Unified `0x2DA1` Failure Push**:
   - Every rejection branch appends `SendEventsRewardFailed (0x2DA1)` to `WorldBossQueries.PUSH_PACKETS_KEY` (P12 channel) or sends directly via `GameContext.sendPacket` / `Consumer<Packet>` (P4 channel).

## Wiring Integration Points

### 1. P12 Wave Router / Event Session Integration
When integrating into `P12EventSessionService` or `P12WaveRouter`:
```java
if (L010PeriodEventRewardService.supports(opcode)) {
  return L010PeriodEventRewardService.defaultInstance()
      .handle(stateDao, characterId, accountId, opcode, packet, overrides);
}
```
- `P12WaveRouter.emitPushPackets` automatically flushes `overrides.get(WorldBossQueries.PUSH_PACKETS_KEY)` to `replySink`.
- `P12StockSaveBridge.STOCK_GOLD_SYNC_KEY` and `P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY` are populated in `overrides` whenever rewards succeed.

### 2. P4 Direct Session Handler Integration
When integrating into a P4 handler with `GameContext` and `Session`:
```java
if (L010PeriodEventRewardService.supports(packet.opcode())) {
  L010PeriodEventRewardService.defaultInstance()
      .handleP4(gameContext, session, stateDao, packet);
  return;
}
```
- Failed event IDs are pushed directly via `gameContext.sendPacket(session, failedPushPacket)`.

### 3. Configuring Account-Level vs Character-Level Period Events
```java
L010PeriodEventRewardService.configureEventScope(
    stateDao, "EVENT_KEY_ACCOUNT_WIDE", L010PeriodEventRewardService.ClaimScope.ACCOUNT);
```
Events without an explicit row in `l010_period_event_scope` default to `ClaimScope.CHARACTER` (`CHR:<characterId>`).

## Verification
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -cp "server-source/build/classes:app/lib/*" \
  -d /tmp/l010-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L010PeriodEventRewardTest.java
java -ea -cp "/tmp/l010-test-classes:server-source/build/classes:server-source/src/main/resources:app/lib/*" \
  org.jfzr.expansion.L010PeriodEventRewardTest
```
