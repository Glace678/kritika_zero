// 【模块职责】提供防 SQLite SUM 整数溢出的流式 SHA-256 商店目录指纹计算胶囊，并统一 CanSellTotheShop 禁售标志口径。
// 【上游入口与下游输出】供 P12ContentCatalogDao.computeShopCatalogFingerprint 委托调用，只读查询四张目录表并输出 sha256 十六进制指纹。
// 【线程模型与不变量】无共享可变状态，线程安全；永不执行 SQLite SUM 聚合，按确定性排序逐行摘要，缺失表/列按 hasColumn 探针兼容降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与 L066_DualRouteShopParityGuard.isSellableFlag 口径一致；修改后运行 L066_CatalogFingerprintOverflowTest。

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import org.jfzr.data.Database;

/**
 * Overflow-safe streaming SHA-256 catalog fingerprint guard replacing SQLite {@code SUM()}
 * aggregates in {@code P12ContentCatalogDao.computeShopCatalogFingerprint()}.
 */
public final class L066_CatalogFingerprintGuard {
  private static final String FINGERPRINT_PREFIX = "sha256:";
  private static final byte MARKER_PRESENT = 1;
  private static final byte MARKER_ABSENT = 0;

  private L066_CatalogFingerprintGuard() {}

  /** Computes a deterministic, overflow-safe SHA-256 catalog fingerprint from a {@link Database}. */
  public static String computeFingerprint(Database database) {
    if (database == null) {
      throw new IllegalArgumentException("database must not be null");
    }
    try (Connection connection = database.open()) {
      return computeFingerprint(connection);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to compute shop catalog fingerprint", failure);
    }
  }

