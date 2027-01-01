// 【模块职责】分期礼包的排期、领取与交付。
// 【事务约定】复用调用方传入的 Connection，不另开事务或改变价格、资格与奖励规则。

package org.jfzr.feature;

import java.time.LocalDate;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EntitlementCatalogGuard.PeriodPackageSpec;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EntitlementCatalogGuard.BuyerIdentity;

final class CashPeriodRewards {
  private CashPeriodRewards() {}

  private record PendingScheduleRow(long id, long oidProduct, int periodIndex, String rewardSpec) {}

  static void expireOldPeriodSchedulesInTx(
      Connection connection, long accountId, int characterId, long oidProduct, String newPurchaseId)
      throws SQLException {
    String sql =
        "UPDATE p12_period_package_schedule SET claimed_at = -1"
            + " WHERE account_id = ? AND character_id = ? AND oid_product = ?"
            + " AND purchase_id <> ? AND claimed_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setLong(3, oidProduct);
      stmt.setString(4, newPurchaseId);
      stmt.executeUpdate();
    }
  }

  static int claimPeriodPackageRewardInTx(
      Connection connection,
      int characterId,
      long oidProduct,
      int requestedPeriod,
      String today,
      long now)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return P12EntitlementTransactions.CLAIM_ERR_NOT_OWNED;
    }
    BuyerIdentity buyer;
    try {
      buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    } catch (BusinessRejectionException missing) {
      return P12EntitlementTransactions.CLAIM_ERR_NOT_OWNED;
    }
    if (!hasAnyScheduleRow(connection, buyer.accountId(), characterId, oidProduct)) {
      return P12EntitlementTransactions.CLAIM_ERR_NOT_OWNED;
    }
    PendingScheduleRow row =
        findNextClaimablePeriod(
            connection, buyer.accountId(), characterId, oidProduct, requestedPeriod, today);
    if (row == null) {
      return P12EntitlementTransactions.CLAIM_ERR_NO_PENDING_PERIOD;
    }
    long expiresAt =
        CashEntitlementState.readEntitlementExpiresAt(connection, characterId, "period_package:" + row.oidProduct());
    if (expiresAt <= 0L || expiresAt <= now) {
      return P12EntitlementTransactions.CLAIM_ERR_EXPIRED;
    }
    if (!markPeriodClaimedInTx(connection, row.id(), buyer.accountId(), characterId, now)) {
      return P12EntitlementTransactions.CLAIM_ERR_NO_PENDING_PERIOD;
    }
    deliverPeriodRewardInTx(connection, characterId, row);
    return P12EntitlementTransactions.CLAIM_OK;
  }

  private static boolean hasAnyScheduleRow(
      Connection connection, long accountId, int characterId, long oidProduct) throws SQLException {
    String sql =
        oidProduct > 0L
            ? "SELECT 1 FROM p12_period_package_schedule"
                + " WHERE account_id = ? AND character_id = ? AND oid_product = ? LIMIT 1"
            : "SELECT 1 FROM p12_period_package_schedule"
                + " WHERE account_id = ? AND character_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      if (oidProduct > 0L) {
        stmt.setLong(3, oidProduct);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static PendingScheduleRow findNextClaimablePeriod(
      Connection connection,
      long accountId,
      int characterId,
      long oidProduct,
      int requestedPeriod,
      String today)
      throws SQLException {
    StringBuilder sql =
        new StringBuilder(
            "SELECT s.id, s.oid_product, s.period_index, s.reward_spec"
                + " FROM p12_period_package_schedule s"
                + " WHERE s.account_id = ? AND s.character_id = ? AND s.claimed_at IS NULL"
                + " AND s.unlock_day <= ?"
                + " AND s.purchase_id = ("
                + "   SELECT s2.purchase_id FROM p12_period_package_schedule s2"
                + "   WHERE s2.account_id = s.account_id"
                + "     AND s2.character_id = s.character_id"
                + "     AND s2.oid_product = s.oid_product"
                + "   ORDER BY s2.created_at DESC, s2.id DESC LIMIT 1"
                + " )");
    if (oidProduct > 0L) {
      sql.append(" AND s.oid_product = ?");
    }
    if (requestedPeriod > 0) {
      sql.append(" AND s.period_index = ?");
    }
    sql.append(" ORDER BY s.period_index ASC, s.id ASC LIMIT 1");
    try (PreparedStatement stmt = connection.prepareStatement(sql.toString())) {
      int idx = 1;
      stmt.setLong(idx++, accountId);
      stmt.setInt(idx++, characterId);
      stmt.setString(idx++, today);
      if (oidProduct > 0L) {
        stmt.setLong(idx++, oidProduct);
      }
      if (requestedPeriod > 0) {
        stmt.setInt(idx, requestedPeriod);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new PendingScheduleRow(
            rows.getLong(1), rows.getLong(2), rows.getInt(3), rows.getString(4));
      }
    }
  }

  private static boolean markPeriodClaimedInTx(
      Connection connection, long scheduleId, long accountId, int characterId, long now)
      throws SQLException {
    String sql =
        "UPDATE p12_period_package_schedule SET claimed_at = ?"
            + " WHERE id = ? AND account_id = ? AND character_id = ? AND claimed_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, now);
      stmt.setLong(2, scheduleId);
      stmt.setLong(3, accountId);
      stmt.setInt(4, characterId);
      return stmt.executeUpdate() == 1;
    }
  }

  private static void deliverPeriodRewardInTx(
      Connection connection, int characterId, PendingScheduleRow row) throws SQLException {
    String spec = row.rewardSpec() == null ? "" : row.rewardSpec().trim();
    String[] parts = spec.split(":");
    if (parts.length != 3 || !"CASH_STORAGE".equals(parts[0])) {
      throw new BusinessRejectionException("Unsupported period package reward spec");
    }
    int qty;
    try {
      qty = Integer.parseInt(parts[2]);
    } catch (NumberFormatException invalid) {
      throw new BusinessRejectionException("Invalid period package reward quantity");
    }
    CashShopStore.grantStorageRewardInTx(
        connection,
        characterId,
        row.oidProduct(),
        parts[1],
        "period_package:" + row.oidProduct(),
        qty);
  }

  static void insertPeriodPackageScheduleInTx(
      Connection connection,
      int characterId,
      long oidProduct,
      PeriodPackageSpec spec,
      long now)
      throws SQLException {
    BuyerIdentity buyer = P12EntitlementCatalogGuard.resolveBuyer(connection, characterId);
    String purchaseId = characterId + ":" + oidProduct + ":" + now + ":" + System.nanoTime();
    expireOldPeriodSchedulesInTx(connection, buyer.accountId(), characterId, oidProduct, purchaseId);
    LocalDate startDay = DailyGrants.businessDay();
    String sql =
        "INSERT INTO p12_period_package_schedule"
            + "(purchase_id, account_id, character_id, oid_product, period_index,"
            + " unlock_day, reward_spec, claimed_at, created_at)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, NULL, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int period = 1; period <= spec.periodDays(); period++) {
        stmt.setString(1, purchaseId);
        stmt.setLong(2, buyer.accountId());
        stmt.setInt(3, characterId);
        stmt.setLong(4, oidProduct);
        stmt.setInt(5, period);
        stmt.setString(6, startDay.plusDays(period - 1L).toString());
        stmt.setString(7, spec.rewardSpec());
        stmt.setLong(8, now);
        stmt.executeUpdate();
      }
    }
  }

  static int claimPeriodPackageRewardAtomic(
      P12WaveStateDao stateDao, int characterId, long oidProduct, int requestedPeriod) {
    if (stateDao == null || characterId <= 0) {
      return P12EntitlementTransactions.CLAIM_ERR_NOT_OWNED;
    }
    P12EntitlementTransactions.ensureQuotaSchema(stateDao);
    long now = System.currentTimeMillis();
    String today = DailyGrants.businessDay().toString();
    try {
      return stateDao.runAtomic(
          true,
          connection ->
              claimPeriodPackageRewardInTx(
                  connection, characterId, oidProduct, requestedPeriod, today, now));
    } catch (BusinessRejectionException rejected) {
      return P12EntitlementTransactions.CLAIM_ERR_DELIVERY_FAILED;
    }
  }
}
