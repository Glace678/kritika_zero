/*
 * 【模块职责】启动时导入消耗品和礼包规则，并处理已有明确确认的旧称号修复单。
 * 【上游入口与下游输出】GameplayMigration 读取 GeneralInfo_CN.xml、物品与礼包目录，并处理现存确认记录。
 * 【线程模型与不变量】结构、导入标记和已确认修复在同一事务；账号角色、原物品和两行相邻确认缺一不写。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只用合成日志和空库测不相邻、无确认或重复事件；禁止在真实存档运行。
 */
package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class ConsumableMigration {
  private ConsumableMigration() {}

  static boolean adjacentEvidence(Path logs, String filename, String first, String next)
      throws Exception {
    if (filename == null || filename.isBlank() || first == null || next == null) {
      return false;
    }

    Path name;
    try {
      name = Path.of(filename);
    } catch (java.nio.file.InvalidPathException ignored) {
      return false;
    }
    if (name.isAbsolute()
        || name.getNameCount() != 1
        || filename.contains("/")
        || filename.contains("\\")) {
      return false;
    }

    Path root = logs.toRealPath();
    Path file = root.resolve(name).normalize();
    if (!root.equals(file.getParent())
        || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }

    try (var reader =
        new java.io.BufferedReader(
            new java.io.InputStreamReader(
                Files.newInputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS),
                StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (first.equals(line)) {
          return next.equals(reader.readLine());
        }
      }

      return false;
    }
  }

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
            ConsumableMigration.class.getResourceAsStream("/consumable_defaults.sql"); ) {
      if (input == null) {
        throw new IllegalStateException("Missing consumable schema");
      }

      connection.setAutoCommit(false);

      try {
        for (String text :
            Database.splitStatements(new String(input.readAllBytes(), StandardCharsets.UTF_8))) {
          statement.execute(text);
        }

        loadPackageOpenLimit(connection, path);
        boolean enabled;
        try (ResultSet rows =
            statement.executeQuery(
                "SELECT 1 FROM gameplay_import_state WHERE source='consumable-rules-v1'")) {
          enabled = rows.next();
        }

        if (!enabled) {
          importCanonicalConsumables(connection, statement, path);
        }

        applyConfirmedTitleRepairs(inputDatabase, connection);

        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Migrate consumable rules failed", currentFailure);
    }
  }

  private static void loadPackageOpenLimit(Connection connection, Path path) throws Exception {
    Document document = QuestRulesDao.document(path.resolve("GeneralInfo_CN.xml"));
    NodeList nodeList = document.getElementsByTagName("MaxOpenItemPackageStackCount");
    if (nodeList.getLength() > 0) {
      try (PreparedStatement insertGameplaySetting =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO gameplay_setting"
                  + " VALUES('consumable.max_package_open',?,'GeneralInfo_CN.xml')")) {
        insertGameplaySetting.setString(1, ((Element) nodeList.item(0)).getAttribute("value"));
        insertGameplaySetting.executeUpdate();
      }
    }
  }

  private static void importCanonicalConsumables(
      Connection connection, Statement statement, Path path) throws Exception {
    for (String key : List.of("ItemInfo", "ItemPackageInfo")) {
      importConsumableKind(connection, statement, path, key);
    }

    statement.execute(
        "INSERT INTO gameplay_import_state VALUES('consumable-rules-v1','Canonical complete"
            + " UsableInfo and ItemPackageInfo trees')");
  }

  private static void importConsumableKind(
      Connection connection, Statement statement, Path path, String key) throws Exception {
    LinkedHashMap orderedLookup = new LinkedHashMap();
    String currentText = key.equals("ItemInfo") ? " AND UsableInfo_UseEffect IS NOT NULL" : "";

    try (ResultSet currentRows =
        statement.executeQuery(
            "SELECT Id,src_file FROM "
                + key
                + " WHERE Id<>''"
                + currentText
                + " ORDER BY row_id")) {
      while (currentRows.next()) {
        orderedLookup.putIfAbsent(currentRows.getString(1), currentRows.getString(2));
      }
    }

    LinkedHashSet members = new LinkedHashSet(orderedLookup.values());
    String localText =
        key.equals("ItemInfo") ? "consumable_item_definition" : "consumable_package_definition";

    try (PreparedStatement currentStatement =
        connection.prepareStatement("INSERT OR IGNORE INTO " + localText + " VALUES(?,?,?)")) {
      for (String text2 : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (members)) {
        batchConsumableSource(currentStatement, orderedLookup, path, key, text2);
      }

      currentStatement.executeBatch();
    }
  }

  private static void batchConsumableSource(
      PreparedStatement currentStatement,
      LinkedHashMap orderedLookup,
      Path path,
      String key,
      String text2)
      throws Exception {
    Path currentPath = path.resolve(text2).normalize();
    if (!currentPath.startsWith(path)) {
      throw new IllegalArgumentException("Item source escapes database root");
    }

    byte[] allBytes = Files.readAllBytes(currentPath);
    boolean currentEnabled =
        allBytes.length > 1 && (allBytes[0] & 255) == 255 && (allBytes[1] & 255) == 254;
    String text3 =
        new String(allBytes, currentEnabled ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_8);
    if (text3.startsWith("\ufeff")) {
      text3 = text3.substring(1);
    }

    NodeList currentNodeList = QuestRulesDao.documentText(text3).getElementsByTagName("item");

    for (int index = 0; index < currentNodeList.getLength(); index++) {
      Element element = (Element) currentNodeList.item(index);
      String attribute = element.getAttribute("type");
      if (!(attribute.equals(
          key.equals("ItemInfo") ? "Apple::ItemInfo" : "Apple::Sdb::ItemPackageInfo"))) {
        continue;
      }

      QuestRulesDao.Value currentValue = QuestRulesDao.read(element);
      String localValue = currentValue.value("Id");
      if (text2.equals(orderedLookup.get(localValue))
          && (!key.equals("ItemInfo") || !currentValue.child("UsableInfo").empty())) {
        currentStatement.setString(1, localValue);
        currentStatement.setString(2, QuestRulesDao.xml(element));
        currentStatement.setString(3, text2);
        currentStatement.addBatch();
      }
    }
  }

  private static void applyConfirmedTitleRepairs(Database inputDatabase, Connection connection)
      throws Exception {
    try (Statement localStatement = connection.createStatement();
        ResultSet localRows =
            localStatement.executeQuery(
                "SELECT r.*,proof.completion_line FROM consumable_repair_request r JOIN"
                    + " consumable_repair_confirmation proof ON proof.repair_id=r.repair_id"
                    + " LEFT JOIN consumable_repair_event e ON e.repair_id=r.repair_id WHERE"
                    + " e.repair_id IS NULL"); ) {
      while (localRows.next()) {
        processTitleRepairRow(inputDatabase, connection, localRows);
      }
    }
  }

  private static void processTitleRepairRow(
      Database inputDatabase, Connection connection, ResultSet localRows) throws Exception {
    Path localPath = inputDatabase.file().getParent().resolve("../logs").normalize();
    String evidenceLine = localRows.getString("evidence_line");
    String completionLine = localRows.getString("completion_line");
    if (!Files.isDirectory(localPath)
        || !adjacentEvidence(
            localPath, localRows.getString("log_file"), evidenceLine, completionLine)) {
      return;
    }
    long identifier;
    try (PreparedStatement findGameCharacter =
        connection.prepareStatement(
            "SELECT ch.id FROM game_character ch JOIN account a ON a.id=ch.account_id"
                + " WHERE a.login=? AND ch.name=? AND NOT EXISTS(SELECT 1 FROM"
                + " character_inventory WHERE id=?)")) {
      findGameCharacter.setString(1, localRows.getString("account_login"));
      findGameCharacter.setString(2, localRows.getString("character_name"));
      findGameCharacter.setLong(3, localRows.getLong("inventory_id"));

      label462:
      try (ResultSet rows2 = findGameCharacter.executeQuery()) {
        if (rows2.next()) {
          identifier = rows2.getLong(1);
          break label462;
        }
        return;
      }
    }

    applyRecoveredTitle(connection, localRows, identifier, evidenceLine, completionLine);
  }

  private static void applyRecoveredTitle(
      Connection connection,
      ResultSet localRows,
      long identifier,
      String evidenceLine,
      String completionLine)
      throws Exception {
    String text4;
    try (PreparedStatement findConsumableItemDefinition =
        connection.prepareStatement(
            "SELECT definition_xml FROM consumable_item_definition WHERE item_id=?")) {
      findConsumableItemDefinition.setString(1, localRows.getString("item_id"));

      label438:
      try (ResultSet rows3 = findConsumableItemDefinition.executeQuery()) {
        if (rows3.next()) {
          QuestRulesDao.Value value2 = QuestRulesDao.parse(rows3.getString(1)).child("UsableInfo");
          if (value2.value("UseEffect").equals("ACTIVE_TITLE")) {
            text4 = value2.child("Params").pairs().get("TitleId");
            break label438;
          }
        }
        return;
      }
    }

    if (text4 == null) {
      return;
    }
    try (PreparedStatement findQuestTitleDefinition =
        connection.prepareStatement("SELECT 1 FROM quest_title_definition WHERE title_id=?")) {
      findQuestTitleDefinition.setString(1, text4);

      label412:
      try (ResultSet rows4 = findQuestTitleDefinition.executeQuery()) {
        if (rows4.next()) {
          break label412;
        }
        return;
      }
    }

    try (PreparedStatement insertCharacterQuestTitle =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO"
                + " character_quest_title(character_id,title_id,source_quest)"
                + " VALUES(?,?,?)")) {
      insertCharacterQuestTitle.setLong(1, identifier);
      insertCharacterQuestTitle.setString(2, text4);
      insertCharacterQuestTitle.setString(3, "repair:" + localRows.getString("repair_id"));
      insertCharacterQuestTitle.executeUpdate();
    }

    try (PreparedStatement insertConsumableRepairEvent =
        connection.prepareStatement(
            "INSERT INTO"
                + " consumable_repair_event(repair_id,character_id,title_id,evidence_sha256)"
                + " VALUES(?,?,?,?)")) {
      insertConsumableRepairEvent.setString(1, localRows.getString("repair_id"));
      insertConsumableRepairEvent.setLong(2, identifier);
      insertConsumableRepairEvent.setString(3, text4);
      insertConsumableRepairEvent.setString(
          4,
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(
                          (evidenceLine + "\n" + completionLine)
                              .getBytes(StandardCharsets.UTF_8))));
      insertConsumableRepairEvent.executeUpdate();
    }
  }
}
