/* 【模块职责】读取关卡等级、登记、扇区和协议帧绑定；提供关卡几何与布阵的统一入口。
 * 【上游入口与下游输出】关卡加载与脚本入口用当前数据库和同一份已绑定的关卡图。
 * 【线程模型与不变量】首领、布阵等静态定义按 DAO 隔离，不缓存房间或角色状态。
 * 【安全修改指南】变更关卡查表后核对出生点、布阵和 Phase19 中段刷怪回归。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageActionCatalog;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageInfoDao {
  private static final Logger log = LoggerFactory.getLogger(StageInfoDao.class);
  private final Database db;
  private final WaveSpawner.View waves;
  private final StageGeometryDao geometry;
  private final StagePopulationDao population;

  public StageInfoDao(Database db) {
    this(db, WaveSpawner.view());
  }

  public StageInfoDao(Database db, WaveSpawner.View waves) {
    this.db = db;
    this.waves = Objects.requireNonNull(waves);
    geometry = new StageGeometryDao(db, waves.catalog(), () -> Double.parseDouble(setting("warp_spawn_margin")));
    population = new StagePopulationDao(db, waves);
  }

  public UniversalStageCatalog catalog() {
    return waves.catalog();
  }

  public String stageByRowId(long rowId) {
    String sql = "SELECT Id FROM StageInfo WHERE row_id=?";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, rowId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read stage row failed: " + rowId, failure);
    }
  }

  public int stageLevel(String stageId) {
    if (stageId == null || stageId.isBlank()) {
      return 0;
    }
    return fixedLevel(stageId, readText("SELECT Level FROM StageInfo WHERE Id=?", stageId));
  }

  public int effectiveStageLevel(String stageId, long characterId) {
    String sql = """
        SELECT Level,IsStageLevelByPlayer,(SELECT level FROM game_character WHERE id=?)
          FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setString(2, stageId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }
        if (!Boolean.parseBoolean(rows.getString(2))) {
          return fixedLevel(stageId, rows.getString(1));
        }
        int characterLevel = rows.getInt(3);
        if (rows.wasNull() || characterLevel < 1) {
          throw new IllegalStateException("Stage level requires a selected character");
        }
        return characterLevel;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read effective stage level failed: " + stageId, failure);
    }
  }

  private static int fixedLevel(String stageId, String configured) {
    if (configured == null || configured.isBlank()) {
      return 0;
    }
    try {
      return (int) Double.parseDouble(configured.trim());
    } catch (NumberFormatException invalid) {
      log.warn("Ignoring nonnumeric static stage level: stage={}", stageId);
      return 0;
    }
  }

  public String setting(String key) {
    String result = optionalSetting(key);
    if (result == null) {
      throw new IllegalStateException("Missing gameplay setting: " + key);
    }
    return result;
  }

  public String optionalSetting(String key) {
    return readText("SELECT value FROM gameplay_setting WHERE key=?", key);
  }

  public int frameIndex(String frameKey) {
    String sql = "SELECT frame_index FROM protocol_frame_binding WHERE key=?";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, frameKey);
      try (var rows = query.executeQuery()) {
        if (rows.next()) {
          return rows.getInt(1);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read protocol frame binding failed: " + frameKey, failure);
    }
    throw new IllegalStateException("Missing protocol frame binding: " + frameKey);
  }

  public int[] sequence(String sequenceName) {
    String sql = "SELECT frame_index FROM protocol_frame_sequence WHERE name=? ORDER BY ordinal";
    var frames = new ArrayList<Integer>();
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, sequenceName);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          frames.add(rows.getInt(1));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read frame sequence failed: " + sequenceName, failure);
    }
    if (frames.isEmpty()) {
      throw new IllegalStateException("Missing frame sequence: " + sequenceName);
    }
    return frames.stream().mapToInt(Integer::intValue).toArray();
  }

  public Segment sectorSegment(String stageId, String sectorId, String kind) {
    String sql = "SELECT frame_lo,frame_hi FROM sector_frame_segment WHERE stage_id=? AND sector_id=? AND kind=?";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, stageId);
      query.setString(2, sectorId);
      query.setString(3, kind);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new Segment(rows.getInt(1), rows.getInt(2)) : null;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read sector frames failed: " + stageId + "/" + sectorId, failure);
    }
  }

  public Segment frameSegment(String stageId, String kind) {
    if (stageId == null || stageId.isBlank() || kind == null) {
      return null;
    }
    String sql = "SELECT frame_lo,frame_hi,op_override FROM stage_frame_segment WHERE stage_id=? AND kind=?";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, stageId);
      query.setString(2, kind);
      try (var rows = query.executeQuery()) {
        return rows.next() ? new Segment(rows.getInt(1), rows.getInt(2), (Integer) rows.getObject(3)) : null;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read stage frames failed: " + stageId + "/" + kind, failure);
    }
  }

  public String nextStage(String stageId) {
    if (stageId == null || stageId.isBlank()) {
      return null;
    }
    String next = readText("SELECT LinkedStageId FROM StageInfo WHERE Id=? LIMIT 1", stageId);
    return next == null || next.isBlank() ? null : next;
  }

  public List<String> sectors(String stageId) {
    var stage = catalog().stage(stageId);
    if (stage != null) {
      return List.copyOf(stage.sectors().keySet());
    }
    var result = new ArrayList<String>();
    if (stageId == null || stageId.isBlank()) {
      return result;
    }
    String sql = """
        SELECT s.Id FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo'
         AND s._parent_row_id=CAST(t.row_id AS TEXT)
        WHERE t.Id=? ORDER BY CAST(s._ordinal AS INTEGER),s.row_id
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, stageId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          result.add(rows.getString(1));
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read stage sectors failed: " + stageId, failure);
    }
    return result;
  }

  public String startingSector(String stageId) {
    var stage = catalog().stage(stageId);
    if (stage != null) {
      return stage.start();
    }
    if (stageId == null || stageId.isBlank()) {
      return null;
    }
    return readText("SELECT StartingSectorId FROM StageInfo WHERE Id=? LIMIT 1", stageId);
  }

  public String firstPlayableStage() {
    String sql = "SELECT Id FROM StageInfo WHERE Id LIKE 'Ep%Stage%' ORDER BY row_id LIMIT 1";
    try (var connection = db.open();
        var query = connection.prepareStatement(sql);
        var rows = query.executeQuery()) {
      return rows.next() ? rows.getString(1) : null;
    } catch (SQLException failure) {
      throw new IllegalStateException("Read first playable stage failed", failure);
    }
  }

  private String readText(String sql, String key) {
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, key);
      try (var rows = query.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read stage configuration failed for " + key, failure);
    }
  }

  public Destination destination(String stageId, String sectorId, String gateId) {
    return destination(stageId, sectorId, gateId, null);
  }

  public Destination destination(String stageId, String sectorId, String gateId, StageGraph.Endpoint incoming) {
    return geometry.destination(stageId, sectorId, gateId, incoming);
  }

  public void preloadStartingPositions(Connection connection) throws SQLException {
    geometry.preloadStartingPositions(connection);
  }

  public float[] startingPosition(String stageId) {
    return geometry.startingPosition(stageId);
  }

  public float[] spawn(Destination destination) {
    return geometry.spawn(destination);
  }

  public void preloadExploration(Connection connection) throws SQLException {
    geometry.preloadExploration(connection);
  }

  public List<Integer> explorationRouteFromSpawn(String stageId, String sectorId, String map, double x, double z) {
    return geometry.explorationRouteFromSpawn(stageId, sectorId, map, x, z);
  }

  public StageActionCatalog scriptedActions(Connection connection, String stageId, String sectorId) {
    return population.scriptedActions(connection, stageId, sectorId);
  }

  public List<SdbSectorReader.Pop> preparedInitial(Connection connection, String stageId, String sectorId) {
    return population.preparedInitial(connection, stageId, sectorId);
  }

  public List<SdbSectorReader.Pop> verifiedInitial(Connection connection, String stageId, String sectorId) {
    return population.verifiedInitial(connection, stageId, sectorId);
  }

  public ParallelMazeRules.Route verifiedMazeBranch(Connection connection, int step, int branch) {
    return population.verifiedMazeBranch(connection, step, branch);
  }

  public List<WaveSpawner.WaveNpc> verifiedLocation(
      Connection connection, String stageId, String sectorId, StageGraph.LocationEffect event,
      double x, double z) throws Exception {
    return population.verifiedLocation(connection, stageId, sectorId, event, x, z);
  }

  public List<String> baseNpcs(String stageId, String sectorId) {
    return population.baseNpcs(stageId, sectorId);
  }

  public boolean bossSector(String stageId, String sectorId) {
    return population.bossSector(stageId, sectorId);
  }

  public boolean bossNpc(String npcId) {
    return population.bossNpc(npcId);
  }

  public boolean bossNpc(String stageId, String sectorId, String npcId) {
    return population.bossNpc(stageId, sectorId, npcId);
  }

  public WaveSpawner.WaveGroup waveGroup(String stageId, String sectorId, int group) {
    return waveGroup(stageId, sectorId, group, 0);
  }

  public WaveSpawner.WaveGroup waveGroup(String stageId, String sectorId, int group, int info) {
    return waves.group(stageId, sectorId, group, info);
  }

  public record Destination(String stageId, String sectorId, String gateId) {}

  public record Segment(int lo, int hi, Integer opOverride) {
    public Segment(int lo, int hi) {
      this(lo, hi, null);
    }
  }
}
