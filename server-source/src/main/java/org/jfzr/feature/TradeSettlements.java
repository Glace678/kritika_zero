// 【模块职责】执行两方正常确认后的结算或双方同意的普通取消。
// 【上游入口与下游输出】上游已识别请求，下游仍是同一持久化库存交换及清理。
// 【线程模型与不变量】同一交易的确认、持久化与通知沿用原有检查、原子性和锁单。
// 【安全修改指南（供人类与轻量 AI 阅读）】以两个自有角色的同意交易完成记录比较实际币种和道具所有者。

package org.jfzr.feature;

import static org.jfzr.feature.TradeEscrowBook.FIRST_APPROVER;
import static org.jfzr.feature.TradeEscrowBook.LOCKED_SNAPSHOT_HASH;
import static org.jfzr.feature.TradeEscrowBook.OFFER_UPDATED_MS;
import static org.jfzr.feature.TradeEscrowBook.QUANTITIES;
import static org.jfzr.feature.TradeEscrowBook.TRADES_BY_ID;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeTransactionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.jfzr.feature.P12SocialService.OP_TRADE_CANCEL;
import static org.jfzr.feature.P12SocialService.OP_TRADE_FIRST_CONFIRM;
import static org.jfzr.feature.P12SocialService.OP_TRADE_SECOND_CONFIRM;
import static org.jfzr.feature.P12SocialService.TradeEscrowState;

final class TradeSettlements {
  private static final int VERSION_INVALID = -1;
  private static final int VERSION_LEGACY = -2;
  static final long MIN_CONFIRM_COOLDOWN_MS = TradeTransactionService.MIN_CONFIRM_COOLDOWN_MS;
  private static final Logger log = LoggerFactory.getLogger(TradeSettlements.class);

  private TradeSettlements() {}

  static void handleTradeConfirmOrCancel(P12WaveStateDao stateDao, String actorName,
      String tradeId, int opcode, int partyId, boolean strict, byte[] body,
      Map<String, Object> overrides) {
    if (opcode == OP_TRADE_FIRST_CONFIRM) {
      handleFirstConfirm(stateDao, actorName, tradeId, partyId, strict, body, overrides);
      return;
    }
    if (opcode == OP_TRADE_SECOND_CONFIRM) {
      commitAtomicTrade(stateDao, actorName, tradeId, partyId, strict, body, overrides);
      return;
    }
    if (opcode == OP_TRADE_CANCEL) {
      handleCancel(stateDao, tradeId, partyId, overrides);
    }
  }

  private static int resolveExpectedVersion(byte[] body) {
    Integer parsed;
    try {
      parsed = P12SocialService.parseOptionalExpectedVersion(body);
    } catch (IllegalArgumentException invalid) {
      return VERSION_INVALID;
    }
    if (parsed == null) {
      return TradeTransactionService.allowLegacyZeroByteConfirm()
          ? VERSION_LEGACY
          : VERSION_INVALID;
    }
    return parsed;
  }

