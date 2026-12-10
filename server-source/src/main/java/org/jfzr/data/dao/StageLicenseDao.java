package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.protocol.ItemHash;

public final class StageLicenseDao {
  private final Database database;

  public StageLicenseDao(Database var1) {
    this.database = var1;
  }

  public List<StageLicenseDao.License> refresh(long var1) {
    try {
      List var64;
      try (Connection var3 = this.database.open();
           var tx = new org.jfzr.feature.WriteTxn(var3)) {

        try {
          int var4;
          String var5;
          try (PreparedStatement var6 = var3.prepareStatement(
              "SELECT ch.level,ci.Id FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY ci.row_id LIMIT 1"
            )) {
            var6.setLong(1, var1);

            try (ResultSet var7 = var6.executeQuery()) {
              if (!var7.next()) {
                tx.rollback();
                return List.of();
              }

              var4 = var7.getInt(1);
              var5 = var7.getString(2);
            }
          }

          ArrayList var46 = new ArrayList();

          try (PreparedStatement var47 = var3.prepareStatement(
              "SELECT stage_id,difficulty,source FROM stage_default_license WHERE class_code='' OR class_code=?"
            )) {
            var47.setString(1, var5);

            try (ResultSet var49 = var47.executeQuery()) {
              while (var49.next()) {
                var46.add(new String[]{var49.getString(1), var49.getString(2), "DEFAULT:" + var49.getString(3)});
              }
            }
          }

          boolean var48;
          try (
            Statement var50 = var3.createStatement();
            ResultSet var9 = var50.executeQuery("SELECT value FROM gameplay_setting WHERE key='stage_license.level_unlock'");
          ) {
            var48 = var9.next() && Boolean.parseBoolean(var9.getString(1));
          }

          if (var48) {
            try (
              Statement var51 = var3.createStatement();
              ResultSet var55 = var51.executeQuery(
                "SELECT s.Id,s.MinimumLevelToGetLicense,s.OpenAllDifficultiesByLevelUp,r.difficulty,e.wire_value FROM StageInfo s JOIN stage_difficulty_rule r ON r.stage_id=s.Id JOIN stage_difficulty_enum e ON e.name=r.difficulty WHERE s.row_id=(SELECT MIN(s2.row_id) FROM StageInfo s2 WHERE s2.Id=s.Id) AND s.StageType='STAGE' ORDER BY s.row_id,e.wire_value"
              );
            ) {
              HashSet var10 = new HashSet();

              while (var55.next()) {
                String var11 = var55.getString(1);
                String var12 = var55.getString(2);
                int var13 = positive(var12);
                boolean allDifficulties = Boolean.parseBoolean(var55.getString(3));
                if (var13 >= 0 && var4 >= var13 && (allDifficulties || var10.add(var11))) {
                  var46.add(new String[]{var11, var55.getString(4), "LEVEL:" + var13});
                }
              }
            }
          }

          try (
            PreparedStatement var52 = var3.prepareStatement(
              "SELECT Id,MinimumLevelToGetLicense FROM StageInfo WHERE StageType='VILLAGE' AND MinimumLevelToGetLicense IS NOT NULL ORDER BY row_id"
            );
            ResultSet var56 = var52.executeQuery();
          ) {
            while (var56.next()) {
              int var61 = positive(var56.getString(2));
              if (var61 >= 0 && var4 >= var61) {
                var46.add(new String[]{var56.getString(1), "NORMAL", "VILLAGE_LEVEL:" + var61});
              }
            }
          }

          try (PreparedStatement var53 = var3.prepareStatement(
              "SELECT DISTINCT r.stage_id,r.difficulty,r.quest_id,r.event FROM quest_stage_license_reward r WHERE EXISTS(SELECT 1 FROM character_quest_history h WHERE h.character_id=? AND h.quest_id=r.quest_id) OR (r.event='ACCEPT' AND EXISTS(SELECT 1 FROM character_quest q WHERE q.character_id=? AND q.quest_id=r.quest_id AND q.state IN ('ACCEPTED','COMPLETABLE','COMPLETED')))"
            )) {
            var53.setLong(1, var1);
            var53.setLong(2, var1);

            try (ResultSet var57 = var53.executeQuery()) {
              while (var57.next()) {
                var46.add(new String[]{var57.getString(1), var57.getString(2), "QUEST:" + var57.getString(3) + ":" + var57.getString(4)});
              }
            }
          }

          HashSet var54 = new HashSet();

          try (PreparedStatement var58 = var3.prepareStatement("SELECT stage_id,difficulty FROM character_stage_license WHERE character_id=?")) {
            var58.setLong(1, var1);

            try (ResultSet var62 = var58.executeQuery()) {
              while (var62.next()) {
                var54.add(var62.getString(1) + "\u0000" + var62.getString(2));
              }
            }
          }

          for (String[] var63 : (java.lang.Iterable<String[]>)(java.lang.Iterable<?>)(var46)) {
            if (var54.add(var63[0] + "\u0000" + var63[1])) {
              grant(var3, var1, var63[0], var63[1], var63[2]);
            }
          }

          List var60 = list(var3, var1);
          tx.commit();
          var64 = var60;
        } catch (Exception var43) {
          tx.rollback();
          throw var43;
        }
      }

      return var64;
    } catch (Exception var45) {
      throw new IllegalStateException("Refresh stage licenses failed", var45);
    }
  }

