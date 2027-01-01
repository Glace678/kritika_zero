// 【模块职责】提供删角前托管硬门禁、交易双方活跃态复核及孤儿托管单自愈恢复胶囊。
// 【上游入口与下游输出】供 CharacterDao、TradeTransactionService 与 TradeSettlement 接线调用；操作交易托管表、角色库存/钱包与审计隔离表。
// 【线程模型与不变量】无内部共享状态；recoverOrphanedSession 在 BEGIN IMMEDIATE 事务内原子提交或回滚，严格资产守恒、不增发物品与货币。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改门禁或自愈逻辑后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L067_OrphanTradeRecoveryResilienceTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItem;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.TradeModels.TradeCurrency;
import org.jfzr.economy.TradeModels.TradeSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Self-contained L067 escrow delete gate, participant liveness check, and orphan recovery guard. */
public final class L067_EscrowDeleteAndRecoveryGuard {
  private static final Logger log = LoggerFactory.getLogger(L067_EscrowDeleteAndRecoveryGuard.class);
  private static final String SYSTEM_SENDER = "冒险者协会";
  private static final String MISSING_CHARACTER_REASON = "MISSING_CHARACTER";

  public record OrphanRecoveryResult(
      String tradeId, String sessionStatus, boolean recovered,
      int returnedItems, int quarantinedItems, long returnedGold, long returnedDia,
      long quarantinedGold, long quarantinedDia, List<Long> missingCharacterIds) {}

  public record BatchOrphanRecoveryReport(
      int recoveredSessions, int skippedNormalSessions, int failedSessions,
      int returnedItems, int quarantinedItems, long returnedGold, long returnedDia,
      long quarantinedGold, long quarantinedDia, List<String> failedTradeIds) {}

  private L067_EscrowDeleteAndRecoveryGuard() {}

  /** Rejects soft-delete or physical purge if the character still holds any active escrow. */
  public static void assertCanDeleteOrPurge(Connection conn, long characterId) throws SQLException {
    Objects.requireNonNull(conn, "connection");
    List<String> activeSources = EscrowGuard.listActiveEscrowSources(conn, characterId);
    if (!activeSources.isEmpty()) {
      throw new IllegalStateException(
          "Cannot delete or purge character " + characterId
              + " while active escrow exists: " + String.join(", ", activeSources));
    }
  }

