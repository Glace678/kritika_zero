/* 【模块职责】提供 7 表托管状态机原子校验胶囊，解耦背包槽位归零断言与全局托管唯一性断言。
 * 【上游入口与下游输出】供商店全量/批量卖出、保险箱分解与回购/分解恢复在同一写事务内校验活跃托管分布。
 * 【线程模型与不变量】无状态纯事务工具；在调用方 BEGIN IMMEDIATE 锁内校验 7 张托管表互斥守恒，违例抛 BusinessRejectionException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】托管表清单与 StockIdentity 保持严格一致；改动后运行 L080_CustodyTransitionRaceTest 验证。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;

public final class L080_CustodyTransitionGuard {
  private static final String REQUIRED_TABLE = "character_inventory";
  private static final String INV_SERIAL =
      "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)";
  private static final String SALVAGE_SERIAL =
      "((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295))";
  private static final String MERCHANT_SERIAL =
      "((COALESCE(serial_hi,0)<<32) | (serial_lo & 4294967295))";

  private static final String EXISTING_TABLES_SQL = """
      SELECT name FROM sqlite_master WHERE type='table' AND name IN (
        'character_inventory','economy_auction_escrow','auction_listings',
        'mail_attachments','trade_escrow_items','p14_salvage_recovery','track2_merchant_sale'
      )
      """;
  private static final String CHECK_INVENTORY_ROW_SQL =
      "SELECT count(*) FROM character_inventory WHERE character_id=? AND "
          + INV_SERIAL + "=? AND stack_count=? AND item_id=?";
  private static final String CHECK_MERCHANT_TARGET_SQL =
      "SELECT count(*) FROM track2_merchant_sale WHERE was_full=1 AND owner=? AND item_id=? AND "
          + MERCHANT_SERIAL + "=?";
  private static final String CHECK_SALVAGE_TARGET_SQL =
      "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=? AND item_id=? AND "
          + SALVAGE_SERIAL + "=?";
  private static final String CHECK_VAULT_TICKET_SQL =
      "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=? AND character_id=? AND item_id=? AND "
          + SALVAGE_SERIAL + "=?";
  private static final String CHECK_LEGACY_SALE_SQL =
      "SELECT count(*) FROM track2_merchant_sale WHERE id=? AND owner=? AND item_id=? AND was_full=1 AND "
          + MERCHANT_SERIAL + "=?";
  private static final String CONSUME_MERCHANT_SQL =
      "DELETE FROM track2_merchant_sale WHERE id=? AND owner=? RETURNING " + MERCHANT_SERIAL;
  private static final String CONSUME_SALVAGE_SQL =
      "DELETE FROM p14_salvage_recovery WHERE ticket=? AND character_id=? RETURNING " + SALVAGE_SERIAL;

  public enum CustodyTarget {
    MERCHANT_SALE("track2_merchant_sale"),
    SALVAGE_RECOVERY("p14_salvage_recovery");

    private final String tableName;

    CustodyTarget(String tableName) {
      this.tableName = tableName;
    }

    public String tableName() {
      return tableName;
    }
  }

  public record CustodySnapshot(
      long inventoryRows,
      long auctionEscrowRows,
      long auctionListingRows,
      long mailHeldRows,
      long tradeHeldRows,
      long salvageRecoveryRows,
      long merchantSaleFullRows) {
    public long externalTotal() {
      return auctionEscrowRows
          + auctionListingRows
          + mailHeldRows
          + tradeHeldRows
          + salvageRecoveryRows
          + merchantSaleFullRows;
    }

    public long total() {
      return inventoryRows + externalTotal();
    }

    public long countFor(CustodyTarget target) {
      return switch (target) {
        case MERCHANT_SALE -> merchantSaleFullRows;
        case SALVAGE_RECOVERY -> salvageRecoveryRows;
      };
    }

    public long nonMerchantVaultExternalTotal() {
      return auctionEscrowRows + auctionListingRows + mailHeldRows + tradeHeldRows;
    }
  }

  @FunctionalInterface
  public interface SqlAction {
    void run(Connection connection) throws SQLException;
  }

  private L080_CustodyTransitionGuard() {}

  /** 契约 ①：全量卖出或进入分解回收保险库后，校验背包行数为 0 且 7 表活跃托管总数严格 = 1 且归属目标表。 */
  public static void assertInventoryClearedAndSingleCustody(
      Connection connection, long owner, long uid, String itemId, CustodyTarget target)
      throws SQLException {
    validateCommonArgs(connection, owner, uid, itemId);
    Objects.requireNonNull(target, "target");
    CustodySnapshot snap = snapshotCustody(connection, uid);
    if (snap.inventoryRows() != 0L) {
      throw new BusinessRejectionException(
          "Inventory row still present after custody transition: uid=" + uid);
    }
    if (snap.total() != 1L || snap.countFor(target) != 1L) {
      throw new BusinessRejectionException(
          "Custody transition invariant violated: target=" + target.tableName()
              + ", total=" + snap.total() + ", targetCount=" + snap.countFor(target));
    }
    verifyTargetOwnership(connection, target, owner, itemId, uid);
  }

  /** 契约 ① 商人保险箱特化：校验背包为 0，且仅存在 1 条保险箱记录及其精确关联的 1 条展示投影。 */
  public static void assertInventoryClearedAndMerchantVaultCustody(
      Connection connection,
      long owner,
      long uid,
      String itemId,
      long vaultTicket,
      long linkedLegacySaleId)
      throws SQLException {
    validateCommonArgs(connection, owner, uid, itemId);
    if (vaultTicket <= 0L || linkedLegacySaleId <= 0L) {
      throw new BusinessRejectionException("Invalid merchant vault custody reference");
    }
    CustodySnapshot snap = snapshotCustody(connection, uid);
    if (snap.inventoryRows() != 0L || snap.nonMerchantVaultExternalTotal() != 0L) {
      throw new BusinessRejectionException(
          "Unexpected inventory or external custody in merchant vault settle: uid=" + uid);
    }
    if (snap.salvageRecoveryRows() != 1L || snap.merchantSaleFullRows() != 1L) {
      throw new BusinessRejectionException(
          "Merchant vault custody pair mismatch: salvage=" + snap.salvageRecoveryRows()
              + ", merchantProjection=" + snap.merchantSaleFullRows());
    }
    long vaultMatch = countQuery(connection, CHECK_VAULT_TICKET_SQL, vaultTicket, owner, itemId, uid);
    long legacyMatch =
        countQuery(connection, CHECK_LEGACY_SALE_SQL, linkedLegacySaleId, owner, itemId, uid);
    if (vaultMatch != 1L || legacyMatch != 1L) {
      throw new BusinessRejectionException("Merchant vault custody ownership or item diverged");
    }
  }

  /** 1 行接线适配（出售路径）：部分出售复用 StockIdentity.assertStack，整格出售按回购开关路由至契约 ①/②。 */
  public static void assertSalePostcondition(
      Connection connection,
      long owner,
      long uid,
      String itemId,
      int remaining,
      boolean buyBackRecorded)
      throws SQLException {
    validateCommonArgs(connection, owner, uid, itemId);
    if (remaining < 0) {
      throw new BusinessRejectionException("Negative remaining stack count: " + remaining);
    }
    if (remaining > 0) {
      StockIdentity.assertStack(connection, owner, uid, itemId, remaining);
      return;
    }
    if (buyBackRecorded) {
      assertInventoryClearedAndSingleCustody(
          connection, owner, uid, itemId, CustodyTarget.MERCHANT_SALE);
      return;
    }
    assertInventoryClearedAndZeroCustody(connection, owner, uid, itemId);
  }

  /** 契约 ②：无回购/无回收保险库的永久销毁路径，校验背包为 0 且 7 表活跃托管总数严格 = 0。 */
  public static void assertInventoryClearedAndZeroCustody(
      Connection connection, long owner, long uid, String itemId) throws SQLException {
    validateCommonArgs(connection, owner, uid, itemId);
    CustodySnapshot snap = snapshotCustody(connection, uid);
    if (snap.inventoryRows() != 0L || snap.total() != 0L) {
      throw new BusinessRejectionException(
          "Residual custody found after permanent removal: uid=" + uid + ", total=" + snap.total());
    }
  }

  /** 1 行接线适配（分解路径）：开启分解保险库走契约 ①，关闭走契约 ②。 */
  public static void assertDisassemblyPostcondition(
      Connection connection, long owner, long uid, String itemId, boolean salvageVaultEnabled)
      throws SQLException {
    if (salvageVaultEnabled) {
      assertInventoryClearedAndSingleCustody(
          connection, owner, uid, itemId, CustodyTarget.SALVAGE_RECOVERY);
      return;
    }
    assertInventoryClearedAndZeroCustody(connection, owner, uid, itemId);
  }

  /** 契约 ③（先消后写）：以 DELETE ... RETURNING 原子消费托管行（严格=1），再落盘并校验全局托管总数 = 1。 */
  public static long assertRestoredFromCustody(
      Connection connection,
      CustodyTarget source,
      long owner,
      long ticketId,
      long expectedUid,
      String itemId,
      int expectedStack,
      SqlAction restoreToInventory)
      throws SQLException {
    validateCommonArgs(connection, owner, expectedUid, itemId);
    Objects.requireNonNull(source, "source");
    Objects.requireNonNull(restoreToInventory, "restoreToInventory");
    if (expectedStack <= 0) {
      throw new BusinessRejectionException("Restored stack count must be positive");
    }
    long consumedUid = consumeCustodyRowReturningUid(connection, source, owner, ticketId);
    if (consumedUid != expectedUid) {
      throw new BusinessRejectionException(
          "Consumed custody UID mismatch: expected=" + expectedUid + ", actual=" + consumedUid);
    }
    CustodySnapshot beforeWrite = snapshotCustody(connection, expectedUid);
    if (beforeWrite.total() != 0L) {
      throw new BusinessRejectionException(
          "Residual custody remains before inventory restore: total=" + beforeWrite.total());
    }
    restoreToInventory.run(connection);
    assertRestoredFromCustody(connection, owner, expectedUid, itemId, expectedStack, 1);
    return consumedUid;
  }

  /** 契约 ③（后置校验重载，兼容 ON DELETE CASCADE 场景）：核验已删托管行数=1，且落盘后全局托管总数严格 = 1。 */
  public static void assertRestoredFromCustody(
      Connection connection,
      long owner,
      long uid,
      String itemId,
      int expectedStack,
      int deletedCustodyRows)
      throws SQLException {
    validateCommonArgs(connection, owner, uid, itemId);
    if (deletedCustodyRows != 1) {
      throw new BusinessRejectionException(
          "Expected exactly 1 consumed custody row, got: " + deletedCustodyRows);
    }
    if (expectedStack <= 0) {
      throw new BusinessRejectionException("Restored stack count must be positive");
    }
    CustodySnapshot snap = snapshotCustody(connection, uid);
    if (snap.inventoryRows() != 1L || snap.externalTotal() != 0L || snap.total() != 1L) {
      throw new BusinessRejectionException(
          "Restored custody count diverged: inv=" + snap.inventoryRows()
              + ", external=" + snap.externalTotal());
    }
    long matched = countQuery(connection, CHECK_INVENTORY_ROW_SQL, owner, uid, expectedStack, itemId);
    if (matched != 1L) {
      throw new BusinessRejectionException("Restored inventory row owner/item/stack mismatch");
    }
  }

  /** 原子消费目标托管表中的单条记录（DELETE ... RETURNING），严格要求受影响行数 = 1。 */
  public static long consumeCustodyRowReturningUid(
      Connection connection, CustodyTarget source, long owner, long ticketId) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(source, "source");
    if (owner <= 0L || ticketId <= 0L) {
      throw new BusinessRejectionException("Invalid owner or custody ticket id");
    }
    String sql = source == CustodyTarget.MERCHANT_SALE ? CONSUME_MERCHANT_SQL : CONSUME_SALVAGE_SQL;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ticketId);
      stmt.setLong(2, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException(
              "Custody row already consumed or absent: table=" + source.tableName()
                  + ", ticket=" + ticketId);
        }
        long uid = rows.getLong(1);
        if (rows.next()) {
          throw new BusinessRejectionException(
              "Ambiguous custody delete affected multiple rows: ticket=" + ticketId);
        }
        return uid;
      }
    }
  }

  /** 采集指定 UID 在全部 7 张托管表中的活跃行数快照。 */
  public static CustodySnapshot snapshotCustody(Connection connection, long uid)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (uid == 0L) {
      throw new BusinessRejectionException("Non-unique or absent stock identity");
    }
    Set<String> existing = existingCustodyTables(connection);
    if (!existing.contains(REQUIRED_TABLE)) {
      throw new SQLException("Missing required table: " + REQUIRED_TABLE);
    }
    long inv = countIfPresent(connection, existing, REQUIRED_TABLE, INV_SERIAL + " = ?", uid);
    long aEscrow =
        countIfPresent(connection, existing, "economy_auction_escrow", "item_uid = ?", uid);
    long aListing = countIfPresent(
        connection, existing, "auction_listings", "status = 'ACTIVE' AND item_uid = ?", uid);
    long mail = countIfPresent(
        connection, existing, "mail_attachments", "state = 'HELD' AND item_uid = ?", uid);
    long trade = countIfPresent(
        connection, existing, "trade_escrow_items", "state = 'HELD' AND item_uid = ?", uid);
    long salvage = countIfPresent(
        connection, existing, "p14_salvage_recovery", SALVAGE_SERIAL + " = ?", uid);
    long merchant = countIfPresent(
        connection, existing, "track2_merchant_sale", "was_full = 1 AND " + MERCHANT_SERIAL + " = ?", uid);
    return new CustodySnapshot(inv, aEscrow, aListing, mail, trade, salvage, merchant);
  }

  private static void verifyTargetOwnership(
      Connection connection, CustodyTarget target, long owner, String itemId, long uid)
      throws SQLException {
    String sql =
        target == CustodyTarget.MERCHANT_SALE ? CHECK_MERCHANT_TARGET_SQL : CHECK_SALVAGE_TARGET_SQL;
    if (countQuery(connection, sql, owner, itemId, uid) != 1L) {
      throw new BusinessRejectionException(
          "Custody target owner or item mismatch: target=" + target.tableName() + ", uid=" + uid);
    }
  }

  private static void validateCommonArgs(
      Connection connection, long owner, long uid, String itemId) {
    Objects.requireNonNull(connection, "connection");
    if (owner <= 0L || uid == 0L || itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("Invalid custody guard arguments");
    }
  }

  private static Set<String> existingCustodyTables(Connection connection) throws SQLException {
    var existing = new HashSet<String>(8);
    try (PreparedStatement stmt = connection.prepareStatement(EXISTING_TABLES_SQL);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        existing.add(rows.getString(1));
      }
    }
    return existing;
  }

  private static long countIfPresent(
      Connection connection, Set<String> existing, String table, String predicate, long uid)
      throws SQLException {
    if (!existing.contains(table)) {
      return 0L;
    }
    return countQuery(connection, "SELECT count(*) FROM " + table + " WHERE " + predicate, uid);
  }

  private static long countQuery(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Expected scalar count result");
        }
        return rows.getLong(1);
      }
    }
  }
}
