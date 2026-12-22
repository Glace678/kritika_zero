/* 【模块职责】读取出生点、门链接、门外落点和可选探索路线。
 * 【上游入口与下游输出】StageInfoDao 提供已绑定关卡图；村庄加载与跨扇区读取地形结果。
 * 【线程模型与不变量】启动时可发布只读出生点快照；返回新坐标，不能猜测断链目的地。
 * 【安全修改指南】用 StageStartingPositionsRegression 与真实关卡双向门表核对。
 */

package org.jfzr.data.dao;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.DoubleSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao.Destination;
import org.jfzr.physics.navigation.ExpandedExplorationNav;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.world.stage.StageExplorationGuard;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StagePortals;
import org.jfzr.world.stage.UniversalStageCatalog;

final class StageGeometryDao {
  private static final String START_COLUMNS = "SELECT t.Id,t.StartingPosition,t.StartingRectangle,s.SectorCenterPosition";
  private static final String START_JOIN = """
        FROM StageInfo t LEFT JOIN Sector s
          ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) AND s.Id=t.StartingSectorId
      """;

  private final Database db;
  private final UniversalStageCatalog catalog;
  private final DoubleSupplier spawnMargin;
  private volatile StageExplorationGuard.RouteBook exploration;
  private volatile Map<String, StartGeometry> startingPositions;

  StageGeometryDao(Database db, UniversalStageCatalog catalog, DoubleSupplier spawnMargin) {
    this.db = db;
    this.catalog = catalog;
    this.spawnMargin = spawnMargin;
  }

  Destination destination(String stageId, String sectorId, String gateId, StageGraph.Endpoint incoming) {
    var stage = catalog.stage(stageId);
    if (stage != null) {
      var target = StagePortals.destination(stage, sectorId, gateId, incoming);
      return target == null ? null : new Destination(target.stage(), target.sector(), target.gate());
    }
    return storedDestination(stageId, sectorId, gateId);
  }

