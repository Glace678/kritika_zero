// 【模块职责】依次核对商品上架、职业等级/VIP、销售时段、周期、已购和库存限额。
// 【上游入口与下游输出】CashPurchasePreview 提供当前事务和目录行，输出原协议的原因码、天数与数量。
// 【线程模型与不变量】预览不修改货币、库存或权益，不另开连接；复用购买本身的限额规则。
// 【安全修改指南】真实商品上架与账号可购是两件事；验证售罄、到期、已持有，以及正常可购买项。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.economy.SaleSchedule;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.CashCatalogQueries.CatalogProductRow;
import org.jfzr.feature.CashPurchasePreview.BuyableTarget;
import org.jfzr.feature.P12EntitlementCatalogGuard.CatalogOffer;
import org.jfzr.feature.P12EntitlementTransactions.PrecheckResult;
import org.jfzr.feature.P12EntitlementTransactions.QuotaRule;
import org.jfzr.feature.P12EntitlementTransactions.QuotaState;

final class CashOfferAvailability {
  private CashOfferAvailability() {}

  private static final long DAY_MS = 86_400_000L;
  static final int CONSTRAINT_OK = 0;
  static final int CONSTRAINT_NOT_FOUND = 1;
  static final int CONSTRAINT_OFF_SHELF = 2;
  static final int CONSTRAINT_CLASS_MISMATCH = 3;
  static final int CONSTRAINT_LEVEL_MISMATCH = 4;
  static final int CONSTRAINT_VIP_REQUIRED = 5;
  static final int CONSTRAINT_OUTSIDE_SALE_WINDOW = 6;
  static final int CONSTRAINT_COOLDOWN_ACTIVE = 7;
  static final int CONSTRAINT_SOLD_OUT = 8;
  static final int CONSTRAINT_LIMIT_REACHED = 9;
  static final int CONSTRAINT_ALREADY_OWNED = 10;
  static final int UNLIMITED_REMAIN_QUANTITY = 9999;

  static PrecheckResult entitlement(
      CashPreviewSession session, int characterId, BuyableTarget target) throws SQLException {
    if (!session.cash.exists() && !session.direct.exists()) {
      return new PrecheckResult(target.oidProduct(), false, CONSTRAINT_NOT_FOUND, 0L, 0);
    }
    QuotaRule rule = target.quotaRule();
    boolean isIntrusion = target.opcode() == P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;
    CatalogOffer offer;
    if (isIntrusion) {
      String quotaKey = rule != null ? rule.quotaKey() : "intrusion_shop_renew";
      QuotaState rawState = readQuotaRowIfExists(session, characterId, quotaKey);
      int effectiveUsed =
          rawState.expiresAt() > 0L && rawState.expiresAt() <= session.nowMillis ? 0 : rawState.usedCount();
      offer = P12EntitlementCatalogGuard.lookupIntrusionRenewOffer(session.connection, effectiveUsed + 1);
      if (offer == null) {
        long remainDays = rawState.expiresAt() > session.nowMillis
            ? Math.max(1L, (rawState.expiresAt() - session.nowMillis + DAY_MS - 1L) / DAY_MS) : 0L;
        return new PrecheckResult(target.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, remainDays, 0);
      }
    } else {
      offer =
          P12EntitlementCatalogGuard.lookupEntitlementOffer(
              session.connection, characterId, target.opcode(), target.oidProduct());
      if (offer == null || offer.base().price() <= 0L) {
        return new PrecheckResult(target.oidProduct(), false, CONSTRAINT_NOT_FOUND, 0L, 0);
      }
    }
    CatalogProductRow row = catalogRowFromOffer(session, target.oidProduct(), offer);
    return catalogRow(session, characterId, row, target);
  }

