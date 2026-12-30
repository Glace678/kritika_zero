/* 【模块职责】读写角色觉醒、超越、觉醒点数与阶位攻击力持久化状态。
 * 【上游入口与下游输出】QuestAuxiliaryDao 与 SpecialAttackStateService 写入，SkillLearningDao 与角色快照读取。
 * 【线程模型与不变量】所有写方法复用调用方事务连接；只读查询不隐式建表，缺表时安全回退默认零值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更键名或表结构前核对 SpecialAttackStateService 与 AwakeningAndSecondPromotionRegression。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.feature.SpecialAttackStateService;

public final class AwakeningProgressionDao {
  private static final String PROGRESSION_TABLE = "p12_progression_state";
  private static final String PERMANENT_STAT_TABLE = "character_quest_permanent_stat";
  private static final String CREATE_PROGRESSION_TABLE_DDL =
      "CREATE TABLE IF NOT EXISTS p12_progression_state ("
          + "character_id INTEGER NOT NULL,"
          + "state_key TEXT NOT NULL,"
          + "state_value TEXT NOT NULL DEFAULT '',"
          + "level_value INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY (character_id, state_key))";

  public record State(boolean awakened, boolean overcome, int awakeningPoints) {
    public static final State DEFAULT = new State(false, false, 0);
  }

  private AwakeningProgressionDao() {}

  public static State read(Database db, long characterId) {
    try (Connection conn = db.open()) {
      return read(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read awakening progression state failed", failure);
    }
  }

  public static State read(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L || !tableExists(conn, PROGRESSION_TABLE)) {
      return State.DEFAULT;
    }
    String sql =
        "SELECT state_key, level_value FROM p12_progression_state "
            + "WHERE character_id=? AND state_key IN (?,?,?)";
    boolean awakened = false;
    boolean overcome = false;
    int points = 0;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, SpecialAttackStateService.AWAKENING_STATE_KEY);
      ps.setString(3, SpecialAttackStateService.OVERCOME_STATE_KEY);
      ps.setString(4, SpecialAttackStateService.AWAKENING_POINTS_STATE_KEY);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          String key = rows.getString(1);
          int val = rows.getInt(2);
          if (SpecialAttackStateService.AWAKENING_STATE_KEY.equals(key)) {
            awakened = val > 0;
          } else if (SpecialAttackStateService.OVERCOME_STATE_KEY.equals(key)) {
            overcome = val > 0;
          } else if (SpecialAttackStateService.AWAKENING_POINTS_STATE_KEY.equals(key)) {
            points = Math.max(0, val);
          }
        }
      }
    }
    return new State(awakened, overcome, points);
  }

  public static long readTierAttackPower(Database db, long characterId) {
    try (Connection conn = db.open()) {
      return readTierAttackPower(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Read TierAttackPower failed", failure);
    }
  }

  public static long readTierAttackPower(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L || !tableExists(conn, PERMANENT_STAT_TABLE)) {
      return 0L;
    }
    String sql =
        "SELECT value FROM character_quest_permanent_stat "
            + "WHERE character_id=? AND status_key='TierAttackPower'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? Math.max(0L, rows.getLong(1)) : 0L;
      }
    }
  }

  public static void setAwakened(Connection conn, long characterId, boolean awakened)
      throws SQLException {
    requireCharacterId(characterId);
    upsertState(
        conn,
        characterId,
        SpecialAttackStateService.AWAKENING_STATE_KEY,
        awakened ? "AWAKENED" : "LOCKED",
        awakened ? 1 : 0);
  }

  public static void setOvercome(Connection conn, long characterId, boolean overcome)
      throws SQLException {
    requireCharacterId(characterId);
    upsertState(
        conn,
        characterId,
        SpecialAttackStateService.OVERCOME_STATE_KEY,
        overcome ? "OVERCOME" : "LOCKED",
        overcome ? 1 : 0);
  }

  public static void addAwakeningPoints(Connection conn, long characterId, int delta)
      throws SQLException {
    requireCharacterId(characterId);
    if (delta < 0) {
      throw new IllegalArgumentException("Negative awakening point grant");
    }
    if (delta == 0) {
      return;
    }
    int current = read(conn, characterId).awakeningPoints();
    int total = Math.addExact(current, delta);
    setAwakeningPoints(conn, characterId, total);
  }

  public static void setAwakeningPoints(Connection conn, long characterId, int points)
      throws SQLException {
    requireCharacterId(characterId);
    if (points < 0) {
      throw new IllegalArgumentException("Negative awakening points");
    }
    upsertState(
        conn,
        characterId,
        SpecialAttackStateService.AWAKENING_POINTS_STATE_KEY,
        "POINTS",
        points);
  }

  static void grantQuestRewards(
      Connection conn, long characterId, QuestRulesDao.Value rewardNode) throws SQLException {
    if (isEnabledFlag(rewardNode, "Awaken")
        || isEnabledFlag(rewardNode, "IsAwaken")
        || isEnabledFlag(rewardNode, "BeAwaken")) {
      setAwakened(conn, characterId, true);
    }
    if (isEnabledFlag(rewardNode, "Overcome") || isEnabledFlag(rewardNode, "IsOvercome")) {
      setOvercome(conn, characterId, true);
    }
    long points =
        Math.addExact(
            parseNonNegativePoints(rewardNode, "AwakeningPoint"),
            parseNonNegativePoints(rewardNode, "AwakeningPoints"));
    if (points > Integer.MAX_VALUE) {
      throw new IllegalStateException("Quest AwakeningPoint exceeds native range");
    }
    if (points > 0L) {
      addAwakeningPoints(conn, characterId, (int) points);
    }
  }

  private static boolean isEnabledFlag(QuestRulesDao.Value node, String key) {
    String raw = node.value(key);
    return "true".equalsIgnoreCase(raw) || "1".equals(raw);
  }

  private static long parseNonNegativePoints(QuestRulesDao.Value node, String key) {
    long value = node.number(key, 0L);
    if (value < 0L || value > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid quest " + key);
    }
    return value;
  }

  private static void upsertState(
      Connection conn, long characterId, String stateKey, String stateValue, int levelValue)
      throws SQLException {
    ensureTable(conn);
    String sql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value=excluded.state_value, level_value=excluded.level_value, "
            + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, stateKey);
      ps.setString(3, stateValue);
      ps.setInt(4, levelValue);
      ps.setLong(5, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static void ensureTable(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(CREATE_PROGRESSION_TABLE_DDL);
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql =
        "SELECT 1 FROM sqlite_schema WHERE name=? COLLATE NOCASE AND type IN ('table','view')";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void requireCharacterId(long characterId) {
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Invalid awakening target");
    }
  }
}
