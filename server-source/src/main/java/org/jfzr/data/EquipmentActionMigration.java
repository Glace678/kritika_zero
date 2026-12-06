package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;

public final class EquipmentActionMigration {
  private EquipmentActionMigration() {
  }

  public static void apply(Database var0) {
    try {
      try (
        Connection var1 = var0.open();
        Statement var2 = var1.createStatement();
      ) {
        var1.setAutoCommit(false);
        var2.execute(
          "CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT NOT NULL,tab_index INTEGER NOT NULL,slot_index INTEGER NOT NULL,inventory_tab TEXT NOT NULL,enabled INTEGER NOT NULL DEFAULT 0,required_unlock TEXT,UNIQUE(tab_index,slot_index))"
        );

        try {
          var2.execute("ALTER TABLE equipment_slot_map ADD COLUMN required_unlock TEXT");
        } catch (Exception var9) {
        }

        try (InputStream var3 = EquipmentActionMigration.class.getResourceAsStream("/equipment_slot_defaults.sql")) {
          if (var3 == null) {
            throw new IllegalStateException("Missing equipment slot definitions");
          }

          for (String var5 : Database.splitStatements(new String(var3.readAllBytes(), StandardCharsets.UTF_8))) {
            var2.execute(var5);
          }
        }

        var1.commit();
      }
    } catch (Exception var13) {
      throw new IllegalStateException("Equipment slot migration failed", var13);
    }
  }
}
