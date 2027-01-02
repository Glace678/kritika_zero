// 【模块职责】封装商城账本（FeatureLedger）购买策略校验、角色等级读取、上海时区时间戳与冷却隔离查询守卫。
// 【上游入口与下游输出】供 FeatureLedger 与 CashShopCatalogPolicy 1 行接线，读写 cash_product、game_character 与 cash_purchase_log。
// 【线程模型与不变量】在调用方已持锁的 SQLite 事务连接内执行；role>0 强制校验真实等级，role<=0 仅按 account_id 隔离冷却且放行合法选角前会员续费。
// 【安全修改指南】执行 python3 server-source/build.py 并运行 org.jfzr.redteam.fuzz.L069_FeatureLedgerPolicyFuzzTest 验证。

package org.jfzr.redteam.guards;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.economy.TradeModels;

/**
 * Red-team L069 guard capsule restoring level enforcement, Asia/Shanghai purchase timestamps,
 * and character_id=0 cross-account cooldown isolation for FeatureLedger purchases.
 */
public final class L069_FeatureLedgerPolicyGuard {
  public static final ZoneId SHANGHAI_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter PURCHASE_TS_SEC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final Set<String> ALLOWED_TS_COLUMNS = Set.of("at", "created_at", "purchased_at");
  private static final String POLICY_CLASS = "org.jfzr.feature.CashShopCatalogPolicy";
  private static final Method WITHIN_SALE_PERIOD =
      lookupPolicyMethod("withinSalePeriod", String.class, String.class, LocalDateTime.class);
  private static final Method WITHIN_LIMIT_WEEK =
      lookupPolicyMethod("withinLimitWeek", String.class, DayOfWeek.class);
  private static final Method WITHIN_LIMIT_TIME =
      lookupPolicyMethod("withinLimitTime", String.class, LocalTime.class);
  private static final Method HAS_ACTIVE_VIP =
      lookupPolicyMethod("hasActiveVip", Connection.class, long.class, LocalDateTime.class);
  private static final Method PARSE_PURCHASE_TS =
      lookupPolicyMethod("parsePurchaseTimestamp", String.class);

  public record CooldownDecision(boolean allowed, long remainDays, boolean logUnavailable) {}

  public record RoleProfile(int classId, int level) {}

  private record OfferRow(
      String productId,
      long itemRowId,
      boolean membership,
      int units,
      int effectivePrice,
      int onShelf,
      int usableClass,
      int minLevel,
      int maxLevel,
      int productType,
      int isCashUsable,
      int purchaseInterval,
      String salePeriodStart,
      String salePeriodEnd,
      String limitWeek,
      String limitTime,
      int isBuyableVip) {}

  private L069_FeatureLedgerPolicyGuard() {}

  public static LocalDateTime nowShanghai() {
    return ZonedDateTime.now(SHANGHAI_ZONE).toLocalDateTime();
  }

  public static String formatShanghaiPurchaseTimestamp() {
    return formatShanghaiPurchaseTimestamp(nowShanghai());
  }

  public static String formatShanghaiPurchaseTimestamp(LocalDateTime now) {
    LocalDateTime effective = now != null ? now : nowShanghai();
    return effective.format(PURCHASE_TS_SEC);
  }

