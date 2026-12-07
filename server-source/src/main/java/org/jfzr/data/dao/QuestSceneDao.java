package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;

public final class QuestSceneDao {
  private final Database db;

  public QuestSceneDao(Database var1) {
    this.db = var1;
  }

  public QuestSceneDao.Scenery scenery(long var1, String var3, String var4, int var5, int var6) {
    QuestDao.Snapshot var7 = new QuestDao(this.db).snapshot(var1);
    QuestRuntimeDao var8 = new QuestRuntimeDao(this.db);
    HashSet var9 = new HashSet();

    for (QuestDao.Active var11 : var7.active()) {
      if ("ACCEPTED".equals(var11.state()) && var8.allowsDifficulty(var11.questId(), var6)) {
        for (QuestDao.Objective var13 : var11.objectives()) {
          if ("ID".equals(var13.type()) && var13.remaining() > 0 && approved(var13.approvedStages(), var3)) {
            var9.add(var13.key());
          }
        }
      }
    }

    if (var9.isEmpty()) {
      return null;
    } else {
      String var25 = "SELECT p.NpcId,p.TeamId,COALESCE(NULLIF(p.DefaultActionId,''),n.DefaultActionId),p.LocationId,p.Position,p.Direction,n.Scale FROM PopInfo p JOIN Sector s ON p._parent_table='Sector' AND CAST(p._parent_row_id AS INTEGER)=s.row_id JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id JOIN Npc n ON n.Id=p.NpcId WHERE t.Id=? AND s.Id=? AND CAST(p._ordinal AS INTEGER)=? AND p.TeamId='MISC' AND n.RaceId='Destructibleobject' ORDER BY t.row_id,s.row_id,p.row_id,n.row_id LIMIT 1";

      try {
        Object var14;
        try (
          Connection var26 = this.db.open();
          PreparedStatement var27 = var26.prepareStatement(var25);
        ) {
          var27.setString(1, var3);
          var27.setString(2, var4);
          var27.setInt(3, var5);

          try (ResultSet var28 = var27.executeQuery()) {
            if (var28.next() && var9.contains(var28.getString(1))) {
              double[] var29 = vector(var28.getString(5), 2);
              double[] var15 = vector(var28.getString(6), 3);
              double[] var16 = vector(var28.getString(7), 3);
              return new QuestSceneDao.Scenery(
                var28.getString(1),
                var28.getString(2),
                Objects.requireNonNullElse(var28.getString(3), ""),
                Objects.requireNonNullElse(var28.getString(4), ""),
                (float)var29[0],
                (float)var29[1],
                (float)var15[0],
                (float)var15[1],
                (float)var15[2],
                (float)var16[0],
                (float)var16[1],
                (float)var16[2]
              );
            }

            var14 = null;
          }
        }

        return (QuestSceneDao.Scenery)var14;
      } catch (Exception var24) {
        throw new IllegalStateException("Read configured quest scenery failed", var24);
      }
    }
  }

  private static double[] vector(String var0, int var1) {
    double[] var2 = SdbSectorReader.parseVec(var0);
    if (var2 != null && var2.length == var1) {
      for (double var6 : var2) {
        if (!Double.isFinite(var6)) {
          throw new IllegalArgumentException("Nonfinite quest scenery vector");
        }
      }

      return var2;
    } else {
      throw new IllegalArgumentException("Missing quest scenery vector");
    }
  }

  /** Server-side geometry only. A sector ENTER_LOCATION is not itself an authored quest.
   * Never turn a client event ID into a completed quest without a proven binding. */
  public static List<String> locationsAt(Connection c,String stage,String sector,double x,double z) throws Exception {
    if(!Double.isFinite(x)||!Double.isFinite(z))return List.of();
    var events=new java.util.TreeSet<String>();
    try(var q=c.prepareStatement("""
      SELECT e.Id,l.Position,l.Range FROM LocationConditionInfo l
      JOIN SectorSpecificEventInfo e ON l._parent_table='SectorSpecificEventInfo' AND CAST(l._parent_row_id AS INTEGER)=e.row_id
      JOIN Sector s ON e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=s.row_id
      JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id
      WHERE t.Id=? AND s.Id=? AND e.Condition_SpecificConditionType='ENTER_LOCATION'
      AND CAST(l.UserCount AS INTEGER)=1 ORDER BY e.row_id,l.row_id
      """)){
      q.setString(1,stage);q.setString(2,sector);
      try(var r=q.executeQuery()){while(r.next()){
        var pos=vector(r.getString(2),2);var range=vector(r.getString(3),2);
        // Inside the conservative inner rectangle for either full-size or half-extent notation.
        if(range[0]>0&&range[1]>0&&Math.abs(x-pos[0])<=range[0]/2&&Math.abs(z-pos[1])<=range[1]/2)events.add(r.getString(1));
      }}
    }
    return List.copyOf(events);
  }

