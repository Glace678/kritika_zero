// 【模块职责】按 opcode 白名单查询商城权益商品并校验职业、VIP、档期、限购与防重约束。
// 【上游入口与下游输出】由 P12EntitlementTransactions 在单写事务内调用，返回已校验的 CatalogOffer。
// 【线程模型与不变量】仅在调用方已加锁的 SQLite 连接上读写；任何未配置或越界条件按 fail-closed 拒绝。
// 【安全修改指南】新增目录约束后需在 PhaseASecurityRegression 中补充正反两例并核对兼容最小表结构。

package org.jfzr.feature;

import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_CUSTOM;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EntitlementTransactions.EntitlementOffer;

final class P12EntitlementCatalogGuard {
  private static final long INTRUSION_RENEW_OID_BASE = 104100800L;
  private static final int INTRUSION_RENEW_MAX_INDEX = 10;

  private P12EntitlementCatalogGuard() {}

  record BuyerIdentity(
      long accountId, int classId, boolean hasClassColumn, int level, boolean hasLevelColumn) {}

  record CatalogOffer(
      EntitlementOffer base,
      String category,
      int usableClass,
      int minLevel,
      int maxLevel,
      int isBuyableVip,
      String salePeriodStart,
      String salePeriodEnd,
      String limitWeek,
      String limitTime,
      int purchaseLimit,
      int accountMaxQuantity,
      int purchaseInterval,
      boolean hasSoldCount,
      boolean hasLimitProductCount) {}

