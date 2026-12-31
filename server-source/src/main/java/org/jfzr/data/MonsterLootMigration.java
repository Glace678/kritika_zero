/* 【模块职责】初始化怪物掉落规则及其依赖定义。
 * 【上游入口与下游输出】GameplayMigration 从 DropRuleInfos.xml、规范 NPC 定义和金币公式生成 monster_loot 系列表。
 * 【线程模型与不变量】静态规则与 enabled-cn-v1 来源标记同事务；已有标记不重扫。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用空库与缺掉落资源验证，与死亡实际发放分开。
 */

package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.TransactionRollback;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

public final class MonsterLootMigration {
  private MonsterLootMigration() {}

  public static void apply(Database database, String applyKey) {
    Path root = applyKey != null && !applyKey.isBlank()
        ? Path.of(applyKey) : database.file().getParent().resolve("../../Resource");
    try (Connection connection = database.open(); Statement statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        importIfNeeded(connection, statement, root.toAbsolutePath().normalize());
        connection.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Migrate CN monster loot failed", failure);
    }
  }

  private static void importIfNeeded(Connection connection, Statement statement, Path root)
      throws Exception {
    var state = NpcImportSchema.LOOT.inspect(statement);
    if (state == NpcImportSchema.State.READY) {
      ensureRuntimeLootSchema(statement);
      return;
    }
    if (state == NpcImportSchema.State.NEEDS_RUNTIME_TABLES) {
      prepareRuntimeTables(statement);
      return;
    }
    prepareMonsterLootTables(statement);
    prepareRuntimeTables(statement);
    Path catalog = root.resolve("Common/Database");
    importCnDropRules(connection, catalog);
    importCanonicalLootNpcs(connection, statement, catalog);
    importNativeMonsterGoldRates(connection, root);
    importMonsterRanks(connection, catalog);
    statement.executeUpdate("INSERT OR IGNORE INTO monster_loot_import VALUES('enabled-cn-v1')");
    if (NpcImportSchema.LOOT.inspect(statement) != NpcImportSchema.State.READY) {
      throw new SQLException("Static monster loot import marker was not saved");
    }
  }

  private static void prepareMonsterLootTables(Statement statement) throws Exception {
    statement.execute("CREATE TABLE IF NOT EXISTS monster_loot_import(source TEXT PRIMARY KEY)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_loot_rule(rule_id TEXT NOT NULL,difficulty TEXT NOT"
            + " NULL,rank TEXT NOT NULL,definition_xml TEXT NOT NULL,source TEXT NOT"
            + " NULL,PRIMARY KEY(rule_id,difficulty,rank))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_loot_npc(npc_id TEXT PRIMARY KEY,definition_xml"
            + " TEXT NOT NULL,source TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY"
            + " KEY,definition_xml TEXT NOT NULL,source TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_loot_gold(key TEXT PRIMARY KEY,value REAL NOT"
            + " NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_loot_rank(rank TEXT PRIMARY KEY,wire_rank INTEGER"
            + " NOT NULL,drop_count INTEGER NOT NULL)");
  }

  private static void prepareRuntimeTables(Statement statement) throws Exception {
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_loot_death(character_id INTEGER NOT NULL,run_id"
            + " TEXT NOT NULL,sector_id TEXT NOT NULL,npc_serial INTEGER NOT NULL,npc_id TEXT"
            + " NOT NULL,PRIMARY KEY(character_id,run_id,sector_id,npc_serial))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_ground_loot(id INTEGER PRIMARY KEY"
            + " AUTOINCREMENT,character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT"
            + " NOT NULL,npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial"
            + " INTEGER,item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT"
            + " NULL,grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT"
            + " NULL,z REAL NOT NULL,npc_rank INTEGER NOT NULL,state TEXT NOT NULL DEFAULT"
            + " 'GROUND',inventory_id INTEGER,created_at TEXT NOT NULL DEFAULT"
            + " CURRENT_TIMESTAMP,UNIQUE(character_id,run_id,sector_id,npc_serial,ordinal),"
            + "UNIQUE(character_id,run_id,run_serial))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_ground_status(loot_id INTEGER NOT NULL REFERENCES"
            + " monster_ground_loot(id) ON DELETE CASCADE,status_key TEXT NOT NULL,value REAL NOT"
            + " NULL,source TEXT NOT NULL DEFAULT 'monster-loot',PRIMARY KEY(loot_id,status_key))");
    ensureRuntimeLootSchema(statement);
  }

