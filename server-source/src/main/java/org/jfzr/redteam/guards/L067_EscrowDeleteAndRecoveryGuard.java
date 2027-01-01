// 【模块职责】提供删角前托管硬门禁、交易双方活跃态复核及孤儿托管单自愈恢复胶囊。
// 【上游入口与下游输出】供 CharacterDao、TradeTransactionService 与 TradeSettlement 接线调用；操作交易托管表、角色库存/钱包与审计隔离表。
// 【线程模型与不变量】无内部共享状态；recoverOrphanedSession 在 BEGIN IMMEDIATE 事务内原子提交或回滚，严格资产守恒、不增发物品与货币。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改门禁或自愈逻辑后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.TradeEscrowTamperFuzzTest。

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
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItem;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.TradeModels.TradeCurrency;
import org.jfzr.economy.TradeModels.TradeSession;

/** Self-contained L067 escrow delete gate, participant liveness check, and orphan recovery guard. */
public final class L067_EscrowDeleteAndRecoveryGuard {
  private static final String SYSTEM_SENDER = "冒险者协会";
  private static final String MISSING_CHARACTER_REASON = "MISSING_CHARACTER";

  public record OrphanRecoveryResult(
      String tradeId,
      String sessionStatus,
      boolean recovered,
      int returnedItems,
      int quarantinedItems,
      long returnedGold,
      long returnedDia,
      long quarantinedGold,
      long quarantinedDia,
      List<Long> missingCharacterIds) {}

  private L067_EscrowDeleteAndRecoveryGuard() {}

  /** Rejects soft-delete or physical purge if the character still holds any active escrow. */
  public static void assertCanDeleteOrPurge(Connection conn, long characterId) throws SQLException {
    Objects.requireNonNull(conn, "connection");
    List<String> activeSources = listActiveEscrowSourcesSafely(conn, characterId);
    if (!activeSources.isEmpty()) {
      throw new IllegalStateException(
          "Cannot delete or purge character "
              + characterId
              + " while active escrow exists: "
              + String.join(", ", activeSources));
    }
  }

  /** Safely aggregates non-mail and mail escrow sources without mutating immutable lists. */
  public static List<String> listActiveEscrowSourcesSafely(Connection conn, long characterId)
      throws SQLException {
    return mergeEscrowSources(
        EscrowGuard.listActiveNonMailEscrowSources(conn, characterId),
        hasUnclaimedTrack2Mail(conn, characterId),
        hasUnclaimedP4MailDelivery(conn, characterId));
  }

  /** Side-effect-free merge helper that copies nonMailSources before appending mail markers. */
  public static List<String> mergeEscrowSources(
      List<String> nonMailSources, boolean hasTrack2Mail, boolean hasP4MailDelivery) {
    var merged = new ArrayList<String>(Objects.requireNonNull(nonMailSources, "nonMailSources"));
    if (hasTrack2Mail && !merged.contains("track2_mail")) {
      merged.add("track2_mail");
    }
    if (hasP4MailDelivery && !merged.contains("p4_mail_delivery")) {
      merged.add("p4_mail_delivery");
    }
    return List.copyOf(merged);
  }

