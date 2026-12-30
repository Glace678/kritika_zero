// 【模块职责】按 opcode 白名单双源解析直购权益商品并校验职业、VIP、档期、限购与全服库存。
// 【上游入口与下游输出】由 P12EntitlementTransactions 在单写事务内调用，优先查 direct_purchase_product 并兼容回退 cash_product。
// 【线程模型与不变量】仅在调用方已加锁的 SQLite 连接上读写；异常折扣、越界档期与缺列限量均按 fail-closed 拒绝。
// 【安全修改指南】新增目录约束后需在 LoopG11CashShopClosureRegression 与 PhaseASecurityRegression 中补充正反两例。

package org.jfzr.feature;

import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BANK_EXPAND;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_CUSTOM;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_EXPAND_SOUL;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_MULTI_PET;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PERIOD_PKG;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PLANT_SLOT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_VIP_BOOST;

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
import org.jfzr.protocol.RoleProtocolDefaults;

final class P12EntitlementCatalogGuard {
  private static final int DEFAULT_INTRUSION_RENEW_LIMIT = 10;
  private static final long SOUL_BASE_OID = 104000115L;
  private static final long SOUL_MAX_OID = 104000130L;
  private static final long AVATAR_QS_BASE_OID = 104000071L;
  private static final long BANK_BASE_OID = 104000002L;
  private static final long PLAYER_SLOT_OID = 104100301L;
  private static final long VIP_BOOST_OID = 104100401L;
  private static final long PLANT_SLOT_OID = 121002365L;
  private static final long MULTI_PET_OID = 122000569L;
  private static final long INTRUSION_BASE_OID = 104100802L;
  private static final long PERIOD_PKG_DEFAULT_OID = 105000023L;
  private static final long CUSTOM_PKG_DEFAULT_OID = 121003953L;

  private P12EntitlementCatalogGuard() {}

  record BuyerIdentity(long accountId, int classId, boolean hasClassColumn) {}

  record CatalogOffer(
      EntitlementOffer base, String category, int usableClass, int isBuyableVip,
      String salePeriodStart, String salePeriodEnd, long salePeriodMicros,
      String limitWeek, String limitTime, int purchaseLimit, int accountMaxQuantity,
      int purchaseInterval, int limitProductCount, boolean hasSoldCount,
      boolean hasLimitProductCount, boolean fromDirectCatalog, long oidProduct) {}

  private record DirectLookupResult(boolean rowFound, CatalogOffer offer) {}

  static CatalogOffer lookupEntitlementOffer(
      Connection connection, int characterId, int opcode, long oidProduct) throws SQLException {
    if (TradeModels.tableExists(connection, "direct_purchase_product")) {
      long directOid = resolveDirectOid(connection, characterId, opcode, oidProduct);
      if (directOid > 0L) {
        DirectLookupResult direct = lookupDirectOffer(connection, directOid);
        if (direct.rowFound()) {
          return direct.offer();
        }
      }
    }
    return TradeModels.tableExists(connection, "cash_product")
        ? lookupCashProductOffer(connection, opcode, oidProduct)
        : null;
  }

  static int inferOpcodeFromDirectOid(long oid) {
    if (oid >= SOUL_BASE_OID && oid <= SOUL_MAX_OID) {
      return OP_CASHSHOP_EXPAND_SOUL;
    }
    if (oid == PLAYER_SLOT_OID) {
      return OP_CASHSHOP_ADD_PLAYER_SLOT;
    }
    if (oid >= VIP_BOOST_OID && oid <= 104100403L) {
      return OP_CASHSHOP_VIP_BOOST;
    }
    if (oid == PLANT_SLOT_OID) {
      return OP_CASHSHOP_PLANT_SLOT;
    }
    if (oid == MULTI_PET_OID) {
      return OP_CASHSHOP_MULTI_PET;
    }
    if (isAvatarExpandOid(oid)) {
      return OP_CASHSHOP_EXPAND_AVATAR_QS;
    }
    if (isBankExpandOid(oid)) {
      return OP_CASHSHOP_BANK_EXPAND;
    }
    if (oid >= INTRUSION_BASE_OID && oid <= 104100810L) {
      return OP_CASHSHOP_RENEW_INTRUSION;
    }
    if (isPeriodPackageOid(oid)) {
      return OP_CASHSHOP_PERIOD_PKG;
    }
    return isCustomPackageOid(oid) ? OP_CASHSHOP_BUY_CUSTOM : 0;
  }

