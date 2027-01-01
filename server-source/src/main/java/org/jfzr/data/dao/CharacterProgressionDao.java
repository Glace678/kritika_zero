/* 【模块职责】按配置计算并提交经验、等级和技能点变更。
 * 【上游入口与下游输出】QuestSync 等传经验事件，联合 game_character、character_progression 和事件表。
 * 【线程模型与不变量】自管入口 BEGIN IMMEDIATE；带 Connection 重载沿用外层事务和幂等键。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用同键相同或不同经验、缺曲线和 32 位界限验证，不写真实存档。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;
import java.sql.SQLException;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.ProgressionRewardGrantor;
import org.jfzr.feature.SkillTabSnapshotStore;
import org.jfzr.feature.WriteTxn;
import org.jfzr.data.Database;
import org.jfzr.launcher.ExperiencePolicy;
import org.jfzr.protocol.SdbSectorReader;

public final class CharacterProgressionDao {
  private final Database db;

  public CharacterProgressionDao(Database inputDb) {
    this.db = inputDb;
  }

  public State state(long characterId) {
    try (Connection connection = db.open()) {
      return state(connection, characterId);
    } catch (Exception failure) {
      throw new IllegalStateException("Read character progression failed", failure);
    }
  }

  public static State state(Connection connection, long characterId) throws Exception {
    String select = "SELECT level,exp,skill_points FROM game_character ch LEFT JOIN character_progression p "
        + "ON p.character_id=ch.id WHERE ch.id=?";
    try (var query = connection.prepareStatement(select)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character " + characterId);
        }
        int level = rows.getInt(1);
        long experience = rows.getLong(2);
        int skillPoints = rows.getInt(3);
        if (rows.wasNull()) {
          skillPoints = initialSp(connection, characterId, level);
        }
        return new State(level, experience, skillPoints);
      }
    }
  }

  public static int initialSp(Connection connection, long characterId, int level) throws Exception {
    if (level < 2) {
      return 0;
    }
    List<GrowthBand> rules = growthBands(connection, characterId);
    int skillPoints = 0;
    for (int reached = 2; reached <= level; reached++) {
      skillPoints = Math.addExact(skillPoints, pointsForLevel(rules, characterId, reached));
    }
    return skillPoints;
  }

  private record GrowthBand(String configured, int points) {
    boolean covers(int level) {
      double[] range = SdbSectorReader.parseVec(configured);
      return range != null && range.length == 2 && level >= range[0] && level <= range[1];
    }
  }

  private static List<GrowthBand> growthBands(Connection connection, long characterId) throws SQLException {
    String sql = "SELECT p.LevelRange,p.GainSkillPoint FROM SkillPointPerLevelInfo p"
        + " JOIN SkillPointInfo owner ON p._parent_table='SkillPointInfo'"
        + " AND p._parent_row_id=CAST(owner.row_id AS TEXT)"
        + " JOIN ClassInfo ci ON ci.Id=owner.Id"
        + " JOIN game_character ch ON CAST(ci.ClassType AS INTEGER)=ch.class_id"
        + " WHERE ch.id=? ORDER BY p.row_id";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        var bands = new ArrayList<GrowthBand>();
        while (rows.next()) {
          bands.add(new GrowthBand(rows.getString(1), rows.getInt(2)));
        }
        return bands;
      }
    }
  }

  private static int pointsForLevel(List<GrowthBand> rules, long characterId, int level) {
    for (GrowthBand rule : rules) {
      if (rule.covers(level)) {
        return rule.points();
      }
    }
    throw new IllegalStateException("No configured SP growth for character " + characterId + " level " + level);
  }

  public Change grant(long characterId, String eventKey, long baseAmount, String source) {
    try (var connection = db.open(); var txn = WriteTxn.withFiveSecondWait(connection)) {
      var result = grant(connection, characterId, eventKey, baseAmount, source);
      txn.commit();
      return result;
    } catch (Exception failure) {
      throw new IllegalStateException("Grant experience failed", failure);
    }
  }

  public static Change grant(Connection connection, long characterId, String eventKey, long baseAmount,
      String source) throws Exception {
    if (eventKey == null || eventKey.isBlank() || source == null || source.isBlank() || baseAmount < 0L) {
      throw new IllegalArgumentException("Invalid experience event");
    }
    State before = state(connection, characterId);
    if (alreadyGranted(connection, characterId, eventKey, baseAmount, source)) {
      return new Change(false, before, before, 0L);
    }
    int multiplier = ExperiencePolicy.get(connection);
    long awarded = Math.multiplyExact(baseAmount, multiplier);
    if (awarded > 0xffff_ffffL) {
      throw new IllegalArgumentException("Experience award exceeds the native notification uint32 range");
    }
    State after = advance(connection, characterId, before, awarded);
    persistExperienceGrant(connection, characterId, eventKey, awarded, source,
        before, after, baseAmount, multiplier);
    return new Change(true, before, after, awarded);
  }

  private static boolean alreadyGranted(Connection connection, long characterId, String eventKey, long baseAmount,
      String source) throws SQLException {
    String select = "SELECT COALESCE(base_amount,amount),source FROM character_exp_event "
        + "WHERE character_id=? AND event_key=?";
    try (var query = connection.prepareStatement(select)) {
      query.setLong(1, characterId);
      query.setString(2, eventKey);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        if (rows.getLong(1) != baseAmount || !source.equals(rows.getString(2))) {
          throw new IllegalArgumentException("Experience event identity reused with different data");
        }
        return true;
      }
    }
  }

  private static State advance(Connection connection, long characterId, State before, long awarded)
      throws Exception {
    int maxLevel = readMaximumLevel(connection);
    int level = before.level();
    if (level < 1 || level > maxLevel || before.exp() < 0L) {
      throw new IllegalStateException("Invalid stored character level/experience");
    }
    long exp = Math.addExact(before.exp(), awarded);
    int skillPoints = before.skillPoints();
    long cost = required(connection, level);
    if (level < maxLevel && exp >= cost) {
      List<GrowthBand> rules = growthBands(connection, characterId);
      do {
        exp -= cost;
        level++;
        skillPoints = Math.addExact(skillPoints, pointsForLevel(rules, characterId, level));
        cost = required(connection, level);
      } while (level < maxLevel && exp >= cost);
    }
    exp = Math.min(exp, cost);
    if (exp > Integer.MAX_VALUE) {
      throw new IllegalStateException("GameXp exceeds the native signed 32-bit field");
    }
    return new State(level, exp, skillPoints);
  }

  private static int readMaximumLevel(Connection connection) throws SQLException {
    try (var sql = connection.createStatement();
        var rows = sql.executeQuery("SELECT value FROM gameplay_setting WHERE key='progression.max_level'")) {
      if (!rows.next()) {
        throw new IllegalStateException("No maximum level");
      }
      return Integer.parseInt(rows.getString(1));
    }
  }

  public static long required(Connection connection, int level) throws Exception {
    try (var query = connection.prepareStatement("SELECT required_exp FROM character_exp_curve WHERE level=?")) {
      query.setInt(1, level);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getLong(1) <= 0L) {
          throw new IllegalStateException("Missing experience curve for level " + level);
        }
        return rows.getLong(1);
      }
    }
  }

  public static record Change(
      boolean applied,
      CharacterProgressionDao.State before,
      CharacterProgressionDao.State after,
      long amount) {}

  public static record State(int level, long exp, int skillPoints) {}

  private static void persistExperienceGrant(Connection connection, long characterId,
      String eventKey, long awarded,
      String source, State before, State after, long baseAmount, int multiplier) throws Exception {
    try (PreparedStatement updateGameCharacter =
        connection.prepareStatement(
            "UPDATE game_character SET level=?,exp=?,updated_at=CURRENT_TIMESTAMP WHERE id=?")) {
      updateGameCharacter.setInt(1, after.level());
      updateGameCharacter.setLong(2, after.exp());
      updateGameCharacter.setLong(3, characterId);
      if (updateGameCharacter.executeUpdate() != 1) {
        throw new SQLException("Character disappeared");
      }
    }

    SkillGrowthDao.synchronize(connection, characterId);

    try (PreparedStatement insertCharacterProgression =
        connection.prepareStatement(
            "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET skill_points=excluded.skill_points,updated_at=CURRENT_TIMESTAMP")) {
      insertCharacterProgression.setLong(1, characterId);
      insertCharacterProgression.setInt(2, after.skillPoints());
      insertCharacterProgression.executeUpdate();
    }

    int spDelta = after.skillPoints() - before.skillPoints();
    if (spDelta > 0) {
      SkillTabSnapshotStore.addSkillPointsToInactiveTabs(connection, characterId, spDelta);
    }

    try (PreparedStatement insertCharacterExpEvent =
        connection.prepareStatement(
            "INSERT INTO character_exp_event(character_id,event_key,amount,source,old_level,new_level,old_exp,new_exp,old_sp,new_sp,base_amount,multiplier) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)")) {
      insertCharacterExpEvent.setLong(1, characterId);
      insertCharacterExpEvent.setString(2, eventKey);
      insertCharacterExpEvent.setLong(3, awarded);
      insertCharacterExpEvent.setString(4, source);
      insertCharacterExpEvent.setInt(5, before.level());
      insertCharacterExpEvent.setInt(6, after.level());
      insertCharacterExpEvent.setLong(7, before.exp());
      insertCharacterExpEvent.setLong(8, after.exp());
      insertCharacterExpEvent.setInt(9, before.skillPoints());
      insertCharacterExpEvent.setInt(10, after.skillPoints());
      insertCharacterExpEvent.setLong(11, baseAmount);
      insertCharacterExpEvent.setInt(12, multiplier);
      insertCharacterExpEvent.executeUpdate();
    }

    if (after.level() > before.level()) {
      ProgressionRewardGrantor.recordLevelUp(
          connection, characterId, after.level() - before.level(), DailyGrants.businessDay());
    }
  }
}