  public static String queryLatestPurchaseTimestampIsolated(
      Connection connection, String tsColumn, long accountId, long characterId, String productId)
      throws SQLException {
    if (connection == null || productId == null || productId.isBlank()) {
      throw new IllegalArgumentException("Connection and productId are required");
    }
    String safeCol = sanitizeTimestampColumn(tsColumn);
    if (characterId > 0L) {
      String sql =
          "SELECT " + safeCol + " FROM cash_purchase_log"
              + " WHERE (character_id = ? OR account_id = ?) AND product_id = ? AND result = 'OK'"
              + " ORDER BY " + safeCol + " DESC, rowid DESC LIMIT 1";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setLong(1, characterId);
        stmt.setLong(2, accountId);
        stmt.setString(3, productId);
        try (ResultSet rows = stmt.executeQuery()) {
          return rows.next() ? rows.getString(1) : null;
        }
      }
    }
    String sql =
        "SELECT " + safeCol + " FROM cash_purchase_log"
            + " WHERE account_id = ? AND product_id = ? AND result = 'OK'"
            + " ORDER BY " + safeCol + " DESC, rowid DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setString(2, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  public static void recordPurchaseWithShanghaiAt(
      Connection connection,
      long accountId,
      long role,
      String productId,
      int price,
      int cashAfter,
      LocalDateTime now)
      throws SQLException {
    if (connection == null || productId == null || productId.isBlank()) {
      throw new IllegalArgumentException("Connection and productId are required");
    }
    String shanghaiAt = formatShanghaiPurchaseTimestamp(now);
    String insertSql =
        "INSERT INTO cash_purchase_log("
            + "account_id,character_id,product_id,price_point,cash_point_after,result,at)"
            + " VALUES(?,?,?,?,?,'OK',?)";
    try (PreparedStatement stmt = connection.prepareStatement(insertSql)) {
      stmt.setLong(1, accountId);
      stmt.setLong(2, role);
      stmt.setString(3, productId);
      stmt.setInt(4, price);
      stmt.setInt(5, cashAfter);
      stmt.setString(6, shanghaiAt);
      if (stmt.executeUpdate() != 1) {
        throw new SQLException("Purchase log insert did not affect exactly one row");
      }
    }
    verifyRecordedPurchase(connection, accountId, role, productId, price, cashAfter, shanghaiAt);
  }

  public static CooldownDecision evaluatePurchaseCooldownIsolated(
      Connection connection,
      long accountId,
      long characterId,
      String productId,
      int purchaseIntervalDays,
      LocalDateTime now)
      throws SQLException {
    if (purchaseIntervalDays < 0 || connection == null || now == null) {
      return new CooldownDecision(false, 0L, true);
    }
    if (purchaseIntervalDays == 0) {
      return new CooldownDecision(true, 0L, false);
    }
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return new CooldownDecision(false, 0L, true);
    }
    String tsColumn = resolveLogTimestampColumn(loadTableColumns(connection, "cash_purchase_log"));
    if (tsColumn == null) {
      return new CooldownDecision(false, 0L, true);
    }
    String rawLastAt =
        queryLatestPurchaseTimestampIsolated(connection, tsColumn, accountId, characterId, productId);
    if (rawLastAt == null) {
      return new CooldownDecision(true, 0L, false);
    }
    LocalDateTime lastAt = parsePurchaseTimestamp(rawLastAt);
    if (lastAt == null) {
      return new CooldownDecision(false, purchaseIntervalDays, false);
    }
    LocalDateTime unlockAt = lastAt.plusDays(purchaseIntervalDays);
    if (!now.isBefore(unlockAt)) {
      return new CooldownDecision(true, 0L, false);
    }
    long remainSeconds = Duration.between(now, unlockAt).getSeconds();
    long remainDays = Math.max(1L, (remainSeconds + 86_399L) / 86_400L);
    return new CooldownDecision(false, remainDays, false);
  }

  public static RoleProfile loadRoleProfile(Connection connection, long accountId, long role)
      throws SQLException {
    if (connection == null || accountId <= 0L || role <= 0L) {
      return null;
    }
    Set<String> cols = loadTableColumns(connection, "game_character");
    String levelExpr = cols.contains("level") ? "COALESCE(level, 0)" : "0";
    String sql =
        "SELECT COALESCE(class_id, 0), " + levelExpr
            + " FROM game_character WHERE id = ? AND account_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, role);
      stmt.setLong(2, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? new RoleProfile(rows.getInt(1), rows.getInt(2)) : null;
      }
    }
  }

  public static boolean validateRoleLevelAndPolicy(
      Connection connection,
      String productId,
      long accountId,
      long role,
      int roleClass,
      LocalDateTime now)
      throws SQLException {
    if (connection == null || productId == null || productId.isBlank() || accountId <= 0L) {
      return false;
    }
    LocalDateTime checkNow = now != null ? now : nowShanghai();
    OfferRow offer = loadOfferRow(connection, productId);
    if (offer == null || !isBasicOfferValid(offer)) {
      return false;
    }
    if (!validateRoleAndLevel(connection, offer, accountId, role, roleClass)) {
      return false;
    }
    if (offer.purchaseInterval() != 0) {
      CooldownDecision cooldown =
          evaluatePurchaseCooldownIsolated(
              connection, accountId, role, productId, offer.purchaseInterval(), checkNow);
      if (!cooldown.allowed()) {
        return false;
      }
    }
    return validateScheduleAndVip(connection, offer, accountId, checkNow);
  }

  private static boolean isBasicOfferValid(OfferRow offer) {
    if (offer.onShelf() != 1 || offer.isCashUsable() != 1 || offer.effectivePrice() <= 0) {
      return false;
    }
    if (offer.membership()) {
      return true;
    }
    return offer.productType() == 1
        && offer.itemRowId() > 0L
        && offer.units() >= 1
        && offer.units() <= 9999;
  }

  private static boolean validateRoleAndLevel(
      Connection connection, OfferRow offer, long accountId, long role, int roleClass)
      throws SQLException {
    if (role <= 0L) {
      if (!offer.membership()) {
        return false;
      }
      return offer.usableClass() == 0 || offer.usableClass() == roleClass;
    }
    RoleProfile profile = loadRoleProfile(connection, accountId, role);
    if (profile == null) {
      return false;
    }
    if (offer.usableClass() != 0 && offer.usableClass() != profile.classId()) {
      return false;
    }
    if (offer.minLevel() > 0 && profile.level() < offer.minLevel()) {
      return false;
    }
    return offer.maxLevel() <= 0 || profile.level() <= offer.maxLevel();
  }

  private static boolean validateScheduleAndVip(
      Connection connection, OfferRow offer, long accountId, LocalDateTime now)
      throws SQLException {
    if (!invokeBoolean(WITHIN_SALE_PERIOD, offer.salePeriodStart(), offer.salePeriodEnd(), now)) {
      return false;
    }
    if (!invokeBoolean(WITHIN_LIMIT_WEEK, offer.limitWeek(), now.getDayOfWeek())) {
      return false;
    }
    if (!invokeBoolean(WITHIN_LIMIT_TIME, offer.limitTime(), now.toLocalTime())) {
      return false;
    }
    return offer.isBuyableVip() == 0
        || invokeBooleanSql(HAS_ACTIVE_VIP, connection, accountId, now);
  }

  private static OfferRow loadOfferRow(Connection connection, String productId)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "cash_product")) {
      return null;
    }
    Set<String> cols = loadTableColumns(connection, "cash_product");
    String minLevelExpr = cols.contains("min_level") ? "COALESCE(min_level, 0)" : "0";
    String maxLevelExpr = cols.contains("max_level") ? "COALESCE(max_level, 0)" : "0";
    String sql =
        "SELECT item_row_id,category,item_count,price_point,discount_price,on_shelf,"
            + "usable_class,product_type,is_cash_usable,purchase_interval,sale_period_start,"
            + "sale_period_end,limit_week,limit_time,is_buyable_vip,"
            + minLevelExpr + " AS min_level," + maxLevelExpr + " AS max_level"
            + " FROM cash_product WHERE product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        int pricePoint = rows.getInt("price_point");
        int discountPrice = rows.getInt("discount_price");
        return new OfferRow(
            productId,
            rows.getLong("item_row_id"),
            "MEMBERSHIP".equalsIgnoreCase(rows.getString("category")),
            rows.getInt("item_count"),
            resolveEffectivePrice(pricePoint, discountPrice),
            rows.getInt("on_shelf"),
            rows.getInt("usable_class"),
            rows.getInt("min_level"),
            rows.getInt("max_level"),
            rows.getInt("product_type"),
            rows.getInt("is_cash_usable"),
            rows.getInt("purchase_interval"),
            rows.getString("sale_period_start"),
            rows.getString("sale_period_end"),
            rows.getString("limit_week"),
            rows.getString("limit_time"),
            rows.getInt("is_buyable_vip"));
      }
    }
  }

  private static int resolveEffectivePrice(int pricePoint, int discountPrice) {
    if (pricePoint <= 0 || discountPrice < 0 || discountPrice > pricePoint) {
      return 0;
    }
    return discountPrice > 0 ? discountPrice : pricePoint;
  }

  private static void verifyRecordedPurchase(
      Connection connection,
      long accountId,
      long role,
      String productId,
      int price,
      int cashAfter,
      String shanghaiAt)
      throws SQLException {
    String sql =
        "SELECT 1 FROM cash_purchase_log WHERE rowid = last_insert_rowid()"
            + " AND account_id = ? AND character_id = ? AND product_id = ?"
            + " AND price_point = ? AND cash_point_after = ? AND result = 'OK' AND at = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setLong(2, role);
      stmt.setString(3, productId);
      stmt.setInt(4, price);
      stmt.setInt(5, cashAfter);
      stmt.setString(6, shanghaiAt);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Recorded purchase row differs from expected Shanghai receipt");
        }
      }
    }
  }

  private static String sanitizeTimestampColumn(String tsColumn) {
    if (tsColumn == null) {
      throw new IllegalArgumentException("Timestamp column is required");
    }
    String normalized = tsColumn.trim().toLowerCase(Locale.ROOT);
    if (!ALLOWED_TS_COLUMNS.contains(normalized)) {
      throw new IllegalArgumentException("Unsupported purchase log timestamp column: " + tsColumn);
    }
    return normalized;
  }

  private static String resolveLogTimestampColumn(Set<String> cols) {
    if (cols.contains("at")) {
      return "at";
    }
    if (cols.contains("created_at")) {
      return "created_at";
    }
    if (cols.contains("purchased_at")) {
      return "purchased_at";
    }
    return null;
  }

  private static Set<String> loadTableColumns(Connection connection, String tableName)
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

  private static LocalDateTime parsePurchaseTimestamp(String raw) {
    try {
      return (LocalDateTime) PARSE_PURCHASE_TS.invoke(null, raw);
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("CashShopCatalogPolicy timestamp delegation failed", failure);
    }
  }

  private static Method lookupPolicyMethod(String name, Class<?>... parameterTypes) {
    try {
      Class<?> policyClass = Class.forName(POLICY_CLASS);
      Method method = policyClass.getDeclaredMethod(name, parameterTypes);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  private static boolean invokeBoolean(Method method, Object... args) {
    try {
      return Boolean.TRUE.equals(method.invoke(null, args));
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("CashShopCatalogPolicy delegation failed", failure);
    }
  }

  private static boolean invokeBooleanSql(Method method, Object... args) throws SQLException {
    try {
      return Boolean.TRUE.equals(method.invoke(null, args));
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof SQLException sqlEx) {
        throw sqlEx;
      }
      throw new IllegalStateException("CashShopCatalogPolicy SQL delegation failed", wrapped.getCause());
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("CashShopCatalogPolicy SQL delegation failed", failure);
    }
  }
}
