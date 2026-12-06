package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class StageProgressMigration {
  private StageProgressMigration() {
  }

  public static void apply(Database var0, String var1) {
    try {
      try (
        Connection var2 = var0.open();
        Statement var3 = var2.createStatement();
      ) {
        var2.setAutoCommit(false);

        try {
          var3.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL,run_id TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,next_difficulty TEXT,cleared_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,run_id))"
          );
          Path var4 = Path.of(var1).resolve("Common/Database/GeneralInfo_CN.xml");
          Document var5 = QuestRulesDao.document(var4);
          NodeList var6 = var5.getElementsByTagName("QuickServiceNpcId");
          if (var6.getLength() != 1) {
            throw new IllegalStateException("Expected one Chinese quick-service NPC definition");
          }

          String var7 = ((Element)var6.item(0)).getAttribute("value");

          try (PreparedStatement var8 = var2.prepareStatement(
              "INSERT OR IGNORE INTO gameplay_setting(key,value,source) VALUES('stage.quick_service_npc',?,'GeneralInfo_CN.xml/QuickServiceNpcId')"
            )) {
            var8.setString(1, var7);
            var8.executeUpdate();
          }

          var2.commit();
        } catch (Exception var15) {
          var2.rollback();
          throw var15;
        }
      }
    } catch (Exception var18) {
      throw new IllegalStateException("Migrate stage progress failed", var18);
    }
  }
}
