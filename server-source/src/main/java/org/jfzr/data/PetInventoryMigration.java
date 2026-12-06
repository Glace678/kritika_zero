package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

public final class PetInventoryMigration {
  private PetInventoryMigration() {
  }

  public static void apply(Database var0) {
    try {
      try (
        Connection var1 = var0.open();
        Statement var2 = var1.createStatement();
        InputStream var3 = PetInventoryMigration.class.getResourceAsStream("/pet_inventory_defaults.sql");
      ) {
        if (var3 == null) {
          throw new IllegalStateException("Missing pet inventory mapping");
        }

        var1.setAutoCommit(false);

        try {
          for (String var5 : Database.splitStatements(new String(var3.readAllBytes(), StandardCharsets.UTF_8))) {
            var2.execute(var5);
          }

          try (ResultSet var17 = var2.executeQuery("SELECT COUNT(*) FROM inventory_tab_map WHERE code='PET_TAB' AND scope='PET'")) {
            if (!var17.next() || var17.getInt(1) != 1) {
              throw new IllegalStateException("Missing or conflicting pet inventory mapping");
            }
          }

          var1.commit();
        } catch (Exception var12) {
          var1.rollback();
          throw var12;
        }
      }
    } catch (Exception var16) {
      throw new IllegalStateException("Migrate pet inventory mapping failed", var16);
    }
  }
}
