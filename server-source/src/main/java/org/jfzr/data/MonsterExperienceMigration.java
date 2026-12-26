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
import java.sql.SQLException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.protocol.SdbSectorReader;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public final class MonsterExperienceMigration {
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
    if (state == NpcImportSchema.State.READY) {
      return;
    }
    createDeathLedger(statement);
    if (state == NpcImportSchema.State.NEEDS_RUNTIME_TABLES) {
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
            + " KEY(character_id,run_id,stage_id,sector_id,npc_serial))");
  }

  private static void importNpcExperience(Connection connection, Statement statement, Path path)
      throws Exception {
    String npcStatus = readNpcStatus(path.resolve("Common/Script/Formula/NpcStatus.lua"));
    Matcher matcher =
        Pattern.compile("(?m)^\\s*NpcStatus\\[\"Exp\"\\]\\[(\\d+)\\]\\s*=\\s*(\\d+)\\s*;")
            .matcher(npcStatus);
    int number = 0;

    try (PreparedStatement insertMonsterExpCurve =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO monster_exp_curve"
                + " VALUES(?,?,'NpcStatus.lua/Exp[level]')")) {
      while (matcher.find()) {
        insertMonsterExpCurve.setInt(1, Integer.parseInt(matcher.group(1)));
        insertMonsterExpCurve.setLong(2, Long.parseLong(matcher.group(2)));
        insertMonsterExpCurve.addBatch();
        number++;
      }

      insertMonsterExpCurve.executeBatch();
    }

    if (number == 0) {
      throw new IllegalStateException("Missing NPC experience level table");
    }

    importNpcRankAndClassRates(connection, npcStatus);
    statement.execute(
        "INSERT OR IGNORE INTO monster_exp_multiplier"
            + " VALUES('RANK','NORMAL',1,'UpdateStatus.lua/GetNpcStatus normal-rank identity"
            + " multiplier')");
  }

  private static void importStageExperienceAdjustments(
      Connection connection, Statement statement, Path path) throws Exception {
    NodeList nodeList =
        QuestRulesDao.document(path.resolve("Common/Database/GeneralInfo_CN.xml"))
            .getElementsByTagName("GeneralInfo");
    if (nodeList.getLength() != 1) {
      throw new IllegalStateException("Missing China GeneralInfo");
    }

    QuestRulesDao.Value currentValue = QuestRulesDao.read((Element) nodeList.item(0));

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

        insertMonsterExpLevelDiff.setInt(1, (int) amounts[0]);
        insertMonsterExpLevelDiff.setInt(2, (int) amounts[1]);
        insertMonsterExpLevelDiff.setDouble(3, Double.parseDouble(localValue.value("Slope")));
        insertMonsterExpLevelDiff.setDouble(4, Double.parseDouble(localValue.value("Intercept")));
        insertMonsterExpLevelDiff.addBatch();
      }

      insertMonsterExpLevelDiff.executeBatch();
    }

    importExperienceBounds(connection, currentValue);
    statement.execute(
        "INSERT OR IGNORE INTO monster_exp_setting"
            + " VALUES('npc_default_give_exp','true','00556A90 GiveExpWhenDie"
            + " default=true')");
    statement.execute(
        "INSERT OR IGNORE INTO monster_exp_setting"
            + " VALUES('stage_default_give_exp','true','0080B560 EnableGiveExpWhenNpcDie"
            + " default=true')");
    statement.execute(
        "INSERT OR IGNORE INTO monster_exp_import(source) VALUES('NpcStatus.lua + GeneralInfo_CN.xml"
            + " v1')");
  }

  private static void importNpcRankAndClassRates(Connection connection, String npcStatus)
      throws Exception {
    Matcher currentMatcher =
        Pattern.compile("(?m)^\\s*NpcStatus\\[\"Exp\"\\]\\[\"([^\"]+)\"\\]\\s*=\\s*([0-9.]+)\\s*;")
            .matcher(npcStatus);

    try (PreparedStatement insertMonsterExpMultiplier =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO monster_exp_multiplier"
                + " VALUES('CLASS',?,?,'NpcStatus.lua/Exp[class]')")) {
      while (currentMatcher.find()) {
        insertMonsterExpMultiplier.setString(1, currentMatcher.group(1));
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
        currentInsertMonsterExpMultiplier.setString(
            1, localMatcher.group(1).toUpperCase(java.util.Locale.ROOT));
        currentInsertMonsterExpMultiplier.setDouble(2, Double.parseDouble(localMatcher.group(2)));
        currentInsertMonsterExpMultiplier.addBatch();
      }

      currentInsertMonsterExpMultiplier.executeBatch();
    }
  }

  private static void importExperienceBounds(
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
  }
}
