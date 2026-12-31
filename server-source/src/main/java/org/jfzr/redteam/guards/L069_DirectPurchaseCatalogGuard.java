// 【模块职责】直购目录售卖窗口、上架状态、价格合法性与全服限量统一 fail-closed 守卫胶囊。
// 【上游入口与下游输出】供直购扣款事务（0x0040/0x2184/0x2263/0x4977/0xA2CB）前置校验，读写 direct_purchase_product 与 direct_purchase_relation。
// 【线程模型与不变量】在调用方已持锁的单写 SQLite 事务连接内执行；缺列、过期、下架、异常折扣或售罄一律抛 BusinessRejectionException 回滚。
// 【安全修改指南】执行 python3 server-source/build.py 并运行 L069_CashShopGachaExploitFuzzTest 与 7 项商城及安全定向回归验证。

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
import org.jfzr.feature.P12EconomyService;
import org.jfzr.protocol.RoleProtocolDefaults;

public final class L069_DirectPurchaseCatalogGuard {
  private static final ZoneId SERVER_ZONE = ZoneId.of("Asia/Shanghai");
  private static final String POLICY_CLASS = "org.jfzr.feature.CashShopCatalogPolicy";
  private static final Method RESOLVE_EFFECTIVE_PRICE =
      lookupPolicyMethod("resolveEffectivePrice", long.class, long.class);
  private static final Method WITHIN_SALE_PERIOD =
      lookupPolicyMethod("withinSalePeriod", String.class, String.class, LocalDateTime.class);
  private static final Method WITHIN_SALE_PERIOD_MICROS =
      lookupPolicyMethod("withinSalePeriodMicros", long.class, LocalDateTime.class);
  private static final Method WITHIN_LIMIT_WEEK =
      lookupPolicyMethod("withinLimitWeek", String.class, DayOfWeek.class);
  private static final Method WITHIN_LIMIT_TIME =
      lookupPolicyMethod("withinLimitTime", String.class, LocalTime.class);

  public record VerifiedDirectOffer(
      long oidProduct,
      long stockOwnerOid,
      String productId,
      long effectivePrice,
      boolean cashUsable,
      boolean goldUsable,
      boolean fromRelation,
      long salePeriodMicros,
      String salePeriodStart,
      String salePeriodEnd,
      int limitProductCount,
      int soldCount,
      boolean hasSoldCount,
      boolean hasLimitProductCount) {}

  private record RawDirectRow(
      long oidProduct,
      long stockOwnerOid,
      String rawProductId,
      long basePrice,
      long discountPrice,
      int enabled,
      boolean cashUsable,
      boolean goldUsable,
      boolean fromRelation,
      String salePeriodStart,
      String salePeriodEnd,
      long salePeriodMicros,
      String limitWeek,
      String limitTime,
      int limitProductCount,
      int soldCount,
      boolean hasSoldCount,
      boolean hasLimitProductCount) {}

  private L069_DirectPurchaseCatalogGuard() {}

  public static VerifiedDirectOffer verifyDirectOfferWindowAndStockInTx(
      Connection connection, int opcode, long oidProduct) throws SQLException {
    return verifyDirectOfferWindowAndStockInTx(
        connection, opcode, oidProduct, LocalDateTime.now(SERVER_ZONE), false);
  }

  public static VerifiedDirectOffer verifyDirectOfferWindowAndStockInTx(
      Connection connection, int opcode, long oidProduct, LocalDateTime now) throws SQLException {
    return verifyDirectOfferWindowAndStockInTx(connection, opcode, oidProduct, now, false);
  }

  public static VerifiedDirectOffer verifyDirectOfferWindowAndStockInTx(
      Connection connection,
      int opcode,
      long oidProduct,
      LocalDateTime now,
      boolean allowFreeFirstIntrusion)
      throws SQLException {
    if (connection == null || oidProduct <= 0L || now == null) {
      throw new BusinessRejectionException("Invalid direct purchase guard arguments");
    }
    if (!TradeModels.tableExists(connection, "direct_purchase_product")) {
      throw new BusinessRejectionException("Direct purchase catalog unavailable");
    }
    Set<String> cols = loadColumns(connection, "direct_purchase_product");
    RawDirectRow row = queryDirectRow(connection, oidProduct, cols);
    if (row == null && TradeModels.tableExists(connection, "direct_purchase_relation")) {
      row = queryRelationRow(connection, oidProduct, cols);
    }
    if (row == null) {
      throw new BusinessRejectionException("Direct product not found: " + oidProduct);
    }
    return validateRowFailClosed(row, opcode, now, allowFreeFirstIntrusion);
  }

