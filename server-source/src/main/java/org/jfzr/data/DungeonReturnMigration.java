package org.jfzr.data;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;

public final class DungeonReturnMigration {
  private DungeonReturnMigration() {}

  public static void apply(Database database) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        HashSet members = new HashSet();

        try (ResultSet rows =
            statement.executeQuery("PRAGMA table_info(character_dungeon_entry)")) {
          while (rows.next()) {
            members.add(rows.getString("name"));
          }
        }

        if (members.isEmpty()) {
          throw new IllegalStateException(
              "Dungeon-entry schema must exist before return-point migration");
        }

        for (String text :
            List.of("origin_sector TEXT", "origin_x REAL", "origin_y REAL", "origin_z REAL")) {
          if (!members.contains(text.split(" ")[0])) {
            statement.execute("ALTER TABLE character_dungeon_entry ADD COLUMN " + text);
          }
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate dungeon return coordinates failed", currentFailure);
    }
  }
}