  private Destination storedDestination(String stageId, String sectorId, String gateId) {
    String sql = """
        SELECT target.StageId,target.SectorId,target.WarpGateId
          FROM WarpGate origin
          JOIN WarpGateLinkInfo link ON origin._parent_table='WarpGateLinkInfo'
                                    AND origin._parent_row_id=CAST(link.row_id AS TEXT)
          JOIN StageInfo owner ON link._parent_table='StageInfo' AND link._parent_row_id=CAST(owner.row_id AS TEXT)
          JOIN WarpGate target ON target._parent_table='WarpGateLinkInfo'
                              AND target._parent_row_id=origin._parent_row_id AND target.row_id<>origin.row_id
        WHERE owner.Id=? AND origin.StageId=? AND origin.SectorId=? AND origin.WarpGateId=?
        ORDER BY link.row_id,target.row_id
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, stageId);
      query.setString(2, stageId);
      query.setString(3, sectorId);
      query.setString(4, gateId);
      try (var rows = query.executeQuery()) {
        return readDestination(rows, stageId + "/" + sectorId + "/" + gateId);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read portal link failed: " + stageId + "/" + sectorId, failure);
    }
  }

  private static Destination readDestination(ResultSet rows, String origin) throws SQLException {
    if (!rows.next()) {
      return null;
    }
    var destination = new Destination(rows.getString(1), rows.getString(2), rows.getString(3));
    if (rows.next()) {
      throw new IllegalStateException("Ambiguous portal link: " + origin);
    }
    return destination;
  }

  float[] spawn(Destination destination) {
    var stage = catalog.stage(destination.stageId());
    if (stage == null) {
      return storedSpawn(destination);
    }
    var sector = stage.sectors().get(destination.sectorId());
    if (sector == null) {
      throw new IllegalArgumentException("Unknown portal sector: " + destination);
    }
    return StagePortals.spawn(sector, destination.gateId(), spawnMargin.getAsDouble());
  }

  private float[] storedSpawn(Destination destination) {
    String sql = """
        SELECT g.Position,g.Direction,s.SectorCenterPosition FROM WarpGate g
          JOIN Sector s ON g._parent_table='Sector' AND g._parent_row_id=CAST(s.row_id AS TEXT)
          JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)
        WHERE t.Id=? AND s.Id=? AND g.Id=? ORDER BY t.row_id,s.row_id,g.row_id LIMIT 1
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, destination.stageId());
      query.setString(2, destination.sectorId());
      query.setString(3, destination.gateId());
      try (var rows = query.executeQuery()) {
        return readPortalSpawn(rows, destination);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read portal geometry failed: " + destination, failure);
    }
  }

  private float[] readPortalSpawn(ResultSet rows, Destination destination) throws SQLException {
    if (!rows.next()) {
      throw new IllegalStateException("Missing portal spawn: " + destination);
    }
    double[] point = SdbSectorReader.parseVec(rows.getString(1));
    double[] direction = SdbSectorReader.parseVec(rows.getString(2));
    double[] center = SdbSectorReader.parseVec(rows.getString(3));
    if (point == null || point.length != 2 || direction == null || direction.length != 3
        || center == null || center.length != 3) {
      throw new IllegalStateException("Invalid portal geometry: " + destination);
    }
    double margin = spawnMargin.getAsDouble();
    return new float[] {
        (float) (point[0] + direction[0] * margin), (float) center[1],
        (float) (point[1] + direction[2] * margin), (float) direction[0], (float) direction[2]
    };
  }

  void preloadStartingPositions(Connection connection) throws SQLException {
    var stageColumns = Set.of("StartingPosition", "StartingRectangle", "StartingSectorId");
    if (!hasColumns(connection, "StageInfo", stageColumns)
        || !hasColumns(connection, "Sector", Set.of("SectorCenterPosition"))) {
      return;
    }
    var byStage = new HashMap<String, StartGeometry>();
    String sql = START_COLUMNS + START_JOIN + " WHERE t.Id IS NOT NULL ORDER BY t.row_id,s.row_id";
    try (var query = connection.createStatement(); var rows = query.executeQuery(sql)) {
      while (rows.next()) {
        byStage.putIfAbsent(rows.getString(1), startGeometry(rows));
      }
    }
    startingPositions = Map.copyOf(byStage);
  }

  private static boolean hasColumns(Connection connection, String table, Set<String> expected)
      throws SQLException {
    var known = new HashSet<String>();
    String sql = "PRAGMA table_info(" + table + ")";
    try (var query = connection.createStatement(); var columns = query.executeQuery(sql)) {
      while (columns.next()) {
        known.add(columns.getString("name"));
      }
    }
    return known.containsAll(expected);
  }

  float[] startingPosition(String stageId) {
    var snapshot = startingPositions;
    if (stageId == null) {
      return decodeStart(null, null);
    }
    if (snapshot != null) {
      return decodeStart(stageId, snapshot.get(stageId));
    }
    String sql = START_COLUMNS + START_JOIN + " WHERE t.Id=? ORDER BY t.row_id,s.row_id LIMIT 1";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, stageId);
      try (var rows = query.executeQuery()) {
        return decodeStart(stageId, rows.next() ? startGeometry(rows) : null);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read configured stage spawn failed: " + stageId, failure);
    }
  }

  private static StartGeometry startGeometry(ResultSet rows) throws SQLException {
    return new StartGeometry(rows.getString(2), rows.getString(3), rows.getString(4));
  }

  private static float[] decodeStart(String stageId, StartGeometry row) {
    if (row == null) {
      throw new IllegalArgumentException("Unknown stage spawn: " + stageId);
    }
    double[] point = SdbSectorReader.parseVec(row.position());
    if (point == null) {
      point = rectangleCenter(row.rectangle(), stageId);
    }
    double[] center = SdbSectorReader.parseVec(row.sectorCenter());
    if (point.length != 2 || center == null || center.length != 3) {
      throw new IllegalStateException("Invalid configured stage spawn: " + stageId);
    }
    float[] coordinates = {(float) point[0], (float) center[1], (float) point[1]};
    for (float coordinate : coordinates) {
      if (!Float.isFinite(coordinate)) {
        throw new IllegalStateException("Nonfinite stage spawn: " + stageId);
      }
    }
    return coordinates;
  }

  private static double[] rectangleCenter(String rectangle, String stageId) {
    double[] box = SdbSectorReader.parseVec(rectangle);
    if (box == null || box.length != 4) {
      throw new IllegalStateException("Missing configured stage spawn: " + stageId);
    }
    return new double[] {(box[0] + box[2]) / 2.0, (box[1] + box[3]) / 2.0};
  }

  void preloadExploration(Connection connection) throws SQLException {
    String layout = System.getProperty("jfzr.p14.exploration.layout", "");
    if (layout.isBlank()) {
      return;
    }
    try {
      var navigation = ExpandedExplorationNav.load(Path.of(layout),
          System.getProperty("jfzr.p14.exploration.layoutSha256", ""),
          System.getProperty("jfzr.p14.exploration.sourceSha256", ""));
      var scope = new StageExplorationGuard.Scope(System.getProperty("jfzr.p14.exploration.map", ""),
          System.getProperty("jfzr.p14.exploration.stageSha256", ""),
          Double.parseDouble(System.getProperty("jfzr.p14.exploration.millimetresPerUnit", "")));
      float[] point = explorationSpawn(connection, navigation.stage(), navigation.sector(), scope.map());
      exploration = StageExplorationGuard.review(catalog, navigation, scope, point);
    } catch (IOException | IllegalArgumentException failure) {
      throw new IllegalStateException("Exploration layout was not admitted", failure);
    }
  }

  private static float[] explorationSpawn(Connection connection, String stageId, String sectorId, String map)
      throws SQLException {
    String sql = START_COLUMNS + ",s.SectorPath" + START_JOIN + " WHERE t.Id=? AND t.StartingSectorId=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, stageId);
      query.setString(2, sectorId);
      try (var rows = query.executeQuery()) {
        return readExplorationSpawn(rows, stageId, map);
      }
    }
  }

  private static float[] readExplorationSpawn(ResultSet rows, String stageId, String map) throws SQLException {
    if (!rows.next() || !map.equals(rows.getString(5))) {
      throw new IllegalArgumentException("Wrong original SQL entry map");
    }
    var start = startGeometry(rows);
    if (rows.next()) {
      throw new IllegalArgumentException("Ambiguous original SQL entry map");
    }
    return decodeStart(stageId, start);
  }

  List<Integer> explorationRouteFromSpawn(String stageId, String sectorId, String map, double x, double z) {
    var routes = exploration;
    return routes == null ? List.of() : routes.routeFromSpawn(stageId, sectorId, map, x, z);
  }

  private record StartGeometry(String position, String rectangle, String sectorCenter) {}
}