  static CatalogOffer lookupEntitlementOffer(
      Connection connection, int opcode, long oidProduct) throws SQLException {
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

  static CatalogOffer lookupIntrusionRenewOffer(Connection connection, int nextRenewalIndex)
      throws SQLException {
    if (nextRenewalIndex < 1 || nextRenewalIndex > INTRUSION_RENEW_MAX_INDEX) {
      return null;
    }
    if (!TradeModels.tableExists(connection, "direct_purchase_product")) {
      return lookupEntitlementOffer(connection, OP_CASHSHOP_RENEW_INTRUSION, 0L);
    }
    long oidProduct = INTRUSION_RENEW_OID_BASE + nextRenewalIndex;
    Set<String> cols = loadColumns(connection, "direct_purchase_product");
    String sql = buildDirectPurchaseIntrusionQuery(cols);
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return parseDirectPurchaseIntrusionOffer(rows, oidProduct, nextRenewalIndex);
      }
    }
  }

  private static String buildDirectPurchaseIntrusionQuery(Set<String> cols) {
    String enabledClause = cols.contains("enabled") ? " AND COALESCE(enabled, 1) = 1" : "";
    return "SELECT "
        + colOrDefault(cols, "product_id", "''") + ", "
        + colOrDefault(cols, "price", "-1") + ", "
        + colOrDefault(cols, "discount_price", "0") + ", "
        + colOrDefault(cols, "is_cash_usable", "0") + ", "
        + colOrDefault(cols, "usable_class", "0") + ", "
        + colOrDefault(cols, "is_buyable_vip", "0") + ", "
        + colOrDefault(cols, "limit_week", "''") + ", "
        + colOrDefault(cols, "limit_time", "''") + ", "
        + colOrDefault(cols, "account_max_quantity", "0") + ", "
        + colOrDefault(cols, "purchase_interval", "0")
        + " FROM direct_purchase_product WHERE oid_product = ?" + enabledClause + " LIMIT 1";
  }

  private static CatalogOffer parseDirectPurchaseIntrusionOffer(
      ResultSet rows, long oidProduct, int nextRenewalIndex) throws SQLException {
    String rawProductId = rows.getString(1);
    long basePrice = rows.getLong(2);
    long discount = rows.getLong(3);
    boolean cashUsable = rows.getInt(4) == 1;
    if (!cashUsable || basePrice < 0L || discount < 0L) {
      return null;
    }
    long effective = discount > 0L && discount <= basePrice ? discount : basePrice;
    if (nextRenewalIndex == 1) {
      if (effective == 0L && basePrice != 0L) {
        return null;
      }
    } else if (effective <= 0L) {
      return null;
    }
    String productId =
        rawProductId == null || rawProductId.isBlank() || "#direct#".equals(rawProductId)
            ? "direct_" + oidProduct
            : rawProductId;
    EntitlementOffer base = new EntitlementOffer(productId, effective, true);
    return new CatalogOffer(
        base,
        "DIRECT_PURCHASE",
        rows.getInt(5),
        rows.getInt(6),
        "",
        "",
        rows.getString(7),
        rows.getString(8),
        0,
        rows.getInt(9),
        rows.getInt(10),
        false,
        false);
  }

  static BuyerIdentity resolveBuyer(Connection connection, int characterId) throws SQLException {
    Set<String> cols = loadColumns(connection, "game_character");
    boolean hasClass = cols.contains("class_id");
    boolean hasLevel = cols.contains("level");
    String classExpr = hasClass ? "COALESCE(class_id, 0)" : "0";
    String levelExpr = hasLevel ? "COALESCE(level, 0)" : "0";
    String sql =
        "SELECT account_id, " + classExpr + ", " + levelExpr
            + " FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Character not found");
        }
        return new BuyerIdentity(
            rows.getLong(1), rows.getInt(2), hasClass, rows.getInt(3), hasLevel);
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
    if (!CashShopCatalogPolicy.withinLevelRange(
        buyer.level(), buyer.hasLevelColumn(), offer.minLevel(), offer.maxLevel())) {
      throw new BusinessRejectionException("Character level restriction mismatch");
    }
    LocalDateTime now = DailyGrants.now();
    if (offer.purchaseInterval() != 0) {
      CashShopCatalogPolicy.CooldownResult cooldown =
          CashShopCatalogPolicy.evaluatePurchaseCooldown(
              connection,
              buyer.accountId(),
              characterId,
              offer.base().productId(),
              offer.purchaseInterval(),
              now);
      if (!cooldown.allowed()) {
        throw new BusinessRejectionException(
            cooldown.logUnavailable()
                ? "Purchase log unavailable for cooldown"
                : "Purchase cooldown active (" + cooldown.remainDays() + "d)");
      }
    }
    if (offer.isBuyableVip() != 0
        && !CashShopCatalogPolicy.hasActiveVip(connection, buyer.accountId(), now)) {
      throw new BusinessRejectionException("VIP membership required");
    }
    if (!isWithinSaleWindow(
        offer.salePeriodStart(), offer.salePeriodEnd(), offer.limitWeek(), offer.limitTime(), now)) {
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
    String sql =
        offer.hasLimitProductCount()
            ? "UPDATE cash_product SET sold_count = sold_count + 1 WHERE product_id = ?"
                + " AND (limit_product_count <= 0 OR sold_count < limit_product_count)"
            : "UPDATE cash_product SET sold_count = sold_count + 1 WHERE product_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, offer.base().productId());
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Product sold out");
      }
    }
  }

  private static String buildOfferQuery(Set<String> cols, boolean byOid) {
    String where = byOid ? "oid_product = ?" : "product_id = ?";
    return "SELECT product_id, price_point, COALESCE(discount_price, 0), is_cash_usable, is_gold_usable, "
        + colOrDefault(cols, "category", "''") + ", "
        + colOrDefault(cols, "usable_class", "0") + ", "
        + colOrDefault(cols, "min_level", "0") + ", "
        + colOrDefault(cols, "max_level", "0") + ", "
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
        rows.getInt(9),
        rows.getInt(10),
        rows.getString(11),
        rows.getString(12),
        rows.getString(13),
        rows.getString(14),
        rows.getInt(15),
        rows.getInt(16),
        rows.getInt(17),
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

  static boolean isOneTimeEntitlement(int opcode) {
    return opcode == OP_CASHSHOP_BUY_BATTLE_PASS || opcode == OP_CASHSHOP_BUY_CUSTOM;
  }

  static boolean hasEntitlementRow(Connection connection, int characterId, String productKey)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_entitlement")) {
      return false;
    }
    String sql = "SELECT 1 FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, productKey);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  static int defaultCharLimitForOpcode(int opcode, int offerLimit) {
    if (opcode == OP_CASHSHOP_RENEW_INTRUSION) {
      return 0;
    }
    return offerLimit;
  }

  private static void validatePurchaseLimits(
      Connection connection,
      long accountId,
      int characterId,
      int opcode,
      String entitlementKey,
      CatalogOffer offer)
      throws SQLException {
    int charLimit = defaultCharLimitForOpcode(opcode, offer.purchaseLimit());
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

  static int countPurchaseLog(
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

  static int readEntitlementQty(Connection connection, int characterId, String productKey)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_entitlement")) {
      return 0;
    }
    String sql = "SELECT quantity FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, productKey);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  static boolean isWithinSaleWindow(
      String startText, String endText, String limitWeek, String limitTime, LocalDateTime now) {
    return CashShopCatalogPolicy.withinSalePeriod(startText, endText, now)
        && CashShopCatalogPolicy.withinLimitWeek(limitWeek, now.getDayOfWeek())
        && CashShopCatalogPolicy.withinLimitTime(limitTime, now.toLocalTime());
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
