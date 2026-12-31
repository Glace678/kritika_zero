/* 【模块职责】计算自动技能等级并按规则同步角色的学习记录。
 * 【上游入口与下游输出】CharacterProgressionDao 和 ClassSkillDao 调 synchronize，SkillGrowthSync 读取 learned。
 * 【线程模型与不变量】同步在调用方连接中写等级与成长事件，本类不独立提交同步。
 * 【安全修改指南（供人类与轻量 AI 阅读）】回归非法档位和重复同步，不应重复登记没有提升的等级。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;

public final class SkillGrowthDao {
  private final Database db;

  public SkillGrowthDao(Database db) {
    this.db = db;
  }

  public static int level(int roleLevel, int minimum, int interval, int maximum, int automatic, int limit) {
    if (minimum < 1 || interval < 0 || maximum < 1 || automatic < 1 || limit < 1) {
      throw new IllegalArgumentException("Invalid skill growth definition");
    }
    if (roleLevel < minimum) {
      return 0;
    }
    int reached = interval == 0 ? maximum : (roleLevel - minimum) / interval + 1;
    return Math.min(reached, Math.min(maximum, Math.min(automatic, limit)));
  }

  private static final String RULES = """
      SELECT s.Id,ch.level,s.SkillDetailInfo_MinLevelToLearn,s.SkillDetailInfo_LearnInterval,
             s.SkillDetailInfo_MaxLevel,s.SkillDetailInfo_AutoLearnSkillLevel,s.SkillDetailInfo_LimitedLevel
      FROM skill_level_growth_rule rule JOIN Skill s ON s.Id=rule.skill_id
      JOIN game_character ch ON ch.id=? JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id
      WHERE rule.enabled=1 AND (s.OwnerClassType=ci.Id OR
        instr(lower('|' || COALESCE(s.UsableClassTypeList, '') || '|'), lower('|' || ci.Id || '|')) > 0)
        AND s.SkillType='PASSIVE' AND CAST(s.SkillDetailInfo_SpToLearn AS INTEGER)=0
      ORDER BY s.Id
      """;
  private static final String UPSERT = """
      INSERT INTO character_skill(character_id,skill_id,level,source,created_at,updated_at)
      VALUES(?,?,?,'skill-auto-growth',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
      ON CONFLICT(character_id,skill_id) DO UPDATE SET level=excluded.level,updated_at=CURRENT_TIMESTAMP
      """;
  private static final String EVENT = """
      INSERT INTO character_skill_growth_event(character_id,skill_id,old_level,new_level) VALUES(?,?,?,?)
      """;

  private static Map<String, Integer> targets(Connection connection, long characterId) throws SQLException {
    try (var query = connection.prepareStatement(RULES)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        return readGrowthTargets(rows);
      }
    }
  }

  private static Map<String, Integer> readGrowthTargets(ResultSet rows) throws SQLException {
    var targets = new LinkedHashMap<String, Integer>();
    while (rows.next()) {
      int maximum = rows.getInt(5);
      int limit = rows.getInt(7);
      int target = level(rows.getInt(2), rows.getInt(3), rows.getInt(4), maximum, rows.getInt(6),
          limit == 0 ? maximum : limit);
      if (target > 0) {
        targets.put(rows.getString(1), target);
      }
    }
    return targets;
  }

  private static Integer current(PreparedStatement read, String skill) throws SQLException {
    read.setString(2, skill);
    try (var rows = read.executeQuery()) {
      return rows.next() ? rows.getInt(1) : null;
    }
  }

  private static void grant(PreparedStatement save, PreparedStatement event, String skill,
      Integer previous, int target) throws SQLException {
    save.setString(2, skill);
    save.setInt(3, target);
    if (save.executeUpdate() != 1) {
      throw new SQLException("Automatic skill was not granted");
    }
    event.setString(2, skill);
    if (previous == null) {
      event.setNull(3, Types.INTEGER);
    } else {
      event.setInt(3, previous);
    }
    event.setInt(4, target);
    if (event.executeUpdate() != 1) {
      throw new SQLException("Automatic skill grant was not recorded");
    }
  }

  public static void synchronize(Connection connection, long characterId) throws Exception {
    var wanted = targets(connection, characterId);
    if (wanted.isEmpty()) {
      return;
    }
    String select = "SELECT level FROM character_skill WHERE character_id=? AND skill_id=?";
    try (var read = connection.prepareStatement(select);
        var save = connection.prepareStatement(UPSERT);
        var event = connection.prepareStatement(EVENT)) {
      read.setLong(1, characterId);
      save.setLong(1, characterId);
      event.setLong(1, characterId);
      for (var skill : wanted.entrySet()) {
        Integer previous = current(read, skill.getKey());
        if (previous == null || previous < skill.getValue()) {
          grant(save, event, skill.getKey(), previous, skill.getValue());
        }
      }
    }
  }

  public Map<String, Integer> learned(long characterId) {
    String select = """
        SELECT cs.skill_id,cs.level FROM character_skill cs
        JOIN skill_level_growth_rule rule ON rule.skill_id=cs.skill_id
        WHERE cs.character_id=? AND rule.enabled=1 ORDER BY cs.skill_id
        """;
    var learned = new LinkedHashMap<String, Integer>();
    try (var connection = db.open(); var query = connection.prepareStatement(select)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          learned.put(rows.getString(1), rows.getInt(2));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read automatic skill levels failed", failure);
    }
    return learned;
  }
}
