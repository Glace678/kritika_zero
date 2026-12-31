// 【模块职责】读取任务击杀目标所需的怪物职级、种族和分组。
// 【输入与输出】仅对存在属性目标的角色和任务查询 Npc/NamedNpc，保留已有命名怪继承规则。
// 【事务边界】读取调用方正在结算的同一个静态目录及 SQLite 连接。
// 【维护提示】缺少可选分组列时不匹配，绝不猜测怪物属性。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

record QuestNpcTraits(String rank, String race, String group) {
  private static final QuestNpcTraits NONE = new QuestNpcTraits(null, null, null);

  static QuestNpcTraits forKill(Connection connection, long owner, String quest, String target) throws SQLException {
    if (target == null || target.isBlank() || !hasPendingAttributeObjectives(connection, owner, quest)) return NONE;
    var attributes = readNpcAttributes(connection, target);
    return attributes == null ? NONE : attributes;
  }

  private static String usable(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  private static boolean hasPendingAttributeObjectives(Connection connection, long owner, String quest)
      throws SQLException {
    String sql = """
        SELECT 1 FROM character_quest_objective
        WHERE character_id=? AND quest_id=? AND condition_type IN ('RANK','RACE','GROUP')
          AND remaining_count>0
        LIMIT 1
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, quest);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static QuestNpcTraits readNpcAttributes(Connection connection, String npcId)
      throws SQLException {
    Set<String> npcCols = tableColumns(connection, "Npc");
    if (npcCols.isEmpty() || !npcCols.contains("id")) {
      return null;
    }
    String rankCol = npcCols.contains("rank") ? "n.Rank" : "''";
    String raceCol = npcCols.contains("raceid") ? "n.RaceId" : "''";
    String groupCol = resolveGroupColumn(npcCols, "n.");
    String directSql = "SELECT " + rankCol + "," + raceCol + "," + groupCol
        + " FROM Npc n WHERE n.Id=? ORDER BY n.rowid LIMIT 1";
    QuestNpcTraits direct = queryNpcAttributes(connection, directSql, npcId);
    if (direct != null) {
      return direct;
    }
    Set<String> namedCols = tableColumns(connection, "NamedNpc");
    if (!namedCols.contains("id") || !namedCols.contains("basenpcid")) {
      return null;
    }
    String namedRank = namedCols.contains("rank")
        ? "COALESCE(NULLIF(a.Rank,'')," + rankCol + ")" : rankCol;
    String namedSql = "SELECT " + namedRank + "," + raceCol + "," + groupCol
        + " FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId WHERE a.Id=? ORDER BY n.rowid LIMIT 1";
    return queryNpcAttributes(connection, namedSql, npcId);
  }

  private static QuestNpcTraits queryNpcAttributes(Connection connection, String sql, String npcId)
      throws SQLException {
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, npcId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new QuestNpcTraits(usable(rows.getString(1)), usable(rows.getString(2)), usable(rows.getString(3)));
      }
    }
  }

  private static String resolveGroupColumn(Set<String> columns, String alias) {
    if (columns.contains("groupid")) {
      return alias + "GroupId";
    }
    if (columns.contains("npcgroup")) {
      return alias + "NpcGroup";
    }
    if (columns.contains("groupname")) {
      return alias + "GroupName";
    }
    if (columns.contains("group")) {
      return alias + "\"Group\"";
    }
    return "''";
  }

  private static Set<String> tableColumns(Connection connection, String table) throws SQLException {
    var columns = new HashSet<String>();
    try (var stmt = connection.createStatement();
        var rows = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        String name = rows.getString("name");
        if (name != null) {
          columns.add(name.toLowerCase(Locale.ROOT));
        }
      }
    }
    return columns;
  }
}