  private static void grant(Connection var0, long var1, String var3, String var4, String var5) throws Exception {
    try (PreparedStatement var6 = var0.prepareStatement(
        "SELECT 1 FROM StageInfo WHERE Id=? AND EXISTS(SELECT 1 FROM stage_difficulty_enum WHERE name=?) LIMIT 1"
      )) {
      var6.setString(1, var3);
      var6.setString(2, var4);

      try (ResultSet var7 = var6.executeQuery()) {
        if (!var7.next()) {
          return;
        }
      }
    }

    try (PreparedStatement var16 = var0.prepareStatement(
        "INSERT OR IGNORE INTO character_stage_license(character_id,stage_id,difficulty,oid,license_type,source) SELECT ?,?,?,COALESCE(MAX(oid),0)+1,0,? FROM character_stage_license"
      )) {
      var16.setLong(1, var1);
      var16.setString(2, var3);
      var16.setString(3, var4);
      var16.setString(4, var5);
      var16.executeUpdate();
    }
  }

  private static List<StageLicenseDao.License> list(Connection var0, long var1) throws Exception {
    TreeMap var3 = new TreeMap();

    try (PreparedStatement var4 = var0.prepareStatement(
        "SELECT l.stage_id,l.difficulty,e.wire_value,l.oid,l.license_type FROM character_stage_license l JOIN stage_difficulty_enum e ON e.name=l.difficulty WHERE l.character_id=? ORDER BY e.wire_value,l.oid"
      )) {
      var4.setLong(1, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        while (var5.next()) {
          var3.put(var5.getString(1), new StageLicenseDao.License(var5.getString(1), var5.getString(2), var5.getInt(3), var5.getLong(4), var5.getInt(5)));
        }
      }
    }

    return List.copyOf(var3.values());
  }

  public StageLicenseDao.Stage stageByHash(int var1) {
    try {
      StageLicenseDao.Stage var14;
      try (
        Connection var2 = this.database.open();
        Statement var3 = var2.createStatement();
        ResultSet var4 = var3.executeQuery(
          "SELECT Id,row_id,StageType,MinimumLevelToGetLicense,EnterLevelRange,OpenAllDifficultiesByLevelUp FROM StageInfo ORDER BY row_id"
        );
      ) {
        StageLicenseDao.Stage var5 = null;

        while (var4.next()) {
          String var6 = var4.getString(1);
          if (var6 != null && ItemHash.of(var6) == var1) {
            if (var5 != null && !var5.id().equals(var6)) {
              throw new IllegalStateException("Ambiguous stage hash");
            }

            if (var5 == null) {
              var5 = new StageLicenseDao.Stage(
                var6, var4.getInt(2), var4.getString(3), var4.getString(4), var4.getString(5), Boolean.parseBoolean(var4.getString(6))
              );
            }
          }
        }

        var14 = var5;
      }

      return var14;
    } catch (SQLException var13) {
      throw new IllegalStateException("Resolve stage hash failed", var13);
    }
  }

  public String difficulty(int var1) {
    try {
      String var5;
      try (
        Connection var2 = this.database.open();
        PreparedStatement var3 = var2.prepareStatement("SELECT name FROM stage_difficulty_enum WHERE wire_value=?");
      ) {
        var3.setInt(1, var1);

        try (ResultSet var4 = var3.executeQuery()) {
          var5 = var4.next() ? var4.getString(1) : null;
        }
      }

      return var5;
    } catch (SQLException var13) {
      throw new IllegalStateException("Read difficulty enum failed", var13);
    }
  }

