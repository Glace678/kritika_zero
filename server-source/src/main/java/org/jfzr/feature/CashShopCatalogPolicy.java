// 【模块职责】统一校验商城目录准入规则、计算有效价并原子扣减全服限量。
// 【上游入口与下游输出】供 CashShopStore、FeatureLedger 与 FeatureShopPurchases 复用，读写 cash_product、account_vip 与 cash_purchase_log。
// 【线程模型与不变量】所有 SQL 在调用方传入的事务连接内执行；非空时段或档期解析失败一律拒绝（fail-closed）。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动策略字段后需同时验证单机与原版双路径、会员限购及全服限量回滚。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.RoleProtocolDefaults;

final class CashShopCatalogPolicy {
  private static final DateTimeFormatter DATE_TIME_SEC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter DATE_TIME_MIN =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final DateTimeFormatter ISO_TIME_SEC = DateTimeFormatter.ofPattern("H:mm:ss");
  private static final DateTimeFormatter ISO_TIME_MIN = DateTimeFormatter.ofPattern("H:mm");

  private CashShopCatalogPolicy() {}

  record Offer(
      String productId,
      long itemRowId,
      String itemId,
      boolean membership,
      int units,
      int pricePoint,
      int discountPrice,
      int effectivePrice,
      int onShelf,
      int purchaseLimit,
      int accountMaxQuantity,
      int usableClass,
      int minLevel,
      int maxLevel,
      int productType,
      int isCashUsable,
      int purchaseInterval,
      String salePeriodStart,
      String salePeriodEnd,
      int limitProductCount,
      int soldCount,
      String limitWeek,
      String limitTime,
      int isBuyableVip,
      String memo,
      boolean allowBound) {}

  record CooldownResult(boolean allowed, long remainDays, boolean logUnavailable) {}

  static boolean withinLevelRange(int level, boolean hasLevelColumn, int minLevel, int maxLevel) {
    if (minLevel > 0 && (!hasLevelColumn || level < minLevel)) {
      return false;
    }
    if (maxLevel > 0 && (!hasLevelColumn || level > maxLevel)) {
      return false;
    }
    return true;
  }

  static boolean withinSalePeriodMicros(long salePeriodMicros, LocalDateTime now) {
    if (salePeriodMicros < 0L) {
      return false;
    }
    if (salePeriodMicros == 0L) {
      return true;
    }
    return salePeriodMicros >= RoleProtocolDefaults.micros(now);
  }

  static CooldownResult evaluatePurchaseCooldown(
      Connection connection,
      long accountId,
      int characterId,
      String productId,
      int purchaseIntervalDays,
      LocalDateTime now)
      throws SQLException {
    return evaluatePurchaseCooldown(
        connection, accountId, characterId, productId, purchaseIntervalDays, now, null);
  }

