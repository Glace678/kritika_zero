// 【模块职责】对直购目录 SKU 执行 fail-closed 全量约束校验（启用态、折扣边界、档期、等级、限购与全服库存）。
// 【上游入口与下游输出】供 P12EntitlementCatalogGuard 在单写事务内一行接线调用，只读 direct_purchase_product 与 cash_purchase_log。
// 【线程模型与不变量】在调用方已加锁的 SQLite 事务连接内执行；下架、过期、负折扣、越级或超限购一律抛出 BusinessRejectionException。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.redteam.fuzz.L069_CashShopGachaExploitFuzzTest_PR1416。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.RoleProtocolDefaults;

/** Plug-and-play fail-closed validator for direct_purchase_product catalog entries. */
public final class L069_DirectPurchaseCatalogGuard_PR1416 {
  private static final DateTimeFormatter DATE_TIME_SEC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter DATE_TIME_MIN =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

  public record DirectSkuAssessment(
      long oidProduct, String productId, long effectivePrice, int remainingGlobalStock) {}

  private record RawDirectRow(
      String productId,
      long basePrice,
      long discountPrice,
      int enabled,
      int cashUsable,
      int goldUsable,
      int minLevel,
      int maxLevel,
      String saleStart,
      String saleEnd,
      long saleMicros,
      int purchaseLimit,
      int accountMaxQty,
      int limitProductCount,
      int soldCount) {}

  private L069_DirectPurchaseCatalogGuard_PR1416() {}

  /** Fail-closed effective price resolver: rejects zero/negative price or out-of-range discount. */
  public static long resolveSafeDirectEffectivePrice(long basePrice, long discountPrice) {
    if (basePrice <= 0L || discountPrice < 0L || discountPrice > basePrice) {
      throw new BusinessRejectionException(
          "Invalid direct SKU price/discount: base=" + basePrice + " discount=" + discountPrice);
    }
    return discountPrice > 0L ? discountPrice : basePrice;
  }

  /**
   * Validates enabled flag, price/discount integrity, sale period (string + micros), character
   * level, purchase limits, and global stock for a direct_purchase_product SKU.
   */
  public static DirectSkuAssessment validateDirectSkuInTx(
      Connection connection, long accountId, int characterId, long oidProduct, LocalDateTime now)
      throws SQLException {
    if (connection == null || oidProduct <= 0L || now == null) {
      throw new BusinessRejectionException("Invalid direct SKU validation arguments");
    }
    if (!TradeModels.tableExists(connection, "direct_purchase_product")) {
      throw new BusinessRejectionException("direct_purchase_product table unavailable");
    }
    Set<String> cols = loadColumns(connection, "direct_purchase_product");
    RawDirectRow row = loadDirectRow(connection, cols, oidProduct);
    if (row.enabled() != 1) {
      throw new BusinessRejectionException("Direct SKU is disabled/delisted: " + oidProduct);
    }
    if (row.cashUsable() != 1 && row.goldUsable() != 1) {
      throw new BusinessRejectionException("Direct SKU has no usable currency: " + oidProduct);
    }
    long effectivePrice = resolveSafeDirectEffectivePrice(row.basePrice(), row.discountPrice());
    validateSalePeriod(row, now);
    validateCharacterLevel(connection, characterId, row.minLevel(), row.maxLevel());
    validateLimits(connection, accountId, characterId, row.productId(), row.purchaseLimit(), row.accountMaxQty());
    int remainingStock = validateGlobalStock(row, cols.contains("sold_count"));
    return new DirectSkuAssessment(oidProduct, row.productId(), effectivePrice, remainingStock);
  }

