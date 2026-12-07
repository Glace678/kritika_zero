package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.protocol.NpcClassifier;

public final class MonsterExperienceDao {
  private final Database db;

  public MonsterExperienceDao(Database var1) {
    this.db = var1;
  }

  public MonsterExperienceDao.Reward death(long var1, String var3, String var4, String var5, int var6, String var7, double var8, boolean var10) {
    if (var1 > 0L && var3 != null && !var3.isBlank() && var4 != null && var5 != null && var7 != null && Double.isFinite(var8) && !(var8 < 0.0)) {
      try {
        MonsterExperienceDao.Reward var63;
        try (
          Connection var11 = this.db.open();
          Statement var12 = var11.createStatement();
        ) {
          var12.execute("PRAGMA busy_timeout=5000");
          var12.execute("BEGIN IMMEDIATE");

          try {
            try (PreparedStatement var13 = var11.prepareStatement(
                "SELECT 1 FROM monster_exp_death WHERE character_id=? AND run_id=? AND stage_id=? AND sector_id=? AND npc_serial=?"
              )) {
              identity(var13, var1, var3, var4, var5, var6);

              try (ResultSet var14 = var13.executeQuery()) {
                if (var14.next()) {
                  var12.execute("COMMIT");
                  return new MonsterExperienceDao.Reward(false, 0L, "REPLAY", null);
                }
              }
            }

            CharacterProgressionDao.State var55 = CharacterProgressionDao.state(var11, var1);

            int var56;
            boolean var57;
            try (PreparedStatement var16 = var11.prepareStatement(
                "SELECT Level,IsStageLevelByPlayer,EnableGiveExpWhenNpcDie FROM StageInfo WHERE Id=? AND StageType='STAGE' ORDER BY row_id LIMIT 1"
              )) {
              var16.setString(1, var4);

              try (ResultSet var17 = var16.executeQuery()) {
                if (!var17.next()) {
                  throw new IllegalArgumentException("Unknown XP stage");
                }

                var56 = "true".equalsIgnoreCase(var17.getString(2)) ? var55.level() : var17.getInt(1);
                var57 = flag(var17.getString(3), setting(var11, "stage_default_give_exp"));
              }
            }

            QuestRulesDao.Value var58 = MonsterLootDao.npcDefinition(var11, var7);
            if (var58.empty()) {
              throw new IllegalArgumentException("Missing XP NPC definition: " + var7);
            }

            int var59 = (int)var58.number("Level", 0L);
            if (var59 <= 0) {
              var59 = Math.max(1, var56 + (int)var58.number("DeltaLevel", 0L));
            }

            String var18 = "GRANTED";
            long var19 = 0L;
            if (!var57) {
              var18 = "STAGE_DISABLED";
            } else if (NpcClassifier.kindOf(var7) != NpcClassifier.Kind.HOSTILE || var58.value("RaceId").equals("Destructibleobject")) {
              var18 = "NOT_HOSTILE";
            } else if (!flag(var58.value("GiveExpWhenDie"), setting(var11, "npc_default_give_exp"))) {
              var18 = "NPC_DISABLED";
            } else {
              String var23 = var58.child("DefaultStatus").pairs().get("Exp");
              double var21;
              if (var23 != null) {
                var21 = Double.parseDouble(var23);
              } else {
                try (PreparedStatement var24 = var11.prepareStatement("SELECT base_exp FROM monster_exp_curve WHERE level=?")) {
                  var24.setInt(1, var59);

                  try (ResultSet var25 = var24.executeQuery()) {
                    if (!var25.next()) {
                      throw new IllegalStateException("Missing NPC XP level " + var59);
                    }

                    var21 = (double)var25.getLong(1);
                  }
                }

                String var64 = var58.value("Rank");
                if (var64.isBlank()) {
                  var64 = "NORMAL";
                }

                var21 *= multiplier(var11, "CLASS", var58.value("ClassType")) * multiplier(var11, "RANK", var64);
              }

              if (!Double.isFinite(var21) || var21 < 0.0) {
                throw new IllegalStateException("Invalid NPC XP value");
              }

              var21 = Math.floor(var21);
              int var65 = var56 - var55.level();

              double var66;
              try (PreparedStatement var27 = var11.prepareStatement(
                  "SELECT slope,intercept FROM monster_exp_level_diff WHERE ? BETWEEN min_difference AND max_difference"
                )) {
                var27.setInt(1, var65);

                try (ResultSet var28 = var27.executeQuery()) {
                  if (!var28.next()) {
                    throw new IllegalStateException("Missing XP level-difference rule");
                  }

                  var66 = var28.getDouble(1) * (double)var65 + var28.getDouble(2);
                  if (var28.next()) {
                    throw new IllegalStateException("Overlapping XP level-difference rules");
                  }
                }
              }

              var66 = Math.max(number(var11, "rate_min"), Math.min(number(var11, "rate_max"), var66));
              double var68 = var21 * var66 * (1.0 + var8) * (var10 ? number(var11, "dead_player_rate") : 1.0);
              if (!Double.isFinite(var68) || var68 < 0.0) {
                throw new IllegalStateException("Invalid final monster XP");
              }

              if (var68 > 0.0) {
                var19 = (long)Math.max(number(var11, "grant_min"), Math.min(number(var11, "grant_max"), Math.floor(var68)));
              }

              if (var19 == 0L) {
                var18 = "ZERO_REWARD";
              }
            }

            if (db.solo().enabled() && var19>0 && !var10)
              var19=org.jfzr.balance.SoloProgressionPolicy.dueOnKill(var11,var1,var55.level(),var56,var19,db.solo().world());
            CharacterProgressionDao.Change var62 = var19 == 0L
              ? null
              : CharacterProgressionDao.grant(var11, var1, "monster:" + var3 + ":" + var4 + ":" + var5 + ":" + var6, var19, "MONSTER:" + var7);
            if (var62 != null) {
              var19 = var62.amount();
            }

            try (PreparedStatement var22 = var11.prepareStatement(
                "INSERT INTO monster_exp_death(character_id,run_id,stage_id,sector_id,npc_serial,npc_id,npc_level,amount,reason) VALUES(?,?,?,?,?,?,?,?,?)"
              )) {
              identity(var22, var1, var3, var4, var5, var6);
              var22.setString(6, var7);
              var22.setInt(7, var59);
              var22.setLong(8, var19);
              var22.setString(9, var18);
              var22.executeUpdate();
            }

            var12.execute("COMMIT");
            var63 = new MonsterExperienceDao.Reward(true, var19, var18, var62);
          } catch (Exception var51) {
            var12.execute("ROLLBACK");
            throw var51;
          }
        }

        return var63;
      } catch (Exception var54) {
        throw new IllegalStateException("Grant configured monster experience failed: " + var4 + "/" + var7, var54);
      }
    } else {
      throw new IllegalArgumentException("Invalid monster XP identity/bonus");
    }
  }

