package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;

/**
 * Isolated SQLite WAL persistence DAO for Phase 12 Waves 1-5 business state.
 *
 * <p>Schema tables ({@code p12_wave_audit_log}, {@code p12_player_preferences},
 * {@code p12_friend_relation}, {@code p12_cash_exchange_order}) are created idempotently
 * via {@code CREATE TABLE IF NOT EXISTS} so stock saves remain 100% untouched.
 */
public final class P12WaveStateDao {
  private final Database database;

  public P12WaveStateDao(Database inputDatabase) {
    this.database = inputDatabase;
  }

  public void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p12_wave_audit_log ("
              + "character_id INTEGER NOT NULL,"
              + "wave INTEGER NOT NULL,"
              + "system_name TEXT NOT NULL,"
              + "c2s_opcode INTEGER NOT NULL,"
              + "s2c_opcode INTEGER NOT NULL,"
              + "hit_count INTEGER NOT NULL DEFAULT 1,"
              + "last_body_bytes INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, c2s_opcode))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p12_player_preferences ("
              + "character_id INTEGER NOT NULL,"
              + "pref_key TEXT NOT NULL,"
              + "pref_value TEXT NOT NULL,"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, pref_key))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p12_friend_relation ("
              + "character_id INTEGER NOT NULL,"
              + "target_name TEXT NOT NULL,"
              + "relation_type TEXT NOT NULL,"
              + "memo TEXT NOT NULL DEFAULT '',"
              + "updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY (character_id, target_name))");
      statement.execute(
          "CREATE TABLE IF NOT EXISTS p12_cash_exchange_order ("
              + "order_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "gold_amount INTEGER NOT NULL CHECK(gold_amount >= 0),"
              + "exchange_rate REAL NOT NULL DEFAULT 1.0,"
              + "status TEXT NOT NULL,"
              + "updated_at INTEGER NOT NULL)");
    }
  }

  public void recordHit(
      int characterId,
      int wave,
      String systemName,
      int c2sOpcode,
      int s2cOpcode,
      int bodyBytes) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_wave_audit_log "
            + "(character_id, wave, system_name, c2s_opcode, s2c_opcode,"
            + " hit_count, last_body_bytes, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, 1, ?, ?) "
            + "ON CONFLICT(character_id, c2s_opcode) DO UPDATE SET "
            + "hit_count = hit_count + 1, last_body_bytes = excluded.last_body_bytes, "
            + "updated_at = excluded.updated_at";
    try (Connection connection = this.database.open()) {
      ensureSchema(connection);
      try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
        statement.setInt(1, characterId);
        statement.setInt(2, wave);
        statement.setString(3, systemName);
        statement.setInt(4, c2sOpcode);
        statement.setInt(5, s2cOpcode);
        statement.setInt(6, bodyBytes);
        statement.setLong(7, nowMillis);
        statement.executeUpdate();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to persist P12 audit log", failure);
    }
  }

  public void putPreference(int characterId, String prefKey, String prefValue) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_player_preferences (character_id, pref_key, pref_value, updated_at) "
            + "VALUES (?, ?, ?, ?) "
            + "ON CONFLICT(character_id, pref_key) DO UPDATE SET "
            + "pref_value = excluded.pref_value, updated_at = excluded.updated_at";
    try (Connection connection = this.database.open()) {
      ensureSchema(connection);
      try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
        statement.setInt(1, characterId);
        statement.setString(2, prefKey);
        statement.setString(3, prefValue);
        statement.setLong(4, nowMillis);
        statement.executeUpdate();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to persist P12 preference", failure);
    }
  }

  public String getPreference(int characterId, String prefKey, String fallback) {
    String selectSql =
        "SELECT pref_value FROM p12_player_preferences WHERE character_id = ? AND pref_key = ?";
    try (Connection connection = this.database.open()) {
      ensureSchema(connection);
      try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
        statement.setInt(1, characterId);
        statement.setString(2, prefKey);
        try (ResultSet rows = statement.executeQuery()) {
          if (rows.next()) {
            return rows.getString(1);
          }
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query P12 preference", failure);
    }
    return fallback;
  }

  public void upsertFriendRelation(
      int characterId, String targetName, String relationType, String memo) {
    long nowMillis = System.currentTimeMillis();
    String upsertSql =
        "INSERT INTO p12_friend_relation "
            + "(character_id, target_name, relation_type, memo, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, target_name) DO UPDATE SET "
            + "relation_type = excluded.relation_type, memo = excluded.memo, "
            + "updated_at = excluded.updated_at";
    try (Connection connection = this.database.open()) {
      ensureSchema(connection);
      try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
        statement.setInt(1, characterId);
        statement.setString(2, targetName);
        statement.setString(3, relationType);
        statement.setString(4, memo);
        statement.setLong(5, nowMillis);
        statement.executeUpdate();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to persist P12 friend relation", failure);
    }
  }

  public void deleteFriendRelation(int characterId, String targetName) {
    String deleteSql =
        "DELETE FROM p12_friend_relation WHERE character_id = ? AND target_name = ?";
    try (Connection connection = this.database.open()) {
      ensureSchema(connection);
      try (PreparedStatement statement = connection.prepareStatement(deleteSql)) {
        statement.setInt(1, characterId);
        statement.setString(2, targetName);
        statement.executeUpdate();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to delete P12 friend relation", failure);
    }
  }

  public Map<String, String> loadFriendRelations(int characterId) {
    LinkedHashMap<String, String> relations = new LinkedHashMap<>();
    String selectSql =
        "SELECT target_name, relation_type FROM p12_friend_relation "
            + "WHERE character_id = ? ORDER BY target_name";
    try (Connection connection = this.database.open()) {
      ensureSchema(connection);
      try (PreparedStatement statement = connection.prepareStatement(selectSql)) {
        statement.setInt(1, characterId);
        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            relations.put(rows.getString(1), rows.getString(2));
          }
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load P12 friend relations", failure);
    }
    return relations;
  }

  public int countHitsForWave(int characterId, int wave) {
    String countSql =
        "SELECT COUNT(*) FROM p12_wave_audit_log WHERE character_id = ? AND wave = ?";
    try (Connection connection = this.database.open()) {
      ensureSchema(connection);
      try (PreparedStatement statement = connection.prepareStatement(countSql)) {
        statement.setInt(1, characterId);
        statement.setInt(2, wave);
        try (ResultSet rows = statement.executeQuery()) {
          if (rows.next()) {
            return rows.getInt(1);
          }
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to count P12 wave hits", failure);
    }
    return 0;
  }
}
