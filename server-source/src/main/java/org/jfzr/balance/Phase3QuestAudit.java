// 【模块职责】离线交叉核对任务位置触发、难度枚举和装备抽取。
// 【上游入口与下游输出】CLI 以只读方式访问任务及地图静态表，并用 TEMP 角色、背包核对抽取。
// 【线程模型与不变量】单连接运行；TEMP 数据不会写入源库，位置与难度分别验证。
// 【安全修改指南（供人类与轻量 AI 阅读）】只用静态副本执行；改任务触发后用同一目录复跑本审查。

package org.jfzr.balance;

import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.QuestSceneDao;

/**
 * A read-only executable over the exact imported catalogue. No gameplay or reward fixture writes.
 */
public final class Phase3QuestAudit {
  private Phase3QuestAudit() {}

  /**
   * Static catalogue and temp test-role views only: no private save, inventory or currency is
   * touched.
   */
  private static void catalogDraws(Connection connection) throws Exception {
    try (var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TEMP TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,class_id INTEGER)");
      statement.execute(
          "INSERT INTO temp.game_character SELECT 1,75,CAST(ClassType AS INTEGER) FROM ClassInfo WHERE Id='WARRIOR' LIMIT 1");
      statement.execute(
          "CREATE TEMP TABLE character_inventory(character_id INTEGER,stack_count INTEGER,item_row_id INTEGER)");
      statement.execute(
          "CREATE TEMP TABLE character_equipment(character_id INTEGER,equip_id INTEGER)");
      var policy = new SoloLootPolicy();
      var zero =
          new Random(0) {
            @Override
            public int nextInt(int bound) {
              return 0;
            }
          };
      if (policy.clearSet(connection, 1, "Ep04Stage01", 25, 29, 0, zero) != null
          || policy.clearSet(connection, 1, "Ep01Stage03", 30, 59, 3, zero) != null) {
        throw new AssertionError("Empty/ordinary stage manufactured an equipment set");
      }

      var first = policy.clearSet(connection, 1, "Ep05Stage03", 35, 39, 0, zero);
      if (first == null
          || !first.grade().equals("RARE")
          || !policy.nativeWearable(connection, SoloLootPolicy.owner(connection, 1), first.id())) {
        throw new AssertionError("Missing canonical wearable rare set");
      }

      statement.execute("INSERT INTO temp.character_inventory VALUES(1,1," + first.row() + ")");
      String firstSet = setId(connection, first.row());
      var rng = new Random(3019);
      int n = 0, unowned = 0;
      for (int k = 0; k < 200 && n < 12; k++) {
        var currentGear = policy.clearSet(connection, 1, "Ep05Stage03", 35, 39, 0, rng);
        if (currentGear == null) {
          continue;
        }

        if (!firstSet.equals(setId(connection, currentGear.row()))) {
          throw new AssertionError("Partial set lost priority");
        }

        if (!currentGear.id().equals(first.id())) {
          unowned++;
        }
        n++;
      }
      if (n < 8 || unowned == 0) {
        throw new AssertionError("No distinct canonical gear in seeded production draws");
      }

      var legend = policy.clearSet(connection, 1, "Ep04Stage0D", 55, 59, 3, zero);
      if (legend == null
          || !legend.grade().equals("LEGENDARY")
          || legend.level() != 60
          || !policy.nativeWearable(connection, SoloLootPolicy.owner(connection, 1), legend.id())) {
        throw new AssertionError("No native legendary set at HELL adjacent tier");
      }

      System.out.println("SET_DRAWS\t" + n + "\t" + unowned + "\t" + firstSet + "\t" + legend.id());
    }
  }

  private static String setId(Connection connection, long id) throws SQLException {
    try (var findItemInfo =
        connection.prepareStatement(
            "SELECT EquipInfo_EquipmentSetInfoId FROM ItemInfo WHERE row_id=?")) {
      findItemInfo.setLong(1, id);
      try (var rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Missing item row");
        }
        return rows.getString(1);
      }
    }
  }

  private static int auditLocationGeometry(Connection connection, Statement statement)
      throws Exception {
    int geometry = 0;
    try (var rows =
        statement.executeQuery(
            """
      SELECT DISTINCT t.Id,s.Id,e.Id,l.Position FROM LocationConditionInfo l
      JOIN SectorSpecificEventInfo e ON l._parent_table='SectorSpecificEventInfo' AND CAST(l._parent_row_id AS INTEGER)=e.row_id
      JOIN Sector s ON e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=s.row_id
      JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id
      WHERE e.Condition_SpecificConditionType='ENTER_LOCATION' AND CAST(l.UserCount AS INTEGER)=1""")) {
      while (rows.next()) {
        var pt = org.jfzr.protocol.SdbSectorReader.parseVec(rows.getString(4));
        if (!QuestSceneDao.locationsAt(
                    connection, rows.getString(1), rows.getString(2), pt[0], pt[1])
                .contains(rows.getString(3))
            || QuestSceneDao.locationsAt(
                    connection, rows.getString(1), rows.getString(2), pt[0] + 100000, pt[1])
                .contains(rows.getString(3))) {
          throw new AssertionError("Location geometry differs from active SDB");
        }

        geometry++;
      }
    }
    if (geometry == 0) {
      throw new AssertionError("Missing geometry");
    }
    return geometry;
  }

  private static void auditRoomMetrics() {
    var met = new RunMetrics();
    met.kill(10);
    met.kill(20);
    met.kill(30);
    met.kill(1_000_000_000L);
    met.hitTaken(false);
    if (met.questEvidence().groupsAtLeast(3) != 1 || met.questEvidence().hits() != 1) {
      throw new AssertionError("Room combat evidence");
    }

    met.reset();
    if (met.questEvidence().groupsAtLeast(1) != 0) {
      throw new AssertionError("Leaked quest combat evidence");
    }
  }

  private static void auditDifficulty(Connection connection, String text) throws Exception {
    try (var findQuestRuleDefinition =
        connection.prepareStatement(
            "SELECT q.quest_id,e.wire_value FROM quest_rule_definition q JOIN stage_difficulty_enum e ON e.name=? WHERE instr(q.definition_xml,?)>0 ORDER BY q.quest_id LIMIT 1")) {
      findQuestRuleDefinition.setString(1, text);
      findQuestRuleDefinition.setString(
          2, "<MinimumDifficulty type=\"difficulty\" value=\"" + text + "\"");
      try (var currentRows = findQuestRuleDefinition.executeQuery()) {
        if (!currentRows.next()) {
          throw new AssertionError(text);
        }
        String quest = currentRows.getString(1);
        int wire = currentRows.getInt(2);
        if (org.jfzr.data.dao.QuestRuntimeDao.allowsDifficulty(connection, quest, wire - 1)
            || !org.jfzr.data.dao.QuestRuntimeDao.allowsDifficulty(connection, quest, wire)) {
          throw new AssertionError("Minimum difficulty not enforced: " + quest);
        }

        System.out.println("MIN_DIFFICULTY\t" + quest + "\t" + text + "\t" + wire);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    var db = java.nio.file.Path.of(args[0]).toAbsolutePath();
    try (var connection =
            DriverManager.getConnection("jdbc:sqlite:" + db.toUri() + "?mode=ro&immutable=1");
        var statement = connection.createStatement()) {
      statement.execute("PRAGMA temp_store=MEMORY");
      int geometry = auditLocationGeometry(connection, statement);
      auditRoomMetrics();
      catalogDraws(connection);
      for (String text : List.of("NORMAL", "CHALLENGE", "MASTER", "HELL")) {
        auditDifficulty(connection, text);
      }
      System.out.println("GEOMETRY\t" + geometry);
      for (int d = 0; d < 4; d++) {
        System.out.println(
            "WEIGHT\t"
                + d
                + "\t"
                + SoloLootPolicy.setChance(d)
                + "\t"
                + SoloLootPolicy.legendarySetChance(d)
                + "\t"
                + SoloLootPolicy.partWeight(false)
                + "\t"
                + SoloLootPolicy.partWeight(true));
      }
    }
  }
}
