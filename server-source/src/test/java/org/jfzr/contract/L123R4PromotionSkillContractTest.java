// 【模块职责】验证 R4 转职退 SP、二次转职防重退、城镇洗点守恒与非城镇洗点零副作用拒绝契约。
// 【上游入口与下游输出】在隔离临时 SQLite 中驱动 SkillLearningDao、CharacterPromotionDao、AwakeningProgressionDao 与 SkillResetSync。
// 【线程模型与不变量】单线程隔离临时库运行，显式区分 villageEntry(true/false) 会话；结束清理临时目录，零修改生产代码。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 SkillResetSync 城镇校验或转职退点逻辑后，运行 L123R4PromotionSkillContractTest 与 L123R4AlignedContractSuite。
package org.jfzr.contract;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.SkillActionsMigration;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.protocol.ConsumableUseCodec;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L123R4PromotionSkillContractTest {
  private static final ConsumableUseCodec.Request RESET_SLOT = new ConsumableUseCodec.Request(1, 3);
  private static final String PROMO_1_XML = """
      <item><AcceptCondition><Classes><item value="WARRIOR"/></Classes></AcceptCondition>
        <CompleteReward><ChangeClass value="BERSERKER"/></CompleteReward></item>
      """;
  private static final String PROMO_2_XML = """
      <item><AcceptCondition><Classes><item value="BERSERKER"/></Classes></AcceptCondition>
        <CompleteReward><ChangeClass value="BERSERKER_EX"/></CompleteReward></item>
      """;

  private static int checks = 0;

  private L123R4PromotionSkillContractTest() {}

  public static void main(String[] args) throws Exception {
    long startNanos = System.nanoTime();
    checks = 0;
    Path tempDir = Files.createTempDirectory("l123-r4-promo-skill-");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      runR4PromotionAndResetContract(tempDir.resolve("r4-promo-skill.sqlite"), channel);
    } finally {
      channel.finishAndReleaseAll();
      cleanupTempDir(tempDir);
    }
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    System.out.printf(
        "PASS L123R4PromotionSkillContractTest checks=%d elapsedMs=%d%n", checks, elapsedMs);
  }

  private static void runR4PromotionAndResetContract(Path dbFile, EmbeddedChannel channel)
      throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        installBaseSchema(st);
      }
      SkillActionsMigration.apply(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        seedStaticFixtures(conn, st);
        seedCharacterFixture(st, 101L, 15, 1, 38, 501L, 2);
      }
      Session villageRole = createVillageSession(channel, 101);
      Session fieldRole = createNonVillageSession(channel, 101);
      verifyFirstPromotionSpAndCursor(db, 101L);
      verifySecondPromotionNoDoubleRefund(db, 101L);
      verifyNonVillageResetRejectedWithZeroSideEffects(db, fieldRole, 101L);
      verifyVillageSkillResetConservation(db, villageRole, 101L);
      verifyAwakeningPointConservation(db, villageRole, 101L);
    }
  }

  private static void verifyFirstPromotionSpAndCursor(Database db, long charId) throws Exception {
    SkillLearningDao learner = new SkillLearningDao(db);
    learner.learn(
        charId,
        new SkillActionCodec.Request(0, List.of(target("WarStrike", 3), target("RoleSkill_Dash", 1))));
    try (Connection conn = db.open()) {
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 23,
          "pre-promotion SP should drop from 38 to 23");
      int maxBeforePromo =
          queryInt(conn, "SELECT COALESCE(MAX(id),0) FROM character_skill_spending WHERE character_id=" + charId);
      CharacterPromotionDao.Change change = promote(conn, charId, "Q_PROMO_1");
      check(change.oldSp() == 23 && change.newSp() == 77,
          "1st promotion SP expected 23->77, got " + change.oldSp() + "->" + change.newSp());
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 77,
          "persisted SP must be 77 after 1st promotion");
      check(queryInt(conn, "SELECT COUNT(*) FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='WarStrike'") == 0,
          "base skill WarStrike must be removed on 1st promotion");
      check(queryInt(conn, "SELECT level FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkSlash'") == 1,
          "default promotion skill BzkSlash lv1 must be granted");
      check(readResetMark(conn, charId) >= maxBeforePromo,
          "reset mark must cover pre-promo spending " + maxBeforePromo);
    }
  }

  private static void verifySecondPromotionNoDoubleRefund(Database db, long charId) throws Exception {
    SkillLearningDao learner = new SkillLearningDao(db);
    learner.learn(charId, new SkillActionCodec.Request(0, List.of(target("BzkCleave", 2))));
    try (Connection conn = db.open()) {
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 71,
          "SP should drop from 77 to 71 after learning BzkCleave lv2");
      int maxBeforeSecond =
          queryInt(conn, "SELECT COALESCE(MAX(id),0) FROM character_skill_spending WHERE character_id=" + charId);
      CharacterPromotionDao.Change change = promote(conn, charId, "Q_PROMO_2");
      check(change.oldSp() == 71 && change.newSp() == 77,
          "2nd promotion double-refund guard expected 71->77, got " + change.oldSp() + "->" + change.newSp());
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 77,
          "persisted SP after 2nd promotion must stay 77");
      check(queryInt(conn, "SELECT COUNT(*) FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkCleave'") == 0,
          "1st-promoted skill BzkCleave must be removed on 2nd promotion");
      check(queryInt(conn, "SELECT level FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkExSlash'") == 1,
          "2nd-promoted default skill BzkExSlash lv1 must be granted");
      check(readResetMark(conn, charId) >= maxBeforeSecond,
          "reset mark must cover pre-2nd-promotion spending " + maxBeforeSecond);
    }
  }

  private static void verifyNonVillageResetRejectedWithZeroSideEffects(
      Database db, Session fieldRole, long charId) throws Exception {
    SkillLearningDao learner = new SkillLearningDao(db);
    learner.learn(charId, new SkillActionCodec.Request(0, List.of(target("BzkExStorm", 2))));
    try (Connection conn = db.open()) {
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 67,
          "SP should drop from 77 to 67 after learning BzkExStorm lv2 (10 SP)");
      check(!fieldRole.villageEntry(), "negative test session must have villageEntry=false");
      String failure = captureResetFailureMessage(conn, fieldRole);
      check("Invalid slot or actor".equals(failure),
          "R4 non-village reset must be rejected with 'Invalid slot or actor', got: " + failure);
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 67,
          "rejected non-village reset must not alter SP");
      check(queryInt(conn, "SELECT level FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkExStorm'") == 2,
          "rejected non-village reset must not remove BzkExStorm");
      check(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 2,
          "rejected non-village reset must not consume reset stone");
    }
  }

  private static void verifyVillageSkillResetConservation(
      Database db, Session villageRole, long charId) throws Exception {
    check(villageRole.villageEntry() && villageRole.combatPlayerHp() == 100,
        "positive test session must have villageEntry=true and combatPlayerHp=100");
    try (Connection conn = db.open()) {
      invokeSkillReset(conn, villageRole, RESET_SLOT);
      int spAfterReset =
          queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId);
      check(spAfterReset == 77, "village skill reset SP expected 77, got " + spAfterReset);
      check(queryInt(conn, "SELECT COUNT(*) FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkExStorm'") == 0,
          "village skill reset must remove purchased BzkExStorm");
      check(queryInt(conn, "SELECT level FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkExSlash'") == 1,
          "village skill reset must preserve promotion default skill BzkExSlash");
      check(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
          "village skill reset must consume exactly 1 reset stone (2->1)");

      String repeatFailure = captureResetFailureMessage(conn, villageRole);
      check("No purchased levels to reset".equals(repeatFailure),
          "repeat reset must fail with 'No purchased levels to reset', got: " + repeatFailure);
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 77,
          "repeat reset must not alter SP");
      check(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
          "repeat reset must not consume stone");
    }
  }

  private static void verifyAwakeningPointConservation(
      Database db, Session villageRole, long charId) throws Exception {
    int initialAwakening = 3;
    int awakeningCost = 2;
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      AwakeningProgressionDao.setAwakened(conn, charId, true);
      AwakeningProgressionDao.setAwakeningPoints(conn, charId, initialAwakening);
      conn.commit();
      conn.setAutoCommit(true);
    }
    SkillLearningDao learner = new SkillLearningDao(db);
    learner.learn(charId, new SkillActionCodec.Request(0, List.of(target("BzkExAwaken", 1))));
    try (Connection conn = db.open()) {
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 75,
          "awakening skill learn should deduct 2 SP (77->75)");
      int afterLearn = AwakeningProgressionDao.read(conn, charId).awakeningPoints();
      check(afterLearn == initialAwakening - awakeningCost,
          "awakening_points expected 1 after learn, got " + afterLearn);
      invokeSkillReset(conn, villageRole, RESET_SLOT);
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 77,
          "SP must be restored to 77 after awakening skill reset");
      check(queryInt(conn, "SELECT COUNT(*) FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkExAwaken'") == 0,
          "BzkExAwaken must be removed on reset");
      check(queryInt(conn, "SELECT COUNT(*) FROM character_inventory WHERE id=501") == 0,
          "last reset stone must be consumed");
      int afterReset = AwakeningProgressionDao.read(conn, charId).awakeningPoints();
      check(afterReset >= 0 && afterReset <= initialAwakening,
          "awakening_points must remain in [0, " + initialAwakening + "], got " + afterReset);
    }
  }

  private static Session createVillageSession(EmbeddedChannel channel, int charId) {
    Session role = new Session("l123-r4-village-" + charId, channel, Stage.GAME);
    role.characterId(charId);
    role.villageEntry(true);
    role.combatPlayerHp(100);
    return role;
  }

  private static Session createNonVillageSession(EmbeddedChannel channel, int charId) {
    Session role = new Session("l123-r4-field-" + charId, channel, Stage.GAME);
    role.characterId(charId);
    role.villageEntry(false);
    role.combatPlayerHp(100);
    return role;
  }

  private static String captureResetFailureMessage(Connection conn, Session role) throws Exception {
    try {
      invokeSkillReset(conn, role, RESET_SLOT);
      return null;
    } catch (IllegalArgumentException expected) {
      return expected.getMessage();
    }
  }

  private static Object invokeSkillReset(
      Connection conn, Session role, ConsumableUseCodec.Request req) throws Exception {
    Class<?> syncClass = Class.forName("org.jfzr.feature.SkillResetSync");
    Method apply = syncClass.getDeclaredMethod(
        "applyIfReset", Connection.class, Session.class, ConsumableUseCodec.Request.class);
    apply.setAccessible(true);
    try {
      return apply.invoke(null, conn, role, req);
    } catch (InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof Exception ex) {
        throw ex;
      }
      throw new RuntimeException(wrapped.getCause());
    }
  }

  private static CharacterPromotionDao.Change promote(
      Connection conn, long charId, String questId) throws Exception {
    conn.setAutoCommit(false);
    try {
      QuestRulesDao.Rule rule = QuestRulesDao.find(conn, questId);
      CharacterPromotionDao.Change change = CharacterPromotionDao.grant(conn, charId, rule);
      conn.commit();
      return change;
    } catch (Exception failure) {
      conn.rollback();
      throw failure;
    } finally {
      conn.setAutoCommit(true);
    }
  }

  private static void installBaseSchema(Statement st) throws Exception {
    String ddl = """
        CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT,class_id INT,updated_at TEXT);
        CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,exp INT DEFAULT 0,skill_points INT,updated_at TEXT);
        CREATE TABLE ClassInfo(row_id INT,Id TEXT,ClassType TEXT,ActionListId TEXT,IsCreateableClass TEXT,DefaultSkills TEXT);
        CREATE TABLE SkillPointInfo(row_id INT,Id TEXT);
        CREATE TABLE SkillPointPerLevelInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,LevelRange TEXT,GainSkillPoint INT);
        CREATE TABLE Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,
          SkillDetailInfo_MaxLevel INT,SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,
          SkillDetailInfo_LimitedLevel INT,SkillDetailInfo_SpToLearn INT,IncompatibleSkills TEXT,
          BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,IsDeadlySkill TEXT,IsOvercome TEXT,
          SkillDetailInfo_AwakeningPointToLearn INT,SkillDetailInfo_TierAttackPowerToLearn INT,
          IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT,SkillDetailInfo_AutoLearnSkillLevel INT,SkillType TEXT);
        CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INT);
        CREATE TABLE character_skill(character_id INT,skill_id TEXT,level INT,source TEXT,slot_order INT,
          created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE character_skill_growth_event(character_id INT,skill_id TEXT,old_level INT,new_level INT);
        CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY,character_id INT,skill_id TEXT,
          catalapis_consume_count INT,bonus_point INT DEFAULT 0,bonus_cooldown REAL DEFAULT 0,
          overclock_point INT DEFAULT 0,UNIQUE(character_id,skill_id));
        CREATE TABLE OverrideSkillInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,SpToLearn INT);
        CREATE TABLE PrecedingSkill(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillId TEXT,Level INT);
        CREATE TABLE EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT);
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INT,definition_xml TEXT);
        CREATE TABLE character_quest(character_id INT,quest_id TEXT,state TEXT);
        CREATE TABLE character_quest_history(character_id INT,quest_id TEXT);
        CREATE TABLE character_promotion_skill_backup(character_id INT,quest_id TEXT,skill_id TEXT,level INT,source TEXT,slot_order INT);
        CREATE TABLE character_promotion_sp_backup(character_id INT,quest_id TEXT,old_sp INT,new_sp INT);
        CREATE TABLE promotion_default_quick_slot(class_id TEXT,skill_id TEXT,slot INT);
        CREATE TABLE character_class_change(character_id INT,quest_id TEXT,old_class TEXT,new_class TEXT,
          created_at TEXT DEFAULT CURRENT_TIMESTAMP);
        CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INT,item_row_id INT,item_id TEXT,
          stack_count INT,option_choice TEXT,expire_time TEXT,tab INT,slot_index INT,equipped INT);
        CREATE TABLE ItemInfo(row_id INT,Id TEXT,InventoryTab TEXT,UsableInfo_UseEffect TEXT);
        CREATE TABLE inventory_tab_map(tab_value INT,code TEXT,scope TEXT);
        CREATE TABLE consumable_item_definition(item_id TEXT,definition_xml TEXT);
        CREATE TABLE character_inventory_expansion(character_id INT,paid_expand_level INT);
        CREATE TABLE InventoryExtendLevelInfo(src_file TEXT,ExpandLevel INT,SlotSize INT,CashInventoryNumber INT)
        """;
    for (String stmt : ddl.split(";")) {
      st.execute(stmt);
    }
  }

  private static void seedStaticFixtures(Connection conn, Statement st) throws Exception {
    st.execute("INSERT INTO ClassInfo VALUES"
        + "(1,'WARRIOR','1','WARRIOR','true',''),"
        + "(2,'BERSERKER','4','WARRIOR','false','BzkSlash'),"
        + "(3,'BERSERKER_EX','14','WARRIOR','false','BzkExSlash')");
    st.execute("INSERT INTO SkillPointInfo VALUES(1,'WARRIOR'),(2,'BERSERKER'),(3,'BERSERKER_EX')");
    st.execute("INSERT INTO SkillPointPerLevelInfo VALUES"
        + "(1,'SkillPointInfo','1','(2, 15)',2),"
        + "(2,'SkillPointInfo','2','(2, 15)',5),"
        + "(3,'SkillPointInfo','3','(2, 15)',5)");
    st.execute("INSERT INTO Skill VALUES"
        + "(1,'WarStrike','WARRIOR','',10,1,1,10,4,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),"
        + "(2,'RoleSkill_Dash','WARRIOR','WARRIOR|BERSERKER|BERSERKER_EX',5,1,1,5,3,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),"
        + "(3,'BzkSlash','BERSERKER','',10,1,1,10,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),"
        + "(4,'BzkCleave','BERSERKER','',10,1,1,10,3,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),"
        + "(5,'BzkExSlash','BERSERKER_EX','',10,1,1,10,2,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),"
        + "(6,'BzkExStorm','BERSERKER_EX','',10,1,1,10,5,'','false','false','false','false',0,0,'false','false',0,'ACTIVE'),"
        + "(7,'BzkExAwaken','BERSERKER_EX','',5,1,1,5,2,'','true','true','false','false',2,0,'false','false',0,'ACTIVE')");
    st.execute("INSERT INTO inventory_tab_map VALUES(1,'OWNED_CONSUMABLES','ROLE')");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES('GeneralInfo_CN.xml',1,16,0)");
    st.execute("INSERT INTO ItemInfo VALUES(101,'reset-stone','OWNED_CONSUMABLES','RESET_SKILLS')");
    st.execute("INSERT INTO consumable_item_definition VALUES('reset-stone',"
        + "'<item><UsableInfo><UseEffect value=\"RESET_SKILLS\"/></UsableInfo></item>')");
    try (var ps = conn.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,15,?)")) {
      ps.setString(1, "Q_PROMO_1");
      ps.setString(2, "CLASS");
      ps.setString(3, PROMO_1_XML);
      ps.executeUpdate();
      ps.setString(1, "Q_PROMO_2");
      ps.setString(2, "CLASS");
      ps.setString(3, PROMO_2_XML);
      ps.executeUpdate();
    }
  }

  private static void seedCharacterFixture(
      Statement st, long charId, int level, int classId, int sp, long stoneId, int stoneStack)
      throws Exception {
    st.execute("INSERT INTO game_character VALUES(" + charId + "," + level + "," + classId + ",'')");
    st.execute("INSERT INTO character_progression(character_id,skill_points) VALUES(" + charId + "," + sp + ")");
    st.execute("INSERT INTO character_inventory VALUES(" + stoneId + "," + charId
        + ",101,'reset-stone'," + stoneStack + ",'','0',1,3,0)");
  }

  private static SkillActionCodec.Target target(String skillId, int level) {
    return new SkillActionCodec.Target(SkillInstanceDao.hash(skillId), level, 0);
  }

  private static int readResetMark(Connection conn, long charId) throws Exception {
    try (var ps = conn.prepareStatement("SELECT last_id FROM character_skill_reset_mark WHERE character_id=?")) {
      ps.setLong(1, charId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryInt(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing scalar row for: " + sql);
      return rs.getInt(1);
    }
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError("R4 PROMOTION/SKILL CONTRACT FAILED: " + reason);
    }
    checks++;
  }

  private static void cleanupTempDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
