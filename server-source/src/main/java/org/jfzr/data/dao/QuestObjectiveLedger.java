// 【模块职责】在同一事务中计划击杀对任务目标的变化，并核对实际持久状态。
// 【输入与输出】目标归属角色和任务；支持 ID、候选 ID、旧阶段回填、种族、职级和分组。
// 【事务边界】匹配规则只定义一次；未匹配行必须保持原样，触发器吞写或改写会回滚。
// 【维护提示】改匹配规则时，分别验证多目标、重复击杀、跨阶段和失败重试。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.world.quest.QuestNpcScope;

final class QuestObjectiveLedger {
  private QuestObjectiveLedger() {}

  record Key(String type, String key) {}
  record Value(int required, int remaining, String stages) {}
  private record Change(Key key, Value before, Value after) {}

  private static final String FIELDS = "condition_type,condition_key,required_count,remaining_count,approved_stages";
  private static final String OWNED = "character_id=?1 AND quest_id=?2";
  private static final String DIRECT = """
      condition_type='ID' AND (
        (condition_key=?4 AND (
          (TRIM(COALESCE(approved_stages,''))<>'' AND instr('|'||approved_stages||'|','|'||?3||'|')>0)
          OR (TRIM(COALESCE(approved_stages,''))='' AND ?5<>'' AND (?6<=0 OR required_count=?6))))
        OR (condition_key=?7 AND required_count=1 AND (
          approved_stages=?8 OR (TRIM(COALESCE(approved_stages,''))='' AND ?8<>''))))
      """;
  private static final String ATTRIBUTE = """
      ((condition_type='RANK' AND upper(condition_key)=upper(?9))
       OR (condition_type='RACE' AND upper(condition_key)=upper(?10))
       OR (condition_type='GROUP' AND upper(condition_key)=upper(?11)))
      AND (COALESCE(approved_stages,'')='' OR (?3<>'' AND instr('|'||approved_stages||'|','|'||?3||'|')>0))
      """;
  private static final String AFTER_SCOPE = """
      CASE WHEN condition_type='ID' AND TRIM(COALESCE(approved_stages,''))='' THEN
        CASE WHEN condition_key=?4 AND ?5<>'' THEN ?5 WHEN condition_key=?7 AND ?8<>'' THEN ?8
        ELSE approved_stages END ELSE approved_stages END
      """;
  private static final String PLAN = "SELECT " + FIELDS + ",remaining_count>0 AND ((" + DIRECT + ") OR ("
      + ATTRIBUTE + ")) AND EXISTS(SELECT 1 FROM character_quest WHERE " + OWNED + " AND state='ACCEPTED'),"
      + AFTER_SCOPE + " FROM character_quest_objective WHERE " + OWNED;

  static Map<Key, Value> read(Connection connection, long character, String quest) throws SQLException {
    var result = new LinkedHashMap<Key, Value>();
    try (var query = connection.prepareStatement("SELECT " + FIELDS + " FROM character_quest_objective WHERE " + OWNED)) {
      query.setLong(1, character);
      query.setString(2, quest);
      try (var rows = query.executeQuery()) {
        while (rows.next()) result.put(key(rows), value(rows));
      }
    }
    return result;
  }

  static void verify(Connection connection, long character, String quest, Map<Key, Value> expected)
      throws SQLException {
    if (!expected.equals(read(connection, character, quest))) {
      throw new SQLException("Quest objective storage differs from its intended state");
    }
  }

  static int decrement(Connection connection, long character, String quest, String stage, String target,
      QuestNpcScope.Alternative alt, QuestNpcScope.Backfill backfill) throws SQLException {
    var traits = QuestNpcTraits.forKill(connection, character, quest, target);
    var expected = new LinkedHashMap<Key, Value>();
    var changes = new ArrayList<Change>();
    try (var plan = connection.prepareStatement(PLAN)) {
      plan.setLong(1, character);
      plan.setString(2, quest);
      plan.setString(3, stage);
      plan.setString(4, target);
      plan.setString(5, backfill.stages());
      plan.setInt(6, backfill.requiredCount());
      plan.setString(7, alt.key());
      plan.setString(8, Objects.toString(alt.stages(), ""));
      plan.setString(9, traits.rank());
      plan.setString(10, traits.race());
      plan.setString(11, traits.group());
      try (var rows = plan.executeQuery()) {
        while (rows.next()) {
          Key key = key(rows);
          Value before = value(rows);
          Value after = before;
          if (rows.getBoolean(6)) {
            after = new Value(before.required(), before.remaining() - 1, rows.getString(7));
            changes.add(new Change(key, before, after));
          }
          expected.put(key, after);
        }
      }
    }
    if (changes.isEmpty()) return 0;
    applyChanges(connection, character, quest, changes);
    verify(connection, character, quest, expected);
    return changes.size();
  }

  private static void applyChanges(Connection connection, long character, String quest, List<Change> changes)
      throws SQLException {
    String where = " WHERE character_id=?2 AND quest_id=?3 AND condition_type=?4 AND condition_key=?5 AND remaining_count=?6";
    String update = "UPDATE character_quest_objective SET remaining_count=?1";
    try (var ordinary = connection.prepareStatement(update + where);
         var scoped = connection.prepareStatement(update + ",approved_stages=?7" + where)) {
      for (var change : changes) {
        PreparedStatement statement = ordinary;
        if (!Objects.equals(change.before().stages(), change.after().stages())) {
          statement = scoped;
          statement.setString(7, change.after().stages());
        }
        statement.setInt(1, change.after().remaining());
        statement.setLong(2, character);
        statement.setString(3, quest);
        statement.setString(4, change.key().type());
        statement.setString(5, change.key().key());
        statement.setInt(6, change.before().remaining());
        if (statement.executeUpdate() != 1) throw new SQLException("Quest kill did not persist its objective");
      }
    }
  }

  private static Key key(ResultSet rows) throws SQLException {
    return new Key(rows.getString(1), rows.getString(2));
  }

  private static Value value(ResultSet rows) throws SQLException {
    return new Value(rows.getInt(3), rows.getInt(4), rows.getString(5));
  }
}
