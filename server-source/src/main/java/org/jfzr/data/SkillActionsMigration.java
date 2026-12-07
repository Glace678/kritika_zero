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
          var2.execute("CREATE TABLE IF NOT EXISTS character_skill_reset_mark(character_id INTEGER PRIMARY KEY,last_id INTEGER NOT NULL)");
          var2.execute("CREATE TRIGGER IF NOT EXISTS skill_reset_on_promotion AFTER INSERT ON character_class_change BEGIN INSERT INTO character_skill_reset_mark SELECT NEW.character_id,coalesce(max(id),0) FROM character_skill_spending WHERE character_id=NEW.character_id ON CONFLICT(character_id) DO UPDATE SET last_id=excluded.last_id; END");
          var2.execute("INSERT OR IGNORE INTO character_skill_reset_mark SELECT h.character_id,coalesce(max(s.id),0) FROM character_class_change h LEFT JOIN character_skill_spending s ON s.character_id=h.character_id AND s.created_at<=h.created_at GROUP BY h.character_id");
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
