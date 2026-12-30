/* 【模块职责】验证转职按目标职业原版曲线重算 SP、晚转职不崩溃、保留非升级 SP 与游标隔离及控魔师主武器继承。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中构造最小 SDB 与角色夹具，直接调用 CharacterPromotionDao 与 StarterWeapon。
 * 【线程模型与不变量】单线程隔离临时库运行，不触碰真实存档；所有 SP 均源自 SkillPointPerLevelInfo 曲线。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后执行 PromotionSpAndStarterWeaponRegression /tmp 与 ZenithStarterWeaponRegression。
 */

package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;

public final class PromotionSpAndStarterWeaponRegression {
  private static final String PROMO_XML = """
      <item><AcceptCondition><Classes><item value="WARRIOR"/></Classes></AcceptCondition>
        <CompleteReward><ChangeClass value="BERSERKER"/></CompleteReward></item>
      """;

  private PromotionSpAndStarterWeaponRegression() {}

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static int queryInt(Connection db, String sql) throws Exception {
    try (var st = db.createStatement(); var rows = st.executeQuery(sql)) {
      check(rows.next(), "missing row for: " + sql);
      return rows.getInt(1);
    }
  }

  private static void seedSchema(Statement sql) throws Exception {
    String ddl = """
        CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT,class_id INT,updated_at TEXT);
        CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,exp INT DEFAULT 0,skill_points INT,updated_at TEXT);
        CREATE TABLE ClassInfo(row_id INT,Id TEXT,ClassType TEXT,ActionListId TEXT,IsCreateableClass TEXT,
          DefaultSkills TEXT,DefaultEquipment_key TEXT,DefaultEquipment_value_key TEXT);
        CREATE TABLE class_template(class_type INT,class_code TEXT,main_weapon TEXT,promotions TEXT);
        CREATE TABLE ItemInfo(row_id INT,Id TEXT,EquipInfo_EquipPart TEXT,EquipInfo_LimitLevel TEXT);
        CREATE TABLE SkillPointInfo(row_id INT,Id TEXT);
        CREATE TABLE SkillPointPerLevelInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,
          LevelRange TEXT,GainSkillPoint INT);
        CREATE TABLE Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,
          SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,SkillDetailInfo_MaxLevel INT,
          SkillDetailInfo_AutoLearnSkillLevel INT,SkillDetailInfo_LimitedLevel INT,
          SkillDetailInfo_SpToLearn INT,SkillType TEXT);
        CREATE TABLE skill_level_growth_rule(skill_id TEXT,enabled INT);
        CREATE TABLE character_skill(character_id INT,skill_id TEXT,level INT,source TEXT,slot_order INT,
          created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INT,definition_xml TEXT);
        CREATE TABLE character_quest(character_id INT,quest_id TEXT,state TEXT);
        CREATE TABLE character_quest_history(character_id INT,quest_id TEXT);
        CREATE TABLE character_promotion_skill_backup(character_id INT,quest_id TEXT,skill_id TEXT,
          level INT,source TEXT,slot_order INT);
        CREATE TABLE character_promotion_sp_backup(character_id INT,quest_id TEXT,old_sp INT,new_sp INT);
        CREATE TABLE promotion_default_quick_slot(class_id TEXT,skill_id TEXT,slot INT);
        CREATE TABLE character_class_change(character_id INT,quest_id TEXT,old_class TEXT,new_class TEXT,
          created_at TEXT DEFAULT CURRENT_TIMESTAMP)
        """;
    for (String stmt : ddl.split(";")) {
      sql.execute(stmt);
    }
  }

