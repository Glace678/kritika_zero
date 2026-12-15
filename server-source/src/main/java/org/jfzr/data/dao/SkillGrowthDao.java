/*
 * 【模块职责】计算自动技能等级并按规则同步角色的学习记录。
 * 【上游入口与下游输出】CharacterProgressionDao 和 ClassSkillDao 调 synchronize，SkillGrowthSync 读取 learned。
 * 【线程模型与不变量】同步在调用方连接中写等级与成长事件，本类不独立提交同步。
 * 【安全修改指南（供人类与轻量 AI 阅读）】回归非法档位和重复同步，不应重复登记没有提升的等级。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Map.Entry;
import org.jfzr.data.Database;

public final class SkillGrowthDao {
  private final Database db;

  public SkillGrowthDao(Database inputDb) {
    this.db = inputDb;
  }

  public static int level(
      int levelIndex,
      int inputLevelIndex,
      int localLevelIndex,
      int levelIndex2,
      int levelIndex3,
      int levelIndex4) {
    if (inputLevelIndex < 1
        || localLevelIndex < 0
        || levelIndex2 < 1
        || levelIndex3 < 1
        || levelIndex4 < 1) {
      throw new IllegalArgumentException("Invalid skill growth definition");
    } else if (levelIndex < inputLevelIndex) {
      return 0;
    } else {
      int number =
          localLevelIndex == 0 ? levelIndex2 : (levelIndex - inputLevelIndex) / localLevelIndex + 1;
      return Math.min(number, Math.min(levelIndex4, Math.min(levelIndex2, levelIndex3)));
    }
  }

  private static Map<String, Integer> targets(Connection connection, long targetsId)
      throws Exception {
    LinkedHashMap orderedLookup = new LinkedHashMap();

    try (PreparedStatement findSkillLevelGrowthRule =
        connection.prepareStatement(
            "SELECT s.Id,ch.level,s.SkillDetailInfo_MinLevelToLearn,s.SkillDetailInfo_LearnInterval,s.SkillDetailInfo_MaxLevel,s.SkillDetailInfo_AutoLearnSkillLevel,s.SkillDetailInfo_LimitedLevel FROM skill_level_growth_rule rule JOIN Skill s ON s.Id=rule.skill_id JOIN game_character ch ON ch.id=? JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE rule.enabled=1 AND (s.OwnerClassType=ci.Id OR ('|'||s.UsableClassTypeList||'|') LIKE ('%|'||ci.Id||'|%')) AND s.SkillType='PASSIVE' AND CAST(s.SkillDetailInfo_SpToLearn AS INTEGER)=0 ORDER BY s.Id")) {
      findSkillLevelGrowthRule.setLong(1, targetsId);

      try (ResultSet rows = findSkillLevelGrowthRule.executeQuery()) {
        while (rows.next()) {
          int number = rows.getInt(5);
          int currentNumber = rows.getInt(7);
          if (rows.wasNull() || currentNumber == 0) {
            currentNumber = number;
          }

          int currentLevel =
              level(
                  rows.getInt(2),
                  rows.getInt(3),
                  rows.getInt(4),
                  number,
                  rows.getInt(6),
                  currentNumber);
          if (currentLevel > 0) {
            orderedLookup.put(rows.getString(1), currentLevel);
          }
        }
      }
    }

    return orderedLookup;
  }

  public static void synchronize(Connection connection, long synchronizeId) throws Exception {
    for (Entry entry : targets(connection, synchronizeId).entrySet()) {
      Integer number = null;

      try (PreparedStatement findCharacterSkill =
          connection.prepareStatement(
              "SELECT level FROM character_skill WHERE character_id=? AND skill_id=?")) {
        findCharacterSkill.setLong(1, synchronizeId);
        findCharacterSkill.setString(2, (String) entry.getKey());

        try (ResultSet rows = findCharacterSkill.executeQuery()) {
          if (rows.next()) {
            number = rows.getInt(1);
          }
        }
      }

      if (number == null || number < (Integer) entry.getValue()) {
        try (PreparedStatement insertCharacterSkill =
            connection.prepareStatement(
                "INSERT INTO character_skill(character_id,skill_id,level,source,created_at,updated_at) VALUES(?,?,?,'skill-auto-growth',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP) ON CONFLICT(character_id,skill_id) DO UPDATE SET level=excluded.level,updated_at=CURRENT_TIMESTAMP")) {
          insertCharacterSkill.setLong(1, synchronizeId);
          insertCharacterSkill.setString(2, (String) entry.getKey());
          insertCharacterSkill.setInt(3, (Integer) entry.getValue());
          insertCharacterSkill.executeUpdate();
        }

        try (PreparedStatement insertCharacterSkillGrowthEvent =
            connection.prepareStatement(
                "INSERT INTO character_skill_growth_event(character_id,skill_id,old_level,new_level) VALUES(?,?,?,?)")) {
          insertCharacterSkillGrowthEvent.setLong(1, synchronizeId);
          insertCharacterSkillGrowthEvent.setString(2, (String) entry.getKey());
          if (number == null) {
            insertCharacterSkillGrowthEvent.setNull(3, 4);
          } else {
            insertCharacterSkillGrowthEvent.setInt(3, number);
          }

          insertCharacterSkillGrowthEvent.setInt(4, (Integer) entry.getValue());
          insertCharacterSkillGrowthEvent.executeUpdate();
        }
      }
    }
  }

  public Map<String, Integer> learned(long learnedId) {
    try {
      LinkedHashMap orderedLookup;
      try (Connection connection = this.db.open();
          PreparedStatement findCharacterSkill =
              connection.prepareStatement(
                  "SELECT cs.skill_id,cs.level FROM character_skill cs JOIN skill_level_growth_rule rule ON rule.skill_id=cs.skill_id WHERE cs.character_id=? AND rule.enabled=1 ORDER BY cs.skill_id"); ) {
        LinkedHashMap currentOrderedLookup = new LinkedHashMap();
        findCharacterSkill.setLong(1, learnedId);

        try (ResultSet rows = findCharacterSkill.executeQuery()) {
          while (rows.next()) {
            currentOrderedLookup.put(rows.getString(1), rows.getInt(2));
          }
        }

        orderedLookup = currentOrderedLookup;
      }

      return orderedLookup;
    } catch (Exception failure) {
      throw new IllegalStateException("Read automatic skill levels failed", failure);
    }
  }
}
