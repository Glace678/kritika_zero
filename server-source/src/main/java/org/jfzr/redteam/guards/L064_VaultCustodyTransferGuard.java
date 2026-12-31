/* 【模块职责】提供拆解回收与商人出售事务内的只读托管转移守卫胶囊，显式区分彻底销毁归零与合法回收表托管转移。
 * 【上游入口与下游输出】供 DisassemblyJournal.settle(L58) 与 MerchantRecoveryVault.settle(L98) 次日单行接线调用，只读查询 7 张活跃托管表。
 * 【线程模型与不变量】纯静态无共享可变状态；复用调用方 SQLite 事务连接，严禁背包残留、重复入库或跨第三方托管表并发持有，缺 character_inventory 抛 SQLException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】托管表谓词必须与 StockIdentity.CUSTODY_TABLES 严格一致；改动后运行 python3 server-source/build.py、L064_VaultCustodyTransferTest 与 L135StockIdentityCustodyTest。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;

/**
 * Zero-conflict read-only custody transfer guard capsule (L064) for salvage recovery and merchant
 * buyback vault settlement.
 */
public final class L064_VaultCustodyTransferGuard {
  private record CustodyTable(String name, String predicate) {}

  private static final String REJECTION_MESSAGE = "Non-unique or absent stock identity";
  private static final String REQUIRED_TABLE = "character_inventory";
  private static final String SALVAGE_TABLE = "p14_salvage_recovery";
  private static final String MERCHANT_SALE_TABLE = "track2_merchant_sale";

  private static final String INVENTORY_SERIAL =
      "COALESCE(NULLIF(((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)),0),id)";
  private static final String SALVAGE_PREDICATE =
      "((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295)) = ?1";
  private static final String MERCHANT_SALE_PREDICATE =
      "was_full = 1 AND ((COALESCE(serial_hi,0)<<32) | (serial_lo & 4294967295)) = ?1";

  private static final List<CustodyTable> THIRD_PARTY_TABLES = List.of(
      new CustodyTable("economy_auction_escrow", "item_uid = ?1"),
      new CustodyTable("auction_listings", "status = 'ACTIVE' AND item_uid = ?1"),
      new CustodyTable("mail_attachments", "state = 'HELD' AND item_uid = ?1"),
      new CustodyTable("trade_escrow_items", "state = 'HELD' AND item_uid = ?1"));

  private static final List<CustodyTable> NON_SALVAGE_EXTERNAL_TABLES = List.of(
      new CustodyTable("economy_auction_escrow", "item_uid = ?1"),
      new CustodyTable("auction_listings", "status = 'ACTIVE' AND item_uid = ?1"),
      new CustodyTable("mail_attachments", "state = 'HELD' AND item_uid = ?1"),
      new CustodyTable("trade_escrow_items", "state = 'HELD' AND item_uid = ?1"),
      new CustodyTable(MERCHANT_SALE_TABLE, MERCHANT_SALE_PREDICATE));

  private static final String EXISTING_TABLES_SQL = """
      SELECT name FROM sqlite_master WHERE type='table' AND name IN (
        'character_inventory','economy_auction_escrow','auction_listings',
        'mail_attachments','trade_escrow_items','p14_salvage_recovery','track2_merchant_sale'
      )
      """;

  private L064_VaultCustodyTransferGuard() {}

  /**
   * Verifies that a disassembled item has left {@code character_inventory}, holds zero active
   * custody in non-salvage external tables, and either sits uniquely in {@code p14_salvage_recovery}
   * (total active custody == 1) or is completely disposed (delegating to {@link
   * StockIdentity#assertStack}).
   */
  public static void assertSalvageDisposedOrRetained(
      Connection connection, long owner, long uid, String itemId, boolean vaultRetained)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requireNonZeroUid(uid);
    Set<String> existing = requireExistingCustodyTables(connection);
    requireBagZeroed(connection, owner, uid);
    requireTablesZero(connection, existing, NON_SALVAGE_EXTERNAL_TABLES, uid);