  /** Verifies both trade participants exist and are not soft-deleted (delete_at IS NULL). */
  public static void assertBothParticipantsActive(
      Connection conn, long initiatorId, long partnerId) throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (initiatorId <= 0L || partnerId <= 0L || initiatorId == partnerId) {
      throw new IllegalArgumentException(
          "Invalid trade participants: initiator=" + initiatorId + ", partner=" + partnerId);
    }
    requireActiveCharacter(conn, initiatorId);
    requireActiveCharacter(conn, partnerId);
  }

  /** Returns true if any session participant or HELD escrow owner is absent from game_character. */
  public static boolean hasMissingParticipant(Connection conn, TradeSession session)
      throws SQLException {
    Objects.requireNonNull(conn, "connection");
    Objects.requireNonNull(session, "session");
    if (!characterExists(conn, session.initiatorId())) {
      return true;
    }
    if (session.partnerId() > 0L && !characterExists(conn, session.partnerId())) {
      return true;
    }
    return hasOrphanHeldOwner(conn, "trade_escrow_items", session.tradeId())
        || hasOrphanHeldOwner(conn, "trade_escrow_currency", session.tradeId());
  }

  /** Self-heals an orphaned trade session with SQLite BUSY retries and BEGIN IMMEDIATE atomicity. */
  public static OrphanRecoveryResult recoverOrphanedSession(Database db, String tradeId)
      throws Exception {
    Objects.requireNonNull(db, "database");
    requireTradeId(tradeId);
    return TradeModels.runImmediate(db, conn -> recoverOrphanedSessionInTx(conn, tradeId));
  }

  /**
   * Scans pending/open trade sessions and recovers only orphaned sessions, isolating per-session
   * failures so one corrupted session never blocks the rest of the batch.
   */
  public static BatchOrphanRecoveryReport recoverPendingOrphanedSessions(Database db)
      throws Exception {
    Objects.requireNonNull(db, "database");
    int[] counts = new int[4]; // [recovered, skipped, returnedItems, quarantinedItems]
    long[] sums = new long[4]; // [returnedGold, returnedDia, quarantinedGold, quarantinedDia]
    var failedIds = new ArrayList<String>();
    for (String tradeId : listPendingTradeIds(db)) {
      try {
        accumulateBatchResult(recoverIfOrphaned(db, tradeId), counts, sums);
      } catch (Exception ex) {
        failedIds.add(tradeId);
        log.warn("Isolated orphan recovery failure for trade {}: {}", tradeId, ex.getMessage(), ex);
      }
    }
    return new BatchOrphanRecoveryReport(
        counts[0], counts[1], failedIds.size(), counts[2], counts[3],
        sums[0], sums[1], sums[2], sums[3], List.copyOf(failedIds));
  }

  private static void accumulateBatchResult(
      OrphanRecoveryResult r, int[] counts, long[] sums) {
    if (r == null) {
      counts[1]++;
      return;
    }
    if (!r.recovered()) {
      return;
    }
    counts[0]++;
    counts[2] = Math.addExact(counts[2], r.returnedItems());
    counts[3] = Math.addExact(counts[3], r.quarantinedItems());
    sums[0] = Math.addExact(sums[0], r.returnedGold());
    sums[1] = Math.addExact(sums[1], r.returnedDia());
    sums[2] = Math.addExact(sums[2], r.quarantinedGold());
    sums[3] = Math.addExact(sums[3], r.quarantinedDia());
  }

  /**
   * Self-heals an orphaned trade session inside a BEGIN IMMEDIATE transaction.
   * Surviving counterparties receive 100% of their HELD items and currency; missing characters'
   * HELD assets are recorded in l067_orphan_escrow_audit and cleared so no HELD deadlock remains.
   */
  public static OrphanRecoveryResult recoverOrphanedSession(Connection conn, String tradeId)
      throws Exception {
    Objects.requireNonNull(conn, "connection");
    requireTradeId(tradeId);
    try (Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        OrphanRecoveryResult result = recoverOrphanedSessionInTx(conn, tradeId);
        tx.execute("COMMIT");
        return result;
      } catch (Exception | Error failure) {
        rollbackQuietly(tx, failure);
        throw failure;
      }
    }
  }

  /** Executes orphan recovery using the caller's already-active BEGIN IMMEDIATE transaction. */
  public static OrphanRecoveryResult recoverOrphanedSessionInTx(Connection conn, String tradeId)
      throws Exception {
    Objects.requireNonNull(conn, "connection");
    requireTradeId(tradeId);
    TradeSession session = loadSession(conn, tradeId);
    if ("COMMITTED".equals(session.status()) || "ROLLED_BACK".equals(session.status())) {
      return noOpResult(tradeId, session.status());
    }
    ensureAuditSchema(conn);
    long nowSec = Instant.now().getEpochSecond();
    var missingIds = new LinkedHashSet<Long>();
    if (!characterExists(conn, session.initiatorId())) {
      missingIds.add(session.initiatorId());
    }
    if (session.partnerId() > 0L && !characterExists(conn, session.partnerId())) {
      missingIds.add(session.partnerId());
    }
    int[] itemCounts = recoverHeldItems(conn, tradeId, nowSec, missingIds);
    long[] currencyCounts = recoverHeldCurrencies(conn, tradeId, nowSec, missingIds);
    markSessionRolledBack(conn, tradeId, nowSec);
    verifyZeroHeldRemaining(conn, tradeId);
    return new OrphanRecoveryResult(
        tradeId, "ROLLED_BACK", true, itemCounts[0], itemCounts[1],
        currencyCounts[0], currencyCounts[1], currencyCounts[2], currencyCounts[3],
        List.copyOf(missingIds));
  }

  private static int[] recoverHeldItems(
      Connection conn, String tradeId, long nowSec, LinkedHashSet<Long> missingIds)
      throws Exception {
    int returned = 0;
    int quarantined = 0;
    for (EscrowedItem item : loadHeldItems(conn, tradeId)) {
      if (item.itemUid() <= 0L || item.stackCount() <= 0) {
        throw new IllegalArgumentException("Invalid escrowed item payload: " + item.escrowId());
      }
      if (characterExists(conn, item.ownerId())) {
        restoreEscrowedItem(conn, tradeId, item);
        returned++;
      } else {
        missingIds.add(item.ownerId());
        recordQuarantine(
            conn, tradeId, item.ownerId(), "ITEM", item.escrowId(), item.itemUid(),
            item.itemId(), item.stackCount(), nowSec);
        TradeModels.discardEscrowMetadata(conn, item.itemUid());
        quarantined++;
      }
      markEscrowItemReturned(conn, item.escrowId());
    }
    return new int[] {returned, quarantined};
  }

  private static long[] recoverHeldCurrencies(
      Connection conn, String tradeId, long nowSec, LinkedHashSet<Long> missingIds)
      throws SQLException {
    long[] totals = new long[4];
    for (TradeCurrency row : loadHeldCurrencies(conn, tradeId)) {
      boolean isGold = validateCurrencyRow(row);
      if (characterExists(conn, row.ownerId())) {
        refundCurrencyOrMail(conn, tradeId, row.ownerId(), row.asset(), row.amount());
        int idx = isGold ? 0 : 1;
        totals[idx] = Math.addExact(totals[idx], row.amount());
      } else {
        missingIds.add(row.ownerId());
        if (row.amount() > 0L) {
          recordQuarantine(
              conn, tradeId, row.ownerId(), row.asset(), 0L, 0L, "", row.amount(), nowSec);
        }
        int idx = isGold ? 2 : 3;
        totals[idx] = Math.addExact(totals[idx], row.amount());
      }
      markEscrowCurrencyReturned(conn, tradeId, row.ownerId(), row.asset());
    }
    return totals;
  }

  private static OrphanRecoveryResult noOpResult(String tradeId, String status) {
    return new OrphanRecoveryResult(tradeId, status, false, 0, 0, 0L, 0L, 0L, 0L, List.of());
  }

  private static boolean validateCurrencyRow(TradeCurrency row) {
    if (row.amount() < 0L) {
      throw new IllegalArgumentException("Negative escrowed currency amount: " + row.amount());
    }
    if ("GOLD".equals(row.asset())) {
      return true;
    }
    if ("DIA".equals(row.asset())) {
      return false;
    }
    throw new IllegalArgumentException("Unsupported escrowed currency asset: " + row.asset());
  }

  private static OrphanRecoveryResult recoverIfOrphaned(Database db, String tradeId)
      throws Exception {
    return TradeModels.runImmediate(db, conn -> {
      TradeSession session = loadSession(conn, tradeId);
      if ("COMMITTED".equals(session.status()) || "ROLLED_BACK".equals(session.status())) {
        return noOpResult(tradeId, session.status());
      }
      return hasMissingParticipant(conn, session) ? recoverOrphanedSessionInTx(conn, tradeId) : null;
    });
  }

  private static List<String> listPendingTradeIds(Database db) throws Exception {
    return TradeModels.runImmediate(db, conn -> {
      if (!TradeModels.tableExists(conn, "trade_sessions")) {
        return List.of();
      }
      var ids = new ArrayList<String>();
      String sql = "SELECT trade_id FROM trade_sessions "
          + "WHERE status IN ('PENDING','OPEN','FIRST_CONFIRMED') ORDER BY created_at ASC";
      try (PreparedStatement stmt = conn.prepareStatement(sql);
          ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          ids.add(rows.getString(1));
        }
      }
      return List.copyOf(ids);
    });
  }

  private static boolean hasOrphanHeldOwner(Connection conn, String table, String tradeId)
      throws SQLException {
    String sql =
        "SELECT 1 FROM " + table + " e WHERE e.trade_id=? AND e.state='HELD' "
            + "AND NOT EXISTS (SELECT 1 FROM game_character c WHERE c.id=e.owner_id) LIMIT 1";
    return existsRow(conn, sql, tradeId);
  }

  private static void verifyZeroHeldRemaining(Connection conn, String tradeId) throws SQLException {
    String itemsSql = "SELECT 1 FROM trade_escrow_items WHERE trade_id=? AND state='HELD' LIMIT 1";
    String currencySql =
        "SELECT 1 FROM trade_escrow_currency WHERE trade_id=? AND state='HELD' LIMIT 1";
    if (existsRow(conn, itemsSql, tradeId) || existsRow(conn, currencySql, tradeId)) {
      throw new IllegalStateException("Residual HELD escrow rows remained after recovery: " + tradeId);
    }
  }

  private static void restoreEscrowedItem(Connection conn, String tradeId, EscrowedItem item)
      throws Exception {
    EscrowedItemSpec spec = toSpec(item, item.stackCount());
    int remaining = TradeModels.tryMergeRestoredStack(conn, item.ownerId(), spec);
    if (remaining <= 0) {
      return;
    }
    EscrowedItemSpec leftover = remaining == spec.stackCount() ? spec : toSpec(item, remaining);
    EscrowedItemSpec resolved = TradeModels.resolveNonCollidingUid(conn, item.escrowId(), leftover);
    try {
      TradeModels.insertRestoredItem(conn, item.ownerId(), resolved);
    } catch (RewardInventory.Full bagFull) {
      EscrowedItemSpec mailSafe =
          TradeModels.resolveNonCollidingUidForMail(conn, item.escrowId(), resolved);
      String sourceKey = "trade-refund:" + tradeId + ":" + item.escrowId();
      MailService.deliverEscrowedItem(
          conn, item.ownerId(), sourceKey, "交易取消退回",
          "背包已满，已将交易托管物品退回至系统邮件。", 0, 0L, 0L,
          SYSTEM_SENDER, "SYSTEM", mailSafe);
    }
  }

  private static void refundCurrencyOrMail(
      Connection conn, String tradeId, long ownerId, String asset, long amount) throws SQLException {
    if (amount <= 0L) {
      return;
    }
    boolean isGold = "GOLD".equals(asset);
    String column = isGold ? "gold" : "dia";
    long current = TradeModels.readCharacterCurrency(conn, ownerId, column);
    if (amount <= (long) Integer.MAX_VALUE - current) {
      TradeModels.adjustCharacterCurrency(conn, ownerId, column, amount);
      return;
    }
    if (amount > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Refund currency exceeds wallet limit: " + amount);
    }
    String sourceKey = "trade-refund-currency:" + tradeId + ":" + ownerId + ":" + asset;
    int goldMail = isGold ? Math.toIntExact(amount) : 0;
    long diaMail = isGold ? 0L : amount;
    MailService.deliverCurrencyMail(
        conn, ownerId, sourceKey, "交易取消退回",
        "钱包已达上限，已将交易托管货币退回至系统邮件。",
        goldMail, diaMail, 0L, SYSTEM_SENDER, "SYSTEM");
  }

  private static void ensureAuditSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS l067_orphan_escrow_audit ("
              + "audit_id INTEGER PRIMARY KEY AUTOINCREMENT, trade_id TEXT NOT NULL, owner_id INTEGER NOT NULL,"
              + "asset_kind TEXT NOT NULL CHECK(asset_kind IN ('ITEM','GOLD','DIA')),"
              + "escrow_id INTEGER NOT NULL DEFAULT 0, item_uid INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL DEFAULT '', amount INTEGER NOT NULL CHECK(amount > 0),"
              + "reason TEXT NOT NULL, recorded_at INTEGER NOT NULL,"
              + "UNIQUE(trade_id, owner_id, asset_kind, escrow_id))");
    }
  }

  private static void recordQuarantine(
      Connection conn, String tradeId, long ownerId, String assetKind, long escrowId,
      long itemUid, String itemId, long amount, long nowSec) throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO l067_orphan_escrow_audit("
            + "trade_id,owner_id,asset_kind,escrow_id,item_uid,item_id,amount,reason,recorded_at) "
            + "VALUES(?,?,?,?,?,?,?,?,?)";
    updateRows(
        conn, sql, tradeId, ownerId, assetKind, escrowId, itemUid, itemId,
        amount, MISSING_CHARACTER_REASON, nowSec);
  }

  private static void markEscrowItemReturned(Connection conn, long escrowId) throws SQLException {
    String sql = "UPDATE trade_escrow_items SET state='RETURNED' WHERE escrow_id=? AND state='HELD'";
    requireSingleUpdate(conn, sql, "Escrow item state changed concurrently: " + escrowId, escrowId);
  }

  private static void markEscrowCurrencyReturned(
      Connection conn, String tradeId, long ownerId, String asset) throws SQLException {
    String sql =
        "UPDATE trade_escrow_currency SET state='RETURNED' "
            + "WHERE trade_id=? AND owner_id=? AND asset=? AND state='HELD'";
    String err = "Escrow currency state changed concurrently: " + tradeId + "/" + ownerId + "/" + asset;
    requireSingleUpdate(conn, sql, err, tradeId, ownerId, asset);
  }

  private static void markSessionRolledBack(Connection conn, String tradeId, long nowSec)
      throws SQLException {
    String sql =
        "UPDATE trade_sessions SET status='ROLLED_BACK',version=version+1,updated_at=? "
            + "WHERE trade_id=? AND status IN ('PENDING','OPEN','FIRST_CONFIRMED')";
    requireSingleUpdate(conn, sql, "Trade session changed concurrently: " + tradeId, nowSec, tradeId);
  }

  private static void requireSingleUpdate(
      Connection conn, String sql, String message, Object... args) throws SQLException {
    if (updateRows(conn, sql, args) != 1) {
      throw new IllegalStateException(message);
    }
  }

  private static TradeSession loadSession(Connection conn, String tradeId) throws SQLException {
    String sql =
        "SELECT trade_id,initiator_id,partner_id,target_name,status,"
            + "first_confirmer_id,version,created_at,updated_at,offer_updated_ms "
            + "FROM trade_sessions WHERE trade_id=?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Trade session not found: " + tradeId);
        }
        return new TradeSession(
            rows.getString(1), rows.getLong(2), rows.getLong(3), rows.getString(4),
            rows.getString(5), rows.getLong(6), rows.getInt(7), rows.getLong(8),
            rows.getLong(9), rows.getLong(10));
      }
    }
  }

  private static List<EscrowedItem> loadHeldItems(Connection conn, String tradeId)
      throws SQLException {
    var out = new ArrayList<EscrowedItem>();
    String sql =
        "SELECT escrow_id,trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,"
            + "grade,durability,stack_count,enhance_level,option_choice,tab,origin_slot,state "
            + "FROM trade_escrow_items WHERE trade_id=? AND state='HELD' ORDER BY escrow_id";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(new EscrowedItem(
              rows.getLong(1), rows.getString(2), rows.getLong(3), rows.getLong(4),
              rows.getLong(5), rows.getString(6), rows.getLong(7), rows.getString(8),
              rows.getDouble(9), rows.getInt(10), rows.getInt(11), rows.getString(12),
              rows.getInt(13), rows.getInt(14), rows.getString(15)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static List<TradeCurrency> loadHeldCurrencies(Connection conn, String tradeId)
      throws SQLException {
    var out = new ArrayList<TradeCurrency>();
    String sql = "SELECT trade_id,owner_id,asset,amount,state FROM trade_escrow_currency "
        + "WHERE trade_id=? AND state='HELD' ORDER BY owner_id,asset";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(new TradeCurrency(
              rows.getString(1), rows.getLong(2), rows.getString(3),
              rows.getLong(4), rows.getString(5)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static void requireActiveCharacter(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1";
    if (!existsRow(conn, sql, characterId)) {
      throw new IllegalArgumentException("Inactive or deleted trade participant: " + characterId);
    }
  }

  private static boolean characterExists(Connection conn, long characterId) throws SQLException {
    return existsRow(conn, "SELECT 1 FROM game_character WHERE id=? LIMIT 1", characterId);
  }

  private static boolean existsRow(Connection conn, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      bindArgs(stmt, args);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int updateRows(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      bindArgs(stmt, args);
      return stmt.executeUpdate();
    }
  }

  private static void bindArgs(PreparedStatement stmt, Object... args) throws SQLException {
    for (int i = 0; i < args.length; i++) {
      stmt.setObject(i + 1, args[i]);
    }
  }

  private static void requireTradeId(String tradeId) {
    if (tradeId == null || tradeId.isBlank()) {
      throw new IllegalArgumentException("Invalid trade id");
    }
  }

  private static void rollbackQuietly(Statement tx, Throwable primary) {
    try {
      tx.execute("ROLLBACK");
    } catch (SQLException suppressed) {
      primary.addSuppressed(suppressed);
    }
  }

  private static EscrowedItemSpec toSpec(EscrowedItem item, int stackCount) {
    return new EscrowedItemSpec(
        item.itemUid(), item.originUid(), item.itemId(), item.itemRowId(), item.grade(),
        item.durability(), stackCount, item.enhanceLevel(), item.optionChoice(),
        item.tab(), item.originSlot());
  }
}
