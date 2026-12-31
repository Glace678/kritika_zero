// 【模块职责】按交易号保存普通双人交易的角色索引、锁单与落盘索引。
// 【上游入口与下游输出】P12SocialService 和交易状态转换共用原有内存记录与持久层。
// 【线程模型与不变量】保留逐交易号原子更新；首次确认、账户归属和余额规则均不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】只在独立自有角色上核对正常发起、答复、双边交换与重开库的账本。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import static org.jfzr.feature.P12SocialService.TradeEscrowState;

public final class TradeEscrowBook {
  private static final Logger log = LoggerFactory.getLogger(TradeEscrowBook.class);
  private static final String SELECT_NON_TERMINAL_SQL =
      "SELECT trade_id FROM p12_trade_escrow "
          + "WHERE state IN ('PENDING', 'OPEN', 'ESCROW', 'LOCKED')";
  private static final String SELECT_CHAR_NON_TERMINAL_SQL =
      "SELECT trade_id FROM p12_trade_escrow "
          + "WHERE state IN ('PENDING', 'OPEN', 'ESCROW', 'LOCKED') "
          + "AND (initiator_id = ? OR partner_id = ?)";
  private static final String SELECT_STALE_NON_TERMINAL_SQL =
      "SELECT trade_id FROM p12_trade_escrow "
          + "WHERE state IN ('PENDING', 'OPEN', 'ESCROW', 'LOCKED') AND updated_at <= ?";
  private static final String ROLLBACK_BY_ID_SQL =
      "UPDATE p12_trade_escrow SET state = 'ROLLED_BACK', updated_at = ? "
          + "WHERE trade_id = ? AND state IN ('PENDING', 'OPEN', 'ESCROW', 'LOCKED')";
  private static final String ROLLBACK_STALE_BY_ID_SQL =
      "UPDATE p12_trade_escrow SET state = 'ROLLED_BACK', updated_at = ? "
          + "WHERE trade_id = ? AND state IN ('PENDING', 'OPEN', 'ESCROW', 'LOCKED') "
          + "AND updated_at <= ?";

  static final ConcurrentHashMap<String, TradeEscrowState> TRADES_BY_ID =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> CHAR_TO_TRADE = new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, String> PENDING_BY_TARGET =
      new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, Integer> FIRST_APPROVER = new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, Long> OFFER_UPDATED_MS = new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, ConcurrentHashMap<Long, Integer>> QUANTITIES =
      new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, P12WaveStateDao> TRADE_DAOS = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, Long> TRADE_TOUCHED_MS = new ConcurrentHashMap<>();
  private static final WeakHashMap<P12WaveStateDao, Boolean> RECOVERED_DAOS = new WeakHashMap<>();

  private TradeEscrowBook() {}

  static TradeEscrowState currentTrade(int characterId) {
    String tradeId = CHAR_TO_TRADE.get(characterId);
    return tradeId == null ? null : TRADES_BY_ID.get(tradeId);
  }