  private static RawDirectRow loadDirectRow(Connection connection, Set<String> cols, long oidProduct)
      throws SQLException {
    String sql =
        "SELECT "
            + colExpr(cols, "product_id", "''") + ", "
            + colExpr(cols, "price", "0") + ", "
            + colExpr(cols, "discount_price", "0") + ", "
            + colExpr(cols, "enabled", "1") + ", "
            + colExpr(cols, "is_cash_usable", "0") + ", "
            + colExpr(cols, "is_gold_usable", "0") + ", "
            + colExpr(cols, "min_level", "0") + ", "
            + colExpr(cols, "max_level", "0") + ", "
            + colExpr(cols, "sale_period_start", "''") + ", "
            + colExpr(cols, "sale_period_end", "''") + ", "
            + colExpr(cols, "sale_period_micros", "0") + ", "
            + colExpr(cols, "purchase_limit", "0") + ", "
            + colExpr(cols, "account_max_quantity", "0") + ", "
            + colExpr(cols, "limit_product_count", "0") + ", "
            + colExpr(cols, "sold_count", "0")
            + " FROM direct_purchase_product WHERE oid_product = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Direct SKU not found: " + oidProduct);
        }
        String rawPid = rs.getString(1);
        String pid = (rawPid == null || rawPid.isBlank() || "#direct#".equals(rawPid))
            ? "direct_" + oidProduct : rawPid;
        return new RawDirectRow(
            pid, rs.getLong(2), rs.getLong(3), rs.getInt(4), rs.getInt(5), rs.getInt(6),
            rs.getInt(7), rs.getInt(8), rs.getString(9), rs.getString(10), rs.getLong(11),
            rs.getInt(12), rs.getInt(13), rs.getInt(14), rs.getInt(15));
      }
    }
  }

  private static void validateSalePeriod(RawDirectRow row, LocalDateTime now) {
    if (row.saleMicros() < 0L) {
      throw new BusinessRejectionException("Negative sale_period_micros");
    }
    if (row.saleMicros() > 0L && row.saleMicros() < RoleProtocolDefaults.micros(now)) {
      throw new BusinessRejectionException("Direct SKU expired by sale_period_micros");
    }
    if (row.saleStart() != null && !row.saleStart().isBlank()) {
      LocalDateTime start = parseBoundary(row.saleStart(), false);
      if (start == null || now.isBefore(start)) {
        throw new BusinessRejectionException("Direct SKU not yet on sale");
      }
    }
    if (row.saleEnd() != null && !row.saleEnd().isBlank()) {
      LocalDateTime end = parseBoundary(row.saleEnd(), true);
      if (end == null || now.isAfter(end)) {
        throw new BusinessRejectionException("Direct SKU sale period expired");
      }
    }
  }

  private static void validateCharacterLevel(
      Connection connection, int characterId, int minLevel, int maxLevel) throws SQLException {
    if (minLevel <= 0 && maxLevel <= 0) {
      return;
    }
    if (characterId <= 0 || !TradeModels.tableExists(connection, "game_character")) {
      throw new BusinessRejectionException("Character level unavailable for direct SKU check");
    }
    int level = readCharacterLevel(connection, characterId);
    if (minLevel > 0 && level < minLevel) {
      throw new BusinessRejectionException("Character level below min_level");
    }
    if (maxLevel > 0 && level > maxLevel) {
      throw new BusinessRejectionException("Character level exceeds max_level");
    }
  }

  private static int readCharacterLevel(Connection connection, int characterId) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT COALESCE(level, 0) FROM game_character WHERE id = ?")) {
      stmt.setInt(1, characterId);
      try (ResultSet rs = stmt.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Character not found for direct SKU level check");
        }
        return rs.getInt(1);
      }
    }
  }

  private static void validateLimits(
      Connection connection, long accountId, int characterId, String productId,
      int charLimit, int accountLimit) throws SQLException {
    if (charLimit <= 0 && accountLimit <= 0) {
      return;
    }
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      throw new BusinessRejectionException("Purchase log unavailable for direct SKU limit check");
    }
    if (charLimit > 0 && countPurchases(connection, "character_id", characterId, productId) >= charLimit) {
      throw new BusinessRejectionException("Direct SKU character purchase limit reached");
    }
    if (accountLimit > 0 && countPurchases(connection, "account_id", accountId, productId) >= accountLimit) {
      throw new BusinessRejectionException("Direct SKU account purchase limit reached");
    }
  }

  private static int countPurchases(
      Connection connection, String ownerColumn, long ownerId, String productId) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM cash_purchase_log WHERE " + ownerColumn
            + " = ? AND product_id = ? AND result = 'OK'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setString(2, productId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int validateGlobalStock(RawDirectRow row, boolean hasSoldCount) {
    if (row.limitProductCount() < 0) {
      throw new BusinessRejectionException("Invalid negative limit_product_count");
    }
    if (row.limitProductCount() == 0) {
      return Integer.MAX_VALUE;
    }
    if (!hasSoldCount || row.soldCount() >= row.limitProductCount()) {
      throw new BusinessRejectionException("Direct SKU global stock exhausted");
    }
    return row.limitProductCount() - row.soldCount();
  }

  private static LocalDateTime parseBoundary(String raw, boolean endOfDay) {
    String trimmed = raw.trim();
    try {
      if (trimmed.length() == 10) {
        LocalDate date = LocalDate.parse(trimmed);
        return endOfDay ? date.atTime(23, 59, 59) : date.atStartOfDay();
      }
      if (trimmed.indexOf('T') >= 0) {
        return LocalDateTime.parse(trimmed);
      }
      if (trimmed.length() == 16) {
        return LocalDateTime.parse(trimmed, DATE_TIME_MIN);
      }
      return LocalDateTime.parse(trimmed, DATE_TIME_SEC);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static String colExpr(Set<String> cols, String col, String fallback) {
    return cols.contains(col) ? "COALESCE(" + col + ", " + fallback + ")" : fallback;
  }

  private static Set<String> loadColumns(Connection connection, String tableName) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement stmt = connection.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rs = stmt.executeQuery()) {
      while (rs.next()) {
        cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }
}
