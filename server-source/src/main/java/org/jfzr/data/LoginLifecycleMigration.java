package org.jfzr.data;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;

public final class LoginLifecycleMigration {
  private LoginLifecycleMigration() {
  }

  public static void apply(Database var0) {
    try {
      try (
        Connection var1 = var0.open();
        Statement var2 = var1.createStatement();
      ) {
        var1.setAutoCommit(false);
        var2.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_inventory_group(tab_index INTEGER PRIMARY KEY,slot_count INTEGER NOT NULL CHECK(slot_count>0),source TEXT NOT NULL)"
        );

        try (PreparedStatement var3 = var1.prepareStatement("INSERT OR IGNORE INTO role_protocol_inventory_group VALUES(?,?,?)")) {
          int[] var4 = new int[]{64, 64, 64, 64, 320, 64, 128, 64, 64, 64, 64, 64, 64};

          for (int var5 = 0; var5 < var4.length; var5++) {
            var3.setInt(1, var5);
            var3.setInt(2, var4[var5]);
            var3.setString(3, "04CE official create reply: 13 physical inventory containers; expansion remains DynamicInfo.InventoryExpandLevel");
            var3.addBatch();
          }

          var3.executeBatch();
        }

        var2.execute("CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY,wire_value INTEGER NOT NULL UNIQUE,source TEXT NOT NULL)");

        try (PreparedStatement var15 = var1.prepareStatement("INSERT OR IGNORE INTO vip_scene_step_enum VALUES(?,?,?)")) {
          String[] var16 = new String[]{"BRONZE", "SILVER", "GOLD", "DIAMOND", "MASTER", "BARON"};

          for (int var17 = 0; var17 < var16.length; var17++) {
            var15.setString(1, var16[var17]);
            var15.setInt(2, var17);
            var15.setString(3, "native 0089D4B0 enum table 02D13D20; official memory snapshot confirms six enum entries 0..5");
            var15.addBatch();
          }

          var15.executeBatch();
        }

        var1.commit();
      }
    } catch (Exception var14) {
      throw new IllegalStateException("Login lifecycle migration failed", var14);
    }
  }
}