  public boolean recordClear(long var1, String var3, String var4, String var5) {
    if (var3 != null && !var3.isBlank()) {
      try {
        boolean var41;
        try (
          Connection var6 = this.database.open();
          Statement var7 = var6.createStatement();
        ) {
          var7.execute("BEGIN IMMEDIATE");

          try {
            int var8;
            try (PreparedStatement var9 = var6.prepareStatement(
                "SELECT e.wire_value FROM stage_difficulty_rule r JOIN stage_difficulty_enum e ON e.name=r.difficulty WHERE r.stage_id=? AND r.difficulty=?"
              )) {
              var9.setString(1, var4);
              var9.setString(2, var5);

              try (ResultSet var10 = var9.executeQuery()) {
                if (!var10.next()) {
                  throw new IllegalArgumentException("Unconfigured cleared difficulty");
                }

                var8 = var10.getInt(1);
              }
            }

            try (PreparedStatement var34 = var6.prepareStatement(
                "SELECT 1 FROM character_stage_license l JOIN stage_difficulty_enum e ON e.name=l.difficulty WHERE l.character_id=? AND l.stage_id=? AND e.wire_value>=? LIMIT 1"
              )) {
              var34.setLong(1, var1);
              var34.setString(2, var4);
              var34.setInt(3, var8);

              try (ResultSet var36 = var34.executeQuery()) {
                if (!var36.next()) {
                  var7.execute("ROLLBACK");
                  return false;
                }
              }
            }

            String var35 = null;

            try (PreparedStatement var37 = var6.prepareStatement(
                "SELECT r.difficulty FROM stage_difficulty_rule r JOIN stage_difficulty_enum e ON e.name=r.difficulty WHERE r.stage_id=? AND e.wire_value>? ORDER BY e.wire_value LIMIT 1"
              )) {
              var37.setString(1, var4);
              var37.setInt(2, var8);

              try (ResultSet var39 = var37.executeQuery()) {
                if (var39.next()) {
                  var35 = var39.getString(1);
                }
              }
            }

            int var38;
            try (PreparedStatement var40 = var6.prepareStatement(
                "INSERT OR IGNORE INTO character_stage_clear(character_id,run_id,stage_id,difficulty,next_difficulty) VALUES(?,?,?,?,?)"
              )) {
              var40.setLong(1, var1);
              var40.setString(2, var3);
              var40.setString(3, var4);
              var40.setString(4, var5);
              var40.setString(5, var35);
              var38 = var40.executeUpdate();
            }

            if (var38 > 0 && var35 != null) {
              grant(var6, var1, var4, var35, "CLEAR:" + var3 + ":" + var5);
            }

            var7.execute("COMMIT");
            var41 = var38 > 0;
          } catch (Exception var30) {
            var7.execute("ROLLBACK");
            throw var30;
          }
        }

        return var41;
      } catch (Exception var33) {
        throw new IllegalStateException("Record stage clear failed", var33);
      }
    } else {
      throw new IllegalArgumentException("Clear requires a run identity");
    }
  }

  public boolean allowed(long var1, String var3, String var4) {
    List<StageLicenseDao.License> var5 = this.refresh(var1);

    try {
      boolean var10;
      try (
        Connection var6 = this.database.open();
        PreparedStatement var7 = var6.prepareStatement(
          "SELECT e.wire_value FROM stage_difficulty_rule r JOIN stage_difficulty_enum e ON e.name=r.difficulty WHERE r.stage_id=? AND r.difficulty=?"
        );
      ) {
        var7.setString(1, var3);
        var7.setString(2, var4);

        try (ResultSet var8 = var7.executeQuery()) {
          if (!var8.next()) {
            return false;
          }

          int var9 = var8.getInt(1);
          var10 = var5.stream().anyMatch(var2 -> var2.stageId().equals(var3) && var2.wire() >= var9);
        }
      }

      return var10;
    } catch (SQLException var17) {
      throw new IllegalStateException("Validate stage license failed", var17);
    }
  }

  public void recordEntry(long var1, String var3, String var4, String var5) {
    this.recordEntry(var1, var3, var4, var5, null);
  }

