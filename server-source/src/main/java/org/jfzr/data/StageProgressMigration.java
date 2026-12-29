/* 【模块职责】建立清关历史结构并导入快捷 NPC 设置。
 * 【上游入口与下游输出】GameplayMigration 读取 GeneralInfo_CN.xml 的中国区快捷服务 NPC，写 gameplay_setting。
 * 【线程模型与不变量】表和规则一次提交，指定资源中定义数量不符则回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证缺定义或重复定义；建表不代表任何角色已通关。
 */

package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.PreparedStatement;
import java.sql.Statement;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.TransactionRollback;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class StageProgressMigration {
  private static final String QUICK_SERVICE = "stage.quick_service_npc";
  private static final String QUICK_SOURCE = "GeneralInfo_CN.xml/QuickServiceNpcId";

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
        seedQuickService(connection, quickServiceNpc(applyKey));

        connection.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate stage progress failed", currentFailure);
    }
  }

  private static String quickServiceNpc(String resourceRoot) throws Exception {
    Path path = Path.of(resourceRoot).resolve("Common/Database/GeneralInfo_CN.xml");
    Document document = QuestRulesDao.document(path);
    NodeList nodes = document.getElementsByTagName("QuickServiceNpcId");
    if (nodes.getLength() != 1) {
      throw new IllegalStateException("Expected one Chinese quick-service NPC definition");
    }
    String npc = ((Element) nodes.item(0)).getAttribute("value");
    if (npc.isBlank()) {
      throw new IllegalStateException("Empty Chinese quick-service NPC definition");
    }
    return npc;
  }

  private static void seedQuickService(Connection connection, String npc) throws SQLException {
    String select = "SELECT value,source FROM gameplay_setting WHERE key=?";
    try (var query = connection.prepareStatement(select)) {
      query.setString(1, QUICK_SERVICE);
      try (var existing = query.executeQuery()) {
        if (existing.next()) {
          // Local administrators own previously installed settings.
          return;
        }
      }
      try (PreparedStatement insert = connection.prepareStatement(
          "INSERT INTO gameplay_setting(key,value,source) VALUES(?,?,?)")) {
        insert.setString(1, QUICK_SERVICE);
        insert.setString(2, npc);
        insert.setString(3, QUICK_SOURCE);
        if (insert.executeUpdate() != 1) {
          throw new SQLException("Quick-service NPC setting was not recorded");
        }
      }
      try (var receipt = query.executeQuery()) {
        if (!receipt.next() || !npc.equals(receipt.getString(1)) || !QUICK_SOURCE.equals(receipt.getString(2))) {
          throw new SQLException("Quick-service NPC setting differs from the authored definition");
        }
      }
    }
  }

}
