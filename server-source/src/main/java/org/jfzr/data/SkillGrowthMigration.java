package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import org.jfzr.data.dao.SkillGrowthDao;

public final class SkillGrowthMigration {
  private SkillGrowthMigration() {
  }

  public static void apply(Database var0) {
    try {
      try (
        Connection var1 = var0.open();
        Statement var2 = var1.createStatement();
        InputStream var3 = SkillGrowthMigration.class.getResourceAsStream("/skill_growth_defaults.sql");
      ) {
        if (var3 == null) {
          throw new IllegalStateException("Missing automatic skill growth schema");
        }

        var1.setAutoCommit(false);

        try {
          for (String var5 : Database.splitStatements(new String(var3.readAllBytes(), StandardCharsets.UTF_8))) {
            var2.execute(var5);
          }

          ArrayList var18 = new ArrayList();

          try (ResultSet var19 = var2.executeQuery("SELECT id FROM game_character")) {
            while (var19.next()) {
              var18.add(var19.getLong(1));
            }
          }

          for (long var6 : (java.lang.Iterable<Long>)(java.lang.Iterable<?>)(var18)) {
            SkillGrowthDao.synchronize(var1, var6);
          }

          var1.commit();
        } catch (Exception var13) {
          var1.rollback();
          throw var13;
        }
      }
    } catch (Exception var17) {
      throw new IllegalStateException("Migrate automatic skill growth failed", var17);
    }
  }
}
