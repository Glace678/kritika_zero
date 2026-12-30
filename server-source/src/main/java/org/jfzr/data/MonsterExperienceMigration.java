/* 【模块职责】载入怪物经验曲线、倍率与等级差边界。
 * 【上游入口与下游输出】GameplayMigration 读 NpcStatus.lua 和 GeneralInfo_CN.xml，供 MonsterExperienceDao 查询。
 * 【线程模型与不变量】规则和来源一次提交，死亡登记复合键不等于授权发奖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】验证空曲线、错误区间和重跑，不拿默认经验掩盖缺表。
 */

package org.jfzr.data;

import org.jfzr.data.dao.TransactionRollback;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Set;
import java.sql.SQLException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.protocol.SdbSectorReader;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class MonsterExperienceMigration {
  private static final String DEATH_LEDGER_UNIQUE_INDEX = "idx_monster_exp_death_run_serial";

  private MonsterExperienceMigration() {}

  private static String readNpcStatus(Path file) throws java.io.IOException {
    byte[] bytes = Files.readAllBytes(file);
    if (bytes.length >= 2 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe) {
      return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
    }
    if (bytes.length >= 2 && bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff) {
      return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
    }
    int bom =
        bytes.length >= 3
                && bytes[0] == (byte) 0xef
                && bytes[1] == (byte) 0xbb
                && bytes[2] == (byte) 0xbf
            ? 3
            : 0;
    return new String(bytes, bom, bytes.length - bom, StandardCharsets.ISO_8859_1);
  }

  public static void apply(Database database, String applyKey) {
    Path root = applyKey != null && !applyKey.isBlank()
        ? Path.of(applyKey) : database.file().getParent().resolve("../../Resource");
    try (var connection = database.open(); var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        restoreTables(connection, statement, root.toAbsolutePath().normalize());
        connection.commit();
      } catch (Exception failure) {
        TransactionRollback.connection(connection, failure);
        throw failure;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Import monster experience rules failed", failure);
    }
  }

  private static void restoreTables(Connection connection, Statement statement, Path root)
      throws Exception {
    var state = NpcImportSchema.EXPERIENCE.inspect(statement);
    createDeathLedger(statement);
    if (state == NpcImportSchema.State.READY
        || state == NpcImportSchema.State.NEEDS_RUNTIME_TABLES) {
      return;
    }
    createRuleTables(statement);
    importNpcExperience(connection, statement, root);
    importStageExperienceAdjustments(connection, statement, root);
  }

  private static void createRuleTables(Statement statement) throws SQLException {
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_exp_curve(level INTEGER PRIMARY KEY,base_exp"
            + " INTEGER NOT NULL CHECK(base_exp>=0),source TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_exp_multiplier(kind TEXT NOT NULL,name TEXT NOT"
            + " NULL,multiplier REAL NOT NULL CHECK(multiplier>=0),source TEXT NOT NULL,PRIMARY"
            + " KEY(kind,name))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_exp_level_diff(min_difference INTEGER NOT"
            + " NULL,max_difference INTEGER NOT NULL,slope REAL NOT NULL,intercept REAL NOT"
            + " NULL,source TEXT NOT NULL,PRIMARY KEY(min_difference,max_difference))");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_exp_setting(key TEXT PRIMARY KEY,value TEXT NOT"
            + " NULL,source TEXT NOT NULL)");
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_exp_import(source TEXT PRIMARY KEY,imported_at TEXT"
            + " NOT NULL DEFAULT CURRENT_TIMESTAMP)");
  }

  private static void createDeathLedger(Statement statement) throws SQLException {
    statement.execute(
        "CREATE TABLE IF NOT EXISTS monster_exp_death(character_id INTEGER NOT NULL,run_id TEXT"
            + " NOT NULL,stage_id TEXT NOT NULL,sector_id TEXT NOT NULL,npc_serial INTEGER NOT"
            + " NULL,npc_id TEXT NOT NULL,npc_level INTEGER NOT NULL,amount INTEGER NOT"
            + " NULL,reason TEXT NOT NULL,created_at TEXT NOT NULL DEFAULT"
            + " CURRENT_TIMESTAMP,PRIMARY"
            + " KEY(character_id,run_id,stage_id,npc_serial))");
    if (!hasDeathLedgerUniqueIndex(statement)) {
      statement.executeUpdate(
          "DELETE FROM monster_exp_death WHERE rowid NOT IN ("
              + "SELECT MIN(rowid) FROM monster_exp_death"
              + " GROUP BY character_id,run_id,stage_id,npc_serial)");
      statement.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS " + DEATH_LEDGER_UNIQUE_INDEX
              + " ON monster_exp_death(character_id,run_id,stage_id,npc_serial)");
    }
  }

  private static boolean hasDeathLedgerUniqueIndex(Statement statement) throws SQLException {
    try (var rows =
        statement.executeQuery(
            "SELECT 1 FROM sqlite_schema WHERE type='index' AND name='"
                + DEATH_LEDGER_UNIQUE_INDEX + "'")) {
      return rows.next();
    }
  }

  private static void importNpcExperience(Connection connection, Statement statement, Path path)
      throws Exception {
    String npcStatus = readNpcStatus(path.resolve("Common/Script/Formula/NpcStatus.lua"));
    Matcher matcher =
        Pattern.compile("(?m)^\\s*NpcStatus\\[\"Exp\"\\]\\[(\\d+)\\]\\s*=\\s*(\\d+)\\s*;")
            .matcher(npcStatus);
    var levels = new HashSet<Integer>();

    try (PreparedStatement insertMonsterExpCurve =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO monster_exp_curve"
                + " VALUES(?,?,'NpcStatus.lua/Exp[level]')")) {
      while (matcher.find()) {
        int level = Integer.parseInt(matcher.group(1));
        levels.add(level);
        insertMonsterExpCurve.setInt(1, level);
        insertMonsterExpCurve.setLong(2, Long.parseLong(matcher.group(2)));
        insertMonsterExpCurve.addBatch();

      }

      insertMonsterExpCurve.executeBatch();
    }

    if (levels.isEmpty()) {
      throw new IllegalStateException("Missing NPC experience level table");
    }
    try (var rows = statement.executeQuery("SELECT level FROM monster_exp_curve")) {
      while (rows.next()) {
        levels.remove(rows.getInt(1));
      }
    }
    requirePresent(levels, "experience level");

    var rates = importNpcRankAndClassRates(connection, npcStatus);
    statement.execute(
        "INSERT OR IGNORE INTO monster_exp_multiplier"
            + " VALUES('RANK','NORMAL',1,'UpdateStatus.lua/GetNpcStatus normal-rank identity"
            + " multiplier')");
    rates.add(new RateKey("RANK", "NORMAL"));
    try (var rows = statement.executeQuery("SELECT kind,name FROM monster_exp_multiplier")) {
      while (rows.next()) {
        rates.remove(new RateKey(rows.getString(1), rows.getString(2)));
      }
    }
    requirePresent(rates, "experience multiplier");
  }

  private record RateKey(String kind, String name) {}

  private record DiffRange(int minimum, int maximum) {}

  private static void importStageExperienceAdjustments(
      Connection connection, Statement statement, Path path) throws Exception {
    NodeList nodeList =
        QuestRulesDao.document(path.resolve("Common/Database/GeneralInfo_CN.xml"))
            .getElementsByTagName("GeneralInfo");
    if (nodeList.getLength() != 1) {
      throw new IllegalStateException("Missing China GeneralInfo");
    }

    QuestRulesDao.Value currentValue = QuestRulesDao.read((Element) nodeList.item(0));

    var ranges = new HashSet<DiffRange>();
    try (PreparedStatement insertMonsterExpLevelDiff =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO monster_exp_level_diff"
                + " VALUES(?,?,?,?,'GeneralInfo_CN.xml/StageLevelDiffExpRates')")) {
      for (QuestRulesDao.Value localValue :
          currentValue.child("StageLevelDiffExpRates").children()) {
        double[] amounts = SdbSectorReader.parseVec(localValue.value("LevelDiffRange"));
        if (amounts == null || amounts.length != 2) {
          throw new IllegalStateException("Invalid experience level-difference range");
        }

        var range = new DiffRange((int) amounts[0], (int) amounts[1]);
        ranges.add(range);
        insertMonsterExpLevelDiff.setInt(1, range.minimum());
        insertMonsterExpLevelDiff.setInt(2, range.maximum());
        insertMonsterExpLevelDiff.setDouble(3, Double.parseDouble(localValue.value("Slope")));
        insertMonsterExpLevelDiff.setDouble(4, Double.parseDouble(localValue.value("Intercept")));
        insertMonsterExpLevelDiff.addBatch();
      }

      insertMonsterExpLevelDiff.executeBatch();
    }

    try (var rows = statement.executeQuery("SELECT min_difference,max_difference FROM monster_exp_level_diff")) {
      while (rows.next()) {
        ranges.remove(new DiffRange(rows.getInt(1), rows.getInt(2)));
      }
    }
    requirePresent(ranges, "experience level-difference range");

    var settings = importExperienceBounds(connection, currentValue);
    statement.execute(
        "INSERT OR IGNORE INTO monster_exp_setting"
            + " VALUES('npc_default_give_exp','true','00556A90 GiveExpWhenDie"
            + " default=true')");
    statement.execute(
        "INSERT OR IGNORE INTO monster_exp_setting"
            + " VALUES('stage_default_give_exp','true','0080B560 EnableGiveExpWhenNpcDie"
            + " default=true')");
    settings.add("npc_default_give_exp");
    settings.add("stage_default_give_exp");
    try (var rows = statement.executeQuery("SELECT key FROM monster_exp_setting")) {
      while (rows.next()) {
        settings.remove(rows.getString(1));
      }
    }
    requirePresent(settings, "experience setting");
    statement.executeUpdate(
        "INSERT OR IGNORE INTO monster_exp_import(source) VALUES('NpcStatus.lua + GeneralInfo_CN.xml"
            + " v1')");
    if (NpcImportSchema.EXPERIENCE.inspect(statement) != NpcImportSchema.State.READY) {
      throw new SQLException("Monster experience import marker was not saved");
    }
  }

  private static Set<RateKey> importNpcRankAndClassRates(Connection connection, String npcStatus)
      throws Exception {
    Matcher currentMatcher =
        Pattern.compile("(?m)^\\s*NpcStatus\\[\"Exp\"\\]\\[\"([^\"]+)\"\\]\\s*=\\s*([0-9.]+)\\s*;")
            .matcher(npcStatus);

    var expected = new HashSet<RateKey>();
    try (PreparedStatement insertMonsterExpMultiplier =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO monster_exp_multiplier"
                + " VALUES('CLASS',?,?,'NpcStatus.lua/Exp[class]')")) {
      while (currentMatcher.find()) {
        String name = currentMatcher.group(1);
        expected.add(new RateKey("CLASS", name));
        insertMonsterExpMultiplier.setString(1, name);
        insertMonsterExpMultiplier.setDouble(2, Double.parseDouble(currentMatcher.group(2)));
        insertMonsterExpMultiplier.addBatch();
      }

      insertMonsterExpMultiplier.executeBatch();
    }

    Matcher localMatcher =
        Pattern.compile(
                "(?m)^\\s*NpcStatus\\[\"Exp\"\\]\\.(Elite|Named|Champion|Boss)Rate\\s*=\\s*([0-9.]+)\\s*;")
            .matcher(npcStatus);

    try (PreparedStatement currentInsertMonsterExpMultiplier =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO monster_exp_multiplier"
                + " VALUES('RANK',?,?,'NpcStatus.lua/Exp rank rate')")) {
      while (localMatcher.find()) {
        String name = localMatcher.group(1).toUpperCase(java.util.Locale.ROOT);
        expected.add(new RateKey("RANK", name));
        currentInsertMonsterExpMultiplier.setString(1, name);
        currentInsertMonsterExpMultiplier.setDouble(2, Double.parseDouble(localMatcher.group(2)));
        currentInsertMonsterExpMultiplier.addBatch();
      }

      currentInsertMonsterExpMultiplier.executeBatch();
    }
    return expected;
  }

  private static Set<String> importExperienceBounds(
      Connection connection, QuestRulesDao.Value currentValue) throws Exception {
    double[] currentAmounts =
        SdbSectorReader.parseVec(currentValue.value("StageLevelDiffExpRateLimit"));
    double[] localAmounts = SdbSectorReader.parseVec(currentValue.value("StageLevelDiffExpLimit"));
    if (currentAmounts == null
        || currentAmounts.length != 2
        || localAmounts == null
        || localAmounts.length != 2) {
      throw new IllegalStateException("Missing experience bounds");
    }

    var orderedLookup = new LinkedHashMap<String, String>();
    orderedLookup.put("rate_min", Double.toString(currentAmounts[0]));
    orderedLookup.put("rate_max", Double.toString(currentAmounts[1]));
    orderedLookup.put("grant_min", Long.toString((long) localAmounts[0]));
    orderedLookup.put("grant_max", Long.toString((long) localAmounts[1]));
    orderedLookup.put("dead_player_rate", currentValue.value("DeadPlayerGetExpRate"));

    try (PreparedStatement insertMonsterExpSetting =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO monster_exp_setting VALUES(?,?,'GeneralInfo_CN.xml')")) {
      for (var entry : orderedLookup.entrySet()) {
        insertMonsterExpSetting.setString(1, entry.getKey());
        insertMonsterExpSetting.setString(2, entry.getValue());
        insertMonsterExpSetting.addBatch();
      }

      insertMonsterExpSetting.executeBatch();
    }
    return new HashSet<>(orderedLookup.keySet());
  }

  private static void requirePresent(Set<?> missing, String description) throws SQLException {
    if (!missing.isEmpty()) {
      throw new SQLException("Missing authored " + description + ": " + missing.iterator().next());
    }
  }
}