  static BuyerIdentity resolveBuyer(Connection connection, int characterId) throws SQLException {
    boolean hasClass = loadColumns(connection, "game_character").contains("class_id");
    String sql = hasClass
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
      Connection connection, BuyerIdentity buyer, int characterId,
      int opcode, String entitlementKey, CatalogOffer offer) throws SQLException {
    if (offer.usableClass() != 0
        && (!buyer.hasClassColumn() || buyer.classId() != offer.usableClass())) {
      throw new BusinessRejectionException("Class restriction mismatch");
    }
    if (offer.purchaseInterval() != 0) {
      throw new BusinessRejectionException("Purchase interval not supported");
    }
    LocalDateTime now = DailyGrants.now();
    if (offer.isBuyableVip() != 0
        && !CashShopCatalogPolicy.hasActiveVip(connection, buyer.accountId(), now)) {
      throw new BusinessRejectionException("VIP membership required");
    }
    if (!isWithinSaleWindow(offer, now)) {
      throw new BusinessRejectionException("Outside sale window");
    }
    if (isOneTimeEntitlement(opcode) && hasEntitlementRow(connection, characterId, entitlementKey)) {
      throw new BusinessRejectionException("Entitlement already owned");
    }
    validatePurchaseLimits(connection, buyer.accountId(), characterId, opcode, entitlementKey, offer);
  }

