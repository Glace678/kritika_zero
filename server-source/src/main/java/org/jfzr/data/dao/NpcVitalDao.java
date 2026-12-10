package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.OptionalLong;
import org.jfzr.data.Database;

public final class NpcVitalDao {
  private final Database db;

  public NpcVitalDao(Database var1) {
    this.db = var1;
  }

  public OptionalLong maximum(String var1, String var2) {
    String var3 = "SELECT n.RaceId,n.ClassType,n.Rank,n.Ignorable,n.DeltaLevel,n.Level,d.hit_counter,d.absolute_hp,d.hp_rate,d.little_hp FROM Npc n LEFT JOIN npc_vital_default d ON d.npc_id=n.Id WHERE n.Id=? ORDER BY CASE WHEN COALESCE(n._parent_type,'')='' THEN 0 ELSE 1 END,n.row_id LIMIT 1";

    try {
      OptionalLong var46;
      try (
        Connection var4 = this.db.open();
        PreparedStatement var5 = var4.prepareStatement(var3);
      ) {
        var5.setString(1, var1);

        try (ResultSet var6 = var5.executeQuery()) {
          if (!var6.next()) {
            return OptionalLong.empty();
          }

          if ("Destructibleobject".equals(var6.getString(1))) {
            if (var6.getObject(7) instanceof Number var42 && var42.doubleValue() > 0.0) {
              return OptionalLong.of((long)var42.doubleValue());
            }

            return OptionalLong.empty();
          }

          if (!"true".equalsIgnoreCase(var6.getString(4)) && !"1".equals(var6.getString(4))) {
            return OptionalLong.empty();
          }

          if (var6.getObject(8) instanceof Number var7 && var7.doubleValue() > 0.0) {
            return OptionalLong.of((long)var7.doubleValue());
          }

          int var31 = var6.getInt(6);
          if (var31 <= 0) {
            try (PreparedStatement var36 = var4.prepareStatement("SELECT Level FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
              var36.setString(1, var2);

              try (ResultSet var9 = var36.executeQuery()) {
                if (!var9.next()) {
                  return OptionalLong.empty();
                }

                var31 = var9.getInt(1) + var6.getInt(5);
              }
            }
          }

          var31 = Math.max(1, var31);
          double var37 = scalar(var4, "SELECT value FROM npc_vital_level WHERE level=? AND kind='Basis'", var31);
          var37 *= scalar(var4, "SELECT rate FROM npc_vital_class WHERE class_type=?", var6.getString(2));
          String var10 = var6.getString(3);
          String var12 = var10 == null ? "" : var10;

          String var11 = switch (var12) {
            case "ELITE" -> "EliteRate";
            case "NAMED" -> "NamedRate";
            case "CHAMPION" -> "ChampionRate";
            case "BOSS" -> "BossRate";
            default -> null;
          };
          if (var11 != null) {
            try (PreparedStatement var45 = var4.prepareStatement("SELECT value FROM npc_vital_level WHERE level=? AND kind=?")) {
              var45.setInt(1, var31);
              var45.setString(2, var11);

              try (ResultSet var47 = var45.executeQuery()) {
                if (!var47.next()) {
                  throw new IllegalStateException("Missing NPC rank HP curve");
                }

                var37 *= var47.getDouble(1);
              }
            }
          }

          var37 *= scalar(var4, "SELECT hp_rate FROM npc_vital_race WHERE race_id=?", var6.getString(1));
          var37 *= var6.getDouble(9);
          if (var6.getInt(10) != 0) {
            var37 *= scalar(var4, "SELECT value FROM npc_vital_policy WHERE key=?", "little_hp_rate");
          }

          var46 = OptionalLong.of(configuredLife(var37));
        }
      }

      return var46;
    } catch (Exception var30) {
      throw new IllegalStateException("Calculate NPC life failed: " + var1, var30);
    }
  }

  static long configuredLife(double life) {
    if (!Double.isFinite(life) || life <= 0 || life >= 0x1p63) {
      throw new IllegalStateException("Configured NPC life must be positive and representable");
    }
    return Math.max(1L, (long)life);
  }

  private static double scalar(Connection var0, String var1, Object var2) throws Exception {
    double var5;
    try (PreparedStatement var3 = var0.prepareStatement(var1)) {
      var3.setObject(1, var2);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalStateException("Missing NPC life scalar: " + var2);
        }

        var5 = var4.getDouble(1);
      }
    }

    return var5;
  }
}