  private static void seedStaticData(Connection db, Statement sql) throws Exception {
    sql.execute("INSERT INTO ClassInfo VALUES"
        + "(1,'WARRIOR','1','WARRIOR','true','','MAIN_WEAPON','WP_WR_START'),"
        + "(2,'BERSERKER','4','WARRIOR','false','BzkSlash',NULL,NULL),"
        + "(3,'MAGICGUNNER','20','MAGICGUNNER','true','','MAIN_WEAPON','WP_MG_START'),"
        + "(4,'DARKSTALKER','21','MAGICGUNNER','false','',NULL,NULL),"
        + "(5,'ARCHITECT','22','MAGICGUNNER','false','',NULL,NULL),"
        + "(6,'ICEMAGICIAN','23','MAGICGUNNER','false','',NULL,NULL),"
        + "(7,'UNLISTED_MG','24','MAGICGUNNER','false','',NULL,NULL),"
        + "(8,'CROSS_DARKSTALKER','25','WARRIOR','false','',NULL,NULL)");
    sql.execute("INSERT INTO class_template VALUES"
        + "(1,'WARRIOR','WP_WR_START','BERSERKER'),"
        + "(20,'MAGICGUNNER','WP_MG_START','DARK_STALKER;ARCHITECT;ICE_MAGICIAN')");
    sql.execute("INSERT INTO ItemInfo VALUES"
        + "(100,'WP_WR_START','MAIN_WEAPON','(1, 150)'),"
        + "(101,'WP_MG_START','MAIN_WEAPON','(1, 150)')");
    sql.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR'),(2,'BERSERKER')");
    sql.execute("INSERT INTO SkillPointPerLevelInfo VALUES"
        + "(1,'SkillPointInfo','1','(2, 15)',2),"
        + "(2,'SkillPointInfo','2','(2, 15)',5),"
        + "(3,'SkillPointInfo','2','(16, 70)',6)");
    sql.execute("INSERT INTO Skill(row_id,Id,OwnerClassType,SkillType) VALUES"
        + "(1,'WarStrike','WARRIOR','ACTIVE'),"
        + "(2,'RoleSkill_Dash','WARRIOR','ACTIVE'),"
        + "(3,'BzkSlash','BERSERKER','ACTIVE')");
    try (var insert = db.prepareStatement("INSERT INTO quest_rule_definition VALUES('Q_BZK','CLASS',15,?)")) {
      insert.setString(1, PROMO_XML);
      insert.executeUpdate();
    }
  }

  private static CharacterPromotionDao.Change promote(Connection db, long characterId) throws Exception {
    db.setAutoCommit(false);
    try {
      var rule = QuestRulesDao.find(db, "Q_BZK");
      var change = CharacterPromotionDao.grant(db, characterId, rule);
      db.commit();
      return change;
    } catch (Exception failure) {
      db.rollback();
      throw failure;
    } finally {
      db.setAutoCommit(true);
    }
  }

  private static void verifyLevel15Promotion(Connection db, Statement sql) throws Exception {
    sql.execute("INSERT INTO game_character VALUES(101,15,1,'')");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(101,16)");
    sql.execute("INSERT INTO character_skill(character_id,skill_id,level,source,slot_order)"
        + " VALUES(101,'WarStrike',3,'skill-learn',1)");
    sql.execute("INSERT INTO character_skill_spending(character_id,skill_id,old_level,new_level,sp_cost)"
        + " VALUES(101,'WarStrike',0,3,12)");
    var change = promote(db, 101);
    check(change.oldSp() == 16 && change.newSp() == 70,
        "level 15 warrior->berserker should grant 70 SP, got " + change.newSp());
    check(queryInt(db, "SELECT skill_points FROM character_progression WHERE character_id=101") == 70,
        "persisted level 15 SP must be 70");
    check(queryInt(db, "SELECT new_sp FROM character_promotion_sp_backup WHERE character_id=101") == 70,
        "backup SP must record 70");
  }

  private static void verifyLateLevel16Promotion(Connection db, Statement sql) throws Exception {
    sql.execute("INSERT INTO game_character VALUES(102,16,1,'')");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(102,28)");
    var change = promote(db, 102);
    check(change.oldSp() == 28 && change.newSp() == 76,
        "level 16 late promotion should grant 76 SP without throwing, got " + change.newSp());
    check(queryInt(db, "SELECT skill_points FROM character_progression WHERE character_id=102") == 76,
        "persisted level 16 SP must be 76");
  }

