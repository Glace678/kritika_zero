/*
 * 【模块职责】装载 NPC 生命公式、种族和默认状态。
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
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class NpcVitalMigration {
  private NpcVitalMigration() {}

  public static void apply(Database inputDatabase, String applyKey) {
    Path path =
        (applyKey != null && !applyKey.isBlank()
                ? Path.of(applyKey)
                : inputDatabase.file().getParent().resolve("../../Resource"))
            .toAbsolutePath()
            .normalize();

    try (Connection connection = inputDatabase.open();
        Statement statement = connection.createStatement(); ) {
      connection.setAutoCommit(false);

      try {
        prepareVitalTables(statement);
        try (ResultSet rows =
            statement.executeQuery("SELECT 1 FROM npc_vital_import WHERE source='npc-life-v1'")) {
          if (rows.next()) {
            connection.commit();
            return;
          }
        }

        importNativeHpCurves(connection, path);
        LinkedHashMap orderedLookup = new LinkedHashMap();

        try (ResultSet currentRows =
            statement.executeQuery(
                "SELECT Id,src_file FROM Npc WHERE COALESCE(_parent_type,'')='' ORDER BY row_id")) {
          while (currentRows.next()) {
            orderedLookup.putIfAbsent(currentRows.getString(1), currentRows.getString(2));
          }
        }

        importVitalDefinitionsAndRaces(connection, orderedLookup, path, statement);
        connection.commit();
      } catch (Exception failure) {
        connection.rollback();
        throw failure;
      }
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Import NPC life definitions failed", currentFailure);
    }
  }

  private static void importVitalDefinitionsAndRaces(
      Connection connection, LinkedHashMap orderedLookup, Path path, Statement statement)
      throws Exception {
    try (PreparedStatement insertNpcVitalDefault =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO npc_vital_default VALUES(?,?,?,?,?,?)")) {
      for (String text :
          (java.lang.Iterable<String>)
              (java.lang.Iterable<?>) (new LinkedHashSet(orderedLookup.values()))) {
        Path currentPath = path.resolve("Common/Database").resolve(text).normalize();
        if (!currentPath.startsWith(path.resolve("Common/Database"))) {
          throw new IllegalArgumentException("NPC source escapes database root");
        }

        NodeList nodeList = QuestRulesDao.document(currentPath).getElementsByTagName("item");

        for (int index = 0; index < nodeList.getLength(); index++) {
          Element element = (Element) nodeList.item(index);
          if (!("Apple::Sdb::Npc".equals(element.getAttribute("type")))) {
            continue;
          }

          QuestRulesDao.Value currentValue = QuestRulesDao.read(element);
          String localValue = currentValue.value("Id");
          if (text.equals(orderedLookup.get(localValue))) {
            Map lookup = currentValue.child("DefaultStatus").pairs();
            Map currentLookup = currentValue.child("AbsoulteStatusValue").pairs();
            Map localLookup = currentValue.child("IncreaseStatusRate").pairs();
            insertNpcVitalDefault.setString(1, localValue);
            nullable(insertNpcVitalDefault, 2, (String) lookup.get("Destructibleobject_hp"));
            nullable(insertNpcVitalDefault, 3, (String) currentLookup.get("MaxHp"));
            insertNpcVitalDefault.setDouble(4, number((String) localLookup.get("MaxHp"), 1.0));
            insertNpcVitalDefault.setInt(
                5, "true".equalsIgnoreCase((String) lookup.get("HasLittleHp")) ? 1 : 0);
            insertNpcVitalDefault.setString(6, text);
            insertNpcVitalDefault.addBatch();
          }
        }
      }

      insertNpcVitalDefault.executeBatch();
    }

    LinkedHashMap currentOrderedLookup = new LinkedHashMap();

    try (ResultSet localRows =
        statement.executeQuery("SELECT Id,src_file FROM RaceInfo ORDER BY row_id")) {
      while (localRows.next()) {
        currentOrderedLookup.putIfAbsent(localRows.getString(1), localRows.getString(2));
      }
    }

    try (PreparedStatement insertNpcVitalRace =
        connection.prepareStatement("INSERT OR IGNORE INTO npc_vital_race VALUES(?,?)")) {
      for (String currentText :
          (java.lang.Iterable<String>)
              (java.lang.Iterable<?>) (new LinkedHashSet(currentOrderedLookup.values()))) {
        NodeList currentNodeList =
            QuestRulesDao.document(path.resolve("Common/Database").resolve(currentText))
                .getElementsByTagName("item");

        for (int currentIndex = 0; currentIndex < currentNodeList.getLength(); currentIndex++) {
          QuestRulesDao.Value value2 =
              QuestRulesDao.read((Element) currentNodeList.item(currentIndex));
          String value3 = value2.value("Id");
          if (currentText.equals(currentOrderedLookup.get(value3))) {
            insertNpcVitalRace.setString(1, value3);
            insertNpcVitalRace.setDouble(
                2, number(value2.child("StatusIncreaseRate").pairs().get("MaxHp"), 1.0));
            insertNpcVitalRace.addBatch();
          }
        }
      }

      insertNpcVitalRace.executeBatch();
    }

    statement.execute("INSERT INTO npc_vital_import VALUES('npc-life-v1')");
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
    int currentNumber = 0;

    try (PreparedStatement insertNpcVitalLevel =
        connection.prepareStatement("INSERT OR IGNORE INTO npc_vital_level VALUES(?,?,?)")) {
      while (matcher.find()) {
        insertNpcVitalLevel.setInt(1, Integer.parseInt(matcher.group(1)));
        insertNpcVitalLevel.setString(2, matcher.group(2));
        insertNpcVitalLevel.setDouble(3, Double.parseDouble(matcher.group(3)));
        insertNpcVitalLevel.addBatch();
        currentNumber++;
      }

      insertNpcVitalLevel.executeBatch();
    }

    if (currentNumber == 0) {
      throw new IllegalStateException("Missing native NPC HP curve");
    }

    Matcher currentMatcher =
        Pattern.compile("NpcStatus\\[\"MaxHp\"\\]\\[\"([^\"]+)\"\\]\\s*=\\s*([0-9.eE+-]+)\\s*;")
            .matcher(currentRead);

    try (PreparedStatement insertNpcVitalClass =
        connection.prepareStatement("INSERT OR IGNORE INTO npc_vital_class VALUES(?,?)")) {
      while (currentMatcher.find()) {
        insertNpcVitalClass.setString(1, currentMatcher.group(1));
        insertNpcVitalClass.setDouble(2, Double.parseDouble(currentMatcher.group(2)));
        insertNpcVitalClass.addBatch();
      }

      insertNpcVitalClass.executeBatch();
    }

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
  }
}
