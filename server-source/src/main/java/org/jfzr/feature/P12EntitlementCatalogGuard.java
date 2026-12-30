// 【模块职责】按 opcode 白名单查询商城权益商品并校验职业、VIP、档期、限购与防重约束。
// 【上游入口与下游输出】由 P12EntitlementTransactions 在单写事务内调用，返回已校验的 CatalogOffer。
// 【线程模型与不变量】仅在调用方已加锁的 SQLite 连接上读写；任何未配置或越界条件按 fail-closed 拒绝。
// 【安全修改指南】新增目录约束后需在 PhaseASecurityRegression 中补充正反两例并核对兼容最小表结构。

package org.jfzr.feature;

import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_CUSTOM;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_VIP_BOOST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_VIP_STEP_UP;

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
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EntitlementTransactions.EntitlementOffer;

final class P12EntitlementCatalogGuard {
  private static final int DEFAULT_INTRUSION_RENEW_LIMIT = 10;

  private P12EntitlementCatalogGuard() {}

  record BuyerIdentity(long accountId, int classId, boolean hasClassColumn) {}

  record DirectPurchaseSpec(
      long oidProduct,
      String contractId,
      String contractKind,
      int durationDays,
      int targetVipStep,
      boolean nobleMembership) {}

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
      boolean directPurchase,
      long oidProduct) {
    CatalogOffer(
        EntitlementOffer base, String category, int usableClass, int isBuyableVip,
        String salePeriodStart, String salePeriodEnd, String limitWeek, String limitTime,
        int purchaseLimit, int accountMaxQuantity, int purchaseInterval,
        boolean hasSoldCount, boolean hasLimitProductCount) {
      this(base, category, usableClass, isBuyableVip, salePeriodStart, salePeriodEnd,
          limitWeek, limitTime, purchaseLimit, accountMaxQuantity, purchaseInterval,
          hasSoldCount, hasLimitProductCount, false, 0L);
    }
  }

  static boolean isDirectPurchaseRequest(int opcode, long oidProduct) {
    return opcode == OP_CASHSHOP_CONTRACT_EXTEND
        || opcode == OP_CASHSHOP_VIP_STEP_UP
        || (opcode == OP_CASHSHOP_VIP_BOOST && oidProduct > 0L);
  }

  static DirectPurchaseSpec directSpecFor(int opcode, long oidProduct) {
    if (oidProduct <= 0L || oidProduct > Integer.MAX_VALUE) {
      return null;
    }
    if (opcode == OP_CASHSHOP_CONTRACT_EXTEND) {
      return switch ((int) oidProduct) {
        case 104100211 -> new DirectPurchaseSpec(oidProduct, "contract_skill_instrument", "SKILL_INSTRUMENT", 3, 0, false);
        case 104100212 -> new DirectPurchaseSpec(oidProduct, "contract_skill_instrument", "SKILL_INSTRUMENT", 7, 0, false);
        case 104100213 -> new DirectPurchaseSpec(oidProduct, "contract_skill_instrument", "SKILL_INSTRUMENT", 14, 0, false);
        case 105000023 -> new DirectPurchaseSpec(oidProduct, "contract_noble_membership", "NOBLE_MEMBERSHIP", 30, 0, true);
        case 105000024 -> new DirectPurchaseSpec(oidProduct, "contract_noble_membership", "NOBLE_MEMBERSHIP", 180, 0, true);
        case 105000025 -> new DirectPurchaseSpec(oidProduct, "contract_noble_membership", "NOBLE_MEMBERSHIP", 365, 0, true);
        default -> null;
      };
    }
    if (opcode == OP_CASHSHOP_VIP_STEP_UP) {
      return switch ((int) oidProduct) {
        case 104100501 -> new DirectPurchaseSpec(oidProduct, "", "", 0, 2, false);
        case 104100502 -> new DirectPurchaseSpec(oidProduct, "", "", 0, 3, false);
        case 104100503 -> new DirectPurchaseSpec(oidProduct, "", "", 0, 4, false);
        case 104100504 -> new DirectPurchaseSpec(oidProduct, "", "", 0, 5, false);
        case 121002688 -> new DirectPurchaseSpec(oidProduct, "", "", 0, 6, false);
        default -> null;
      };
    }
    if (opcode == OP_CASHSHOP_VIP_BOOST) {
      return switch ((int) oidProduct) {
        case 104100401 -> new DirectPurchaseSpec(oidProduct, "", "", 3, 0, false);
        case 104100402 -> new DirectPurchaseSpec(oidProduct, "", "", 7, 0, false);
        case 104100403 -> new DirectPurchaseSpec(oidProduct, "", "", 14, 0, false);
        default -> null;
      };
    }
    return null;
  }

  static CatalogOffer lookupEntitlementOffer(
      Connection connection, int opcode, long oidProduct) throws SQLException {
    if (isDirectPurchaseRequest(opcode, oidProduct)) {
      return lookupDirectPurchaseOffer(connection, opcode, oidProduct);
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
        return parseAndFilterOffer(rows, opcode, cols);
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
    String table = offer.directPurchase() ? "direct_purchase_product" : "cash_product";
    String keyCol = offer.directPurchase() ? "oid_product" : "product_id";
    String sql =
        offer.hasLimitProductCount()
            ? "UPDATE " + table + " SET sold_count = sold_count + 1 WHERE " + keyCol + " = ?"
                + " AND (limit_product_count <= 0 OR sold_count < limit_product_count)"
            : "UPDATE " + table + " SET sold_count = sold_count + 1 WHERE " + keyCol + " = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (offer.directPurchase()) {
        stmt.setLong(1, offer.oidProduct());
      } else {
        stmt.setString(1, offer.base().productId());
      }
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Product sold out");
      }
    }
  }

  private static CatalogOffer lookupDirectPurchaseOffer(
      Connection connection, int opcode, long oidProduct) throws SQLException {
    if (oidProduct <= 0L
        || directSpecFor(opcode, oidProduct) == null
        || !TradeModels.tableExists(connection, "direct_purchase_product")) {
      return null;
    }
    Set<String> cols = loadColumns(connection, "direct_purchase_product");
    String enabledClause = cols.contains("enabled") ? " AND enabled = 1" : "";
    String sql =
        "SELECT product_id, price, COALESCE(discount_price, 0), "
            + colOrDefault(cols, "is_cash_usable", "1") + ", "
            + colOrDefault(cols, "is_gold_usable", "0") + ", "
            + colOrDefault(cols, "usable_class", "0") + ", "
            + colOrDefault(cols, "is_buyable_vip", "0") + ", "
            + colOrDefault(cols, "limit_week", "''") + ", "
            + colOrDefault(cols, "limit_time", "''") + ", "
            + colOrDefault(cols, "account_max_quantity", "0") + ", "
            + colOrDefault(cols, "purchase_interval", "0")
            + " FROM direct_purchase_product WHERE oid_product = ?" + enabledClause + " LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          return parseDirectOfferRow(
              rows, oidProduct, cols.contains("sold_count"), cols.contains("limit_product_count"));
        }
      }
    }
    if (opcode == OP_CASHSHOP_VIP_BOOST && TradeModels.tableExists(connection, "direct_purchase_relation")) {
      return lookupDirectRelationOffer(connection, oidProduct, cols, enabledClause);
    }
    return null;
  }

  private static CatalogOffer lookupDirectRelationOffer(
      Connection connection, long oidProduct, Set<String> parentCols, String enabledClause)
      throws SQLException {
    String sql =
        "SELECT r.product_id, r.price, COALESCE(r.discount_price, 0), "
            + colOrDefault(parentCols, "is_cash_usable", "1").replace("is_cash_usable", "p.is_cash_usable") + ", "
            + colOrDefault(parentCols, "is_gold_usable", "0").replace("is_gold_usable", "p.is_gold_usable") + ", "
            + colOrDefault(parentCols, "usable_class", "0").replace("usable_class", "p.usable_class") + ", "
            + colOrDefault(parentCols, "is_buyable_vip", "0").replace("is_buyable_vip", "p.is_buyable_vip") + ", "
            + colOrDefault(parentCols, "limit_week", "''").replace("limit_week", "p.limit_week") + ", "
            + colOrDefault(parentCols, "limit_time", "''").replace("limit_time", "p.limit_time") + ", "
            + colOrDefault(parentCols, "account_max_quantity", "0").replace("account_max_quantity", "p.account_max_quantity") + ", "
            + colOrDefault(parentCols, "purchase_interval", "0").replace("purchase_interval", "p.purchase_interval")
            + " FROM direct_purchase_relation r JOIN direct_purchase_product p ON p.oid_product = r.parent_oid_product"
            + " WHERE r.oid_product = ?" + enabledClause.replace("enabled", "p.enabled") + " LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? parseDirectOfferRow(rows, oidProduct, false, false) : null;
      }
    }
  }

  private static CatalogOffer parseDirectOfferRow(
      ResultSet rows, long oidProduct, boolean hasSoldCount, boolean hasLimitCount) throws SQLException {
    String rawId = rows.getString(1);
    String productId = (rawId == null || rawId.isBlank() || "#direct#".equals(rawId))
        ? "direct_" + oidProduct : rawId;
    long basePrice = rows.getLong(2);
    long discount = rows.getLong(3);
    long effective = discount > 0L && discount <= basePrice ? discount : basePrice;
    boolean cashUsable = rows.getInt(4) == 1;
    boolean goldUsable = rows.getInt(5) == 1;
    if (effective <= 0L || (!cashUsable && !goldUsable)) {
      return null;
    }
    EntitlementOffer base = new EntitlementOffer(productId, effective, cashUsable);
    return new CatalogOffer(
        base, "DIRECT_PURCHASE", rows.getInt(6), rows.getInt(7), "", "",
        rows.getString(8), rows.getString(9), 0, rows.getInt(10), rows.getInt(11),
        hasSoldCount, hasLimitCount, true, oidProduct);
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

  private static CatalogOffer parseAndFilterOffer(ResultSet rows, int opcode, Set<String> cols)
      throws SQLException {
    String productId = rows.getString(1);
    long basePrice = rows.getLong(2);
    long discount = rows.getLong(3);
    long effective = discount > 0L && discount <= basePrice ? discount : basePrice;
    boolean cashUsable = rows.getInt(4) == 1;
    boolean goldUsable = rows.getInt(5) == 1;
    String category = rows.getString(6);
    if (effective <= 0L || (!cashUsable && !goldUsable)) {
      return null;
    }
    if (!matchesOpcodeWhitelist(opcode, productId, category)) {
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
        cols.contains("limit_product_count"));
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

  static Set<String> loadColumns(Connection connection, String tableName) throws SQLException {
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
