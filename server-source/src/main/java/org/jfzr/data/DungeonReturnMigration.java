package org.jfzr.data;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;

public final class DungeonReturnMigration {
  private DungeonReturnMigration() {
  }

  public static void apply(Database var0) {
    try {
      try (
        Connection var1 = var0.open();
        Statement var2 = var1.createStatement();
      ) {
        var1.setAutoCommit(false);

        try {
          HashSet var3 = new HashSet();

          try (ResultSet var4 = var2.executeQuery("PRAGMA table_info(character_dungeon_entry)")) {
            while (var4.next()) {
              var3.add(var4.getString("name"));
            }
          }

          if (var3.isEmpty()) {
            throw new IllegalStateException("Dungeon-entry schema must exist before return-point migration");
          }

          for (String var5 : List.of("origin_sector TEXT", "origin_x REAL", "origin_y REAL", "origin_z REAL")) {
            if (!var3.contains(var5.split(" ")[0])) {
              var2.execute("ALTER TABLE character_dungeon_entry ADD COLUMN " + var5);
            }
          }

          var1.commit();
        } catch (Exception var11) {
          var1.rollback();
          throw var11;
        }
      }
    } catch (Exception var14) {
      throw new IllegalStateException("Migrate dungeon return coordinates failed", var14);
    }
  }
}
