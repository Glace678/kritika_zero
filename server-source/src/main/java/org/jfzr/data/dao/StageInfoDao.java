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
  private final StageRuleQueries rules;
  private final StageStartPositions starts;
  private final StageSpawnQueries spawns;

  private record SectorScope(String stage, String sector) {}

  private final Map<SectorScope, StageActionCatalog> actions = new ConcurrentHashMap<>();
  private final Map<SectorScope, List<SdbSectorReader.Pop>> initialLayouts =
      new ConcurrentHashMap<>();
  private volatile StageExplorationGuard.RouteBook exploration;

  public String stageByRowId(long inputDb) {
    return rules.stageByRowId(inputDb);
  }

  public StageInfoDao(Database inputDb) {
    this(inputDb, WaveSpawner.view());
  }

  public StageInfoDao(Database inputDb, WaveSpawner.View waveView) {
    this.db = inputDb;
    this.waveView = java.util.Objects.requireNonNull(waveView);
    this.rules = new StageRuleQueries(inputDb);
    this.starts = new StageStartPositions(inputDb);
    this.spawns = new StageSpawnQueries(inputDb, waveView, rules);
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
      var navigation =
          ExpandedExplorationNav.load(
              Path.of(layout),
              System.getProperty("jfzr.p14.exploration.layoutSha256", ""),
              System.getProperty("jfzr.p14.exploration.sourceSha256", ""));
      var scope =
          new StageExplorationGuard.Scope(
              System.getProperty("jfzr.p14.exploration.map", ""),
              System.getProperty("jfzr.p14.exploration.stageSha256", ""),
              Double.parseDouble(
                  System.getProperty("jfzr.p14.exploration.millimetresPerUnit", "")));
      float[] start =
          StageStartPositions.explorationSpawn(
              readOnly, navigation.stage(), navigation.sector(), scope.map());
      exploration = StageExplorationGuard.review(catalog(), navigation, scope, start);
    } catch (IOException | IllegalArgumentException invalid) {
      throw new IllegalStateException("Exploration layout was not admitted", invalid);
    }
  }

  public List<Integer> explorationRouteFromSpawn(
      String stage, String sector, String map, double x, double z) {
    var reviewed = exploration;
    if (reviewed == null) {
      return List.of();
    }
    return reviewed.routeFromSpawn(stage, sector, map, x, z);
  }

  public StageActionCatalog scriptedActions(Connection connection, String stage, String sector) {
    if (stage == null || sector == null) {
      return compileScriptedActions(connection, stage, sector);
    }
    var scope = new SectorScope(stage, sector);
    var cached = actions.get(scope);
    if (cached != null) {
      return cached;
    }
    var graph = catalog().stage(stage);
    if (graph == null || !graph.sectors().containsKey(sector)) {
      return compileScriptedActions(connection, stage, sector);
    }
    return actions.computeIfAbsent(
        scope, key -> compileScriptedActions(connection, key.stage(), key.sector()));
  }

  private StageActionCatalog compileScriptedActions(
      Connection connection, String stage, String sector) {
    try {
      return StageActionCatalog.compileSector(connection, catalog(), stage, sector);
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Cannot verify scripted stage objects: " + stage + "/" + sector, failure);
    }
  }

  /**
   * 只复用本进程已与 SQLite 静态表逐项比对的有源布阵；不缓存角色、生命、掉落或关卡世代。
   * 配表导入是独立进程操作；重载时新 GameContext 使用新 DAO，不沿用旧布阵。
   */
  public List<SdbSectorReader.Pop> preparedInitial(
      Connection connection, String stage, String sector) {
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
  public List<SdbSectorReader.Pop> verifiedInitial(
      Connection connection, String stage, String sector) {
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
    String sql =
        """
        SELECT _ordinal,NpcId,Position,Direction,coalesce(DefaultActionId,''),
               coalesce(LocationId,''),coalesce(nullif(TeamId,''),'NPC')
        FROM PopInfo WHERE _parent_row_id=? AND _parent_table='Sector'
          AND _parent_type='Apple::Sdb::Sector' ORDER BY CAST(_ordinal AS INTEGER)
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, row);
      try (var rows = query.executeQuery()) {
        return initialActors(rows, area.initial(), stage + "/" + sector);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot verify initial actors: " + stage + "/" + sector, failure);
    }
  }

  private static List<SdbSectorReader.Pop> initialActors(ResultSet rows,
      List<StageGraph.Population> actors, String sector) throws SQLException {
    var result = new ArrayList<SdbSectorReader.Pop>(actors.size());
    for (var actor : actors) {
      if (!rows.next() || !sameActor(rows, actor)) {
        throw new IllegalStateException("Initial actor mismatch: " + sector + "/" + actor.ordinal());
      }
      result.add(new SdbSectorReader.Pop(actor.ordinal(), actor.npc(), actor.sourcePosition(),
          actor.sourceDirection(), actor.location(), actor.team()));
    }
    if (rows.next()) {
      throw new IllegalStateException("Initial population mismatch: " + sector);
    }
    return List.copyOf(result);
  }

  private static boolean sameActor(ResultSet rows, StageGraph.Population actor)
      throws SQLException {
    return Integer.toString(actor.ordinal()).equals(rows.getString(1))
        && actor.npc().equals(rows.getString(2))
        && actor.sourcePosition().equals(rows.getString(3))
        && actor.sourceDirection().equals(rows.getString(4))
        && actor.action().equals(rows.getString(5))
        && actor.location().equals(rows.getString(6))
        && actor.team().equals(rows.getString(7));
  }

  /** 只生成候选，不消费入场费；调用者还须核验关卡授权、步数解锁和票券事务。 */
  public ParallelMazeRules.Route verifiedMazeBranch(Connection connection, int step, int branch) {
    var maze = catalog().references().maze();
    if (maze == null
        || !maze.steps().contains(step)
        || branch < 0
        || branch >= maze.branches().size()) {
      throw new IllegalArgumentException("Unknown maze step or candidate");
    }
    var source = maze.branches().get(branch);
    var stage = catalog().stage(source.sourceStage());
    var available = new ArrayList<StageGraph.Sector>();
    for (var sector : source.available()) {
      if (source.excluded().contains(sector)
          || verifiedInitial(connection, stage.id(), sector).isEmpty()) {
        throw new IllegalStateException("Unverified maze sector: " + stage.id() + "/" + sector);
      }
      available.add(stage.sectors().get(sector));
    }
    if (verifiedInitial(connection, stage.id(), source.boss()).isEmpty()) {
      throw new IllegalStateException("Missing maze boss content: " + source.boss());
    }
    return new ParallelMazeRules.Route(
        maze, step, stage.id(), available, stage.sectors().get(source.boss()));
  }

  /** 位置来自房间已核实的服务端落点，不从上行取坐标；必须同时命中 XML 与只读 SQL 的内矩形。 */
  public List<WaveSpawner.WaveNpc> verifiedLocation(
      Connection connection,
      String stage,
      String sector,
      StageGraph.LocationEffect event,
      double x,
      double z)
      throws Exception {
    var area = catalog().sector(stage, sector);
    if (area == null
        || !area.locations().contains(event)
        || event.monsters() != 0
        || !event.contains(x, z)) {
      return List.of();
    }
    if (!QuestSceneDao.locationsAt(connection, stage, sector, x, z).contains(event.id())) {
      throw new IllegalStateException("Location registration mismatch: " + stage + "/" + sector);
    }
    String sql =
        """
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
        verifyEventPopulation(rows, event);
      }
    }
    var result = waveView.location(stage, sector, event.id());
    if (result.size() != event.actors().size()) {
      throw new IllegalStateException("Missing compiled event actor: " + event.id());
    }
    return result;
  }

  private static void verifyEventPopulation(ResultSet rows, StageGraph.LocationEffect event) throws SQLException {
    for (var actor : event.actors()) {
      if (!rows.next() || !Integer.toString(actor.ordinal()).equals(rows.getString(1))
          || !actor.npc().equals(rows.getString(2)) || !actor.sourcePosition().equals(rows.getString(3))
          || !actor.sourceDirection().equals(rows.getString(4)) || !actor.action().equals(rows.getString(5))) {
        throw new IllegalStateException("Location actor registration mismatch: " + event.id());
      }
    }
    if (rows.next()) {
      throw new IllegalStateException("Unexpected location actor: " + event.id());
    }
  }

  private static String scenePath(Connection connection, long row) {
    try (var statement =
        connection.prepareStatement("SELECT SectorPath FROM Sector WHERE row_id=?")) {
      statement.setLong(1, row);
      try (var result = statement.executeQuery()) {
        return result.next() ? result.getString(1) : null;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read registered map failed", failure);
    }
  }

  public int stageLevel(String stageLevelKey) {
    return rules.stageLevel(stageLevelKey);
  }

  public int effectiveStageLevel(String stage, long character) {
    return rules.effectiveStageLevel(stage, character);
  }

  public String setting(String key) {
    return rules.setting(key);
  }

  public String optionalSetting(String optionalSettingKey) {
    return rules.optionalSetting(optionalSettingKey);
  }

  public int frameIndex(String frameIndexKey) {
    return rules.frameIndex(frameIndexKey);
  }

  public int[] sequence(String sequenceKey) {
    return rules.sequence(sequenceKey);
  }

  public StageInfoDao.Destination destination(
      String destinationKey, String inputDestinationKey, String localDestinationKey) {
    return destination(destinationKey, inputDestinationKey, localDestinationKey, null);
  }

  public Destination destination(
      String destinationKey,
      String inputDestinationKey,
      String localDestinationKey,
      StageGraph.Endpoint incoming) {
    var stage = catalog().stage(destinationKey);
    if (stage != null) {
      var target =
          StagePortals.destination(stage, inputDestinationKey, localDestinationKey, incoming);
      return target == null
          ? null
          : new Destination(target.stage(), target.sector(), target.gate());
    }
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
    } catch (Exception failure) {
      throw new IllegalStateException("Read portal link failed", failure);
    }
    return currentDestination;
  }

  /** Called only after trusted startup import, before live room dispatch. */
  public void preloadStartingPositions(Connection connection) throws SQLException {
    starts.preloadStartingPositions(connection);
  }

  public float[] startingPosition(String stage) {
    return starts.startingPosition(stage);
  }

  public float[] spawn(StageInfoDao.Destination inputDestination) {
    return spawns.spawn(inputDestination);
  }

  public StageInfoDao.Segment sectorSegment(
      String sectorSegmentKey, String inputSectorSegmentKey, String localSectorSegmentKey) {
    return spawns.sectorSegment(sectorSegmentKey, inputSectorSegmentKey, localSectorSegmentKey);
  }

  public List<String> baseNpcs(String baseNpcsKey, String inputBaseNpcsKey) {
    return spawns.baseNpcs(baseNpcsKey, inputBaseNpcsKey);
  }

  public boolean bossSector(String bossSectorKey, String inputBossSectorKey) {
    return spawns.bossSector(bossSectorKey, inputBossSectorKey);
  }

  // SDB data is imported offline. Per-DAO immutable publication, not a cache of mutable
  // room/character state. Each Database instance gets its own view; failures are not cached.

  public boolean bossNpc(String id) {
    return spawns.bossNpc(id);
  }

  public boolean bossNpc(String bossNpcKey, String inputBossNpcKey, String localBossNpcKey) {
    return spawns.bossNpc(bossNpcKey, inputBossNpcKey, localBossNpcKey);
  }

  public WaveSpawner.WaveGroup waveGroup(String stage, String sector, int group) {
    return spawns.waveGroup(stage, sector, group);
  }

  public WaveSpawner.WaveGroup waveGroup(String stage, String sector, int group, int info) {
    return spawns.waveGroup(stage, sector, group, info);
  }

  public String nextStage(String nextStageKey) {
    return spawns.nextStage(nextStageKey);
  }

  public List<String> sectors(String sectorsKey) {
    return spawns.sectors(sectorsKey);
  }

  public String startingSector(String startingSectorKey) {
    return spawns.startingSector(startingSectorKey);
  }

  public String firstPlayableStage() {
    return spawns.firstPlayableStage();
  }

  public StageInfoDao.Segment frameSegment(String frameSegmentKey, String inputFrameSegmentKey) {
    return spawns.frameSegment(frameSegmentKey, inputFrameSegmentKey);
  }

  public static record Destination(String stageId, String sectorId, String gateId) {}

  public static record Segment(int lo, int hi, Integer opOverride) {
    public Segment(int number, int inputNumber) {
      this(number, inputNumber, null);
    }
  }
}
