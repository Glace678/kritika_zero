// 【模块职责】优惠券购买（0xE700）事务内账号归属、目录策略、保存箱容量与全服限量原子扣减守卫胶囊。
// 【上游入口与下游输出】供 P12EntitlementTransactions.useDiscountCouponInTx 事务内调用，读写 cash_product、account、game_character、cash_purchase_log 与 character_cash_storage。
// 【线程模型与不变量】复用调用方 SQLite 写事务连接；任一策略越界、跨账号越权、容量超限或限量售罄均抛 BusinessRejectionException 触发整体回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】需与 CashShopCatalogPolicy 保持同口径，改动后执行 python3 server-source/build.py 与 L066_CouponCatalogPolicyFuzzTest。

package org.jfzr.redteam.guards;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.FeatureConfig;

/**
 * L066 优惠券目录策略守卫胶囊：在 {@code 0xE700} 结算事务内统一执行账号归属核验、
 * {@code CashShopCatalogPolicy} 同口径目录校验、{@code STORAGE_CAP} 容量上限与全服限量原子递增。
 */
public final class L066_CouponCatalogPolicyGuard {
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private static final String POLICY_CLASS = "org.jfzr.feature.CashShopCatalogPolicy";
  private static final int MAX_ITEM_UNITS = 9999;

  private static final Method RESOLVE_EFFECTIVE_PRICE =
      lookupPolicyMethod("resolveEffectivePrice", long.class, long.class);
  private static final Method WITHIN_LEVEL_RANGE =
      lookupPolicyMethod("withinLevelRange", int.class, boolean.class, int.class, int.class);
  private static final Method WITHIN_SALE_PERIOD =
      lookupPolicyMethod("withinSalePeriod", String.class, String.class, LocalDateTime.class);
  private static final Method WITHIN_LIMIT_WEEK =
      lookupPolicyMethod("withinLimitWeek", String.class, DayOfWeek.class);
  private static final Method WITHIN_LIMIT_TIME =
      lookupPolicyMethod("withinLimitTime", String.class, LocalTime.class);
  private static final Method HAS_ACTIVE_VIP =
      lookupPolicyMethod("hasActiveVip", Connection.class, long.class, LocalDateTime.class);
  private static final Method EVALUATE_COOLDOWN =
      lookupPolicyMethod(
          "evaluatePurchaseCooldown",
          Connection.class,
          long.class,
          int.class,
          String.class,
          int.class,
          LocalDateTime.class);
  private static final Method WITHIN_PURCHASE_LIMITS =
      lookupPolicyMethod(
          "withinPurchaseLimits",
          Connection.class,
          long.class,
          long.class,
          String.class,
          int.class,
          int.class);
  private static final Method COOLDOWN_ALLOWED = lookupRecordAccessor("CooldownResult", "allowed");
  private static final Method COOLDOWN_REMAIN_DAYS =
      lookupRecordAccessor("CooldownResult", "remainDays");
  private static final Method COOLDOWN_LOG_UNAVAILABLE =
      lookupRecordAccessor("CooldownResult", "logUnavailable");

  public record VerifiedCouponOffer(
      long accountId,
      long oidProduct,
      String productId,
      long itemRowId,
      String itemId,
      int itemCount,
      long effectivePrice,
      int purchaseLimit,
      int accountMaxQuantity,
      int purchaseInterval,
      int minLevel,
      int maxLevel,
      int productType,
      int limitProductCount,
      int soldCountAfter) {}

  private record BuyerSnapshot(
      long accountId, int classId, boolean hasClassColumn, int level, boolean hasLevelColumn) {}

  private record ProductSnapshot(
      long oidProduct, String productId, long itemRowId, String itemId, String category,
      int itemCount, long pricePoint, long discountPrice, int onShelf, int purchaseLimit,
      int accountMaxQuantity, int usableClass, int minLevel, int maxLevel, int productType,
      int isCashUsable, int purchaseInterval, String salePeriodStart, String salePeriodEnd,
      int limitProductCount, int soldCount, String limitWeek, String limitTime,
      int isBuyableVip, boolean hasSoldCount, boolean hasLimitProductCount) {}

  private L066_CouponCatalogPolicyGuard() {}

  public static VerifiedCouponOffer enforceAndReserveInTx(
      Connection connection, int characterId, long oidProduct, String expectedAccount)
      throws SQLException {
    return enforceAndReserveInTx(
        connection, characterId, oidProduct, expectedAccount, LocalDateTime.now(SERVER_ZONE));
  }

