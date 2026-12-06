package org.jfzr.data;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

public final class LauncherMigration {
  private LauncherMigration() {
  }

  public static void apply(Database var0) {
    try {
      try (
        Connection var1 = var0.open();
        Statement var2 = var1.createStatement();
      ) {
        var1.setAutoCommit(false);
        var2.execute("INSERT OR IGNORE INTO gameplay_setting(key,value,source) VALUES('progression.experience_multiplier','3','ISSUE-081 launcher default')");
        add(var1, "base_amount", "INTEGER");
        add(var1, "multiplier", "INTEGER");
        var1.commit();
      }
    } catch (Exception var9) {
      throw new IllegalStateException("Launcher migration failed", var9);
    }
  }

  private static void add(Connection var0, String var1, String var2) throws Exception {
    try (
      Statement var3 = var0.createStatement();
      ResultSet var4 = var3.executeQuery("PRAGMA table_info(character_exp_event)");
    ) {
      while (var4.next()) {
        if (var4.getString("name").equals(var1)) {
          return;
        }
      }
    }

    try (Statement var13 = var0.createStatement()) {
      var13.execute("ALTER TABLE character_exp_event ADD COLUMN " + var1 + " " + var2);
    }
  }
}