  private static boolean hasUnclaimedTrack2Mail(Connection conn, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "track2_mail")) {
      return false;
    }
    String baseSql = "SELECT 1 FROM track2_mail WHERE owner=? AND claimed=0 AND deleted=0 AND (gold>0 OR quantity>0) LIMIT 1";
    if (existsByCharacter(conn, baseSql, characterId)) {
      return true;
    }
    String metaSql = "SELECT 1 FROM track2_mail t JOIN mail_currency_meta m ON m.mail_id=t.id WHERE t.owner=? AND t.claimed=0 AND t.deleted=0 AND (m.dia>0 OR m.quartz>0) LIMIT 1";
    if (TradeModels.tableExists(conn, "mail_currency_meta") && existsByCharacter(conn, metaSql, characterId)) {
      return true;
    }
    String attachSql = "SELECT 1 FROM track2_mail t JOIN mail_attachments a ON a.mail_id=t.id WHERE t.owner=? AND t.claimed=0 AND t.deleted=0 AND a.state='HELD' LIMIT 1";
    return TradeModels.tableExists(conn, "mail_attachments") && existsByCharacter(conn, attachSql, characterId);
  }

  private static boolean hasUnclaimedP4MailDelivery(Connection conn, long characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p4_mail_delivery")) {
      return false;
    }
    String sql = TradeModels.tableExists(conn, "track2_mail")
        ? "SELECT 1 FROM p4_mail_delivery d LEFT JOIN track2_mail t ON t.id=d.mail_id WHERE d.owner=? AND (t.id IS NULL OR (t.claimed=0 AND t.deleted=0)) LIMIT 1"
        : "SELECT 1 FROM p4_mail_delivery WHERE owner=? LIMIT 1";
    return existsByCharacter(conn, sql, characterId);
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
      return new OrphanRecoveryResult(
          tradeId, session.status(), false, 0, 0, 0L, 0L, 0L, 0L, List.of());
    }
    ensureAuditSchema(conn);
    long nowSec = Instant.now().getEpochSecond();
    var missingIds = new LinkedHashSet<Long>();
    recordMissingIfAbsent(conn, session.initiatorId(), missingIds);
    if (session.partnerId() > 0L) {
      recordMissingIfAbsent(conn, session.partnerId(), missingIds);
    }
    int[] itemCounts = recoverHeldItems(conn, tradeId, nowSec, missingIds);
    long[] currencyCounts = recoverHeldCurrencies(conn, tradeId, nowSec, missingIds);
    markSessionRolledBack(conn, tradeId, nowSec);
    return new OrphanRecoveryResult(
        tradeId,
        "ROLLED_BACK",
        true,
        itemCounts[0],
        itemCounts[1],
        currencyCounts[0],
        currencyCounts[1],
        currencyCounts[2],
        currencyCounts[3],
        List.copyOf(missingIds));
  }

  private static int[] recoverHeldItems(
      Connection conn, String tradeId, long nowSec, LinkedHashSet<Long> missingIds)
      throws Exception {
    int returned = 0;
    int quarantined = 0;
    for (EscrowedItem item : loadHeldItems(conn, tradeId)) {
      if (characterExists(conn, item.ownerId())) {
        restoreEscrowedItem(conn, tradeId, item);
        returned++;
      } else {
        missingIds.add(item.ownerId());
        recordItemQuarantine(conn, tradeId, item, nowSec);
        quarantined++;
      }
      markEscrowItemReturned(conn, item.escrowId());
    }
    return new int[] {returned, quarantined};
  }

  private static long[] recoverHeldCurrencies(
      Connection conn, String tradeId, long nowSec, LinkedHashSet<Long> missingIds)
      throws SQLException {
    long returnedGold = 0L;
    long returnedDia = 0L;
    long quarantinedGold = 0L;
    long quarantinedDia = 0L;
    for (TradeCurrency row : loadHeldCurrencies(conn, tradeId)) {
      boolean isGold = "GOLD".equals(row.asset());
      if (characterExists(conn, row.ownerId())) {
        refundCurrencyOrMail(conn, tradeId, row.ownerId(), row.asset(), row.amount());
        returnedGold += isGold ? row.amount() : 0L;
        returnedDia += isGold ? 0L : row.amount();
      } else {
        missingIds.add(row.ownerId());
        if (row.amount() > 0L) {
          recordCurrencyQuarantine(conn, tradeId, row, nowSec);
        }
        quarantinedGold += isGold ? row.amount() : 0L;
        quarantinedDia += isGold ? 0L : row.amount();
      }
      markEscrowCurrencyReturned(conn, tradeId, row.ownerId(), row.asset());
    }
    return new long[] {returnedGold, returnedDia, quarantinedGold, quarantinedDia};
  }

  private static void restoreEscrowedItem(Connection conn, String tradeId, EscrowedItem item)
      throws Exception {
    EscrowedItemSpec spec = toSpec(item);
    int remaining = TradeModels.tryMergeRestoredStack(conn, item.ownerId(), spec);
    if (remaining <= 0) {
      return;
    }
    EscrowedItemSpec leftover =
        remaining == spec.stackCount() ? spec : withStackCount(spec, remaining);
    EscrowedItemSpec resolved =
        TradeModels.resolveNonCollidingUid(conn, item.escrowId(), leftover);
    try {
      TradeModels.insertRestoredItem(conn, item.ownerId(), resolved);
    } catch (RewardInventory.Full bagFull) {
      EscrowedItemSpec mailSafe =
          TradeModels.resolveNonCollidingUidForMail(conn, item.escrowId(), resolved);
      String sourceKey = "trade-refund:" + tradeId + ":" + item.escrowId();
      MailService.deliverEscrowedItem(
          conn,
          item.ownerId(),
          sourceKey,
          "交易取消退回",
          "背包已满，已将交易托管物品退回至系统邮件。",
          0,
          0L,
          0L,
          SYSTEM_SENDER,
          "SYSTEM",
          mailSafe);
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
        conn,
        ownerId,
        sourceKey,
        "交易取消退回",
        "钱包已达上限，已将交易托管货币退回至系统邮件。",
        goldMail,
        diaMail,
        0L,
        SYSTEM_SENDER,
        "SYSTEM");
  }

  private static void ensureAuditSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS l067_orphan_escrow_audit ("
              + "audit_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "trade_id TEXT NOT NULL,"
              + "owner_id INTEGER NOT NULL,"
              + "asset_kind TEXT NOT NULL CHECK(asset_kind IN ('ITEM','GOLD','DIA')),"
              + "escrow_id INTEGER NOT NULL DEFAULT 0,"
              + "item_uid INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL DEFAULT '',"
              + "amount INTEGER NOT NULL CHECK(amount > 0),"
              + "reason TEXT NOT NULL,"
              + "recorded_at INTEGER NOT NULL,"
              + "UNIQUE(trade_id, owner_id, asset_kind, escrow_id))");
    }
  }

  private static void recordItemQuarantine(
      Connection conn, String tradeId, EscrowedItem item, long nowSec) throws SQLException {
    recordQuarantine(
        conn, tradeId, item.ownerId(), "ITEM", item.escrowId(), item.itemUid(),
        item.itemId(), item.stackCount(), nowSec);
  }

  private static void recordCurrencyQuarantine(
      Connection conn, String tradeId, TradeCurrency row, long nowSec) throws SQLException {
    recordQuarantine(
        conn, tradeId, row.ownerId(), row.asset(), 0L, 0L, "", row.amount(), nowSec);
  }

  private static void recordQuarantine(
      Connection conn, String tradeId, long ownerId, String assetKind, long escrowId,
      long itemUid, String itemId, long amount, long nowSec) throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO l067_orphan_escrow_audit("
            + "trade_id,owner_id,asset_kind,escrow_id,item_uid,item_id,amount,reason,recorded_at) "
            + "VALUES(?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      stmt.setLong(2, ownerId);
      stmt.setString(3, assetKind);
      stmt.setLong(4, escrowId);
      stmt.setLong(5, itemUid);
      stmt.setString(6, itemId);
      stmt.setLong(7, amount);
      stmt.setString(8, MISSING_CHARACTER_REASON);
      stmt.setLong(9, nowSec);
      stmt.executeUpdate();
    }
  }

  private static void markEscrowItemReturned(Connection conn, long escrowId) throws SQLException {
    String sql = "UPDATE trade_escrow_items SET state='RETURNED' WHERE escrow_id=? AND state='HELD'";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, escrowId);
      if (stmt.executeUpdate() != 1) {
        throw new IllegalStateException("Escrow item state changed concurrently: " + escrowId);
      }
    }
  }

  private static void markEscrowCurrencyReturned(
      Connection conn, String tradeId, long ownerId, String asset) throws SQLException {
    String sql =
        "UPDATE trade_escrow_currency SET state='RETURNED' "
            + "WHERE trade_id=? AND owner_id=? AND asset=? AND state='HELD'";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      stmt.setLong(2, ownerId);
      stmt.setString(3, asset);
      if (stmt.executeUpdate() != 1) {
        throw new IllegalStateException(
            "Escrow currency state changed concurrently: " + tradeId + "/" + ownerId + "/" + asset);
      }
    }
  }

  private static void markSessionRolledBack(Connection conn, String tradeId, long nowSec)
      throws SQLException {
    String sql =
        "UPDATE trade_sessions SET status='ROLLED_BACK',version=version+1,updated_at=? "
            + "WHERE trade_id=? AND status IN ('PENDING','OPEN','FIRST_CONFIRMED')";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, nowSec);
      stmt.setString(2, tradeId);
      if (stmt.executeUpdate() != 1) {
        throw new IllegalStateException("Trade session changed concurrently: " + tradeId);
      }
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
          out.add(
              new EscrowedItem(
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
    String sql =
        "SELECT trade_id,owner_id,asset,amount,state FROM trade_escrow_currency "
            + "WHERE trade_id=? AND state='HELD' ORDER BY owner_id,asset";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tradeId);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next()) {
          out.add(
              new TradeCurrency(
                  rows.getString(1), rows.getLong(2), rows.getString(3),
                  rows.getLong(4), rows.getString(5)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static void requireActiveCharacter(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL LIMIT 1";
    if (!existsByCharacter(conn, sql, characterId)) {
      throw new IllegalArgumentException("Inactive or deleted trade participant: " + characterId);
    }
  }

  private static void recordMissingIfAbsent(
      Connection conn, long characterId, LinkedHashSet<Long> missingIds) throws SQLException {
    if (!characterExists(conn, characterId)) {
      missingIds.add(characterId);
    }
  }

  private static boolean characterExists(Connection conn, long characterId) throws SQLException {
    return existsByCharacter(conn, "SELECT 1 FROM game_character WHERE id=? LIMIT 1", characterId);
  }

  private static boolean existsByCharacter(Connection conn, String sql, long characterId)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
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

  private static EscrowedItemSpec toSpec(EscrowedItem item) {
    return new EscrowedItemSpec(
        item.itemUid(), item.originUid(), item.itemId(), item.itemRowId(), item.grade(),
        item.durability(), item.stackCount(), item.enhanceLevel(), item.optionChoice(),
        item.tab(), item.originSlot());
  }

  private static EscrowedItemSpec withStackCount(EscrowedItemSpec spec, int stackCount) {
    return new EscrowedItemSpec(
        spec.itemUid(), spec.originUid(), spec.itemId(), spec.itemRowId(), spec.grade(),
        spec.durability(), stackCount, spec.enhanceLevel(), spec.optionChoice(),
        spec.tab(), spec.originSlot());
  }
}
