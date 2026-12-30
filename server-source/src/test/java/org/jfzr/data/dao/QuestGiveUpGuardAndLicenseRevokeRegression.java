// 【模块职责】验证 MAIN 与不可重接任务禁弃守卫、放弃事务内通行证精准回收及重接幂等恢复。
// 【上游入口与下游输出】创建隔离临时 SQLite 库调用 QuestRuntimeDao.accept 与 giveUp，不接触玩家存档。
// 【线程模型与不变量】单线程串行执行；禁弃拒绝与删除失败均不破坏活动状态，重接不重复发放一次性奖励。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动放弃守卫或通行证回收逻辑后重跑本类及任务 DAO 回归套件。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.Database;

public final class QuestGiveUpGuardAndLicenseRevokeRegression {
  private static final long OWNER = 101L;
  private static final long OTHER_OWNER = 102L;

  private QuestGiveUpGuardAndLicenseRevokeRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("quest-giveup-guard-");
    Path file = args.length > 0 ? Path.of(args[0]).toAbsolutePath() : dir.resolve("regression.db");
    try (var db = new Database(file.toString())) {
      seedSchema(db);
      var runtime = new QuestRuntimeDao(db);
      verifyMainQuestCannotBeGivenUp(db, runtime);
      verifyOverLevelQuestCannotBeGivenUp(db, runtime);
      verifyClassMismatchQuestCannotBeGivenUp(db, runtime);
      verifyEligibleGiveUpRevokesLicenseAndReacceptRestores(db, runtime);
      verifyLicenseDeleteFailureRollsBackGiveUp(db, runtime);
      System.out.println("PASS QuestGiveUpGuardAndLicenseRevokeRegression");
    } finally {
      if (args.length == 0) {
        Files.deleteIfExists(file);
        Files.deleteIfExists(dir.resolve("regression.db-wal"));
        Files.deleteIfExists(dir.resolve("regression.db-shm"));
        Files.deleteIfExists(dir);
      }
    }
  }

  private static void seedSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      applyDefaultSql(sql);
      createAuxiliaryTables(sql);
      seedActorsAndRules(conn, sql);
    }
  }

  private static void applyDefaultSql(Statement sql) throws Exception {
    for (String resource : List.of("/gameplay_defaults.sql", "/quest_runtime_defaults.sql",
        "/progression_defaults.sql")) {
      try (var in = QuestGiveUpGuardAndLicenseRevokeRegression.class.getResourceAsStream(resource)) {
        String schema = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
            .replaceAll("(?m)^\\s*--.*$", "");
        for (String statement : schema.split(";")) {
          String trimmed = statement.trim();
          if (!trimmed.isEmpty()) {
            sql.execute(trimmed);
          }
        }
      }
    }
  }

  private static void createAuxiliaryTables(Statement sql) throws Exception {
    sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
    sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
    sql.execute("CREATE TABLE ClassInfo(ClassType TEXT,Id TEXT,EquipCategories TEXT)");
    sql.execute("CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT)");
    sql.execute("CREATE TABLE quest_category_zh(category TEXT PRIMARY KEY,zh TEXT)");
    sql.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,"
        + "MaxStackCount INTEGER,MaxPossessionLimit INTEGER,Grade TEXT,"
        + "EquipInfo_MaxDurability REAL,EquipInfo_EquipCategory TEXT)");
    sql.execute("CREATE TABLE inventory_tab_map(code TEXT PRIMARY KEY,tab_value INTEGER,scope TEXT)");
    sql.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,"
        + "CashInventoryNumber INTEGER,src_file TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
        + "character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
        + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,item_id TEXT NOT NULL,"
        + "item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,"
        + "stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0,"
        + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,expire_time TEXT,"
        + "tab INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedActorsAndRules(Connection conn, Statement sql) throws Exception {
    sql.execute("INSERT INTO ClassInfo VALUES('1','WARRIOR','SWORD'),('2','BERSERKER','SWORD')");
    sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'test-login','fixture')");
    sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold)"
        + " VALUES(101,1,0,'Hero',5,1,500),(102,1,1,'Alt',5,1,500)");
    sql.execute("INSERT INTO quest_category_zh VALUES('MAIN','主线'),('SIDE','支线')");
    sql.execute("INSERT OR REPLACE INTO gameplay_setting VALUES('quest.max_accepted','20','test')");
    sql.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL_TAB',2,'ROLE')");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,8,0,'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO ItemInfo VALUES(1,'ITEM_ACCEPT_GIFT','MATERIAL_TAB',99,0,'NORMAL',0,'')");
    insertRule(conn, "Q_MAIN_GUARD", "MAIN", questXml("(1, 5)", "WARRIOR", "Ep01Stage01", null, 0));
    insertRule(conn, "Q_SIDE_LEVEL", "SIDE", questXml("(1, 5)", "WARRIOR", "Ep01Stage02", null, 0));
    insertRule(conn, "Q_SIDE_CLASS", "SIDE", questXml("(1, 10)", "WARRIOR", "Ep01Stage03", null, 0));
    insertRule(conn, "Q_SIDE_REACCEPT", "SIDE",
        questXml("(1, 10)", "WARRIOR", "Ep01Stage04", "ITEM_ACCEPT_GIFT", 2));
    insertRule(conn, "Q_SIDE_LICENSE_ONLY", "SIDE",
        questXml("(1, 10)", "WARRIOR", "Ep01Stage06", null, 0));
  }

  private static void insertRule(Connection conn, String id, String category, String xml)
      throws Exception {
    String header = "<Quest><Id value=\"" + id + "\"/><Category value=\"" + category + "\"/><Level value=\"1\"/>";
    String fullXml = header + xml.substring("<Quest>".length());
    try (var rule = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,1,?,'test')");
        var listed = conn.prepareStatement("INSERT INTO Quest(Id) VALUES(?)")) {
      rule.setString(1, id);
      rule.setString(2, category);
      rule.setString(3, fullXml);
      rule.executeUpdate();
      listed.setString(1, id);
      listed.executeUpdate();
    }
  }

  private static String questXml(
      String levelRange, String classCode, String stageId, String giftItem, int giftCount) {
    String itemsTag = giftItem == null ? ""
        : "<ItemsToGive><item type=\"pair\"><key value=\"" + giftItem + "\"/><value value=\""
            + giftCount + "\"/></item></ItemsToGive>";
    return "<Quest><AcceptCondition><Level value=\"" + levelRange + "\"/>"
        + "<Classes><item value=\"" + classCode + "\"/></Classes></AcceptCondition>"
        + "<AcceptReward>" + itemsTag
        + "<LicensesToGive><item type=\"pair\"><key value=\"" + stageId
        + "\"/><value value=\"NORMAL\"/></item></LicensesToGive></AcceptReward>"
        + "<CompleteCondition><StageConditions><item type=\"pair\"><key value=\"" + stageId
        + "\"/><value><ClearCount value=\"1\"/></value></item></StageConditions>"
        + "</CompleteCondition></Quest>";
  }

  private static void verifyMainQuestCannotBeGivenUp(Database db, QuestRuntimeDao runtime)
      throws Exception {
    var accepted = runtime.accept(OWNER, "Q_MAIN_GUARD");
    check(accepted.ok(), "MAIN quest accept must succeed: " + accepted.code());
    check(!runtime.giveUp(OWNER, "Q_MAIN_GUARD"), "MAIN quest giveUp must return false");
    try (var conn = db.open()) {
      check("ACCEPTED".equals(questState(conn, OWNER, "Q_MAIN_GUARD")), "MAIN quest stays ACCEPTED");
      check(licenseCount(conn, OWNER, "quest:Q_MAIN_GUARD") == 1, "MAIN license must remain");
    }
  }

  private static void verifyOverLevelQuestCannotBeGivenUp(Database db, QuestRuntimeDao runtime)
      throws Exception {
    var accepted = runtime.accept(OWNER, "Q_SIDE_LEVEL");
    check(accepted.ok(), "SIDE level quest accept must succeed: " + accepted.code());
    updateCharacter(db, OWNER, 6, 1);
    check(!runtime.giveUp(OWNER, "Q_SIDE_LEVEL"), "over-level quest giveUp must return false");
    try (var conn = db.open()) {
      check("ACCEPTED".equals(questState(conn, OWNER, "Q_SIDE_LEVEL")), "over-level stays ACCEPTED");
      check(licenseCount(conn, OWNER, "quest:Q_SIDE_LEVEL") == 1, "over-level license must remain");
    }
    updateCharacter(db, OWNER, 5, 1);
  }

  private static void verifyClassMismatchQuestCannotBeGivenUp(Database db, QuestRuntimeDao runtime)
      throws Exception {
    var accepted = runtime.accept(OWNER, "Q_SIDE_CLASS");
    check(accepted.ok(), "SIDE class quest accept must succeed: " + accepted.code());
    updateCharacter(db, OWNER, 5, 2);
    check(!runtime.giveUp(OWNER, "Q_SIDE_CLASS"), "class-mismatch quest giveUp must return false");
    try (var conn = db.open()) {
      check("ACCEPTED".equals(questState(conn, OWNER, "Q_SIDE_CLASS")), "class-mismatch stays ACCEPTED");
      check(licenseCount(conn, OWNER, "quest:Q_SIDE_CLASS") == 1, "class-mismatch license must remain");
    }
    updateCharacter(db, OWNER, 5, 1);
  }

  private static void verifyEligibleGiveUpRevokesLicenseAndReacceptRestores(
      Database db, QuestRuntimeDao runtime) throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("INSERT INTO character_stage_license(character_id,stage_id,difficulty,oid,license_type,source)"
          + " VALUES(101,'Ep01Stage04','HARD',9001,0,'stage:Ep01Stage04'),"
          + "(101,'Ep01Stage05','NORMAL',9002,0,'quest:Q_OTHER'),"
          + "(102,'Ep01Stage04','NORMAL',9003,0,'quest:Q_SIDE_REACCEPT')");
    }
    var firstAccept = runtime.accept(OWNER, "Q_SIDE_REACCEPT");
    check(firstAccept.ok(), "first accept must succeed: " + firstAccept.code());
    try (var conn = db.open()) {
      check(licenseCount(conn, OWNER, "quest:Q_SIDE_REACCEPT") == 1, "initial license granted");
      check(RewardInventory.count(conn, OWNER, "ITEM_ACCEPT_GIFT") == 2, "initial accept item granted");
      check(goldOf(conn, OWNER) == 500L, "initial gold unchanged");
    }

    check(runtime.giveUp(OWNER, "Q_SIDE_REACCEPT"), "eligible SIDE quest giveUp must return true");
    try (var conn = db.open()) {
      check("AVAILABLE".equals(questState(conn, OWNER, "Q_SIDE_REACCEPT")), "state reset to AVAILABLE");
      check(licenseCount(conn, OWNER, "quest:Q_SIDE_REACCEPT") == 0, "quest license must be revoked");
      check(licenseCount(conn, OWNER, "stage:Ep01Stage04") == 1, "stage-sourced license untouched");
      check(licenseCount(conn, OWNER, "quest:Q_OTHER") == 1, "other quest license untouched");
      check(licenseCount(conn, OTHER_OWNER, "quest:Q_SIDE_REACCEPT") == 1, "other owner untouched");
      check(RewardInventory.count(conn, OWNER, "ITEM_ACCEPT_GIFT") == 0,
          "reclaimable accept item must be reclaimed on abandon");
      check(acceptEventCount(conn, OWNER, "Q_SIDE_REACCEPT") == 0,
          "ACCEPT event must clear for reclaimable accept-item quest");
    }

    var reaccept = runtime.accept(OWNER, "Q_SIDE_REACCEPT");
    check(reaccept.ok(), "reaccept after eligible giveUp must return OK: " + reaccept.code());
    try (var conn = db.open()) {
      check("ACCEPTED".equals(questState(conn, OWNER, "Q_SIDE_REACCEPT")), "reaccepted state ACCEPTED");
      check(licenseCount(conn, OWNER, "quest:Q_SIDE_REACCEPT") == 1, "quest license restored to 1");
      check(RewardInventory.count(conn, OWNER, "ITEM_ACCEPT_GIFT") == 2,
          "one-time accept item must not be duplicated");
      check(goldOf(conn, OWNER) == 500L, "gold must not be duplicated on reaccept");
    }

    var licAccept = runtime.accept(OWNER, "Q_SIDE_LICENSE_ONLY");
    check(licAccept.ok(), "license-only quest accept must succeed: " + licAccept.code());
    check(runtime.giveUp(OWNER, "Q_SIDE_LICENSE_ONLY"), "license-only giveUp must succeed");
    try (var conn = db.open()) {
      check(licenseCount(conn, OWNER, "quest:Q_SIDE_LICENSE_ONLY") == 0, "license-only revoked");
      check(acceptEventCount(conn, OWNER, "Q_SIDE_LICENSE_ONLY") == 1,
          "ACCEPT event must remain when quest has no reclaimable accept items");
    }
    var licReaccept = runtime.accept(OWNER, "Q_SIDE_LICENSE_ONLY");
    check(licReaccept.ok(), "license-only reaccept must succeed: " + licReaccept.code());
    try (var conn = db.open()) {
      check(licenseCount(conn, OWNER, "quest:Q_SIDE_LICENSE_ONLY") == 1,
          "license-only quest license restored via idempotent ACCEPT path");
    }
  }

  private static void verifyLicenseDeleteFailureRollsBackGiveUp(Database db, QuestRuntimeDao runtime)
      throws Exception {
    try (var conn = db.open(); var sql = conn.createStatement()) {
      sql.execute("CREATE TRIGGER block_license_delete BEFORE DELETE ON character_stage_license "
          + "WHEN OLD.character_id=101 AND OLD.source='quest:Q_SIDE_REACCEPT' "
          + "BEGIN SELECT RAISE(IGNORE); END");
    }
    boolean failed = false;
    try {
      runtime.giveUp(OWNER, "Q_SIDE_REACCEPT");
    } catch (IllegalStateException expected) {
      failed = expected.getCause() instanceof java.sql.SQLException;
    }
    check(failed, "ignored license delete must fail and roll back giveUp");
    try (var conn = db.open(); var sql = conn.createStatement()) {
      check("ACCEPTED".equals(questState(conn, OWNER, "Q_SIDE_REACCEPT")), "state rolled back");
      check(licenseCount(conn, OWNER, "quest:Q_SIDE_REACCEPT") == 1, "license still present");
      sql.execute("DROP TRIGGER block_license_delete");
    }
    check(runtime.giveUp(OWNER, "Q_SIDE_REACCEPT"), "giveUp succeeds after trigger removed");
  }

  private static void updateCharacter(Database db, long owner, int level, int classId)
      throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET level=?,class_id=? WHERE id=?")) {
      ps.setInt(1, level);
      ps.setInt(2, classId);
      ps.setLong(3, owner);
      ps.executeUpdate();
    }
  }

  private static String questState(Connection conn, long owner, String quest) throws Exception {
    return QuestProgressStore.readState(conn, owner, quest, "");
  }

  private static long licenseCount(Connection conn, long owner, String source) throws Exception {
    return QuestEligibilityRules.number(conn,
        "SELECT COUNT(*) FROM character_stage_license WHERE character_id=? AND source=?",
        owner, source);
  }

  private static long acceptEventCount(Connection conn, long owner, String quest) throws Exception {
    return QuestEligibilityRules.number(conn,
        "SELECT COUNT(*) FROM character_quest_reward_event WHERE character_id=? AND quest_id=?"
            + " AND event='ACCEPT'",
        owner, quest);
  }

  private static long goldOf(Connection conn, long owner) throws Exception {
    return QuestEligibilityRules.number(conn, "SELECT gold FROM game_character WHERE id=?", owner);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