  static boolean registerPartnerEscrow(P12WaveStateDao stateDao, int initiatorId,
      int partnerId, long partnerGold, Set<Long> partnerItems) {
    ensureRecoveredOnce(stateDao);
    String tradeId = CHAR_TO_TRADE.get(initiatorId);
    if (tradeId == null || partnerItems == null || partnerGold < 0L) {
      return false;
    }
    Set<Long> copyB = Set.copyOf(partnerItems);
    TradeEscrowState[] accepted = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      if ("LOCKED".equals(existing.status()) || "COMMITTED".equals(existing.status())) {
        return existing;
      }
      for (Long uid : copyB) {
        if (existing.itemsA().contains(uid)) {
          return existing;
        }
      }
      FIRST_APPROVER.remove(id);
      OFFER_UPDATED_MS.put(id, System.currentTimeMillis());
      TradeEscrowState updated = new TradeEscrowState(existing.tradeId(), existing.initiatorId(),
          partnerId, existing.targetName(), existing.gold(), existing.dia(), partnerGold,
          existing.partnerDia(), existing.itemsA(), copyB, "ESCROW");
      accepted[0] = updated;
      return updated;
    });
    if (accepted[0] == null) {
      return false;
    }
    if (partnerId > 0) {
      CHAR_TO_TRADE.put(partnerId, tradeId);
    }
    persistEscrow(stateDao, accepted[0]);
    return true;
  }

  static void storeTrade(TradeEscrowState escrow) {
    TRADES_BY_ID.put(escrow.tradeId(), escrow);
    TRADE_TOUCHED_MS.put(escrow.tradeId(), System.currentTimeMillis());
    if (escrow.initiatorId() > 0) {
      CHAR_TO_TRADE.put(escrow.initiatorId(), escrow.tradeId());
    }
    if (escrow.partnerId() > 0) {
      CHAR_TO_TRADE.put(escrow.partnerId(), escrow.tradeId());
    }
  }

  static void removeTradeIndex(TradeEscrowState escrow) {
    FIRST_APPROVER.remove(escrow.tradeId());
    OFFER_UPDATED_MS.remove(escrow.tradeId());
    QUANTITIES.remove(escrow.tradeId());
    TRADE_DAOS.remove(escrow.tradeId());
    TRADE_TOUCHED_MS.remove(escrow.tradeId());
    if (escrow.initiatorId() > 0) {
      CHAR_TO_TRADE.remove(escrow.initiatorId(), escrow.tradeId());
    }
    if (escrow.partnerId() > 0) {
      CHAR_TO_TRADE.remove(escrow.partnerId(), escrow.tradeId());
    }
    if (escrow.targetName() != null && !escrow.targetName().isEmpty()) {
      PENDING_BY_TARGET.remove(escrow.targetName(), escrow.tradeId());
    }
  }

  static void removeTrade(TradeEscrowState escrow) {
    TRADES_BY_ID.remove(escrow.tradeId(), escrow);
    removeTradeIndex(escrow);
  }

  /**
   * Atomically rolls back all non-terminal {@code p12_trade_escrow} rows that are absent from the
   * in-memory active trade registry {@link #TRADES_BY_ID} within a single {@code WriteTxn}.
   */
  public static int recoverOrphanedEscrows(P12WaveStateDao stateDao) {
    if (stateDao == null) {
      return 0;
    }
    int updated = recoverOrphansInternal(stateDao, SELECT_NON_TERMINAL_SQL, 0);
    markDaoRecovered(stateDao);
    return updated;
  }

  /**
   * Atomically rolls back non-terminal {@code p12_trade_escrow} rows whose {@code updated_at} has
   * exceeded {@code ttlMs} as of {@code nowMs}, and synchronously purges matching in-memory indices.
   */
  public static int expireStaleTrades(P12WaveStateDao stateDao, long nowMs, long ttlMs) {
    if (stateDao == null || ttlMs <= 0L) {
      return 0;
    }
    long cutoffMs = nowMs - ttlMs;
    List<String> expiredIds = new ArrayList<>();
    int updated = stateDao.runAtomic(true, connection -> {
      List<String> staleIds = queryStaleIds(connection, cutoffMs);
      if (staleIds.isEmpty()) {
        return 0;
      }
      int count = rollbackIdsInTx(
          connection, ROLLBACK_STALE_BY_ID_SQL, staleIds, nowMs, true, cutoffMs);
      expiredIds.addAll(staleIds);
      return count;
    });
    purgeExpiredTradesFromMemory(expiredIds, cutoffMs);
    return updated;
  }

  static int recoverOrphanedEscrowsForCharacter(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return 0;
    }
    return recoverOrphansInternal(stateDao, SELECT_CHAR_NON_TERMINAL_SQL, characterId);
  }

  private static int recoverOrphansInternal(
      P12WaveStateDao stateDao, String selectSql, int characterId) {
    long nowMs = System.currentTimeMillis();
    List<String> recoveredIds = new ArrayList<>();
    int updated = stateDao.runAtomic(true, connection -> {
      List<String> orphanIds = queryOrphanIds(connection, selectSql, characterId);
      if (orphanIds.isEmpty()) {
        return 0;
      }
      int count = rollbackIdsInTx(connection, ROLLBACK_BY_ID_SQL, orphanIds, nowMs, false, 0L);
      recoveredIds.addAll(orphanIds);
      return count;
    });
    cleanupMemoryIndices(recoveredIds);
    return updated;
  }

  static boolean ensureRecoveredOnce(P12WaveStateDao stateDao) {
    if (stateDao == null) {
      return false;
    }
    synchronized (RECOVERED_DAOS) {
      if (RECOVERED_DAOS.containsKey(stateDao)) {
        return false;
      }
      RECOVERED_DAOS.put(stateDao, Boolean.TRUE);
    }
    try {
      recoverOrphanedEscrows(stateDao);
      return true;
    } catch (RuntimeException failure) {
      synchronized (RECOVERED_DAOS) {
        RECOVERED_DAOS.remove(stateDao);
      }
      log.warn("[trade] automatic orphan escrow recovery failed: {}", failure.getMessage());
      return false;
    }
  }

  private static void markDaoRecovered(P12WaveStateDao stateDao) {
    synchronized (RECOVERED_DAOS) {
      RECOVERED_DAOS.put(stateDao, Boolean.TRUE);
    }
  }

  private static List<String> queryOrphanIds(
      Connection connection, String sql, int characterId) throws SQLException {
    List<String> orphanIds = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (characterId > 0) {
        stmt.setInt(1, characterId);
        stmt.setInt(2, characterId);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        collectIds(rows, orphanIds, true);
      }
    }
    return orphanIds;
  }

  private static List<String> queryStaleIds(Connection connection, long cutoffMs)
      throws SQLException {
    List<String> staleIds = new ArrayList<>();
    try (PreparedStatement stmt = connection.prepareStatement(SELECT_STALE_NON_TERMINAL_SQL)) {
      stmt.setLong(1, cutoffMs);
      try (ResultSet rows = stmt.executeQuery()) {
        collectIds(rows, staleIds, false);
      }
    }
    return staleIds;
  }

  private static void collectIds(ResultSet rows, List<String> ids, boolean skipActive)
      throws SQLException {
    while (rows.next()) {
      String tradeId = rows.getString(1);
      if (tradeId != null && (!skipActive || !TRADES_BY_ID.containsKey(tradeId))) {
        ids.add(tradeId);
      }
    }
  }

  private static int rollbackIdsInTx(
      Connection connection, String sql, List<String> tradeIds, long nowMs,
      boolean hasCutoff, long cutoffMs) throws SQLException {
    int updated = 0;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (String tradeId : tradeIds) {
        stmt.setLong(1, nowMs);
        stmt.setString(2, tradeId);
        if (hasCutoff) {
          stmt.setLong(3, cutoffMs);
        }
        updated += stmt.executeUpdate();
      }
    }
    return updated;
  }

  private static void purgeExpiredTradesFromMemory(List<String> expiredIds, long cutoffMs) {
    for (String tradeId : expiredIds) {
      removeTradeById(tradeId);
    }
    cleanupMemoryIndices(expiredIds);
    for (String tradeId : List.copyOf(TRADES_BY_ID.keySet())) {
      if (TRADE_DAOS.containsKey(tradeId)) {
        continue;
      }
      if (isMemoryTradeStale(tradeId, cutoffMs)) {
        removeTradeById(tradeId);
      }
    }
  }

  private static void removeTradeById(String tradeId) {
    TradeEscrowState removed = TRADES_BY_ID.remove(tradeId);
    if (removed != null) {
      removeTradeIndex(removed);
    }
  }

  private static boolean isMemoryTradeStale(String tradeId, long cutoffMs) {
    Long offerMs = OFFER_UPDATED_MS.get(tradeId);
    if (offerMs != null) {
      return offerMs <= cutoffMs;
    }
    Long touchedMs = TRADE_TOUCHED_MS.get(tradeId);
    return touchedMs != null && touchedMs <= cutoffMs;
  }

  private static void cleanupMemoryIndices(List<String> tradeIds) {
    if (tradeIds.isEmpty()) {
      return;
    }
    Set<String> idSet = new HashSet<>(tradeIds);
    for (String tradeId : idSet) {
      FIRST_APPROVER.remove(tradeId);
      OFFER_UPDATED_MS.remove(tradeId);
      QUANTITIES.remove(tradeId);
      TRADE_DAOS.remove(tradeId);
      TRADE_TOUCHED_MS.remove(tradeId);
    }
    CHAR_TO_TRADE.values().removeIf(idSet::contains);
    PENDING_BY_TARGET.values().removeIf(idSet::contains);
  }

  static boolean cancelInMemoryForCharacter(long characterId) {
    if (characterId <= 0L || characterId > Integer.MAX_VALUE) {
      return false;
    }
    int charId = (int) characterId;
    boolean[] cancelled = new boolean[1];
    String directId = CHAR_TO_TRADE.get(charId);
    if (directId != null) {
      cancelInMemoryTrade(directId, charId, cancelled);
    }
    for (String tradeId : TRADES_BY_ID.keySet()) {
      cancelInMemoryTrade(tradeId, charId, cancelled);
    }
    CHAR_TO_TRADE.remove(charId);
    return cancelled[0];
  }

  private static void cancelInMemoryTrade(String tradeId, int charId, boolean[] cancelled) {
    TradeEscrowState[] rolledBack = new TradeEscrowState[1];
    P12WaveStateDao[] daoHolder = new P12WaveStateDao[1];
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      if (existing.initiatorId() != charId && existing.partnerId() != charId) {
        return existing;
      }
      if ("COMMITTED".equals(existing.status()) || "ROLLED_BACK".equals(existing.status())) {
        return existing;
      }
      daoHolder[0] = TRADE_DAOS.get(id);
      removeTradeIndex(existing);
      rolledBack[0] = withStatus(existing, "ROLLED_BACK");
      cancelled[0] = true;
      return null;
    });
    if (rolledBack[0] != null && daoHolder[0] != null) {
      persistEscrow(daoHolder[0], rolledBack[0]);
    }
  }

  static int resolvePartyId(int characterId, String actorName) {
    if (characterId > 0) {
      return characterId;
    }
    return Math.max(1, actorName.hashCode() & 0x7FFFFFFF);
  }

  static String resolveTradeIdForSession(
      P12WaveStateDao stateDao, int partyId, String actorName) {
    ensureRecoveredOnce(stateDao);
    String directId = CHAR_TO_TRADE.get(partyId);
    if (directId != null && TRADES_BY_ID.containsKey(directId)) {
      return directId;
    }
    String matchedKey = findPendingTargetKey(stateDao, partyId, actorName);
    String pendingId = matchedKey == null ? null : PENDING_BY_TARGET.get(matchedKey);
    if (pendingId != null) {
      TradeEscrowState[] joinedHolder = new TradeEscrowState[1];
      TRADES_BY_ID.computeIfPresent(pendingId, (id, invited) -> {
        if (!"PENDING".equals(invited.status()) || invited.initiatorId() == partyId
            || invited.partnerId() != 0) {
          return invited;
        }
        TradeEscrowState joined = new TradeEscrowState(invited.tradeId(), invited.initiatorId(),
            partyId, invited.targetName(), invited.gold(), invited.dia(), invited.partnerGold(),
            invited.partnerDia(), invited.itemsA(), invited.itemsB(), "PENDING");
        joinedHolder[0] = joined;
        return joined;
      });
      if (joinedHolder[0] != null) {
        PENDING_BY_TARGET.remove(matchedKey, pendingId);
        CHAR_TO_TRADE.put(partyId, pendingId);
        return pendingId;
      }
    }
    return "";
  }

  private static String findPendingTargetKey(
      P12WaveStateDao stateDao, int partyId, String actorName) {
    if (actorName != null && !actorName.isEmpty() && PENDING_BY_TARGET.containsKey(actorName)) {
      return actorName;
    }
    String charName = P12StockSaveBridge.resolveCharacterName(stateDao, partyId);
    if (!charName.isEmpty() && PENDING_BY_TARGET.containsKey(charName)) {
      return charName;
    }
    return null;
  }

  static TradeEscrowState withStatus(TradeEscrowState source, String newStatus) {
    return new TradeEscrowState(source.tradeId(), source.initiatorId(), source.partnerId(),
        source.targetName(), source.gold(), source.dia(), source.partnerGold(), source.partnerDia(),
        source.itemsA(), source.itemsB(), newStatus);
  }

  static void persistEscrow(P12WaveStateDao stateDao, TradeEscrowState escrow) {
    if (stateDao == null) {
      return;
    }
    boolean recoveredNow = ensureRecoveredOnce(stateDao);
    if (!recoveredNow && "PENDING".equals(escrow.status()) && escrow.initiatorId() > 0) {
      try {
        recoverOrphanedEscrowsForCharacter(stateDao, escrow.initiatorId());
      } catch (RuntimeException failure) {
        log.warn("[trade] initiator orphan recovery failed char={}: {}",
            escrow.initiatorId(), failure.getMessage());
      }
    }
    if ("COMMITTED".equals(escrow.status()) || "ROLLED_BACK".equals(escrow.status())) {
      TRADE_DAOS.remove(escrow.tradeId());
      TRADE_TOUCHED_MS.remove(escrow.tradeId());
    } else {
      TRADE_DAOS.put(escrow.tradeId(), stateDao);
      TRADE_TOUCHED_MS.put(escrow.tradeId(), System.currentTimeMillis());
    }
    stateDao.upsertTradeEscrow(escrow.tradeId(), escrow.initiatorId(), escrow.partnerId(),
        escrow.gold(), escrow.partnerGold(), escrow.dia(), escrow.partnerDia(),
        joinUids(escrow.itemsA()), joinUids(escrow.itemsB()), escrow.status());
  }

  static String joinUids(Set<Long> uids) {
    if (uids == null || uids.isEmpty()) {
      return "";
    }
    return uids.stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
  }
}
