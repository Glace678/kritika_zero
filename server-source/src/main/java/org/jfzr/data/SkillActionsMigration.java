package org.jfzr.data;

import java.sql.Connection;
import java.sql.Statement;

public final class SkillActionsMigration {
  private SkillActionsMigration() {
  }

  public static void apply(Database var0) {
    try {
      try (
        Connection var1 = var0.open();
        Statement var2 = var1.createStatement();
      ) {
        var1.setAutoCommit(false);

        try {
          var2.execute(
            "CREATE TABLE IF NOT EXISTS character_item_quick_slot(character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL DEFAULT 0,slot INTEGER NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(character_id,skill_tab,slot))"
          );
          var2.execute(
            "CREATE TABLE IF NOT EXISTS character_quick_slot_state(character_id INTEGER PRIMARY KEY,initialized INTEGER NOT NULL DEFAULT 1,manually_changed INTEGER NOT NULL DEFAULT 0)"
          );
          var2.execute(
            "CREATE TABLE IF NOT EXISTS character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,event_id TEXT NOT NULL,UNIQUE(character_id,skill_id,event_id))"
          );
          var2.execute(
            "CREATE TABLE IF NOT EXISTS character_skill_spending(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,skill_id TEXT NOT NULL,old_level INTEGER NOT NULL,new_level INTEGER NOT NULL,sp_cost INTEGER NOT NULL,created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)"
          );
          var1.commit();
        } catch (Exception var7) {
          var1.rollback();
          throw var7;
        }
      }
    } catch (Exception var10) {
      throw new IllegalStateException("Migrate skill actions failed", var10);
    }
  }
}