  private static CatalogProductRow catalogRowFromOffer(
      CashPreviewSession session, long oidProduct, CatalogOffer offer) throws SQLException {
    int sold = 0;
    int limit = offer.limitProductCount();
    if (offer.hasSoldCount() && offer.hasLimitProductCount()) {
      int[] stock = readGlobalStock(session.connection, offer);
      sold = stock[0];
      limit = stock[1];
    }
    return new CatalogProductRow(
        offer.directPurchase() ? "direct_purchase_product" : "cash_product",
        oidProduct > 0L ? oidProduct : offer.oidProduct(),
        offer.base().productId(),
        offer.category(),
        offer.base().price(),
        true,
        offer.base().cashCurrency(),
        !offer.base().cashCurrency(),
        offer.usableClass(),
        offer.minLevel(),
        offer.maxLevel(),
        offer.isBuyableVip(),
        offer.salePeriodStart(),
        offer.salePeriodEnd(),
        offer.salePeriodMicros(),
        offer.limitWeek(),
        offer.limitTime(),
        offer.purchaseLimit(),
        offer.accountMaxQuantity(),
        offer.purchaseInterval(),
        limit,
        sold,
        offer.hasSoldCount(),
        offer.hasLimitProductCount());
  }

  static PrecheckResult catalogRow(
      CashPreviewSession session, int characterId, CatalogProductRow row, BuyableTarget entitlement)
      throws SQLException {
    QuotaRule rule = entitlement != null ? entitlement.quotaRule() : null;
    long quotaRemainDays = 0L;
    QuotaState quotaState = null;
    if (rule != null) {
      quotaState = readQuotaRowIfExists(session, characterId, rule.quotaKey());
      quotaRemainDays = computeRemainDays(quotaState.expiresAt(), session.nowMillis);
    }
    if (row.limitProductCount() < 0
        || (row.limitProductCount() > 0 && !row.hasSoldCount())) {
      return new PrecheckResult(row.oidProduct(), false, CONSTRAINT_SOLD_OUT, quotaRemainDays, 0);
    }
    int baseFailure = checkBasicAvailability(session, row);
    if (baseFailure != CONSTRAINT_OK) {
      return new PrecheckResult(row.oidProduct(), false, baseFailure, quotaRemainDays, 0);
    }
    CashShopCatalogPolicy.CooldownResult cooldown =
        CashShopCatalogPolicy.evaluatePurchaseCooldown(
            session.connection,
            session.buyer.accountId(),
            characterId,
            row.logProductKey(),
            row.purchaseInterval(),
            session.nowDateTime,
            session.logCols);
    if (!cooldown.allowed()) {
      long remainDays = Math.max(quotaRemainDays, cooldown.remainDays());
      return new PrecheckResult(
          row.oidProduct(), false, CONSTRAINT_COOLDOWN_ACTIVE, remainDays, 0);
    }
    if (entitlement != null
        && P12EntitlementCatalogGuard.isOneTimeEntitlement(entitlement.opcode())
        && P12EntitlementCatalogGuard.hasEntitlementRow(
            session.connection, characterId, entitlement.entitlementKey())) {
      return new PrecheckResult(
          row.oidProduct(), false, CONSTRAINT_ALREADY_OWNED, quotaRemainDays, 0);
    }
    if (rule != null && rule.rejectWhileActive() && quotaState.expiresAt() > session.nowMillis) {
      return new PrecheckResult(
          row.oidProduct(), false, CONSTRAINT_ALREADY_OWNED, quotaRemainDays, 0);
    }
    int stepUpFailure = checkVipStepUpTransition(session, row, entitlement);
    if (stepUpFailure != CONSTRAINT_OK) {
      return new PrecheckResult(row.oidProduct(), false, stepUpFailure, quotaRemainDays, 0);
    }
    return evaluateStockAndLimitsInSession(
        session, characterId, row, entitlement, quotaState, quotaRemainDays);
  }