  static void consumeGlobalStockInTx(Connection connection, CatalogOffer offer) throws SQLException {
    if (offer.limitProductCount() < 0) {
      throw new BusinessRejectionException("Invalid global stock limit");
    }
    if (offer.limitProductCount() > 0 && !offer.hasSoldCount()) {
      throw new BusinessRejectionException("Global stock tracking column unavailable");
    }
    if (!offer.hasSoldCount()) {
      return;
    }
    String table = offer.fromDirectCatalog() ? "direct_purchase_product" : "cash_product";
    String keyCol = offer.fromDirectCatalog() ? "oid_product" : "product_id";
    String sql = offer.hasLimitProductCount()
        ? "UPDATE " + table + " SET sold_count = COALESCE(sold_count, 0) + 1 WHERE " + keyCol
            + " = ? AND (COALESCE(limit_product_count, 0) <= 0"
            + " OR COALESCE(sold_count, 0) < limit_product_count)"
        : "UPDATE " + table + " SET sold_count = COALESCE(sold_count, 0) + 1 WHERE " + keyCol + " = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (offer.fromDirectCatalog()) {
        stmt.setLong(1, offer.oidProduct());
      } else {
        stmt.setString(1, offer.base().productId());
      }
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Product sold out");
      }
    }
  }

  private static long resolveDirectOid(
      Connection connection, int characterId, int opcode, long oidProduct) throws SQLException {
    return switch (opcode) {
      case OP_CASHSHOP_EXPAND_SOUL -> resolveTieredOid(
          connection, characterId, oidProduct, oidProduct >= SOUL_BASE_OID && oidProduct <= SOUL_MAX_OID,
          SOUL_BASE_OID, 15, "soul_capacity_expand", "soul_capacity_delta", 8);
      case OP_CASHSHOP_EXPAND_AVATAR_QS -> resolveTieredOid(
          connection, characterId, oidProduct, isAvatarExpandOid(oidProduct),
          AVATAR_QS_BASE_OID, 29, "avatar_quickslot_expand", "avatar_quickslot_capacity", 8);
      case OP_CASHSHOP_BANK_EXPAND -> resolveTieredOid(
          connection, characterId, oidProduct, isBankExpandOid(oidProduct),
          BANK_BASE_OID, 13, "bank_expand", "bank_capacity", 8);
      case OP_CASHSHOP_ADD_PLAYER_SLOT -> resolveSingleOid(oidProduct, PLAYER_SLOT_OID);
      case OP_CASHSHOP_VIP_BOOST -> resolveVipBoostOid(oidProduct);
      case OP_CASHSHOP_PLANT_SLOT -> resolveSingleOid(oidProduct, PLANT_SLOT_OID);
      case OP_CASHSHOP_MULTI_PET -> resolveSingleOid(oidProduct, MULTI_PET_OID);
      case OP_CASHSHOP_RENEW_INTRUSION -> resolveTieredOid(
          connection, characterId, oidProduct, oidProduct >= INTRUSION_BASE_OID && oidProduct <= 104100810L,
          INTRUSION_BASE_OID, 8, "", "intrusion_shop_renew", 1);
      case OP_CASHSHOP_PERIOD_PKG -> isPeriodPackageOid(oidProduct)
          ? oidProduct : resolveSingleOid(oidProduct, PERIOD_PKG_DEFAULT_OID);
      case OP_CASHSHOP_BUY_CUSTOM -> isCustomPackageOid(oidProduct)
          ? oidProduct : resolveSingleOid(oidProduct, CUSTOM_PKG_DEFAULT_OID);
      case OP_CASHSHOP_BUY_BATTLE_PASS -> oidProduct > 0L ? oidProduct : 0L;
      default -> 0L;
    };
  }

  private static long resolveSingleOid(long oidProduct, long expectedOid) {
    return (oidProduct == 0L || oidProduct == expectedOid) ? expectedOid : 0L;
  }

  private static long resolveTieredOid(
      Connection connection, int characterId, long oidProduct, boolean explicitMatch,
      long baseOid, int maxStep, String quotaKey, String progKey, int progUnit) throws SQLException {
    if (explicitMatch) {
      return oidProduct;
    }
    if (oidProduct != 0L) {
      return 0L;
    }
    int step = readCurrentStep(connection, characterId, quotaKey, progKey, progUnit);
    return baseOid + Math.min(Math.max(step, 0), maxStep);
  }

  private static long resolveVipBoostOid(long oidProduct) {
    if (oidProduct == 0L || oidProduct == VIP_BOOST_OID) {
      return VIP_BOOST_OID;
    }
    return (oidProduct == 104100402L || oidProduct == 104100403L) ? oidProduct : 0L;
  }

  private static int readCurrentStep(
      Connection connection, int characterId, String quotaKey, String progKey, int progUnit)
      throws SQLException {
    if (characterId <= 0) {
      return 0;
    }
    int step = 0;
    if (quotaKey != null && !quotaKey.isEmpty()
        && TradeModels.tableExists(connection, "p12_cashshop_quota")) {
      step = Math.max(step, readIntByOwnerAndKey(
          connection, "SELECT used_count FROM p12_cashshop_quota WHERE character_id = ? AND quota_key = ?",
          characterId, quotaKey));
    }
    if (progKey != null && !progKey.isEmpty() && progUnit > 0
        && TradeModels.tableExists(connection, "p12_progression_state")) {
      int level = readIntByOwnerAndKey(
          connection, "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?",
          characterId, progKey);
      step = Math.max(step, level / progUnit);
    }
    return step;
  }

  private static DirectLookupResult lookupDirectOffer(Connection connection, long oidProduct)
      throws SQLException {
    Set<String> cols = loadColumns(connection, "direct_purchase_product");
    String sql = "SELECT product_id, price, COALESCE(discount_price, 0), is_cash_usable, is_gold_usable, "
        + directPolicyColumns(cols, "")
        + " FROM direct_purchase_product WHERE oid_product = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return lookupDirectRelationOffer(connection, oidProduct, cols);
        }
        return new DirectLookupResult(true, parseDirectOffer(rows, oidProduct, cols));
      }
    }
  }

  private static DirectLookupResult lookupDirectRelationOffer(
      Connection connection, long oidProduct, Set<String> cols) throws SQLException {
    if ((oidProduct != 104100402L && oidProduct != 104100403L)
        || !TradeModels.tableExists(connection, "direct_purchase_relation")) {
      return new DirectLookupResult(false, null);
    }
    String sql = "SELECT r.product_id, r.price, COALESCE(r.discount_price, 0), p.is_cash_usable, p.is_gold_usable, "
        + directPolicyColumns(cols, "p.")
        + " FROM direct_purchase_relation r JOIN direct_purchase_product p"
        + " ON p.oid_product = r.parent_oid_product WHERE r.oid_product = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next()
            ? new DirectLookupResult(true, parseDirectOffer(rows, VIP_BOOST_OID, cols))
            : new DirectLookupResult(false, null);
      }
    }
  }

  private static String directPolicyColumns(Set<String> cols, String p) {
    return colOrDefault(cols, "category", "''", p) + ", "
        + colOrDefault(cols, "usable_class", "0", p) + ", "
        + colOrDefault(cols, "is_buyable_vip", "0", p) + ", "
        + colOrDefault(cols, "sale_period_start", "''", p) + ", "
        + colOrDefault(cols, "sale_period_end", "''", p) + ", "
        + colOrDefault(cols, "sale_period_micros", "0", p) + ", "
        + colOrDefault(cols, "limit_week", "''", p) + ", "
        + colOrDefault(cols, "limit_time", "''", p) + ", "
        + colOrDefault(cols, "purchase_limit", "0", p) + ", "
        + colOrDefault(cols, "account_max_quantity", "0", p) + ", "
        + colOrDefault(cols, "purchase_interval", "0", p) + ", "
        + colOrDefault(cols, "limit_product_count", "0", p) + ", "
        + colOrDefault(cols, "enabled", "1", p);
  }

  private static CatalogOffer parseDirectOffer(ResultSet rows, long oidProduct, Set<String> cols)
      throws SQLException {
    if (rows.getInt(18) != 1) {
      return null;
    }
    long effective = CashShopCatalogPolicy.resolveEffectivePrice(rows.getLong(2), rows.getLong(3));
    boolean cashUsable = rows.getInt(4) == 1;
    boolean goldUsable = rows.getInt(5) == 1;
    if (effective <= 0L || (!cashUsable && !goldUsable)) {
      return null;
    }
    String rawPid = rows.getString(1);
    String productId = (rawPid == null || rawPid.isBlank() || "#direct#".equals(rawPid))
        ? "direct_" + oidProduct : rawPid;
    return new CatalogOffer(
        new EntitlementOffer(productId, effective, cashUsable),
        rows.getString(6), rows.getInt(7), rows.getInt(8), rows.getString(9), rows.getString(10),
        rows.getLong(11), rows.getString(12), rows.getString(13), rows.getInt(14), rows.getInt(15),
        rows.getInt(16), rows.getInt(17), cols.contains("sold_count"),
        cols.contains("limit_product_count"), true, oidProduct);
  }

  private static CatalogOffer lookupCashProductOffer(
      Connection connection, int opcode, long oidProduct) throws SQLException {
    Set<String> cols = loadColumns(connection, "cash_product");
    boolean byOid = oidProduct > 0L
        && (opcode == OP_CASHSHOP_BUY_BATTLE_PASS || opcode == OP_CASHSHOP_BUY_CUSTOM);
    String where = byOid ? "oid_product = ?" : "product_id = ?";
    String sql = "SELECT product_id, price_point, COALESCE(discount_price, 0), is_cash_usable, is_gold_usable, "
        + colOrDefault(cols, "category", "''", "") + ", "
        + colOrDefault(cols, "usable_class", "0", "") + ", "
        + colOrDefault(cols, "is_buyable_vip", "0", "") + ", "
        + colOrDefault(cols, "sale_period_start", "''", "") + ", "
        + colOrDefault(cols, "sale_period_end", "''", "") + ", "
        + colOrDefault(cols, "limit_week", "''", "") + ", "
        + colOrDefault(cols, "limit_time", "''", "") + ", "
        + colOrDefault(cols, "purchase_limit", "0", "") + ", "
        + colOrDefault(cols, "account_max_quantity", "0", "") + ", "
        + colOrDefault(cols, "purchase_interval", "0", "") + ", "
        + colOrDefault(cols, "limit_product_count", "0", "")
        + " FROM cash_product WHERE " + where + " AND on_shelf = 1 LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (byOid) {
        stmt.setLong(1, oidProduct);
      } else {
        stmt.setString(1, "entitlement_" + Integer.toHexString(opcode));
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? parseCashOffer(rows, opcode, cols) : null;
      }
    }
  }

  private static CatalogOffer parseCashOffer(ResultSet rows, int opcode, Set<String> cols)
      throws SQLException {
    String productId = rows.getString(1);
    long effective = CashShopCatalogPolicy.resolveEffectivePrice(rows.getLong(2), rows.getLong(3));
    boolean cashUsable = rows.getInt(4) == 1;
    boolean goldUsable = rows.getInt(5) == 1;
    String category = rows.getString(6);
    if (effective <= 0L || (!cashUsable && !goldUsable)
        || !matchesOpcodeWhitelist(opcode, productId, category)) {
      return null;
    }
    return new CatalogOffer(
        new EntitlementOffer(productId, effective, cashUsable),
        category, rows.getInt(7), rows.getInt(8), rows.getString(9), rows.getString(10), 0L,
        rows.getString(11), rows.getString(12), rows.getInt(13), rows.getInt(14), rows.getInt(15),
        rows.getInt(16), cols.contains("sold_count"), cols.contains("limit_product_count"), false, 0L);
  }

  private static String colOrDefault(Set<String> cols, String name, String fallback, String prefix) {
    return cols.contains(name) ? "COALESCE(" + prefix + name + ", " + fallback + ")" : fallback;
  }

  private static boolean isAvatarExpandOid(long oid) {
    return (oid >= 104000070L && oid <= 104000100L) || (oid >= 104000195L && oid <= 104000226L)
        || (oid >= 121008470L && oid <= 121008479L) || oid == 121008503L;
  }

  private static boolean isBankExpandOid(long oid) {
    return (oid >= BANK_BASE_OID && oid <= 104000069L) || (oid >= 104000131L && oid <= 104000194L);
  }

  private static boolean isPeriodPackageOid(long oid) {
    return (oid >= 105000023L && oid <= 105000025L) || (oid >= 101101011L && oid <= 101101013L)
        || (oid >= 104100211L && oid <= 104100213L) || oid == 121008436L || oid == 121008440L
        || oid == 121008446L || oid == 121008689L || oid == 122000401L;
  }

  private static boolean isCustomPackageOid(long oid) {
    return oid == 121003953L || oid == 121003956L || oid == 122000932L || oid == 122000933L
        || isPeriodPackageOid(oid);
  }

  private static boolean matchesOpcodeWhitelist(int opcode, String productId, String category) {
    String pid = productId == null ? "" : productId.toLowerCase(Locale.ROOT);
    String cat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
    if (opcode == OP_CASHSHOP_BUY_BATTLE_PASS) {
      return "BATTLE_PASS".equals(cat) || pid.startsWith("entitlement_e58d") || pid.startsWith("battle_pass_");
    }
    if (opcode == OP_CASHSHOP_BUY_CUSTOM) {
      return "CUSTOM_PACKAGE".equals(cat) || pid.startsWith("entitlement_e0e9") || pid.startsWith("custom_package_");
    }
    return pid.equals("entitlement_" + Integer.toHexString(opcode));
  }

  private static boolean isOneTimeEntitlement(int opcode) {
    return opcode == OP_CASHSHOP_BUY_BATTLE_PASS || opcode == OP_CASHSHOP_BUY_CUSTOM;
  }

  private static boolean hasEntitlementRow(Connection connection, int characterId, String productKey)
      throws SQLException {
    return readIntByOwnerAndKey(
        connection,
        "SELECT 1 FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ? LIMIT 1",
        characterId,
        productKey) == 1;
  }

  private static void validatePurchaseLimits(
      Connection connection, long accountId, int characterId,
      int opcode, String entitlementKey, CatalogOffer offer) throws SQLException {
    int charLimit = offer.purchaseLimit();
    if (charLimit <= 0 && opcode == OP_CASHSHOP_RENEW_INTRUSION) {
      charLimit = DEFAULT_INTRUSION_RENEW_LIMIT;
    }
    boolean hasLog = TradeModels.tableExists(connection, "cash_purchase_log");
    if (charLimit > 0) {
      int bought = hasLog
          ? readIntByOwnerAndKey(connection,
              "SELECT COUNT(*) FROM cash_purchase_log WHERE character_id = ? AND product_id = ? AND result = 'OK'",
              characterId, offer.base().productId())
          : readIntByOwnerAndKey(connection,
              "SELECT quantity FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ?",
              characterId, entitlementKey);
      if (bought >= charLimit) {
        throw new BusinessRejectionException("Character purchase limit reached");
      }
    }
    if (offer.accountMaxQuantity() > 0) {
      if (!hasLog) {
        throw new BusinessRejectionException("Purchase log unavailable for account limit");
      }
      int acctBought = readIntByOwnerAndKey(connection,
          "SELECT COUNT(*) FROM cash_purchase_log WHERE account_id = ? AND product_id = ? AND result = 'OK'",
          accountId, offer.base().productId());
      if (acctBought >= offer.accountMaxQuantity()) {
        throw new BusinessRejectionException("Account purchase limit reached");
      }
    }
  }

  private static int readIntByOwnerAndKey(
      Connection connection, String sql, long ownerId, String key) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setString(2, key);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static boolean isWithinSaleWindow(CatalogOffer offer, LocalDateTime now) {
    if (offer.salePeriodMicros() < 0L
        || (offer.salePeriodMicros() > 0L
            && offer.salePeriodMicros() < RoleProtocolDefaults.micros(now))) {
      return false;
    }
    return CashShopCatalogPolicy.withinSalePeriod(offer.salePeriodStart(), offer.salePeriodEnd(), now)
        && CashShopCatalogPolicy.withinLimitWeek(offer.limitWeek(), now.getDayOfWeek())
        && CashShopCatalogPolicy.withinLimitTime(offer.limitTime(), now.toLocalTime());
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
