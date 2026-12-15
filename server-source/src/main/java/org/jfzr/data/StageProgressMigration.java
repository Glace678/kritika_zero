/*
 * 【模块职责】建立清关历史结构并导入快捷 NPC 设置。
 * 【上游入口与下游输出】GameplayMigration 读取 GeneralInfo_CN.xml 的中国区快捷服务 NPC，写 gameplay_setting。
 * 【线程模型与不变量】表和规则一次提交，指定资源中定义数量不符则回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证缺定义或重复定义；建表不代表任何角色已通关。
 */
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
  private StageProgressMigration() {}

  public static void apply(Database database, String applyKey) {
    try (Connection connection = database.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        statement.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_stage_clear(character_id INTEGER NOT NULL,run_id"
                + " TEXT NOT NULL,stage_id TEXT NOT NULL,difficulty TEXT NOT NULL,next_difficulty"
                + " TEXT,cleared_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,PRIMARY"
                + " KEY(character_id,run_id))");
        Path path = Path.of(applyKey).resolve("Common/Database/GeneralInfo_CN.xml");
        Document document = QuestRulesDao.document(path);
        NodeList nodeList = document.getElementsByTagName("QuickServiceNpcId");
        if (nodeList.getLength() != 1) {
          throw new IllegalStateException("Expected one Chinese quick-service NPC definition");
        }

        String text = ((Element) nodeList.item(0)).getAttribute("value");

        try (PreparedStatement insertGameplaySetting =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO gameplay_setting(key,value,source)"
                    + " VALUES('stage.quick_service_npc',?,'GeneralInfo_CN.xml/QuickServiceNpcId')")) {
          insertGameplaySetting.setString(1, text);
          insertGameplaySetting.executeUpdate();
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate stage progress failed", currentFailure);
    }
  }
}
