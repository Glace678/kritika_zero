// 【模块职责】预载关卡出生位置、解码几何并校验探索初始点
// 【上游入口与下游输出】StageInfoDao 传入数据库与关卡名，返回新坐标数组。
// 【线程模型与不变量】预载只替换已完整发布的只读映射；同名记录保持原顺序。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 StageStartingPositionsRegression，核对矩形中点、重复行和坏坐标。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;

final class StageStartPositions {
  private final Database db;

  StageStartPositions(Database db) { this.db = db; }

  private volatile Map<String, StartGeometry> startingPositions;

  private static final String START_GEOMETRY = """
      SELECT t.Id,t.StartingPosition,t.StartingRectangle,s.SectorCenterPosition
        FROM StageInfo t LEFT JOIN Sector s
          ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) AND s.Id=t.StartingSectorId
      """;

  private record StartGeometry(String position, String rectangle, String sectorCenter) {}

  void preloadStartingPositions(Connection connection) throws SQLException {
    var stageColumns = java.util.Set.of("StartingPosition", "StartingRectangle", "StartingSectorId");
    if (!hasColumns(connection, "StageInfo", stageColumns)
        || !hasColumns(connection, "Sector", java.util.Set.of("SectorCenterPosition"))) {
      return;
    }
    var rowsByStage = new HashMap<String, StartGeometry>();
    try (var query = connection.createStatement();
        var rows = query.executeQuery(START_GEOMETRY + " WHERE t.Id IS NOT NULL ORDER BY t.row_id,s.row_id")) {
      while (rows.next()) {
        String stage = rows.getString(1);
        if (!rowsByStage.containsKey(stage)) {
          rowsByStage.put(stage, startGeometry(rows));
        }
      }
    }
    startingPositions = Map.copyOf(rowsByStage);
  }

  static boolean hasTable(Connection connection, String table) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM sqlite_schema WHERE type IN ('table','view') AND name=? COLLATE NOCASE")) {
      query.setString(1, table);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static boolean hasColumns(Connection connection, String table, java.util.Set<String> expected)
      throws SQLException {
    var known = new java.util.HashSet<String>();
    String schema = "PRAGMA table_info(" + table + ")";
    try (var query = connection.createStatement(); var columns = query.executeQuery(schema)) {
      while (columns.next()) {
        known.add(columns.getString("name"));
      }
    }
    return known.containsAll(expected);
  }

  float[] startingPosition(String stage) {
    var snapshot = startingPositions;
    if (snapshot != null) {
      if (stage == null) {
        return decodeStart(null, null);
      }
      return decodeStart(stage, snapshot.get(stage));
    }
    String sql = START_GEOMETRY + " WHERE t.Id=? ORDER BY t.row_id,s.row_id LIMIT 1";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, stage);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return decodeStart(stage, null);
        }
        return decodeStart(stage, startGeometry(rows));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read configured stage spawn failed: " + stage, failure);
    }
  }

  private static StartGeometry startGeometry(ResultSet rows) throws SQLException {
    return new StartGeometry(rows.getString(2), rows.getString(3), rows.getString(4));
  }

  private static float[] decodeStart(String stage, StartGeometry row) {
    if (row == null) {
      throw new IllegalArgumentException("Unknown stage spawn: " + stage);
    }
    double[] point = SdbSectorReader.parseVec(row.position());
    if (point == null) {
      double[] box = SdbSectorReader.parseVec(row.rectangle());
      if (box == null || box.length != 4) {
        throw new IllegalStateException("Missing configured stage spawn: " + stage);
      }
      point = new double[] {(box[0] + box[2]) / 2.0, (box[1] + box[3]) / 2.0};
    }
    double[] center = SdbSectorReader.parseVec(row.sectorCenter());
    if (point.length != 2 || center == null || center.length != 3) {
      throw new IllegalStateException("Invalid configured stage spawn: " + stage);
    }
    float[] coordinates = new float[] {(float) point[0], (float) center[1], (float) point[1]};
    for (float coordinate : coordinates) {
      if (!Float.isFinite(coordinate)) {
        throw new IllegalStateException("Nonfinite stage spawn: " + stage);
      }
    }
    return coordinates;
  }
  static float[] explorationSpawn(Connection source, String stage, String sector, String map)
      throws SQLException {
    String sql = START_GEOMETRY.replace("s.SectorCenterPosition", "s.SectorCenterPosition,s.SectorPath")
        + " WHERE t.Id=? AND t.StartingSectorId=?";
    try (var query = source.prepareStatement(sql)) {
      query.setString(1, stage);
      query.setString(2, sector);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || !map.equals(rows.getString(5))) {
          throw new IllegalArgumentException("Wrong original SQL entry map");
        }
        var geometry = startGeometry(rows);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous original SQL entry map");
        }
        return decodeStart(stage, geometry);
      }
    }
  }
}
