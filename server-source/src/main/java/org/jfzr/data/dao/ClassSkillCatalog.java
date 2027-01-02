// 【模块职责】按角色职业查技能定义、归属和显示顺序
// 【上游入口与下游输出】ClassSkillDao 用数据库连接查静态定义，返回有序技能列表。
// 【线程模型与不变量】读取的职业编号和技能编号不能混用；不写角色状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】用多个职业和无技能职业对照排序及缺省值。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ClassSkillDao.Skill;

final class ClassSkillCatalog {
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ClassSkillCatalog.class);

  private final Database db;

  ClassSkillCatalog(Database db) { this.db = db; }

  List<ClassSkillDao.Skill> listByClass(String listByClassKey) {
    if (listByClassKey == null || listByClassKey.isBlank()) {
      return List.of();
    }

    var entries = new ArrayList<ClassSkillDao.Skill>();

    try (Connection connection = this.db.open();
        PreparedStatement findClassSkill =
            connection.prepareStatement(
                "SELECT class_code, skill_id, skill_hash, source, sort_idx FROM class_skill"
                    + " WHERE class_code = ? ORDER BY source, sort_idx"); ) {
      findClassSkill.setString(1, listByClassKey);

      try (ResultSet rows = findClassSkill.executeQuery()) {
        while (rows.next()) {
          entries.add(
              new ClassSkillDao.Skill(
                  rows.getString(1),
                  rows.getString(2),
                  parseHash(rows.getString(3)),
                  rows.getString(4),
                  rows.getInt(5)));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u804c\u4e1a\u6280\u80fd\u5931\u8d25: " + listByClassKey, failure);
    }
    return entries;
  }

  List<ClassSkillDao.Skill> listDefaults(String listDefaultsKey) {
    var entries = new ArrayList<ClassSkillDao.Skill>();

    for (ClassSkillDao.Skill currentSkill : this.listByClass(listDefaultsKey)) {
      if ("default".equalsIgnoreCase(currentSkill.source())) {
        entries.add(currentSkill);
      }
    }

    return entries;
  }

  Map<String, List<String>> defaultSkillNamesByClass() {
    LinkedHashMap<String, List<String>> orderedLookup = new LinkedHashMap<>();

    try (Connection connection = this.db.open();
        PreparedStatement findClassSkill =
            connection.prepareStatement(
                "SELECT class_code, skill_id FROM class_skill WHERE source = 'default' ORDER BY"
                    + " class_code, sort_idx");
        ResultSet rows = findClassSkill.executeQuery(); ) {
      while (rows.next()) {
        orderedLookup
            .computeIfAbsent(rows.getString(1), defaultSkillNamesByClassKey -> new ArrayList<>())
            .add(rows.getString(2));
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u804c\u4e1a\u521d\u59cb\u6280\u80fd\u5931\u8d25", failure);
    }
    return orderedLookup;
  }

  String findSpecial(String classCode, String kind) {
    var entries = listByClass(classCode);
    boolean mastery = "mastery".equals(kind);
    if (!mastery && !"dodge".equals(kind)) {
      return null;
    }
    String preferred = classCode == null ? "" : classCode.toLowerCase();
    String fallback = null;
    for (Skill skill : entries) {
      String id = skill.skillId();
      if (id == null || !id.contains(mastery ? "AtkMastery" : "DodgeAction")) {
        continue;
      }
      if (id.toLowerCase().contains(preferred)) {
        return id;
      }
      if (fallback == null) {
        fallback = id;
      }
    }
    return fallback;
  }

  private static int parseHash(String value) {
    if (value == null || value.isBlank()) {
      return 0;
    }
    String trimmed = value.trim();
    try {
      if (trimmed.startsWith("0x") || trimmed.startsWith("0X")) {
        return Integer.parseUnsignedInt(trimmed.substring(2), 16);
      }
      if (trimmed.startsWith("-")) {
        return Integer.parseInt(trimmed);
      }
      return Integer.parseUnsignedInt(trimmed);
    } catch (NumberFormatException malformed) {
      LOG.warn("Invalid skill_hash '{}' in class_skill: {}; defaulting to 0", value, malformed.getMessage());
      return 0;
    }
  }

  List<String> initialSkillIds(String initialSkillIdsKey, int initialSkillIdsIndex) {
    if (initialSkillIdsKey == null || initialSkillIdsKey.isBlank()) {
      return List.of();
    }

    var entries = new ArrayList<String>();

    try (Connection connection = this.db.open();
        PreparedStatement findSkill =
            connection.prepareStatement(
                "SELECT DISTINCT Id FROM Skill WHERE ( OwnerClassType = ? OR"
                    + " instr(lower('|' || COALESCE(UsableClassTypeList, '') || '|'),"
                    + " lower('|' || ? || '|')) > 0 ) AND"
                    + " CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER) <= ? ORDER BY"
                    + " CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER), Id"); ) {
      findSkill.setString(1, initialSkillIdsKey);
      findSkill.setString(2, initialSkillIdsKey);
      findSkill.setInt(3, initialSkillIdsIndex);

      try (ResultSet rows = findSkill.executeQuery()) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u521d\u59cb\u6280\u80fd\u5931\u8d25: " + initialSkillIdsKey, failure);
    }
    return entries;
  }

  private static boolean hasSkillTable(Connection connection) throws SQLException {
    try (PreparedStatement check =
            connection.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type IN ('table', 'view') AND name = 'Skill'"
                    + " LIMIT 1");
        ResultSet rows = check.executeQuery()) {
      return rows.next();
    }
  }

  String findSpecialFromSkillTable(String classId, String kind) {
    if (classId == null || classId.isBlank()) {
      return null;
    }
    String pattern;
    if ("mastery".equals(kind)) {
      pattern = "%Mastery%";
    } else if ("dodge".equals(kind)) {
      pattern = "%Dodge%";
    } else {
      return null;
    }
    String sql = "SELECT Id FROM Skill WHERE OwnerClassType = ? AND Id LIKE ? ORDER BY "
        + "CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER), LENGTH(Id) DESC LIMIT 1";
    try (Connection connection = db.open()) {
      if (!hasSkillTable(connection)) {
        return null;
      }
      try (PreparedStatement query = connection.prepareStatement(sql)) {
        query.setString(1, classId);
        query.setString(2, pattern);
        try (ResultSet rows = query.executeQuery()) {
          return rows.next() ? rows.getString(1) : null;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "\u8bfb\u7279\u6b8a\u6280\u80fd\u5b9a\u4e49\u5931\u8d25: " + classId + "/" + kind,
          failure);
    }
  }

  List<String> slotSkillIds(String slotSkillIdsKey, int slotSkillIdsIndex) {
    if (slotSkillIdsKey == null || slotSkillIdsKey.isBlank()) {
      return List.of();
    }

    var entries = new ArrayList<String>();

    try (Connection connection = this.db.open();
        PreparedStatement findSkill =
            connection.prepareStatement(
                "SELECT DISTINCT Id FROM Skill WHERE OwnerClassType IS NOT NULL AND"
                    + " instr(lower('|' || COALESCE(UsableClassTypeList, '') || '|'),"
                    + " lower('|' || ? || '|')) > 0 AND"
                    + " CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER) <= ? AND"
                    + " lower(IsCatalapisSkill) = 'true' ORDER BY OwnerClassType, Id"); ) {
      findSkill.setString(1, slotSkillIdsKey);
      findSkill.setInt(2, slotSkillIdsIndex);

      try (ResultSet rows = findSkill.executeQuery()) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u69fd\u4f4d\u6280\u80fd\u5931\u8d25: " + slotSkillIdsKey, failure);
    }
    return entries;
  }

  static boolean isSystemSkill(String key) {
    return key == null || key.startsWith("RoleSkill_") || key.equals("BurstCharge")
        || key.equals("NormalAtkMastery") || key.equals("NonOvercomeMastery");
  }

  String ownerClassOf(String skillId) {
    if (skillId == null || skillId.isBlank()) {
      return null;
    }
    try (Connection connection = db.open()) {
      if (!hasSkillTable(connection)) {
        return null;
      }
      try (PreparedStatement query =
          connection.prepareStatement("SELECT OwnerClassType FROM Skill WHERE Id = ?")) {
        query.setString(1, skillId);
        try (ResultSet rows = query.executeQuery()) {
          return rows.next() ? rows.getString(1) : null;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "\u8bfb\u6280\u80fd\u5f52\u5c5e\u804c\u4e1a\u5931\u8d25: " + skillId, failure);
    }
  }

  List<String> transferSkillIds(long transferSkillIdsId, String transferSkillIdsKey) {
    var entries = new ArrayList<String>();
    if (transferSkillIdsKey == null || transferSkillIdsKey.isBlank()) {
      return entries;
    }

    try (Connection connection = this.db.open();
        PreparedStatement findCharacterSkill =
            connection.prepareStatement(
                "SELECT cs.skill_id, s.OwnerClassType FROM character_skill cs LEFT JOIN Skill s"
                    + " ON s.Id = cs.skill_id WHERE cs.character_id = ? AND cs.skill_id NOT"
                    + " LIKE 'RoleSkill\\_%' ESCAPE '\\' ORDER BY cs.skill_id"); ) {

      findCharacterSkill.setLong(1, transferSkillIdsId);

      try (ResultSet rows = findCharacterSkill.executeQuery()) {
        while (rows.next()) {
          String text = rows.getString(2);
          if (text != null && !text.equals(transferSkillIdsKey) && !"UNKNOWN".equals(text)) {
            entries.add(rows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u8f6c\u804c\u6280\u80fd\u5931\u8d25: " + transferSkillIdsId, failure);
    }
  }

  Map<String, String> skillTypesOf(List<String> entries) {
    var lookup = new HashMap<String, String>();
    if (entries == null || entries.isEmpty()) {
      return lookup;
    }

    StringBuilder textBuilder = new StringBuilder("SELECT Id, SkillType FROM Skill WHERE Id IN (");

    for (int index = 0; index < entries.size(); index++) {
      textBuilder.append(index == 0 ? "?" : ",?");
    }

    textBuilder.append(')');

    try (Connection connection = this.db.open();
        PreparedStatement statement = connection.prepareStatement(textBuilder.toString()); ) {
      for (int currentIndex = 0; currentIndex < entries.size(); currentIndex++) {
        statement.setString(currentIndex + 1, entries.get(currentIndex));
      }

      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          lookup.put(rows.getString(1), rows.getString(2));
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb\u6280\u80fd\u7c7b\u578b\u5931\u8d25", failure);
    }
    return lookup;
  }
}
