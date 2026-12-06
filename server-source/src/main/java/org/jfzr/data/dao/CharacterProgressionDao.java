package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.launcher.ExperiencePolicy;
import org.jfzr.protocol.SdbSectorReader;

public final class CharacterProgressionDao {
  private final Database db;

  public CharacterProgressionDao(Database var1) {
    this.db = var1;
  }

  public CharacterProgressionDao.State state(long var1) {
    try {
      CharacterProgressionDao.State var4;
      try (Connection var3 = this.db.open()) {
        var4 = state(var3, var1);
      }

      return var4;
    } catch (Exception var8) {
      throw new IllegalStateException("Read character progression failed", var8);
    }
  }

  public static CharacterProgressionDao.State state(Connection var0, long var1) throws Exception {
    CharacterProgressionDao.State var9;
    try (PreparedStatement var3 = var0.prepareStatement(
        "SELECT level,exp,skill_points FROM game_character ch LEFT JOIN character_progression p ON p.character_id=ch.id WHERE ch.id=?"
      )) {
      var3.setLong(1, var1);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalArgumentException("Unknown character " + var1);
        }

        int var5 = var4.getInt(1);
        long var6 = var4.getLong(2);
        int var8 = var4.getInt(3);
        if (var4.wasNull()) {
          var8 = initialSp(var0, var1, var5);
        }

        var9 = new CharacterProgressionDao.State(var5, var6, var8);
      }
    }

    return var9;
  }

  public static int initialSp(Connection var0, long var1, int var3) throws Exception {
    int var4 = 0;

    for (int var5 = 2; var5 <= var3; var5++) {
      var4 = Math.addExact(var4, pointsAt(var0, var1, var5));
    }

    return var4;
  }

  private static int pointsAt(Connection var0, long var1, int var3) throws Exception {
    try (PreparedStatement var4 = var0.prepareStatement(
        "SELECT p.LevelRange,p.GainSkillPoint FROM SkillPointPerLevelInfo p JOIN SkillPointInfo owner ON p._parent_table='SkillPointInfo' AND p._parent_row_id=CAST(owner.row_id AS TEXT) JOIN ClassInfo ci ON ci.Id=owner.Id JOIN game_character ch ON CAST(ci.ClassType AS INTEGER)=ch.class_id WHERE ch.id=? ORDER BY p.row_id"
      )) {
      var4.setLong(1, var1);

      try (ResultSet var5 = var4.executeQuery()) {
        while (var5.next()) {
          double[] var6 = SdbSectorReader.parseVec(var5.getString(1));
          if (var6 != null && var6.length == 2 && (double)var3 >= var6[0] && (double)var3 <= var6[1]) {
            return var5.getInt(2);
          }
        }
      }
    }

    throw new IllegalStateException("No configured SP growth for character " + var1 + " level " + var3);
  }

  public CharacterProgressionDao.Change grant(long var1, String var3, long var4, String var6) {
    try {
      CharacterProgressionDao.Change var10;
      try (
        Connection var7 = this.db.open();
        Statement var8 = var7.createStatement();
      ) {
        var8.execute("PRAGMA busy_timeout=5000");
        var8.execute("BEGIN IMMEDIATE");

        try {
          CharacterProgressionDao.Change var9 = grant(var7, var1, var3, var4, var6);
          var8.execute("COMMIT");
          var10 = var9;
        } catch (Exception var13) {
          var8.execute("ROLLBACK");
          throw var13;
        }
      }

      return var10;
    } catch (Exception var16) {
      throw new IllegalStateException("Grant experience failed", var16);
    }
  }

  public static CharacterProgressionDao.Change grant(Connection var0, long var1, String var3, long var4, String var6) throws Exception {
    if (var3 != null && !var3.isBlank() && var6 != null && !var6.isBlank() && var4 >= 0L) {
      CharacterProgressionDao.State var7 = state(var0, var1);

      try (PreparedStatement var8 = var0.prepareStatement(
          "SELECT COALESCE(base_amount,amount),source FROM character_exp_event WHERE character_id=? AND event_key=?"
        )) {
        var8.setLong(1, var1);
        var8.setString(2, var3);

        try (ResultSet var9 = var8.executeQuery()) {
          if (var9.next()) {
            if (var9.getLong(1) != var4 || !var6.equals(var9.getString(2))) {
              throw new IllegalArgumentException("Experience event identity reused with different data");
            }

            return new CharacterProgressionDao.Change(false, var7, var7, 0L);
          }
        }
      }

      long var35 = var4;
      int var36 = ExperiencePolicy.get(var0);
      var4 = Math.multiplyExact(var4, var36);
      if (var4 > 4294967295L) {
        throw new IllegalArgumentException("Experience award exceeds the native notification uint32 range");
      } else {
        int var11;
        try (
          Statement var12 = var0.createStatement();
          ResultSet var13 = var12.executeQuery("SELECT value FROM gameplay_setting WHERE key='progression.max_level'");
        ) {
          if (!var13.next()) {
            throw new IllegalStateException("No maximum level");
          }

          var11 = Integer.parseInt(var13.getString(1));
        }

        if (var7.level() >= 1 && var7.level() <= var11 && var7.exp() >= 0L) {
          int var37 = var7.level();
          int var38 = var7.skillPoints();

          long var14;
          for (var14 = Math.addExact(var7.exp(), var4);
            var37 < var11 && var14 >= required(var0, var37);
            var38 = Math.addExact(var38, pointsAt(var0, var1, ++var37))
          ) {
            var14 -= required(var0, var37);
          }

          var14 = Math.min(var14, required(var0, var37));
          if (var14 > 2147483647L) {
            throw new IllegalStateException("GameXp exceeds the native signed 32-bit field");
          } else {
            CharacterProgressionDao.State var16 = new CharacterProgressionDao.State(var37, var14, var38);

            try (PreparedStatement var17 = var0.prepareStatement("UPDATE game_character SET level=?,exp=?,updated_at=CURRENT_TIMESTAMP WHERE id=?")) {
              var17.setInt(1, var37);
              var17.setLong(2, var14);
              var17.setLong(3, var1);
              if (var17.executeUpdate() != 1) {
                throw new SQLException("Character disappeared");
              }
            }

            SkillGrowthDao.synchronize(var0, var1);

            try (PreparedStatement var40 = var0.prepareStatement(
                "INSERT INTO character_progression(character_id,skill_points) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET skill_points=excluded.skill_points,updated_at=CURRENT_TIMESTAMP"
              )) {
              var40.setLong(1, var1);
              var40.setInt(2, var38);
              var40.executeUpdate();
            }

            try (PreparedStatement var41 = var0.prepareStatement(
                "INSERT INTO character_exp_event(character_id,event_key,amount,source,old_level,new_level,old_exp,new_exp,old_sp,new_sp,base_amount,multiplier) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)"
              )) {
              var41.setLong(1, var1);
              var41.setString(2, var3);
              var41.setLong(3, var4);
              var41.setString(4, var6);
              var41.setInt(5, var7.level());
              var41.setInt(6, var37);
              var41.setLong(7, var7.exp());
              var41.setLong(8, var14);
              var41.setInt(9, var7.skillPoints());
              var41.setInt(10, var38);
              var41.setLong(11, var35);
              var41.setInt(12, var36);
              var41.executeUpdate();
            }

            return new CharacterProgressionDao.Change(true, var7, var16, var4);
          }
        } else {
          throw new IllegalStateException("Invalid stored character level/experience");
        }
      }
    } else {
      throw new IllegalArgumentException("Invalid experience event");
    }
  }

  public static long required(Connection var0, int var1) throws Exception {
    long var4;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT required_exp FROM character_exp_curve WHERE level=?")) {
      var2.setInt(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        if (!var3.next() || var3.getLong(1) <= 0L) {
          throw new IllegalStateException("Missing experience curve for level " + var1);
        }

        var4 = var3.getLong(1);
      }
    }

    return var4;
  }

  public static record Change(boolean applied, CharacterProgressionDao.State before, CharacterProgressionDao.State after, long amount) {
  }

  public static record State(int level, long exp, int skillPoints) {
  }
}
