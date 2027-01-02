/* 【模块职责】启动时导入消耗品和礼包规则，并处理已有明确确认的旧称号修复单。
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
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import org.jfzr.data.dao.QuestRulesDao;
import javax.xml.parsers.SAXParser;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.w3c.dom.Node;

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

      MigrationTransaction.run(connection, () -> {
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
      });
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
    var text = new ConsumableSourceText();
    SAXParser checker = QuestRulesDao.secureXmlScanner();
    for (String key : List.of("ItemInfo", "ItemPackageInfo")) {
      importConsumableKind(connection, statement, path, key, checker, text);
    }

    QuestCatalogMigration.mark(connection, "consumable-rules-v1",
        "Canonical complete UsableInfo and ItemPackageInfo trees");
  }

  private record Definition(String xml, String source) {}

  private static void importConsumableKind(
      Connection connection, Statement statement, Path directory, String kind, SAXParser checker,
      ConsumableSourceText text) throws Exception {
    boolean ordinaryItem = kind.equals("ItemInfo");
    var sources = sourceFiles(statement, kind, ordinaryItem);
    String destination = ordinaryItem ? "consumable_item_definition" : "consumable_package_definition";
    String key = ordinaryItem ? "item_id" : "package_id";
    Set<String> existing = existingDefinitions(statement, destination, key);
    Set<String> missingFiles = new HashSet<>();
    sources.forEach((id, file) -> {
      if (!existing.contains(id)) {
        missingFiles.add(file);
      }
    });
    var pending = new LinkedHashMap<String, Definition>();
    var serializer = new QuestRulesDao.XmlWriter();
    for (String file : new LinkedHashSet<>(sources.values())) {
      try (var reader = text.characters(Files.readAllBytes(sourcePath(directory, file)))) {
        var source = new InputSource(reader);
        if (missingFiles.contains(file)) {
          Document document = QuestRulesDao.document(source);
          collectConsumableSource(sources, document, ordinaryItem, file, existing, pending, serializer);
        } else {
          // Even a fully installed catalog must parse to its last tag before the import is recorded.
          checker.parse(source, new DefaultHandler());
        }
      }
    }
    if (!pending.isEmpty()) {
      insertDefinitions(connection, destination, pending);
      verifyDefinitions(statement, destination, key, pending);
    }
  }

  private static Map<String, String> sourceFiles(Statement statement, String kind, boolean ordinary)
      throws SQLException {
    var sources = new LinkedHashMap<String, String>();
    String filter = ordinary ? " AND UsableInfo_UseEffect IS NOT NULL" : "";
    try (ResultSet rows = statement.executeQuery(
        "SELECT Id,src_file FROM " + kind + " WHERE Id<>''" + filter + " ORDER BY row_id")) {
      while (rows.next()) {
        sources.putIfAbsent(rows.getString(1), rows.getString(2));
      }
    }
    return sources;
  }

  private static Set<String> existingDefinitions(Statement statement, String table, String key)
      throws SQLException {
    var ids = new HashSet<String>();
    try (var rows = statement.executeQuery("SELECT " + key + " FROM " + table)) {
      while (rows.next()) {
        ids.add(rows.getString(1));
      }
    }
    return ids;
  }

  private static void collectConsumableSource(Map<String, String> sources, Document source,
      boolean ordinaryItem, String file, Set<String> existing, Map<String, Definition> pending,
      QuestRulesDao.XmlWriter serializer) throws Exception {
    NodeList items = source.getElementsByTagName("item");
    String type = ordinaryItem ? "Apple::ItemInfo" : "Apple::Sdb::ItemPackageInfo";
    int count = items.getLength();
    for (int index = 0; index < count; index++) {
      Element item = (Element) items.item(index);
      if (!type.equals(item.getAttribute("type"))) {
        continue;
      }
      Element idNode = child(item, "Id");
      String id = idNode == null ? "" : idNode.getAttribute("value");
      if (!file.equals(sources.get(id)) || ordinaryItem && !hasUsableInfo(item)
          || existing.contains(id) || pending.containsKey(id)) {
        continue;
      }
      pending.put(id, new Definition(serializer.write(item), file));
    }
  }

  private static void insertDefinitions(Connection connection, String table, Map<String, Definition> pending)
      throws SQLException {
    try (var insert = connection.prepareStatement("INSERT OR IGNORE INTO " + table + " VALUES(?,?,?)")) {
      for (var entry : pending.entrySet()) {
        insert.setString(1, entry.getKey());
        insert.setString(2, entry.getValue().xml());
        insert.setString(3, entry.getValue().source());
        insert.addBatch();
      }
      insert.executeBatch();
    }
  }

  private static void verifyDefinitions(Statement statement, String table, String key,
      Map<String, Definition> pending) throws SQLException {
    var remaining = new HashSet<>(pending.keySet());
    try (var rows = statement.executeQuery("SELECT " + key + ",definition_xml,source FROM " + table)) {
      while (rows.next()) {
        String id = rows.getString(1);
        Definition expected = pending.get(id);
        if (expected != null && expected.xml().equals(rows.getString(2))
            && expected.source().equals(rows.getString(3))) {
          remaining.remove(id);
        }
      }
    }
    if (!remaining.isEmpty()) {
      throw new SQLException("Missing or rewritten consumable definitions: " + table
          + " (" + remaining.size() + ")");
    }
  }

  private static Path sourcePath(Path directory, String file) {
    Path source = directory.resolve(file).normalize();
    if (!source.startsWith(directory)) {
      throw new IllegalArgumentException("Item source escapes database root");
    }
    return source;
  }

  private static Element child(Element element, String name) {
    for (Node node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element child && name.equals(child.getTagName())) {
        return child;
      }
    }
    return null;
  }

  private static boolean hasUsableInfo(Element item) {
    Element info = child(item, "UsableInfo");
    if (info == null) {
      return false;
    }
    if (!info.getAttribute("value").isBlank()) {
      return true;
    }
    for (Node node = info.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element) {
        return true;
      }
    }
    return false;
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

      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          return;
        }
        identifier = rows.getLong(1);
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
    String title = titleForConsumable(connection, localRows.getString("item_id"));
    if (title == null || !titleExists(connection, title)) {
      return;
    }
    grantRecoveredTitle(connection, localRows.getString("repair_id"), identifier, title);
    recordTitleRecovery(connection, localRows.getString("repair_id"), identifier, title,
        evidenceLine, completionLine);
  }

  private static String titleForConsumable(Connection connection, String item) throws Exception {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT definition_xml FROM consumable_item_definition WHERE item_id=?")) {
      query.setString(1, item);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        QuestRulesDao.Value usable = QuestRulesDao.parse(rows.getString(1)).child("UsableInfo");
        return usable.value("UseEffect").equals("ACTIVE_TITLE")
            ? usable.child("Params").pairs().get("TitleId") : null;
      }
    }
  }

  private static boolean titleExists(Connection connection, String title) throws Exception {
    try (PreparedStatement query = connection.prepareStatement(
        "SELECT 1 FROM quest_title_definition WHERE title_id=?")) {
      query.setString(1, title);
      try (ResultSet rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void grantRecoveredTitle(Connection connection, String repair,
      long identifier, String title) throws Exception {
    try (PreparedStatement insertCharacterQuestTitle =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO"
                + " character_quest_title(character_id,title_id,source_quest)"
                + " VALUES(?,?,?)")) {
      insertCharacterQuestTitle.setLong(1, identifier);
      insertCharacterQuestTitle.setString(2, title);
      insertCharacterQuestTitle.setString(3, "repair:" + repair);
      insertCharacterQuestTitle.executeUpdate();
    }

  }

  private static void recordTitleRecovery(Connection connection, String repair,
      long identifier, String title, String evidenceLine, String completionLine) throws Exception {
    try (PreparedStatement insertConsumableRepairEvent =
        connection.prepareStatement(
            "INSERT INTO"
                + " consumable_repair_event(repair_id,character_id,title_id,evidence_sha256)"
                + " VALUES(?,?,?,?)")) {
      insertConsumableRepairEvent.setString(1, repair);
      insertConsumableRepairEvent.setLong(2, identifier);
      insertConsumableRepairEvent.setString(3, title);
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