  public static VerifiedCouponOffer enforceAndReserveInTx(
      Connection connection,
      int characterId,
      long oidProduct,
      String expectedAccount,
      LocalDateTime now)
      throws SQLException {
    validateInputsAndTables(connection, characterId, oidProduct, now);
    BuyerSnapshot buyer = resolveBuyerInTx(connection, characterId);
    verifyExpectedAccountInTx(connection, buyer.accountId(), expectedAccount);
    ProductSnapshot product = loadProductByOidInTx(connection, oidProduct);
    long effectivePrice = validateProductCatalogRules(connection, buyer, product, now);
    enforceCooldownAndLimitsInTx(connection, buyer.accountId(), characterId, product, now);
    enforceStorageCapacityInTx(connection, characterId);
    int soldAfter = reserveGlobalStockInTx(connection, product);
    return new VerifiedCouponOffer(
        buyer.accountId(), product.oidProduct(), product.productId(), product.itemRowId(),
        product.itemId(), product.itemCount(), effectivePrice, product.purchaseLimit(),
        product.accountMaxQuantity(), product.purchaseInterval(), product.minLevel(),
        product.maxLevel(), product.productType(), product.limitProductCount(), soldAfter);
  }

  public static void verifyExpectedAccountInTx(
      Connection connection, long accountId, String expectedAccount) throws SQLException {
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

  private static void validateInputsAndTables(
      Connection connection, int characterId, long oidProduct, LocalDateTime now)
      throws SQLException {
    if (connection == null || characterId <= 0 || oidProduct <= 0L || now == null) {
      throw new BusinessRejectionException("Invalid coupon catalog policy arguments");
    }
    if (!TradeModels.tableExists(connection, "account")
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "cash_product")
        || !TradeModels.tableExists(connection, "character_cash_storage")) {
      throw new BusinessRejectionException("Economy tables unavailable for coupon policy");
    }
  }

