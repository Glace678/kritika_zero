// 【模块职责】从数据库缓存关卡分区的预加载描述。
// 【上游入口与下游输出】StageCombatState 通过数据库拿索引，按关卡与分区取记录。
// 【线程模型与不变量】缓存入口同步；读取不改变当前房间。
// 【安全修改指南（供人类与轻量 AI 阅读）】改映射后运行 StagePreloadRegression，覆盖缺分区与重复启动。

package org.jfzr.physics;

import java.util.*;
import java.sql.*;
import org.jfzr.data.Database;

/** Immutable index from trusted SDB rows, shared by all rooms belonging to one Database. */
public final class StagePreloadCache {
  public record Sector(
      String stage, String id, String map, boolean boss, int initialSpawns, int waves) {}

  private final Map<String, Map<String, Sector>> stages;
  private static final Map<Database, StagePreloadCache> INSTANCES = new WeakHashMap<>();

  private StagePreloadCache(Map<String, Map<String, Sector>> index) {
    stages = index;
  }

  public static synchronized StagePreloadCache get(Database db) {
    return INSTANCES.computeIfAbsent(
        db,
        database -> {
          try (var connection = database.open()) {
            return read(connection);
          } catch (SQLException sqlFailure) {
            throw new IllegalStateException("P9 map index", sqlFailure);
          }
        });
  }

  private static final String SECTORS = """
      SELECT i.Id,s.Id,s.SectorPath,s.IsBossSector,s.row_id
        FROM Sector s JOIN StageInfo i ON i.row_id=CAST(s._parent_row_id AS INTEGER)
       WHERE s._parent_table='StageInfo' AND i.Id IS NOT NULL AND s.Id IS NOT NULL
       ORDER BY s.row_id
      """;
  private static final String INITIAL = """
      SELECT CAST(_parent_row_id AS INTEGER),COUNT(*) FROM PopInfo
       WHERE _parent_table='Sector' GROUP BY 1
      """;
  private static final String DIRECT_WAVES = """
      SELECT CAST(a._parent_row_id AS INTEGER),COUNT(*)
        FROM PopGroupInfo g JOIN AdditionalNpcPopInfo a ON a.row_id=CAST(g._parent_row_id AS INTEGER)
       WHERE g._parent_table='AdditionalNpcPopInfo' AND a._parent_table='Sector'
       GROUP BY 1
      """;
  private static final String WAVES = """
      SELECT CAST(CASE WHEN a._parent_table='Sector' THEN a._parent_row_id
                  ELSE t._parent_row_id END AS INTEGER),COUNT(*)
        FROM PopGroupInfo g JOIN AdditionalNpcPopInfo a ON a.row_id=CAST(g._parent_row_id AS INTEGER)
        LEFT JOIN AdditionalNpcPopInfosType t ON a._parent_table='AdditionalNpcPopInfosType'
          AND t.row_id=CAST(a._parent_row_id AS INTEGER) AND t._parent_table='Sector'
       WHERE g._parent_table='AdditionalNpcPopInfo' AND (a._parent_table='Sector' OR t.row_id IS NOT NULL)
       GROUP BY 1
      """;
  private static final String TABLES = """
      SELECT lower(name) FROM sqlite_schema
       WHERE type='table' AND name COLLATE NOCASE IN
         ('PopInfo','PopGroupInfo','Sector','StageInfo','AdditionalNpcPopInfo','AdditionalNpcPopInfosType')
      """;
  private static final String MAP_SUFFIX = ".exportedmap";
  private static final int[] NO_SPAWNS = new int[2];

  public static StagePreloadCache read(Connection connection) throws SQLException {
    // A savepoint also works inside a caller's transaction; this read never commits its owner's writes.
    try (var snapshot = connection.createStatement()) {
      snapshot.execute("SAVEPOINT stage_preload_view");
      StagePreloadCache result;
      try {
        result = readTables(connection);
      } catch (SQLException | RuntimeException failure) {
        releaseAfterFailure(snapshot, failure);
        throw failure;
      }
      snapshot.execute("RELEASE stage_preload_view");
      return result;
    }
  }

