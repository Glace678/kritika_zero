package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import org.jfzr.data.dao.SkillGrowthDao;

public final class SkillGrowthMigration {
  private SkillGrowthMigration() {}

  public static void apply(Database database) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        InputStream input =
            SkillGrowthMigration.class.getResourceAsStream("/skill_growth_defaults.sql"); ) {
      if (input == null) {
        throw new IllegalStateException("Missing automatic skill growth schema");
      }

      connection.setAutoCommit(false);

      try {
        for (String text :
            Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
          statement.execute(text);
        }

        ArrayList entries = new ArrayList();

        try (ResultSet rows = statement.executeQuery("SELECT id FROM game_character")) {
          while (rows.next()) {
            entries.add(rows.getLong(1));
          }
        }

        for (long identifier : (java.lang.Iterable<Long>) (java.lang.Iterable<?>) (entries)) {
          SkillGrowthDao.synchronize(connection, identifier);
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate automatic skill growth failed", currentFailure);
    }
  }
}