  private static int checkVipStepUpTransition(
      CashPreviewSession session, CatalogProductRow row, BuyableTarget entitlement)
      throws SQLException {
    if (entitlement == null
        || entitlement.opcode() != P12EconomyService.OP_CASHSHOP_VIP_STEP_UP) {
      return CONSTRAINT_OK;
    }
    var spec = P12EntitlementCatalogGuard.directSpecFor(entitlement.opcode(), row.oidProduct());
    if (spec == null || spec.targetVipStep() <= 0) {
      return CONSTRAINT_NOT_FOUND;
    }
    if (!TradeModels.tableExists(session.connection, "account_vip")) {
      return CONSTRAINT_VIP_REQUIRED;
    }
    int currentStep = readAccountVipStep(session.connection, session.buyer.accountId());
    if (currentStep >= spec.targetVipStep()) {
      return CONSTRAINT_ALREADY_OWNED;
    }
    return currentStep == spec.targetVipStep() - 1 ? CONSTRAINT_OK : CONSTRAINT_VIP_REQUIRED;
  }

  private static int readAccountVipStep(Connection connection, long accountId) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT vip_step FROM account_vip WHERE account_id = ?")) {
      stmt.setLong(1, accountId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 1;
      }
    }
  }

  private static int checkBasicAvailability(CashPreviewSession session, CatalogProductRow row)
      throws SQLException {
    boolean priceAllowed =
        row.effectivePrice() > 0L
            || P12EntitlementCatalogGuard.isOfficialFreeDirectOffer(
                row.sourceTable(), row.oidProduct(), row.effectivePrice());
    if (!row.onShelf() || !priceAllowed || (!row.cashUsable() && !row.goldUsable())) {
      return CONSTRAINT_OFF_SHELF;
    }
    if (row.usableClass() != 0
        && (!session.buyer.hasClassColumn() || session.buyer.classId() != row.usableClass())) {
      return CONSTRAINT_CLASS_MISMATCH;
    }
    if (!CashShopCatalogPolicy.withinLevelRange(
        session.buyer.level(), session.buyer.hasLevelColumn(), row.minLevel(), row.maxLevel())) {
      return CONSTRAINT_LEVEL_MISMATCH;
    }
    if (row.isBuyableVip() != 0 && !session.isVipActive()) {
      return CONSTRAINT_VIP_REQUIRED;
    }
    boolean windowOk =
        CashShopCatalogPolicy.withinSalePeriod(
                row.salePeriodStart(), row.salePeriodEnd(), session.nowDateTime)
            && (!"direct_purchase_product".equals(row.sourceTable())
                || CashShopCatalogPolicy.withinSalePeriodMicros(
                    row.salePeriodMicros(), session.nowDateTime));
    if (!windowOk
        || !SaleSchedule.allows(row.limitWeek(), row.limitTime(), session.nowDateTime)) {
      return CONSTRAINT_OUTSIDE_SALE_WINDOW;
    }
    return CONSTRAINT_OK;
  }

  private static PrecheckResult evaluateStockAndLimitsInSession(
      CashPreviewSession session,
      int characterId,
      CatalogProductRow row,
      BuyableTarget entitlement,
      QuotaState quotaState,
      long quotaRemainDays)
      throws SQLException {
    int remainQty = UNLIMITED_REMAIN_QUANTITY;
    if (row.hasSoldCount() && row.hasLimitProductCount() && row.limitProductCount() > 0) {
      int stockRemain = row.limitProductCount() - row.soldCount();
      if (stockRemain <= 0) {
        return new PrecheckResult(row.oidProduct(), false, CONSTRAINT_SOLD_OUT, quotaRemainDays, 0);
      }
      remainQty = Math.min(remainQty, stockRemain);
    }
    int opcode = entitlement != null ? entitlement.opcode() : 0;
    int charLimit = P12EntitlementCatalogGuard.defaultCharLimitForOpcode(opcode, row.purchaseLimit());
    if (charLimit > 0) {
      int bought = readCharacterBoughtCount(session, characterId, row, entitlement);
      if (bought >= charLimit) {
        return new PrecheckResult(row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
      }
      remainQty = Math.min(remainQty, charLimit - bought);
    }
    if (row.accountMaxQuantity() > 0) {
      if (!session.hasPurchaseLog) {
        return new PrecheckResult(row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
      }
      int acctBought =
          P12EntitlementCatalogGuard.countPurchaseLog(
              session.connection, "account_id", session.buyer.accountId(), row.logProductKey());
      if (acctBought >= row.accountMaxQuantity()) {
        return new PrecheckResult(row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
      }
      remainQty = Math.min(remainQty, row.accountMaxQuantity() - acctBought);
    }
    QuotaRule rule = entitlement != null ? entitlement.quotaRule() : null;
    if (opcode == P12EconomyService.OP_CASHSHOP_ADD_PLAYER_SLOT) {
      int defaultMax = rule != null ? rule.defaultMaxCount() : 8;
      int accountSlotLimit = P12EntitlementTransactions.effectiveMaxCount(defaultMax, row.accountMaxQuantity());
      int accountUsed = P12EntitlementTransactions.countAccountPlayerSlotsInTx(session.connection, session.buyer.accountId());
      if (accountSlotLimit > 0 && accountUsed >= accountSlotLimit) {
        return new PrecheckResult(
            row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
      }
      if (accountSlotLimit > 0) {
        remainQty = Math.min(remainQty, accountSlotLimit - accountUsed);
      }
    }
    if (rule != null) {
      boolean isIntrusion = opcode == P12EconomyService.OP_CASHSHOP_RENEW_INTRUSION;
      int effectiveUsed =
          isIntrusion && quotaState.expiresAt() > 0L && quotaState.expiresAt() <= session.nowMillis
              ? 0
              : quotaState.usedCount();
      if (isIntrusion
          && row.oidProduct() == P12EntitlementCatalogGuard.INTRUSION_RENEW_FREE_OID
          && effectiveUsed > 0) {
        return new PrecheckResult(
            row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
      }
      int maxCount = P12EntitlementTransactions.effectiveMaxCount(rule.defaultMaxCount(), row.purchaseLimit());
      if (maxCount > 0) {
        int quotaRemain = maxCount - effectiveUsed;
        if (quotaRemain <= 0) {
          return new PrecheckResult(
              row.oidProduct(), false, CONSTRAINT_LIMIT_REACHED, quotaRemainDays, 0);
        }
        remainQty = Math.min(remainQty, quotaRemain);
      }
    }
    if (entitlement != null && P12EntitlementCatalogGuard.isOneTimeEntitlement(opcode)) {
      remainQty = Math.min(remainQty, 1);
    }
    return new PrecheckResult(row.oidProduct(), true, CONSTRAINT_OK, quotaRemainDays, remainQty);
  }

  private static int readCharacterBoughtCount(
      CashPreviewSession session, int characterId, CatalogProductRow row, BuyableTarget entitlement)
      throws SQLException {
    if (session.hasPurchaseLog) {
      return P12EntitlementCatalogGuard.countPurchaseLog(
          session.connection, "character_id", characterId, row.logProductKey());
    }
    if (entitlement != null) {
      return P12EntitlementCatalogGuard.readEntitlementQty(
          session.connection, characterId, entitlement.entitlementKey());
    }
    return 0;
  }

  private static long computeRemainDays(long expiresAt, long now) {
    if (expiresAt <= now) {
      return 0L;
    }
    return Math.max(1L, (expiresAt - now + DAY_MS - 1L) / DAY_MS);
  }

  private static int[] readGlobalStock(Connection connection, CatalogOffer offer) throws SQLException {
    String table = offer.directPurchase() ? "direct_purchase_product" : "cash_product";
    String keyCol = offer.directPurchase() ? "oid_product" : "product_id";
    String sql =
        "SELECT COALESCE(sold_count, 0), COALESCE(limit_product_count, 0)"
            + " FROM " + table + " WHERE " + keyCol + " = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (offer.directPurchase()) {
        stmt.setLong(1, offer.oidProduct());
      } else {
        stmt.setString(1, offer.base().productId());
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? new int[] {rows.getInt(1), rows.getInt(2)} : new int[] {0, 0};
      }
    }
  }

  private static QuotaState readQuotaRowIfExists(
      CashPreviewSession session, int characterId, String quotaKey) throws SQLException {
    if (!session.hasQuotaTable) {
      return new QuotaState(quotaKey, 0, 0, 0L);
    }
    return P12EntitlementTransactions.readQuotaRow(session.connection, characterId, quotaKey);
  }
}
