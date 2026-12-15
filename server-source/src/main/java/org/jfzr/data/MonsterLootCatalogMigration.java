/*
 * 【模块职责】按中国区活动清单同步类别掉落和归档停用规则。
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map.Entry;
import org.jfzr.data.dao.QuestRulesDao;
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
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        prepareLootCatalogTables(statement);
        try (ResultSet currentRows =
            statement.executeQuery(
                "SELECT 1 FROM monster_loot_import WHERE source='active-cn-extra-v2'")) {
          if (currentRows.next()) {
            connection.commit();
            return;
          }
        }

        QuestRulesDao.Value currentValue =
            QuestRulesDao.read(
                    QuestRulesDao.document(path.resolve("DBList.xml")).getDocumentElement())
                .child("DatabaseList");
        importConfiguredCategories(connection, path, currentValue);
        Node node =
            QuestRulesDao.document(
                    resolve(path, relative(currentValue.value("NpcDropInfoListFilePath"))))
                .getElementsByTagName("NpcDropInfoList")
                .item(0);
        LinkedHashSet members = new LinkedHashSet();

        for (Node currentNode = node.getFirstChild();
            currentNode != null;
            currentNode = currentNode.getNextSibling()) {
          if (currentNode instanceof Element currentElement) {
            members.add(relative(currentElement.getAttribute("value")));
          }
        }

        retireInactiveLootSources(connection, statement, path, members);
        insertActiveNpcLoot(connection, path, members);

        statement.execute("INSERT INTO monster_loot_import VALUES('active-cn-extra-v2')");
        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Import active CN loot catalogs failed", currentFailure);
    }
  }

  private static String relative(String relativeKey) {
    if (relativeKey != null && relativeKey.startsWith("/Database/")) {
      return relativeKey.substring("/Database/".length());
    } else {
      throw new IllegalArgumentException("Invalid active loot source");
    }
  }

  private static Path resolve(Path path, String resolveKey) {
    Path currentPath = path.resolve(resolveKey).normalize();
    if (!currentPath.startsWith(path)) {
      throw new IllegalArgumentException("Loot source escapes database root");
    } else {
      return currentPath;
    }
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

  private static void retireInactiveLootSources(
      Connection connection, Statement statement, Path path, LinkedHashSet members)
      throws Exception {
    LinkedHashMap orderedLookup = new LinkedHashMap();

    try (ResultSet localRows =
        statement.executeQuery("SELECT npc_id,source FROM monster_loot_npc")) {
      while (localRows.next()) {
        if (!members.contains(localRows.getString(2))) {
          orderedLookup.put(localRows.getString(1), localRows.getString(2));
        }
      }
    }

    HashMap lookup = readRetiredDefinitions(path, orderedLookup);
    for (Entry entry :
        (java.lang.Iterable<Entry>) (java.lang.Iterable<?>) (orderedLookup.entrySet())) {
      String currentText =
          (String) lookup.get((String) entry.getValue() + "\n" + (String) entry.getKey());
      if (!(currentText != null)) {
        continue;
      }

      try (PreparedStatement insertMonsterLootNpcRetired =
          connection.prepareStatement(
              "INSERT OR IGNORE INTO monster_loot_npc_retired SELECT"
                  + " npc_id,definition_xml,source,'disabled by active NpcDropInfoList.xml;"
                  + " original unedited import' FROM monster_loot_npc WHERE npc_id=? AND"
                  + " source=? AND definition_xml=?")) {
        insertMonsterLootNpcRetired.setString(1, (String) entry.getKey());
        insertMonsterLootNpcRetired.setString(2, (String) entry.getValue());
        insertMonsterLootNpcRetired.setString(3, currentText);
        insertMonsterLootNpcRetired.executeUpdate();
      }

      try (PreparedStatement deleteMonsterLootNpc =
          connection.prepareStatement(
              "DELETE FROM monster_loot_npc WHERE npc_id=? AND source=? AND"
                  + " definition_xml=?")) {
        deleteMonsterLootNpc.setString(1, (String) entry.getKey());
        deleteMonsterLootNpc.setString(2, (String) entry.getValue());
        deleteMonsterLootNpc.setString(3, currentText);
        deleteMonsterLootNpc.executeUpdate();
      }
    }
  }

  private static HashMap readRetiredDefinitions(Path path, LinkedHashMap orderedLookup)
      throws Exception {
    HashMap lookup = new HashMap();

    for (String text :
        (java.lang.Iterable<String>)
            (java.lang.Iterable<?>) (new LinkedHashSet(orderedLookup.values()))) {
      NodeList currentNodeList =
          QuestRulesDao.document(resolve(path, text)).getElementsByTagName("item");

      for (int currentIndex = 0; currentIndex < currentNodeList.getLength(); currentIndex++) {
        Element localElement = (Element) currentNodeList.item(currentIndex);
        if (localElement.getAttribute("type").equals("Apple::Sdb::NpcDropInfo")) {
          lookup.put(
              text + "\n" + QuestRulesDao.read(localElement).value("Id"),
              QuestRulesDao.xml(localElement));
        }
      }
    }

    return lookup;
  }

  private static void insertActiveNpcLoot(Connection connection, Path path, LinkedHashSet members)
      throws Exception {
    try (PreparedStatement insertMonsterLootNpc =
        connection.prepareStatement("INSERT OR IGNORE INTO monster_loot_npc VALUES(?,?,?)")) {
      for (String localText : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (members)) {
        NodeList localNodeList =
            QuestRulesDao.document(resolve(path, localText)).getElementsByTagName("item");

        for (int localIndex = 0; localIndex < localNodeList.getLength(); localIndex++) {
          Element element2 = (Element) localNodeList.item(localIndex);
          if (element2.getAttribute("type").equals("Apple::Sdb::NpcDropInfo")) {
            insertMonsterLootNpc.setString(1, QuestRulesDao.read(element2).value("Id"));
            insertMonsterLootNpc.setString(2, QuestRulesDao.xml(element2));
            insertMonsterLootNpc.setString(3, localText);
            insertMonsterLootNpc.addBatch();
          }
        }
      }

      insertMonsterLootNpc.executeBatch();
    }
  }
}