  private static void handleFirstConfirm(P12WaveStateDao stateDao, String actorName,
      String tradeId, int partyId, boolean strict, byte[] body, Map<String, Object> overrides) {
    if (tradeId == null || tradeId.isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    int expectedVersion = resolveExpectedVersion(body);
    if (expectedVersion == VERSION_INVALID) {
      overrides.put("Result", 1);
      return;
    }
    boolean legacyUnversioned = expectedVersion == VERSION_LEGACY;
    TradeEscrowState[] locked = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      boolean confirmable = "OPEN".equals(existing.status()) || "ESCROW".equals(existing.status());
      if (!isParticipant(existing, partyId) || !confirmable || existing.partnerId() < 1) {
        overrides.put("Result", 1);
        return existing;
      }
      if (!legacyUnversioned && TradeEscrowBook.currentVersion(id) != expectedVersion) {
        overrides.put("Result", 1);
        return existing;
      }
      long remainingMs = remainingCooldownMs(id, legacyUnversioned);
      if (remainingMs > 0L) {
        overrides.put("Result", 1);
        overrides.put("CooldownMs", remainingMs);
        return existing;
      }
      TradeEscrowState nextLocked = TradeEscrowBook.withStatus(existing, "LOCKED");
      TradeEscrowBook.persistEscrow(stateDao, nextLocked);
      String snapshotHash = computeSnapshotHashForLock(stateDao, existing, QUANTITIES.get(id));
      if (snapshotHash == null) {
        overrides.put("Result", 1);
        return existing;
      }
      LOCKED_SNAPSHOT_HASH.put(id, snapshotHash);
      FIRST_APPROVER.put(id, partyId);
      TradeEscrowBook.bumpVersion(id);
      locked[0] = nextLocked;
      return nextLocked;
    });
    if (locked[0] == null) {
      overrides.putIfAbsent("Result", 1);
      return;
    }
    overrides.put("Confirmer", actorName);
  }

  private static void handleCancel(P12WaveStateDao stateDao, String tradeId,
      int partyId, Map<String, Object> overrides) {
    healCharacterOrphansOnCancel(stateDao, partyId);
    if (tradeId == null || tradeId.isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    TradeEscrowState[] cancelled = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      if (!isParticipant(existing, partyId) || "COMMITTING".equals(existing.status())
          || TradeEscrowBook.IN_FLIGHT_COMMITS.contains(id)) {
        overrides.put("Result", 1);
        return existing;
      }
      boolean conserved = P12EconomyService.verifyUidConservation(
          existing.itemsA(), existing.itemsB(), existing.itemsA(), existing.itemsB());
      TradeEscrowBook.removeTradeIndex(existing);
      cancelled[0] = new TradeEscrowState(existing.tradeId(), existing.initiatorId(),
          existing.partnerId(), existing.targetName(), 0L, 0L, 0L, Set.of(), Set.of(),
          conserved ? "ROLLED_BACK" : "CONSERVATION_ERROR");
      return null;
    });
    if (cancelled[0] == null) {
      overrides.putIfAbsent("Result", 1);
      return;
    }
    TradeEscrowBook.persistEscrow(stateDao, cancelled[0]);
  }

  private static boolean isParticipant(TradeEscrowState existing, int partyId) {
    return partyId == existing.initiatorId()
        || (existing.partnerId() > 0 && partyId == existing.partnerId());
  }

  private static long remainingCooldownMs(String tradeId, boolean legacyUnversioned) {
    long baseCooldownMs = resolveConfirmCooldownMs();
    long cooldownMs = legacyUnversioned
        ? Math.max(baseCooldownMs, TradeTransactionService.DEFAULT_CONFIRM_COOLDOWN_MS)
        : baseCooldownMs;
    if (cooldownMs <= 0L) {
      return 0L;
    }
    Long updatedMs = OFFER_UPDATED_MS.get(tradeId);
    if (updatedMs == null || updatedMs <= 0L) {
      return 0L;
    }
    long elapsedMs = System.currentTimeMillis() - updatedMs;
    return elapsedMs < cooldownMs ? cooldownMs - elapsedMs : 0L;
  }

  private static String computeSnapshotHashForLock(
      P12WaveStateDao stateDao, TradeEscrowState state, Map<Long, Integer> quantities) {
    try {
      if (stateDao == null || !P12StockSaveBridge.isEnabled()) {
        return TradeEscrowBook.computeSnapshotHash(null, state, quantities);
      }
      try (Connection conn = stateDao.database().open()) {
        return TradeEscrowBook.computeSnapshotHash(conn, state, quantities);
      }
    } catch (BusinessRejectionException | SQLException rejected) {
      return null;
    }
  }

  static long resolveConfirmCooldownMs() {
    String raw = System.getProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
    if (raw == null || raw.isBlank()) {
      return TradeTransactionService.DEFAULT_CONFIRM_COOLDOWN_MS;
    }
    try {
      return Math.max(TradeTransactionService.MIN_CONFIRM_COOLDOWN_MS, Long.parseLong(raw.trim()));
    } catch (NumberFormatException ignored) {
      return TradeTransactionService.DEFAULT_CONFIRM_COOLDOWN_MS;
    }
  }

  private static void commitAtomicTrade(P12WaveStateDao stateDao, String actorName, String tradeId,
      int partyId, boolean strict, byte[] body, Map<String, Object> overrides) {
    overrides.put("Confirmer", actorName);
    if (tradeId == null || tradeId.isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    int expectedVersion = resolveExpectedVersion(body);
    if (expectedVersion == VERSION_INVALID) {
      overrides.put("Result", 1);
      return;
    }
    boolean legacyUnversioned = expectedVersion == VERSION_LEGACY;
    Map<Long, Integer> quantities = QUANTITIES.get(tradeId);
    TradeEscrowState[] beforeSnap = new TradeEscrowState[1];
    TradeEscrowState[] outcome = new TradeEscrowState[1];
    String[] expectedHash = new String[1];
    int[] resultCode = {1};
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      Integer first = FIRST_APPROVER.get(id);
      if (first == null || first == partyId || !isParticipant(existing, partyId)) {
        return existing;
      }
      if (!legacyUnversioned && TradeEscrowBook.currentVersion(id) != expectedVersion) {
        return existing;
      }
      long remainingMs = remainingCooldownMs(id, legacyUnversioned);
      if (remainingMs > 0L) {
        overrides.put("CooldownMs", remainingMs);
        return existing;
      }
      expectedHash[0] = LOCKED_SNAPSHOT_HASH.get(id);
      return evaluateTradeCommit(existing, expectedHash[0], beforeSnap, outcome, resultCode);
    });
    if (outcome[0] == null) {
      overrides.put("Result", resultCode[0]);
      return;
    }
    finalizeTradeCommit(stateDao, beforeSnap[0], outcome[0], resultCode[0], overrides,
        quantities == null ? Map.of() : Map.copyOf(quantities), expectedHash[0]);
  }

  private static TradeEscrowState evaluateTradeCommit(TradeEscrowState existing,
      String expectedHash, TradeEscrowState[] beforeSnap, TradeEscrowState[] outcome,
      int[] resultCode) {
    if (!"LOCKED".equals(existing.status())
        || TradeEscrowBook.IN_FLIGHT_COMMITS.contains(existing.tradeId())) {
      return existing;
    }
    boolean uidConserved = P12EconomyService.verifyUidConservation(
        existing.itemsA(), existing.itemsB(), existing.itemsB(), existing.itemsA());
    boolean nonNegative = existing.gold() >= 0L && existing.dia() >= 0L
        && existing.partnerGold() >= 0L && existing.partnerDia() >= 0L;
    boolean hasSnapshotHash = expectedHash != null && !expectedHash.isBlank();
    TradeEscrowBook.IN_FLIGHT_COMMITS.add(existing.tradeId());
    beforeSnap[0] = existing;
    if (!uidConserved || !nonNegative || !hasSnapshotHash) {
      outcome[0] = TradeEscrowBook.withStatus(existing, "ROLLED_BACK");
      return TradeEscrowBook.withStatus(existing, "COMMITTING");
    }
    resultCode[0] = 0;
    outcome[0] = new TradeEscrowState(existing.tradeId(), existing.initiatorId(),
        existing.partnerId(), existing.targetName(), existing.partnerGold(), existing.partnerDia(),
        existing.gold(), existing.dia(), existing.itemsB(), existing.itemsA(), "COMMITTED");
    return TradeEscrowBook.withStatus(existing, "COMMITTING");
  }

  private static void healCharacterOrphansOnCancel(P12WaveStateDao stateDao, int partyId) {
    if (stateDao == null) {
      return;
    }
    boolean recoveredNow = TradeEscrowBook.ensureRecoveredOnce(stateDao);
    if (recoveredNow || partyId <= 0) {
      return;
    }
    try {
      TradeEscrowBook.recoverOrphanedEscrowsForCharacter(stateDao, partyId);
    } catch (RuntimeException failure) {
      log.warn("[trade] cancel orphan recovery failed char={}: {}", partyId, failure.getMessage());
    }
  }

  private static void finalizeTradeCommit(P12WaveStateDao stateDao, TradeEscrowState beforeSnap,
      TradeEscrowState outcome, int resultCode, Map<String, Object> overrides,
      Map<Long, Integer> quantities, String expectedHash) {
    try {
      if (resultCode != 0 || beforeSnap == null) {
        TradeEscrowBook.persistEscrow(stateDao, outcome);
        overrides.put("Result", resultCode);
        return;
      }
      P12StockSaveBridge.Outcome stockOutcome;
      try {
        stockOutcome = commitWithSnapshotHash(
            stateDao, beforeSnap, outcome, quantities, expectedHash);
      } catch (RuntimeException | Error failure) {
        overrides.put("Result", 1);
        rollbackEscrowOnCommitFailure(stateDao, beforeSnap, failure);
        if (failure instanceof Error error) {
          throw error;
        }
        log.warn("[trade] atomic commit failed trade={}: {}",
            beforeSnap.tradeId(), failure.getMessage(), failure);
        return;
      }
      if (stockOutcome == P12StockSaveBridge.Outcome.REJECTED) {
        TradeEscrowBook.persistEscrow(stateDao, TradeEscrowBook.withStatus(beforeSnap, "ROLLED_BACK"));
        overrides.put("Result", 1);
        return;
      }
      if (stockOutcome == P12StockSaveBridge.Outcome.COMMITTED) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      } else {
        TradeEscrowBook.persistEscrow(stateDao, outcome);
      }
      applyCommitFeeOverrides(beforeSnap, overrides);
    } finally {
      TradeEscrowBook.finishInFlightCommit(beforeSnap);
    }
  }

  private static void applyCommitFeeOverrides(
      TradeEscrowState beforeSnap, Map<String, Object> overrides) {
    long diaFeeA = beforeSnap.dia() / 20L;
    long diaFeeB = beforeSnap.partnerDia() / 20L;
    long totalDiaFee = diaFeeA + diaFeeB;
    long totalGrossDia = beforeSnap.dia() + beforeSnap.partnerDia();
    overrides.put("DiaFee", (int) Math.min(Integer.MAX_VALUE, totalDiaFee));
    overrides.put("DiaToGive", (int) Math.min(Integer.MAX_VALUE, Math.max(0L, totalGrossDia - totalDiaFee)));
    overrides.put("Result", 0);
  }

  private static P12StockSaveBridge.Outcome commitWithSnapshotHash(
      P12WaveStateDao stateDao, TradeEscrowState beforeSnap, TradeEscrowState outcome,
      Map<Long, Integer> quantities, String expectedHash) {
    LOCKED_SNAPSHOT_HASH.put(beforeSnap.tradeId(), expectedHash);
    try {
      return P12StockSaveBridge.commitBilateralTradeAtomic(stateDao, beforeSnap, outcome,
          TradeEscrowBook.joinUids(outcome.itemsA()), TradeEscrowBook.joinUids(outcome.itemsB()),
          quantities);
    } finally {
      LOCKED_SNAPSHOT_HASH.remove(beforeSnap.tradeId(), expectedHash);
    }
  }

  private static void rollbackEscrowOnCommitFailure(
      P12WaveStateDao stateDao, TradeEscrowState beforeSnap, Throwable primaryFailure) {
    try {
      TradeEscrowBook.persistEscrow(stateDao, TradeEscrowBook.withStatus(beforeSnap, "ROLLED_BACK"));
    } catch (RuntimeException | Error rollbackFailure) {
      if (rollbackFailure != primaryFailure) {
        primaryFailure.addSuppressed(rollbackFailure);
      }
      log.warn("[trade] failed to persist ROLLED_BACK after commit failure trade={}: {}",
          beforeSnap.tradeId(), rollbackFailure.getMessage());
    }
  }
}
