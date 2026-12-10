package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.Map.Entry;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class StageCombatPowerMigration {
  private StageCombatPowerMigration() {
  }

  public static void apply(Database var0, String var1) {
    Path var2 = (var1 != null && !var1.isBlank() ? Path.of(var1) : var0.file().getParent().resolve("../../Resource")).toAbsolutePath().normalize();

    try {
      try (
        Connection var3 = var0.open();
        Statement var4 = var3.createStatement();
      ) {
        var3.setAutoCommit(false);

        try {
          var4.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY,value REAL NOT NULL,source TEXT NOT NULL)");
          var4.execute(
            "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY,required_rating REAL NOT NULL,source TEXT NOT NULL)"
          );
          var4.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_import_state(source TEXT PRIMARY KEY)");

          try (ResultSet var5 = var4.executeQuery("SELECT 1 FROM stage_combat_power_import_state WHERE source='native0057F970-v1'")) {
            if (var5.next()) {
              var3.commit();
              return;
            }
          }

          try (PreparedStatement var25 = var3.prepareStatement("INSERT OR IGNORE INTO stage_combat_power_setting VALUES(?,?,?)")) {
            for (Entry<String, Number> var7 : Map.<String, Number>of("percent", 100.0, "primary_step", 20.0, "primary_linear", 5.0E-4F, "primary_step_bonus", 0.03F, "attack_factor", 1.0)
              .entrySet()) {
              var25.setString(1, var7.getKey());
              var25.setDouble(2, var7.getValue().doubleValue());
              var25.setString(3, "native0057F970/0056BF30 and Actor defaults");
              var25.addBatch();
            }

            byte[] var26 = Files.readAllBytes(var2.resolve("Common/Script/Formula/RequiredValueTable.lua"));
            String var27 = new String(var26, var26.length > 1 && var26[0] == -1 && var26[1] == -2 ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8);
            Matcher var8 = Pattern.compile("(?m)^\\s*CriticalRating_(BaseProbability|DeltaPerValueDiff|Min|Max)\\s*=\\s*([-+0-9.eE]+)\\s*;").matcher(var27);

            int var9;
            for (var9 = 0; var8.find(); var9++) {
              var25.setString(1, "critical_" + var8.group(1));
              var25.setDouble(2, Double.parseDouble(var8.group(2)));
              var25.setString(3, "RequiredValueTable.lua");
              var25.addBatch();
            }

            if (var9 != 4) {
              throw new IllegalStateException("Missing critical curve scalar literals");
            }

            var25.executeBatch();

            try (PreparedStatement var10 = var3.prepareStatement("INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(?,?,?)")) {
              Matcher var11 = Pattern.compile("RequiredCriticalRatingList\\[(\\d+)\\]\\s*=\\s*([0-9.eE+-]+)\\s*;").matcher(var27);

              int var12;
              for (var12 = 0; var11.find(); var12++) {
                var10.setInt(1, Integer.parseInt(var11.group(1)));
                var10.setDouble(2, Double.parseDouble(var11.group(2)));
                var10.setString(3, "RequiredValueTable.lua");
                var10.addBatch();
              }

              if (var12 == 0) {
                throw new IllegalStateException("Missing critical curve");
              }

              var10.executeBatch();
            }
          }

          var4.execute("INSERT INTO stage_combat_power_import_state VALUES('native0057F970-v1')");
          var3.commit();
        } catch (Exception var21) {
          var3.rollback();
          throw var21;
        }
      }
    } catch (Exception var24) {
      throw new IllegalStateException("Import native combat power curve failed", var24);
    }
  }
}
