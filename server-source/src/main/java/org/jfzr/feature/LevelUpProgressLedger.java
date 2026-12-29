// 【模块职责】维护角色升级业务日与累计升级点数账本，供升级奖励接口在事务内核验资格。
// 【上游入口与下游输出】CharacterProgressionDao 升级入账写入；ProgressionRewardGrantor 事务内读取校验。
// 【线程模型与不变量】所有读写沿用调用方连接与 BEGIN IMMEDIATE 事务，只读查询绝不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验或日切逻辑后运行 Phase19ProgressionProof 与 PhaseDProgressionRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Set;
import org.jfzr.economy.TradeModels;

final class LevelUpProgressLedger {
  static final int POINTS_PER_LEVEL = 10;
  private static final DateTimeFormatter SQLITE_UTC_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final String STATE_SCHEMA_SQL =
      "CREATE TABLE IF NOT EXISTS progression_levelup_state ("
          + "character_id INTEGER PRIMARY KEY,"
          + "last_levelup_day TEXT NOT NULL DEFAULT '',"
          + "levelup_points INTEGER NOT NULL DEFAULT 0 CHECK(levelup_points >= 0),"
          + "updated_at INTEGER NOT NULL DEFAULT 0)";

  private LevelUpProgressLedger() {}

  static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(STATE_SCHEMA_SQL);
    }
  }

  static void recordLevelUp(
      Connection conn, long characterId, int levelsGained, LocalDate businessDay)
      throws SQLException {
    if (characterId <= 0 || levelsGained <= 0 || businessDay == null) {
      throw new IllegalArgumentException("Invalid level-up progress record");
    }
    ensureSchema(conn);
    int pointsDelta = Math.multiplyExact(levelsGained, POINTS_PER_LEVEL);
    String sql =
        "INSERT INTO progression_levelup_state(character_id,last_levelup_day,levelup_points,updated_at) "
            + "VALUES(?,?,?,?) ON CONFLICT(character_id) DO UPDATE SET "
            + "last_levelup_day=CASE WHEN excluded.last_levelup_day > progression_levelup_state.last_levelup_day "
            + "THEN excluded.last_levelup_day ELSE progression_levelup_state.last_levelup_day END,"
            + "levelup_points=progression_levelup_state.levelup_points + excluded.levelup_points,"
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, businessDay.toString());
      ps.setInt(3, pointsDelta);
      ps.setLong(4, System.currentTimeMillis() / 1000L);
      ps.executeUpdate();
    }
  }

  static boolean hasLeveledUpOnDay(Connection conn, long characterId, String dayKey)
      throws SQLException {
    if (TradeModels.tableExists(conn, "progression_levelup_state")) {
      String sql = "SELECT last_levelup_day FROM progression_levelup_state WHERE character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next() && dayKey.equals(rs.getString(1))) {
            return true;
          }
        }
      }
    }
    return hasExpEventLevelUpOnDay(conn, characterId, dayKey);
  }

  private static boolean hasExpEventLevelUpOnDay(Connection conn, long characterId, String dayKey)
      throws SQLException {
    if (!hasColumn(conn, "character_exp_event", "created_at")) {
      return false;
    }
    String sql =
        "SELECT created_at FROM character_exp_event "
            + "WHERE character_id=? AND new_level > old_level ORDER BY rowid DESC LIMIT 32";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (matchesBusinessDay(rs.getString(1), dayKey)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static boolean matchesBusinessDay(String createdAt, String dayKey) {
    if (createdAt == null || createdAt.isBlank()) {
      return false;
    }
    try {
      LocalDateTime utc = LocalDateTime.parse(createdAt.trim(), SQLITE_UTC_FMT);
      return dayKey.equals(DailyGrants.businessDay(utc.toInstant(ZoneOffset.UTC)).toString());
    } catch (DateTimeParseException invalid) {
      return false;
    }
  }

  static int readLevelUpPoints(Connection conn, long characterId) throws SQLException {
    if (TradeModels.tableExists(conn, "progression_levelup_state")) {
      String sql = "SELECT levelup_points FROM progression_levelup_state WHERE character_id=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return Math.max(0, rs.getInt(1));
          }
        }
      }
    }
    return readExpEventPoints(conn, characterId);
  }

  private static int readExpEventPoints(Connection conn, long characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_exp_event")) {
      return 0;
    }
    String sql =
        "SELECT COALESCE(SUM(CASE WHEN new_level > old_level THEN new_level - old_level ELSE 0 END),0) "
            + "FROM character_exp_event WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.multiplyExact(Math.max(0, rs.getInt(1)), POINTS_PER_LEVEL) : 0;
      }
    }
  }

  static Set<Integer> claimedPointMilestones(Connection conn, long characterId)
      throws SQLException {
    Set<Integer> claimed = new HashSet<>();
    String sql =
        "SELECT reward_key FROM progression_reward_claim WHERE character_id=? AND reward_scope=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, ProgressionRewardGrantor.SCOPE_LEVEL_POINT);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String key = rs.getString(1);
          if (key != null && key.startsWith("pt_")) {
            claimed.add(Integer.parseInt(key.substring(3)));
          }
        }
      }
    }
    return claimed;
  }

  private static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return false;
    }
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }
}
