/*
 * 【模块职责】从角色技能和规则生成协议技能实例与事件身份。
 * 【上游入口与下游输出】RoleBusinessFrames、SkillActions 调 value，将模板技能转为角色实例映射。
 * 【线程模型与不变量】公开读取可能创建实例；自管事务完成后返回，带连接重载沿用外层。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用未知技能和缺事件定义测试，不能把查询假设成无副作用。
 */
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;

public final class SkillInstanceDao {
  private final Database db;

  public SkillInstanceDao(Database inputDb) {
    this.db = inputDb;
  }

  public Map<String, Object> value(long valueId, String valueKey, int valueIndex) {
    try {
      Map lookup;
      try (Connection connection = this.db.open();
          var tx = new org.jfzr.feature.WriteTxn(connection)) {
        lookup = value(connection, valueId, valueKey, valueIndex);
        tx.commit();
      }

      return lookup;
    } catch (Exception failure) {
      throw new IllegalStateException("Read skill instance failed: " + valueKey, failure);
    }
  }

  public static Map<String, Object> value(
      Connection connection, long valueId, String valueKey, int valueIndex) throws Exception {
    try (PreparedStatement insertCharacterProtocolSkill =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO character_protocol_skill(character_id,skill_id,catalapis_consume_count) SELECT ?,Id,CASE WHEN lower(COALESCE(IsCatalapisSkill,'false'))='true' THEN 1 ELSE 0 END FROM Skill WHERE Id=? ORDER BY row_id LIMIT 1")) {
      insertCharacterProtocolSkill.setLong(1, valueId);
      insertCharacterProtocolSkill.setString(2, valueKey);
      insertCharacterProtocolSkill.executeUpdate();
    }

    LinkedHashMap orderedLookup = new LinkedHashMap();
    orderedLookup.put("Id", valueKey);
    orderedLookup.put("Level", Long.valueOf((long) valueIndex));
    orderedLookup.put(
        "EventOptions",
        valueIndex > 0 ? events(connection, valueId, valueKey, valueIndex) : List.of());

    try (PreparedStatement findCharacterProtocolSkill =
        connection.prepareStatement(
            "SELECT oid,bonus_point,bonus_cooldown,catalapis_consume_count,overclock_point FROM character_protocol_skill WHERE character_id=? AND skill_id=?")) {
      findCharacterProtocolSkill.setLong(1, valueId);
      findCharacterProtocolSkill.setString(2, valueKey);

      try (ResultSet rows = findCharacterProtocolSkill.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown skill instance " + valueKey);
        }

        orderedLookup.put("BonusPoint", Long.valueOf(rows.getLong(2)));
        orderedLookup.put("OidSkill", Long.valueOf(rows.getLong(1)));
        orderedLookup.put("BonusCooldown", Float.valueOf(rows.getFloat(3)));
        orderedLookup.put("CatalapisConsumeCount", Long.valueOf(rows.getLong(4)));
        orderedLookup.put("UseOverClockPoint", Long.valueOf(rows.getLong(5)));
      }
    }

    return orderedLookup;
  }

  private static List<Map<String, Object>> events(
      Connection connection, long eventsId, String eventsKey, int eventsIndex) throws Exception {
    LinkedHashSet members = new LinkedHashSet();
    boolean enabled = true;

    try (PreparedStatement findSkill =
        connection.prepareStatement(
            "SELECT e.SkillLevelRange,e.EventOptionIds,s.UseEventOptionInPvp FROM Skill s JOIN EventOptionInfo e ON e._parent_table='Skill' AND e._parent_row_id=CAST(s.row_id AS TEXT) WHERE s.Id=? ORDER BY e.row_id")) {
      findSkill.setString(1, eventsKey);

      try (ResultSet rows = findSkill.executeQuery()) {
        while (rows.next()) {
          double[] amounts = SdbSectorReader.parseVec(rows.getString(1));
          if (!(amounts != null
              && amounts.length == 2
              && !((double) eventsIndex < amounts[0])
              && !((double) eventsIndex > amounts[1]))) {
            continue;
          }

          if (rows.getString(3) != null) {
            enabled = Boolean.parseBoolean(rows.getString(3));
          }

          String text = rows.getString(2);
          appendSkillEventIds(text, members);
        }
      }
    }

    ArrayList entries = new ArrayList();

    for (String localText : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (members)) {
      try (PreparedStatement findEventOptionInfo =
          connection.prepareStatement("SELECT 1 FROM EventOptionInfo WHERE Id=? LIMIT 1")) {
        findEventOptionInfo.setString(1, localText);

        try (ResultSet currentRows = findEventOptionInfo.executeQuery()) {
          if (!currentRows.next()) {
            throw new IllegalStateException("Missing skill event definition " + localText);
          }
        }
      }

      try (PreparedStatement insertCharacterSkillEvent =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO character_skill_event(character_id,skill_id,event_id) VALUES(?,?,?)")) {
        insertCharacterSkillEvent.setLong(1, eventsId);
        insertCharacterSkillEvent.setString(2, eventsKey);
        insertCharacterSkillEvent.setString(3, localText);
        insertCharacterSkillEvent.executeUpdate();
      }

      long identifier;
      try (PreparedStatement findCharacterSkillEvent =
          connection.prepareStatement(
              "SELECT serial FROM character_skill_event WHERE character_id=? AND skill_id=? AND event_id=?")) {
        findCharacterSkillEvent.setLong(1, eventsId);
        findCharacterSkillEvent.setString(2, eventsKey);
        findCharacterSkillEvent.setString(3, localText);

        try (ResultSet localRows = findCharacterSkillEvent.executeQuery()) {
          localRows.next();
          identifier = localRows.getLong(1);
        }
      }

      LinkedHashMap orderedLookup = new LinkedHashMap();
      orderedLookup.put("Hash", Long.valueOf(Integer.toUnsignedLong(hash(localText))));
      orderedLookup.put("SkillId", eventsKey);
      orderedLookup.put("SkillLevel", Long.valueOf((long) eventsIndex));
      orderedLookup.put("Params", List.of());
      orderedLookup.put("ParentType", "SKILL");
      orderedLookup.put("Serial", Long.valueOf(identifier));
      orderedLookup.put("UseInPvp", Long.valueOf(enabled ? 1L : 0L));
      orderedLookup.put("AbilityEffect", "NONE");
      orderedLookup.put("AbilityIncreaseValue", Float.valueOf(0.0F));
      entries.add(Map.of("Value", orderedLookup));
    }

    return entries;
  }

  public static int hash(String index) {
    int number = 0;

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      number = index.charAt(currentIndex) + (number << 6) + (number << 16) - number;
    }

    return number;
  }

  private static void appendSkillEventIds(String text, LinkedHashSet members) {
    if (text != null) {
      for (String currentText : text.split("\\|")) {
        if (!currentText.isBlank()) {
          members.add(currentText);
        }
      }
    }
  }
}
