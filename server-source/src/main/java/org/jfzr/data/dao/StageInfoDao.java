package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.WaveSpawner;

public final class StageInfoDao {
  private final Database db;

  public String stageByRowId(long var1) {
    try {
      String var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT Id FROM StageInfo WHERE row_id=?");
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getString(1) : null;
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("\u67e5 StageInfo.row_id=" + var1 + " \u5931\u8d25", var14);
    }
  }

  public StageInfoDao(Database var1) {
    this.db = var1;
  }

  public int stageLevel(String var1) {
    if (var1 != null && !var1.isBlank()) {
      try {
        int var6;
        try (
          Connection var2 = this.db.open();
          PreparedStatement var3 = var2.prepareStatement("SELECT Level FROM StageInfo WHERE Id=?");
        ) {
          var3.setString(1, var1);

          try (ResultSet var4 = var3.executeQuery()) {
            if (!var4.next()) {
              return 0;
            }

            String var5 = var4.getString(1);
            if (var5 == null) {
              return 0;
            }

            var5 = var5.trim();
            if (var5.isEmpty()) {
              return 0;
            }

            try {
              var6 = (int)Double.parseDouble(var5);
            } catch (NumberFormatException var11) {
              return 0;
            }
          }
        }

        return var6;
      } catch (Exception var15) {
        throw new IllegalStateException("\u67e5 StageInfo.Level \u5931\u8d25: " + var1, var15);
      }
    } else {
      return 0;
    }
  }

