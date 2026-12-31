// 【模块职责】定义双人交易与托管共享的数据记录、可交易性判定及原子库存辅助方法。
// 【上游入口与下游输出】交易、邮件与拍卖复用公开入口；背包写操作由 TradeInventory 执行。
// 【线程模型与不变量】所有写入在调用方 BEGIN IMMEDIATE 事务内执行；UID 序列持久化防重启碰撞。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增资产或绑定规则时同步更新全部三个调用方并复测守恒。

package org.jfzr.economy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TradeModels {
  private static final Logger log = LoggerFactory.getLogger(TradeModels.class);
  public static final String REJECT_MODIFIED_BOE_PROP = "jfzr.trade.rejectModifiedBoe";
  private static final Set<String> TRADABLE_BINDS = Set.of("NONE", "BIND_ON_EQUIP");
  private static final long SPLIT_UID_BASE = 0x5000000000000001L;
  private static final int BUSY_RETRY_LIMIT = 25;
  private static final long BUSY_RETRY_MS = 20L;

  public record TradeSession(
      String tradeId,
      long initiatorId,
      long partnerId,
      String targetName,
      String status,
      long firstConfirmerId,
      int version,
      long createdAt,
      long updatedAt,
      long offerUpdatedMs) {
    public TradeSession(
        String tradeId,
        long initiatorId,
        long partnerId,
        String targetName,
        String status,
        long firstConfirmerId,
        int version,
        long createdAt,
        long updatedAt) {
      this(
          tradeId,
          initiatorId,
          partnerId,
          targetName,
          status,
          firstConfirmerId,
          version,
          createdAt,
          updatedAt,
          0L);
    }
  }

  public record EscrowedItem(
      long escrowId,
      String tradeId,
      long ownerId,
      long itemUid,
      long originUid,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount,
      int enhanceLevel,
      String optionChoice,
      int tab,
      int originSlot,
      String state) {}

  public record TradeCurrency(
      String tradeId, long ownerId, String asset, long amount, String state) {}

  public record RecoveryReport(
      int sessionsRolledBack, int itemsReturned, long goldReturned, long diaReturned) {}

  public record SettlementResult(
      String tradeId,
      String status,
      long initiatorGoldAfter,
      long partnerGoldAfter,
      long initiatorDiaAfter,
      long partnerDiaAfter,
      long diaFee,
      int itemsMovedToInitiator,
      int itemsMovedToPartner) {}

  public record EscrowedItemSpec(
      long itemUid,
      long originUid,
      String itemId,
      long itemRowId,
      String grade,
      double durability,
      int stackCount,
      int enhanceLevel,
      String optionChoice,
      int tab,
      int originSlot) {}

  private TradeModels() {}

  public static boolean isTradable(String bindType, String inventoryTab) {
    return isTradable(bindType, inventoryTab, false);
  }

  public static boolean isTradable(String bindType, String inventoryTab, boolean instanceBound) {
    if (instanceBound || inventoryTab == null || inventoryTab.isBlank()) {
      return false;
    }
    String tab = inventoryTab.trim().toUpperCase(Locale.ROOT);
    if ("QUEST_TAB".equals(tab) || "PENDING".equals(tab)) {
      return false;
    }
    if (bindType == null || bindType.isBlank()) {
      return false;
    }
    return TRADABLE_BINDS.contains(bindType.trim().toUpperCase(Locale.ROOT));
  }

  public static boolean isInstanceBoundForTrade(
      String bindType, int isBoundFlag, int enhanceLevel) {
    if (isBoundFlag != 0) {
      return true;
    }
    return enhanceLevel > 0
        && bindType != null
        && "BIND_ON_EQUIP".equalsIgnoreCase(bindType.trim())
        && "true".equalsIgnoreCase(System.getProperty(REJECT_MODIFIED_BOE_PROP));
  }

  public static long canonicalUid(long rowId, long itemSerial, long itemSerialHi) {
    long serial = (itemSerialHi << 32) | (itemSerial & 0xFFFFFFFFL);
    return serial != 0L ? serial : rowId;
  }

  public static boolean tableExists(Connection connection, String table) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      stmt.setString(1, table);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static boolean columnExists(Connection connection, String table, String column)
      throws SQLException {
    try (Statement stmt = connection.createStatement();
        ResultSet rows = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        if (column.equals(rows.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  public static long allocateSplitUid(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS economy_uid_seq ("
              + "id INTEGER PRIMARY KEY CHECK(id=1), next_uid INTEGER NOT NULL)");
      stmt.execute(
          "INSERT OR IGNORE INTO economy_uid_seq(id,next_uid) VALUES(1," + SPLIT_UID_BASE + ")");
    }
    long uid;
    try (PreparedStatement stmt =
            connection.prepareStatement(
                "UPDATE economy_uid_seq SET next_uid=next_uid+1 WHERE id=1 RETURNING next_uid-1");
        ResultSet rows = stmt.executeQuery()) {
      if (!rows.next()) {
        throw new SQLException("Failed to allocate split UID");
      }
      uid = rows.getLong(1);
    }
    EscrowInventoryReceipts.requireSequence(connection, Math.addExact(uid, 1L));
    return uid;
  }

  public static int allocateFreeSlot(
      Connection connection, long ownerId, int tab, int preferredSlot) throws Exception {
    return TradeInventory.allocateFreeSlot(connection, ownerId, tab, preferredSlot);
  }

  public static boolean inventoryHasUid(Connection connection, long uid) throws SQLException {
    String sql =
        "SELECT 1 FROM character_inventory WHERE "
            + "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32)|(item_serial&4294967295)),0),id)=?"
            + " LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, uid);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static boolean mailHasHeldUid(Connection connection, long uid) throws SQLException {
    return queryUidExists(
        connection,
        "mail_attachments",
        "SELECT 1 FROM mail_attachments WHERE item_uid=? AND state='HELD' LIMIT 1",
        uid);
  }

  public static EscrowedItemSpec reallocateUidIfColliding(
      Connection connection, EscrowedItemSpec spec) throws SQLException {
    if (!inventoryHasUid(connection, spec.itemUid())) {
      return spec;
    }
    return allocateAndRekeyUid(connection, spec);
  }

  public static EscrowedItemSpec resolveNonCollidingUid(
      Connection connection, long escrowId, EscrowedItemSpec spec) throws SQLException {
    EscrowedItemSpec resolved = reallocateUidIfColliding(connection, spec);
    if (resolved.itemUid() == spec.itemUid()) {
      return resolved;
    }
    return persistReallocatedEscrowUid(
        connection, escrowId, spec.itemUid(), resolved, "inventory");
  }

  public static EscrowedItemSpec resolveNonCollidingUidForMail(
      Connection connection, long escrowId, EscrowedItemSpec spec) throws SQLException {
    if (!mailHasHeldUid(connection, spec.itemUid())) {
      return spec;
    }
    EscrowedItemSpec resolved = allocateAndRekeyUid(connection, spec);
    return persistReallocatedEscrowUid(
        connection, escrowId, spec.itemUid(), resolved, "mail_attachments");
  }

  private static EscrowedItemSpec allocateAndRekeyUid(
      Connection connection, EscrowedItemSpec spec) throws SQLException {
    long nextUid;
    do {
      nextUid = allocateSplitUid(connection);
    } while (inventoryHasUid(connection, nextUid) || escrowHasHeldUid(connection, nextUid));
    EscrowMetadataSnapshot.rekey(connection, spec.itemUid(), nextUid);
    return new EscrowedItemSpec(
        nextUid, spec.originUid(), spec.itemId(), spec.itemRowId(), spec.grade(),
        spec.durability(), spec.stackCount(), spec.enhanceLevel(), spec.optionChoice(),
        spec.tab(), spec.originSlot());
  }

  private static EscrowedItemSpec persistReallocatedEscrowUid(
      Connection connection, long escrowId, long oldUid, EscrowedItemSpec resolved, String reason)
      throws SQLException {
    int updated =
        EconomyTransaction.change(
            connection,
            "UPDATE trade_escrow_items SET item_uid=? WHERE escrow_id=? AND state='HELD'",
            resolved.itemUid(), escrowId);
    if (updated != 1) {
      throw new IllegalStateException("Failed to reallocate colliding escrow UID: " + escrowId);
    }
    log.warn(
        "Reallocated colliding trade escrow UID: escrowId={} oldUid={} newUid={} conflict={}",
        escrowId, oldUid, resolved.itemUid(), reason);
    return resolved;
  }

  private static boolean escrowHasHeldUid(Connection connection, long uid) throws SQLException {
    return queryUidExists(
            connection,
            "trade_escrow_items",
            "SELECT 1 FROM trade_escrow_items WHERE item_uid=? AND state='HELD' LIMIT 1",
            uid)
        || mailHasHeldUid(connection, uid)
        || queryUidExists(
            connection,
            "auction_listings",
            "SELECT 1 FROM auction_listings WHERE item_uid=? AND status='ACTIVE' LIMIT 1",
            uid)
        || EscrowMetadataSnapshot.hasSnapshot(connection, uid);
  }

  private static boolean queryUidExists(
      Connection connection, String table, String sql, long uid) throws SQLException {
    if (!tableExists(connection, table)) {
      return false;
    }
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, uid);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  public static int tryMergeRestoredStack(
      Connection connection, long ownerId, EscrowedItemSpec item) throws SQLException {
    return TradeInventory.tryMergeRestoredStack(connection, ownerId, item);
  }

  public static void insertRestoredItem(
      Connection connection, long ownerId, EscrowedItemSpec item) throws Exception {
    TradeInventory.insertRestoredItem(connection, ownerId, item);
  }

  public static void discardEscrowMetadata(Connection connection, long itemUid)
      throws SQLException {
    if (itemUid <= 0L) {
      return;
    }
    EscrowMetadataSnapshot.discard(connection, itemUid);
  }

  public static EscrowedItemSpec extractItemForEscrow(
      Connection connection, long ownerId, int tab, int slotIndex, int count, long expectedUid)
      throws SQLException {
    return TradeInventory.extractItemForEscrow(connection, ownerId, tab, slotIndex, count, expectedUid);
  }

  public static long adjustCharacterCurrency(
      Connection connection, long ownerId, String column, long delta) throws SQLException {
    if (!"gold".equals(column) && !"dia".equals(column)) {
      throw new IllegalArgumentException("Unsupported currency column: " + column);
    }
    long current = readCharacterCurrency(connection, ownerId, column);
    long next = Math.addExact(current, delta);
    if (next < 0L || next > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Insufficient " + column + " or wallet limit");
    }
    if (delta == 0L) {
      return current;
    }
    int updated =
        EconomyTransaction.change(
            connection,
            "UPDATE game_character SET " + column + "=? WHERE id=? AND " + column + "=?",
            next, ownerId, current);
    if (updated != 1) {
      throw new IllegalStateException("Concurrent wallet update for " + column);
    }
    if (readCharacterCurrency(connection, ownerId, column) != next) {
      throw new SQLException("Wallet update did not persist exactly for " + column);
    }
    EconomyTransaction.recordCurrencyChange(
        ownerId, org.jfzr.fairplay.EconomyAndProtocolValidator.Source.MARKET, current, delta, next);
    return next;
  }

  public static long readCharacterCurrency(
      Connection connection, long ownerId, String column) throws SQLException {
    String sql = "SELECT " + column + " FROM game_character WHERE id=?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character: " + ownerId);
        }
        return rows.getLong(1);
      }
    }
  }

  @FunctionalInterface
  public interface SqlWork<T> {
    T run(Connection connection) throws Exception;
  }

  public static <T> T runImmediate(Database db, SqlWork<T> work)
      throws Exception {
    for (int attempt = 1; ; attempt++) {
      try {
        return EconomyTransaction.write(db, work::run);
      } catch (SQLException busy) {
        retryAfter(busy, attempt);
      }
    }
  }

  private static boolean isBusy(SQLException error) {
    int code = error.getErrorCode();
    if (code == 5 || code == 6) {
      return true;
    }
    String msg = error.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"));
  }

  private static void retryAfter(SQLException busy, int attempt) throws SQLException {
    if (!isBusy(busy) || attempt >= BUSY_RETRY_LIMIT) {
      throw busy;
    }
    try {
      Thread.sleep(BUSY_RETRY_MS * Math.min(attempt, 5));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for SQLite write lock", interrupted);
    }
  }
}
