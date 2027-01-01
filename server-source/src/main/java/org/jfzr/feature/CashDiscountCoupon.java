// 【模块职责】已持折扣券的核价、交付与核销。
// 【事务约定】复用调用方传入的 Connection，不另开事务或改变价格、资格与奖励规则。

package org.jfzr.feature;

import java.sql.Statement;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EntitlementCatalogGuard.BuyerIdentity;

final class CashDiscountCoupon {
  private CashDiscountCoupon() {}

  private record HeldCouponRow(long allowedOid, int discountRate, long expiresAt, String status) {}

  private static HeldCouponRow loadHeldCouponInTx(
      Connection connection, int characterId, long couponId) throws SQLException {
    String sql =
        "SELECT target_oid_product, discount_rate, expires_at, status FROM p12_cashshop_coupon"
            + " WHERE coupon_id = ? AND character_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, couponId);
      stmt.setInt(2, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Discount coupon not found");
        }
        return new HeldCouponRow(
            rows.getLong(1), rows.getInt(2), rows.getLong(3), rows.getString(4));
      }
    }
  }

  static boolean useDiscountCouponInTx(
      Connection connection, int characterId, long couponId, long targetOidProduct, long now)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "account")
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.tableExists(connection, "cash_product")
        || !TradeModels.tableExists(connection, "character_cash_storage")) {
      throw new BusinessRejectionException("Economy tables unavailable");
    }
    HeldCouponRow coupon = loadHeldCouponInTx(connection, characterId, couponId);
    if (!"AVAILABLE".equals(coupon.status())
        || (coupon.expiresAt() > 0L && coupon.expiresAt() <= now)
        || coupon.discountRate() < 0
        || coupon.discountRate() > 100) {
      throw new BusinessRejectionException("Discount coupon unavailable or expired");
    }
    if (coupon.allowedOid() > 0L
        && targetOidProduct > 0L
        && coupon.allowedOid() != targetOidProduct) {
      throw new BusinessRejectionException("Discount coupon not applicable to product");
    }
    long effectiveOid = targetOidProduct > 0L ? targetOidProduct : coupon.allowedOid();
    if (effectiveOid <= 0L) {
      throw new BusinessRejectionException("Discount coupon requires target product");
    }
    BuyerIdentity buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    FeatureDb.Product product =
        CashCatalogQueries.queryProductDetail(
            connection, buyer.accountId(), buyer.classId(), effectiveOid);
    if (product == null || product.isCashUsable() == 0) {
      throw new BusinessRejectionException("Discount coupon target product unavailable");
    }
    long catalogPrice =
        CashShopCatalogPolicy.resolveEffectivePrice(product.price(), product.discountPrice());
    if (catalogPrice <= 0L) {
      throw new BusinessRejectionException("Invalid discount coupon target price");
    }
    long discountedPrice = Math.max(1L, (catalogPrice * (100L - coupon.discountRate())) / 100L);
    settleAndDeliverDiscountCouponInTx(
        connection, buyer.accountId(), characterId, couponId, effectiveOid, product, discountedPrice, now);
    return true;
  }

  private static void settleAndDeliverDiscountCouponInTx(
      Connection connection,
      long accountId,
      int characterId,
      long couponId,
      long effectiveOid,
      FeatureDb.Product product,
      long discountedPrice,
      long now)
      throws SQLException {
    P12EntitlementTransactions.EntitlementOffer debitOffer = new P12EntitlementTransactions.EntitlementOffer(product.productId(), discountedPrice, true);
    long balanceAfter = P12EntitlementTransactions.deductCurrency(connection, accountId, characterId, debitOffer);
    CashPurchaseJournal.recordGoldLedgerInTx(
        connection,
        accountId,
        characterId,
        P12EconomyService.OP_CASHSHOP_USE_COUPON,
        debitOffer,
        balanceAfter);
    markCouponUsedInTx(connection, characterId, couponId, effectiveOid, now);
    String rewardItemId =
        product.itemId() != null && !product.itemId().isBlank()
            ? product.itemId()
            : product.productId();
    long fallbackItemRowId = product.itemRowId() > 0L ? product.itemRowId() : effectiveOid;
    CashShopStore.grantStorageRewardInTx(
        connection,
        characterId,
        fallbackItemRowId,
        rewardItemId,
        product.productId(),
        Math.max(1, product.itemCount()));
    long purchaseLogId =
        CashPurchaseJournal.logCashPurchaseInTx(
            connection, accountId, characterId, product.productId(), discountedPrice, balanceAfter);
    if (purchaseLogId > 0L && discountedPrice > 0L) {
      P12EntitlementTransactions.recordPointRebateInTx(
          connection, purchaseLogId, accountId, characterId, effectiveOid, discountedPrice, now);
    }
  }

  private static void markCouponUsedInTx(
      Connection connection, int characterId, long couponId, long effectiveOid, long now)
      throws SQLException {
    String updateSql =
        "UPDATE p12_cashshop_coupon SET status = 'USED', used_at = ?, used_oid_product = ?"
            + " WHERE coupon_id = ? AND character_id = ? AND status = 'AVAILABLE'";
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setLong(1, now);
      stmt.setLong(2, effectiveOid);
      stmt.setLong(3, couponId);
      stmt.setInt(4, characterId);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Discount coupon already consumed");
      }
    }
  }

  private static final Map<Database, Boolean> COUPON_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  private static void ensureCouponSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(COUPON_SCHEMA_READY.get(db))) {
      return;
    }
    stateDao.runAtomic(
        true,
        connection -> {
          try (Statement st = connection.createStatement()) {
            st.execute(
                "CREATE TABLE IF NOT EXISTS p12_cashshop_coupon ("
                    + "coupon_id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + "character_id INTEGER NOT NULL,"
                    + "target_oid_product INTEGER NOT NULL DEFAULT 0,"
                    + "discount_rate INTEGER NOT NULL DEFAULT 0,"
                    + "expires_at INTEGER NOT NULL DEFAULT 0,"
                    + "status TEXT NOT NULL DEFAULT 'AVAILABLE',"
                    + "used_at INTEGER NOT NULL DEFAULT 0,"
                    + "used_oid_product INTEGER NOT NULL DEFAULT 0)");
          }
          return null;
        });
    COUPON_SCHEMA_READY.put(db, Boolean.TRUE);
  }

  static boolean useDiscountCouponAtomic(
      P12WaveStateDao stateDao, int characterId, long couponId, long targetOidProduct) {
    if (stateDao == null
        || characterId <= 0
        || couponId <= 0L
        || !P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao)) {
      return false;
    }
    ensureCouponSchema(stateDao);
    P12EntitlementTransactions.ensurePointLedgerSchema(stateDao);
    long now = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(
          true,
          connection ->
              useDiscountCouponInTx(connection, characterId, couponId, targetOidProduct, now));
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }
}
