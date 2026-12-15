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

  public static StagePreloadCache read(Connection connection) throws SQLException {
    Map<String, Map<String, Sector>> index = new HashMap<>();
    String sql =
        """
            SELECT i.Id,s.Id,s.SectorPath,s.IsBossSector,s.row_id
              FROM Sector s JOIN StageInfo i ON i.row_id=CAST(s._parent_row_id AS INTEGER)
             WHERE s._parent_table='StageInfo' AND i.Id IS NOT NULL AND s.Id IS NOT NULL
             ORDER BY s.row_id
            """;
    var unique = new HashMap<String, String>();
    var ambiguous = new HashSet<String>();
    var counts = new HashMap<Long, int[]>();
    try (var statement = connection.createStatement();
        var currentRows =
            statement.executeQuery(
                "SELECT name FROM sqlite_master"
                    + " WHERE type='table' AND name IN ('PopInfo','PopGroupInfo','Sector',"
                    + "'StageInfo','AdditionalNpcPopInfo','AdditionalNpcPopInfosType')")) {
      var tables = new HashSet<String>();
      while (currentRows.next()) {
        tables.add(currentRows.getString(1));
      }

      if (!tables.containsAll(List.of("Sector", "StageInfo"))) {
        return new StagePreloadCache(Map.of());
      }

      if (tables.contains("PopInfo")) {
        tally(connection, counts, "PopInfo", 0);
      }

      if (tables.containsAll(
          List.of("PopGroupInfo", "AdditionalNpcPopInfo", "AdditionalNpcPopInfosType"))) {
        tallyWaves(connection, counts);
      }
    }
    try (var currentStatement = connection.createStatement();
        var localRows = currentStatement.executeQuery(sql)) {
      while (localRows.next()) {
        String path = localRows.getString(3);
        if (path == null || !path.toLowerCase(Locale.ROOT).endsWith(".exportedmap")) {
          continue;
        }

        String name =
            path.substring(
                Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\')) + 1,
                path.length() - ".exportedmap".length());
        String stage = unique.computeIfAbsent(localRows.getString(1), readKey -> readKey),
            sector = unique.computeIfAbsent(localRows.getString(2), inputReadKey -> inputReadKey);
        var room = index.computeIfAbsent(stage, key -> new HashMap<>());
        String key = stage + '\0' + sector;
        if (ambiguous.contains(key)) {
          continue;
        }

        int[] numbers = counts.getOrDefault(localRows.getLong(5), new int[2]);
        var info =
            new Sector(
                stage,
                sector,
                unique.computeIfAbsent(name, localReadKey -> localReadKey),
                localRows.getBoolean(4) || Boolean.parseBoolean(localRows.getString(4)),
                numbers[0],
                numbers[1]);
        Sector old = room.putIfAbsent(sector, info);
        if (old != null && !info.map.equals(old.map)) {
          room.remove(sector);
          ambiguous.add(key);
        }
      }
    }
    index.replaceAll((readKey2, sectorByKey) -> Map.copyOf(sectorByKey));
    return new StagePreloadCache(Map.copyOf(index));
  }

  private static void tallyWaves(Connection connection, Map<Long, int[]> dest) throws SQLException {
    String waves =
        """
            SELECT CAST(CASE WHEN a._parent_table='Sector' THEN a._parent_row_id
                        ELSE t._parent_row_id END AS INTEGER),COUNT(*)
              FROM PopGroupInfo g JOIN AdditionalNpcPopInfo a ON a.row_id=CAST(g._parent_row_id AS INTEGER)
              LEFT JOIN AdditionalNpcPopInfosType t ON a._parent_table='AdditionalNpcPopInfosType'
                AND t.row_id=CAST(a._parent_row_id AS INTEGER) AND t._parent_table='Sector'
             WHERE g._parent_table='AdditionalNpcPopInfo' AND (a._parent_table='Sector' OR t.row_id IS NOT NULL)
             GROUP BY 1
             """;
    try (var statement = connection.createStatement();
        var currentRows = statement.executeQuery(waves)) {
      while (currentRows.next()) {
        dest.computeIfAbsent(currentRows.getLong(1), k -> new int[2])[1] = currentRows.getInt(2);
      }
    }
  }

  private static void tally(Connection connection, Map<Long, int[]> dest, String table, int field)
      throws SQLException {
    try (var statement = connection.createStatement();
        var currentRows =
            statement.executeQuery(
                "SELECT CAST(_parent_row_id AS INTEGER),count(*) FROM "
                    + table
                    + " WHERE _parent_table='Sector' GROUP BY 1")) {
      while (currentRows.next()) {
        dest.computeIfAbsent(currentRows.getLong(1), k -> new int[2])[field] =
            currentRows.getInt(2);
      }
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
