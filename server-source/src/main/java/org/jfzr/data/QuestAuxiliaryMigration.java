/* 【模块职责】初始化任务附属奖励结构与称号目录。
 * 【上游入口与下游输出】GameplayMigration 应用 quest_auxiliary_defaults.sql，从 TitleInfo_CN.xml 导入 quest_title_definition。
 * 【线程模型与不变量】结构、称号与 quest-title-v1 标记一并提交，异常回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用合成称号 XML 检查缺文件与重复来源，不授予真实称号。
 */

package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class QuestAuxiliaryMigration {
  private QuestAuxiliaryMigration() {}

  public static void apply(Database database, String applyKey) {
    Path path =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : database.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize()
            .resolve("Common/Database");

    try (Connection connection = database.open();
        Statement statement = connection.createStatement();
        InputStream input =
            QuestAuxiliaryMigration.class.getResourceAsStream("/quest_auxiliary_defaults.sql"); ) {
      if (input == null) {
        throw new IllegalStateException("Missing quest auxiliary schema");
      }

      connection.setAutoCommit(false);

      try {
        for (String text :
            Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
          statement.execute(text);
        }

        boolean enabled;
        try (ResultSet rows =
            statement.executeQuery(
                "SELECT 1 FROM gameplay_import_state WHERE source='quest-title-v1'")) {
          enabled = rows.next();
        }

        if (!enabled) {
          importQuestTitleDefinitions(connection, statement, path);
        }

        connection.commit();
      } catch (Exception failure) {
        org.jfzr.data.dao.TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate quest auxiliary rewards failed", currentFailure);
    }
  }

  private static void importQuestTitleDefinitions(
      Connection connection, Statement statement, Path path) throws Exception {
    byte[] allBytes = Files.readAllBytes(path.resolve("Title/TitleInfo_CN.xml"));
    boolean currentEnabled =
        allBytes.length > 1 && (allBytes[0] & 255) == 255 && (allBytes[1] & 255) == 254;
    String currentText =
        new String(allBytes, currentEnabled ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8);
    if (currentText.startsWith("\ufeff")) {
      currentText = currentText.substring(1);
    }

    NodeList nodeList = QuestRulesDao.documentText(currentText).getElementsByTagName("item");
    var expected = new LinkedHashSet<String>();

    try (PreparedStatement insertQuestTitleDefinition =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO quest_title_definition"
                + " VALUES(?,?,'Title/TitleInfo_CN.xml')")) {
      for (int index = 0; index < nodeList.getLength(); index++) {
        Element element = (Element) nodeList.item(index);
        if (element.getAttribute("type").equals("Apple::Sdb::TitleInfo")) {
          String id = QuestRulesDao.read(element).value("Id");
          expected.add(id);
          insertQuestTitleDefinition.setString(1, id);
          insertQuestTitleDefinition.setString(2, QuestRulesDao.xml(element));
          insertQuestTitleDefinition.addBatch();
        }
      }

      insertQuestTitleDefinition.executeBatch();
    }

    try (var rows = statement.executeQuery("SELECT title_id FROM quest_title_definition")) {
      while (rows.next()) {
        expected.remove(rows.getString(1));
      }
    }
    if (!expected.isEmpty()) {
      throw new SQLException("Title definition import incomplete: " + expected.size());
    }
    QuestCatalogMigration.mark(connection, "quest-title-v1",
        "Complete CN title definition trees for quest rewards");
  }
}
