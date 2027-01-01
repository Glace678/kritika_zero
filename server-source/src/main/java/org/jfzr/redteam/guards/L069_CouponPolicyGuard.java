// 【模块职责】折扣券核销（0xE700）策略校验、账号归属核验、保管箱容量检查与全服限量原子扣减守卫胶囊。
// 【上游入口与下游输出】供 P12EntitlementTransactions.useDiscountCouponInTx 与 settleAndDeliverDiscountCouponInTx 在单写事务内调用，复用 CashShopCatalogPolicy 读写 cash_product、cash_purchase_log、game_character、account 与 character_cash_storage。
// 【线程模型与不变量】所有方法无状态且仅在调用方持锁 SQLite 写事务连接内执行；缺列、超限、冷却、越级、跨账号、非法 SKU、保管箱满或售罄一律抛 BusinessRejectionException 回滚。
// 【安全修改指南】执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py 并运行 org.jfzr.redteam.fuzz.L069_CouponPolicyGuardTest 验证全矩阵。

package org.jfzr.redteam.guards;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.balance.SoloCatalogPolicy;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.FeatureDb;

public final class L069_CouponPolicyGuard {
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private static final String POLICY_CLASS = "org.jfzr.feature.CashShopCatalogPolicy";
  private static final String COOLDOWN_CLASS = POLICY_CLASS + "$CooldownResult";
  private static final int MAX_DELIVERABLE_ITEM_COUNT = 9999;
  private static final Set<String> NON_STORAGE_CATEGORIES =
      Set.of("MEMBERSHIP", "BATTLE_PASS", "CUSTOM_PACKAGE", "VIP", "ENTITLEMENT", "CONTRACT");

  private static final Method WITHIN_PURCHASE_LIMITS =
      lookupMethod(POLICY_CLASS, "withinPurchaseLimits",
          Connection.class, long.class, long.class, String.class, int.class, int.class);
  private static final Method EVALUATE_COOLDOWN =
      lookupMethod(POLICY_CLASS, "evaluatePurchaseCooldown",
          Connection.class, long.class, int.class, String.class, int.class, LocalDateTime.class);
  private static final Method WITHIN_LEVEL_RANGE =
      lookupMethod(POLICY_CLASS, "withinLevelRange",
          int.class, boolean.class, int.class, int.class);
  private static final Method RESERVE_GLOBAL_STOCK =
      lookupMethod(POLICY_CLASS, "reserveGlobalStock", Connection.class, String.class);
  private static final Method COOLDOWN_ALLOWED = lookupMethod(COOLDOWN_CLASS, "allowed");
  private static final Method COOLDOWN_REMAIN_DAYS = lookupMethod(COOLDOWN_CLASS, "remainDays");
  private static final Method COOLDOWN_LOG_UNAVAILABLE =
      lookupMethod(COOLDOWN_CLASS, "logUnavailable");

  public record VerifiedCouponContext(
      long accountId,
      int characterId,
      int classId,
      int level,
      String productId,
      long oidProduct,
      long itemRowId,
      String itemId,
      int itemCount,
      int limitProductCount,
      boolean hasSoldCount) {}

  private record BuyerRow(
      long accountId, int classId, boolean hasClassColumn, int level, boolean hasLevelColumn) {}

  private record CatalogRowPolicy(
      int minLevel, int maxLevel, int limitProductCount, int soldCount,
      boolean hasSoldCount, boolean hasLimitProductCount) {}

  private L069_CouponPolicyGuard() {}

