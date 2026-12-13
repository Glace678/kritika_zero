package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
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
        connection.rollback();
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

    try (PreparedStatement insertQuestTitleDefinition =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO quest_title_definition"
                + " VALUES(?,?,'Title/TitleInfo_CN.xml')")) {
      for (int index = 0; index < nodeList.getLength(); index++) {
        Element element = (Element) nodeList.item(index);
        if (element.getAttribute("type").equals("Apple::Sdb::TitleInfo")) {
          insertQuestTitleDefinition.setString(1, QuestRulesDao.read(element).value("Id"));
          insertQuestTitleDefinition.setString(2, QuestRulesDao.xml(element));
          insertQuestTitleDefinition.addBatch();
        }
      }

      insertQuestTitleDefinition.executeBatch();
    }

    statement.execute(
        "INSERT INTO gameplay_import_state VALUES('quest-title-v1','Complete CN title"
            + " definition trees for quest rewards')");
  }
}
