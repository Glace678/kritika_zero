/*
 * 【模块职责】把 SQL 扇区、门和两类增援父子表还原成原生注册顺序，供旧索引帧与塔投影查阅。
 * 【上游入口与下游输出】按已验证的关卡/扇区读取本地定义；0x59CB 的运行条件由 StageWaveRuntime 判定。
 * 【线程模型与不变量】沿用调用方连接，无共享游标；增援序号紧随初始条目，直挂与分组都保留组号。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不能把整池打散成独立触发。变更查询后跑 StageRegistryRegression。
 */
package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SdbSectorReader {
  private static final Logger log = LoggerFactory.getLogger(SdbSectorReader.class);

  private SdbSectorReader() {}

  private static String q(String qKey) {
    return "'" + (qKey == null ? "" : qKey.replace("'", "''")) + "'";
  }

  public static long sectorRowId(
      Connection connection, String sectorRowIdKey, String inputSectorRowIdKey) {
    // The importer indexes _parent_table + TEXT _parent_row_id. Casting the numeric
    // parent on the RHS retains that index; casting the child column forces scans.
    String sql =
        "SELECT s.row_id FROM StageInfo t JOIN Sector s ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1";
    try (var query = connection.prepareStatement(sql)) {
      query.setString(1, sectorRowIdKey);
      query.setString(2, inputSectorRowIdKey);
      try (ResultSet row = query.executeQuery()) {
        return row.next() ? row.getLong(1) : -1L;
      }
    } catch (Exception failure) {
      log.debug(
          "[sdb] sectorRowId({}/{}) \u5931\u8d25: {}",
          new Object[] {sectorRowIdKey, inputSectorRowIdKey, failure.toString()});
      return -1L;
    }
  }

  public static List<SdbSectorReader.Pop> popInfos(Connection connection, long popInfosId) {
    ArrayList currentEntries = new ArrayList();
    if (popInfosId < 0L) {
      return currentEntries;
    } else {
      String text =
          "SELECT _ordinal, NpcId, Position, Direction, LocationId, TeamId FROM PopInfo WHERE _parent_row_id = ? AND _parent_table = 'Sector' AND _parent_type = 'Apple::Sdb::Sector' ORDER BY CAST(_ordinal AS INTEGER)";

      try (var statement = bound(connection, text, popInfosId);
          ResultSet rows = statement.executeQuery(); ) {
        while (rows.next()) {
          currentEntries.add(
              new SdbSectorReader.Pop(
                  rows.getInt(1),
                  rows.getString(2),
                  rows.getString(3),
                  rows.getString(4),
                  rows.getString(5),
                  rows.getString(6)));
        }
      } catch (Exception failure) {
        log.debug("[sdb] popInfos({}) \u5931\u8d25: {}", popInfosId, failure.toString());
      }

      return currentEntries;
    }
  }

  public static List<SdbSectorReader.Gate> gates(Connection connection, long gatesId) {
    ArrayList currentEntries = new ArrayList();
    if (gatesId < 0L) {
      return currentEntries;
    } else {
      String text =
          "SELECT _ordinal, Id, Position, Direction, Radius FROM WarpGate WHERE _parent_row_id = ? AND Id IS NOT NULL AND _parent_table = 'Sector' AND _parent_type = 'Apple::Sdb::Sector' ORDER BY CAST(_ordinal AS INTEGER)";

      try (var statement = bound(connection, text, gatesId);
          ResultSet rows = statement.executeQuery(); ) {
        while (rows.next()) {
          currentEntries.add(
              new SdbSectorReader.Gate(
                  rows.getInt(1),
                  rows.getString(2),
                  rows.getString(3),
                  rows.getString(4),
                  rows.getString(5)));
        }
      } catch (Exception failure) {
        log.debug("[sdb] gates({}) \u5931\u8d25: {}", gatesId, failure.toString());
      }

      return currentEntries;
    }
  }

  public static double[] parseVec(String vecKey) {
    if (vecKey == null) {
      return null;
    }
    int indexOf = vecKey.indexOf(40);
    int currentIndexOf = vecKey.indexOf(41);
    if (indexOf < 0 || currentIndexOf <= indexOf) {
      return null;
    }
    String[] split = vecKey.substring(indexOf + 1, currentIndexOf).split(",", -1);
    double[] amounts = new double[split.length];

    for (int currentIndex = 0; currentIndex < split.length; currentIndex++) {
      try {
        amounts[currentIndex] = Double.parseDouble(split[currentIndex].trim());
        if (!Double.isFinite(amounts[currentIndex])) {
          return null;
        }

      } catch (NumberFormatException numberFormatException) {
        return null;
      }
    }

    return amounts;
  }

  private static java.sql.PreparedStatement bound(Connection connection, String sql, long id)
      throws java.sql.SQLException {
    var statement = connection.prepareStatement(sql);
    try {
      statement.setString(1, Long.toString(id));
      return statement;
    } catch (java.sql.SQLException sqlFailure) {
      statement.close();
      throw sqlFailure;
    }
  }

  private static int popCount(Connection connection, long id) {
    try (var findPopInfo =
            bound(
                connection,
                "SELECT count(*) FROM PopInfo WHERE _parent_table='Sector' AND _parent_type='Apple::Sdb::Sector' AND _parent_row_id=?",
                id);
        var rows = findPopInfo.executeQuery()) {
      rows.next();
      return rows.getInt(1);
    } catch (java.sql.SQLException sqlFailure) {
      throw new IllegalStateException("Read sector population", sqlFailure);
    }
  }

  public static List<SdbSectorReader.WaveGroup> waveGroups(
      Connection connection, String waveGroupsKey, String inputWaveGroupsKey) {
    List<WaveGroup> currentEntries = new ArrayList<>();
    long currentSectorRowId = sectorRowId(connection, waveGroupsKey, inputWaveGroupsKey);
    if (currentSectorRowId < 0L) {
      return currentEntries;
    }
    int currentPopCount = popCount(connection, currentSectorRowId);
    int number = currentPopCount;
    String text = """
        SELECT * FROM (
          SELECT t.row_id, t._ordinal AS triggerIndex, i.row_id, i._ordinal AS infoIndex,
            i.Repeat_Count, i.Repeat_Interval, i.Condition_DestroyedNpcId
          FROM AdditionalNpcPopInfosType t JOIN AdditionalNpcPopInfo i
            ON i._parent_table='AdditionalNpcPopInfosType' AND i._parent_row_id=CAST(t.row_id AS TEXT)
            AND i._parent_type='Apple::Sdb::SectorInfo::AdditionalNpcPopInfosType'
          WHERE t._parent_table='Sector' AND t._parent_row_id=?1 AND t._parent_type='Apple::Sdb::Sector'
          UNION ALL
          SELECT NULL, i._ordinal, i.row_id, 0, 1, '0', i.Condition_DestroyedNpcId
          FROM AdditionalNpcPopInfo i
          WHERE i._parent_table='Sector' AND i._parent_row_id=?1 AND i._parent_type='Apple::Sdb::Sector'
        ) ORDER BY CAST(triggerIndex AS INTEGER), CAST(infoIndex AS INTEGER)
        """;

    try (var statement = bound(connection, text, currentSectorRowId);
        ResultSet rows = statement.executeQuery(); ) {
      while (rows.next()) {
        int currentNumber = rows.getInt(2);
        int localNumber = rows.getInt(4);
        long identifier = rows.getLong(3);
        WaveEntries population = readWaveEntries(connection, identifier, number);
        number = population.nextRegistryIndex();
        currentEntries.add(
            new SdbSectorReader.WaveGroup(
                currentNumber,
                localNumber,
                rows.getInt(5),
                rows.getString(6),
                rows.getString(7),
                population.entries()));
      }
    } catch (IllegalArgumentException | java.sql.SQLException failure) {
      log.warn(
          "[sdb] waveGroups({}/{}) \u5931\u8d25: {}",
          new Object[] {waveGroupsKey, inputWaveGroupsKey, failure.toString()});
      return List.of();
    }

    return currentEntries;
  }

  private record WaveEntries(List<WaveEntry> entries, int nextRegistryIndex) {}

  private static WaveEntries readWaveEntries(Connection connection, long identifier, int number)
      throws java.sql.SQLException {
    List<WaveEntry> localEntries = new ArrayList<>();
    String currentText =
        "SELECT g._ordinal, g.RateValue, p2.NpcId, p2.Position FROM PopGroupInfo g LEFT JOIN PopInfo p2 ON p2._parent_table='PopGroupInfo' AND p2._parent_row_id = CAST(g.row_id AS TEXT) AND p2._parent_type = "
            + q("Apple::Sdb::SectorInfo::AdditionalNpcPopInfo::PopGroupInfo")
            + " WHERE g._parent_table='AdditionalNpcPopInfo' AND g._parent_row_id = ? AND g._parent_type = "
            + q("Apple::Sdb::SectorInfo::AdditionalNpcPopInfo")
            + " ORDER BY CAST(g._ordinal AS INTEGER), CAST(p2._ordinal AS INTEGER)";

    try (var currentStatement = bound(connection, currentText, identifier);
        ResultSet currentRows = currentStatement.executeQuery(); ) {
      while (currentRows.next()) {
        double amount = waveRate(currentRows.getString(2));

        localEntries.add(
            new SdbSectorReader.WaveEntry(
                number++, currentRows.getString(3), amount, currentRows.getString(4)));
      }
    }

    return new WaveEntries(localEntries, number);
  }

  static double waveRate(String raw) {
    if (raw == null || raw.isBlank()) {
      throw new IllegalArgumentException("Missing authored wave rate");
    }
    double rate = Double.parseDouble(raw);
    if (!Double.isFinite(rate) || rate < 0) {
      throw new IllegalArgumentException("Invalid authored wave rate");
    }
    return rate;
  }

  public static record Gate(
      int ordinal, String id, String position, String direction, String radius) {}

  public static record Pop(
      int ordinal,
      String npcId,
      String position,
      String direction,
      String locationId,
      String teamId) {}

  public static record WaveEntry(int registryIndex, String npcId, double rate, String position) {}

  public static record WaveGroup(
      int triggerIndex,
      int infoIndex,
      int repeatCount,
      String repeatInterval,
      String triggerNpcId,
      List<SdbSectorReader.WaveEntry> entries) {}
}
