// 【模块职责】在线模式商城角色等级门槛加载、character_id=0 冷却隔离与统一准入校验守卫胶囊（L066）。
// 【上游入口与下游输出】供 FeatureLedger.validatePurchase 与 CashShopCatalogPolicy.queryLatestPurchaseTimestamp 解冻后单行挂载，读写只读查询 game_character/cash_product/cash_purchase_log。
// 【线程模型与不变量】无状态纯工具类，复用调用方 SQLite 事务连接；characterId<=0 时仅按 account_id 计算冷却，等级与冷却解析异常一律 fail-closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改等级边界或冷却隔离规则后须执行 server-source/build.py 并运行 L066_OnlineCashShopPolicyFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.economy.TradeModels;

/**
 * Online cash shop policy guard (L066): loads role {@code (class_id, level)} with legacy schema
 * fallback, isolates {@code character_id <= 0} purchase cooldown queries to {@code account_id}, and
 * provides a unified policy validation entry point for {@code FeatureLedger.validatePurchase}.
 */
public final class L066_OnlineCashShopPolicyGuard {
  private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");
  private static final DateTimeFormatter DATE_TIME_SEC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter DATE_TIME_MIN =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

  private L066_OnlineCashShopPolicyGuard() {}

  public record RoleIdentity(int classId, int level, boolean hasLevelColumn) {}

  public record CooldownDecision(boolean allowed, long remainDays, boolean logUnavailable) {}

  public record OfferPolicy(
      String productId,
      boolean membership,
      int onShelf,
      int isCashUsable,
      int effectivePrice,
      int productType,
      long itemRowId,
      int units,
      int usableClass,
      int minLevel,
      int maxLevel,
      int purchaseInterval) {}

  public record PolicyCheckResult(
      boolean allowed,
      String code,
      String reason,
      int roleClass,
      int roleLevel,
      boolean checkLevel,
      long cooldownRemainDays) {}