  private static void identity(PreparedStatement var0, long var1, String var3, String var4, String var5, int var6) throws SQLException {
    var0.setLong(1, var1);
    var0.setString(2, var3);
    var0.setString(3, var4);
    var0.setString(4, var5);
    var0.setInt(5, var6);
  }

  private static boolean flag(String var0, String var1) {
    String var2 = var0 != null && !var0.isBlank() ? var0 : var1;
    if (var2.equalsIgnoreCase("true") || var2.equals("1")) {
      return true;
    } else if (!var2.equalsIgnoreCase("false") && !var2.equals("0")) {
      throw new IllegalArgumentException("Invalid configured boolean: " + var2);
    } else {
      return false;
    }
  }

  private static String setting(Connection var0, String var1) throws SQLException {
    String var4;
    try (PreparedStatement var2 = var0.prepareStatement("SELECT value FROM monster_exp_setting WHERE key=?")) {
      var2.setString(1, var1);

      try (ResultSet var3 = var2.executeQuery()) {
        if (!var3.next()) {
          throw new IllegalStateException("Missing monster XP setting " + var1);
        }

        var4 = var3.getString(1);
      }
    }

    return var4;
  }

  private static double number(Connection var0, String var1) throws SQLException {
    double var2 = Double.parseDouble(setting(var0, var1));
    if (!Double.isFinite(var2)) {
      throw new IllegalStateException("Nonfinite XP setting");
    } else {
      return var2;
    }
  }

  private static double multiplier(Connection var0, String var1, String var2) throws SQLException {
    double var5;
    try (PreparedStatement var3 = var0.prepareStatement("SELECT multiplier FROM monster_exp_multiplier WHERE kind=? AND name=?")) {
      var3.setString(1, var1);
      var3.setString(2, var2);

      try (ResultSet var4 = var3.executeQuery()) {
        if (!var4.next()) {
          throw new IllegalStateException("Missing monster XP multiplier " + var1 + "/" + var2);
        }

        var5 = var4.getDouble(1);
      }
    }

    return var5;
  }

  public static record Reward(boolean applied, long amount, String reason, CharacterProgressionDao.Change progression) {
  }
}
