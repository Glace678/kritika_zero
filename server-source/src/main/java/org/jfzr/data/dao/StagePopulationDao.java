/* 【模块职责】核对真实关卡的首批怪物、位置事件布阵、脚本动作与首领换相。
 * 【上游入口与下游输出】关卡加载读取 SQLite 与同一份只读 StageGraph；结果供房间业务消费。
 * 【线程模型与不变量】缓存只含已核对的静态数据，不保留怪物生命、角色或关卡世代。
 * 【安全修改指南】保留原 XML / SQL 位置不变量及 Phase19 中段 LocationEffect 真路径。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageActionCatalog;
import org.jfzr.world.stage.StageGraph;

final class StagePopulationDao {
  private final Database db;
  private final WaveSpawner.View waves;
  private final StageBossRanks bossRanks;
  private final Map<SectorScope, StageActionCatalog> actions = new ConcurrentHashMap<>();
  private final Map<SectorScope, List<SdbSectorReader.Pop>> layouts = new ConcurrentHashMap<>();

  StagePopulationDao(Database db, WaveSpawner.View waves) {
    this.db = db;
    this.waves = waves;
    bossRanks = new StageBossRanks(db);
  }

  StageActionCatalog scriptedActions(Connection connection, String stageId, String sectorId) {
    return actions.computeIfAbsent(new SectorScope(stageId, sectorId), scope -> {
      try {
        return StageActionCatalog.compileSector(connection, waves.catalog(), scope.stageId(), scope.sectorId());
      } catch (Exception failure) {
        throw new IllegalStateException("Cannot verify scripted stage objects: " + scope, failure);
      }
    });
  }

  List<SdbSectorReader.Pop> preparedInitial(Connection connection, String stageId, String sectorId) {
    if (Boolean.getBoolean("jfzr.p14.stageSqlFallback")) {
      return verifiedInitial(connection, stageId, sectorId);
    }
    var scope = new SectorScope(stageId, sectorId);
    var cached = layouts.get(scope);
    if (cached != null) {
      return cached;
    }
    var area = waves.catalog().sector(stageId, sectorId);
    if (area == null) {
      return verifiedInitial(connection, stageId, sectorId);
    }
    var verified = verifiedInitial(connection, stageId, sectorId);
    var prior = layouts.putIfAbsent(scope, verified);
    return prior == null ? verified : prior;
  }

  List<SdbSectorReader.Pop> verifiedInitial(Connection connection, String stageId, String sectorId) {
    var scope = new SectorScope(stageId, sectorId);
    long rowId = SdbSectorReader.sectorRowId(connection, stageId, sectorId);
    if (rowId < 0) {
      throw new IllegalArgumentException("Missing stage registration: " + scope);
    }
    var stage = waves.catalog().stage(stageId);
    if (stage == null) {
      return List.copyOf(SdbSectorReader.popInfos(connection, rowId));
    }
    var area = stage.sectors().get(sectorId);
    if (area == null || !area.map().equals(scenePath(connection, rowId))) {
      throw new IllegalStateException("Scene mismatch: " + scope);
    }
    String sql = """
        SELECT _ordinal,NpcId,Position,Direction,coalesce(DefaultActionId,''),
               coalesce(LocationId,''),coalesce(nullif(TeamId,''),'NPC')
        FROM PopInfo WHERE _parent_row_id=? AND _parent_table='Sector'
          AND _parent_type='Apple::Sdb::Sector' ORDER BY CAST(_ordinal AS INTEGER)
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, rowId);
      return checkedPopulation(query, area.initial(), scope);
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot verify initial actors: " + scope, failure);
    }
  }

  private static List<SdbSectorReader.Pop> checkedPopulation(
      PreparedStatement query, List<StageGraph.Population> actors, SectorScope scope) throws SQLException {
    var result = new ArrayList<SdbSectorReader.Pop>(actors.size());
    try (var rows = query.executeQuery()) {
      for (var actor : actors) {
        readInitialActor(rows, actor, scope);
        result.add(new SdbSectorReader.Pop(actor.ordinal(), actor.npc(), actor.sourcePosition(),
            actor.sourceDirection(), actor.location(), actor.team()));
      }
      if (rows.next()) {
        throw new IllegalStateException("Initial population mismatch: " + scope);
      }
    }
    return List.copyOf(result);
  }

  private static void readInitialActor(ResultSet rows, StageGraph.Population actor, SectorScope scope)
      throws SQLException {
    if (!readActor(rows, actor) || !actor.location().equals(rows.getString(6))
        || !actor.team().equals(rows.getString(7))) {
      throw new IllegalStateException("Initial actor mismatch: " + scope + "/" + actor.ordinal());
    }
  }

  private static boolean readActor(ResultSet rows, StageGraph.Population actor) throws SQLException {
    return rows.next() && Integer.toString(actor.ordinal()).equals(rows.getString(1))
        && actor.npc().equals(rows.getString(2)) && actor.sourcePosition().equals(rows.getString(3))
        && actor.sourceDirection().equals(rows.getString(4)) && actor.action().equals(rows.getString(5));
  }

  private static String scenePath(Connection connection, long rowId) {
    try (var statement = connection.prepareStatement("SELECT SectorPath FROM Sector WHERE row_id=?")) {
      statement.setLong(1, rowId);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read registered map failed", failure);
    }
  }

  ParallelMazeRules.Route verifiedMazeBranch(Connection connection, int step, int branch) {
    var maze = waves.catalog().references().maze();
    if (maze == null || !maze.steps().contains(step) || branch < 0 || branch >= maze.branches().size()) {
      throw new IllegalArgumentException("Unknown maze step or candidate");
    }
    var source = maze.branches().get(branch);
    var stage = waves.catalog().stage(source.sourceStage());
    var available = new ArrayList<StageGraph.Sector>();
    for (var sectorId : source.available()) {
      if (source.excluded().contains(sectorId) || verifiedInitial(connection, stage.id(), sectorId).isEmpty()) {
        throw new IllegalStateException("Unverified maze sector: " + stage.id() + "/" + sectorId);
      }
      available.add(stage.sectors().get(sectorId));
    }
    if (verifiedInitial(connection, stage.id(), source.boss()).isEmpty()) {
      throw new IllegalStateException("Missing maze boss content: " + source.boss());
    }
    return new ParallelMazeRules.Route(maze, step, stage.id(), available, stage.sectors().get(source.boss()));
  }

  List<WaveSpawner.WaveNpc> verifiedLocation(
      Connection connection, String stageId, String sectorId, StageGraph.LocationEffect event,
      double x, double z) throws Exception {
    var area = waves.catalog().sector(stageId, sectorId);
    if (area == null || !area.locations().contains(event) || event.monsters() != 0 || !event.contains(x, z)) {
      return List.of();
    }
    if (!QuestSceneDao.locationsAt(connection, stageId, sectorId, x, z).contains(event.id())) {
      throw new IllegalStateException("Location registration mismatch: " + stageId + "/" + sectorId);
    }
    String sql = """
        SELECT m._ordinal,m.NpcId,m.Position,m.Direction,coalesce(m.DefaultActionId,'')
        FROM CreateMonsterInfo m JOIN SectorSpecificEventInfo e
          ON m._parent_table='SectorSpecificEventInfo' AND CAST(m._parent_row_id AS INTEGER)=e.row_id
        WHERE e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=? AND e.Id=?
        ORDER BY CAST(m._ordinal AS INTEGER),m.row_id
        """;
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, SdbSectorReader.sectorRowId(connection, stageId, sectorId));
      query.setString(2, event.id());
      checkEventActors(query, event);
    }
    var result = waves.location(stageId, sectorId, event.id());
    if (result.size() != event.actors().size()) {
      throw new IllegalStateException("Missing compiled event actor: " + event.id());
    }
    return result;
  }

  private static void checkEventActors(PreparedStatement query, StageGraph.LocationEffect event)
      throws SQLException {
    try (var rows = query.executeQuery()) {
      for (var actor : event.actors()) {
        if (!readActor(rows, actor)) {
          throw new IllegalStateException("Location actor registration mismatch: " + event.id());
        }
      }
      if (rows.next()) {
        throw new IllegalStateException("Unexpected location actor: " + event.id());
      }
    }
  }

  List<String> baseNpcs(String stageId, String sectorId) {
    var stage = waves.catalog().stage(stageId);
    if (stage != null) {
      var area = stage.sectors().get(sectorId);
      return area == null ? List.of() : area.initial().stream().map(StageGraph.Population::npc).toList();
    }
    try (var connection = db.open()) {
      long rowId = SdbSectorReader.sectorRowId(connection, stageId, sectorId);
      return SdbSectorReader.popInfos(connection, rowId).stream().map(SdbSectorReader.Pop::npcId).toList();
    } catch (SQLException failure) {
      throw new IllegalStateException("Read stage NPCs failed: " + stageId + "/" + sectorId, failure);
    }
  }

  boolean bossSector(String stageId, String sectorId) {
    var stage = waves.catalog().stage(stageId);
    if (stage != null) {
      var area = stage.sectors().get(sectorId);
      return area != null && area.boss();
    }
    String sql = """
        SELECT s.IsBossSector FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo'
             AND s._parent_row_id=CAST(t.row_id AS TEXT)
        WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, stageId);
      query.setString(2, sectorId);
      try (var rows = query.executeQuery()) {
        return rows.next() && "true".equalsIgnoreCase(rows.getString(1));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read sector type failed: " + stageId + "/" + sectorId, failure);
    }
  }

  boolean bossNpc(String npcId) {
    return bossRanks.isBoss(npcId);
  }

  boolean bossNpc(String stageId, String sectorId, String npcId) {
    var stage = waves.catalog().stage(stageId);
    if (stage == null) {
      return bossNpc(npcId) && !bossRanks.replacementExists(stageId, sectorId, npcId);
    }
    var sector = stage.sectors().get(sectorId);
    if (sector == null || !bossNpc(npcId)) {
      return false;
    }
    return sector.triggers().values().stream().noneMatch(trigger ->
        npcId.equals(trigger.condition().destroyed()) && trigger.pools().stream()
            .flatMap(pool -> pool.population().stream()).anyMatch(actor -> bossNpc(actor.npc())));
  }

  private record SectorScope(String stageId, String sectorId) {
    @Override public String toString() {
      return stageId + "/" + sectorId;
    }
  }
}