  /**
   * Loads {@code (class_id, level)} for {@code (accountId, characterId)} from {@code
   * game_character}. Gracefully degrades to {@code (class_id, 0, hasLevelColumn=false)} if a legacy
   * table lacks the {@code level} column.
   */
  public static RoleIdentity loadRoleClassAndLevel(
      Connection connection, long accountId, long characterId) throws SQLException {
    if (connection == null || accountId <= 0L || characterId <= 0L) {
      return null;
    }
    if (!TradeModels.tableExists(connection, "game_character")) {
      return null;
    }
    Set<String> columns = loadTableColumns(connection, "game_character");
    if (!columns.contains("class_id")) {
      return null;
    }
    boolean hasLevel = columns.contains("level");
    String sql =
        hasLevel
            ? "SELECT class_id, level FROM game_character WHERE id = ? AND account_id = ?"
            : "SELECT class_id FROM game_character WHERE id = ? AND account_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setLong(2, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        int classId = rows.getInt(1);
        int level = hasLevel ? rows.getInt(2) : 0;
        return new RoleIdentity(classId, level, hasLevel);
      }
    }
  }

  /**
   * Evaluates whether {@code roleLevel} satisfies {@code [minLevel, maxLevel]}. When {@code
   * minLevel == 0 && maxLevel == 0}, all valid roles pass even on legacy tables without {@code
   * level}.
   */
  public static boolean withinLevelRange(
      int roleLevel, boolean hasLevelColumn, int minLevel, int maxLevel) {
    if (minLevel > 0 && (!hasLevelColumn || roleLevel < minLevel)) {
      return false;
    }
    if (maxLevel > 0 && (!hasLevelColumn || roleLevel > maxLevel)) {
      return false;
    }
    return true;
  }

  /**
   * Evaluates purchase cooldown safely: when {@code characterId > 0}, matches {@code (character_id
   * = ? OR account_id = ?)}; when {@code characterId <= 0} (e.g. {@code 0x16C3} unselected
   * character membership), matches strictly {@code account_id = ?} to prevent {@code
   * character_id = 0} cross-account cooldown pollution.
   */
  public static CooldownDecision evaluateCooldownSafe(
      Connection connection,
      long accountId,
      long characterId,
      String productId,
      int purchaseInterval,
      LocalDateTime now)
      throws SQLException {
    if (purchaseInterval < 0) {
      return new CooldownDecision(false, 0L, true);
    }
    if (purchaseInterval == 0) {
      return new CooldownDecision(true, 0L, false);
    }
    if (connection == null
        || accountId <= 0L
        || productId == null
        || productId.isBlank()
        || now == null) {
      return new CooldownDecision(false, 0L, true);
    }
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return new CooldownDecision(false, 0L, true);
    }
    String tsColumn = resolveLogTimestampColumn(loadTableColumns(connection, "cash_purchase_log"));
    if (tsColumn == null) {
      return new CooldownDecision(false, 0L, true);
    }
    String rawLastAt =
        queryLatestPurchaseTimestampSafe(connection, tsColumn, accountId, characterId, productId);
    if (rawLastAt == null) {
      return new CooldownDecision(true, 0L, false);
    }
    return computeCooldownWindow(rawLastAt, purchaseInterval, now);
  }

  /**
   * Unified online purchase policy check for {@code FeatureLedger.validatePurchase}. Preserves
   * {@code !offer.membership() || characterId > 0} semantics, enforces role level bounds when
   * {@code characterId > 0}, and evaluates cooldown without {@code character_id = 0} cross-account
   * pollution.
   */
  public static PolicyCheckResult validateOnlineOfferPolicy(
      Connection connection,
      long accountId,
      long characterId,
      OfferPolicy offer,
      LocalDateTime now)
      throws SQLException {
    if (offer == null) {
      return reject("NO_PRODUCT", "商品不存在", 0, 0, false, 0L);
    }
    if (offer.onShelf() != 1) {
      return reject("OFF_SHELF", "商品已下架", 0, 0, false, 0L);
    }
    if (offer.isCashUsable() != 1 || offer.effectivePrice() <= 0 || !isValidOfferShape(offer)) {
      return reject("UNAVAILABLE", "商品不可用", 0, 0, false, 0L);
    }
    boolean requireRole = !offer.membership() || characterId > 0L;
    int roleClass = 0;
    int roleLevel = 0;
    boolean hasLevelColumn = false;
    if (requireRole) {
      RoleIdentity role = loadRoleClassAndLevel(connection, accountId, characterId);
      if (role == null) {
        return reject("UNAVAILABLE", "角色不可用", 0, 0, false, 0L);
      }
      roleClass = role.classId();
      roleLevel = role.level();
      hasLevelColumn = role.hasLevelColumn();
    }
    boolean checkLevel = characterId > 0L;
    return checkClassLevelAndCooldown(
        connection, accountId, characterId, offer, roleClass, roleLevel, hasLevelColumn, checkLevel, now);
  }

  /**
   * Loads an {@link OfferPolicy} from {@code cash_product} by {@code productId} and validates it
   * via {@link #validateOnlineOfferPolicy}.
   */
  public static PolicyCheckResult validateOnlineProductById(
      Connection connection,
      long accountId,
      long characterId,
      String productId,
      LocalDateTime now)
      throws SQLException {
    OfferPolicy offer = loadOfferPolicy(connection, productId);
    return validateOnlineOfferPolicy(connection, accountId, characterId, offer, now);
  }

  private static PolicyCheckResult checkClassLevelAndCooldown(
      Connection connection,
      long accountId,
      long characterId,
      OfferPolicy offer,
      int roleClass,
      int roleLevel,
      boolean hasLevelColumn,
      boolean checkLevel,
      LocalDateTime now)
      throws SQLException {
    if (offer.usableClass() != 0 && offer.usableClass() != roleClass) {
      return reject("UNAVAILABLE", "职业不符", roleClass, roleLevel, checkLevel, 0L);
    }
    if (checkLevel && !withinLevelRange(roleLevel, hasLevelColumn, offer.minLevel(), offer.maxLevel())) {
      return reject("LEVEL_LIMIT", "角色等级不满足购买条件", roleClass, roleLevel, true, 0L);
    }
    if (offer.purchaseInterval() != 0) {
      CooldownDecision cooldown =
          evaluateCooldownSafe(
              connection, accountId, characterId, offer.productId(), offer.purchaseInterval(), now);
      if (!cooldown.allowed()) {
        return reject(
            "COOLDOWN",
            "商品处于购买冷却期",
            roleClass,
            roleLevel,
            checkLevel,
            cooldown.remainDays());
      }
    }
    return new PolicyCheckResult(true, "OK", "允许购买", roleClass, roleLevel, checkLevel, 0L);
  }

  private static OfferPolicy loadOfferPolicy(Connection connection, String productId)
      throws SQLException {
    if (connection == null || productId == null || productId.isBlank()) {
      return null;
    }
    if (!TradeModels.tableExists(connection, "cash_product")) {
      return null;
    }
    Set<String> cols = loadTableColumns(connection, "cash_product");
    String minLevelExpr = cols.contains("min_level") ? "COALESCE(min_level, 0)" : "0";
    String maxLevelExpr = cols.contains("max_level") ? "COALESCE(max_level, 0)" : "0";
    String sql =
        "SELECT item_row_id, category, item_count, price_point, discount_price, on_shelf,"
            + " usable_class, product_type, is_cash_usable, purchase_interval, "
            + minLevelExpr
            + " AS min_level, "
            + maxLevelExpr
            + " AS max_level FROM cash_product WHERE product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return mapOfferPolicy(productId, rows);
      }
    }
  }

  private static OfferPolicy mapOfferPolicy(String productId, ResultSet rows) throws SQLException {
    int pricePoint = rows.getInt("price_point");
    int discountPrice = rows.getInt("discount_price");
    int effectivePrice = resolveEffectivePrice(pricePoint, discountPrice);
    boolean membership = "MEMBERSHIP".equalsIgnoreCase(rows.getString("category"));
    return new OfferPolicy(
        productId,
        membership,
        rows.getInt("on_shelf"),
        rows.getInt("is_cash_usable"),
        effectivePrice,
        rows.getInt("product_type"),
        rows.getLong("item_row_id"),
        rows.getInt("item_count"),
        rows.getInt("usable_class"),
        rows.getInt("min_level"),
        rows.getInt("max_level"),
        rows.getInt("purchase_interval"));
  }

  private static int resolveEffectivePrice(int pricePoint, int discountPrice) {
    if (pricePoint <= 0 || discountPrice < 0 || discountPrice > pricePoint) {
      return 0;
    }
    return discountPrice > 0 ? discountPrice : pricePoint;
  }

  private static boolean isValidOfferShape(OfferPolicy offer) {
    if (offer.membership()) {
      return true;
    }
    return offer.productType() == 1
        && offer.itemRowId() > 0L
        && offer.units() >= 1
        && offer.units() <= 9999;
  }

  private static PolicyCheckResult reject(
      String code,
      String reason,
      int roleClass,
      int roleLevel,
      boolean checkLevel,
      long cooldownRemainDays) {
    return new PolicyCheckResult(
        false, code, reason, roleClass, roleLevel, checkLevel, cooldownRemainDays);
  }

  private static String queryLatestPurchaseTimestampSafe(
      Connection connection,
      String tsColumn,
      long accountId,
      long characterId,
      String productId)
      throws SQLException {
    if (characterId > 0L) {
      String sql =
          "SELECT " + tsColumn + " FROM cash_purchase_log"
              + " WHERE (character_id = ? OR account_id = ?) AND product_id = ? AND result = 'OK'"
              + " ORDER BY " + tsColumn + " DESC, rowid DESC LIMIT 1";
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
        "SELECT " + tsColumn + " FROM cash_purchase_log"
            + " WHERE account_id = ? AND product_id = ? AND result = 'OK'"
            + " ORDER BY " + tsColumn + " DESC, rowid DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setString(2, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  private static CooldownDecision computeCooldownWindow(
      String rawLastAt, int purchaseInterval, LocalDateTime now) {
    LocalDateTime lastAt = parsePurchaseTimestamp(rawLastAt);
    if (lastAt == null) {
      return new CooldownDecision(false, purchaseInterval, false);
    }
    LocalDateTime unlockAt = lastAt.plusDays(purchaseInterval);
    if (!now.isBefore(unlockAt)) {
      return new CooldownDecision(true, 0L, false);
    }
    long remainSeconds = Duration.between(now, unlockAt).getSeconds();
    long remainDays = Math.max(1L, (remainSeconds + 86_399L) / 86_400L);
    return new CooldownDecision(false, remainDays, false);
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
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String trimmed = raw.trim();
    if (isAllDigits(trimmed)) {
      return parseEpochTimestamp(trimmed);
    }
    LocalDateTime offsetTime = parseOffsetTimestamp(trimmed);
    if (offsetTime != null) {
      return offsetTime;
    }
    return parseBoundaryTime(trimmed);
  }

  private static LocalDateTime parseEpochTimestamp(String digits) {
    try {
      long value = Long.parseLong(digits);
      Instant instant =
          value > 10_000_000_000L ? Instant.ofEpochMilli(value) : Instant.ofEpochSecond(value);
      return LocalDateTime.ofInstant(instant, BUSINESS_ZONE);
    } catch (RuntimeException invalid) {
      return null;
    }
  }

  private static LocalDateTime parseOffsetTimestamp(String value) {
    if (value.indexOf('T') < 0) {
      return null;
    }
    try {
      return OffsetDateTime.parse(value).atZoneSameInstant(BUSINESS_ZONE).toLocalDateTime();
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static LocalDateTime parseBoundaryTime(String value) {
    try {
      if (value.length() == 10) {
        return LocalDate.parse(value).atStartOfDay();
      }
      if (value.indexOf('T') >= 0) {
        return LocalDateTime.parse(value);
      }
      if (value.length() == 16) {
        return LocalDateTime.parse(value, DATE_TIME_MIN);
      }
      return LocalDateTime.parse(value, DATE_TIME_SEC);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }

  private static boolean isAllDigits(String text) {
    if (text.isEmpty()) {
      return false;
    }
    for (int i = 0; i < text.length(); i++) {
      if (!Character.isDigit(text.charAt(i))) {
        return false;
      }
    }
    return true;
  }
}
