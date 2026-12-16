/*
 * 【模块职责】在服务开始监听前读取静态关卡资料，缓存首行属性与有效的关卡、扇区对应关系。
 * 【上游入口与下游输出】GameContext 从同一个 SDB 构建；StageBusinessFrames 在原发包入口使用。
 * 【线程模型与不变量】只发布不可变映射。重复关卡属性取首行，扇区按原文本父键关联全部关卡行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不缓存角色、门票、许可、难度、奖励或动态等级。改导入器必须跑静态对照。
 */
package org.jfzr.game;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class StageEntryIndex {
  record Header(boolean randomSectors, boolean playerLevel, int level, String type, String dailyLimit) {}

  private static final String ROWS =
      """
      SELECT t.Id, t.RandomSector_Enable, t.IsStageLevelByPlayer, t.Level, t.StageType,
             t.MaxDailyPlayCount, s.Id, s.row_id
      FROM StageInfo t LEFT JOIN Sector s
        ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)
      WHERE t.Id IS NOT NULL
      ORDER BY t.row_id,s.row_id
      """;

  private final Map<String, Header> headers;
  private final Map<String, Map<String, Long>> sectors;

  private StageEntryIndex(Map<String, Header> headers, Map<String, Map<String, Long>> sectors) {
    this.headers = Map.copyOf(headers);
    sectors.replaceAll((stage, byName) -> Map.copyOf(byName));
    this.sectors = Map.copyOf(sectors);
  }

  static StageEntryIndex read(Connection database) throws SQLException {
    if (!compatible(database)) {
      return null;
    }
    var headers = new HashMap<String, Header>();
    var sectors = new HashMap<String, Map<String, Long>>();
    try (var select = database.createStatement(); var rows = select.executeQuery(ROWS)) {
      while (rows.next()) {
        String stage = rows.getString(1);
        if (!headers.containsKey(stage)) {
          headers.put(stage, header(rows));
        }
        String sector = rows.getString(7);
        if (sector != null) {
          sectors.computeIfAbsent(stage, unused -> new HashMap<>()).putIfAbsent(sector, rows.getLong(8));
        }
      }
    }
    if (headers.isEmpty()) {
      return null;
    }
    return new StageEntryIndex(headers, sectors);
  }

  private static Header header(ResultSet rows) throws SQLException {
    boolean random = Boolean.parseBoolean(rows.getString(2));
    boolean variable = Boolean.parseBoolean(rows.getString(3));
    return new Header(random, variable, fixedLevel(rows.getString(4)), rows.getString(5), rows.getString(6));
  }

  private static int fixedLevel(String value) {
    if (value == null || value.isBlank()) {
      return 0;
    }
    try {
      return (int) Double.parseDouble(value.trim());
    } catch (NumberFormatException invalid) {
      return 0;
    }
  }

  // 不完整的测试数据库或有特殊排序规则的外部表沿用原查询，不把缺列误当作零值。
  private static boolean compatible(Connection database) throws SQLException {
    String ddl = "SELECT sql FROM sqlite_master WHERE type='table' AND name IN ('StageInfo','Sector')";
    int count = 0;
    try (var select = database.createStatement(); var rows = select.executeQuery(ddl)) {
      while (rows.next()) {
        if (rows.getString(1).toUpperCase(Locale.ROOT).contains("COLLATE")) {
          return false;
        }
        count++;
      }
    }
    return count == 2
        && matches(database, "PRAGMA table_info(StageInfo)",
            Set.of("Id", "RandomSector_Enable", "IsStageLevelByPlayer", "Level", "StageType", "MaxDailyPlayCount"))
        && matches(database, "PRAGMA table_info(Sector)", Set.of("Id", "_parent_row_id", "_parent_table"));
  }

  private static boolean matches(Connection database, String sql, Set<String> expected) throws SQLException {
    boolean primaryKey = false;
    int found = 0;
    try (var select = database.createStatement(); var rows = select.executeQuery(sql)) {
      while (rows.next()) {
        String name = rows.getString("name");
        String type = rows.getString("type");
        if (expected.contains(name) && "TEXT".equalsIgnoreCase(type)) {
          found++;
        }
        if ("row_id".equals(name) && "INTEGER".equalsIgnoreCase(type) && rows.getInt("pk") == 1) {
          primaryKey = true;
        }
      }
    }
    return primaryKey && found == expected.size();
  }

  Header lookup(String stage) {
    Header entry = headers.get(stage);
    if (entry == null) {
      throw new IllegalArgumentException("Unknown configured stage: " + stage);
    }
    return entry;
  }

  long sectorId(String stage, String sector) {
    var names = sectors.get(stage);
    if (names == null || sector == null) {
      return -1L;
    }
    return names.getOrDefault(sector, -1L);
  }
}
