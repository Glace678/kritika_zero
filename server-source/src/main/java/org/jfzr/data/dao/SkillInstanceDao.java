/* 【模块职责】从角色技能和规则生成协议技能实例与事件身份。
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
      Map<String, Object> lookup;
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

    var orderedLookup = new LinkedHashMap<String, Object>();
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

  private record EventSelection(List<String> ids, boolean enabled) {}

  private static EventSelection selectEvents(Connection connection, String skill, int level) throws Exception {
    String sql = """
        SELECT e.SkillLevelRange,e.EventOptionIds,s.UseEventOptionInPvp
        FROM Skill s JOIN EventOptionInfo e
          ON e._parent_table='Skill' AND e._parent_row_id=CAST(s.row_id AS TEXT)
        WHERE s.Id=? ORDER BY e.row_id
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, skill);
      try (var rows = query.executeQuery()) {
        return readEvents(rows, level);
      }
    }
  }

  private static EventSelection readEvents(ResultSet rows, int level) throws Exception {
    var members = new LinkedHashSet<String>();
    boolean enabled = true;
    while (rows.next()) {
      double[] range = SdbSectorReader.parseVec(rows.getString(1));
      if (range == null || range.length != 2 || level < range[0] || level > range[1]) {
        continue;
      }
      String preference = rows.getString(3);
      if (preference != null) {
        enabled = Boolean.parseBoolean(preference);
      }
      appendSkillEventIds(rows.getString(2), members);
    }
    return new EventSelection(List.copyOf(members), enabled);
  }

  private static List<Map<String, Object>> events(
      Connection connection, long owner, String skill, int level) throws Exception {
    var selection = selectEvents(connection, skill, level);
    var entries = new ArrayList<Map<String, Object>>();
    try (var definition = connection.prepareStatement("SELECT 1 FROM EventOptionInfo WHERE Id=? LIMIT 1");
        var insert = connection.prepareStatement(
            "INSERT OR IGNORE INTO character_skill_event(character_id,skill_id,event_id) VALUES(?,?,?)");
        var query = connection.prepareStatement(
            "SELECT serial FROM character_skill_event WHERE character_id=? AND skill_id=? AND event_id=?")) {
      for (String id : selection.ids()) {
        long serial = ensureSerial(definition, insert, query, owner, skill, id);
        entries.add(eventInfo(skill, level, id, serial, selection.enabled()));
      }
    }
    return entries;
  }

  private static long ensureSerial(PreparedStatement definition, PreparedStatement insert,
      PreparedStatement query, long owner, String skill, String id) throws Exception {
    definition.setString(1, id);
    try (var rows = definition.executeQuery()) {
      if (!rows.next()) {
        throw new IllegalStateException("Missing skill event definition " + id);
      }
    }
    bindEvent(insert, owner, skill, id);
    insert.executeUpdate();
    bindEvent(query, owner, skill, id);
    try (var rows = query.executeQuery()) {
      if (!rows.next()) {
        throw new java.sql.SQLException("Skill event instance was not persisted: " + skill + "/" + id);
      }
      return rows.getLong(1);
    }
  }

  private static void bindEvent(PreparedStatement statement, long owner, String skill, String event)
      throws java.sql.SQLException {
    statement.setLong(1, owner);
    statement.setString(2, skill);
    statement.setString(3, event);
  }

  private static Map<String, Object> eventInfo(String skill, int level, String id, long serial, boolean enabled) {
    var fields = new LinkedHashMap<String, Object>();
    fields.put("Hash", Integer.toUnsignedLong(hash(id)));
    fields.put("SkillId", skill);
    fields.put("SkillLevel", (long) level);
    fields.put("Params", List.of());
    fields.put("ParentType", "SKILL");
    fields.put("Serial", serial);
    fields.put("UseInPvp", enabled ? 1L : 0L);
    fields.put("AbilityEffect", "NONE");
    fields.put("AbilityIncreaseValue", 0.0F);
    return Map.of("Value", fields);
  }

  public static int hash(String index) {
    int number = 0;

    for (int currentIndex = 0; currentIndex < index.length(); currentIndex++) {
      number = index.charAt(currentIndex) + (number << 6) + (number << 16) - number;
    }

    return number;
  }

  private static void appendSkillEventIds(String text, LinkedHashSet<String> members) {
    if (text != null) {
      for (String currentText : text.split("\\|")) {
        if (!currentText.isBlank()) {
          members.add(currentText);
        }
      }
    }
  }
}