  private static BuyerSnapshot resolveBuyerInTx(Connection connection, int characterId)
      throws SQLException {
    Set<String> cols = loadColumns(connection, "game_character");
    boolean hasClass = cols.contains("class_id");
    boolean hasLevel = cols.contains("level");
    String sql =
        "SELECT account_id, "
            + (hasClass ? "COALESCE(class_id, 0)" : "0") + ", "
            + (hasLevel ? "COALESCE(level, 0)" : "0")
            + " FROM game_character WHERE id = ?"
            + (cols.contains("delete_at") ? " AND delete_at IS NULL" : "")
            + " LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Character not found");
        }
        return new BuyerSnapshot(
            rows.getLong(1), rows.getInt(2), hasClass, rows.getInt(3), hasLevel);
      }
    }
  }

  private static ProductSnapshot loadProductByOidInTx(Connection connection, long oidProduct)
      throws SQLException {
    Set<String> cols = loadColumns(connection, "cash_product");
    if (!cols.contains("oid_product")) {
      throw new BusinessRejectionException("cash_product.oid_product column unavailable");
    }
    String sql = buildProductSelectSql(cols) + " FROM cash_product WHERE oid_product = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Discount coupon target product not found");
        }
        return readProductSnapshot(rows, oidProduct, cols);
      }
    }
  }

  private static String buildProductSelectSql(Set<String> cols) {
    return "SELECT "
        + colOr(cols, "product_id", "''") + ", "
        + colOr(cols, "item_row_id", "0") + ", "
        + colOr(cols, "item_id", "''") + ", "
        + colOr(cols, "category", "''") + ", "
        + colOr(cols, "item_count", "1") + ", "
        + colOr(cols, "price_point", "0") + ", "
        + colOr(cols, "discount_price", "0") + ", "
        + colOr(cols, "on_shelf", "0") + ", "
        + colOr(cols, "purchase_limit", "0") + ", "
        + colOr(cols, "account_max_quantity", "0") + ", "
        + colOr(cols, "usable_class", "0") + ", "
        + colOr(cols, "min_level", "0") + ", "
        + colOr(cols, "max_level", "0") + ", "
        + colOr(cols, "product_type", "1") + ", "
        + colOr(cols, "is_cash_usable", "0") + ", "
        + colOr(cols, "purchase_interval", "0") + ", "
        + colOr(cols, "sale_period_start", "''") + ", "
        + colOr(cols, "sale_period_end", "''") + ", "
        + colOr(cols, "limit_product_count", "0") + ", "
        + colOr(cols, "sold_count", "0") + ", "
        + colOr(cols, "limit_week", "''") + ", "
        + colOr(cols, "limit_time", "''") + ", "
        + colOr(cols, "is_buyable_vip", "0");
  }

  private static ProductSnapshot readProductSnapshot(
      ResultSet rows, long oidProduct, Set<String> cols) throws SQLException {
    return new ProductSnapshot(
        oidProduct, rows.getString(1), rows.getLong(2), rows.getString(3), rows.getString(4),
        rows.getInt(5), rows.getLong(6), rows.getLong(7), rows.getInt(8), rows.getInt(9),
        rows.getInt(10), rows.getInt(11), rows.getInt(12), rows.getInt(13), rows.getInt(14),
        rows.getInt(15), rows.getInt(16), rows.getString(17), rows.getString(18),
        rows.getInt(19), rows.getInt(20), rows.getString(21), rows.getString(22),
        rows.getInt(23), cols.contains("sold_count"), cols.contains("limit_product_count"));
  }

  private static long validateProductCatalogRules(
      Connection connection, BuyerSnapshot buyer, ProductSnapshot product, LocalDateTime now)
      throws SQLException {
    if (product.productId() == null || product.productId().isBlank()) {
      throw new BusinessRejectionException("Discount coupon target product_id blank");
    }
    long effectivePrice =
        ((Number) invokeStatic(RESOLVE_EFFECTIVE_PRICE, product.pricePoint(), product.discountPrice()))
            .longValue();
    if (product.onShelf() != 1 || product.isCashUsable() != 1 || effectivePrice <= 0L) {
      throw new BusinessRejectionException("Discount coupon target product unavailable");
    }
    if (!isValidItemOffer(product)) {
      throw new BusinessRejectionException("Discount coupon target is not a valid item offer");
    }
    if (product.usableClass() != 0
        && (!buyer.hasClassColumn() || buyer.classId() != product.usableClass())) {
      throw new BusinessRejectionException("Character class restriction mismatch");
    }
    if (!Boolean.TRUE.equals(
        invokeStatic(
            WITHIN_LEVEL_RANGE,
            buyer.level(),
            buyer.hasLevelColumn(),
            product.minLevel(),
            product.maxLevel()))) {
      throw new BusinessRejectionException("Character level restriction mismatch");
    }
    validateSaleWindowAndVip(connection, buyer.accountId(), product, now);
    return effectivePrice;
  }

  private static boolean isValidItemOffer(ProductSnapshot product) {
    if ("MEMBERSHIP".equalsIgnoreCase(product.category())) {
      return false;
    }
    return product.productType() == 1
        && product.itemRowId() > 0L
        && product.itemCount() >= 1
        && product.itemCount() <= MAX_ITEM_UNITS;
  }

  private static void validateSaleWindowAndVip(
      Connection connection, long accountId, ProductSnapshot product, LocalDateTime now)
      throws SQLException {
    if (!Boolean.TRUE.equals(
        invokeStatic(WITHIN_SALE_PERIOD, product.salePeriodStart(), product.salePeriodEnd(), now))) {
      throw new BusinessRejectionException("Outside product sale_period window");
    }
    if (!Boolean.TRUE.equals(
        invokeStatic(WITHIN_LIMIT_WEEK, product.limitWeek(), now.getDayOfWeek()))) {
      throw new BusinessRejectionException("Outside product limit_week window");
    }
    if (!Boolean.TRUE.equals(
        invokeStatic(WITHIN_LIMIT_TIME, product.limitTime(), now.toLocalTime()))) {
      throw new BusinessRejectionException("Outside product limit_time window");
    }
    if (product.isBuyableVip() != 0
        && !Boolean.TRUE.equals(invokeStaticSql(HAS_ACTIVE_VIP, connection, accountId, now))) {
      throw new BusinessRejectionException("VIP membership required for target product");
    }
  }

  private static void enforceCooldownAndLimitsInTx(
      Connection connection,
      long accountId,
      int characterId,
      ProductSnapshot product,
      LocalDateTime now)
      throws SQLException {
    if (product.purchaseInterval() != 0) {
      enforceCooldownInTx(connection, accountId, characterId, product, now);
    }
    if (product.purchaseLimit() < 0 || product.accountMaxQuantity() < 0) {
      throw new BusinessRejectionException("Invalid purchase limit configuration");
    }
    if (product.purchaseLimit() == 0 && product.accountMaxQuantity() == 0) {
      return;
    }
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      throw new BusinessRejectionException("Purchase log unavailable for purchase limits");
    }
    boolean allowed =
        Boolean.TRUE.equals(
            invokeStaticSql(
                WITHIN_PURCHASE_LIMITS,
                connection,
                accountId,
                (long) characterId,
                product.productId(),
                product.purchaseLimit(),
                product.accountMaxQuantity()));
    if (!allowed) {
      throw new BusinessRejectionException("Product purchase limit reached");
    }
  }

  private static void enforceCooldownInTx(
      Connection connection,
      long accountId,
      int characterId,
      ProductSnapshot product,
      LocalDateTime now)
      throws SQLException {
    Object result =
        invokeStaticSql(
            EVALUATE_COOLDOWN,
            connection,
            accountId,
            characterId,
            product.productId(),
            product.purchaseInterval(),
            now);
    if (!Boolean.TRUE.equals(invokeInstance(COOLDOWN_ALLOWED, result))) {
      boolean unavailable = Boolean.TRUE.equals(invokeInstance(COOLDOWN_LOG_UNAVAILABLE, result));
      long remainDays = ((Number) invokeInstance(COOLDOWN_REMAIN_DAYS, result)).longValue();
      throw new BusinessRejectionException(
          unavailable
              ? "Purchase log unavailable for cooldown"
              : "Purchase cooldown active (" + remainDays + "d)");
    }
  }

  private static void enforceStorageCapacityInTx(Connection connection, int characterId)
      throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM character_cash_storage WHERE character_id = ? AND status = 'STORED'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        int stored = rows.next() ? rows.getInt(1) : 0;
        if (stored >= FeatureConfig.STORAGE_CAP) {
          throw new BusinessRejectionException("Cash storage full");
        }
      }
    }
  }

  private static int reserveGlobalStockInTx(Connection connection, ProductSnapshot product)
      throws SQLException {
    if (product.limitProductCount() > 0 && !product.hasSoldCount()) {
      throw new BusinessRejectionException("Global stock tracking column unavailable");
    }
    if (!product.hasSoldCount()) {
      return product.soldCount();
    }
    String sql =
        product.hasLimitProductCount()
            ? "UPDATE cash_product SET sold_count = COALESCE(sold_count, 0) + 1"
                + " WHERE product_id = ?"
                + " AND (COALESCE(limit_product_count, 0) <= 0"
                + " OR COALESCE(sold_count, 0) < limit_product_count)"
            : "UPDATE cash_product SET sold_count = COALESCE(sold_count, 0) + 1"
                + " WHERE product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, product.productId());
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Discount coupon target product sold out");
      }
    }
    return product.soldCount() + 1;
  }

  private static String colOr(Set<String> cols, String name, String fallback) {
    return cols.contains(name) ? "COALESCE(" + name + ", " + fallback + ")" : fallback;
  }

  private static Set<String> loadColumns(Connection connection, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (PreparedStatement stmt = connection.prepareStatement("PRAGMA table_info(" + tableName + ")");
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        cols.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  private static Method lookupPolicyMethod(String name, Class<?>... parameterTypes) {
    try {
      Method method = Class.forName(POLICY_CLASS).getDeclaredMethod(name, parameterTypes);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static Method lookupRecordAccessor(String nestedSimpleName, String accessor) {
    try {
      Method method = Class.forName(POLICY_CLASS + "$" + nestedSimpleName).getDeclaredMethod(accessor);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static Object invokeStatic(Method method, Object... args) {
    try {
      return method.invoke(null, args);
    } catch (IllegalAccessException | InvocationTargetException e) {
      throw new IllegalStateException("CashShopCatalogPolicy invocation failed", e);
    }
  }

  private static Object invokeStaticSql(Method method, Object... args) throws SQLException {
    try {
      return method.invoke(null, args);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof SQLException sqlFailure) {
        throw sqlFailure;
      }
      throw new IllegalStateException("CashShopCatalogPolicy SQL invocation failed", e);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException("CashShopCatalogPolicy invocation failed", e);
    }
  }

  private static Object invokeInstance(Method method, Object target) {
    try {
      return method.invoke(target);
    } catch (IllegalAccessException | InvocationTargetException e) {
      throw new IllegalStateException("CashShopCatalogPolicy record accessor failed", e);
    }
  }
}
