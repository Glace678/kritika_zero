// 【模块职责】权益数量、期限、配额与角色扩容状态。
// 【事务约定】复用调用方传入的 Connection，不另开事务或改变价格、资格与奖励规则。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EntitlementCatalogGuard.CatalogOffer;

final class CashEntitlementState {
  private CashEntitlementState() {}

  static void upsertDailyQuotaInTx(
      Connection connection,
      int characterId,
      String quotaKey,
      int usedCount,
      int maxCount,
      long expiresAt,
      long now)
      throws SQLException {
    String sql =
        "INSERT INTO p12_cashshop_quota(character_id, quota_key, used_count, max_count,"
            + " last_purchased_at, expires_at, updated_at) VALUES(?, ?, ?, ?, ?, ?, ?)"
            + " ON CONFLICT(character_id, quota_key) DO UPDATE SET"
            + " used_count = excluded.used_count,"
            + " max_count = CASE WHEN excluded.max_count > 0 THEN excluded.max_count ELSE max_count END,"
            + " last_purchased_at = excluded.last_purchased_at,"
            + " expires_at = excluded.expires_at,"
            + " updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, quotaKey);
      stmt.setInt(3, Math.max(0, usedCount));
      stmt.setInt(4, Math.max(0, maxCount));
      stmt.setLong(5, now);
      stmt.setLong(6, Math.max(0L, expiresAt));
      stmt.setLong(7, now);
      stmt.executeUpdate();
    }
  }

  static void setProgressionInTx(
      Connection connection, int characterId, String stateKey, int levelValue, long now)
      throws SQLException {
    String upsert =
        "INSERT INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at)"
            + " VALUES(?, ?, 'EXP', ?, ?) ON CONFLICT(character_id, state_key) DO UPDATE SET"
            + " level_value = excluded.level_value, updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsert)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, stateKey);
      stmt.setInt(3, levelValue);
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
  }

  static void enforceQuotaInTx(
      Connection connection,
      int characterId,
      CatalogOffer offer,
      P12EntitlementTransactions.QuotaRule quotaRule,
      long now)
      throws SQLException {
    if (quotaRule == null) {
      return;
    }
    P12EntitlementTransactions.QuotaState current = P12EntitlementTransactions.readQuotaRow(connection, characterId, quotaRule.quotaKey());
    int maxCount = P12EntitlementTransactions.effectiveMaxCount(quotaRule.defaultMaxCount(), offer.purchaseLimit());
    if (maxCount > 0 && current.usedCount() >= maxCount) {
      throw new BusinessRejectionException("Character quota limit reached");
    }
    if (quotaRule.rejectWhileActive() && current.expiresAt() > now) {
      throw new BusinessRejectionException("Period entitlement already active");
    }
  }

  static void upsertQuotaInTx(
      Connection connection,
      int characterId,
      String quotaKey,
      int maxCount,
      long expiresAt,
      long now)
      throws SQLException {
    String sql =
        "INSERT INTO p12_cashshop_quota(character_id, quota_key, used_count, max_count,"
            + " last_purchased_at, expires_at, updated_at) VALUES(?, ?, 1, ?, ?, ?, ?)"
            + " ON CONFLICT(character_id, quota_key) DO UPDATE SET"
            + " used_count = used_count + 1,"
            + " max_count = CASE WHEN excluded.max_count > 0 THEN excluded.max_count ELSE max_count END,"
            + " last_purchased_at = excluded.last_purchased_at,"
            + " expires_at = MAX(expires_at, excluded.expires_at),"
            + " updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, quotaKey);
      stmt.setInt(3, Math.max(0, maxCount));
      stmt.setLong(4, now);
      stmt.setLong(5, Math.max(0L, expiresAt));
      stmt.setLong(6, now);
      stmt.executeUpdate();
    }
  }

  static int readProgressionLevelInTx(
      Connection connection, int characterId, String stateKey) throws SQLException {
    String sql =
        "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, stateKey);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  static void syncOptionalSoulCapacityColumnsInTx(
      Connection connection, int characterId, int baseCapacity, int finalCapacity)
      throws SQLException {
    if (P12EntitlementTransactions.hasTableColumn(connection, "game_character", "soul_capacity")) {
      String sql =
          "UPDATE game_character SET soul_capacity = MAX(COALESCE(soul_capacity, ?), ?) WHERE id = ?";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, baseCapacity);
        stmt.setInt(2, finalCapacity);
        stmt.setInt(3, characterId);
        stmt.executeUpdate();
      }
    }
    if (TradeModels.tableExists(connection, "character_inventory_expansion")
        && P12EntitlementTransactions.hasTableColumn(connection, "character_inventory_expansion", "soul_capacity")) {
      String sql =
          "UPDATE character_inventory_expansion"
              + " SET soul_capacity = MAX(COALESCE(soul_capacity, ?), ?) WHERE character_id = ?";
      try (PreparedStatement stmt = connection.prepareStatement(sql)) {
        stmt.setInt(1, baseCapacity);
        stmt.setInt(2, finalCapacity);
        stmt.setInt(3, characterId);
        stmt.executeUpdate();
      }
    }
  }

  static long resolveEffectiveExpiresAt(
      Connection connection,
      long accountId,
      int characterId,
      int opcode,
      String entitlementKey,
      P12EntitlementTransactions.QuotaRule quotaRule,
      long expiresAt,
      long durationMs,
      long now)
      throws SQLException {
    if (durationMs <= 0L) {
      return expiresAt;
    }
    long existing = readEntitlementExpiresAt(connection, characterId, entitlementKey);
    if (quotaRule != null) {
      P12EntitlementTransactions.QuotaState quotaState = P12EntitlementTransactions.readQuotaRow(connection, characterId, quotaRule.quotaKey());
      existing = Math.max(existing, quotaState.expiresAt());
    }
    if (opcode == P12EconomyService.OP_CASHSHOP_VIP_BOOST) {
      long accountVipBoostExpMs = P12CashShop.readAccountVipBoostExpireMs(connection, accountId);
      existing = Math.max(existing, accountVipBoostExpMs);
    }
    return Math.max(existing, now) + durationMs;
  }

  static long readEntitlementExpiresAt(
      Connection connection, int characterId, String productKey) throws SQLException {
    String sql =
        "SELECT expires_at FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, productKey);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  static int upsertEntitlementInTx(
      Connection connection, int characterId, String productKey, long expiresAt)
      throws SQLException {
    long now = System.currentTimeMillis();
    String upsert =
        "INSERT INTO p12_cashshop_entitlement(character_id, product_key, quantity, expires_at, updated_at)"
            + " VALUES(?, ?, 1, ?, ?) ON CONFLICT(character_id, product_key) DO UPDATE SET"
            + " quantity = quantity + 1, expires_at = MAX(expires_at, excluded.expires_at),"
            + " updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsert)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, productKey);
      stmt.setLong(3, Math.max(0L, expiresAt));
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
    try (PreparedStatement lookup =
        connection.prepareStatement(
            "SELECT quantity FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ?")) {
      lookup.setInt(1, characterId);
      lookup.setString(2, productKey);
      try (ResultSet rows = lookup.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 1;
      }
    }
  }

  static void upsertPreferenceInTx(
      Connection connection, int characterId, String prefKey, String prefValue) throws SQLException {
    long now = System.currentTimeMillis();
    String upsert =
        "INSERT INTO p12_player_preferences(character_id, pref_key, pref_value, updated_at)"
            + " VALUES(?, ?, ?, ?) ON CONFLICT(character_id, pref_key) DO UPDATE SET"
            + " pref_value = excluded.pref_value, updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsert)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, prefKey);
      stmt.setString(3, prefValue);
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
  }
}
