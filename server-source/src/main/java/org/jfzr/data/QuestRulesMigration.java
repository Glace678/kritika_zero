package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class QuestRulesMigration {
  private QuestRulesMigration() {}

  public static void apply(Database inputDatabase, String applyKey) {
    Path path =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : inputDatabase.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize()
            .resolve("Common/Database");

    try (Connection connection = inputDatabase.open();
        Statement statement = connection.createStatement();
        InputStream input =
            QuestRulesMigration.class.getResourceAsStream("/quest_runtime_defaults.sql"); ) {
      if (input == null) {
        throw new IllegalStateException("Missing quest runtime schema");
      }

      connection.setAutoCommit(false);

      try {
        for (String text :
            Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
          statement.execute(text);
        }

        if (!imported(connection, "quest-runtime-v1")) {
          importCanonicalRules(path, connection, statement);
          importRewardCurve(path, connection);
          QuestRulesDao.Value value5 =
              QuestRulesDao.read(
                      QuestRulesDao.document(path.resolve("QuestSetting.xml")).getDocumentElement())
                  .child("QuestSettingInfo");

          try (PreparedStatement insertGameplaySetting =
              connection.prepareStatement("INSERT OR IGNORE INTO gameplay_setting VALUES(?,?,?)")) {
            insertGameplaySetting.setString(1, "quest.max_accepted");
            insertGameplaySetting.setString(2, value5.value("MaximumNumberOfAcceptedQuests"));
            insertGameplaySetting.setString(3, "QuestSetting.xml");
            insertGameplaySetting.executeUpdate();
          }

          try (PreparedStatement insertGameplayImportState =
              connection.prepareStatement("INSERT INTO gameplay_import_state VALUES(?,?)")) {
            insertGameplayImportState.setString(1, "quest-runtime-v1");
            insertGameplayImportState.setString(
                2, "QuestList enabled canonical definitions, complete trees");
            insertGameplayImportState.executeUpdate();
          }
        }

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Import complete quest rules failed", currentFailure);
    }
  }

  private static boolean imported(Connection connection, String importedKey) throws Exception {
    boolean currentEnabled;
    try (PreparedStatement findGameplayImportState =
        connection.prepareStatement("SELECT 1 FROM gameplay_import_state WHERE source=?")) {
      findGameplayImportState.setString(1, importedKey);

      try (ResultSet rows = findGameplayImportState.executeQuery()) {
        currentEnabled = rows.next();
      }
    }

    return currentEnabled;
  }

  private static void importCanonicalRules(Path path, Connection connection, Statement statement)
      throws Exception {
    LinkedHashMap orderedLookup = new LinkedHashMap();

    try (ResultSet rows =
        statement.executeQuery(
            "SELECT Id,src_file FROM Quest ORDER BY CASE WHEN src_file='Quest/Quest_CN.xml'"
                + " THEN 0 WHEN src_file='Quest/Quest.xml' THEN 1 ELSE 2 END,row_id")) {
      while (rows.next()) {
        if (rows.getString(1) != null) {
          orderedLookup.putIfAbsent(rows.getString(1), rows.getString(2));
        }
      }
    }

    Document document = QuestRulesDao.document(path.resolve("QuestList.xml"));
    NodeList nodeList = document.getElementsByTagName("item");

    try (PreparedStatement insertQuestRuleDefinition =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO quest_rule_definition VALUES(?,?,?,?,?)")) {
      for (int index = 0; index < nodeList.getLength(); index++) {
        String currentText =
            ((Element) nodeList.item(index)).getAttribute("value").replace("/Database/", "");
        if (!currentText.isBlank()) {
          batchQuestSource(path, currentText, orderedLookup, insertQuestRuleDefinition);
        }
      }

      insertQuestRuleDefinition.executeBatch();
    }
  }

  private static void importRewardCurve(Path path, Connection connection) throws Exception {
    Document localDocument = QuestRulesDao.document(path.resolve("QuestRewardByLevel.xml"));
    Element currentElement = (Element) localDocument.getElementsByTagName("Rewards").item(0);

    try (PreparedStatement insertQuestRewardByLevel =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO quest_reward_by_level VALUES(?,?,?,?)")) {
      for (QuestRulesDao.Value value3 : QuestRulesDao.read(currentElement).children()) {
        QuestRulesDao.Value value4 = value3.child("value");
        insertQuestRewardByLevel.setInt(1, Integer.parseInt(value3.value("key")));
        insertQuestRewardByLevel.setLong(2, value4.number("Exp", 0L));
        insertQuestRewardByLevel.setLong(3, value4.number("Gold", 0L));
        insertQuestRewardByLevel.setString(4, "QuestRewardByLevel.xml");
        insertQuestRewardByLevel.addBatch();
      }

      insertQuestRewardByLevel.executeBatch();
    }
  }

  private static void batchQuestSource(
      Path path,
      String currentText,
      LinkedHashMap orderedLookup,
      PreparedStatement insertQuestRuleDefinition)
      throws Exception {
    Path currentPath = path.resolve(currentText).normalize();
    if (!currentPath.startsWith(path)) {
      throw new IllegalArgumentException("Quest source escapes database root");
    }

    Document currentDocument = QuestRulesDao.document(currentPath);
    NodeList currentNodeList = currentDocument.getElementsByTagName("item");

    for (int currentIndex = 0; currentIndex < currentNodeList.getLength(); currentIndex++) {
      Element element = (Element) currentNodeList.item(currentIndex);
      if (element.getAttribute("type").equals("Apple::StaticDatabase::Quest")) {
        QuestRulesDao.Value currentValue = QuestRulesDao.read(element);
        String localValue = currentValue.value("Id");
        String value2 = currentValue.value("Category");
        if (!localValue.isBlank()
            && !value2.isBlank()
            && currentText.equals(orderedLookup.get(localValue))) {
          insertQuestRuleDefinition.setString(1, localValue);
          insertQuestRuleDefinition.setString(2, value2);
          insertQuestRuleDefinition.setInt(3, (int) currentValue.number("Level", 1L));
          insertQuestRuleDefinition.setString(4, QuestRulesDao.xml(element));
          insertQuestRuleDefinition.setString(5, currentText);
          insertQuestRuleDefinition.addBatch();
        }
      }
    }
  }
}