  public int effectiveStageLevel(String stage, long character) {
    String sql = "SELECT Level,IsStageLevelByPlayer,(SELECT level FROM game_character WHERE id=?)"
        + " FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var c = db.open(); var q = c.prepareStatement(sql)) {
      q.setLong(1, character); q.setString(2, stage);
      try (var r = q.executeQuery()) {
        if (!r.next()) return 0;
        if (Boolean.parseBoolean(r.getString(2))) {
          int actual = r.getInt(3);
          if (r.wasNull() || actual < 1) throw new IllegalStateException("Stage level requires a selected character");
          return actual;
        }
        String fixed = r.getString(1);
        if (fixed == null || fixed.isBlank()) return 0;
        try { return (int)Double.parseDouble(fixed.trim()); }
        catch (NumberFormatException invalid) { return 0; }
      }
    } catch (SQLException error) { throw new IllegalStateException("Read effective stage level failed", error); }
  }

  public String setting(String key) {
    String result = optionalSetting(key);
    if (result == null) throw new IllegalStateException("Missing gameplay setting: " + key);
    return result;
  }

  public String optionalSetting(String var1) {
    try (
      Connection var2 = this.db.open();
      PreparedStatement var3 = var2.prepareStatement("SELECT value FROM gameplay_setting WHERE key=?");
    ) {
      var3.setString(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (var4.next()) {
          return var4.getString(1);
        }
      }

      return null;
    } catch (SQLException var13) {
      throw new IllegalStateException("Read gameplay setting failed", var13);
    }
  }

  public int frameIndex(String var1) {
    try (
      Connection var2 = this.db.open();
      PreparedStatement var3 = var2.prepareStatement("SELECT frame_index FROM protocol_frame_binding WHERE key=?");
    ) {
      var3.setString(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (var4.next()) {
          return var4.getInt(1);
        }
      }

      throw new IllegalStateException("Missing protocol frame binding: " + var1);
    } catch (SQLException var13) {
      throw new IllegalStateException("Read protocol frame binding failed", var13);
    }
  }

  public int[] sequence(String var1) {
    ArrayList<Integer> var2 = new ArrayList<>();

    try {
      int[] var15;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement("SELECT frame_index FROM protocol_frame_sequence WHERE name=? ORDER BY ordinal");
      ) {
        var4.setString(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          while (var5.next()) {
            var2.add(var5.getInt(1));
          }
        }

        if (var2.isEmpty()) {
          throw new IllegalStateException("Missing frame sequence: " + var1);
        }

        var15 = var2.stream().mapToInt(Integer::intValue).toArray();
      }

      return var15;
    } catch (Exception var14) {
      throw new IllegalStateException("Read frame sequence failed", var14);
    }
  }

  public StageInfoDao.Destination destination(String var1, String var2, String var3) {
    try {
      StageInfoDao.Destination var8;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT target.StageId,target.SectorId,target.WarpGateId FROM WarpGate origin JOIN WarpGateLinkInfo link ON origin._parent_table='WarpGateLinkInfo' AND origin._parent_row_id=CAST(link.row_id AS TEXT) JOIN StageInfo owner ON link._parent_table='StageInfo' AND link._parent_row_id=CAST(owner.row_id AS TEXT) JOIN WarpGate target ON target._parent_table='WarpGateLinkInfo' AND target._parent_row_id=origin._parent_row_id AND target.row_id<>origin.row_id WHERE owner.Id=? AND origin.StageId=? AND origin.SectorId=? AND origin.WarpGateId=? ORDER BY link.row_id,target.row_id"
        );
      ) {
        var5.setString(1, var1);
        var5.setString(2, var1);
        var5.setString(3, var2);
        var5.setString(4, var3);

        try (ResultSet var6 = var5.executeQuery()) {
          if (!var6.next()) {
            return null;
          }

          StageInfoDao.Destination var7 = new StageInfoDao.Destination(var6.getString(1), var6.getString(2), var6.getString(3));
          if (var6.next()) {
            throw new IllegalStateException("Ambiguous portal link: " + var1 + "/" + var2 + "/" + var3);
          }

          var8 = var7;
        }
      }

      return var8;
    } catch (Exception var15) {
      throw new IllegalStateException("Read portal link failed", var15);
    }
  }

  public float[] startingPosition(String var1) {
    try {
      float[] var20;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement(
          "SELECT t.StartingPosition,t.StartingRectangle,s.SectorCenterPosition FROM StageInfo t LEFT JOIN Sector s ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) AND s.Id=t.StartingSectorId WHERE t.Id=? ORDER BY t.row_id,s.row_id LIMIT 1"
        );
      ) {
        var3.setString(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          if (!var4.next()) {
            throw new IllegalArgumentException("Unknown stage spawn: " + var1);
          }

          double[] var5 = SdbSectorReader.parseVec(var4.getString(1));
          if (var5 == null) {
            double[] var6 = SdbSectorReader.parseVec(var4.getString(2));
            if (var6 == null || var6.length != 4) {
              throw new IllegalStateException("Missing configured stage spawn: " + var1);
            }

            var5 = new double[]{(var6[0] + var6[2]) / 2.0, (var6[1] + var6[3]) / 2.0};
          }

          double[] var19 = SdbSectorReader.parseVec(var4.getString(3));
          if (var5.length != 2 || var19 == null || var19.length != 3) {
            throw new IllegalStateException("Invalid configured stage spawn: " + var1);
          }

          float[] var7 = new float[]{(float)var5[0], (float)var19[1], (float)var5[1]};

          for (float var11 : var7) {
            if (!Float.isFinite(var11)) {
              throw new IllegalStateException("Nonfinite stage spawn: " + var1);
            }
          }

          var20 = var7;
        }
      }

      return var20;
    } catch (SQLException var18) {
      throw new IllegalStateException("Read configured stage spawn failed: " + var1, var18);
    }
  }

  public float[] spawn(StageInfoDao.Destination var1) {
    try {
      float[] var10;
      try (
        Connection var2 = this.db.open();
        PreparedStatement var3 = var2.prepareStatement(
          "SELECT g.Position,g.Direction,s.SectorCenterPosition FROM WarpGate g JOIN Sector s ON g._parent_table='Sector' AND g._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? AND g.Id=? ORDER BY t.row_id,s.row_id,g.row_id LIMIT 1"
        );
      ) {
        var3.setString(1, var1.stageId());
        var3.setString(2, var1.sectorId());
        var3.setString(3, var1.gateId());

        try (ResultSet var4 = var3.executeQuery()) {
          if (!var4.next()) {
            throw new IllegalStateException("Missing portal spawn: " + var1);
          }

          double[] var5 = SdbSectorReader.parseVec(var4.getString(1));
          double[] var6 = SdbSectorReader.parseVec(var4.getString(2));
          double[] var7 = SdbSectorReader.parseVec(var4.getString(3));
          if (var5 == null || var5.length != 2 || var6 == null || var6.length != 3 || var7 == null || var7.length != 3) {
            throw new IllegalStateException("Invalid portal geometry: " + var1);
          }

          double var8 = Double.parseDouble(this.setting("warp_spawn_margin"));
          var10 = new float[]{(float)(var5[0] + var6[0] * var8), (float)var7[1], (float)(var5[1] + var6[2] * var8), (float)var6[0], (float)var6[2]};
        }
      }

      return var10;
    } catch (Exception var17) {
      throw new IllegalStateException("Read portal geometry failed", var17);
    }
  }

  public StageInfoDao.Segment sectorSegment(String var1, String var2, String var3) {
    try {
      StageInfoDao.Segment var7;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement("SELECT frame_lo,frame_hi FROM sector_frame_segment WHERE stage_id=? AND sector_id=? AND kind=?");
      ) {
        var5.setString(1, var1);
        var5.setString(2, var2);
        var5.setString(3, var3);

        try (ResultSet var6 = var5.executeQuery()) {
          var7 = var6.next() ? new StageInfoDao.Segment(var6.getInt(1), var6.getInt(2)) : null;
        }
      }

      return var7;
    } catch (Exception var15) {
      throw new IllegalStateException("Read sector frames failed", var15);
    }
  }

  public List<String> baseNpcs(String var1, String var2) {
    try {
      List var6;
      try (Connection var3 = this.db.open()) {
        long var4 = SdbSectorReader.sectorRowId(var3, var1, var2);
        var6 = SdbSectorReader.popInfos(var3, var4).stream().map(SdbSectorReader.Pop::npcId).toList();
      }

      return var6;
    } catch (Exception var9) {
      throw new IllegalStateException("Read stage NPCs failed", var9);
    }
  }

  public boolean bossSector(String var1, String var2) {
    try {
      boolean var6;
      try (
        Connection var3 = this.db.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT s.IsBossSector FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1"
        );
      ) {
        var4.setString(1, var1);
        var4.setString(2, var2);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() && "true".equalsIgnoreCase(var5.getString(1));
        }
      }

      return var6;
    } catch (Exception var14) {
      throw new IllegalStateException("Read sector type failed", var14);
    }
  }

  // SDB data is imported offline. Per-DAO immutable publication, not a cache of mutable
  // room/character state. Each Database instance gets its own view; failures are not cached.
  private volatile java.util.Set<String> bossIds;
  public boolean bossNpc(String id) {
    if(id==null)return false;
    var ids=bossIds;
    if(ids==null)synchronized(this){
      if((ids=bossIds)==null){
        var loaded=new java.util.HashSet<String>();
        try(Connection c=db.open();PreparedStatement p=c.prepareStatement(
          "SELECT Id FROM Npc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL UNION ALL SELECT Id FROM NamedNpc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL");ResultSet r=p.executeQuery()){
          while(r.next())loaded.add(r.getString(1));
        }catch(SQLException e){throw new IllegalStateException("Read NPC ranks failed",e);}
        bossIds=ids=java.util.Set.copyOf(loaded);
      }
    }
    return ids.contains(id);
  }

  public boolean bossNpc(String var1, String var2, String var3) {
    if (!this.bossNpc(var3)) {
      return false;
    } else {
      try {
        boolean var7;
        try (
          Connection var4 = this.db.open();
          PreparedStatement var5 = var4.prepareStatement(
            "SELECT 1 FROM AdditionalNpcPopInfo i JOIN AdditionalNpcPopInfosType t ON i._parent_table='AdditionalNpcPopInfosType' AND i._parent_row_id=CAST(t.row_id AS TEXT) JOIN Sector s ON t._parent_table='Sector' AND t._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo stage ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(stage.row_id AS TEXT) JOIN PopGroupInfo g ON g._parent_table='AdditionalNpcPopInfo' AND g._parent_row_id=CAST(i.row_id AS TEXT) JOIN PopInfo p ON p._parent_table='PopGroupInfo' AND p._parent_row_id=CAST(g.row_id AS TEXT) WHERE stage.Id=? AND s.Id=? AND i.Condition_DestroyedNpcId=? AND (EXISTS(SELECT 1 FROM Npc n WHERE n.Id=p.NpcId AND upper(n.Rank)='BOSS') OR EXISTS(SELECT 1 FROM NamedNpc n WHERE n.Id=p.NpcId AND upper(n.Rank)='BOSS')) LIMIT 1"
          );
        ) {
          var5.setString(1, var1);
          var5.setString(2, var2);
          var5.setString(3, var3);

          try (ResultSet var6 = var5.executeQuery()) {
            var7 = !var6.next();
          }
        }

        return var7;
      } catch (Exception var15) {
        throw new IllegalStateException("Read boss phase graph failed", var15);
      }
    }
  }

  public WaveSpawner.WaveGroup waveGroup(String var1, String var2, int var3) {
    try {
      WaveSpawner.WaveGroup var37;
      try (Connection var4 = this.db.open()) {
        long var5 = SdbSectorReader.sectorRowId(var4, var1, var2);

        try (PreparedStatement var7 = var4.prepareStatement(
            "SELECT i.row_id,i.Repeat_Count,i.Repeat_Interval,i.Condition_DestroyedNpcId FROM AdditionalNpcPopInfosType t JOIN AdditionalNpcPopInfo i ON i._parent_table='AdditionalNpcPopInfosType' AND i._parent_row_id=CAST(t.row_id AS TEXT) WHERE t._parent_table='Sector' AND t._parent_row_id=? AND CAST(t._ordinal AS INTEGER)=? ORDER BY CAST(i._ordinal AS INTEGER),i.row_id LIMIT 1"
          )) {
          var7.setString(1, Long.toString(var5));
          var7.setInt(2, var3);

          try (ResultSet var8 = var7.executeQuery()) {
            if (!var8.next()) {
              return null;
            }

            long var9 = var8.getLong(1);
            WaveSpawner.WaveGroup var11 = new WaveSpawner.WaveGroup(var3, var8.getInt(2), var8.getDouble(3), var8.getString(4));

            try (PreparedStatement var12 = var4.prepareStatement(
                "SELECT row_id,RateValue FROM PopGroupInfo WHERE _parent_table='AdditionalNpcPopInfo' AND _parent_row_id=? ORDER BY CAST(_ordinal AS INTEGER),row_id"
              )) {
              var12.setString(1, Long.toString(var9));

              try (ResultSet var13 = var12.executeQuery()) {
                while (var13.next()) {
                  ArrayList var14 = new ArrayList();

                  try (PreparedStatement var15 = var4.prepareStatement(
                      "SELECT NpcId,Position,Direction,DefaultActionId FROM PopInfo WHERE _parent_table='PopGroupInfo' AND _parent_row_id=? ORDER BY CAST(_ordinal AS INTEGER),row_id"
                    )) {
                    var15.setString(1, Long.toString(var13.getLong(1)));

                    try (ResultSet var16 = var15.executeQuery()) {
                      while (var16.next()) {
                        String var17 = var16.getString(1);
                        double[] var18 = SdbSectorReader.parseVec(var16.getString(2));
                        double[] var19 = SdbSectorReader.parseVec(var16.getString(3));
                        if (var18 == null || var18.length != 2 || var19 == null || var19.length != 3) {
                          throw new IllegalStateException("Invalid wave geometry");
                        }

                        float[] var20 = npcScale(var4, var17);
                        var14.add(
                          new WaveSpawner.WaveNpc(
                            var17,
                            (float)var18[0],
                            (float)var18[1],
                            (float)var19[0],
                            (float)var19[1],
                            (float)var19[2],
                            var13.getDouble(2),
                            var16.getString(4),
                            var20[0],
                            var20[1],
                            var20[2],
                            WaveSpawner.hpOf(var17)
                          )
                        );
                      }
                    }
                  }

                  if (!var14.isEmpty()) {
                    var11.pools.add(var14);
                  }
                }
              }
            }

            var37 = var11.pools.isEmpty() ? null : var11;
          }
        }
      }

      return var37;
    } catch (Exception var35) {
      throw new IllegalStateException("Read wave definition failed", var35);
    }
  }

  private static float[] npcScale(Connection conn, String npcId) {
    if (npcId != null && !npcId.isBlank()) {
      String sql = "SELECT Scale FROM ("
        + "SELECT Scale, 0 AS prio, row_id FROM Npc WHERE Id=? AND Scale IS NOT NULL AND Scale<>'' "
        + "UNION ALL "
        + "SELECT n.Scale, 1 AS prio, a.row_id FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId WHERE a.Id=? AND n.Scale IS NOT NULL AND n.Scale<>''"
        + ") ORDER BY prio, row_id LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, npcId);
        ps.setString(2, npcId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            double[] vec = SdbSectorReader.parseVec(rs.getString(1));
            if (vec != null && vec.length == 3
                && Double.isFinite(vec[0]) && Double.isFinite(vec[1]) && Double.isFinite(vec[2])
                && vec[0] > 0.0 && vec[1] > 0.0 && vec[2] > 0.0) {
              return new float[]{(float)vec[0], (float)vec[1], (float)vec[2]};
            }
          }
        }
      } catch (SQLException ignored) {
      }
    }
    return WaveSpawner.scaleOf(npcId);
  }

  public String nextStage(String var1) {
    if (var1 != null && !var1.isBlank()) {
      try {
        String var6;
        try (
          Connection var2 = this.db.open();
          PreparedStatement var3 = var2.prepareStatement("SELECT LinkedStageId FROM StageInfo WHERE Id = ? LIMIT 1");
        ) {
          var3.setString(1, var1);

          try (ResultSet var4 = var3.executeQuery()) {
            if (!var4.next()) {
              return null;
            }

            String var5 = var4.getString(1);
            var6 = var5 != null && !var5.isBlank() ? var5 : null;
          }
        }

        return var6;
      } catch (Exception var13) {
        throw new IllegalStateException("\u8bfb StageInfo.LinkedStageId \u5931\u8d25: " + var1, var13);
      }
    } else {
      return null;
    }
  }

  public List<String> sectors(String var1) {
    ArrayList<String> var2 = new ArrayList<>();
    if (var1 != null && !var1.isBlank()) {
      try {
        try (
          Connection var3 = this.db.open();
          PreparedStatement var4 = var3.prepareStatement(
            "SELECT s.Id FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? ORDER BY CAST(s._ordinal AS INTEGER), s.row_id"
          );
        ) {
          var4.setString(1, var1);

          try (ResultSet var5 = var4.executeQuery()) {
            while (var5.next()) {
              var2.add(var5.getString(1));
            }
          }
        }

        return var2;
      } catch (Exception var14) {
        throw new IllegalStateException("\u8bfb\u5173\u5361\u6247\u533a\u5931\u8d25: " + var1, var14);
      }
    } else {
      return var2;
    }
  }

  public String startingSector(String var1) {
    if (var1 != null && !var1.isBlank()) {
      try {
        String var5;
        try (
          Connection var2 = this.db.open();
          PreparedStatement var3 = var2.prepareStatement("SELECT StartingSectorId FROM StageInfo WHERE Id = ? LIMIT 1");
        ) {
          var3.setString(1, var1);

          try (ResultSet var4 = var3.executeQuery()) {
            var5 = var4.next() ? var4.getString(1) : null;
          }
        }

        return var5;
      } catch (Exception var13) {
        throw new IllegalStateException("\u8bfb StageInfo.StartingSectorId \u5931\u8d25: " + var1, var13);
      }
    } else {
      return null;
    }
  }

  public String firstPlayableStage() {
    try {
      String var4;
      try (
        Connection var1 = this.db.open();
        PreparedStatement var2 = var1.prepareStatement("SELECT Id FROM StageInfo WHERE Id LIKE 'Ep%Stage%' ORDER BY row_id LIMIT 1");
        ResultSet var3 = var2.executeQuery();
      ) {
        var4 = var3.next() ? var3.getString(1) : null;
      }

      return var4;
    } catch (Exception var12) {
      throw new IllegalStateException("\u8bfb\u9996\u4e2a\u5173\u5361\u5931\u8d25", var12);
    }
  }

  public StageInfoDao.Segment frameSegment(String var1, String var2) {
    if (var1 != null && !var1.isBlank() && var2 != null) {
      try {
        StageInfoDao.Segment var6;
        try (
          Connection var3 = this.db.open();
          PreparedStatement var4 = var3.prepareStatement("SELECT frame_lo, frame_hi, op_override FROM stage_frame_segment WHERE stage_id = ? AND kind = ?");
        ) {
          var4.setString(1, var1);
          var4.setString(2, var2);

          try (ResultSet var5 = var4.executeQuery()) {
            var6 = var5.next() ? new StageInfoDao.Segment(var5.getInt(1), var5.getInt(2), (Integer)var5.getObject(3)) : null;
          }
        }

        return var6;
      } catch (Exception var14) {
        throw new IllegalStateException("\u8bfb stage_frame_segment \u5931\u8d25: " + var1 + "/" + var2, var14);
      }
    } else {
      return null;
    }
  }

  public static record Destination(String stageId, String sectorId, String gateId) {
  }

  public static record Segment(int lo, int hi, Integer opOverride) {
    public Segment(int var1, int var2) {
      this(var1, var2, null);
    }
  }
}
