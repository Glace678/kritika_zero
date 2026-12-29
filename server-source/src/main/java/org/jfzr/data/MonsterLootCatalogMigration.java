/* 【模块职责】按中国区活动清单同步类别掉落和归档停用规则。
 * 【上游入口与下游输出】GameplayMigration 通过 DBList.xml 和 NpcDropInfoList 找活动文件。
 * 【线程模型与不变量】归档、受限删除、导入与标记同事务，原 XML 完全匹配才归档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】测非 CN 类别、路径越界与本地改动保留，不进行发奖。
 */

package org.jfzr.data;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.ArrayList;
import java.sql.SQLException;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.TransactionRollback;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public final class MonsterLootCatalogMigration {
  private MonsterLootCatalogMigration() {}

  public static void apply(Database inputDatabase, String applyKey) {
    Path path =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : inputDatabase.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize()
            .resolve("Common/Database");

    try (Connection connection = inputDatabase.open();
        Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);

      try {
        importLootCatalog(connection, statement, path);
        connection.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Import active CN loot catalogs failed", currentFailure);
    }
  }

  private static void importLootCatalog(Connection connection, Statement statement, Path path) throws Exception {
    prepareLootCatalogTables(statement);
    try (var rows = statement.executeQuery(
        "SELECT 1 FROM monster_loot_import WHERE source='active-cn-extra-v2'")) {
      if (rows.next()) {
        return;
      }
    }
    var definitions = QuestRulesDao.read(QuestRulesDao.document(path.resolve("DBList.xml")).getDocumentElement())
        .child("DatabaseList");
    importConfiguredCategories(connection, path, definitions);
    var members = activeLootMembers(path, definitions);
    retireInactiveLootSources(connection, statement, path, members);
    insertActiveNpcLoot(connection, path, members);
    if (statement.executeUpdate("INSERT INTO monster_loot_import VALUES('active-cn-extra-v2')") != 1) {
      throw new SQLException("Active loot import marker was not saved");
    }
  }

  private static Set<String> activeLootMembers(Path root, QuestRulesDao.Value definitions) throws Exception {
    Path catalog = resolve(root, relative(definitions.value("NpcDropInfoListFilePath")));
    Node list = QuestRulesDao.document(catalog).getElementsByTagName("NpcDropInfoList").item(0);
    var members = new LinkedHashSet<String>();
    for (Node node = list.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element) {
        members.add(relative(element.getAttribute("value")));
      }
    }
    return members;
  }

  private static String relative(String relativeKey) {
    if (relativeKey != null && relativeKey.startsWith("/Database/")) {
      return relativeKey.substring("/Database/".length());
    }
    throw new IllegalArgumentException("Invalid active loot source");
  }

  private static Path resolve(Path path, String resolveKey) {
    Path currentPath = path.resolve(resolveKey).normalize();
    if (!currentPath.startsWith(path)) {
      throw new IllegalArgumentException("Loot source escapes database root");
    }
    return currentPath;
  }

  private static void prepareLootCatalogTables(Statement statement) throws Exception {
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_loot_category(category_id TEXT PRIMARY"
            + " KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_loot_npc_retired(npc_id TEXT PRIMARY"
            + " KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL,reason TEXT NOT NULL)");
    boolean enabled = false;

    try (ResultSet rows = statement.executeQuery("PRAGMA table_info(monster_ground_loot)")) {
      while (rows.next()) {
        if (rows.getString("name").equals("enhance_level")) {
          enabled = true;
        }
      }
    }

    if (!enabled) {
      statement.execute(
          "ALTER TABLE monster_ground_loot ADD COLUMN enhance_level INTEGER NOT NULL DEFAULT"
              + " 0");
    }
    MonsterLootMigration.ensureRuntimeLootSchema(statement);
  }

  private static void importConfiguredCategories(
      Connection connection, Path path, QuestRulesDao.Value currentValue) throws Exception {
    String currentRelative = relative(currentValue.value("CategoryDropInfoPath"));
    if (!currentRelative.endsWith("_CN.xml")) {
      throw new IllegalStateException("Category catalog is not the configured CN source");
    }

    try (PreparedStatement insertMonsterLootCategory =
        connection.prepareStatement("INSERT OR IGNORE INTO monster_loot_category VALUES(?,?,?)")) {
      NodeList nodeList =
          QuestRulesDao.document(resolve(path, currentRelative)).getElementsByTagName("item");

      for (int index = 0; index < nodeList.getLength(); index++) {
        Element element = (Element) nodeList.item(index);
        if (element.getAttribute("type").equals("Apple::Sdb::CategoryDropInfo")) {
          insertMonsterLootCategory.setString(1, QuestRulesDao.read(element).value("Id"));
          insertMonsterLootCategory.setString(2, QuestRulesDao.xml(element));
          insertMonsterLootCategory.setString(3, currentRelative);
          insertMonsterLootCategory.addBatch();
        }
      }

      insertMonsterLootCategory.executeBatch();
    }
  }

  private record NpcDefinition(String id, String source, String xml) {}

  private static void retireInactiveLootSources(
      Connection connection, Statement statement, Path path, Set<String> members) throws Exception {
    var inactive = new ArrayList<NpcDefinition>();
    var sources = new LinkedHashSet<String>();
    try (ResultSet rows = statement.executeQuery("SELECT npc_id,source,definition_xml FROM monster_loot_npc")) {
      while (rows.next()) {
        String source = rows.getString(2);
        if (!members.contains(source)) {
          inactive.add(new NpcDefinition(rows.getString(1), source, rows.getString(3)));
          sources.add(source);
        }
      }
    }

    var originals = readRetiredDefinitions(path, sources);
    for (var row : inactive) {
      String original = originals.get(row.source() + "\n" + row.id());
      if (row.xml().equals(original)) {
        archiveOriginal(connection, row);
        removeOriginal(connection, row);
      }
    }
  }

  private static void archiveOriginal(Connection connection, NpcDefinition row) throws SQLException {
    String sql = """
        INSERT OR IGNORE INTO monster_loot_npc_retired
        SELECT npc_id,definition_xml,source,'disabled by active NpcDropInfoList.xml; original unedited import'
        FROM monster_loot_npc WHERE npc_id=? AND source=? AND definition_xml=?
        """;
    try (var archive = connection.prepareStatement(sql)) {
      bindDefinition(archive, row);
      if (archive.executeUpdate() == 1) {
        return;
      }
    }
    // A previously archived identical definition is safe. A conflicting archive cannot justify deletion.
    String existing = "SELECT 1 FROM monster_loot_npc_retired WHERE npc_id=? AND source=? AND definition_xml=?";
    try (var check = connection.prepareStatement(existing)) {
      bindDefinition(check, row);
      try (var match = check.executeQuery()) {
        if (!match.next()) {
          throw new SQLException("Inactive NPC definition was not archived");
        }
      }
    }
  }

  private static void removeOriginal(Connection connection, NpcDefinition row) throws SQLException {
    String sql = "DELETE FROM monster_loot_npc WHERE npc_id=? AND source=? AND definition_xml=?";
    try (var remove = connection.prepareStatement(sql)) {
      bindDefinition(remove, row);
      if (remove.executeUpdate() != 1) {
        throw new SQLException("Archived NPC definition was not retired");
      }
    }
  }

  private static void bindDefinition(PreparedStatement statement, NpcDefinition row) throws SQLException {
    statement.setString(1, row.id());
    statement.setString(2, row.source());
    statement.setString(3, row.xml());
  }

  private static Map<String, String> readRetiredDefinitions(Path path, Set<String> sources)
      throws Exception {
    var lookup = new HashMap<String, String>();
    for (String source : sources) {
      var nodes = QuestRulesDao.document(resolve(path, source)).getElementsByTagName("item");
      for (int index = 0; index < nodes.getLength(); index++) {
        Element item = (Element) nodes.item(index);
        if (item.getAttribute("type").equals("Apple::Sdb::NpcDropInfo")) {
          lookup.put(source + "\n" + QuestRulesDao.read(item).value("Id"), QuestRulesDao.xml(item));
        }
      }
    }
    return lookup;
  }

  private static void insertActiveNpcLoot(Connection connection, Path path, Set<String> members)
      throws Exception {
    try (PreparedStatement insertMonsterLootNpc =
        connection.prepareStatement("INSERT OR IGNORE INTO monster_loot_npc VALUES(?,?,?)")) {
      for (String source : members) {
        addActiveDefinitions(insertMonsterLootNpc, path, source);
      }
      insertMonsterLootNpc.executeBatch();
    }
  }

  private static void addActiveDefinitions(PreparedStatement statement, Path root, String source)
      throws Exception {
    NodeList nodes = QuestRulesDao.document(resolve(root, source)).getElementsByTagName("item");
    for (int index = 0; index < nodes.getLength(); index++) {
      Element item = (Element) nodes.item(index);
      if (!item.getAttribute("type").equals("Apple::Sdb::NpcDropInfo")) {
        continue;
      }
      statement.setString(1, QuestRulesDao.read(item).value("Id"));
      statement.setString(2, QuestRulesDao.xml(item));
      statement.setString(3, source);
      statement.addBatch();
    }
  }
}