  private static void releaseAfterFailure(Statement snapshot, Exception failure) {
    try {
      snapshot.execute("RELEASE stage_preload_view");
    } catch (SQLException cleanup) {
      failure.addSuppressed(cleanup);
    }
  }

  private static StagePreloadCache readTables(Connection connection) throws SQLException {
    Set<String> tables = sourceTables(connection);
    if (!tables.contains("sector") || !tables.contains("stageinfo")) {
      return new StagePreloadCache(Map.of());
    }
    var counts = new HashMap<Long, int[]>();
    if (tables.contains("popinfo")) {
      tally(connection, INITIAL, counts, 0);
    }
    if (tables.contains("popgroupinfo") && tables.contains("additionalnpcpopinfo")) {
      String waves = tables.contains("additionalnpcpopinfostype") ? WAVES : DIRECT_WAVES;
      tally(connection, waves, counts, 1);
    }
    var index = new SectorIndex();
    try (var query = connection.createStatement(); var rows = query.executeQuery(SECTORS)) {
      while (rows.next()) {
        index.add(rows, counts.getOrDefault(rows.getLong(5), NO_SPAWNS));
      }
    }
    return index.freeze();
  }

  private static Set<String> sourceTables(Connection connection) throws SQLException {
    var tables = new HashSet<String>();
    try (var query = connection.createStatement(); var rows = query.executeQuery(TABLES)) {
      while (rows.next()) {
        tables.add(rows.getString(1));
      }
    }
    return tables;
  }

  private static void tally(Connection connection, String query, Map<Long, int[]> counts, int column)
      throws SQLException {
    try (var sql = connection.createStatement(); var rows = sql.executeQuery(query)) {
      while (rows.next()) {
        counts.computeIfAbsent(rows.getLong(1), ignored -> new int[2])[column] = rows.getInt(2);
      }
    }
  }

  private static final class SectorIndex {
    private final Map<String, Map<String, Sector>> stages = new HashMap<>();
    private final Map<String, Set<String>> ambiguous = new HashMap<>();
    private final Map<String, String> names = new HashMap<>();

    private String shared(String name) {
      return names.computeIfAbsent(name, same -> same);
    }

    void add(ResultSet row, int[] counts) throws SQLException {
      String path = row.getString(3);
      if (path == null || !path.toLowerCase(Locale.ROOT).endsWith(MAP_SUFFIX)) {
        return;
      }
      String stage = shared(row.getString(1));
      String sector = shared(row.getString(2));
      var room = stages.computeIfAbsent(stage, ignored -> new HashMap<>());
      if (ambiguous.getOrDefault(stage, Set.of()).contains(sector)) {
        return;
      }
      int start = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1;
      String name = shared(path.substring(start, path.length() - MAP_SUFFIX.length()));
      boolean boss = row.getBoolean(4) || Boolean.parseBoolean(row.getString(4));
      var current = new Sector(stage, sector, name, boss, counts[0], counts[1]);
      Sector earlier = room.putIfAbsent(sector, current);
      if (earlier != null && !name.equals(earlier.map())) {
        room.remove(sector);
        ambiguous.computeIfAbsent(stage, ignored -> new HashSet<>()).add(sector);
      }
    }

    StagePreloadCache freeze() {
      stages.replaceAll((stage, sectors) -> Map.copyOf(sectors));
      return new StagePreloadCache(Map.copyOf(stages));
    }
  }

  public Sector get(String stage, String sector) {
    if (stage == null || sector == null) {
      return null;
    }

    var sectorByKey = stages.get(stage);
    return sectorByKey == null ? null : sectorByKey.get(sector);
  }

  public List<Sector> all() {
    return stages.values().stream().flatMap(sectorByKey -> sectorByKey.values().stream()).toList();
  }
}
