// 【模块职责】角色偏好、权益及可重复增长的玩法计数。
// 【上游入口与下游输出】沿用 P12WaveStateDao 的公共方法和同一个事务通道，SQL 按业务集中。
// 【线程模型与不变量】每次调用归同一条连接；创建、更新和读回保留原始业务定义。
// 【安全修改指南】在隔离的真实 SQLite 上复查正常与回滚，不改角色数值及物品来源。
package org.jfzr.data.dao;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

final class WaveCharacterState {
  private WaveCharacterState() {}

  static void putPreference(
      P12WaveStateDao storage,
      int characterId, String prefKey, String prefValue) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_player_preferences (character_id, pref_key, pref_value, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, pref_key) DO UPDATE SET "
            + "pref_value = excluded.pref_value, updated_at = excluded.updated_at";
    storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, prefKey);
            statement.setString(3, prefValue);
            statement.setLong(4, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  static String getPreference(
      P12WaveStateDao storage,
      int characterId, String prefKey, String fallback) {
    String selectSql =
        "SELECT pref_value FROM p12_player_preferences WHERE character_id = ? AND pref_key = ?";
    return storage.runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, prefKey);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getString(1) : fallback;
            }
          }
        });
  }

  static String getPreferenceReadOnly(
      P12WaveStateDao storage,
      int characterId, String prefKey, String fallback) {
    if (storage == null || storage.database() == null || characterId <= 0) {
      return fallback;
    }
    String selectSql =
        "SELECT pref_value FROM p12_player_preferences WHERE character_id = ? AND pref_key = ?";
    try (var connection = storage.database().open()) {
      if (!org.jfzr.economy.TradeModels.tableExists(connection, "p12_player_preferences")) {
        return fallback;
      }
      try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
        statement.setInt(1, characterId);
        statement.setString(2, prefKey);
        try (ResultSet rows = statement.executeQuery()) {
          return rows.next() ? rows.getString(1) : fallback;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read-only session preference query failed", failure);
    }
  }

  static boolean isAnonymity(org.jfzr.data.Database db, long accountId) {
    if (db == null || accountId <= 0L) {
      return false;
    }
    try (var connection = db.open()) {
      if (!org.jfzr.economy.TradeModels.tableExists(connection, "account_login_profile")) {
        return false;
      }
      try (PreparedStatement query =
          connection.prepareStatement("SELECT is_anonymity FROM account_login_profile WHERE account_id=?")) {
        query.setLong(1, accountId);
        try (ResultSet rows = query.executeQuery()) {
          return rows.next() && rows.getInt(1) != 0;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read account anonymity failed", failure);
    }
  }

  static boolean updateAnonymity(org.jfzr.data.Database db, long accountId, boolean anonymous) {
    if (db == null || accountId <= 0L) {
      return false;
    }
    try (var connection = db.open();
        var write = org.jfzr.feature.WriteTxn.withFiveSecondWait(connection)) {
      if (!org.jfzr.economy.TradeModels.tableExists(connection, "account_login_profile")) {
        return false;
      }
      boolean hasAccountTable = org.jfzr.economy.TradeModels.tableExists(connection, "account");
      String sql =
          hasAccountTable
              ? "INSERT INTO account_login_profile(account_id,is_anonymity) SELECT ?,? WHERE "
                  + "EXISTS(SELECT 1 FROM account WHERE id=?) "
                  + "ON CONFLICT(account_id) DO UPDATE SET is_anonymity=excluded.is_anonymity"
              : "INSERT INTO account_login_profile(account_id,is_anonymity) VALUES(?,?) "
                  + "ON CONFLICT(account_id) DO UPDATE SET is_anonymity=excluded.is_anonymity";
      int updated;
      try (PreparedStatement upsert = connection.prepareStatement(sql)) {
        upsert.setLong(1, accountId);
        upsert.setInt(2, anonymous ? 1 : 0);
        if (hasAccountTable) {
          upsert.setLong(3, accountId);
        }
        updated = upsert.executeUpdate();
      }
      if (updated <= 0) {
        return false;
      }
      write.commit();
      return true;
    } catch (SQLException failure) {
      throw new IllegalStateException("Update account anonymity failed", failure);
    }
  }

  static int grantEntitlement(
      P12WaveStateDao storage,
      int characterId, String productKey, int quantityDelta, long expiresAt) {
    if (quantityDelta <= 0) {
      throw new IllegalArgumentException("quantityDelta must be positive: " + quantityDelta);
    }
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_cashshop_entitlement "
            + "(character_id, product_key, quantity, expires_at, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, product_key) DO UPDATE SET "
            + "quantity = MIN(2147483647, MAX(0, quantity) + excluded.quantity), "
            + "expires_at = MAX(expires_at, excluded.expires_at), "
            + "updated_at = excluded.updated_at RETURNING quantity";
    return storage.runWrite(
        true,
        connection -> {
          int updated;
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, productKey);
            statement.setInt(3, quantityDelta);
            statement.setLong(4, Math.max(0L, expiresAt));
            statement.setLong(5, nowMillis);
            updated = updatedCount(statement);
          }
          if (expiresAt <= 0L
              && org.jfzr.feature.P12ProgressionMiscService.isExtendSkillTabProductKey(productKey)
              && org.jfzr.economy.TradeModels.tableExists(connection, "p12_progression_state")) {
            org.jfzr.feature.P12ProgressionMiscService.grantExtendSkillTab(
                connection, characterId, nowMillis);
          }
          return updated;
        });
  }

  private static int updatedCount(PreparedStatement statement) throws SQLException {
    try (ResultSet changed = statement.executeQuery()) {
      if (!changed.next()) {
        throw new SQLException("state change did not return its new count");
      }
      return Math.toIntExact(changed.getLong(1));
    }
  }

  static void upsertProgressionState(
      P12WaveStateDao storage,
      int characterId, String stateKey, String stateValue, int levelValue) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, level_value = excluded.level_value, "
            + "updated_at = excluded.updated_at";
    storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, stateKey);
            statement.setString(3, stateValue == null ? "" : stateValue);
            statement.setInt(4, levelValue);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }

  static int incrementProgressionLevel(
      P12WaveStateDao storage,
      int characterId, String stateKey, String stateValue, int delta) {
    if (delta < 0) {
      throw new IllegalArgumentException("delta must not be negative: " + delta);
    }
    long nowMillis = System.currentTimeMillis();
    String safeValue = stateValue == null ? "" : stateValue;
    String upsertSql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, "
            + "level_value = MIN(2147483647, MAX(0, level_value) + excluded.level_value), "
            + "updated_at = excluded.updated_at RETURNING level_value";
    return storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, stateKey);
            statement.setString(3, safeValue);
            statement.setInt(4, delta);
            statement.setLong(5, nowMillis);
            return updatedCount(statement);
          }
        });
  }

  static int loadProgressionLevel(
      P12WaveStateDao storage,
      int characterId, String stateKey, int fallback) {
    String selectSql =
        "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    return storage.runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, stateKey);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getInt(1) : fallback;
            }
          }
        });
  }

  static String loadProgressionValue(
      P12WaveStateDao storage,
      int characterId, String stateKey, String fallback) {
    String selectSql =
        "SELECT state_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?";
    return storage.runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, stateKey);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getString(1) : fallback;
            }
          }
        });
  }

  static int loadEventProgress(P12WaveStateDao storage, int characterId, String eventKey) {
    String selectSql =
        "SELECT progress_value FROM p12_event_progress WHERE character_id = ? AND event_key = ?";
    return storage.runRead(
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, eventKey);
            try (ResultSet rows = statement.executeQuery()) {
              return rows.next() ? rows.getInt(1) : 0;
            }
          }
        });
  }

  static int incrementEventProgress(
      P12WaveStateDao storage,
      int characterId, String eventKey, int delta) {
    if (delta < 0) {
      throw new IllegalArgumentException("delta must not be negative: " + delta);
    }
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_event_progress (character_id, event_key, progress_value, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, event_key) DO UPDATE SET "
            + "progress_value = MIN(2147483647, MAX(0, progress_value) + excluded.progress_value), "
            + "updated_at = excluded.updated_at RETURNING progress_value";
    return storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, eventKey);
            statement.setInt(3, delta);
            statement.setLong(4, nowMillis);
            return updatedCount(statement);
          }
        });
  }

  static void upsertAutoBattle(
      P12WaveStateDao storage,
      int characterId, String stageId, String status, int clearCount) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_autobattle_session (character_id, stage_id, status, clear_count, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id) DO UPDATE SET "
            + "stage_id = excluded.stage_id, status = excluded.status, "
            + "clear_count = excluded.clear_count, updated_at = excluded.updated_at";
    storage.runWrite(
        true,
        connection -> {
          try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
            statement.setInt(1, characterId);
            statement.setString(2, stageId);
            statement.setString(3, status);
            statement.setInt(4, clearCount);
            statement.setLong(5, nowMillis);
            statement.executeUpdate();
          }
          return null;
        });
  }
}