  public void recordEntry(long var1, String var3, String var4, String var5, StageLicenseDao.ReturnPoint var6) {
    if (var6 == null || var6.characterId() == var1 && var6.village().equals(var5)) {
      try {
        try (
          Connection var7 = this.database.open();
          PreparedStatement var8 = var7.prepareStatement(
            "INSERT INTO character_dungeon_entry(character_id,stage_id,difficulty,origin_village,origin_sector,origin_x,origin_y,origin_z) VALUES(?,?,?,?,?,?,?,?)"
          );
        ) {
          var8.setLong(1, var1);
          var8.setString(2, var3);
          var8.setString(3, var4);
          var8.setString(4, var5);
          var8.setString(5, var6 == null ? null : var6.sector());
          if (var6 == null) {
            for (int var9 = 6; var9 <= 8; var9++) {
              var8.setNull(var9, 7);
            }
          } else {
            var8.setFloat(6, var6.x());
            var8.setFloat(7, var6.y());
            var8.setFloat(8, var6.z());
          }

          var8.executeUpdate();
        }
      } catch (SQLException var15) {
        throw new IllegalStateException("Record dungeon entry failed", var15);
      }
    } else {
      throw new IllegalArgumentException("Departure point belongs to another character or village");
    }
  }

  public StageLicenseDao.ReturnPoint latestOriginPoint(long var1, String var3) {
    try {
      Object var7;
      try (
        Connection var4 = this.database.open();
        PreparedStatement var5 = var4.prepareStatement(
          "SELECT origin_village,origin_sector,origin_x,origin_y,origin_z FROM character_dungeon_entry WHERE character_id=? AND origin_village IS NOT NULL AND origin_village<>'' ORDER BY id DESC LIMIT 1"
        );
      ) {
        var5.setLong(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          if (var6.next() && Objects.equals(var3, var6.getString(1)) && var6.getString(2) != null) {
            for (int var23 = 3; var23 <= 5; var23++) {
              if (var6.getObject(var23) == null || !Float.isFinite(var6.getFloat(var23))) {
                return null;
              }
            }

            String var24 = var6.getString(2);

            try (PreparedStatement var25 = var4.prepareStatement(
                "SELECT 1 FROM StageInfo t JOIN Sector s ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND t.StageType='VILLAGE' AND s.Id=? LIMIT 1"
              )) {
              var25.setString(1, var3);
              var25.setString(2, var24);

              try (ResultSet var9 = var25.executeQuery()) {
                if (!var9.next()) {
                  return null;
                }
              }
            }

            return new StageLicenseDao.ReturnPoint(var1, var3, var24, var6.getFloat(3), var6.getFloat(4), var6.getFloat(5));
          }

          var7 = null;
        }
      }

      return (StageLicenseDao.ReturnPoint)var7;
    } catch (SQLException var22) {
      throw new IllegalStateException("Read dungeon departure coordinates failed", var22);
    }
  }

  public String latestOriginVillage(long var1) {
    try {
      String var6;
      try (
        Connection var3 = this.database.open();
        PreparedStatement var4 = var3.prepareStatement(
          "SELECT origin_village FROM character_dungeon_entry WHERE character_id=? AND origin_village IS NOT NULL AND origin_village<>'' ORDER BY id DESC LIMIT 1"
        );
      ) {
        var4.setLong(1, var1);

        try (ResultSet var5 = var4.executeQuery()) {
          var6 = var5.next() ? var5.getString(1) : null;
        }
      }

      return var6;
    } catch (SQLException var14) {
      throw new IllegalStateException("Read latest origin village failed", var14);
    }
  }

  private static int positive(String var0) {
    try {
      return Integer.parseInt(var0);
    } catch (Exception var2) {
      return -1;
    }
  }

  public static record License(String stageId, String difficulty, int wire, long oid, int type) {
  }

  public static record ReturnPoint(long characterId, String village, String sector, float x, float y, float z) {
    public ReturnPoint(long characterId, String village, String sector, float x, float y, float z) {
      if (characterId > 0L
        && village != null
        && !village.isBlank()
        && sector != null
        && !sector.isBlank()
        && Float.isFinite(x)
        && Float.isFinite(y)
        && Float.isFinite(z)) {
        this.characterId = characterId;
        this.village = village;
        this.sector = sector;
        this.x = x;
        this.y = y;
        this.z = z;
      } else {
        throw new IllegalArgumentException("Invalid village return point");
      }
    }

    public float[] position() {
      return new float[]{this.x, this.y, this.z};
    }
  }

  public static record Stage(String id, int row, String type, String minimumLevel, String enterLevels, boolean openAll) {
  }
}
