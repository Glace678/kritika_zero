/* 【模块职责】验证阶段⑤转职退 SP、二次转职防重退、转职后洗点与觉醒点守恒契约，零改生产持续守门。
 * 【上游入口与下游输出】独立隔离 SQLite 库驱动 SkillLearningDao、CharacterPromotionDao、AwakeningProgressionDao 与 SkillResetSync。
 * 【线程模型与不变量】单线程隔离临时库运行，不触碰真实存档；默认输出哨兵状态，传 --strict 将未修复缺口转为硬失败。
 * 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 org.jfzr.contract.L123PromotionSkillConservationContractTest（可选 --strict）。
 */

package org.jfzr.contract;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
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

public final class L123PromotionSkillConservationContractTest {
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

  private L123PromotionSkillConservationContractTest() {}

  public static void main(String[] args) throws Exception {
    boolean strict = isStrictMode(args);
    List<String> sentinels = new ArrayList<>();
    Path tempDir = Files.createTempDirectory("l123-promo-skill-conservation-");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      runProductionSchemaContract(tempDir.resolve("prod-schema.sqlite"), channel, sentinels);
      runTriggerlessPromotionSentinel(tempDir.resolve("no-trigger.sqlite"), channel, sentinels);
    } finally {
      channel.finishAndReleaseAll();
      cleanupTempDir(tempDir);
    }
    if (strict && !sentinels.isEmpty()) {
      throw new AssertionError("L123 strict contract gate failed: " + String.join(" | ", sentinels));
    }
    System.out.println(
        "PASS L123PromotionSkillConservationContractTest: checks=" + checks
            + ", sentinels=" + sentinels.size()
            + ", strict=" + strict);
  }

  private static void runProductionSchemaContract(
      Path dbFile, EmbeddedChannel channel, List<String> sentinels) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        installBaseSchema(st);
      }
      SkillActionsMigration.apply(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        seedStaticFixtures(conn, st);
        seedCharacterFixture(st, 101L, 15, 1, 38, 501L, 2);
      }
      Session role = createSession(channel, 101);
      verifyFirstPromotionSpAndCursor(db, 101L);
      verifySecondPromotionNoDoubleRefund(db, 101L);
      verifyPostPromotionSkillReset(db, role, 101L);
      verifyAwakeningPointConservation(db, role, 101L, sentinels);
    }
  }

  private static void verifyFirstPromotionSpAndCursor(Database db, long charId) throws Exception {
    SkillLearningDao learner = new SkillLearningDao(db);
    learner.learn(
        charId,
        new SkillActionCodec.Request(0, List.of(target("WarStrike", 3), target("RoleSkill_Dash", 1))));
    try (Connection conn = db.open()) {
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 23,
          "pre-promotion SP should drop from 38 to 23 after spending 12+3");
      int maxBeforePromo =
          queryInt(conn, "SELECT COALESCE(MAX(id),0) FROM character_skill_spending WHERE character_id=" + charId);
      check(maxBeforePromo > 0, "pre-promotion character_skill_spending must be recorded");
      CharacterPromotionDao.Change change = promote(conn, charId, "Q_PROMO_1");
      // Target BERSERKER lv15 curve=70; remaining=23 + refunded(WarStrike)=12 => totalBefore=35;
      // old WARRIOR curve=28 => bonus=7 (3 SP kept in RoleSkill_Dash) => expected newSp=77.
      check(change.oldSp() == 23 && change.newSp() == 77,
          "CharacterPromotionDao 1st promotion SP expected 23->77, got " + change.oldSp() + "->" + change.newSp());
      int persistedSp =
          queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId);
      check(persistedSp == 77 && persistedSp >= 0,
          "character_progression.skill_points must match 77 after 1st promotion, got " + persistedSp);
      check(queryInt(conn, "SELECT COUNT(*) FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='WarStrike'") == 0,
          "base skill WarStrike must be removed on 1st promotion");
      check(queryInt(conn, "SELECT COUNT(*) FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='RoleSkill_Dash'") == 1,
          "RoleSkill_Dash must survive 1st promotion");
      check(queryInt(conn, "SELECT level FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkSlash'") == 1,
          "default promotion skill BzkSlash lv1 must be granted");
      int markAfterPromo = readResetMark(conn, charId);
      check(markAfterPromo >= maxBeforePromo,
          "CharacterPromotionDao+SkillActionsMigration reset mark must cover pre-promo spending "
              + maxBeforePromo + ", got " + markAfterPromo);
    }
  }

  private static void verifySecondPromotionNoDoubleRefund(Database db, long charId) throws Exception {
    SkillLearningDao learner = new SkillLearningDao(db);
    learner.learn(charId, new SkillActionCodec.Request(0, List.of(target("BzkCleave", 2))));
    try (Connection conn = db.open()) {
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 71,
          "SP should drop from 77 to 71 after learning BzkCleave lv2 (6 SP)");
      int maxBeforeSecond =
          queryInt(conn, "SELECT COALESCE(MAX(id),0) FROM character_skill_spending WHERE character_id=" + charId);
      CharacterPromotionDao.Change change = promote(conn, charId, "Q_PROMO_2");
      // Must refund ONLY BzkCleave (6 SP), NOT pre-1st-promo WarStrike (12 SP) => newSp must stay 77.
      check(change.oldSp() == 71 && change.newSp() == 77,
          "CharacterPromotionDao 2nd promotion double-refund guard expected 71->77, got "
              + change.oldSp() + "->" + change.newSp());
      int persistedSp =
          queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId);
      check(persistedSp == 77, "persisted SP after 2nd promotion must be 77 without double refund");
      check(queryInt(conn, "SELECT COUNT(*) FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkCleave'") == 0,
          "1st-promoted skill BzkCleave must be removed on 2nd promotion");
      check(queryInt(conn, "SELECT level FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkExSlash'") == 1,
          "2nd-promoted default skill BzkExSlash lv1 must be granted");
      int markAfterSecond = readResetMark(conn, charId);
      check(markAfterSecond >= maxBeforeSecond,
          "reset mark must cover pre-2nd-promotion spending " + maxBeforeSecond + ", got " + markAfterSecond);
    }
  }

  private static void verifyPostPromotionSkillReset(
      Database db, Session role, long charId) throws Exception {
    SkillLearningDao learner = new SkillLearningDao(db);
    learner.learn(charId, new SkillActionCodec.Request(0, List.of(target("BzkExStorm", 2))));
    try (Connection conn = db.open()) {
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 67,
          "SP should drop from 77 to 67 after learning BzkExStorm lv2 (10 SP)");
      invokeSkillReset(conn, role, RESET_SLOT);
      int spAfterReset =
          queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId);
      check(spAfterReset == 77 && spAfterReset >= 0,
          "SkillResetSync post-promotion SP conservation expected 77, got " + spAfterReset);
      check(queryInt(conn, "SELECT COUNT(*) FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkExStorm'") == 0,
          "SkillResetSync must remove purchased BzkExStorm");
      check(queryInt(conn, "SELECT level FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkExSlash'") == 1,
          "SkillResetSync must preserve promotion default skill BzkExSlash");
      check(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
          "SkillResetSync must consume exactly 1 reset stone (2->1)");
      boolean rejectedRepeat = false;
      try {
        invokeSkillReset(conn, role, RESET_SLOT);
      } catch (IllegalArgumentException expected) {
        rejectedRepeat = "No purchased levels to reset".equals(expected.getMessage());
      }
      check(rejectedRepeat, "SkillResetSync repeat reset must be rejected with No purchased levels to reset");
      check(queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId) == 77,
          "repeat reset must not alter SP");
      check(queryInt(conn, "SELECT stack_count FROM character_inventory WHERE id=501") == 1,
          "repeat reset must not consume stone");
    }
  }

  private static void verifyAwakeningPointConservation(
      Database db, Session role, long charId, List<String> sentinels) throws Exception {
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
      int afterLearnAwakening = AwakeningProgressionDao.read(conn, charId).awakeningPoints();
      check(afterLearnAwakening == initialAwakening - awakeningCost,
          "SkillLearningDao should deduct awakening_points 3->1, got " + afterLearnAwakening);
      invokeSkillReset(conn, role, RESET_SLOT);
      int spAfterReset =
          queryInt(conn, "SELECT skill_points FROM character_progression WHERE character_id=" + charId);
      check(spAfterReset == 77 && spAfterReset >= 0,
          "SkillResetSync must restore SP to 77 without negative or over-refund, got " + spAfterReset);
      check(queryInt(conn, "SELECT COUNT(*) FROM character_skill WHERE character_id=" + charId
              + " AND skill_id='BzkExAwaken'") == 0,
          "SkillResetSync must remove BzkExAwaken on reset");
      check(queryInt(conn, "SELECT COUNT(*) FROM character_inventory WHERE id=501") == 0,
          "last reset stone must be consumed");
      int afterResetAwakening = AwakeningProgressionDao.read(conn, charId).awakeningPoints();
      check(afterResetAwakening >= 0 && afterResetAwakening <= initialAwakening,
          "SkillResetSync awakening_points must be non-negative and never over-refunded (0..3), got "
              + afterResetAwakening);
      recordAwakeningSentinel(afterResetAwakening, initialAwakening, awakeningCost, sentinels);
    }
  }

  private static void recordAwakeningSentinel(
      int afterReset, int initial, int spent, List<String> sentinels) {
    if (afterReset == initial) {
      System.out.println("[CONTRACT GREEN] SkillResetSync refunded awakening_points (" + afterReset + "/" + initial + ")");
      return;
    }
    check(afterReset == initial - spent,
        "unexpected awakening_points after reset: expected " + initial + " or " + (initial - spent)
            + ", got " + afterReset);
    String msg = "SkillResetSync did not refund awakening_points after reset: before=" + initial
        + ", after=" + afterReset + ", leaked=" + spent;
    sentinels.add(msg);
    System.out.println("[SENTINEL] " + msg);
  }

  private static void runTriggerlessPromotionSentinel(
      Path dbFile, EmbeddedChannel channel, List<String> sentinels) throws Exception {
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        installBaseSchema(st);
        installSpendingTablesWithoutTrigger(st);
        seedStaticFixtures(conn, st);
        seedCharacterFixture(st, 201L, 15, 1, 38, 601L, 1);
      }
      SkillLearningDao learner = new SkillLearningDao(db);
      learner.learn(201L, new SkillActionCodec.Request(0, List.of(target("WarStrike", 2))));
      int prePromoMaxId;
      int markAfterPromo;
      try (Connection conn = db.open()) {
        prePromoMaxId = queryInt(conn, "SELECT COALESCE(MAX(id),0) FROM character_skill_spending WHERE character_id=201");
        promote(conn, 201L, "Q_PROMO_1");
        markAfterPromo = readResetMark(conn, 201L);
      }
      learner.learn(201L, new SkillActionCodec.Request(0, List.of(target("BzkCleave", 1))));
      Session role = createSession(channel, 201);
      try (Connection conn = db.open()) {
        if (markAfterPromo >= prePromoMaxId) {
          invokeSkillReset(conn, role, RESET_SLOT);
          System.out.println("[CONTRACT GREEN] CharacterPromotionDao.grant() directly advanced reset mark to "
              + markAfterPromo);
          return;
        }
        String failure = captureResetFailureMessage(conn, role);
        check("Skill changed outside paid history".equals(failure),
            "expected SkillResetSync 'Skill changed outside paid history' when reset mark unadvanced, got: " + failure);
        String msg = "CharacterPromotionDao.grant() did not directly advance character_skill_reset_mark.last_id"
            + " without migration trigger (mark=" + markAfterPromo + ", prePromoMaxId=" + prePromoMaxId
            + ") -> SkillResetSync threw '" + failure + "'";
        sentinels.add(msg);
        System.out.println("[SENTINEL] " + msg);
      }
    }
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
      Throwable cause = wrapped.getCause();
      if (cause instanceof Exception ex) {
        throw ex;
      }
      throw new RuntimeException(cause);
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

  private static void installSpendingTablesWithoutTrigger(Statement st) throws Exception {
    st.execute("CREATE TABLE character_item_quick_slot(character_id INTEGER NOT NULL,skill_tab INTEGER NOT NULL DEFAULT 0,"
        + "slot INTEGER NOT NULL,item_id TEXT NOT NULL,PRIMARY KEY(character_id,skill_tab,slot))");
    st.execute("CREATE TABLE character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
        + "skill_id TEXT NOT NULL,event_id TEXT NOT NULL,UNIQUE(character_id,skill_id,event_id))");
    st.execute("CREATE TABLE character_skill_spending(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
        + "skill_id TEXT NOT NULL,old_level INTEGER NOT NULL,new_level INTEGER NOT NULL,sp_cost INTEGER NOT NULL,"
        + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE character_skill_reset_mark(character_id INTEGER PRIMARY KEY,last_id INTEGER NOT NULL)");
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

  private static Session createSession(EmbeddedChannel channel, int charId) {
    Session role = new Session("l123-promo-conservation-" + charId, channel, Stage.GAME);
    role.characterId(charId);
    role.combatPlayerHp(100);
    return role;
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

  private static boolean isStrictMode(String[] args) {
    if (Boolean.getBoolean("l123.strict")) {
      return true;
    }
    for (String arg : args) {
      if ("--strict".equals(arg)) {
        return true;
      }
    }
    return false;
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError("L123 CONTRACT FAILED: " + reason);
    }
    checks++;
  }

  private static void cleanupTempDir(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(L123PromotionSkillConservationContractTest::deleteQuietly);
    } catch (Exception failure) {
      System.err.println("WARN cleanupTempDir failed for " + dir + ": " + failure.getMessage());
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception failure) {
      System.err.println("WARN delete failed for " + path + ": " + failure.getMessage());
    }
  }
}
