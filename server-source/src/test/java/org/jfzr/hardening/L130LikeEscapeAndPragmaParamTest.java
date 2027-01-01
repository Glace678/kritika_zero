/* 【模块职责】验证 5 个 DAO 中 RoleSkill_ LIKE 转义、职业列表 instr 精确匹配及 pragma_table_info 参数化。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中调用 CharacterPromotionDao、ClassSkillDao、SkillGrowthDao 与 SessionValuesDao。
 * 【线程模型与不变量】单线程隔离临时库运行，不触碰真实存档；覆盖通配符边界与注入形态表名探测。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建后编译并运行 org.jfzr.hardening.L130LikeEscapeAndPragmaParamTest 验证。
 */

package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.SkillGrowthDao;

public final class L130LikeEscapeAndPragmaParamTest {
  private static final String PROMO_XML = """
      <item><AcceptCondition><Classes><item value="WARRIOR"/></Classes></AcceptCondition>
        <CompleteReward><ChangeClass value="BERSERKER"/></CompleteReward></item>
      """;

  private L130LikeEscapeAndPragmaParamTest() {}

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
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
          SkillDetailInfo_SpToLearn INT,SkillType TEXT,IsCatalapisSkill TEXT);
        CREATE TABLE skill_level_growth_rule(skill_id TEXT,enabled INT);
        CREATE TABLE character_skill(character_id INT,skill_id TEXT,level INT,source TEXT,slot_order INT,
          created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE character_skill_growth_event(character_id INT,skill_id TEXT,old_level INT,new_level INT);
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INT,definition_xml TEXT);
        CREATE TABLE character_quest(character_id INT,quest_id TEXT,state TEXT);
        CREATE TABLE character_quest_history(character_id INT,quest_id TEXT);
        CREATE TABLE character_promotion_skill_backup(character_id INT,quest_id TEXT,skill_id TEXT,
          level INT,source TEXT,slot_order INT);
        CREATE TABLE character_promotion_sp_backup(character_id INT,quest_id TEXT,old_sp INT,new_sp INT);
        CREATE TABLE promotion_default_quick_slot(class_id TEXT,skill_id TEXT,slot INT);
        CREATE TABLE character_item_quick_slot(character_id INT,skill_tab INT,slot INT);
        CREATE TABLE character_class_change(character_id INT,quest_id TEXT,old_class TEXT,new_class TEXT,
          created_at TEXT DEFAULT CURRENT_TIMESTAMP)
        """;
    for (String stmt : ddl.split(";")) {
      sql.execute(stmt);
    }
  }

  private static void seedFixtures(Connection db, Statement sql) throws Exception {
    sql.execute("INSERT INTO ClassInfo VALUES"
        + "(1,'WARRIOR','1','WARRIOR','true','','MAIN_WEAPON','WP_WR_START'),"
        + "(2,'BERSERKER','4','WARRIOR','false','BzkSlash',NULL,NULL),"
        + "(3,'WAR_A','10','WAR_A','true','',NULL,NULL),"
        + "(4,'WAR%B','11','WAR%B','true','',NULL,NULL)");
    sql.execute("INSERT INTO class_template VALUES(1,'WARRIOR','WP_WR_START','BERSERKER')");
    sql.execute("INSERT INTO ItemInfo VALUES(100,'WP_WR_START','MAIN_WEAPON','(1, 150)')");
    sql.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR'),(2,'BERSERKER')");
    sql.execute("INSERT INTO SkillPointPerLevelInfo VALUES"
        + "(1,'SkillPointInfo','1','(2, 15)',2),"
        + "(2,'SkillPointInfo','2','(2, 15)',5)");
    sql.execute("INSERT INTO Skill VALUES"
        + "(1,'RoleSkillXTest','WARRIOR','',1,1,10,0,10,1,'ACTIVE','false'),"
        + "(2,'RoleSkill_Base','WARRIOR','',1,1,10,0,10,1,'ACTIVE','false'),"
        + "(3,'BzkSlash','BERSERKER','',1,1,10,0,10,1,'ACTIVE','false'),"
        + "(4,'LeakWildcardSkill','OTHER','WARXA|WAR123B',1,1,10,1,10,0,'PASSIVE','true'),"
        + "(5,'ExactUnderscoreSkill','OTHER','war_a|OTHER',1,1,10,1,10,0,'PASSIVE','true'),"
        + "(6,'ExactPercentSkill','OTHER','OTHER|war%b',1,1,10,1,10,0,'PASSIVE','true'),"
        + "(7,'NullListSkill','OTHER',NULL,1,1,10,1,10,0,'PASSIVE','true')");
    sql.execute("INSERT INTO skill_level_growth_rule VALUES"
        + "('LeakWildcardSkill',1),('ExactUnderscoreSkill',1),"
        + "('ExactPercentSkill',1),('NullListSkill',1)");
    try (var insert = db.prepareStatement(
        "INSERT INTO quest_rule_definition VALUES('Q_BZK','CLASS',15,?)")) {
      insert.setString(1, PROMO_XML);
      insert.executeUpdate();
    }
  }

  private static void verifyRoleSkillEscapeInClassSkillDao(Database database, Statement sql)
      throws Exception {
    sql.execute("INSERT INTO game_character VALUES(101,15,1,'')");
    sql.execute("INSERT INTO character_skill(character_id,skill_id,level,source,slot_order) VALUES"
        + "(101,'RoleSkillXTest',2,'skill-learn',1),"
        + "(101,'RoleSkill_Base',1,'system',NULL)");
    var dao = new ClassSkillDao(database);
    var state = dao.stateOf(101L, "WARRIOR");
    check(state.ids().contains("RoleSkillXTest"),
        "ClassSkillDao.stateOf must retain RoleSkillXTest");
    check(!state.ids().contains("RoleSkill_Base"),
        "ClassSkillDao.stateOf must exclude RoleSkill_Base");

    List<String> transfer = dao.transferSkillIds(101L, "BERSERKER");
    check(transfer.contains("RoleSkillXTest"),
        "ClassSkillCatalog.transferSkillIds must include RoleSkillXTest");
    check(!transfer.contains("RoleSkill_Base"),
        "ClassSkillCatalog.transferSkillIds must exclude RoleSkill_Base");
  }

  private static void verifyRoleSkillEscapeInPromotionDao(Connection db, Statement sql)
      throws Exception {
    sql.execute("CREATE TABLE character_skill_spending(character_id INT,skill_id TEXT,sp_cost INT)");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(101,28)");
    sql.execute("INSERT INTO character_skill_spending VALUES"
        + "(101,'RoleSkillXTest',7),(101,'RoleSkill_Base',99)");

    CharacterPromotionDao.Change change = promote(db, 101L);
    check(change != null, "promotion must succeed");
    check(skillExists(db, 101L, "RoleSkill_Base"),
        "promotion must keep RoleSkill_Base in character_skill");
    check(!skillExists(db, 101L, "RoleSkillXTest"),
        "promotion must clear RoleSkillXTest from character_skill");
    check(skillPointsOf(db, 101L) == 77,
        "refund without cursor should include RoleSkillXTest (7) and exclude RoleSkill_Base (99), got "
            + skillPointsOf(db, 101L));

    sql.execute("DROP TABLE character_skill_spending");
    sql.execute("CREATE TABLE character_skill_spending("
        + "id INTEGER PRIMARY KEY,character_id INT,skill_id TEXT,sp_cost INT)");
    sql.execute("CREATE TABLE character_skill_reset_mark(character_id INTEGER PRIMARY KEY,last_id INT)");
    sql.execute("INSERT INTO game_character VALUES(102,15,1,'')");
    sql.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(102,28)");
    sql.execute("INSERT INTO character_skill(character_id,skill_id,level,source,slot_order) VALUES"
        + "(102,'RoleSkillXTest',2,'skill-learn',1),"
        + "(102,'RoleSkill_Base',1,'system',NULL)");
    sql.execute("INSERT INTO character_skill_reset_mark VALUES(102,1)");
    sql.execute("INSERT INTO character_skill_spending VALUES"
        + "(1,102,'RoleSkillXTest',50),(2,102,'RoleSkillXTest',6),(3,102,'RoleSkill_Base',88)");

    promote(db, 102L);
    check(skillPointsOf(db, 102L) == 76,
        "refund with cursor should include post-mark RoleSkillXTest (6) and exclude RoleSkill_Base (88), got "
            + skillPointsOf(db, 102L));
  }

  private static void verifyInstrClassListMatching(Database database, Connection db, Statement sql)
      throws Exception {
    var dao = new ClassSkillDao(database);
    List<String> initUnderscore = dao.initialSkillIds("WAR_A", 10);
    check(initUnderscore.contains("ExactUnderscoreSkill"),
        "initialSkillIds must match case-insensitive literal WAR_A");
    check(!initUnderscore.contains("LeakWildcardSkill"),
        "initialSkillIds must not let _ match WARXA");

    List<String> initPercent = dao.initialSkillIds("WAR%B", 10);
    check(initPercent.contains("ExactPercentSkill"),
        "initialSkillIds must match case-insensitive literal WAR%B");
    check(!initPercent.contains("LeakWildcardSkill"),
        "initialSkillIds must not let % match WAR123B");

    List<String> slotUnderscore = dao.slotSkillIds("WAR_A", 10);
    check(slotUnderscore.equals(List.of("ExactUnderscoreSkill")),
        "slotSkillIds for WAR_A must only match ExactUnderscoreSkill, got " + slotUnderscore);
    List<String> slotPercent = dao.slotSkillIds("WAR%B", 10);
    check(slotPercent.equals(List.of("ExactPercentSkill")),
        "slotSkillIds for WAR%B must only match ExactPercentSkill, got " + slotPercent);

    sql.execute("INSERT INTO game_character VALUES(201,10,10,''),(202,10,11,'')");
    SkillGrowthDao.synchronize(db, 201L);
    SkillGrowthDao.synchronize(db, 202L);
    var growth = new SkillGrowthDao(database);
    check(growth.learned(201L).keySet().equals(Set.of("ExactUnderscoreSkill")),
        "SkillGrowthDao for WAR_A must only learn ExactUnderscoreSkill");
    check(growth.learned(202L).keySet().equals(Set.of("ExactPercentSkill")),
        "SkillGrowthDao for WAR%B must only learn ExactPercentSkill");
  }

  @SuppressWarnings("unchecked")
  private static void verifySessionValuesPragmaParam(Connection db) throws Exception {
    SessionValuesDao.ensureSecondPasswordSchema(db);
    var outcome = SessionValuesDao.createSecondPassword(db, 500L, "1234", 1_700_000_000_000L);
    check(outcome.success(), "createSecondPassword should succeed via parameterized tableColumns");

    Method tableColumns = SessionValuesDao.class.getDeclaredMethod(
        "tableColumns", Connection.class, String.class);
    tableColumns.setAccessible(true);
    Set<String> cols = (Set<String>) tableColumns.invoke(
        null, db, "account_secondary_password_state");
    check(cols.containsAll(Set.of(
        "account_id", "is_configured", "password_hash", "fail_count",
        "locked_until_ms", "reset_requested_at_ms", "reset_effective_at_ms", "updated_at")),
        "tableColumns must return all expected columns: " + cols);

    Set<String> injected = (Set<String>) tableColumns.invoke(
        null, db, "account_secondary_password_state); DROP TABLE account_secondary_password_state; --");
    check(injected.isEmpty(), "parameterized tableColumns must treat malicious table name as literal");
    Set<String> afterCols = (Set<String>) tableColumns.invoke(
        null, db, "account_secondary_password_state");
    check(!afterCols.isEmpty(), "table must remain intact after literal probe");
  }

  private static CharacterPromotionDao.Change promote(Connection db, long characterId)
      throws Exception {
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

  private static boolean skillExists(Connection db, long characterId, String skillId)
      throws Exception {
    try (var query = db.prepareStatement(
        "SELECT 1 FROM character_skill WHERE character_id=? AND skill_id=?")) {
      query.setLong(1, characterId);
      query.setString(2, skillId);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int skillPointsOf(Connection db, long characterId) throws Exception {
    try (var query = db.prepareStatement(
        "SELECT skill_points FROM character_progression WHERE character_id=?")) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        check(rows.next(), "missing character_progression row for " + characterId);
        return rows.getInt(1);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l130-like-pragma-", ".db");
    try (Database database = new Database(dbFile.toString());
        Connection db = database.open();
        Statement sql = db.createStatement()) {
      seedSchema(sql);
      seedFixtures(db, sql);
      verifyRoleSkillEscapeInClassSkillDao(database, sql);
      verifyRoleSkillEscapeInPromotionDao(db, sql);
      verifyInstrClassListMatching(database, db, sql);
      verifySessionValuesPragmaParam(db);
    } finally {
      Files.deleteIfExists(dbFile);
    }
    System.out.println("L130LikeEscapeAndPragmaParamTest OK");
  }
}