  public static void consumeDirectGlobalStockInTx(
      Connection connection, VerifiedDirectOffer offer) throws SQLException {
    if (connection == null || offer == null) {
      throw new BusinessRejectionException("Invalid direct stock consumption request");
    }
    if (offer.limitProductCount() < 0) {
      throw new BusinessRejectionException("Invalid global stock limit");
    }
    if (offer.limitProductCount() > 0 && !offer.hasSoldCount()) {
      throw new BusinessRejectionException("Global stock tracking column unavailable");
    }
    if (!offer.hasSoldCount()) {
      return;
    }
    String sql = buildConsumeStockSql(offer.hasLimitProductCount());
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, offer.stockOwnerOid());
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Direct product sold out");
      }
    }
  }

  private static String buildConsumeStockSql(boolean hasLimitColumn) {
    if (hasLimitColumn) {
      return "UPDATE direct_purchase_product SET sold_count = COALESCE(sold_count, 0) + 1"
          + " WHERE oid_product = ? AND (COALESCE(limit_product_count, 0) <= 0"
          + " OR COALESCE(sold_count, 0) < limit_product_count)";
    }
    return "UPDATE direct_purchase_product SET sold_count = COALESCE(sold_count, 0) + 1"
        + " WHERE oid_product = ?";
  }

  private static RawDirectRow queryDirectRow(
      Connection connection, long oidProduct, Set<String> cols) throws SQLException {
    String sql =
        "SELECT "
            + colOrDefault(cols, "product_id", "''", "") + ", "
            + colOrDefault(cols, "price", "-1", "") + ", "
            + colOrDefault(cols, "discount_price", "0", "") + ", "
            + policyColumns(cols, "")
            + " FROM direct_purchase_product WHERE oid_product = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? readRawRow(rows, oidProduct, oidProduct, false, cols) : null;
      }
    }
  }

  private static RawDirectRow queryRelationRow(
      Connection connection, long oidProduct, Set<String> parentCols) throws SQLException {
    String sql =
        "SELECT r.product_id, r.price, COALESCE(r.discount_price, 0), "
            + policyColumns(parentCols, "p.") + ", p.oid_product"
            + " FROM direct_purchase_relation r"
            + " JOIN direct_purchase_product p ON p.oid_product = r.parent_oid_product"
            + " WHERE r.oid_product = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long parentOid = rows.getLong(14);
        return readRawRow(rows, oidProduct, parentOid, true, parentCols);
      }
    }
  }

  private static String policyColumns(Set<String> cols, String prefix) {
    return colOrDefault(cols, "enabled", "1", prefix) + ", "
        + colOrDefault(cols, "is_cash_usable", "0", prefix) + ", "
        + colOrDefault(cols, "is_gold_usable", "0", prefix) + ", "
        + colOrDefault(cols, "sale_period_start", "''", prefix) + ", "
        + colOrDefault(cols, "sale_period_end", "''", prefix) + ", "
        + colOrDefault(cols, "sale_period_micros", "0", prefix) + ", "
        + colOrDefault(cols, "limit_week", "''", prefix) + ", "
        + colOrDefault(cols, "limit_time", "''", prefix) + ", "
        + colOrDefault(cols, "limit_product_count", "0", prefix) + ", "
        + colOrDefault(cols, "sold_count", "0", prefix);
  }

  private static RawDirectRow readRawRow(
      ResultSet rows, long oidProduct, long stockOwnerOid, boolean fromRelation, Set<String> cols)
      throws SQLException {
    return new RawDirectRow(
        oidProduct,
        stockOwnerOid,
        rows.getString(1),
        rows.getLong(2),
        rows.getLong(3),
        rows.getInt(4),
        rows.getInt(5) == 1,
        rows.getInt(6) == 1,
        fromRelation,
        rows.getString(7),
        rows.getString(8),
        rows.getLong(9),
        rows.getString(10),
        rows.getString(11),
        rows.getInt(12),
        rows.getInt(13),
        cols.contains("sold_count"),
        cols.contains("limit_product_count"));
  }

  private static VerifiedDirectOffer validateRowFailClosed(
      RawDirectRow row, int opcode, LocalDateTime now, boolean allowFreeFirstIntrusion) {
    if (row.enabled() != 1) {
      throw new BusinessRejectionException("Direct product disabled");
    }
    validateCurrency(row, opcode);
    long effectivePrice = resolveEffectivePriceFailClosed(row, opcode, allowFreeFirstIntrusion);
    validateSaleWindow(row, now);
    validateGlobalStock(row);
    String productId = normalizeProductId(row.rawProductId(), row.oidProduct(), opcode);
    return new VerifiedDirectOffer(
        row.oidProduct(),
        row.stockOwnerOid(),
        productId,
        effectivePrice,
        row.cashUsable(),
        row.goldUsable(),
        row.fromRelation(),
        row.salePeriodMicros(),
        row.salePeriodStart(),
        row.salePeriodEnd(),
        row.limitProductCount(),
        row.soldCount(),
        row.hasSoldCount(),
        row.hasLimitProductCount());
  }

  private static void validateCurrency(RawDirectRow row, int opcode) {
    if (opcode == P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION && !row.cashUsable()) {
      throw new BusinessRejectionException("Intrusion renewal requires cash-usable product");
    }
    if (!row.cashUsable() && !row.goldUsable()) {
      throw new BusinessRejectionException("Direct product has no usable currency");
    }
  }

  private static long resolveEffectivePriceFailClosed(
      RawDirectRow row, int opcode, boolean allowFreeFirstIntrusion) {
    boolean freeIntrusion =
        allowFreeFirstIntrusion
            && opcode == P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION
            && row.basePrice() == 0L
            && row.discountPrice() == 0L;
    if (freeIntrusion) {
      return 0L;
    }
    long effective = invokeResolveEffectivePrice(row.basePrice(), row.discountPrice());
    if (effective <= 0L) {
      throw new BusinessRejectionException("Invalid direct product price or discount");
    }
    return effective;
  }

  private static void validateSaleWindow(RawDirectRow row, LocalDateTime now) {
    long micros = row.salePeriodMicros();
    long nowMicros = RoleProtocolDefaults.micros(now);
    boolean microsExpired = micros < 0L || (micros > 0L && micros <= nowMicros);
    if (microsExpired || !invokeWithinSalePeriodMicros(micros, now)) {
      throw new BusinessRejectionException("Outside direct sale_period_micros window");
    }
    if (!invokeWithinSalePeriod(row.salePeriodStart(), row.salePeriodEnd(), now)) {
      throw new BusinessRejectionException("Outside direct sale_period window");
    }
    if (!invokeWithinLimitWeek(row.limitWeek(), now.getDayOfWeek())) {
      throw new BusinessRejectionException("Outside direct limit_week window");
    }
    if (!invokeWithinLimitTime(row.limitTime(), now.toLocalTime())) {
      throw new BusinessRejectionException("Outside direct limit_time window");
    }
  }

  private static void validateGlobalStock(RawDirectRow row) {
    if (row.limitProductCount() < 0) {
      throw new BusinessRejectionException("Invalid global stock limit");
    }
    if (row.limitProductCount() > 0 && !row.hasSoldCount()) {
      throw new BusinessRejectionException("Global stock tracking column unavailable");
    }
    if (row.limitProductCount() > 0 && row.soldCount() >= row.limitProductCount()) {
      throw new BusinessRejectionException("Direct product sold out");
    }
  }

  private static String normalizeProductId(String rawId, long oidProduct, int opcode) {
    if (rawId != null && !rawId.isBlank() && !"#direct#".equals(rawId)) {
      return rawId;
    }
    if (opcode == P12EconomyService.OP_CASHSHOP_PERIOD_PKG) {
      return "period_package:" + oidProduct;
    }
    return "direct_" + oidProduct;
  }

  private static String colOrDefault(
      Set<String> cols, String name, String fallback, String prefix) {
    if (cols.contains(name)) {
      return "COALESCE(" + prefix + name + ", " + fallback + ")";
    }
    return fallback;
  }

  private static Set<String> loadColumns(Connection connection, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    String sql = "PRAGMA table_info(" + tableName + ")";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      while (rows.next()) {
        cols.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  private static Method lookupPolicyMethod(String name, Class<?>... parameterTypes) {
    try {
      Class<?> policy = Class.forName(POLICY_CLASS);
      Method method = policy.getDeclaredMethod(name, parameterTypes);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static long invokeResolveEffectivePrice(long pricePoint, long discountPrice) {
    Object result = invokeStatic(RESOLVE_EFFECTIVE_PRICE, pricePoint, discountPrice);
    return ((Number) result).longValue();
  }

  private static boolean invokeWithinSalePeriodMicros(long salePeriodMicros, LocalDateTime now) {
    Object result = invokeStatic(WITHIN_SALE_PERIOD_MICROS, salePeriodMicros, now);
    return Boolean.TRUE.equals(result);
  }

  private static boolean invokeWithinSalePeriod(String start, String end, LocalDateTime now) {
    Object result = invokeStatic(WITHIN_SALE_PERIOD, start, end, now);
    return Boolean.TRUE.equals(result);
  }

  private static boolean invokeWithinLimitWeek(String limitWeek, DayOfWeek dayOfWeek) {
    Object result = invokeStatic(WITHIN_LIMIT_WEEK, limitWeek, dayOfWeek);
    return Boolean.TRUE.equals(result);
  }

  private static boolean invokeWithinLimitTime(String limitTime, LocalTime localTime) {
    Object result = invokeStatic(WITHIN_LIMIT_TIME, limitTime, localTime);
    return Boolean.TRUE.equals(result);
  }

  private static Object invokeStatic(Method method, Object... args) {
    try {
      return method.invoke(null, args);
    } catch (IllegalAccessException | InvocationTargetException e) {
      throw new IllegalStateException("CashShopCatalogPolicy invocation failed", e);
    }
  }
}
