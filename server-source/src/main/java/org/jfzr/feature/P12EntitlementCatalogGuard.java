// 【模块职责】按 opcode 白名单查询商城权益商品并校验职业、VIP、档期、限购与防重约束。
// 【上游入口与下游输出】由 P12EntitlementTransactions 在单写事务内调用，返回已校验的 CatalogOffer。
// 【线程模型与不变量】仅在调用方已加锁的 SQLite 连接上读写；任何未配置或越界条件按 fail-closed 拒绝。
// 【安全修改指南】新增目录约束后需在 PhaseASecurityRegression 中补充正反两例并核对兼容最小表结构。

package org.jfzr.feature;

import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_CUSTOM;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PERIOD_PKG;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EntitlementTransactions.EntitlementOffer;

final class P12EntitlementCatalogGuard {
  private static final int DEFAULT_INTRUSION_RENEW_LIMIT = 10;

  record PeriodPackageSpec(
      long oidProduct, int periodDays, String rewardItemId, int rewardQuantity) {
    String rewardSpec() {
      return "CASH_STORAGE:" + rewardItemId + ":" + rewardQuantity;
    }
  }

  private static final Map<Long, PeriodPackageSpec> OFFICIAL_PERIOD_PACKAGES =
      Map.of(
          121008436L, new PeriodPackageSpec(121008436L, 30, "period_pkg_fuse_sub", 1),
          121008440L, new PeriodPackageSpec(121008440L, 30, "period_pkg_fuse_main", 1),
          121008446L, new PeriodPackageSpec(121008446L, 7, "period_pkg_heaven_memory", 1),
          121008689L, new PeriodPackageSpec(121008689L, 14, "period_pkg_pet_finance", 1),
          122000401L, new PeriodPackageSpec(122000401L, 30, "period_pkg_finance_expert", 1));

  private P12EntitlementCatalogGuard() {}

  static PeriodPackageSpec periodPackageSpec(long oidProduct) { return OFFICIAL_PERIOD_PACKAGES.get(oidProduct); }

  static boolean isOfficialPeriodPackage(long oidProduct) { return OFFICIAL_PERIOD_PACKAGES.containsKey(oidProduct); }

  record BuyerIdentity(long accountId, int classId, boolean hasClassColumn) {}

  record CatalogOffer(
      EntitlementOffer base,
      String category,
      int usableClass,
      int isBuyableVip,
      String salePeriodStart,
      String salePeriodEnd,
      String limitWeek,
      String limitTime,
      int purchaseLimit,
      int accountMaxQuantity,
      int purchaseInterval,
      boolean hasSoldCount,
      boolean hasLimitProductCount,
      boolean fromDirectPurchase,
      long oidProduct) {}