  public static void verifySessionAccountOwnershipInTx(
      Connection connection, long accountId, String expectedAccount) throws SQLException {
    if (connection == null || accountId <= 0L) {
      throw new BusinessRejectionException("Invalid account ownership verification arguments");
    }
    if (expectedAccount == null || expectedAccount.isBlank()) {
      return;
    }
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT login FROM account WHERE id = ? LIMIT 1")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Buyer account not found");
        }
        if (!expectedAccount.equals(rows.getString(1))) {
          throw new BusinessRejectionException("Session account does not own character");
        }
      }
    }
  }

  public static VerifiedCouponContext validateCouponPurchaseInTx(
      Connection connection, int characterId, String expectedAccount, FeatureDb.Product product)
      throws SQLException {
    return validateCouponPurchaseInTx(
        connection, characterId, expectedAccount, product, LocalDateTime.now(SERVER_ZONE));
  }

  public static VerifiedCouponContext validateCouponPurchaseInTx(
      Connection connection,
      int characterId,
      String expectedAccount,
      FeatureDb.Product product,
      LocalDateTime now)
      throws SQLException {
    validateBaseArgs(connection, characterId, product, now);
    BuyerRow buyer = resolveBuyerInTx(connection, characterId);
    verifySessionAccountOwnershipInTx(connection, buyer.accountId(), expectedAccount);
    validateDeliverableProduct(product);
    validateBuyerClass(buyer, product);
    CatalogRowPolicy rowPolicy = loadCatalogRowPolicyById(connection, product.productId(), product.limitProductCount());
    validateBuyerLevel(buyer, rowPolicy);
    validatePurchaseLimitsInTx(connection, buyer.accountId(), characterId, product);
    validateCooldownInTx(connection, buyer.accountId(), characterId, product, now);
    validateGlobalStockReadable(rowPolicy);
    validateStorageCapacityInTx(connection, characterId, buyer.level());
    return new VerifiedCouponContext(
        buyer.accountId(), characterId, buyer.classId(), buyer.level(),
        product.productId(), product.oidProduct(), product.itemRowId(), product.itemId(),
        product.itemCount(), rowPolicy.limitProductCount(), rowPolicy.hasSoldCount());
  }

  public static long reserveStockAndRequireDeliverableItemRowIdInTx(
      Connection connection, int characterId, FeatureDb.Product product) throws SQLException {
    if (connection == null || characterId <= 0 || product == null) {
      throw new BusinessRejectionException("Invalid coupon delivery guard arguments");
    }
    validateDeliverableProduct(product);
    BuyerRow buyer = resolveBuyerInTx(connection, characterId);
    validateStorageCapacityInTx(connection, characterId, buyer.level());
    CatalogRowPolicy rowPolicy = loadCatalogRowPolicyById(connection, product.productId(), product.limitProductCount());
    reserveGlobalStockInTx(connection, product.productId(), rowPolicy);
    return product.itemRowId();
  }

  public static void reserveGlobalStockInTx(Connection connection, String productId)
      throws SQLException {
    if (connection == null || productId == null || productId.isBlank()) {
      throw new BusinessRejectionException("Invalid global stock reservation arguments");
    }
    reserveGlobalStockInTx(connection, productId, loadCatalogRowPolicyById(connection, productId, 0));
  }

  private static void reserveGlobalStockInTx(
      Connection connection, String productId, CatalogRowPolicy rowPolicy) throws SQLException {
    validateGlobalStockReadable(rowPolicy);
    if (!rowPolicy.hasSoldCount()) {
      return;
    }
    if (rowPolicy.hasLimitProductCount()) {
      if (!Boolean.TRUE.equals(invokeStaticSql(RESERVE_GLOBAL_STOCK, connection, productId))) {
        throw new BusinessRejectionException("Product sold out");
      }
      return;
    }
    String sql = "UPDATE cash_product SET sold_count = COALESCE(sold_count, 0) + 1 WHERE product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, productId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Product sold out");
      }
    }
  }

  private static void validateBaseArgs(
      Connection connection, int characterId, FeatureDb.Product product, LocalDateTime now) {
    if (connection == null || characterId <= 0 || product == null || now == null) {
      throw new BusinessRejectionException("Invalid coupon policy guard arguments");
    }
    if (product.productId() == null || product.productId().isBlank()) {
      throw new BusinessRejectionException("Coupon target product id missing");
    }
  }

  private static void validateDeliverableProduct(FeatureDb.Product product) {
    if (product.onShelf() != 1 || product.isCashUsable() != 1) {
      throw new BusinessRejectionException("Coupon target product unavailable");
    }
    String category = product.category() == null ? "" : product.category().trim().toUpperCase(Locale.ROOT);
    if (NON_STORAGE_CATEGORIES.contains(category)) {
      throw new BusinessRejectionException("Non-storage SKU cannot be purchased with coupon: " + category);
    }
    if (product.productType() != 1) {
      throw new BusinessRejectionException("Unsupported coupon product type: " + product.productType());
    }
    if (product.itemRowId() <= 0L) {
      throw new BusinessRejectionException("Coupon target SKU lacks valid item_row_id");
    }
    if (product.itemId() == null || product.itemId().isBlank()) {
      throw new BusinessRejectionException("Coupon target SKU lacks valid item_id");
    }
    if (product.itemCount() < 1 || product.itemCount() > MAX_DELIVERABLE_ITEM_COUNT) {
      throw new BusinessRejectionException("Invalid coupon target item_count: " + product.itemCount());
    }
  }

  private static void validateBuyerClass(BuyerRow buyer, FeatureDb.Product product) {
    if (product.usableClass() != 0
        && (!buyer.hasClassColumn() || buyer.classId() != product.usableClass())) {
      throw new BusinessRejectionException("Class restriction mismatch");
    }
  }

  private static void validateBuyerLevel(BuyerRow buyer, CatalogRowPolicy rowPolicy) {
    Object allowed = invokeStaticUnchecked(
        WITHIN_LEVEL_RANGE, buyer.level(), buyer.hasLevelColumn(), rowPolicy.minLevel(), rowPolicy.maxLevel());
    if (!Boolean.TRUE.equals(allowed)) {
      throw new BusinessRejectionException("Character level restriction mismatch");
    }
  }

  private static void validatePurchaseLimitsInTx(
      Connection connection, long accountId, int characterId, FeatureDb.Product product)
      throws SQLException {
    int roleLimit = product.limit();
    int accountLimit = product.accountMaxQuantity();
    if (roleLimit < 0 || accountLimit < 0) {
      throw new BusinessRejectionException("Invalid purchase limit configuration");
    }
    if (roleLimit == 0 && accountLimit == 0) {
      return;
    }
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      throw new BusinessRejectionException("Purchase log unavailable for purchase limits");
    }
    Object within = invokeStaticSql(
        WITHIN_PURCHASE_LIMITS, connection, accountId, (long) characterId, product.productId(),
        roleLimit, accountLimit);
    if (!Boolean.TRUE.equals(within)) {
      throw new BusinessRejectionException("Purchase limit reached");
    }
  }

  private static void validateCooldownInTx(
      Connection connection, long accountId, int characterId,
      FeatureDb.Product product, LocalDateTime now) throws SQLException {
    int intervalDays = product.purchaseInterval();
    if (intervalDays == 0) {
      return;
    }
    Object cooldown = invokeStaticSql(
        EVALUATE_COOLDOWN, connection, accountId, characterId, product.productId(), intervalDays, now);
    if (Boolean.TRUE.equals(invokeNoArg(COOLDOWN_ALLOWED, cooldown))) {
      return;
    }
    if (Boolean.TRUE.equals(invokeNoArg(COOLDOWN_LOG_UNAVAILABLE, cooldown))) {
      throw new BusinessRejectionException("Purchase log unavailable for cooldown");
    }
    long remainDays = ((Number) invokeNoArg(COOLDOWN_REMAIN_DAYS, cooldown)).longValue();
    throw new BusinessRejectionException("Purchase cooldown active (" + remainDays + "d)");
  }

  private static void validateGlobalStockReadable(CatalogRowPolicy rowPolicy) {
    if (rowPolicy.limitProductCount() < 0) {
      throw new BusinessRejectionException("Invalid global stock limit");
    }
    if (rowPolicy.limitProductCount() > 0 && !rowPolicy.hasSoldCount()) {
      throw new BusinessRejectionException("Global stock tracking column unavailable");
    }
    if (rowPolicy.limitProductCount() > 0 && rowPolicy.soldCount() >= rowPolicy.limitProductCount()) {
      throw new BusinessRejectionException("Product sold out");
    }
  }

  private static void validateStorageCapacityInTx(
      Connection connection, int characterId, int level) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_cash_storage")) {
      throw new BusinessRejectionException("Cash storage table unavailable");
    }
    String sql = "SELECT COUNT(*) FROM character_cash_storage WHERE character_id = ? AND status = 'STORED'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        int stored = rows.next() ? rows.getInt(1) : 0;
        int cap = SoloCatalogPolicy.storage(FeatureConfig.STORAGE_CAP, Math.max(1, level));
        if (stored >= cap) {
          throw new BusinessRejectionException("Cash storage full");
        }
      }
    }
  }

  private static BuyerRow resolveBuyerInTx(Connection connection, int characterId) throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      throw new BusinessRejectionException("Character table unavailable");
    }
    Set<String> cols = loadColumns(connection, "game_character");
    boolean hasClass = cols.contains("class_id");
    boolean hasLevel = cols.contains("level");
    String classExpr = hasClass ? "COALESCE(class_id, 0)" : "0";
    String levelExpr = hasLevel ? "COALESCE(level, 0)" : "0";
    String deleteFilter = cols.contains("delete_at") ? " AND delete_at IS NULL" : "";
    String sql = "SELECT account_id, " + classExpr + ", " + levelExpr
        + " FROM game_character WHERE id = ?" + deleteFilter;
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Character not found");
        }
        return new BuyerRow(rows.getLong(1), rows.getInt(2), hasClass, rows.getInt(3), hasLevel);
      }
    }
  }

  private static CatalogRowPolicy loadCatalogRowPolicyById(
      Connection connection, String productId, int fallbackLimit) throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_product")) {
      throw new BusinessRejectionException("Cash product catalog unavailable");
    }
    Set<String> cols = loadColumns(connection, "cash_product");
    String sql = "SELECT " + colOrZero(cols, "min_level") + ", " + colOrZero(cols, "max_level")
        + ", " + colOrZero(cols, "limit_product_count") + ", " + colOrZero(cols, "sold_count")
        + " FROM cash_product WHERE product_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Coupon target product not found in catalog");
        }
        boolean hasLimit = cols.contains("limit_product_count");
        int limitCount = hasLimit ? rows.getInt(3) : fallbackLimit;
        return new CatalogRowPolicy(
            rows.getInt(1), rows.getInt(2), limitCount, rows.getInt(4),
            cols.contains("sold_count"), hasLimit);
      }
    }
  }

  private static String colOrZero(Set<String> cols, String columnName) {
    return cols.contains(columnName) ? "COALESCE(" + columnName + ", 0)" : "0";
  }

  private static Set<String> loadColumns(Connection connection, String tableName) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement stmt = connection.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        cols.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  private static Method lookupMethod(String className, String name, Class<?>... parameterTypes) {
    try {
      Method method = Class.forName(className).getDeclaredMethod(name, parameterTypes);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static Object invokeNoArg(Method method, Object target) {
    try {
      return method.invoke(target);
    } catch (IllegalAccessException | InvocationTargetException e) {
      throw new IllegalStateException("CashShopCatalogPolicy accessor invocation failed", e);
    }
  }

  private static Object invokeStaticUnchecked(Method method, Object... args) {
    try {
      return method.invoke(null, args);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new IllegalStateException("CashShopCatalogPolicy invocation failed", e.getCause());
    } catch (IllegalAccessException e) {
      throw new IllegalStateException("CashShopCatalogPolicy invocation failed", e);
    }
  }

  private static Object invokeStaticSql(Method method, Object... args) throws SQLException {
    try {
      return method.invoke(null, args);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof SQLException sqlEx) {
        throw sqlEx;
      }
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw new IllegalStateException("CashShopCatalogPolicy SQL invocation failed", cause);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException("CashShopCatalogPolicy SQL invocation failed", e);
    }
  }
}