    long salvageCount = existing.contains(SALVAGE_TABLE)
        ? countMatchingRows(connection, SALVAGE_TABLE, SALVAGE_PREDICATE, uid)
        : 0L;
    if (vaultRetained || salvageCount > 0L) {
      if (salvageCount != 1L || StockIdentity.countActiveCustody(connection, uid) != 1L) {
        throw new BusinessRejectionException(REJECTION_MESSAGE);
      }
      return;
    }
    StockIdentity.assertStack(connection, owner, uid, itemId, 0);
  }

  /**
   * Verifies that a merchant-sold recoverable item has left {@code character_inventory}, holds zero
   * active custody in third-party escrow/auction/mail/trade tables, sits uniquely in {@code
   * p14_salvage_recovery} (count == 1), and when {@code track2_merchant_sale} exists also has
   * exactly one active {@code was_full = 1} projection (total active custody == 2, or 1 if {@code
   * track2_merchant_sale} is absent).
   */
  public static void assertMerchantSaleSettled(
      Connection connection, long owner, long uid, String itemId) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    requireNonZeroUid(uid);
    Set<String> existing = requireExistingCustodyTables(connection);
    requireBagZeroed(connection, owner, uid);
    requireTablesZero(connection, existing, THIRD_PARTY_TABLES, uid);

    if (!existing.contains(SALVAGE_TABLE)) {
      throw new BusinessRejectionException(REJECTION_MESSAGE);
    }
    long salvageCount = countMatchingRows(connection, SALVAGE_TABLE, SALVAGE_PREDICATE, uid);
    if (salvageCount != 1L) {
      throw new BusinessRejectionException(REJECTION_MESSAGE);
    }

    long expectedTotal = 1L;
    if (existing.contains(MERCHANT_SALE_TABLE)) {
      long saleCount = countMatchingRows(
          connection, MERCHANT_SALE_TABLE, MERCHANT_SALE_PREDICATE, uid);
      if (saleCount != 1L) {
        throw new BusinessRejectionException(REJECTION_MESSAGE);
      }
      expectedTotal = 2L;
    }
    if (StockIdentity.countActiveCustody(connection, uid) != expectedTotal) {
      throw new BusinessRejectionException(REJECTION_MESSAGE);
    }
  }

  private static void requireNonZeroUid(long uid) {
    if (uid == 0L) {
      throw new BusinessRejectionException(REJECTION_MESSAGE);
    }
  }

  private static Set<String> requireExistingCustodyTables(Connection connection)
      throws SQLException {
    var existing = new HashSet<String>(7);
    try (PreparedStatement ps = connection.prepareStatement(EXISTING_TABLES_SQL);
        ResultSet rows = ps.executeQuery()) {
      while (rows.next()) {
        existing.add(rows.getString(1));
      }
    }
    if (!existing.contains(REQUIRED_TABLE)) {
      throw new SQLException("Missing required table: " + REQUIRED_TABLE);
    }
    return existing;
  }

  private static void requireBagZeroed(Connection connection, long owner, long uid)
      throws SQLException {
    long ownerBag = countOwnerBagRows(connection, owner, uid);
    long anyBag = countMatchingRows(connection, REQUIRED_TABLE, INVENTORY_SERIAL + " = ?1", uid);
    if (ownerBag != 0L || anyBag != 0L) {
      throw new BusinessRejectionException(REJECTION_MESSAGE);
    }
  }

  private static long countOwnerBagRows(Connection connection, long owner, long uid)
      throws SQLException {
    String sql = "SELECT count(*) FROM character_inventory WHERE character_id = ?1 AND "
        + INVENTORY_SERIAL + " = ?2";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setLong(2, uid);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static void requireTablesZero(
      Connection connection, Set<String> existing, List<CustodyTable> tables, long uid)
      throws SQLException {
    for (CustodyTable table : tables) {
      if (!existing.contains(table.name())) {
        continue;
      }
      if (countMatchingRows(connection, table.name(), table.predicate(), uid) != 0L) {
        throw new BusinessRejectionException(REJECTION_MESSAGE);
      }
    }
  }

  private static long countMatchingRows(
      Connection connection, String table, String predicate, long uid) throws SQLException {
    String sql = "SELECT count(*) FROM " + table + " WHERE " + predicate;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, uid);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }
}
