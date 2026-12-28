/* 【模块职责】导入启用 GUIDE 任务。
 * 【上游入口与下游输出】GameplayMigration 读 QuestList.xml 并核对 Quest 索引，写 quest_rule_definition。
 * 【线程模型与不变量】导入和来源标记同事务，空目录报错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测试越界路径、索引缺项和无启用引导。
 */

package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class GuideQuestRulesMigration {
  private static final String IMPORT = "guide-enabled-rules-v1";

  private GuideQuestRulesMigration() {}

  public static void apply(Database inputDatabase, String applyKey) {
    Path currentPath =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : inputDatabase.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize()
            .resolve("Common/Database");

    try (Connection connection = inputDatabase.open()) {
      connection.setAutoCommit(false);

      try {
        if (commitIfGuideSeedExists(connection)) {
          return;
        }

        var orderedLookup = collectEnabledGuides(connection, currentPath);
        if (orderedLookup.isEmpty()) {
          throw new IllegalStateException("No enabled GUIDE definitions found");
        }

        insertEnabledGuideRules(connection, orderedLookup);

        markGuideImported(connection);

        connection.commit();
      } catch (Exception failure) {
        org.jfzr.data.dao.TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Import enabled guide quest rules failed", currentFailure);
    }
  }

  private static void markGuideImported(Connection connection) throws Exception {
    try (var insert = connection.prepareStatement("INSERT INTO gameplay_import_state(source,stamp) VALUES(?,?)")) {
      insert.setString(1, "guide-enabled-rules-v1");
      insert.setString(2, "ISSUE-048: missing GUIDE trees from enabled QuestList sources only");
      if (insert.executeUpdate() != 1) {
        throw new java.sql.SQLException("Guide rule import marker was not saved");
      }
    }
  }

  private static record SourceRule(QuestRulesDao.Value rule, String xml, String path) {}

  private static LinkedHashMap<String, SourceRule> collectEnabledGuides(Connection connection, Path currentPath)
      throws Exception {
    var orderedLookup = new LinkedHashMap<String, SourceRule>();
    NodeList nodeList =
        QuestRulesDao.document(currentPath.resolve("QuestList.xml")).getElementsByTagName("item");

    try (PreparedStatement findQuest =
        connection.prepareStatement(
            "SELECT 1 FROM Quest WHERE Id=? AND src_file=? AND Category='GUIDE' LIMIT 1")) {
      for (int index = 0; index < nodeList.getLength(); index++) {
        String text = ((Element) nodeList.item(index)).getAttribute("value");
        if (!text.isBlank()) {
          collectGuideFile(findQuest, orderedLookup, currentPath, text);
        }
      }
    }

    return orderedLookup;
  }

  private static void insertEnabledGuideRules(Connection connection, LinkedHashMap<String, SourceRule> rules)
      throws Exception {
    String sql = "INSERT INTO quest_rule_definition VALUES(?,?,?,?,?) ON CONFLICT(quest_id) DO NOTHING";
    try (var insert = connection.prepareStatement(sql);
        var existing = connection.prepareStatement("SELECT 1 FROM quest_rule_definition WHERE quest_id=?")) {
      for (var entry : rules.entrySet()) {
        var rule = entry.getValue();
        insert.setString(1, entry.getKey());
        insert.setString(2, "GUIDE");
        insert.setInt(3, (int) rule.rule().number("Level", 1L));
        insert.setString(4, rule.xml());
        insert.setString(5, rule.path());
        if (insert.executeUpdate() == 0 && !alreadyInstalled(existing, entry.getKey())) {
          throw new java.sql.SQLException("Guide rule was not saved: " + entry.getKey());
        }
      }
    }
  }

  private static boolean alreadyInstalled(PreparedStatement query, String quest) throws Exception {
    query.setString(1, quest);
    try (var rows = query.executeQuery()) {
      return rows.next();
    }
  }

  private static void collectGuideFile(
      PreparedStatement findQuest, LinkedHashMap<String, SourceRule> orderedLookup, Path currentPath, String text)
      throws Exception {
    if (!text.startsWith("/Database/")) {
      throw new IllegalArgumentException("Unsupported quest source path: " + text);
    }

    String currentText = text.substring("/Database/".length());
    Path localPath = currentPath.resolve(currentText).normalize();
    if (!localPath.startsWith(currentPath)) {
      throw new IllegalArgumentException("Quest source escapes database root");
    }

    NodeList currentNodeList = QuestRulesDao.document(localPath).getElementsByTagName("item");

    for (int currentIndex = 0; currentIndex < currentNodeList.getLength(); currentIndex++) {
      Element element = (Element) currentNodeList.item(currentIndex);
      if (!"Apple::StaticDatabase::Quest".equals(element.getAttribute("type"))) {
        continue;
      }
      var rule = QuestRulesDao.read(element);
      String id = rule.value("Id");
      if (!"GUIDE".equals(rule.value("Category")) || id.isBlank()) {
        continue;
      }
      validateGuideRow(findQuest, rule, currentText);
      orderedLookup.putIfAbsent(id, new SourceRule(rule, QuestRulesDao.xml(element), currentText));
    }
  }

  private static void validateGuideRow(
      PreparedStatement findQuest, QuestRulesDao.Value currentValue, String currentText)
      throws Exception {
    findQuest.setString(1, currentValue.value("Id"));
    findQuest.setString(2, currentText);

    try (ResultSet currentRows = findQuest.executeQuery()) {
      if (!currentRows.next()) {
        throw new IllegalStateException(
            "Enabled guide is missing its imported Quest record: " + currentValue.value("Id"));
      }
    }
  }

  private static boolean commitIfGuideSeedExists(Connection connection) throws Exception {
    try (PreparedStatement findGameplayImportState =
        connection.prepareStatement("SELECT 1 FROM gameplay_import_state WHERE source=?")) {
      findGameplayImportState.setString(1, "guide-enabled-rules-v1");

      try (ResultSet rows = findGameplayImportState.executeQuery()) {
        if (rows.next()) {
          connection.commit();
          return true;
        }
      }
    }
    return false;
  }
}
