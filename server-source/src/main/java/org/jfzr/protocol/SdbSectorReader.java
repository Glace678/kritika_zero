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

  private SdbSectorReader() {
  }

  private static String q(String var0) {
    return "'" + (var0 == null ? "" : var0.replace("'", "''")) + "'";
  }

  public static long sectorRowId(Connection var0, String var1, String var2) {
    String var3 = "SELECT s.row_id FROM Sector s JOIN StageInfo t ON s._parent_row_id = t.row_id WHERE t.Id = "
      + q(var1)
      + " AND s.Id = "
      + q(var2)
      + " LIMIT 1";

    try {
      long var6;
      try (
        Statement var4 = var0.createStatement();
        ResultSet var5 = var4.executeQuery(var3);
      ) {
        var6 = var5.next() ? var5.getLong(1) : -1L;
      }

      return var6;
    } catch (Exception var12) {
      log.debug("[sdb] sectorRowId({}/{}) \u5931\u8d25: {}", new Object[]{var1, var2, var12.toString()});
      return -1L;
    }
  }

  public static List<SdbSectorReader.Pop> popInfos(Connection var0, long var1) {
    ArrayList var3 = new ArrayList();
    if (var1 < 0L) {
      return var3;
    } else {
      String var4 = "SELECT _ordinal, NpcId, Position, Direction, LocationId, TeamId FROM PopInfo WHERE _parent_row_id = "
        + var1
        + " AND _parent_type = 'Apple::Sdb::Sector' ORDER BY CAST(_ordinal AS INTEGER)";

      try (
        Statement var5 = var0.createStatement();
        ResultSet var6 = var5.executeQuery(var4);
      ) {
        while (var6.next()) {
          var3.add(new SdbSectorReader.Pop(var6.getInt(1), var6.getString(2), var6.getString(3), var6.getString(4), var6.getString(5), var6.getString(6)));
        }
      } catch (Exception var13) {
        log.debug("[sdb] popInfos({}) \u5931\u8d25: {}", var1, var13.toString());
      }

      return var3;
    }
  }

  public static List<SdbSectorReader.Gate> gates(Connection var0, long var1) {
    ArrayList var3 = new ArrayList();
    if (var1 < 0L) {
      return var3;
    } else {
      String var4 = "SELECT _ordinal, Id, Position, Direction, Radius FROM WarpGate WHERE _parent_row_id = "
        + var1
        + " AND Id IS NOT NULL AND _parent_type = 'Apple::Sdb::Sector' ORDER BY CAST(_ordinal AS INTEGER)";

      try (
        Statement var5 = var0.createStatement();
        ResultSet var6 = var5.executeQuery(var4);
      ) {
        while (var6.next()) {
          var3.add(new SdbSectorReader.Gate(var6.getInt(1), var6.getString(2), var6.getString(3), var6.getString(4), var6.getString(5)));
        }
      } catch (Exception var13) {
        log.debug("[sdb] gates({}) \u5931\u8d25: {}", var1, var13.toString());
      }

      return var3;
    }
  }

  public static double[] parseVec(String var0) {
    if (var0 == null) {
      return null;
    } else {
      int var1 = var0.indexOf(40);
      int var2 = var0.indexOf(41);
      if (var1 >= 0 && var2 > var1) {
        String[] var3 = var0.substring(var1 + 1, var2).split(",");
        double[] var4 = new double[var3.length];

        for (int var5 = 0; var5 < var3.length; var5++) {
          try {
            var4[var5] = Double.parseDouble(var3[var5].trim());
          } catch (NumberFormatException var7) {
            return null;
          }
        }

        return var4;
      } else {
        return null;
      }
    }
  }

  public static List<SdbSectorReader.WaveGroup> waveGroups(Connection var0, String var1, String var2) {
    ArrayList var3 = new ArrayList();
    long var4 = sectorRowId(var0, var1, var2);
    if (var4 < 0L) {
      return var3;
    } else {
      int var6 = popInfos(var0, var4).size();
      int var7 = var6;
      String var8 = "SELECT t.row_id, t._ordinal, i.row_id, i._ordinal, i.Repeat_Count, i.Repeat_Interval, i.Condition_DestroyedNpcId FROM AdditionalNpcPopInfosType t JOIN AdditionalNpcPopInfo i ON i._parent_row_id = t.row_id   AND i._parent_type = "
        + q("Apple::Sdb::SectorInfo::AdditionalNpcPopInfosType")
        + " WHERE t._parent_row_id = "
        + var4
        + " AND t._parent_type = "
        + q("Apple::Sdb::Sector")
        + " ORDER BY CAST(t._ordinal AS INTEGER), CAST(i._ordinal AS INTEGER)";

      try (
        Statement var9 = var0.createStatement();
        ResultSet var10 = var9.executeQuery(var8);
      ) {
        while (var10.next()) {
          int var11 = var10.getInt(2);
          int var12 = var10.getInt(4);
          long var13 = var10.getLong(3);
          ArrayList var15 = new ArrayList();
          String var16 = "SELECT g._ordinal, g.RateValue, p2.NpcId, p2.Position FROM PopGroupInfo g LEFT JOIN PopInfo p2 ON p2._parent_row_id = g.row_id   AND p2._parent_type = "
            + q("Apple::Sdb::SectorInfo::AdditionalNpcPopInfo::PopGroupInfo")
            + " WHERE g._parent_row_id = "
            + var13
            + "   AND g._parent_type = "
            + q("Apple::Sdb::SectorInfo::AdditionalNpcPopInfo")
            + " ORDER BY CAST(g._ordinal AS INTEGER), CAST(p2._ordinal AS INTEGER)";

          try (
            Statement var17 = var0.createStatement();
            ResultSet var18 = var17.executeQuery(var16);
          ) {
            while (var18.next()) {
              double var19 = 1.0;

              try {
                var19 = Double.parseDouble(var18.getString(2));
              } catch (Exception var26) {
              }

              var15.add(new SdbSectorReader.WaveEntry(var7++, var18.getString(3), var19, var18.getString(4)));
            }
          }

          var3.add(new SdbSectorReader.WaveGroup(var11, var12, var10.getInt(5), var10.getString(6), var10.getString(7), var15));
        }
      } catch (Exception var31) {
        log.debug("[sdb] waveGroups({}/{}) \u5931\u8d25: {}", new Object[]{var1, var2, var31.toString()});
      }

      return var3;
    }
  }

  public static record Gate(int ordinal, String id, String position, String direction, String radius) {
  }

  public static record Pop(int ordinal, String npcId, String position, String direction, String locationId, String teamId) {
  }

  public static record WaveEntry(int registryIndex, String npcId, double rate, String position) {
  }

  public static record WaveGroup(
    int triggerIndex, int infoIndex, int repeatCount, String repeatInterval, String triggerNpcId, List<SdbSectorReader.WaveEntry> entries
  ) {
  }
}
