// 【模块职责】按 opcode 白名单双源解析直购权益商品并校验职业、VIP、档期、限购与全服库存。
// 【上游入口与下游输出】由 P12EntitlementTransactions 在单写事务内调用，优先查 direct_purchase_product 并兼容回退 cash_product。
// 【线程模型与不变量】仅在调用方已加锁的 SQLite 连接上读写；异常折扣、越界档期与缺列限量均按 fail-closed 拒绝。
// 【安全修改指南】新增目录约束后需在 LoopG11CashShopClosureRegression 与 PhaseASecurityRegression 中补充正反两例。

package org.jfzr.feature;

import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BANK_EXPAND;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_BATTLE_PASS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_BUY_CUSTOM;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_CONTRACT_EXTEND;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_EXPAND_SOUL;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_MULTI_PET;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PERIOD_PKG;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_PLANT_SLOT;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_VIP_BOOST;
import static org.jfzr.feature.P12EconomyService.OP_CASHSHOP_VIP_STEP_UP;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EntitlementTransactions.EntitlementOffer;
import org.jfzr.protocol.RoleProtocolDefaults;

final class P12EntitlementCatalogGuard {
  private static final int DEFAULT_INTRUSION_RENEW_LIMIT = 10;
  static final long GACHA_RESET_TIER_1_OID = 104100901L;
  static final long GACHA_RESET_TIER_2_OID = 104100902L;
  private static final long INTRUSION_RENEW_OID_BASE = 104100800L;
  static final long INTRUSION_RENEW_FREE_OID = 104100801L;
  private static final long INTRUSION_RENEW_MAX_OID = 104100810L;
  private static final int INTRUSION_RENEW_MAX_INDEX = 10;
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

