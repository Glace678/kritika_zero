/* 【模块职责】以已绑定的关卡图查询关卡、双下标波次及扇区；数据库保留村庄、路线和角色等级信息。
 * 【上游入口与下游输出】启动关联只读目录，StageBusinessFrames、StageWaveRuntime 和关卡切换按同一快照查询。
 * 【线程模型与不变量】目录只读，依赖会话的 SQL 使用短连接；相同触发组的多个子项不可合并。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整目录和数据库映射先跑 UniversalStageRegression，勿绕过入口执照。
 */

package org.jfzr.data.dao;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.physics.navigation.ExpandedExplorationNav;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageActionCatalog;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageExplorationGuard;
import org.jfzr.world.stage.StagePortals;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class StageInfoDao {
  private final Database db;
  private final WaveSpawner.View waveView;
  private record SectorScope(String stage, String sector) {}

  private final Map<SectorScope, StageActionCatalog> actions = new ConcurrentHashMap<>();
  private final Map<SectorScope, List<SdbSectorReader.Pop>> initialLayouts = new ConcurrentHashMap<>();
  private volatile StageExplorationGuard.RouteBook exploration;
  private volatile Map<String, StartGeometry> startingPositions;
  private static final String START_GEOMETRY = """
      SELECT t.Id,t.StartingPosition,t.StartingRectangle,s.SectorCenterPosition
        FROM StageInfo t LEFT JOIN Sector s
          ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) AND s.Id=t.StartingSectorId
      """;

  public String stageByRowId(long inputDb) {
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findStageInfo =
              connection.prepareStatement("SELECT Id FROM StageInfo WHERE row_id=?"); ) {
        findStageInfo.setLong(1, inputDb);

        try (ResultSet rows = findStageInfo.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5 StageInfo.row_id=" + inputDb + " \u5931\u8d25", failure);
    }
  }

  public StageInfoDao(Database inputDb) {
    this(inputDb, WaveSpawner.view());
  }

  public StageInfoDao(Database inputDb, WaveSpawner.View waveView) {
    this.db = inputDb;
    this.waveView = java.util.Objects.requireNonNull(waveView);
  }

  public UniversalStageCatalog catalog() {
    return waveView.catalog();
  }

  /** Opt-in review of the shared layout; never installs a collision overlay or moves a role. */
  public void preloadExploration(Connection readOnly) throws SQLException {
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
      float[] start = explorationSpawn(readOnly, navigation.stage(), navigation.sector(), scope.map());
      exploration = StageExplorationGuard.review(catalog(), navigation, scope, start);
    } catch (IOException | IllegalArgumentException invalid) {
      throw new IllegalStateException("Exploration layout was not admitted", invalid);
    }
  }

  private static float[] explorationSpawn(Connection source, String stage, String sector, String map)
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

  public List<Integer> explorationRouteFromSpawn(String stage, String sector, String map, double x, double z) {
    var reviewed = exploration;
    if (reviewed == null) {
      return List.of();
    }
    return reviewed.routeFromSpawn(stage, sector, map, x, z);
  }

  public StageActionCatalog scriptedActions(Connection connection, String stage, String sector) {
    return actions.computeIfAbsent(new SectorScope(stage, sector), scope -> {
      try {
        return StageActionCatalog.compileSector(connection, catalog(), scope.stage(), scope.sector());
      } catch (Exception failure) {
        throw new IllegalStateException("Cannot verify scripted stage objects: " + stage + "/" + sector, failure);
      }
    });
  }

  /**
   * 只复用本进程已与 SQLite 静态表逐项比对的有源布阵；不缓存角色、生命、掉落或关卡世代。
   * 配表导入是独立进程操作；重载时新 GameContext 使用新 DAO，不沿用旧布阵。
   */
  public List<SdbSectorReader.Pop> preparedInitial(Connection connection, String stage, String sector) {
    if (Boolean.getBoolean("jfzr.p14.stageSqlFallback")) {
      return verifiedInitial(connection, stage, sector);
    }
    var scope = new SectorScope(stage, sector);
    var prepared = initialLayouts.get(scope);
    if (prepared != null) {
      return prepared;
    }
    var graph = catalog().stage(stage);
    if (graph == null || !graph.sectors().containsKey(sector)) {
      return verifiedInitial(connection, stage, sector);
    }

    var verified = verifiedInitial(connection, stage, sector);
    var prior = initialLayouts.putIfAbsent(scope, verified);
    return prior == null ? verified : prior;
  }

  /** 0xF704 只携带序号；数据库场景和客户端序列必须逐一相符，不能在错位时继续生成。 */
  public List<SdbSectorReader.Pop> verifiedInitial(Connection connection, String stage, String sector) {
    long row = SdbSectorReader.sectorRowId(connection, stage, sector);
    if (row < 0) {
      throw new IllegalArgumentException("Missing stage registration: " + stage + "/" + sector);
    }
    var source = catalog().stage(stage);
    if (source == null) {
      return List.copyOf(SdbSectorReader.popInfos(connection, row));
    }
    var area = source.sectors().get(sector);
    if (area == null || !area.map().equals(scenePath(connection, row))) {
      throw new IllegalStateException("Scene mismatch: " + stage + "/" + sector);
    }
    String sql = """
        SELECT _ordinal,NpcId,Position,Direction,coalesce(DefaultActionId,''),
               coalesce(LocationId,''),coalesce(nullif(TeamId,''),'NPC')
        FROM PopInfo WHERE _parent_row_id=? AND _parent_table='Sector'
          AND _parent_type='Apple::Sdb::Sector' ORDER BY CAST(_ordinal AS INTEGER)
        """;
    var validated = new ArrayList<SdbSectorReader.Pop>(area.initial().size());
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, row);
      try (var rows = query.executeQuery()) {
        for (var entry : area.initial()) {
          if (!rows.next() || !sameActor(rows, entry)) {
            String id = stage + "/" + sector + "/" + entry.ordinal();
            throw new IllegalStateException("Initial actor mismatch: " + id);
          }
          validated.add(new SdbSectorReader.Pop(entry.ordinal(), entry.npc(), entry.sourcePosition(),
              entry.sourceDirection(), entry.location(), entry.team()));
        }
        if (rows.next()) {
          throw new IllegalStateException("Initial population mismatch: " + stage + "/" + sector);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot verify initial actors: " + stage + "/" + sector, failure);
    }
    return List.copyOf(validated);
  }

  private static boolean sameActor(ResultSet rows, StageGraph.Population actor) throws SQLException {
    return Integer.toString(actor.ordinal()).equals(rows.getString(1))
        && actor.npc().equals(rows.getString(2)) && actor.sourcePosition().equals(rows.getString(3))
        && actor.sourceDirection().equals(rows.getString(4)) && actor.action().equals(rows.getString(5))
        && actor.location().equals(rows.getString(6)) && actor.team().equals(rows.getString(7));
  }

  /** 只生成候选，不消费入场费；调用者还须核验关卡授权、步数解锁和票券事务。 */
  public ParallelMazeRules.Route verifiedMazeBranch(Connection connection, int step, int branch) {
    var maze = catalog().references().maze();
    if (maze == null || !maze.steps().contains(step) || branch < 0 || branch >= maze.branches().size()) {
      throw new IllegalArgumentException("Unknown maze step or candidate");
    }
    var source = maze.branches().get(branch);
    var stage = catalog().stage(source.sourceStage());
    var available = new ArrayList<StageGraph.Sector>();
    for (var sector : source.available()) {
      if (source.excluded().contains(sector) || verifiedInitial(connection, stage.id(), sector).isEmpty()) {
        throw new IllegalStateException("Unverified maze sector: " + stage.id() + "/" + sector);
      }
      available.add(stage.sectors().get(sector));
    }
    if (verifiedInitial(connection, stage.id(), source.boss()).isEmpty()) {
      throw new IllegalStateException("Missing maze boss content: " + source.boss());
    }
    return new ParallelMazeRules.Route(maze, step, stage.id(), available, stage.sectors().get(source.boss()));
  }

  /** 位置来自房间已核实的服务端落点，不从上行取坐标；必须同时命中 XML 与只读 SQL 的内矩形。 */
  public List<WaveSpawner.WaveNpc> verifiedLocation(
      Connection connection, String stage, String sector, StageGraph.LocationEffect event,
      double x, double z) throws Exception {
    var area = catalog().sector(stage, sector);
    if (area == null || !area.locations().contains(event) || event.monsters() != 0 || !event.contains(x, z)) {
      return List.of();
    }
    if (!QuestSceneDao.locationsAt(connection, stage, sector, x, z).contains(event.id())) {
      throw new IllegalStateException("Location registration mismatch: " + stage + "/" + sector);
    }
    String sql = """
        SELECT m._ordinal,m.NpcId,m.Position,m.Direction,coalesce(m.DefaultActionId,'')
        FROM CreateMonsterInfo m JOIN SectorSpecificEventInfo e
          ON m._parent_table='SectorSpecificEventInfo' AND CAST(m._parent_row_id AS INTEGER)=e.row_id
        WHERE e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=? AND e.Id=?
        ORDER BY CAST(m._ordinal AS INTEGER),m.row_id
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, SdbSectorReader.sectorRowId(connection, stage, sector));
      query.setString(2, event.id());
      try (var rows = query.executeQuery()) {
        for (var actor : event.actors()) {
          if (!rows.next() || !Integer.toString(actor.ordinal()).equals(rows.getString(1))
              || !actor.npc().equals(rows.getString(2))
              || !actor.sourcePosition().equals(rows.getString(3))
              || !actor.sourceDirection().equals(rows.getString(4))
              || !actor.action().equals(rows.getString(5))) {
            throw new IllegalStateException("Location actor registration mismatch: " + event.id());
          }
        }
        if (rows.next()) {
          throw new IllegalStateException("Unexpected location actor: " + event.id());
        }
      }
    }
    var result = waveView.location(stage, sector, event.id());
    if (result.size() != event.actors().size()) {
      throw new IllegalStateException("Missing compiled event actor: " + event.id());
    }
    return result;
  }

  private static String scenePath(Connection connection, long row) {
    try (var statement = connection.prepareStatement("SELECT SectorPath FROM Sector WHERE row_id=?")) {
      statement.setLong(1, row);
      try (var result = statement.executeQuery()) {
        return result.next() ? result.getString(1) : null;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read registered map failed", failure);
    }
  }

  public int stageLevel(String stageLevelKey) {
    if (!(stageLevelKey != null && !stageLevelKey.isBlank())) {
      return 0;
    }

    try (Connection connection = this.db.open();
        PreparedStatement findStageInfo =
            connection.prepareStatement("SELECT Level FROM StageInfo WHERE Id=?"); ) {
      int number;

      findStageInfo.setString(1, stageLevelKey);

      try (ResultSet rows = findStageInfo.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }

        String text = rows.getString(1);
        if (text == null) {
          return 0;
        }

        text = text.trim();
        if (text.isEmpty()) {
          return 0;
        }

        try {
          number = (int) Double.parseDouble(text);
        } catch (NumberFormatException numberFormatException) {
          return 0;
        }
      }

      return number;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5 StageInfo.Level \u5931\u8d25: " + stageLevelKey, failure);
    }
  }

  public int effectiveStageLevel(String stage, long character) {
    String sql =
        "SELECT Level,IsStageLevelByPlayer,(SELECT level FROM game_character WHERE id=?)"
            + " FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var connection = db.open();
        var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, character);
      statement.setString(2, stage);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }

        if (Boolean.parseBoolean(rows.getString(2))) {
          int actual = rows.getInt(3);
          if (rows.wasNull() || actual < 1) {
            throw new IllegalStateException("Stage level requires a selected character");
          }

          return actual;
        }
        String fixed = rows.getString(1);
        if (fixed == null || fixed.isBlank()) {
          return 0;
        }

        try {
          return (int) Double.parseDouble(fixed.trim());
        } catch (NumberFormatException invalid) {
          return 0;
        }
      }
    } catch (SQLException error) {
      throw new IllegalStateException("Read effective stage level failed", error);
    }
  }

  public String setting(String key) {
    String result = optionalSetting(key);
    if (result == null) {
      throw new IllegalStateException("Missing gameplay setting: " + key);
    }

    return result;
  }

  public String optionalSetting(String optionalSettingKey) {
    try (Connection connection = this.db.open();
        PreparedStatement findGameplaySetting =
            connection.prepareStatement("SELECT value FROM gameplay_setting WHERE key=?"); ) {
      findGameplaySetting.setString(1, optionalSettingKey);

      try (ResultSet rows = findGameplaySetting.executeQuery()) {
        if (rows.next()) {
          return rows.getString(1);
        }
      }

      return null;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read gameplay setting failed", sqlFailure);
    }
  }

  public int frameIndex(String frameIndexKey) {
    try (Connection connection = this.db.open();
        PreparedStatement findProtocolFrameBinding =
            connection.prepareStatement(
                "SELECT frame_index FROM protocol_frame_binding WHERE key=?"); ) {
      findProtocolFrameBinding.setString(1, frameIndexKey);

      try (ResultSet rows = findProtocolFrameBinding.executeQuery()) {
        if (rows.next()) {
          return rows.getInt(1);
        }
      }

      throw new IllegalStateException("Missing protocol frame binding: " + frameIndexKey);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read protocol frame binding failed", sqlFailure);
    }
  }

  public int[] sequence(String sequenceKey) {
    ArrayList<Integer> entries = new ArrayList<>();

    try {
      int[] numbers;
      try (Connection connection = this.db.open();
          PreparedStatement findProtocolFrameSequence =
              connection.prepareStatement(
                  "SELECT frame_index FROM protocol_frame_sequence WHERE name=? ORDER BY ordinal"); ) {
        findProtocolFrameSequence.setString(1, sequenceKey);

        try (ResultSet rows = findProtocolFrameSequence.executeQuery()) {
          while (rows.next()) {
            entries.add(rows.getInt(1));
          }
        }

        if (entries.isEmpty()) {
          throw new IllegalStateException("Missing frame sequence: " + sequenceKey);
        }

        numbers = entries.stream().mapToInt(Integer::intValue).toArray();
      }

      return numbers;
    } catch (Exception failure) {
      throw new IllegalStateException("Read frame sequence failed", failure);
    }
  }

  public StageInfoDao.Destination destination(
      String destinationKey, String inputDestinationKey, String localDestinationKey) {
    return destination(destinationKey, inputDestinationKey, localDestinationKey, null);
  }

  public Destination destination(
      String destinationKey, String inputDestinationKey, String localDestinationKey,
      StageGraph.Endpoint incoming) {
    var stage = catalog().stage(destinationKey);
    if (stage != null) {
      var target = StagePortals.destination(stage, inputDestinationKey, localDestinationKey, incoming);
      return target == null ? null : new Destination(target.stage(), target.sector(), target.gate());
    }
    try {
      StageInfoDao.Destination currentDestination;
      try (Connection connection = this.db.open();
          PreparedStatement findWarpGate =
              connection.prepareStatement(
                  "SELECT target.StageId,target.SectorId,target.WarpGateId FROM WarpGate origin JOIN WarpGateLinkInfo link ON origin._parent_table='WarpGateLinkInfo' AND origin._parent_row_id=CAST(link.row_id AS TEXT) JOIN StageInfo owner ON link._parent_table='StageInfo' AND link._parent_row_id=CAST(owner.row_id AS TEXT) JOIN WarpGate target ON target._parent_table='WarpGateLinkInfo' AND target._parent_row_id=origin._parent_row_id AND target.row_id<>origin.row_id WHERE owner.Id=? AND origin.StageId=? AND origin.SectorId=? AND origin.WarpGateId=? ORDER BY link.row_id,target.row_id"); ) {
        findWarpGate.setString(1, destinationKey);
        findWarpGate.setString(2, destinationKey);
        findWarpGate.setString(3, inputDestinationKey);
        findWarpGate.setString(4, localDestinationKey);

        try (ResultSet rows = findWarpGate.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          StageInfoDao.Destination localDestination =
              new StageInfoDao.Destination(rows.getString(1), rows.getString(2), rows.getString(3));
          if (rows.next()) {
            throw new IllegalStateException(
                "Ambiguous portal link: "
                    + destinationKey
                    + "/"
                    + inputDestinationKey
                    + "/"
                    + localDestinationKey);
          }

          currentDestination = localDestination;
        }
      }

      return currentDestination;
    } catch (Exception failure) {
      throw new IllegalStateException("Read portal link failed", failure);
    }
  }

  /** Called only after trusted startup import, before live room dispatch. */
  public void preloadStartingPositions(Connection connection) throws SQLException {
    var stageColumns = java.util.Set.of("StartingPosition", "StartingRectangle", "StartingSectorId");
    if (!hasColumns(connection, "StageInfo", stageColumns)
        || !hasColumns(connection, "Sector", java.util.Set.of("SectorCenterPosition"))) {
      return;
    }
    var rowsByStage = new HashMap<String, StartGeometry>();
    try (var query = connection.createStatement();
        var rows = query.executeQuery(START_GEOMETRY + " WHERE t.Id IS NOT NULL ORDER BY t.row_id,s.row_id")) {
      while (rows.next()) {
        rowsByStage.putIfAbsent(rows.getString(1), startGeometry(rows));
      }
    }
    startingPositions = Map.copyOf(rowsByStage);
  }

  private static boolean hasTable(Connection connection, String table) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM sqlite_schema WHERE type IN ('table','view') AND name=? COLLATE NOCASE")) {
      query.setString(1, table);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean hasColumns(Connection connection, String table, java.util.Set<String> expected)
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

  public float[] startingPosition(String stage) {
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

  private record StartGeometry(String position, String rectangle, String sectorCenter) {}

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

  public float[] spawn(StageInfoDao.Destination inputDestination) {
    var stage = catalog().stage(inputDestination.stageId());
    if (stage != null) {
      var sector = stage.sectors().get(inputDestination.sectorId());
      if (sector == null) {
        throw new IllegalArgumentException("Unknown portal sector: " + inputDestination);
      }
      return StagePortals.spawn(
          sector, inputDestination.gateId(), Double.parseDouble(setting("warp_spawn_margin")));
    }
    try {
      float[] floatArray;
      try (Connection connection = this.db.open();
          PreparedStatement findWarpGate =
              connection.prepareStatement(
                  "SELECT g.Position,g.Direction,s.SectorCenterPosition FROM WarpGate g JOIN Sector s ON g._parent_table='Sector' AND g._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? AND g.Id=? ORDER BY t.row_id,s.row_id,g.row_id LIMIT 1"); ) {
        findWarpGate.setString(1, inputDestination.stageId());
        findWarpGate.setString(2, inputDestination.sectorId());
        findWarpGate.setString(3, inputDestination.gateId());

        try (ResultSet rows = findWarpGate.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalStateException("Missing portal spawn: " + inputDestination);
          }

          double[] amounts = SdbSectorReader.parseVec(rows.getString(1));
          double[] currentAmounts = SdbSectorReader.parseVec(rows.getString(2));
          double[] localAmounts = SdbSectorReader.parseVec(rows.getString(3));
          if (amounts == null
              || amounts.length != 2
              || currentAmounts == null
              || currentAmounts.length != 3
              || localAmounts == null
              || localAmounts.length != 3) {
            throw new IllegalStateException("Invalid portal geometry: " + inputDestination);
          }

          double doubleValue = Double.parseDouble(this.setting("warp_spawn_margin"));
          floatArray =
              new float[] {
                (float) (amounts[0] + currentAmounts[0] * doubleValue),
                (float) localAmounts[1],
                (float) (amounts[1] + currentAmounts[2] * doubleValue),
                (float) currentAmounts[0],
                (float) currentAmounts[2]
              };
        }
      }

      return floatArray;
    } catch (Exception failure) {
      throw new IllegalStateException("Read portal geometry failed", failure);
    }
  }

  public StageInfoDao.Segment sectorSegment(
      String sectorSegmentKey, String inputSectorSegmentKey, String localSectorSegmentKey) {
    try {
      StageInfoDao.Segment segment;
      try (Connection connection = this.db.open();
          PreparedStatement findSectorFrameSegment =
              connection.prepareStatement(
                  "SELECT frame_lo,frame_hi FROM sector_frame_segment WHERE stage_id=? AND sector_id=? AND kind=?"); ) {
        findSectorFrameSegment.setString(1, sectorSegmentKey);
        findSectorFrameSegment.setString(2, inputSectorSegmentKey);
        findSectorFrameSegment.setString(3, localSectorSegmentKey);

        try (ResultSet rows = findSectorFrameSegment.executeQuery()) {
          segment = rows.next() ? new StageInfoDao.Segment(rows.getInt(1), rows.getInt(2)) : null;
        }
      }

      return segment;
    } catch (Exception failure) {
      throw new IllegalStateException("Read sector frames failed", failure);
    }
  }

  public List<String> baseNpcs(String baseNpcsKey, String inputBaseNpcsKey) {
    var stage = catalog().stage(baseNpcsKey);
    if (stage != null) {
      var area = stage.sectors().get(inputBaseNpcsKey);
      return area == null ? List.of() : area.initial().stream().map(StageGraph.Population::npc).toList();
    }
    try {
      List entries;
      try (Connection connection = this.db.open()) {
        long sectorRowId = SdbSectorReader.sectorRowId(connection, baseNpcsKey, inputBaseNpcsKey);
        entries =
            SdbSectorReader.popInfos(connection, sectorRowId).stream()
                .map(SdbSectorReader.Pop::npcId)
                .toList();
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException("Read stage NPCs failed", failure);
    }
  }

  public boolean bossSector(String bossSectorKey, String inputBossSectorKey) {
    var stage = catalog().stage(bossSectorKey);
    if (stage != null) {
      var sector = stage.sectors().get(inputBossSectorKey);
      return sector != null && sector.boss();
    }
    try {
      boolean enabled;
      try (Connection connection = this.db.open();
          PreparedStatement findSector =
              connection.prepareStatement(
                  "SELECT s.IsBossSector FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1"); ) {
        findSector.setString(1, bossSectorKey);
        findSector.setString(2, inputBossSectorKey);

        try (ResultSet rows = findSector.executeQuery()) {
          enabled = rows.next() && "true".equalsIgnoreCase(rows.getString(1));
        }
      }

      return enabled;
    } catch (Exception failure) {
      throw new IllegalStateException("Read sector type failed", failure);
    }
  }

  // SDB data is imported offline. Per-DAO immutable publication, not a cache of mutable
  // room/character state. Each Database instance gets its own view; failures are not cached.
  private volatile java.util.Set<String> bossIds;

  public boolean bossNpc(String id) {
    if (id == null) {
      return false;
    }

    var ids = bossIds;
    if (ids == null) {
      synchronized (this) {
        if ((ids = bossIds) == null) {
          var loaded = new java.util.HashSet<String>();
          try (Connection connection = db.open()) {
            boolean hasNamed = hasTable(connection, "NamedNpc");
            String sql = hasNamed
                ? "SELECT Id FROM Npc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL UNION ALL SELECT Id FROM NamedNpc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL"
                : "SELECT Id FROM Npc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL";
            try (PreparedStatement findNpc = connection.prepareStatement(sql);
                ResultSet rows = findNpc.executeQuery()) {
              while (rows.next()) {
                loaded.add(rows.getString(1));
              }
            }
          } catch (SQLException sqlFailure) {
            throw new IllegalStateException("Read NPC ranks failed", sqlFailure);
          }
          bossIds = ids = java.util.Set.copyOf(loaded);
        }
      }
    }

    return ids.contains(id);
  }

  public boolean bossNpc(String bossNpcKey, String inputBossNpcKey, String localBossNpcKey) {
    var stage = catalog().stage(bossNpcKey);
    if (stage != null) {
      var sector = stage.sectors().get(inputBossNpcKey);
      if (sector == null || !bossNpc(localBossNpcKey)) {
        return false;
      }
      for (var trigger : sector.triggers().values()) {
        if (localBossNpcKey.equals(trigger.condition().destroyed())
            && trigger.pools().stream().flatMap(pool -> pool.population().stream())
                .anyMatch(pop -> bossNpc(pop.npc()))) {
          return false;
        }
      }
      return true;
    }
    if (!this.bossNpc(localBossNpcKey)) {
      return false;
    } else {
      try {
        boolean enabled;
        try (Connection connection = this.db.open();
            PreparedStatement findAdditionalNpcPopInfo =
                connection.prepareStatement(
                    "SELECT 1 FROM AdditionalNpcPopInfo i JOIN AdditionalNpcPopInfosType t ON i._parent_table='AdditionalNpcPopInfosType' AND i._parent_row_id=CAST(t.row_id AS TEXT) JOIN Sector s ON t._parent_table='Sector' AND t._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo stage ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(stage.row_id AS TEXT) JOIN PopGroupInfo g ON g._parent_table='AdditionalNpcPopInfo' AND g._parent_row_id=CAST(i.row_id AS TEXT) JOIN PopInfo p ON p._parent_table='PopGroupInfo' AND p._parent_row_id=CAST(g.row_id AS TEXT) WHERE stage.Id=? AND s.Id=? AND i.Condition_DestroyedNpcId=? AND (EXISTS(SELECT 1 FROM Npc n WHERE n.Id=p.NpcId AND upper(n.Rank)='BOSS') OR EXISTS(SELECT 1 FROM NamedNpc n WHERE n.Id=p.NpcId AND upper(n.Rank)='BOSS')) LIMIT 1"); ) {
          findAdditionalNpcPopInfo.setString(1, bossNpcKey);
          findAdditionalNpcPopInfo.setString(2, inputBossNpcKey);
          findAdditionalNpcPopInfo.setString(3, localBossNpcKey);

          try (ResultSet rows = findAdditionalNpcPopInfo.executeQuery()) {
            enabled = !rows.next();
          }
        }

        return enabled;
      } catch (Exception failure) {
        throw new IllegalStateException("Read boss phase graph failed", failure);
      }
    }
  }

  public WaveSpawner.WaveGroup waveGroup(String stage, String sector, int group) {
    return waveGroup(stage, sector, group, 0);
  }

  public WaveSpawner.WaveGroup waveGroup(String stage, String sector, int group, int info) {
    return waveView.group(stage, sector, group, info);
  }

  public String nextStage(String nextStageKey) {
    if (!(nextStageKey != null && !nextStageKey.isBlank())) {
      return null;
    }

    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findStageInfo =
              connection.prepareStatement(
                  "SELECT LinkedStageId FROM StageInfo WHERE Id = ? LIMIT 1"); ) {
        findStageInfo.setString(1, nextStageKey);

        try (ResultSet rows = findStageInfo.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          String currentText = rows.getString(1);
          text = currentText != null && !currentText.isBlank() ? currentText : null;
        }
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb StageInfo.LinkedStageId \u5931\u8d25: " + nextStageKey, failure);
    }
  }

  public List<String> sectors(String sectorsKey) {
    var stage = catalog().stage(sectorsKey);
    if (stage != null) {
      return List.copyOf(stage.sectors().keySet());
    }
    ArrayList<String> entries = new ArrayList<>();
    if (!(sectorsKey != null && !sectorsKey.isBlank())) {
      return entries;
    }

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findSector =
              connection.prepareStatement(
                  "SELECT s.Id FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? ORDER BY CAST(s._ordinal AS INTEGER), s.row_id"); ) {
        findSector.setString(1, sectorsKey);

        try (ResultSet rows = findSector.executeQuery()) {
          while (rows.next()) {
            entries.add(rows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u5173\u5361\u6247\u533a\u5931\u8d25: " + sectorsKey, failure);
    }
  }

  public String startingSector(String startingSectorKey) {
    var stage = catalog().stage(startingSectorKey);
    if (stage != null) {
      return stage.start();
    }
    if (startingSectorKey != null && !startingSectorKey.isBlank()) {
      try {
        String text;
        try (Connection connection = this.db.open();
            PreparedStatement findStageInfo =
                connection.prepareStatement(
                    "SELECT StartingSectorId FROM StageInfo WHERE Id = ? LIMIT 1"); ) {
          findStageInfo.setString(1, startingSectorKey);

          try (ResultSet rows = findStageInfo.executeQuery()) {
            text = rows.next() ? rows.getString(1) : null;
          }
        }

        return text;
      } catch (Exception failure) {
        throw new IllegalStateException(
            "\u8bfb StageInfo.StartingSectorId \u5931\u8d25: " + startingSectorKey, failure);
      }
    } else {
      return null;
    }
  }

  public String firstPlayableStage() {
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findStageInfo =
              connection.prepareStatement(
                  "SELECT Id FROM StageInfo WHERE Id LIKE 'Ep%Stage%' ORDER BY row_id LIMIT 1");
          ResultSet rows = findStageInfo.executeQuery(); ) {
        text = rows.next() ? rows.getString(1) : null;
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb\u9996\u4e2a\u5173\u5361\u5931\u8d25", failure);
    }
  }

  public StageInfoDao.Segment frameSegment(String frameSegmentKey, String inputFrameSegmentKey) {
    if (frameSegmentKey != null && !frameSegmentKey.isBlank() && inputFrameSegmentKey != null) {
      try {
        StageInfoDao.Segment segment;
        try (Connection connection = this.db.open();
            PreparedStatement findStageFrameSegment =
                connection.prepareStatement(
                    "SELECT frame_lo, frame_hi, op_override FROM stage_frame_segment WHERE stage_id = ? AND kind = ?"); ) {
          findStageFrameSegment.setString(1, frameSegmentKey);
          findStageFrameSegment.setString(2, inputFrameSegmentKey);

          try (ResultSet rows = findStageFrameSegment.executeQuery()) {
            segment =
                rows.next()
                    ? new StageInfoDao.Segment(
                        rows.getInt(1), rows.getInt(2), (Integer) rows.getObject(3))
                    : null;
          }
        }

        return segment;
      } catch (Exception failure) {
        throw new IllegalStateException(
            "\u8bfb stage_frame_segment \u5931\u8d25: "
                + frameSegmentKey
                + "/"
                + inputFrameSegmentKey,
            failure);
      }
    } else {
      return null;
    }
  }

  public static record Destination(String stageId, String sectorId, String gateId) {}

  public static record Segment(int lo, int hi, Integer opOverride) {
    public Segment(int number, int inputNumber) {
      this(number, inputNumber, null);
    }
  }
}