  private static void verifyBonusSpAndResetCursor(Connection db, Statement sql) throws Exception {
    // Character 103: level 15 (+15 non-level-up bonus SP => total 43), spent 25 on WarStrike => remaining 18
    sql.execute("INSERT INTO game_character VALUES(103,15,1,'')");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(103,18)");
    sql.execute("INSERT INTO character_skill(character_id,skill_id,level,source,slot_order)"
        + " VALUES(103,'WarStrike',5,'skill-learn',1),(103,'RoleSkill_Dash',1,'skill-learn',2)");
    sql.execute("INSERT INTO character_skill_spending(character_id,skill_id,old_level,new_level,sp_cost)"
        + " VALUES(103,'WarStrike',0,5,25),(103,'RoleSkill_Dash',0,1,3)");
    var bonusChange = promote(db, 103);
    check(bonusChange.oldSp() == 18 && bonusChange.newSp() == 85,
        "bonus SP (15) must be preserved and RoleSkill spending excluded, got " + bonusChange.newSp());
    check(queryInt(db, "SELECT count(*) FROM character_skill WHERE character_id=103 AND skill_id='RoleSkill_Dash'") == 1,
        "RoleSkill_Dash must remain after promotion");

    // Character 104: level 15 (+10 bonus SP => total 38), previously spent 20 (ids <= mark) then reset stone,
    // then spent 15 (id > mark) leaving 23 SP => must NOT double-refund the 20 SP before reset mark.
    sql.execute("INSERT INTO game_character VALUES(104,15,1,'')");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(104,23)");
    sql.execute("INSERT INTO character_skill(character_id,skill_id,level,source,slot_order)"
        + " VALUES(104,'WarStrike',3,'skill-learn',1)");
    sql.execute("INSERT INTO character_skill_spending(character_id,skill_id,old_level,new_level,sp_cost)"
        + " VALUES(104,'WarStrike',0,2,12),(104,'WarStrike',2,4,8)");
    int markId = queryInt(db, "SELECT max(id) FROM character_skill_spending WHERE character_id=104");
    sql.execute("INSERT INTO character_skill_reset_mark(character_id,last_id) VALUES(104," + markId + ")");
    sql.execute("INSERT INTO character_skill_spending(character_id,skill_id,old_level,new_level,sp_cost)"
        + " VALUES(104,'WarStrike',0,3,15)");
    int latestId = queryInt(db, "SELECT max(id) FROM character_skill_spending WHERE character_id=104");
    var cursorChange = promote(db, 104);
    check(cursorChange.oldSp() == 23 && cursorChange.newSp() == 80,
        "reset cursor must prevent double refund (expected 80), got " + cursorChange.newSp());
    check(queryInt(db, "SELECT last_id FROM character_skill_reset_mark WHERE character_id=104") == latestId,
        "promotion trigger must advance character_skill_reset_mark to latest spending id");
  }

  private static void verifyStarterWeaponInheritance(Connection db) throws Exception {
    StarterWeapon expected = new StarterWeapon(101, "WP_MG_START");
    int[] types = {20, 21, 22, 23};
    String[] codes = {"MAGICGUNNER", "DARKSTALKER", "ARCHITECT", "ICEMAGICIAN"};
    for (int i = 0; i < types.length; i++) {
      StarterWeapon byType = StarterWeapon.byType(db, types[i]);
      StarterWeapon byCode = StarterWeapon.byCode(db, codes[i]);
      check(expected.equals(byType), "StarterWeapon.byType failed for " + codes[i] + ": " + byType);
      check(expected.equals(byCode), "StarterWeapon.byCode failed for " + codes[i] + ": " + byCode);
    }
    check(StarterWeapon.byType(db, 24) == null && StarterWeapon.byCode(db, "UNLISTED_MG") == null,
        "unlisted promotion in same family must return null");
    check(StarterWeapon.byType(db, 25) == null && StarterWeapon.byCode(db, "CROSS_DARKSTALKER") == null,
        "cross-family class must return null");
  }

  public static void main(String[] args) throws Exception {
    Path base = args.length > 0 ? Path.of(args[0]).toRealPath() : Path.of(System.getProperty("java.io.tmpdir"));
    Path dir = Files.createTempDirectory(base, "promotion-sp-weapon-test-");
    Path dbFile = dir.resolve("isolated-test.sqlite");
    try (var db = new Database(dbFile.toString())) {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        seedSchema(sql);
      }
      SkillActionsMigration.apply(db);
      try (var connection = db.open(); var sql = connection.createStatement()) {
        seedStaticData(connection, sql);
        verifyLevel15Promotion(connection, sql);
        verifyLateLevel16Promotion(connection, sql);
        verifyBonusSpAndResetCursor(connection, sql);
        verifyStarterWeaponInheritance(connection);
      }
    }
    System.out.println("PASS PromotionSpAndStarterWeaponRegression: lv15=70, lv16=76, bonus=85, cursor=80, "
        + "MAGICGUNNER branches=WP_MG_START");
  }
}