  /** Computes a deterministic, overflow-safe SHA-256 catalog fingerprint on an open connection. */
  public static String computeFingerprint(Connection connection) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("connection must not be null");
    }
    MessageDigest digest = newSha256Digest();
    byte[] longBuf = new byte[8];
    hashContentShopTable(connection, digest, longBuf);
    hashContentPriceTable(connection, digest, longBuf);
    hashStockShopTable(connection, digest, longBuf);
    hashStockItemTable(connection, digest, longBuf);
    return FINGERPRINT_PREFIX + HexFormat.of().formatHex(digest.digest());
  }

  private static void hashContentShopTable(
      Connection connection, MessageDigest digest, byte[] longBuf) throws SQLException {
    updateTag(digest, "cs:");
    if (!tableExists(connection, "p12_content_shop_item")) {
      digest.update(MARKER_ABSENT);
      return;
    }
    digest.update(MARKER_PRESENT);
    String sql =
        "SELECT shop_entry_id, COALESCE(price, 0), COALESCE(stack_count, 0) "
            + "FROM p12_content_shop_item ORDER BY shop_entry_id ASC, rowid ASC";
    long rowCount = 0L;
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        updateString(digest, rows.getString(1), longBuf);
        updateLong(digest, rows.getLong(2), longBuf);
        updateLong(digest, rows.getLong(3), longBuf);
        rowCount++;
      }
    }
    updateLong(digest, rowCount, longBuf);
  }

  private static void hashContentPriceTable(
      Connection connection, MessageDigest digest, byte[] longBuf) throws SQLException {
    updateTag(digest, "cp:");
    if (!tableExists(connection, "p12_content_item_price")) {
      digest.update(MARKER_ABSENT);
      return;
    }
    digest.update(MARKER_PRESENT);
    String sql =
        "SELECT item_id, COALESCE(sell_price, 0), COALESCE(can_sell, 0) "
            + "FROM p12_content_item_price ORDER BY item_id ASC, rowid ASC";
    long rowCount = 0L;
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        updateString(digest, rows.getString(1), longBuf);
        updateLong(digest, rows.getLong(2), longBuf);
        digest.update(rows.getInt(3) != 0 ? (byte) 1 : (byte) 0);
        rowCount++;
      }
    }
    updateLong(digest, rowCount, longBuf);
  }

  private static void hashStockShopTable(
      Connection connection, MessageDigest digest, byte[] longBuf) throws SQLException {
    updateTag(digest, "ss:");
    if (!tableExists(connection, "SellItem") || !hasColumn(connection, "SellItem", "Price_Gold")) {
      digest.update(MARKER_ABSENT);
      return;
    }
    digest.update(MARKER_PRESENT);
    boolean hasRowId = hasColumn(connection, "SellItem", "row_id");
    boolean hasStack = hasColumn(connection, "SellItem", "OutputItemStackCount");
    String sql = buildStockShopSql(hasRowId, hasStack);
    long rowCount = 0L;
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        updateLong(digest, rows.getLong(1), longBuf);
        updateLong(digest, rows.getLong(2), longBuf);
        updateLong(digest, rows.getLong(3), longBuf);
        rowCount++;
      }
    }
    updateLong(digest, rowCount, longBuf);
  }

  private static void hashStockItemTable(
      Connection connection, MessageDigest digest, byte[] longBuf) throws SQLException {
    updateTag(digest, "si:");
    if (!tableExists(connection, "ItemInfo") || !hasColumn(connection, "ItemInfo", "SellPrice")) {
      digest.update(MARKER_ABSENT);
      return;
    }
    digest.update(MARKER_PRESENT);
    boolean hasRowId = hasColumn(connection, "ItemInfo", "row_id");
    boolean hasCanSell = hasColumn(connection, "ItemInfo", "CanSellTotheShop");
    String sql = buildStockItemSql(hasRowId, hasCanSell);
    long rowCount = 0L;
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        updateLong(digest, rows.getLong(1), longBuf);
        updateLong(digest, rows.getLong(2), longBuf);
        boolean sellable =
            !hasCanSell || L066_DualRouteShopParityGuard.isSellableFlag(rows.getString(3));
        digest.update(sellable ? (byte) 1 : (byte) 0);
        rowCount++;
      }
    }
    updateLong(digest, rowCount, longBuf);
  }

  private static String buildStockShopSql(boolean hasRowId, boolean hasStack) {
    String keyCol = hasRowId ? "COALESCE(row_id, rowid)" : "rowid";
    String stackExpr = hasStack ? "COALESCE(CAST(OutputItemStackCount AS INTEGER), 0)" : "0";
    String orderBy = hasRowId ? "row_id ASC, rowid ASC" : "rowid ASC";
    return "SELECT "
        + keyCol
        + ", COALESCE(CAST(Price_Gold AS INTEGER), 0), "
        + stackExpr
        + " FROM SellItem ORDER BY "
        + orderBy;
  }

  private static String buildStockItemSql(boolean hasRowId, boolean hasCanSell) {
    String keyCol = hasRowId ? "COALESCE(row_id, rowid)" : "rowid";
    String canSellExpr = hasCanSell ? "CanSellTotheShop" : "''";
    String orderBy = hasRowId ? "row_id ASC, rowid ASC" : "rowid ASC";
    return "SELECT "
        + keyCol
        + ", COALESCE(CAST(SellPrice AS INTEGER), 0), "
        + canSellExpr
        + " FROM ItemInfo ORDER BY "
        + orderBy;
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, tableName);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    String sql =
        switch (tableName) {
          case "SellItem" -> "PRAGMA table_info(SellItem)";
          case "ItemInfo" -> "PRAGMA table_info(ItemInfo)";
          default -> throw new IllegalArgumentException("Unsupported PRAGMA table: " + tableName);
        };
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static MessageDigest newSha256Digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 MessageDigest unavailable", failure);
    }
  }

  private static void updateTag(MessageDigest digest, String tag) {
    digest.update(tag.getBytes(StandardCharsets.UTF_8));
  }

  private static void updateString(MessageDigest digest, String value, byte[] longBuf) {
    if (value == null) {
      updateLong(digest, -1L, longBuf);
      return;
    }
    byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
    updateLong(digest, utf8.length, longBuf);
    digest.update(utf8);
  }

  private static void updateLong(MessageDigest digest, long value, byte[] buf) {
    buf[0] = (byte) (value >>> 56);
    buf[1] = (byte) (value >>> 48);
    buf[2] = (byte) (value >>> 40);
    buf[3] = (byte) (value >>> 32);
    buf[4] = (byte) (value >>> 24);
    buf[5] = (byte) (value >>> 16);
    buf[6] = (byte) (value >>> 8);
    buf[7] = (byte) value;
    digest.update(buf, 0, 8);
  }
}