  public List<String> targetSectors(long var1, String var3, int var4) {
    if (var1 > 0L && var3 != null && !var3.isBlank()) {
      QuestDao.Snapshot var5 = new QuestDao(this.db).snapshot(var1);
      QuestRulesDao var6 = new QuestRulesDao(this.db);
      QuestRuntimeDao var7 = new QuestRuntimeDao(this.db);

      try {
        List var28;
        try (Connection var8 = this.db.open()) {
          List var9 = sectorOrder(var8, var3);
          if (var9.isEmpty()) {
            return List.of();
          }

          List var10 = placements(var8, var3);
          HashSet var11 = new HashSet();

          for (QuestDao.Active var13 : var5.active()) {
            QuestRulesDao.Rule var14 = var6.find(var13.questId());
            if (var14 != null && var7.allowsDifficulty(var13.questId(), var4)) {
              if ("COMPLETABLE".equals(var13.state())) {
                markNpc(var11, var10, var14.root().value("CompleteNpc"));
              } else if ("ACCEPTED".equals(var13.state())) {
                for (QuestDao.Objective var16 : var13.objectives()) {
                  if (var16.remaining() > 0 && approved(var16.approvedStages(), var3) && "ID".equals(var16.type())) {
                    markNpc(var11, var10, var16.key());

                    for (QuestRulesDao.Value var18 : var14.root().child("CreateNpcInfos").children()) {
                      QuestRulesDao.Value var19 = var18.child("SectorInfo");
                      if (var3.equals(var19.value("StageId")) && allowsDifficulty(var8, var19.value("Difficulty"), var4)) {
                        for (String var21 : List.of("CreateNpcs", "CreateMiscs")) {
                          for (QuestRulesDao.Value var23 : var18.child(var21).children()) {
                            if (var16.key().equals(var23.value("NpcId"))) {
                              var11.add(var19.value("SectorId"));
                            }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
          }

          var28 = var9.stream().filter(var11::contains).toList();
        }

        return var28;
      } catch (Exception var26) {
        throw new IllegalStateException("Resolve quest scene targets failed", var26);
      }
    } else {
      return List.of();
    }
  }

  private static boolean approved(String var0, String var1) {
    return var0 == null || var0.isBlank() || Arrays.asList(var0.split("\\|", -1)).contains(var1);
  }

  private static void markNpc(Set<String> var0, List<QuestSceneDao.Placement> var1, String var2) {
    if (var2 != null && !var2.isBlank()) {
      for (QuestSceneDao.Placement var4 : var1) {
        if (var2.equals(var4.npc())) {
          var0.add(var4.sector());
        }
      }
    }
  }

  private static boolean allowsDifficulty(Connection var0, String var1, int var2) throws Exception {
    if (var1 != null && !var1.isBlank() && !var1.equals("NONE")) {
      boolean var5;
      try (PreparedStatement var3 = var0.prepareStatement("SELECT wire_value FROM stage_difficulty_enum WHERE name=?")) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          var5 = var4.next() && var2 >= var4.getInt(1);
        }
      }

      return var5;
    } else {
      return true;
    }
  }

  private static List<String> sectorOrder(Connection var0, String var1) throws Exception {
    ArrayList var2 = new ArrayList();

    try (PreparedStatement var3 = var0.prepareStatement(
        "SELECT s.Id FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id WHERE t.Id=? ORDER BY t.row_id,CAST(s._ordinal AS INTEGER),s.row_id"
      )) {
      var3.setString(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        while (var4.next()) {
          if (!var2.contains(var4.getString(1))) {
            var2.add(var4.getString(1));
          }
        }
      }
    }

    return var2;
  }

  private static List<QuestSceneDao.Placement> placements(Connection var0, String var1) throws Exception {
    String var2 = "WITH sectors AS (SELECT s.row_id,s.Id FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id WHERE t.Id=?) SELECT p.NpcId,s.Id FROM sectors s JOIN PopInfo p ON p._parent_table='Sector' AND CAST(p._parent_row_id AS INTEGER)=s.row_id UNION SELECT p.NpcId,s.Id FROM sectors s JOIN AdditionalNpcPopInfosType t ON t._parent_table='Sector' AND CAST(t._parent_row_id AS INTEGER)=s.row_id JOIN AdditionalNpcPopInfo i ON i._parent_table='AdditionalNpcPopInfosType' AND CAST(i._parent_row_id AS INTEGER)=t.row_id JOIN PopGroupInfo g ON g._parent_table='AdditionalNpcPopInfo' AND CAST(g._parent_row_id AS INTEGER)=i.row_id JOIN PopInfo p ON p._parent_table='PopGroupInfo' AND CAST(p._parent_row_id AS INTEGER)=g.row_id UNION SELECT f.Id,s.Id FROM sectors s JOIN FixedNpc f ON f._parent_table='Sector' AND CAST(f._parent_row_id AS INTEGER)=s.row_id UNION SELECT f.Id,s.Id FROM sectors s JOIN FixedNpcByQuest q ON q._parent_table='Sector' AND CAST(q._parent_row_id AS INTEGER)=s.row_id JOIN FixedNpc f ON f._parent_table='FixedNpcByQuest' AND CAST(f._parent_row_id AS INTEGER)=q.row_id WHERE LOWER(COALESCE(q.Visible,'true'))='true'";
    ArrayList var3 = new ArrayList();

    try (PreparedStatement var4 = var0.prepareStatement(var2)) {
      var4.setString(1, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        while (var5.next()) {
          var3.add(new QuestSceneDao.Placement(var5.getString(1), var5.getString(2)));
        }
      }
    }

    return var3;
  }

  private static record Placement(String npc, String sector) {
  }

  public static record Scenery(
    String npc, String team, String action, String location, float x, float z, float dx, float dy, float dz, float sx, float sy, float sz
  ) {
  }
}