  static EntitlementOffer lookupDirectPurchaseGachaResetOffer(
      Connection connection, long oidProduct) throws SQLException {
    if (oidProduct != GACHA_RESET_TIER_1_OID && oidProduct != GACHA_RESET_TIER_2_OID) {
      return null;
    }
    if (!TradeModels.tableExists(connection, "direct_purchase_product")) {
      return null;
    }
    String sql =
        "SELECT price, COALESCE(discount_price, 0), COALESCE(is_cash_usable, 0)"
            + " FROM direct_purchase_product WHERE oid_product = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, oidProduct);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long effective = CashShopCatalogPolicy.resolveEffectivePrice(rows.getLong(1), rows.getLong(2));
        if (effective <= 0L || rows.getInt(3) != 1) {
          return null;
        }
        return new EntitlementOffer("gacha_reset_" + oidProduct, effective, true);
      }
    }
  }

  record BuyerIdentity(
      long accountId, int classId, boolean hasClassColumn, int level, boolean hasLevelColumn) {}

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
      int minLevel,
      int maxLevel,
      int isBuyableVip,
      String salePeriodStart,
      String salePeriodEnd,
      long salePeriodMicros,
      String limitWeek,
      String limitTime,
      int purchaseLimit,
      int accountMaxQuantity,
      int purchaseInterval,
      int limitProductCount,
      boolean hasSoldCount,
      boolean hasLimitProductCount,
      boolean directPurchase,
      long oidProduct) {
    CatalogOffer(
        EntitlementOffer base, String category, int usableClass, int isBuyableVip,
        String salePeriodStart, String salePeriodEnd, String limitWeek, String limitTime,
        int purchaseLimit, int accountMaxQuantity, int purchaseInterval,
        boolean hasSoldCount, boolean hasLimitProductCount) {
      this(base, category, usableClass, 0, 0, isBuyableVip, salePeriodStart, salePeriodEnd, 0L,
          limitWeek, limitTime, purchaseLimit, accountMaxQuantity, purchaseInterval, 0,
          hasSoldCount, hasLimitProductCount, false, 0L);
    }

    CatalogOffer(
        EntitlementOffer base, String category, int usableClass, int isBuyableVip,
        String salePeriodStart, String salePeriodEnd, String limitWeek, String limitTime,
        int purchaseLimit, int accountMaxQuantity, int purchaseInterval,
        boolean hasSoldCount, boolean hasLimitProductCount,
        boolean directPurchase, long oidProduct) {
      this(base, category, usableClass, 0, 0, isBuyableVip, salePeriodStart, salePeriodEnd, 0L,
          limitWeek, limitTime, purchaseLimit, accountMaxQuantity, purchaseInterval, 0,
          hasSoldCount, hasLimitProductCount, directPurchase, oidProduct);
    }

    boolean fromDirectPurchase() {
      return directPurchase;
    }

    boolean fromDirectCatalog() {
      return directPurchase;
    }
  }

  private record DirectLookupResult(boolean rowFound, CatalogOffer offer) {}

  static boolean isDirectPurchaseRequest(int opcode, long oidProduct) {
    return opcode == OP_CASHSHOP_CONTRACT_EXTEND
        || opcode == OP_CASHSHOP_VIP_STEP_UP
        || opcode == OP_CASHSHOP_PERIOD_PKG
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
    return lookupEntitlementOffer(connection, 0, opcode, oidProduct);
  }

  static CatalogOffer lookupEntitlementOffer(
      Connection connection, int characterId, int opcode, long oidProduct) throws SQLException {
    if (opcode == OP_CASHSHOP_PERIOD_PKG) {
      if (oidProduct > 0L) {
        return lookupOfficialPeriodPackageOffer(connection, oidProduct);
      }
      if (TradeModels.tableExists(connection, "cash_product")) {
        CatalogOffer legacy = lookupCashProductOffer(connection, opcode, 0L);
        if (legacy != null) {
          return legacy;
        }
      }
      return null;
    }
    if (opcode == OP_CASHSHOP_CONTRACT_EXTEND || opcode == OP_CASHSHOP_VIP_STEP_UP) {
      return lookupDirectPurchaseOffer(connection, opcode, oidProduct);
    }
    if (opcode == OP_CASHSHOP_VIP_BOOST) {
      if (oidProduct > 0L) {
        return lookupDirectPurchaseOffer(connection, opcode, oidProduct);
      }
      if (TradeModels.tableExists(connection, "cash_product")) {
        CatalogOffer legacy = lookupCashProductOffer(connection, opcode, 0L);
        if (legacy != null) {
          return legacy;
        }
      }
    }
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

  static boolean isOfficialFreeDirectOffer(
      String sourceTable, long oidProduct, long effectivePrice) {
    return "direct_purchase_product".equals(sourceTable)
        && oidProduct == INTRUSION_RENEW_FREE_OID
        && effectivePrice == 0L;
  }

  static int inferOpcodeFromDirectOid(long oid) {
    if (directSpecFor(OP_CASHSHOP_CONTRACT_EXTEND, oid) != null) {
      return OP_CASHSHOP_CONTRACT_EXTEND;
    }
    if (directSpecFor(OP_CASHSHOP_VIP_STEP_UP, oid) != null) {
      return OP_CASHSHOP_VIP_STEP_UP;
    }
    if (directSpecFor(OP_CASHSHOP_VIP_BOOST, oid) != null) {
      return OP_CASHSHOP_VIP_BOOST;
    }
    if (oid >= INTRUSION_RENEW_FREE_OID && oid <= INTRUSION_RENEW_MAX_OID) {
      return OP_CASHSHOP_RENEW_INTRUSION;
    }
    if (isOfficialPeriodPackage(oid)) {
      return OP_CASHSHOP_PERIOD_PKG;
    }
    if (isCustomPackageOid(oid)) {
      return OP_CASHSHOP_BUY_CUSTOM;
    }
    if (oid >= SOUL_BASE_OID && oid <= SOUL_MAX_OID) {
      return OP_CASHSHOP_EXPAND_SOUL;
    }
    if (oid == PLAYER_SLOT_OID) {
      return OP_CASHSHOP_ADD_PLAYER_SLOT;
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
    return isBankExpandOid(oid) ? OP_CASHSHOP_BANK_EXPAND : 0;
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
        false,
        true,
        oidProduct);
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
      Connection connection, BuyerIdentity buyer, int characterId,
      int opcode, String entitlementKey, CatalogOffer offer) throws SQLException {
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

  private static String buildDirectPurchaseOfferQuery(Set<String> cols) {
    String enabledFilter = cols.contains("enabled") ? " AND enabled = 1" : "";
    return "SELECT product_id, price, COALESCE(discount_price, 0), is_cash_usable, is_gold_usable, "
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
        + colOrDefault(cols, "purchase_interval", "0") + ", "
        + colOrDefault(cols, "limit_product_count", "0")
        + " FROM direct_purchase_product WHERE oid_product = ?" + enabledFilter + " LIMIT 1";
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

  private static CatalogOffer parseAndFilterOffer(
      ResultSet rows, int opcode, Set<String> cols, boolean fromDirectPurchase, long oidProduct)
      throws SQLException {
    String rawProductId = rows.getString(1);
    String productId =
        fromDirectPurchase && (rawProductId == null || rawProductId.isBlank() || "#direct#".equals(rawProductId))
            ? "period_package:" + oidProduct
            : rawProductId;
    long effective = CashShopCatalogPolicy.resolveEffectivePrice(rows.getLong(2), rows.getLong(3));
    boolean cashUsable = rows.getInt(4) == 1;
    boolean goldUsable = rows.getInt(5) == 1;
    String category = rows.getString(6);
    if (effective <= 0L || (!cashUsable && !goldUsable)) {
      return null;
    }
    if (!fromDirectPurchase && !matchesOpcodeWhitelist(opcode, productId, category)) {
      return null;
    }
    return new CatalogOffer(
        new EntitlementOffer(productId, effective, cashUsable),
        category, rows.getInt(7), rows.getInt(8), rows.getInt(9), rows.getInt(10),
        rows.getString(11), rows.getString(12), 0L, rows.getString(13), rows.getString(14),
        rows.getInt(15), rows.getInt(16), rows.getInt(17), rows.getInt(18),
        cols.contains("sold_count"), cols.contains("limit_product_count"),
        fromDirectPurchase, oidProduct);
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
    long basePrice = rows.getLong(2);
    long discount = rows.getLong(3);
    long effective = CashShopCatalogPolicy.resolveEffectivePrice(basePrice, discount);
    boolean cashUsable = rows.getInt(4) == 1;
    boolean goldUsable = rows.getInt(5) == 1;
    boolean allowedFreeIntrusion =
        oidProduct == INTRUSION_RENEW_FREE_OID && basePrice == 0L && discount == 0L;
    if ((effective <= 0L && !allowedFreeIntrusion) || (!cashUsable && !goldUsable)) {
      return null;
    }
    String rawPid = rows.getString(1);
    String productId = (rawPid == null || rawPid.isBlank() || "#direct#".equals(rawPid))
        ? "direct_" + oidProduct : rawPid;
    return new CatalogOffer(
        new EntitlementOffer(productId, effective, cashUsable),
        rows.getString(6), rows.getInt(7), 0, 0, rows.getInt(8), rows.getString(9), rows.getString(10),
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
        + colOrDefault(cols, "min_level", "0", "") + ", "
        + colOrDefault(cols, "max_level", "0", "") + ", "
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
        category, rows.getInt(7), rows.getInt(8), rows.getInt(9), rows.getInt(10),
        rows.getString(11), rows.getString(12), 0L, rows.getString(13), rows.getString(14),
        rows.getInt(15), rows.getInt(16), rows.getInt(17), rows.getInt(18),
        cols.contains("sold_count"), cols.contains("limit_product_count"), false, 0L);
  }

  private static String colOrDefault(Set<String> cols, String name, String fallback) {
    return colOrDefault(cols, name, fallback, "");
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
    return isOfficialPeriodPackage(oid);
  }

  private static boolean isCustomPackageOid(long oid) {
    return oid == 121003953L || oid == 121003956L || oid == 122000932L || oid == 122000933L;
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

  static boolean isOneTimeEntitlement(int opcode) {
    return opcode == OP_CASHSHOP_BUY_BATTLE_PASS || opcode == OP_CASHSHOP_BUY_CUSTOM;
  }

  static boolean hasEntitlementRow(Connection connection, int characterId, String productKey)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_entitlement")) {
      return false;
    }
    return readIntByOwnerAndKey(
        connection,
        "SELECT 1 FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ? LIMIT 1",
        characterId,
        productKey) == 1;
  }

  static int defaultCharLimitForOpcode(int opcode, int offerLimit) {
    if (opcode == OP_CASHSHOP_RENEW_INTRUSION) {
      return 0;
    }
    return offerLimit;
  }

  private static void validatePurchaseLimits(
      Connection connection, long accountId, int characterId,
      int opcode, String entitlementKey, CatalogOffer offer) throws SQLException {
    int charLimit = defaultCharLimitForOpcode(opcode, offer.purchaseLimit());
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

  static int countPurchaseLog(
      Connection connection, String ownerColumn, long ownerId, String productId) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM cash_purchase_log WHERE " + ownerColumn + " = ? AND product_id = ? AND result = 'OK'";
    return readIntByOwnerAndKey(connection, sql, ownerId, productId);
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

  static int readEntitlementQty(Connection connection, int characterId, String productKey)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_entitlement")) {
      return 0;
    }
    String sql = "SELECT quantity FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ?";
    return readIntByOwnerAndKey(connection, sql, characterId, productKey);
  }

  static boolean isWithinSaleWindow(
      String startText, String endText, String limitWeek, String limitTime, LocalDateTime now) {
    return CashShopCatalogPolicy.withinSalePeriod(startText, endText, now)
        && CashShopCatalogPolicy.withinLimitWeek(limitWeek, now.getDayOfWeek())
        && CashShopCatalogPolicy.withinLimitTime(limitTime, now.toLocalTime());
  }

  private static boolean isWithinSaleWindow(CatalogOffer offer, LocalDateTime now) {
    if (offer.salePeriodMicros() < 0L
        || (offer.salePeriodMicros() > 0L
            && offer.salePeriodMicros() < RoleProtocolDefaults.micros(now))) {
      return false;
    }
    return isWithinSaleWindow(
        offer.salePeriodStart(), offer.salePeriodEnd(), offer.limitWeek(), offer.limitTime(), now);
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
