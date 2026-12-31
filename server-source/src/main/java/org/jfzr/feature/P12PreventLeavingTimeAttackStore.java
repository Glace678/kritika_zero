/* 【模块职责】管理 p12_prevent_leaving_time_attack 幂等建表、状态读写及 p12_progression_state 兼容同步。
 * 【上游入口与下游输出】供 P12PreventLeavingTimeAttackService 在事务内外调用，执行 SQLite 读写与主存档能力检查。
 * 【线程模型与不变量】ensureSchemaCommitted 在业务事务外按 Database 幂等建表；事务内 SQL 均使用调用方连接。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整表列或兼容键后运行 P12PreventLeavingTimeAttackRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12PreventLeavingTimeAttackService.TimeAttackState;
import org.jfzr.social.community.SocialBody;

final class P12PreventLeavingTimeAttackStore {
  static final String STATE_KEY_COMPAT = "special_time_attack_state";

  private static final String SCHEMA_DDL = """
      CREATE TABLE IF NOT EXISTS p12_prevent_leaving_time_attack (
        character_id INTEGER NOT NULL,
        business_day_cst TEXT NOT NULL,
        state TEXT NOT NULL CHECK(state IN ('ACTIVE', 'READY', 'CLAIMED', 'EXPIRED')),
        started_at_ms INTEGER NOT NULL DEFAULT 0,
        expire_at_ms INTEGER NOT NULL DEFAULT 0,
        claimed_at_ms INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY (character_id, business_day_cst))
      """;

  private static final String SELECT_STATE_SQL = """
      SELECT state, started_at_ms, expire_at_ms, claimed_at_ms
      FROM p12_prevent_leaving_time_attack
      WHERE character_id = ? AND business_day_cst = ?
      """;

  private static final String SELECT_ANY_HISTORY_SQL =
      "SELECT 1 FROM p12_prevent_leaving_time_attack WHERE character_id = ? LIMIT 1";

  private static final String INSERT_STATE_SQL = """
      INSERT INTO p12_prevent_leaving_time_attack (
        character_id, business_day_cst, state, started_at_ms, expire_at_ms, claimed_at_ms)
      VALUES (?, ?, ?, ?, ?, ?)
      """;

  private static final String UPDATE_READY_SQL = """
      UPDATE p12_prevent_leaving_time_attack
      SET state = 'READY'
      WHERE character_id = ? AND business_day_cst = ? AND state = 'ACTIVE'
      """;

  private static final String UPDATE_CLAIMED_SQL = """
      UPDATE p12_prevent_leaving_time_attack
      SET state = 'CLAIMED', claimed_at_ms = ?
      WHERE character_id = ? AND business_day_cst = ? AND state = 'READY'
      """;

  private static final String UPDATE_EXPIRED_SQL = """
      UPDATE p12_prevent_leaving_time_attack
      SET state = 'EXPIRED', expire_at_ms = ?
      WHERE character_id = ? AND business_day_cst = ? AND state IN ('ACTIVE', 'READY')
      """;

  private static final String UPSERT_COMPAT_SQL = """
      INSERT INTO p12_progression_state (
        character_id, state_key, state_value, level_value, updated_at)
      VALUES (?, ?, ?, ?, ?)
      ON CONFLICT(character_id, state_key) DO UPDATE SET
        state_value = excluded.state_value,
        level_value = excluded.level_value,
        updated_at = excluded.updated_at
      """;

  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  private static final class SchemaGate {
    private volatile boolean committed;

    void ensure(P12WaveStateDao stateDao) {
      if (committed) {
        return;
      }
      synchronized (this) {
        if (committed) {
          return;
        }
        stateDao.runAtomic(true, connection -> {
          ensureSchema(connection);
          return null;
        });
        committed = true;
      }
    }
  }

  private P12PreventLeavingTimeAttackStore() {}

  static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(SCHEMA_DDL);
    }
  }

  static void ensureSchemaCommitted(P12WaveStateDao stateDao) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing state dao");
    SchemaGate gate;
    synchronized (SCHEMA_GATES) {
      gate = SCHEMA_GATES.computeIfAbsent(stateDao.database(), ignored -> new SchemaGate());
    }
    gate.ensure(stateDao);
  }

  static TimeAttackState selectState(Connection connection, int characterId, String businessDay)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_STATE_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, businessDay);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new TimeAttackState(
            characterId,
            businessDay,
            rows.getString(1),
            rows.getLong(2),
            rows.getLong(3),
            rows.getLong(4));
      }
    }
  }

  static void insertState(
      Connection connection,
      int characterId,
      String businessDay,
      String state,
      long startedAtMs,
      long expireAtMs,
      long claimedAtMs)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(INSERT_STATE_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, businessDay);
      statement.setString(3, state);
      statement.setLong(4, startedAtMs);
      statement.setLong(5, expireAtMs);
      statement.setLong(6, claimedAtMs);
      if (statement.executeUpdate() != 1) {
        throw new SQLException("Failed to insert p12_prevent_leaving_time_attack row");
      }
    }
  }

  static void markReadyInTx(Connection connection, int characterId, String businessDay)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(UPDATE_READY_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, businessDay);
      SocialBody.require(statement.executeUpdate() == 1, "failed to mark challenge ready");
    }
  }

  static void markClaimedInTx(
      Connection connection, int characterId, String businessDay, long claimedAtMs)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(UPDATE_CLAIMED_SQL)) {
      statement.setLong(1, claimedAtMs);
      statement.setInt(2, characterId);
      statement.setString(3, businessDay);
      SocialBody.require(statement.executeUpdate() == 1, "time attack claim race rejected");
    }
  }

  static void markExpiredInTx(
      Connection connection, int characterId, String businessDay, long expireAtMs)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(UPDATE_EXPIRED_SQL)) {
      statement.setLong(1, expireAtMs);
      statement.setInt(2, characterId);
      statement.setString(3, businessDay);
      SocialBody.require(statement.executeUpdate() == 1, "challenge not active or ready");
    }
  }

  static boolean hasAnyHistory(Connection connection, int characterId) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SELECT_ANY_HISTORY_SQL)) {
      statement.setInt(1, characterId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  static String readCompatState(Connection connection, int characterId, String businessDay)
      throws SQLException {
    if (businessDay == null
        || businessDay.isBlank()
        || !TradeModels.tableExists(connection, "p12_progression_state")) {
      return "";
    }
    String sql =
        "SELECT state_value, updated_at FROM p12_progression_state "
            + "WHERE character_id = ? AND state_key = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, STATE_KEY_COMPAT);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return "";
        }
        String stateValue = rows.getString(1);
        long updatedAtMs = rows.getLong(2);
        if (stateValue == null || stateValue.isBlank() || updatedAtMs <= 0L) {
          return "";
        }
        String compatDay = DailyGrants.businessDay(Instant.ofEpochMilli(updatedAtMs)).toString();
        return businessDay.equals(compatDay) ? stateValue : "";
      }
    }
  }

  static void syncCompatState(
      Connection connection, int characterId, String stateValue, int levelValue, long nowMillis)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_progression_state")) {
      return;
    }
    try (PreparedStatement statement = connection.prepareStatement(UPSERT_COMPAT_SQL)) {
      statement.setInt(1, characterId);
      statement.setString(2, STATE_KEY_COMPAT);
      statement.setString(3, stateValue);
      statement.setInt(4, levelValue);
      statement.setLong(5, nowMillis);
      statement.executeUpdate();
    }
  }

  static boolean hasStockCharacter(Connection connection, int characterId) throws SQLException {
    return P12StockSaveBridge.isEnabled()
        && TradeModels.tableExists(connection, "game_character")
        && TradeModels.columnExists(connection, "game_character", "gold")
        && StockLedgerRows.hasStockCharacter(connection, characterId);
  }

  static boolean canGrantStockItem(Connection connection, String itemId) throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      return false;
    }
    if (!TradeModels.tableExists(connection, "character_inventory")
        || !TradeModels.tableExists(connection, "character_inventory_expansion")
        || !TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        || !TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.tableExists(connection, "inventory_tab_map")) {
      return false;
    }
    String sql = """
        SELECT 1 FROM ItemInfo i
        JOIN inventory_tab_map m ON m.code = i.InventoryTab AND m.code <> 'PENDING'
        WHERE i.Id = ? LIMIT 1
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }
}