  static void ensureRuntimeLootSchema(Statement statement) throws SQLException {
    var groundCols = tableColumns(statement, "monster_ground_loot");
    if (groundCols.isEmpty()) {
      return;
    }
    if (!groundCols.contains("run_serial")) {
      statement.execute("ALTER TABLE monster_ground_loot ADD COLUMN run_serial INTEGER");
    }
    if (groundCols.contains("character_id") && groundCols.contains("run_id")) {
      backfillRunSerials(statement);
      statement.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS idx_monster_ground_loot_run_serial"
              + " ON monster_ground_loot(character_id,run_id,run_serial)");
      statement.execute(
          "CREATE INDEX IF NOT EXISTS idx_monster_ground_loot_char_run"
              + " ON monster_ground_loot(character_id,run_id)");
    }
    var deathCols = tableColumns(statement, "monster_loot_death");
    if (deathCols.contains("character_id") && deathCols.contains("run_id")) {
      statement.execute(
          "CREATE INDEX IF NOT EXISTS idx_monster_loot_death_char_run"
              + " ON monster_loot_death(character_id,run_id)");
    }
    var statusCols = tableColumns(statement, "monster_ground_status");
    if (!statusCols.isEmpty() && !statusCols.contains("source")) {
      statement.execute(
          "ALTER TABLE monster_ground_status ADD COLUMN source TEXT NOT NULL DEFAULT 'monster-loot'");
    }
  }

  private static Set<String> tableColumns(Statement statement, String table) throws SQLException {
    var cols = new HashSet<String>();
    try (var rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rows.next()) {
        cols.add(rows.getString("name"));
      }
    }
    return cols;
  }

  private static void backfillRunSerials(Statement statement) throws SQLException {
    var maxByRun = new java.util.HashMap<String, Integer>();
    try (var rows = statement.executeQuery(
        "SELECT character_id,run_id,COALESCE(MAX(run_serial),0)"
            + " FROM monster_ground_loot GROUP BY character_id,run_id")) {
      while (rows.next()) {
        maxByRun.put(rows.getLong(1) + "\0" + rows.getString(2), rows.getInt(3));
      }
    }
    var pending = new java.util.ArrayList<long[]>();
    var keys = new java.util.ArrayList<String>();
    try (var rows = statement.executeQuery(
        "SELECT id,character_id,run_id FROM monster_ground_loot"
            + " WHERE run_serial IS NULL ORDER BY character_id,run_id,id")) {
      while (rows.next()) {
        pending.add(new long[] {rows.getLong(1)});
        keys.add(rows.getLong(2) + "\0" + rows.getString(3));
      }
    }
    if (pending.isEmpty()) {
      return;
    }
    try (var update = statement.getConnection().prepareStatement(
        "UPDATE monster_ground_loot SET run_serial=? WHERE id=?")) {
      for (int i = 0; i < pending.size(); i++) {
        int next = maxByRun.merge(keys.get(i), 1, Integer::sum);
        update.setInt(1, next);
        update.setLong(2, pending.get(i)[0]);
        update.addBatch();
      }
      update.executeBatch();
    }
  }

  private static void importCnDropRules(Connection connection, Path localPath) throws Exception {
    Node node =
        QuestRulesDao.document(localPath.resolve("DropRuleInfos.xml"))
            .getElementsByTagName("ItemDropRuleInfos")
            .item(0);

    var expected = new HashSet<RuleKey>();
    try (PreparedStatement insertMonsterLootRule =
        connection.prepareStatement("INSERT OR IGNORE INTO monster_loot_rule VALUES(?,?,?,?,?)")) {
      for (Node currentNode = node.getFirstChild();
          currentNode != null;
          currentNode = currentNode.getNextSibling()) {
        if (!(currentNode instanceof Element element)) {
          continue;
        }

        String currentKey = element.getAttribute("value").replace("/Database/", "");
        if (currentKey.isBlank()) {
          continue;
        }

        if (currentKey.contains("_KR") || currentKey.equals("Item/DropRules.xml")) {
          throw new IllegalStateException(
              "CN drop manifest includes a foreign or obsolete rule source");
        }

        Path path2 = localPath.resolve(currentKey).normalize();
        if (!path2.startsWith(localPath)) {
          throw new IllegalArgumentException("Drop path escapes database root");
        }

        RuleSubtrees.read(path2, rule ->
            expected.add(batchCnDropRule(insertMonsterLootRule, rule, currentKey)));
      }
      insertMonsterLootRule.executeBatch();
    }
    requireRuleKeys(connection, expected);
  }

  private record RuleKey(String name, String difficulty, String rank) {}

  private static RuleKey batchCnDropRule(PreparedStatement insert, Element element, String source)
      throws Exception {
    QuestRulesDao.Value value = QuestRulesDao.read(element);
    var key = new RuleKey(value.value("DropRuleName"), value.value("Difficulty"), value.value("Rank"));
    insert.setString(1, key.name());
    insert.setString(2, key.difficulty());
    insert.setString(3, key.rank());
    insert.setString(4, QuestRulesDao.xml(element));
    insert.setString(5, source);
    insert.addBatch();
    return key;
  }

  private static void requireRuleKeys(Connection connection, Set<RuleKey> expected) throws SQLException {
    try (var query = connection.createStatement();
        var rows = query.executeQuery("SELECT rule_id,difficulty,rank FROM monster_loot_rule")) {
      while (rows.next()) {
        expected.remove(new RuleKey(rows.getString(1), rows.getString(2), rows.getString(3)));
      }
    }
    if (!expected.isEmpty()) {
      throw new SQLException("Missing authored monster loot rule: " + expected.iterator().next());
    }
  }

  private static void importCanonicalLootNpcs(
      Connection connection, Statement statement, Path catalog) throws Exception {
    var drops = NpcDefinitionSources.firstFiles(statement, NpcDefinitionSources.DROP_NPCS);
    try (var insert = connection.prepareStatement(
        "INSERT OR IGNORE INTO monster_loot_npc VALUES(?,?,?)")) {
      var expected = addCanonicalRows(insert, catalog, drops, "Apple::Sdb::NpcDropInfo");
      requireKeys(connection, "SELECT npc_id FROM monster_loot_npc", expected);
    }
    var definitions = NpcDefinitionSources.firstFiles(statement, NpcDefinitionSources.ROOT_NPCS);
    try (var insert = connection.prepareStatement(
        "INSERT OR IGNORE INTO monster_loot_npc_definition VALUES(?,?,?)")) {
      var expected = addCanonicalRows(insert, catalog, definitions, "Apple::Sdb::Npc");
      requireKeys(connection, "SELECT npc_id FROM monster_loot_npc_definition", expected);
    }
  }

  private static Set<String> addCanonicalRows(PreparedStatement insert, Path catalog,
      Map<String, String> files, String expectedType) throws Exception {
    var expected = new HashSet<String>();
    for (String source : new LinkedHashSet<>(files.values())) {
      NodeList items = QuestRulesDao.document(catalog.resolve(source)).getElementsByTagName("item");
      addSourceRows(insert, items, files, source, expectedType, expected);
    }
    insert.executeBatch();
    return expected;
  }

  private static void addSourceRows(PreparedStatement insert, NodeList items,
      Map<String, String> files, String source, String expectedType, Set<String> expected) throws Exception {
    for (int index = 0; index < items.getLength(); index++) {
      Element item = (Element) items.item(index);
      if (!expectedType.equals(item.getAttribute("type"))) {
        continue;
      }
      String id = QuestRulesDao.read(item).value("Id");
      if (!source.equals(files.get(id))) {
        continue;
      }
      expected.add(id);
      insert.setString(1, id);
      insert.setString(2, QuestRulesDao.xml(item));
      insert.setString(3, source);
      insert.addBatch();
    }
  }

  private static void importNativeMonsterGoldRates(Connection connection, Path currentPath)
      throws Exception {
    byte[] allBytes =
        Files.readAllBytes(currentPath.resolve("Common/Script/Formula/NpcStatus.lua"));
    String localText =
        new String(
            allBytes,
            allBytes.length > 1 && allBytes[0] == -1 && allBytes[1] == -2
                ? StandardCharsets.UTF_16LE
                : StandardCharsets.ISO_8859_1);
    Matcher matcher =
        Pattern.compile(
                ("NpcStatus\\[\"Gold\"\\](?:\\.(Basis|Increment|EliteRate|NamedRate|Champ"
                    + "ionRate|BossRate)|\\[\"([^\"]+)\"\\])\\s*=\\s*([0-9.eE+-]+)\\s*;"))
            .matcher(localText);

    var expected = new HashSet<String>();
    try (PreparedStatement insertMonsterLootGold =
        connection.prepareStatement("INSERT OR IGNORE INTO monster_loot_gold VALUES(?,?)")) {
      while (matcher.find()) {
        String key = matcher.group(1) == null ? matcher.group(2) : matcher.group(1);
        expected.add(key);
        insertMonsterLootGold.setString(1, key);
        insertMonsterLootGold.setDouble(2, Double.parseDouble(matcher.group(3)));
        insertMonsterLootGold.addBatch();
      }

      insertMonsterLootGold.executeBatch();
    }
    requireKeys(connection, "SELECT key FROM monster_loot_gold", expected);
  }

  private static void importMonsterRanks(Connection connection, Path localPath) throws Exception {
    NodeList nodeList2 =
        QuestRulesDao.document(localPath.resolve("Rank/Ranks.xml")).getElementsByTagName("item");
    int number = 0;
    var expected = new HashSet<String>();

    try (PreparedStatement insertMonsterLootRank =
        connection.prepareStatement("INSERT OR IGNORE INTO monster_loot_rank VALUES(?,?,?)")) {
      for (int index2 = 0; index2 < nodeList2.getLength(); index2++) {
        Element element3 = (Element) nodeList2.item(index2);
        if (element3.getAttribute("type").equals("Apple::Sdb::Rank")) {
          QuestRulesDao.Value value3 = QuestRulesDao.read(element3);
          String id = value3.value("Id");
          expected.add(id);
          insertMonsterLootRank.setString(1, id);
          insertMonsterLootRank.setInt(2, number++);
          insertMonsterLootRank.setInt(3, (int) value3.number("ItemDropCount", 1L));
          insertMonsterLootRank.addBatch();
        }
      }

      insertMonsterLootRank.executeBatch();
    }
    requireKeys(connection, "SELECT rank FROM monster_loot_rank", expected);
  }

  // Existing values intentionally survive INSERT OR IGNORE; every authored key must still exist.
  private static void requireKeys(Connection connection, String select, Set<String> expected)
      throws SQLException {
    try (var query = connection.createStatement(); var rows = query.executeQuery(select)) {
      while (rows.next()) {
        expected.remove(rows.getString(1));
      }
    }
    if (!expected.isEmpty()) {
      throw new SQLException("Missing authored monster loot key: " + expected.iterator().next());
    }
  }
}