  static CatalogOffer lookupEntitlementOffer(
      Connection connection, int opcode, long oidProduct) throws SQLException {
    if (opcode == OP_CASHSHOP_PERIOD_PKG) {
      return lookupOfficialPeriodPackageOffer(connection, oidProduct);
    }
    if (!TradeModels.tableExists(connection, "cash_product")) {
      return null;
    }
    Set<String> cols = loadColumns(connection, "cash_product");
    boolean byOid =
        oidProduct > 0L
            && (opcode == OP_CASHSHOP_BUY_BATTLE_PASS || opcode == OP_CASHSHOP_BUY_CUSTOM);
    String sql = buildOfferQuery(cols, byOid);
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (byOid) {
        stmt.setLong(1, oidProduct);
      } else {
        stmt.setString(1, "entitlement_" + Integer.toHexString(opcode));
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return parseAndFilterOffer(rows, opcode, cols, false, oidProduct);
      }
    }
  }

  private static CatalogOffer lookupOfficialPeriodPackageOffer(
      Connection connection, long oidProduct) throws SQLException {
    if (!isOfficialPeriodPackage(oidProduct)
        || !TradeModels.tableExists(connection, "direct_purchase_product")) {
      return null;
    }
    Set<String> cols = loadColumns(connection, "direct_purchase_product");
    String sql = buildDirectPurchaseOfferQuery(cols);
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return parseAndFilterOffer(rows, OP_CASHSHOP_PERIOD_PKG, cols, true, oidProduct);
      }
    }
  }

  static BuyerIdentity resolveBuyer(Connection connection, int characterId) throws SQLException {
    Set<String> cols = loadColumns(connection, "game_character");
    boolean hasClass = cols.contains("class_id");
    String sql =
        hasClass
            ? "SELECT account_id, COALESCE(class_id, 0) FROM game_character WHERE id = ? AND delete_at IS NULL"
            : "SELECT account_id, 0 FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Character not found");
        }
        return new BuyerIdentity(rows.getLong(1), rows.getInt(2), hasClass);
      }
    }
  }

  static void validateOfferConstraints(
      Connection connection,
      BuyerIdentity buyer,
      int characterId,
      int opcode,
      String entitlementKey,
      CatalogOffer offer)
      throws SQLException {
    if (offer.usableClass() != 0
        && (!buyer.hasClassColumn() || buyer.classId() != offer.usableClass())) {
      throw new BusinessRejectionException("Class restriction mismatch");
    }
    if (offer.purchaseInterval() != 0) {
      throw new BusinessRejectionException("Purchase interval not supported");
    }
    if (offer.isBuyableVip() != 0
        && !CashShopCatalogPolicy.hasActiveVip(connection, buyer.accountId(), DailyGrants.now())) {
      throw new BusinessRejectionException("VIP membership required");
    }
    if (!isWithinSaleWindow(
        offer.salePeriodStart(), offer.salePeriodEnd(), offer.limitWeek(), offer.limitTime())) {
      throw new BusinessRejectionException("Outside sale window");
    }
    if (isOneTimeEntitlement(opcode) && hasEntitlementRow(connection, characterId, entitlementKey)) {
      throw new BusinessRejectionException("Entitlement already owned");
    }
    validatePurchaseLimits(connection, buyer.accountId(), characterId, opcode, entitlementKey, offer);
  }

  static void consumeGlobalStockInTx(Connection connection, CatalogOffer offer)
      throws SQLException {
    if (!offer.hasSoldCount()) {
      return;
    }
    String table = offer.fromDirectPurchase() ? "direct_purchase_product" : "cash_product";
    String keyCol = offer.fromDirectPurchase() ? "oid_product" : "product_id";
    String sql =
        offer.hasLimitProductCount()
            ? "UPDATE " + table + " SET sold_count = sold_count + 1 WHERE " + keyCol + " = ?"
                + " AND (limit_product_count <= 0 OR sold_count < limit_product_count)"
            : "UPDATE " + table + " SET sold_count = sold_count + 1 WHERE " + keyCol + " = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (offer.fromDirectPurchase()) {
        stmt.setLong(1, offer.oidProduct());
      } else {
        stmt.setString(1, offer.base().productId());
      }
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Product sold out");
      }
    }
  }

  private static String buildDirectPurchaseOfferQuery(Set<String> cols) {
    String enabledFilter = cols.contains("enabled") ? " AND enabled = 1" : "";
    return "SELECT product_id, price, COALESCE(discount_price, 0), is_cash_usable, is_gold_usable, "
        + colOrDefault(cols, "category", "''") + ", "
        + colOrDefault(cols, "usable_class", "0") + ", "
        + colOrDefault(cols, "is_buyable_vip", "0") + ", "
        + colOrDefault(cols, "sale_period_start", "''") + ", "
        + colOrDefault(cols, "sale_period_end", "''") + ", "
        + colOrDefault(cols, "limit_week", "''") + ", "
        + colOrDefault(cols, "limit_time", "''") + ", "
        + colOrDefault(cols, "purchase_limit", "0") + ", "
        + colOrDefault(cols, "account_max_quantity", "0") + ", "
        + colOrDefault(cols, "purchase_interval", "0")
        + " FROM direct_purchase_product WHERE oid_product = ?" + enabledFilter + " LIMIT 1";
  }

  private static String buildOfferQuery(Set<String> cols, boolean byOid) {
    String where = byOid ? "oid_product = ?" : "product_id = ?";
    return "SELECT product_id, price_point, COALESCE(discount_price, 0), is_cash_usable, is_gold_usable, "
        + colOrDefault(cols, "category", "''") + ", "
        + colOrDefault(cols, "usable_class", "0") + ", "
        + colOrDefault(cols, "is_buyable_vip", "0") + ", "
        + colOrDefault(cols, "sale_period_start", "''") + ", "
        + colOrDefault(cols, "sale_period_end", "''") + ", "
        + colOrDefault(cols, "limit_week", "''") + ", "
        + colOrDefault(cols, "limit_time", "''") + ", "
        + colOrDefault(cols, "purchase_limit", "0") + ", "
        + colOrDefault(cols, "account_max_quantity", "0") + ", "
        + colOrDefault(cols, "purchase_interval", "0")
        + " FROM cash_product WHERE " + where + " AND on_shelf = 1 LIMIT 1";
  }

  private static String colOrDefault(Set<String> cols, String name, String fallback) {
    return cols.contains(name) ? "COALESCE(" + name + ", " + fallback + ")" : fallback;
  }

  private static CatalogOffer parseAndFilterOffer(
      ResultSet rows, int opcode, Set<String> cols, boolean fromDirectPurchase, long oidProduct)
      throws SQLException {
    String rawProductId = rows.getString(1);
    String productId =
        fromDirectPurchase && (rawProductId == null || rawProductId.isBlank() || "#direct#".equals(rawProductId))
            ? "period_package:" + oidProduct
            : rawProductId;
    long basePrice = rows.getLong(2);
    long discount = rows.getLong(3);
    long effective = discount > 0L && discount <= basePrice ? discount : basePrice;
    boolean cashUsable = rows.getInt(4) == 1;
    boolean goldUsable = rows.getInt(5) == 1;
    String category = rows.getString(6);
    if (effective <= 0L || (!cashUsable && !goldUsable)) {
      return null;
    }
    if (!fromDirectPurchase && !matchesOpcodeWhitelist(opcode, productId, category)) {
      return null;
    }
    EntitlementOffer base = new EntitlementOffer(productId, effective, cashUsable);
    return new CatalogOffer(
        base,
        category,
        rows.getInt(7),
        rows.getInt(8),
        rows.getString(9),
        rows.getString(10),
        rows.getString(11),
        rows.getString(12),
        rows.getInt(13),
        rows.getInt(14),
        rows.getInt(15),
        cols.contains("sold_count"),
        cols.contains("limit_product_count"),
        fromDirectPurchase,
        oidProduct);
  }

  private static boolean matchesOpcodeWhitelist(int opcode, String productId, String category) {
    String pid = productId == null ? "" : productId.toLowerCase(Locale.ROOT);
    String cat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
    if (opcode == OP_CASHSHOP_BUY_BATTLE_PASS) {
      return "BATTLE_PASS".equals(cat)
          || pid.startsWith("entitlement_e58d")
          || pid.startsWith("battle_pass_");
    }
    if (opcode == OP_CASHSHOP_BUY_CUSTOM) {
      return "CUSTOM_PACKAGE".equals(cat)
          || pid.startsWith("entitlement_e0e9")
          || pid.startsWith("custom_package_");
    }
    return pid.equals("entitlement_" + Integer.toHexString(opcode));
  }

  private static boolean isOneTimeEntitlement(int opcode) {
    return opcode == OP_CASHSHOP_BUY_BATTLE_PASS || opcode == OP_CASHSHOP_BUY_CUSTOM;
  }

  private static boolean hasEntitlementRow(Connection connection, int characterId, String productKey)
      throws SQLException {
    String sql = "SELECT 1 FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, productKey);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void validatePurchaseLimits(
      Connection connection,
      long accountId,
      int characterId,
      int opcode,
      String entitlementKey,
      CatalogOffer offer)
      throws SQLException {
    int charLimit = offer.purchaseLimit();
    if (charLimit <= 0 && opcode == OP_CASHSHOP_RENEW_INTRUSION) {
      charLimit = DEFAULT_INTRUSION_RENEW_LIMIT;
    }
    boolean hasLog = TradeModels.tableExists(connection, "cash_purchase_log");
    if (charLimit > 0) {
      int bought =
          hasLog
              ? countPurchaseLog(connection, "character_id", characterId, offer.base().productId())
              : readEntitlementQty(connection, characterId, entitlementKey);
      if (bought >= charLimit) {
        throw new BusinessRejectionException("Character purchase limit reached");
      }
    }
    if (offer.accountMaxQuantity() > 0) {
      if (!hasLog) {
        throw new BusinessRejectionException("Purchase log unavailable for account limit");
      }
      int acctBought = countPurchaseLog(connection, "account_id", accountId, offer.base().productId());
      if (acctBought >= offer.accountMaxQuantity()) {
        throw new BusinessRejectionException("Account purchase limit reached");
      }
    }
  }

  private static int countPurchaseLog(
      Connection connection, String ownerColumn, long ownerId, String productId) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM cash_purchase_log WHERE " + ownerColumn + " = ? AND product_id = ? AND result = 'OK'";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setString(2, productId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static int readEntitlementQty(Connection connection, int characterId, String productKey)
      throws SQLException {
    String sql = "SELECT quantity FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, productKey);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static boolean isWithinSaleWindow(
      String startText, String endText, String limitWeek, String limitTime) {
    LocalDateTime now = DailyGrants.now();
    if (startText != null && !startText.isBlank()) {
      LocalDateTime start = parseDateTimeSafe(startText);
      if (start == null || now.isBefore(start)) {
        return false;
      }
    }
    if (endText != null && !endText.isBlank()) {
      LocalDateTime end = parseDateTimeSafe(endText);
      if (end == null || now.isAfter(end)) {
        return false;
      }
    }
    if (limitWeek != null && !limitWeek.isBlank() && !matchesLimitWeek(limitWeek, now.getDayOfWeek())) {
      return false;
    }
    return limitTime == null || limitTime.isBlank() || matchesLimitTime(limitTime, now.toLocalTime());
  }

  private static boolean matchesLimitWeek(String limitWeek, DayOfWeek today) {
    String[] tokens = limitWeek.trim().toUpperCase(Locale.ROOT).split("[,;/\\s]+");
    for (String token : tokens) {
      if (token.isEmpty()) {
        continue;
      }
      if (token.equals(today.name()) || token.equals(today.name().substring(0, 3))) {
        return true;
      }
      if (parseDayNumber(token) == today.getValue()) {
        return true;
      }
    }
    return false;
  }

  private static int parseDayNumber(String token) {
    if (token.length() != 1 || !Character.isDigit(token.charAt(0))) {
      return -1;
    }
    int digit = token.charAt(0) - '0';
    return digit == 0 ? 7 : digit;
  }

  private static boolean matchesLimitTime(String limitTime, LocalTime now) {
    String[] parts = limitTime.trim().split("-");
    if (parts.length != 2) {
      return false;
    }
    LocalTime start = parseTimeSafe(parts[0].trim());
    LocalTime end = parseTimeSafe(parts[1].trim());
    if (start == null || end == null) {
      return false;
    }
    if (!start.isAfter(end)) {
      return !now.isBefore(start) && !now.isAfter(end);
    }
    return !now.isBefore(start) || !now.isAfter(end);
  }

  private static LocalTime parseTimeSafe(String text) {
    try {
      if (text.length() == 2 && Character.isDigit(text.charAt(0)) && Character.isDigit(text.charAt(1))) {
        return LocalTime.of(Integer.parseInt(text), 0);
      }
      return LocalTime.parse(text);
    } catch (RuntimeException invalid) {
      return null;
    }
  }

  private static LocalDateTime parseDateTimeSafe(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    try {
      return FeaturePackets.parseExpire(text);
    } catch (DateTimeParseException invalid) {
      return null;
    }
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
}