  static CooldownResult evaluatePurchaseCooldown(
      Connection connection,
      long accountId,
      int characterId,
      String productId,
      int purchaseIntervalDays,
      LocalDateTime now,
      Set<String> cachedLogColumns)
      throws SQLException {
    if (purchaseIntervalDays < 0) {
      return new CooldownResult(false, 0L, true);
    }
    if (purchaseIntervalDays == 0) {
      return new CooldownResult(true, 0L, false);
    }
    if (characterId <= 0 && accountId <= 0L) {
      return new CooldownResult(false, purchaseIntervalDays, false);
    }
    if (!TradeModels.tableExists(connection, "cash_purchase_log")) {
      return new CooldownResult(false, 0L, true);
    }
    Set<String> cols =
        cachedLogColumns != null ? cachedLogColumns : loadTableColumns(connection, "cash_purchase_log");
    String tsColumn = resolveLogTimestampColumn(cols);
    if (tsColumn == null) {
      return new CooldownResult(false, 0L, true);
    }
    LatestPurchaseTime latest =
        queryLatestPurchaseTime(connection, tsColumn, accountId, characterId, productId);
    if (latest.malformed()) {
      return new CooldownResult(false, purchaseIntervalDays, false);
    }
    LocalDateTime lastAt = latest.latestAt();
    if (lastAt == null) {
      return new CooldownResult(true, 0L, false);
    }
    LocalDateTime unlockAt = lastAt.plusDays(purchaseIntervalDays);
    if (!now.isBefore(unlockAt)) {
      return new CooldownResult(true, 0L, false);
    }
    long remainSeconds = Duration.between(now, unlockAt).getSeconds();
    long remainDays = Math.max(1L, (remainSeconds + 86_399L) / 86_400L);
    return new CooldownResult(false, remainDays, false);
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

  private record LatestPurchaseTime(LocalDateTime latestAt, boolean malformed) {}

  private static LatestPurchaseTime queryLatestPurchaseTime(
      Connection connection, String tsColumn, long accountId, int characterId, String productId)
      throws SQLException {
    String sql = buildLatestPurchaseSql(tsColumn, accountId, characterId);
    try (var statement = connection.prepareStatement(sql)) {
      bindLatestPurchaseParams(statement, accountId, characterId, productId);
      try (var rows = statement.executeQuery()) {
        return resolveLatestPurchaseTime(rows);
      }
    }
  }

  private static String buildLatestPurchaseSql(String tsColumn, long accountId, int characterId) {
    String ownerPredicate;
    if (characterId > 0 && accountId > 0L) {
      ownerPredicate = "(character_id = ? OR account_id = ?)";
    } else if (characterId > 0) {
      ownerPredicate = "character_id = ?";
    } else {
      ownerPredicate = "account_id = ?";
    }
    return "SELECT "
        + tsColumn
        + " FROM cash_purchase_log WHERE "
        + ownerPredicate
        + " AND product_id = ? AND result = 'OK'";
  }

  private static void bindLatestPurchaseParams(
      java.sql.PreparedStatement statement, long accountId, int characterId, String productId)
      throws SQLException {
    int idx = 1;
    if (characterId > 0) {
      statement.setInt(idx++, characterId);
    }
    if (accountId > 0L) {
      statement.setLong(idx++, accountId);
    }
    statement.setString(idx, productId);
  }

  private static LatestPurchaseTime resolveLatestPurchaseTime(java.sql.ResultSet rows)
      throws SQLException {
    LocalDateTime latest = null;
    while (rows.next()) {
      LocalDateTime parsed = parsePurchaseTimestamp(rows.getString(1));
      if (parsed == null) {
        return new LatestPurchaseTime(null, true);
      }
      if (latest == null || parsed.isAfter(latest)) {
        latest = parsed;
      }
    }
    return new LatestPurchaseTime(latest, false);
  }

  private static LocalDateTime parsePurchaseTimestamp(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String trimmed = raw.trim();
    if (isAllDigits(trimmed)) {
      try {
        long value = Long.parseLong(trimmed);
        Instant instant =
            value > 10_000_000_000L ? Instant.ofEpochMilli(value) : Instant.ofEpochSecond(value);
        return LocalDateTime.ofInstant(instant, DailyGrants.ZONE);
      } catch (RuntimeException invalid) {
        return null;
      }
    }
    LocalDateTime offsetTime = parseOffsetTimestamp(trimmed);
    if (offsetTime != null) {
      return offsetTime;
    }
    return parseBoundaryTime(trimmed, false);
  }

  private static LocalDateTime parseOffsetTimestamp(String value) {
    if (value.indexOf('T') < 0) {
      return null;
    }
    try {
      return OffsetDateTime.parse(value).atZoneSameInstant(DailyGrants.ZONE).toLocalDateTime();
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

  static boolean isValidIntPriceRange(long pricePoint, long discountPrice) {
    return pricePoint > 0L
        && pricePoint <= Integer.MAX_VALUE
        && discountPrice >= 0L
        && discountPrice <= Integer.MAX_VALUE;
  }

  static int effectivePrice(int pricePoint, int discountPrice) {
    return (int) resolveEffectivePrice(pricePoint, discountPrice);
  }

  static long resolveEffectivePrice(long pricePoint, long discountPrice) {
    if (pricePoint <= 0L || discountPrice < 0L || discountPrice > pricePoint) {
      return 0L;
    }
    return discountPrice > 0L ? discountPrice : pricePoint;
  }

  static Offer loadOffer(FeatureDb owner, Connection connection, String productId)
      throws SQLException {
    String soloColumn = owner.soloEnabled() ? "c.solo_offer" : "0 AS solo_offer";
    Set<String> cashCols = loadTableColumns(connection, "cash_product");
    String minLevelExpr = cashCols.contains("min_level") ? "COALESCE(cp.min_level, 0)" : "0";
    String maxLevelExpr = cashCols.contains("max_level") ? "COALESCE(cp.max_level, 0)" : "0";
    String sql =
        "SELECT c.item_row_id,c.item_id,c.category,c.item_count,c.price_point,c.discount_price,"
            + "c.on_shelf,c.purchase_limit,c.account_max_quantity,c.usable_class,c.product_type,"
            + "c.is_cash_usable,c.purchase_interval,c.sale_period_start,c.sale_period_end,"
            + "c.limit_product_count,c.sold_count,c.limit_week,c.limit_time,c.is_buyable_vip,"
            + "c.memo,"
            + soloColumn
            + ","
            + minLevelExpr
            + " AS min_level,"
            + maxLevelExpr
            + " AS max_level"
            + " FROM "
            + owner.catalog()
            + " c LEFT JOIN cash_product cp ON cp.product_id=c.product_id"
            + " WHERE c.product_id=?";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setString(1, productId);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long rawPrice = rows.getLong("price_point");
        long rawDiscount = rows.getLong("discount_price");
        boolean validPriceRange = isValidIntPriceRange(rawPrice, rawDiscount);
        int pricePoint = validPriceRange ? (int) rawPrice : 0;
        int discountPrice = validPriceRange ? (int) rawDiscount : 0;
        int effective = validPriceRange ? effectivePrice(pricePoint, discountPrice) : 0;
        return new Offer(
            productId,
            rows.getLong("item_row_id"),
            rows.getString("item_id"),
            "MEMBERSHIP".equalsIgnoreCase(rows.getString("category")),
            rows.getInt("item_count"),
            pricePoint,
            discountPrice,
            effective,
            rows.getInt("on_shelf"),
            rows.getInt("purchase_limit"),
            rows.getInt("account_max_quantity"),
            rows.getInt("usable_class"),
            rows.getInt("min_level"),
            rows.getInt("max_level"),
            rows.getInt("product_type"),
            rows.getInt("is_cash_usable"),
            rows.getInt("purchase_interval"),
            rows.getString("sale_period_start"),
            rows.getString("sale_period_end"),
            rows.getInt("limit_product_count"),
            rows.getInt("sold_count"),
            rows.getString("limit_week"),
            rows.getString("limit_time"),
            rows.getInt("is_buyable_vip"),
            rows.getString("memo"),
            rows.getInt("solo_offer") == 1);
      }
    }
  }

  static boolean isOfferAvailable(
      Connection connection, Offer offer, long accountId, int roleClass, LocalDateTime now)
      throws SQLException {
    return isOfferAvailable(connection, offer, accountId, 0L, roleClass, 0, false, now);
  }

  static boolean isOfferAvailable(
      Connection connection,
      Offer offer,
      long accountId,
      long characterId,
      int roleClass,
      int roleLevel,
      boolean checkLevel,
      LocalDateTime now)
      throws SQLException {
    if (offer == null || offer.onShelf() != 1 || offer.isCashUsable() != 1 || offer.effectivePrice() <= 0) {
      return false;
    }
    if (!offer.membership() && !isValidItemOffer(offer)) {
      return false;
    }
    if (offer.usableClass() != 0 && offer.usableClass() != roleClass) {
      return false;
    }
    if (checkLevel && !withinLevelRange(roleLevel, true, offer.minLevel(), offer.maxLevel())) {
      return false;
    }
    if (offer.purchaseInterval() != 0) {
      CooldownResult cooldown =
          evaluatePurchaseCooldown(
              connection,
              accountId,
              (int) characterId,
              offer.productId(),
              offer.purchaseInterval(),
              now);
      if (!cooldown.allowed()) {
        return false;
      }
    }
    if (!withinSalePeriod(offer.salePeriodStart(), offer.salePeriodEnd(), now)) {
      return false;
    }
    if (!withinLimitWeek(offer.limitWeek(), now.getDayOfWeek())) {
      return false;
    }
    if (!withinLimitTime(offer.limitTime(), now.toLocalTime())) {
      return false;
    }
    return offer.isBuyableVip() == 0 || hasActiveVip(connection, accountId, now);
  }

  static boolean isCatalogProductVisible(
      Connection connection,
      FeatureDb.Product product,
      long accountId,
      int roleClass,
      LocalDateTime now)
      throws SQLException {
    if (product == null
        || product.onShelf() != 1
        || product.isCashUsable() != 1
        || effectivePrice(product.price(), product.discountPrice()) <= 0) {
      return false;
    }
    if (product.usableClass() != 0 && product.usableClass() != roleClass) {
      return false;
    }
    if (product.purchaseInterval() < 0) {
      return false;
    }
    if (product.purchaseInterval() > 0) {
      if (accountId <= 0L) {
        return false;
      }
      CooldownResult cooldown =
          evaluatePurchaseCooldown(
              connection, accountId, 0, product.productId(), product.purchaseInterval(), now);
      if (!cooldown.allowed()) {
        return false;
      }
    }
    if (product.limitProductCount() < 0) {
      return false;
    }
    if (product.limitProductCount() > 0 && product.soldCount() >= product.limitProductCount()) {
      return false;
    }
    if (!withinSalePeriod(product.salePeriodStart(), product.salePeriodEnd(), now)
        || !withinLimitWeek(product.limitWeek(), now.getDayOfWeek())
        || !withinLimitTime(product.limitTime(), now.toLocalTime())) {
      return false;
    }
    return product.isBuyableVip() == 0
        || (accountId > 0L && hasActiveVip(connection, accountId, now));
  }

  private static boolean isValidItemOffer(Offer offer) {
    return offer.productType() == 1
        && offer.itemRowId() > 0
        && offer.units() >= 1
        && offer.units() <= 9999;
  }

  static boolean withinPurchaseLimits(
      Connection connection,
      long accountId,
      long characterId,
      String productId,
      int roleLimit,
      int accountLimit)
      throws SQLException {
    if (roleLimit < 0 || accountLimit < 0) {
      return false;
    }
    if (roleLimit == 0 && accountLimit == 0) {
      return true;
    }
    String sql =
        "SELECT (SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=? AND product_id=?"
            + " AND result='OK') AS role_count,(SELECT COUNT(*) FROM cash_purchase_log WHERE"
            + " account_id=? AND product_id=? AND result='OK') AS account_count";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      statement.setString(2, productId);
      statement.setLong(3, accountId);
      statement.setString(4, productId);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        if (roleLimit > 0 && rows.getInt("role_count") >= roleLimit) {
          return false;
        }
        return accountLimit <= 0 || rows.getInt("account_count") < accountLimit;
      }
    }
  }

  static boolean reserveGlobalStock(Connection connection, String productId) throws SQLException {
    String sql =
        "UPDATE cash_product SET sold_count = COALESCE(sold_count, 0) + 1"
            + " WHERE product_id = ?"
            + " AND (COALESCE(limit_product_count, 0) = 0"
            + " OR COALESCE(sold_count, 0) < limit_product_count)";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setString(1, productId);
      return statement.executeUpdate() == 1;
    }
  }

  static boolean hasActiveVip(
      Connection connection, long accountId, LocalDateTime now) throws SQLException {
    Set<String> cols = loadTableColumns(connection, "account_vip");
    boolean hasMembership = cols.contains("membership_expire");
    boolean hasNoble = cols.contains("noble_ticket_expire");
    if (!hasMembership && !hasNoble) {
      return false;
    }
    String membershipExpr = hasMembership ? "membership_expire" : "''";
    String nobleExpr = hasNoble ? "noble_ticket_expire" : "''";
    String sql =
        "SELECT " + membershipExpr + ", " + nobleExpr + " FROM account_vip WHERE account_id = ?";
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, accountId);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        return isUnexpired(rows.getString(1), now) || isUnexpired(rows.getString(2), now);
      }
    }
  }

  private static Set<String> loadTableColumns(Connection connection, String tableName)
      throws SQLException {
    Set<String> cols = new HashSet<>();
    try (var statement = connection.prepareStatement("PRAGMA table_info(" + tableName + ")");
        var rows = statement.executeQuery()) {
      while (rows.next()) {
        cols.add(rows.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  private static boolean isUnexpired(String raw, LocalDateTime now) {
    if (raw == null || raw.isBlank() || now == null) {
      return false;
    }
    try {
      LocalDateTime expiry = FeaturePackets.parseExpire(raw);
      return expiry != null && expiry.isAfter(now);
    } catch (DateTimeParseException invalidExpiry) {
      return false;
    }
  }

  static boolean withinSalePeriod(String startRaw, String endRaw, LocalDateTime now) {
    if (startRaw != null && !startRaw.isBlank()) {
      LocalDateTime start = parseBoundaryTime(startRaw, false);
      if (start == null || now.isBefore(start)) {
        return false;
      }
    }
    if (endRaw != null && !endRaw.isBlank()) {
      LocalDateTime end = parseBoundaryTime(endRaw, true);
      if (end == null || now.isAfter(end)) {
        return false;
      }
    }
    return true;
  }

  private static LocalDateTime parseBoundaryTime(String raw, boolean endOfDay) {
    String value = raw.trim();
    try {
      if (value.length() == 10) {
        LocalDate date = LocalDate.parse(value);
        return endOfDay ? date.atTime(23, 59, 59) : date.atStartOfDay();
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

  static boolean withinLimitWeek(String raw, DayOfWeek currentDay) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    EnumSet<DayOfWeek> allowed = EnumSet.noneOf(DayOfWeek.class);
    String[] tokens = raw.trim().split("[,;|/\\s]+");
    for (String token : tokens) {
      if (token.isEmpty() || !addDayToken(allowed, token)) {
        return false;
      }
    }
    return !allowed.isEmpty() && allowed.contains(currentDay);
  }

  private static boolean addDayToken(EnumSet<DayOfWeek> target, String token) {
    int dash = token.indexOf('-');
    if (dash < 0) {
      DayOfWeek day = parseDayOfWeek(token);
      if (day == null) {
        return false;
      }
      target.add(day);
      return true;
    }
    DayOfWeek start = parseDayOfWeek(token.substring(0, dash));
    DayOfWeek end = parseDayOfWeek(token.substring(dash + 1));
    if (start == null || end == null) {
      return false;
    }
    DayOfWeek cursor = start;
    target.add(cursor);
    while (cursor != end) {
      cursor = cursor.plus(1);
      target.add(cursor);
    }
    return true;
  }

  private static DayOfWeek parseDayOfWeek(String raw) {
    return switch (raw.trim().toUpperCase(Locale.ROOT)) {
      case "1", "MON", "MONDAY" -> DayOfWeek.MONDAY;
      case "2", "TUE", "TUES", "TUESDAY" -> DayOfWeek.TUESDAY;
      case "3", "WED", "WEDNESDAY" -> DayOfWeek.WEDNESDAY;
      case "4", "THU", "THUR", "THURS", "THURSDAY" -> DayOfWeek.THURSDAY;
      case "5", "FRI", "FRIDAY" -> DayOfWeek.FRIDAY;
      case "6", "SAT", "SATURDAY" -> DayOfWeek.SATURDAY;
      case "0", "7", "SUN", "SUNDAY" -> DayOfWeek.SUNDAY;
      default -> null;
    };
  }

  static boolean withinLimitTime(String raw, LocalTime currentTime) {
    if (raw == null || raw.isBlank()) {
      return true;
    }
    String[] windows = raw.trim().split("[,;]+");
    boolean matched = false;
    for (String window : windows) {
      String trimmed = window.trim();
      if (trimmed.isEmpty()) {
        return false;
      }
      Boolean hit = matchesTimeWindow(trimmed, currentTime);
      if (hit == null) {
        return false;
      }
      if (hit) {
        matched = true;
      }
    }
    return matched;
  }

  private static Boolean matchesTimeWindow(String window, LocalTime currentTime) {
    int sep = window.indexOf('-');
    if (sep < 0) {
      sep = window.indexOf('~');
    }
    if (sep <= 0 || sep >= window.length() - 1) {
      return null;
    }
    LocalTime start = parseClockTime(window.substring(0, sep));
    LocalTime end = parseClockTime(window.substring(sep + 1));
    if (start == null || end == null) {
      return null;
    }
    if (!start.isAfter(end)) {
      return !currentTime.isBefore(start) && !currentTime.isAfter(end);
    }
    return !currentTime.isBefore(start) || !currentTime.isAfter(end);
  }

  private static LocalTime parseClockTime(String raw) {
    String value = raw.trim();
    if ("24:00".equals(value) || "24:00:00".equals(value)) {
      return LocalTime.MAX;
    }
    try {
      return value.chars().filter(ch -> ch == ':').count() == 2
          ? LocalTime.parse(value, ISO_TIME_SEC)
          : LocalTime.parse(value, ISO_TIME_MIN);
    } catch (DateTimeParseException invalid) {
      return null;
    }
  }
}
