// 【模块职责】按交易号保存普通双人交易的角色索引、锁单与落盘索引。
// 【上游入口与下游输出】P12SocialService 和交易状态转换共用原有内存记录与持久层。
// 【线程模型与不变量】保留逐交易号原子更新；首次确认、账户归属和余额规则均不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】只在独立自有角色上核对正常发起、答复、双边交换与重开库的账本。

package org.jfzr.feature;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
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
  static final ConcurrentHashMap<String, Integer> OFFER_VERSION = new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, String> LOCKED_SNAPSHOT_HASH = new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, ConcurrentHashMap<Long, Integer>> QUANTITIES =
      new ConcurrentHashMap<>();
  static final ConcurrentHashMap<String, P12WaveStateDao> TRADE_DAOS = new ConcurrentHashMap<>();
  private static final ThreadLocal<ResolvedSessionActor> RESOLVED_ACTOR = new ThreadLocal<>();

  private static final String[][] EXT_META_QUERIES = {
      {"p12_item_jewel_sockets",
          "SELECT socket_count,primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id FROM p12_item_jewel_sockets WHERE item_row_id=? AND character_id=?"},
      {"p12_item_star_engrave",
          "SELECT star_level FROM p12_item_star_engrave WHERE item_row_id=? AND character_id=?"},
      {"p12_item_star_engrave_pieces",
          "SELECT piece_slot,active,attempt_count FROM p12_item_star_engrave_pieces WHERE item_row_id=? AND character_id=? ORDER BY piece_slot"},
      {"p12_base_status_state",
          "SELECT base_status_id,current_value,increase_steps,override_count,block_expiration_ms FROM p12_base_status_state WHERE instance_id=? AND character_id=? ORDER BY base_status_id"},
      {"p12_dice_reforge_state",
          "SELECT option_slot,event_option_id,reforge_count FROM p12_dice_reforge_state WHERE instance_id=? AND character_id=? ORDER BY option_slot"},
      {"solo_enhance_blessing",
          "SELECT misses FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?"},
  };

  private record ResolvedSessionActor(String tradeId, int partyId) {}

  private record ItemDigestRow(
      long rowId, long canonicalUid, String itemId, long itemRowId, String grade, int stackCount,
      int enhanceLevel, String optionChoice, String durabilityToken, int isBound,
      String expireTime, int equipped) {}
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
      bumpVersion(id);
      invalidateOfferLock(id);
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

  static int currentVersion(String tradeId) {
    return OFFER_VERSION.getOrDefault(tradeId, 0);
  }

  static int bumpVersion(String tradeId) {
    return OFFER_VERSION.merge(tradeId, 1, Integer::sum);
  }

  static void storeTrade(TradeEscrowState escrow) {
    TRADES_BY_ID.put(escrow.tradeId(), escrow);
    OFFER_VERSION.put(escrow.tradeId(), 0);
    TRADE_TOUCHED_MS.put(escrow.tradeId(), System.currentTimeMillis());
    if (escrow.initiatorId() > 0) {
      CHAR_TO_TRADE.put(escrow.initiatorId(), escrow.tradeId());
    }
    if (escrow.partnerId() > 0) {
      CHAR_TO_TRADE.put(escrow.partnerId(), escrow.tradeId());
    }
  }

  static void invalidateOfferLock(String tradeId) {
    if (tradeId == null || tradeId.isEmpty()) {
      return;
    }
    FIRST_APPROVER.remove(tradeId);
    LOCKED_SNAPSHOT_HASH.remove(tradeId);
    OFFER_UPDATED_MS.put(tradeId, System.currentTimeMillis());
  }

  static void removeTradeIndex(TradeEscrowState escrow) {
    FIRST_APPROVER.remove(escrow.tradeId());
    OFFER_UPDATED_MS.remove(escrow.tradeId());
    OFFER_VERSION.remove(escrow.tradeId());
    LOCKED_SNAPSHOT_HASH.remove(escrow.tradeId());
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
      RESOLVED_ACTOR.set(new ResolvedSessionActor(directId, partyId));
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
        RESOLVED_ACTOR.set(new ResolvedSessionActor(pendingId, partyId));
        return pendingId;
      }
    }
    RESOLVED_ACTOR.remove();
    return "";
  }

  static int consumeResolvedPartyId(String tradeId) {
    ResolvedSessionActor actor = RESOLVED_ACTOR.get();
    RESOLVED_ACTOR.remove();
    if (actor == null || tradeId == null || !tradeId.equals(actor.tradeId())) {
      return 0;
    }
    return actor.partyId();
  }

  static void clearResolvedActor() {
    RESOLVED_ACTOR.remove();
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

  static boolean constantTimeEquals(String expectedHex, String actualHex) {
    if (expectedHex == null || actualHex == null) {
      return false;
    }
    return MessageDigest.isEqual(
        expectedHex.getBytes(StandardCharsets.UTF_8),
        actualHex.getBytes(StandardCharsets.UTF_8));
  }

  static String computeSnapshotHash(
      Connection connection, TradeEscrowState state, Map<Long, Integer> quantities)
      throws SQLException {
    MessageDigest md = sha256();
    updateString(md, "JFZR-TRADE-SNAPSHOT-V1");
    updateString(md, state.tradeId());
    updateInt(md, state.initiatorId());
    updateInt(md, state.partnerId());
    updateLong(md, state.gold());
    updateLong(md, state.dia());
    updateLong(md, state.partnerGold());
    updateLong(md, state.partnerDia());
    boolean stockBacked = isStockBacked(connection, state.initiatorId(), state.partnerId());
    updateInt(md, stockBacked ? 1 : 0);
    hashSideItems(md, connection, "A", state.initiatorId(), state.itemsA(), quantities, stockBacked);
    hashSideItems(md, connection, "B", state.partnerId(), state.itemsB(), quantities, stockBacked);
    return HexFormat.of().formatHex(md.digest());
  }

  private static boolean isStockBacked(Connection connection, int partyA, int partyB)
      throws SQLException {
    if (connection == null || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "character_inventory")) {
      return false;
    }
    return StockLedgerRows.hasStockCharacter(connection, partyA)
        && StockLedgerRows.hasStockCharacter(connection, partyB);
  }

  private static void hashSideItems(
      MessageDigest md, Connection conn, String sideTag, int ownerId, Set<Long> uids,
      Map<Long, Integer> quantities, boolean stockBacked) throws SQLException {
    updateString(md, sideTag);
    List<Long> sorted = new ArrayList<>(uids == null ? Set.of() : uids);
    Collections.sort(sorted);
    updateInt(md, sorted.size());
    if (sorted.isEmpty()) {
      return;
    }
    Map<Long, ItemDigestRow> rows = stockBacked ? loadOwnerItemRows(conn, ownerId) : Map.of();
    for (long uid : sorted) {
      int quotedQty = quantities == null ? -1 : quantities.getOrDefault(uid, -1);
      updateLong(md, uid);
      updateInt(md, quotedQty);
      if (!stockBacked) {
        continue;
      }
      ItemDigestRow row = rows.get(uid);
      if (row == null) {
        throw new BusinessRejectionException("Escrowed item UID missing in snapshot: " + uid);
      }
      hashItemRow(md, conn, ownerId, row);
    }
  }

  private static Map<Long, ItemDigestRow> loadOwnerItemRows(Connection conn, int ownerId)
      throws SQLException {
    String sql = buildInventorySnapshotQuery(conn);
    Map<Long, ItemDigestRow> result = new HashMap<>();
    Set<Long> seen = new HashSet<>();
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, ownerId);
      try (ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          ItemDigestRow row = readItemDigestRow(rs, seen);
          if (row.equipped() == 0) {
            result.put(row.canonicalUid(), row);
          }
        }
      }
    }
    return result;
  }

  private static String buildInventorySnapshotQuery(Connection conn) throws SQLException {
    String hiCol = colOr(conn, "item_serial_hi", "COALESCE(item_serial_hi, 0)", "0");
    String itemIdCol = colOr(conn, "item_id", "COALESCE(item_id, '')", "''");
    String itemRowCol = colOr(conn, "item_row_id", "COALESCE(item_row_id, 0)", "0");
    String gradeCol = colOr(conn, "grade", "COALESCE(grade, '')", "''");
    String stackCol = colOr(conn, "stack_count", "COALESCE(stack_count, 1)", "1");
    String enhanceCol = colOr(conn, "enhance_level", "COALESCE(enhance_level, 0)", "0");
    String optCol = colOr(conn, "option_choice", "COALESCE(option_choice, '')", "''");
    String durCol = colOr(conn, "durability", "durability", "NULL");
    String boundCol = colOr(conn, "is_bound", "COALESCE(is_bound, 0)", "0");
    String expireCol = colOr(conn, "expire_time", "COALESCE(expire_time, '')", "''");
    String eqCol = colOr(conn, "equipped", "COALESCE(equipped, 0)", "0");
    return "SELECT id, item_serial, " + hiCol + ", " + itemIdCol + ", " + itemRowCol + ", "
        + gradeCol + ", " + stackCol + ", " + enhanceCol + ", " + optCol + ", " + durCol + ", "
        + boundCol + ", " + expireCol + ", " + eqCol
        + " FROM character_inventory WHERE character_id = ?";
  }

  private static String colOr(Connection conn, String col, String expr, String fallback)
      throws SQLException {
    return colOr(conn, "character_inventory", col, expr, fallback);
  }

  private static String colOr(
      Connection conn, String table, String col, String expr, String fallback)
      throws SQLException {
    return TradeModels.columnExists(conn, table, col) ? expr : fallback;
  }

  private static ItemDigestRow readItemDigestRow(ResultSet rs, Set<Long> seen) throws SQLException {
    long rowId = rs.getLong(1);
    long serial = (rs.getLong(3) << 32) | (rs.getLong(2) & 0xffffffffL);
    long uid = serial == 0L ? rowId : serial;
    if (!seen.add(uid)) {
      throw new BusinessRejectionException("Duplicate stock item identity");
    }
    return new ItemDigestRow(rowId, uid, rs.getString(4), rs.getLong(5), rs.getString(6),
        rs.getInt(7), rs.getInt(8), rs.getString(9),
        rs.getObject(10) == null ? null : canonicalValue(rs.getDouble(10)),
        rs.getInt(11), rs.getString(12), rs.getInt(13));
  }

  private static void hashItemRow(
      MessageDigest md, Connection conn, int ownerId, ItemDigestRow row) throws SQLException {
    updateLong(md, row.rowId());
    updateString(md, row.itemId());
    updateLong(md, row.itemRowId());
    updateString(md, row.grade());
    updateInt(md, row.stackCount());
    updateInt(md, row.enhanceLevel());
    updateString(md, row.optionChoice());
    updateString(md, row.durabilityToken());
    updateInt(md, row.isBound());
    updateString(md, row.expireTime());
    updateInt(md, row.equipped());
    hashExtensionMetadata(md, conn, ownerId, row.rowId(), row.canonicalUid());
  }

  private static void hashExtensionMetadata(
      MessageDigest md, Connection conn, int ownerId, long rowId, long canonicalUid)
      throws SQLException {
    hashEnchantMetadata(md, conn, ownerId, rowId);
    for (String[] entry : EXT_META_QUERIES) {
      updateString(md, entry[0]);
      if (!TradeModels.tableExists(conn, entry[0])) {
        continue;
      }
      try (PreparedStatement stmt = conn.prepareStatement(entry[1])) {
        stmt.setLong(1, rowId);
        stmt.setInt(2, ownerId);
        hashResultRows(md, stmt);
      }
    }
    hashInstanceStatusMetadata(md, conn, rowId);
    hashDyeMetadata(md, conn, rowId);
    hashGivenNameMetadata(md, conn, ownerId, canonicalUid);
    hashEnhancePityMetadata(md, conn, rowId, canonicalUid);
  }

  private static void hashEnchantMetadata(
      MessageDigest md, Connection conn, int ownerId, long rowId) throws SQLException {
    updateString(md, "character_item_enchants");
    if (!TradeModels.tableExists(conn, "character_item_enchants")) {
      return;
    }
    String gradeCol = colOr(conn, "character_item_enchants", "grade", "COALESCE(grade, '')", "''");
    String statKeyCol =
        colOr(conn, "character_item_enchants", "stat_key", "COALESCE(stat_key, '')", "''");
    String incTypeCol = colOr(
        conn, "character_item_enchants", "increase_type", "COALESCE(increase_type, '')", "''");
    String statValCol =
        colOr(conn, "character_item_enchants", "stat_value", "COALESCE(stat_value, 0.0)", "0.0");
    String relRateCol = colOr(
        conn, "character_item_enchants", "relative_rate", "COALESCE(relative_rate, 0.0)", "0.0");
    String mktProdCol = colOr(
        conn, "character_item_enchants", "market_product_id", "COALESCE(market_product_id, 0)", "0");
    String sql = "SELECT slot_index,enchant_id,scroll_item_id," + gradeCol + "," + statKeyCol + ","
        + incTypeCol + "," + statValCol + "," + relRateCol + "," + mktProdCol
        + " FROM character_item_enchants WHERE inventory_id=? AND character_id=?"
        + " ORDER BY 1,2,3,4,5,6,7,8,9";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      stmt.setInt(2, ownerId);
      hashResultRows(md, stmt);
    }
  }

  private static void hashInstanceStatusMetadata(
      MessageDigest md, Connection conn, long rowId) throws SQLException {
    updateString(md, "equipment_instance_status");
    if (!TradeModels.tableExists(conn, "equipment_instance_status")) {
      return;
    }
    String sourceCol =
        colOr(conn, "equipment_instance_status", "source", "COALESCE(source, '')", "''");
    String sql = "SELECT kind,status_key,value," + sourceCol
        + " FROM equipment_instance_status WHERE instance_id=? ORDER BY kind,status_key";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      hashResultRows(md, stmt);
    }
  }

  private static void hashDyeMetadata(
      MessageDigest md, Connection conn, long rowId) throws SQLException {
    updateString(md, "p3_dye");
    if (!TradeModels.tableExists(conn, "p3_dye")) {
      return;
    }
    String sql = "SELECT channel,color FROM p3_dye WHERE instance=? ORDER BY channel,color";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      hashResultRows(md, stmt);
    }
  }

  private static void hashGivenNameMetadata(
      MessageDigest md, Connection conn, int ownerId, long canonicalUid) throws SQLException {
    updateString(md, "p12_equipment_given_name");
    if (!TradeModels.tableExists(conn, "p12_equipment_given_name")) {
      return;
    }
    String sql = "SELECT given_name FROM p12_equipment_given_name "
        + "WHERE character_id=? AND item_serial=? ORDER BY given_name";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, ownerId);
      stmt.setLong(2, canonicalUid);
      hashResultRows(md, stmt);
    }
  }

  private static void hashEnhancePityMetadata(
      MessageDigest md, Connection conn, long rowId, long canonicalUid) throws SQLException {
    updateString(md, "economy_enhance_pity");
    if (!TradeModels.tableExists(conn, "economy_enhance_pity")) {
      return;
    }
    if (TradeModels.columnExists(conn, "economy_enhance_pity", "item_uid")) {
      String sql = "SELECT instance_id,item_uid,level,misses FROM economy_enhance_pity "
          + "WHERE instance_id=? OR item_uid=? ORDER BY instance_id,item_uid,level,misses";
      try (PreparedStatement stmt = conn.prepareStatement(sql)) {
        stmt.setLong(1, rowId);
        stmt.setLong(2, canonicalUid);
        hashResultRows(md, stmt);
      }
      return;
    }
    String sql = "SELECT instance_id,0,level,misses FROM economy_enhance_pity "
        + "WHERE instance_id=? ORDER BY instance_id,level,misses";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      hashResultRows(md, stmt);
    }
  }

  private static void hashResultRows(MessageDigest md, PreparedStatement stmt) throws SQLException {
    try (ResultSet rs = stmt.executeQuery()) {
      int cols = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        updateInt(md, cols);
        for (int i = 1; i <= cols; i++) {
          updateString(md, canonicalValue(rs.getObject(i)));
        }
      }
    }
  }

  private static String canonicalValue(Object val) {
    if (val == null) {
      return null;
    }
    if (val instanceof Number num && (val instanceof Double || val instanceof Float)) {
      double d = num.doubleValue();
      return Long.toHexString(Double.doubleToLongBits(d == 0.0d ? 0.0d : d));
    }
    return String.valueOf(val);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static void updateInt(MessageDigest md, int value) {
    md.update(ByteBuffer.allocate(4).putInt(value).array());
  }

  private static void updateLong(MessageDigest md, long value) {
    md.update(ByteBuffer.allocate(8).putLong(value).array());
  }

  private static void updateString(MessageDigest md, String value) {
    if (value == null) {
      updateInt(md, -1);
      return;
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    updateInt(md, bytes.length);
    md.update(bytes);
  }
}
