// 【模块职责】按角色职业查技能定义、归属和显示顺序
// 【上游入口与下游输出】ClassSkillDao 用数据库连接查静态定义，返回有序技能列表。
// 【线程模型与不变量】读取的职业编号和技能编号不能混用；不写角色状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】用多个职业和无技能职业对照排序及缺省值。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
    if (!(listByClassKey != null && !listByClassKey.isBlank())) {
      return List.of();
    }

    ArrayList entries = new ArrayList();

    try {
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
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u804c\u4e1a\u6280\u80fd\u5931\u8d25: " + listByClassKey, failure);
    }
  }

  List<ClassSkillDao.Skill> listDefaults(String listDefaultsKey) {
    ArrayList entries = new ArrayList();

    for (ClassSkillDao.Skill currentSkill : this.listByClass(listDefaultsKey)) {
      if ("default".equalsIgnoreCase(currentSkill.source())) {
        entries.add(currentSkill);
      }
    }

    return entries;
  }

  Map<String, List<String>> defaultSkillNamesByClass() {
    LinkedHashMap<String, List<String>> orderedLookup = new LinkedHashMap<>();

    try {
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
      }

      return orderedLookup;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u804c\u4e1a\u521d\u59cb\u6280\u80fd\u5931\u8d25", failure);
    }
  }

  String findSpecial(String findSpecialKey, String inputFindSpecialKey) {
    List entries = this.listBlanksafe(findSpecialKey);
    String text = null;
    String currentText = null;
    String localText = findSpecialKey == null ? "" : findSpecialKey.toLowerCase();

    for (ClassSkillDao.Skill currentSkill :
        (java.lang.Iterable<ClassSkillDao.Skill>) (java.lang.Iterable<?>) (entries)) {
      String currentSkillId = currentSkill.skillId();
      if (!(currentSkillId != null)) {
        continue;
      }

      boolean enabled;
      if ("mastery".equals(inputFindSpecialKey)) {
        enabled =
            currentSkillId.contains("AtkMastery") || currentSkillId.contains("NormalAtkMastery");
      } else {
        if (!"dodge".equals(inputFindSpecialKey)) {
          continue;
        }

        enabled = currentSkillId.contains("DodgeAction");
      }

      if (enabled) {
        if (!currentSkillId.toLowerCase().startsWith(localText)
            && !currentSkillId.toLowerCase().contains(localText)) {
          if (currentText == null) {
            currentText = currentSkillId;
          }
        } else if (text == null) {
          text = currentSkillId;
        }
      }
    }

    return text != null ? text : currentText;
  }

  private List<ClassSkillDao.Skill> listBlanksafe(String listBlanksafeKey) {
    return listBlanksafeKey != null && !listBlanksafeKey.isBlank()
        ? this.listByClass(listBlanksafeKey)
        : List.of();
  }

  private static int parseHash(String hashKey) {
    if (hashKey != null && !hashKey.isBlank()) {
      hashKey = hashKey.trim();

      try {
        return !hashKey.startsWith("0x") && !hashKey.startsWith("0X")
            ? Integer.parseInt(hashKey)
            : Integer.parseInt(hashKey.substring(2), 16);
      } catch (NumberFormatException numberFormatException) {
        return 0;
      }
    } else {
      return 0;
    }
  }

  List<String> initialSkillIds(String initialSkillIdsKey, int initialSkillIdsIndex) {
    if (!(initialSkillIdsKey != null && !initialSkillIdsKey.isBlank())) {
      return List.of();
    }

    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findSkill =
              connection.prepareStatement(
                  "SELECT DISTINCT Id FROM Skill WHERE ( OwnerClassType = ? OR ('|' ||"
                      + " UsableClassTypeList || '|' LIKE '%|' || ? || '|%') ) AND"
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
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u521d\u59cb\u6280\u80fd\u5931\u8d25: " + initialSkillIdsKey, failure);
    }
  }

  String findSpecialFromSkillTable(
      String findSpecialFromSkillTableKey, String inputFindSpecialFromSkillTableKey) {
    if (!(findSpecialFromSkillTableKey != null && !findSpecialFromSkillTableKey.isBlank())) {
      return null;
    }

    String text;
    if ("mastery".equals(inputFindSpecialFromSkillTableKey)) {
      text = "%Mastery%";
    } else {
      if ("dodge".equals(inputFindSpecialFromSkillTableKey)) {
        text = "%Dodge%";
      } else {
        text = null;
      }
    }

    if (text == null) {
      return null;
    } else {
      try {
        String currentText;
        try (Connection connection = this.db.open();
            PreparedStatement findSkill =
                connection.prepareStatement(
                    "SELECT Id FROM Skill WHERE OwnerClassType = ? AND Id LIKE ? ORDER BY"
                        + " CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER), LENGTH(Id) DESC"
                        + " LIMIT 1"); ) {
          findSkill.setString(1, findSpecialFromSkillTableKey);
          findSkill.setString(2, text);

          try (ResultSet rows = findSkill.executeQuery()) {
            currentText = rows.next() ? rows.getString(1) : null;
          }
        }

        return currentText;
      } catch (Exception failure) {
        return null;
      }
    }
  }

  List<String> slotSkillIds(String slotSkillIdsKey, int slotSkillIdsIndex) {
    if (!(slotSkillIdsKey != null && !slotSkillIdsKey.isBlank())) {
      return List.of();
    }

    ArrayList entries = new ArrayList();

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findSkill =
              connection.prepareStatement(
                  "SELECT DISTINCT Id FROM Skill WHERE OwnerClassType IS NOT NULL AND ( '|' ||"
                      + " UsableClassTypeList || '|' LIKE '%|' || ? || '|%' ) AND"
                      + " CAST(SkillDetailInfo_MinLevelToLearn AS INTEGER) <= ? AND"
                      + " lower(IsCatalapisSkill) = 'true' ORDER BY OwnerClassType, Id"); ) {
        findSkill.setString(1, slotSkillIdsKey);
        findSkill.setInt(2, slotSkillIdsIndex);

        try (ResultSet rows = findSkill.executeQuery()) {
          while (rows.next()) {
            entries.add(rows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u69fd\u4f4d\u6280\u80fd\u5931\u8d25: " + slotSkillIdsKey, failure);
    }
  }

  static boolean isSystemSkill(String key) {
    if (key == null) {
      return true;
    } else {
      return key.startsWith("RoleSkill_")
          ? true
          : key.equals("BurstCharge")
              || key.equals("NormalAtkMastery")
              || key.equals("NonOvercomeMastery");
    }
  }

  String ownerClassOf(String ownerClassOfKey) {
    if (ownerClassOfKey != null && !ownerClassOfKey.isBlank()) {
      try {
        String text;
        try (Connection connection = this.db.open();
            PreparedStatement findSkill =
                connection.prepareStatement("SELECT OwnerClassType FROM Skill WHERE Id = ?"); ) {
          findSkill.setString(1, ownerClassOfKey);

          try (ResultSet rows = findSkill.executeQuery()) {
            text = rows.next() ? rows.getString(1) : null;
          }
        }

        return text;
      } catch (Exception failure) {
        return null;
      }
    } else {
      return null;
    }
  }

  List<String> transferSkillIds(long transferSkillIdsId, String transferSkillIdsKey) {
    ArrayList entries = new ArrayList();
    if (!(transferSkillIdsKey != null && !transferSkillIdsKey.isBlank())) {
      return entries;
    }

    try (Connection connection = this.db.open();
        PreparedStatement findCharacterSkill =
            connection.prepareStatement(
                "SELECT cs.skill_id, s.OwnerClassType FROM character_skill cs LEFT JOIN Skill s"
                    + " ON s.Id = cs.skill_id WHERE cs.character_id = ? AND cs.skill_id NOT"
                    + " LIKE 'RoleSkill_%' ORDER BY cs.skill_id"); ) {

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
    HashMap lookup = new HashMap();
    if (!(entries != null && !entries.isEmpty())) {
      return lookup;
    }

    StringBuilder textBuilder = new StringBuilder("SELECT Id, SkillType FROM Skill WHERE Id IN (");

    for (int index = 0; index < entries.size(); index++) {
      textBuilder.append(index == 0 ? "?" : ",?");
    }

    textBuilder.append(')');

    try {
      try (Connection connection = this.db.open();
          PreparedStatement statement = connection.prepareStatement(textBuilder.toString()); ) {
        for (int currentIndex = 0; currentIndex < entries.size(); currentIndex++) {
          statement.setString(currentIndex + 1, (String) entries.get(currentIndex));
        }

        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) {
            lookup.put(rows.getString(1), rows.getString(2));
          }
        }
      }

      return lookup;
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb\u6280\u80fd\u7c7b\u578b\u5931\u8d25", failure);
    }
  }
}
