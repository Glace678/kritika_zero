/* 【模块职责】装载 NPC 生命公式、种族和默认状态。
 * 【上游入口与下游输出】GameplayMigration 从 NPC 索引及 Common 下原表导入 npc_vital_default 和生命曲线。
 * 【线程模型与不变量】在一事务写规则和 npc-life-v1 标记，解析拒绝越界源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】反测恶意相对路径和缺文件，不能将默认 HP 当某次实体的血量。
 */

package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.TransactionRollback;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class NpcVitalMigration {
  private NpcVitalMigration() {}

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
      throw new IllegalStateException("Import NPC life definitions failed", failure);
    }
  }

  private static void importIfNeeded(Connection connection, Statement statement, Path root)
      throws Exception {
    if (NpcImportSchema.VITAL.inspect(statement) == NpcImportSchema.State.READY) {
      return;
    }
    prepareVitalTables(statement);
    importNativeHpCurves(connection, root);
    Path catalog = root.resolve("Common/Database");
    var npcFiles = NpcDefinitionSources.firstFiles(statement, NpcDefinitionSources.ROOT_NPCS);
    importNpcDefaults(connection, catalog, npcFiles);
    var raceFiles = NpcDefinitionSources.firstFiles(statement, NpcDefinitionSources.RACES);
    importRaces(connection, catalog, raceFiles);
    statement.executeUpdate("INSERT OR IGNORE INTO npc_vital_import VALUES('npc-life-v1')");
    if (NpcImportSchema.VITAL.inspect(statement) != NpcImportSchema.State.READY) {
      throw new SQLException("NPC vital import marker was not saved");
    }
  }

  private static void importNpcDefaults(Connection connection, Path root, Map<String, String> files)
      throws Exception {
    var expected = new HashSet<String>();
    try (var insert = connection.prepareStatement(
        "INSERT OR IGNORE INTO npc_vital_default VALUES(?,?,?,?,?,?)")) {
      for (String source : new LinkedHashSet<>(files.values())) {
        Path path = root.resolve(source).normalize();
        if (!path.startsWith(root)) {
          throw new IllegalArgumentException("NPC source escapes database root");
        }
        addNpcDefaults(insert, path, source, files, expected);
      }
      insert.executeBatch();
    }
    requireKeys(connection, "SELECT npc_id FROM npc_vital_default", expected);
  }

  private static void addNpcDefaults(PreparedStatement insert, Path path, String source,
      Map<String, String> files, Set<String> expected) throws Exception {
    NodeList items = QuestRulesDao.document(path).getElementsByTagName("item");
    for (int index = 0; index < items.getLength(); index++) {
      Element item = (Element) items.item(index);
      if (!"Apple::Sdb::Npc".equals(item.getAttribute("type"))) {
        continue;
      }
      var npc = QuestRulesDao.read(item);
      String id = npc.value("Id");
      if (!source.equals(files.get(id))) {
        continue;
      }
      expected.add(id);
      var defaults = npc.child("DefaultStatus").pairs();
      var absolute = npc.child("AbsoulteStatusValue").pairs();
      var growth = npc.child("IncreaseStatusRate").pairs();
      insert.setString(1, id);
      nullable(insert, 2, defaults.get("Destructibleobject_hp"));
      nullable(insert, 3, absolute.get("MaxHp"));
      insert.setDouble(4, number(growth.get("MaxHp"), 1.0));
      insert.setInt(5, "true".equalsIgnoreCase(defaults.get("HasLittleHp")) ? 1 : 0);
      insert.setString(6, source);
      insert.addBatch();
    }
  }

  private static void importRaces(Connection connection, Path root, Map<String, String> files)
      throws Exception {
    var expected = new HashSet<String>();
    try (var insert = connection.prepareStatement(
        "INSERT OR IGNORE INTO npc_vital_race VALUES(?,?)")) {
      for (String source : new LinkedHashSet<>(files.values())) {
        addRaces(insert, root.resolve(source), source, files, expected);
      }
      insert.executeBatch();
    }
    requireKeys(connection, "SELECT race_id FROM npc_vital_race", expected);
  }

  private static void addRaces(PreparedStatement insert, Path path, String source,
      Map<String, String> files, Set<String> expected) throws Exception {
    NodeList items = QuestRulesDao.document(path).getElementsByTagName("item");
    for (int index = 0; index < items.getLength(); index++) {
      var race = QuestRulesDao.read((Element) items.item(index));
      String id = race.value("Id");
      if (!source.equals(files.get(id))) {
        continue;
      }
      expected.add(id);
      insert.setString(1, id);
      insert.setDouble(2, number(race.child("StatusIncreaseRate").pairs().get("MaxHp"), 1.0));
      insert.addBatch();
    }
  }

  private static void nullable(PreparedStatement statement, int nullableIndex, String nullableKey)
      throws Exception {
    if (nullableKey != null && !nullableKey.isBlank()) {
      statement.setDouble(nullableIndex, number(nullableKey, 0.0));
    } else {
      statement.setNull(nullableIndex, 7);
    }
  }

  private static double number(String numberKey, double amount) {
    return numberKey != null && !numberKey.isBlank()
        ? Double.parseDouble(numberKey.trim().replaceAll("[fFdD]$", ""))
        : amount;
  }

  private static String read(Path path) throws Exception {
    byte[] allBytes = Files.readAllBytes(path);
    return new String(
        allBytes,
        allBytes.length > 1 && allBytes[0] == -1 && allBytes[1] == -2
            ? StandardCharsets.UTF_16LE
            : StandardCharsets.UTF_8);
  }

  private static void prepareVitalTables(Statement statement) throws Exception {
    statement.execute("CREATE TABLE IF NOT EXISTS npc_vital_import(source TEXT PRIMARY KEY)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS npc_vital_level(level INTEGER NOT NULL,kind TEXT NOT"
            + " NULL,value REAL NOT NULL,PRIMARY KEY(level,kind))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS npc_vital_class(class_type TEXT PRIMARY KEY,rate REAL NOT"
            + " NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS npc_vital_default(npc_id TEXT PRIMARY KEY,hit_counter"
            + " REAL,absolute_hp REAL,hp_rate REAL NOT NULL,little_hp INTEGER NOT NULL,source"
            + " TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS npc_vital_race(race_id TEXT PRIMARY KEY,hp_rate REAL NOT"
            + " NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS npc_vital_policy(key TEXT PRIMARY KEY,value REAL NOT"
            + " NULL)");
  }

  private static void importNativeHpCurves(Connection connection, Path path) throws Exception {
    String currentRead = read(path.resolve("Common/Script/Formula/NpcStatus.lua"));
    Matcher matcher =
        Pattern.compile(
                ("NpcStatus\\[\"MaxHp\"\\]\\[(\\d+)\\]\\.(Basis|EliteRate|NamedRate|Champ"
                    + "ionRate|BossRate)\\s*=\\s*([0-9.eE+-]+)\\s*;"))
            .matcher(currentRead);
    importHpLevels(connection, matcher);
    importClassRates(connection, currentRead);
    importLittleHpPolicy(connection, path);
  }

  private record HpKey(int level, String kind) {}

  private static void importHpLevels(Connection connection, Matcher matcher) throws Exception {
    var expected = new HashSet<HpKey>();

    try (PreparedStatement insertNpcVitalLevel =
        connection.prepareStatement("INSERT OR IGNORE INTO npc_vital_level VALUES(?,?,?)")) {
      while (matcher.find()) {
        var key = new HpKey(Integer.parseInt(matcher.group(1)), matcher.group(2));
        expected.add(key);
        insertNpcVitalLevel.setInt(1, key.level());
        insertNpcVitalLevel.setString(2, key.kind());
        insertNpcVitalLevel.setDouble(3, Double.parseDouble(matcher.group(3)));
        insertNpcVitalLevel.addBatch();

      }

      insertNpcVitalLevel.executeBatch();
    }

    if (expected.isEmpty()) {
      throw new IllegalStateException("Missing native NPC HP curve");
    }
    try (var query = connection.createStatement();
        var rows = query.executeQuery("SELECT level,kind FROM npc_vital_level")) {
      while (rows.next()) {
        expected.remove(new HpKey(rows.getInt(1), rows.getString(2)));
      }
    }
    if (!expected.isEmpty()) {
      throw new SQLException("Missing authored NPC HP curve: " + expected.iterator().next());
    }
  }

  private static void importClassRates(Connection connection, String currentRead) throws Exception {
    Matcher currentMatcher =
        Pattern.compile("NpcStatus\\[\"MaxHp\"\\]\\[\"([^\"]+)\"\\]\\s*=\\s*([0-9.eE+-]+)\\s*;")
            .matcher(currentRead);

    var expected = new HashSet<String>();
    try (PreparedStatement insertNpcVitalClass =
        connection.prepareStatement("INSERT OR IGNORE INTO npc_vital_class VALUES(?,?)")) {
      while (currentMatcher.find()) {
        String name = currentMatcher.group(1);
        expected.add(name);
        insertNpcVitalClass.setString(1, name);
        insertNpcVitalClass.setDouble(2, Double.parseDouble(currentMatcher.group(2)));
        insertNpcVitalClass.addBatch();
      }

      insertNpcVitalClass.executeBatch();
    }
    requireKeys(connection, "SELECT class_type FROM npc_vital_class", expected);
  }

  private static void importLittleHpPolicy(Connection connection, Path path) throws Exception {
    Matcher localMatcher =
        Pattern.compile("actor:SetMaxHp\\(\\s*stat\\s*\\*\\s*([0-9.eE+-]+)\\s*\\)")
            .matcher(read(path.resolve("Common/Script/Formula/UpdateStatus.lua")));
    if (!localMatcher.find()) {
      throw new IllegalStateException("Missing HasLittleHp multiplier");
    }

    try (PreparedStatement insertNpcVitalPolicy =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO npc_vital_policy VALUES('little_hp_rate',?)")) {
      insertNpcVitalPolicy.setDouble(1, Double.parseDouble(localMatcher.group(1)));
      insertNpcVitalPolicy.executeUpdate();
    }
    requireKeys(connection, "SELECT key FROM npc_vital_policy", new HashSet<>(Set.of("little_hp_rate")));
  }

  // An existing local rule can be customized; the authored key cannot be missing.
  private static void requireKeys(Connection connection, String select, Set<String> expected)
      throws SQLException {
    try (var query = connection.createStatement(); var rows = query.executeQuery(select)) {
      while (rows.next()) {
        expected.remove(rows.getString(1));
      }
    }
    if (!expected.isEmpty()) {
      throw new SQLException("Missing authored NPC vital key: " + expected.iterator().next());
    }
  }
}
