package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

public final class PetInventoryMigration {
  private PetInventoryMigration() {}

  public static void apply(Database database) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        InputStream input =
            PetInventoryMigration.class.getResourceAsStream("/pet_inventory_defaults.sql"); ) {
      if (input == null) {
        throw new IllegalStateException("Missing pet inventory mapping");
      }

      connection.setAutoCommit(false);

      try {
        for (String text :
            Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
          statement.execute(text);
        }

        try (ResultSet rows =
            statement.executeQuery(
                "SELECT COUNT(*) FROM inventory_tab_map WHERE code='PET_TAB' AND scope='PET'")) {
          if (!rows.next() || rows.getInt(1) != 1) {
            throw new IllegalStateException("Missing or conflicting pet inventory mapping");
          }
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate pet inventory mapping failed", currentFailure);
    }
  }
}
