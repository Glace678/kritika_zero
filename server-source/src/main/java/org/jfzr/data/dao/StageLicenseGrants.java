// 【模块职责】按原有顺序收集默认、等级、村庄和任务授予的关卡许可。
// 【上游入口与下游输出】StageLicenseDao 在同一字符写事务中读取候选、过滤已有许可后入库。
// 【线程模型与不变量】不打开连接或提交；重名关卡取最早行，难度按原注册枚举顺序。
// 【安全修改指南】用正常 SQLite 事务验证来源优先级、存档隔离、幂等、失败回滚。

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class StageLicenseGrants {
  private StageLicenseGrants() {}

  record Key(String stage, String difficulty) {}

  record Grant(String stage, String difficulty, String source) {
    Key key() {
      return new Key(stage, difficulty);
    }
  }

  static List<Grant> forCharacter(Connection db, long characterId, String classCode, int level)
      throws SQLException {
    var grants = new ArrayList<Grant>();
    addDefaults(db, classCode, grants);
    if (levelsUnlockStages(db)) {
      addStageLevels(db, level, grants);
    }
    addVillages(db, level, grants);
    addQuests(db, characterId, grants);
    return grants;
  }

  private static void addDefaults(Connection db, String classCode, List<Grant> grants) throws SQLException {
    String sql = "SELECT stage_id,difficulty,source FROM stage_default_license WHERE class_code=''"
        + " OR class_code=?";
    try (var query = db.prepareStatement(sql)) {
      query.setString(1, classCode);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          grants.add(new Grant(rows.getString(1), rows.getString(2), "DEFAULT:" + rows.getString(3)));
        }
      }
    }
  }

  private static boolean levelsUnlockStages(Connection db) throws SQLException {
    String sql = "SELECT value FROM gameplay_setting WHERE key='stage_license.level_unlock'";
    try (var statement = db.createStatement(); var rows = statement.executeQuery(sql)) {
      return rows.next() && Boolean.parseBoolean(rows.getString(1));
    }
  }

  private static void addStageLevels(Connection db, int level, List<Grant> grants) throws SQLException {
    // MIN(row_id) must also consider early rows with NULL levels; a later duplicate cannot grant entry.
    String sql = "SELECT s.Id,s.MinimumLevelToGetLicense,s.OpenAllDifficultiesByLevelUp,r.difficulty,e.wire_value"
        + " FROM StageInfo s JOIN stage_difficulty_rule r ON r.stage_id=s.Id"
        + " JOIN stage_difficulty_enum e ON e.name=r.difficulty WHERE"
        + " s.row_id=(SELECT MIN(s2.row_id) FROM StageInfo s2 WHERE s2.Id=s.Id)"
        + " AND s.StageType='STAGE' AND s.MinimumLevelToGetLicense IS NOT NULL ORDER BY s.row_id,e.wire_value";
    var firstDifficulty = new HashSet<String>();
    try (var statement = db.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        int minimum = minimumLevel(rows.getString(2));
        if (minimum < 0 || level < minimum) {
          continue;
        }
        String stage = rows.getString(1);
        if (Boolean.parseBoolean(rows.getString(3)) || firstDifficulty.add(stage)) {
          grants.add(new Grant(stage, rows.getString(4), "LEVEL:" + minimum));
        }
      }
    }
  }

  private static void addVillages(Connection db, int level, List<Grant> grants) throws SQLException {
    String sql = "SELECT Id,MinimumLevelToGetLicense FROM StageInfo WHERE StageType='VILLAGE'"
        + " AND MinimumLevelToGetLicense IS NOT NULL ORDER BY row_id";
    try (var query = db.prepareStatement(sql); var rows = query.executeQuery()) {
      while (rows.next()) {
        int minimum = minimumLevel(rows.getString(2));
        if (minimum >= 0 && level >= minimum) {
          grants.add(new Grant(rows.getString(1), "NORMAL", "VILLAGE_LEVEL:" + minimum));
        }
      }
    }
  }

  private static int minimumLevel(String value) {
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException invalidLevel) {
      return -1;
    }
  }

  private static void addQuests(Connection db, long characterId, List<Grant> grants) throws SQLException {
    String sql = "SELECT DISTINCT r.stage_id,r.difficulty,r.quest_id,r.event FROM quest_stage_license_reward r"
        + " WHERE EXISTS(SELECT 1 FROM character_quest_history h WHERE h.character_id=? AND h.quest_id=r.quest_id)"
        + " OR (r.event='ACCEPT' AND EXISTS(SELECT 1 FROM character_quest q WHERE q.character_id=?"
        + " AND q.quest_id=r.quest_id AND q.state IN ('ACCEPTED','COMPLETABLE','COMPLETED')))";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setLong(2, characterId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          String questId = rows.getString(3);
          String event = rows.getString(4);
          String source = "ACCEPT".equals(event) ? "quest:" + questId : "QUEST:" + questId + ":" + event;
          grants.add(new Grant(rows.getString(1), rows.getString(2), source));
        }
      }
    }
  }

  static Set<Key> existing(Connection db, long characterId) throws SQLException {
    var known = new HashSet<Key>();
    String sql = "SELECT stage_id,difficulty FROM character_stage_license WHERE character_id=?";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          known.add(new Key(rows.getString(1), rows.getString(2)));
        }
      }
    }
    return known;
  }
}
