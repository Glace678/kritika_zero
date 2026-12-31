/* 【模块职责】用新建 SQLite 库与真实迁移入口核对可选考官动作源的重试、权限与回滚。
 * 【上游入口与下游输出】输入隔离工作目录；写三份私有测试库，调用生产 PromotionMigration 和角色 DAO。
 * 【线程模型与不变量】每次检查关闭再重开连接；假角色数据不来自原版存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不得用现有玩家库替换夹具，也不将空目录当成功来源。
 */

import java.nio.file.Files;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.List;
import org.jfzr.data.dao.QuickSlotDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.SkillInstanceDao;
import org.jfzr.data.dao.SkillLearningDao;
import org.jfzr.protocol.SkillActionCodec;
import org.jfzr.data.Database;
import org.jfzr.data.PromotionMigration;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.xml.sax.SAXParseException;

public final class PromotionOptionalActionRegression {
  private static final String DEFAULTS = """
      <allm><item type="Apple::Sdb::ClassInfo"><Id value="FixtureClass"/>
        <DefaultQuickSlot><item type="pair"><key value="3"/><value>
          <QuickSlotType value="SKILL"/><Command value="FixtureSkill"/>
        </value></item></DefaultQuickSlot>
      </item></allm>
      """;
  static final String RULE = """
      <item><AcceptNpc value="FixtureTrainer"/><CompleteNpc value="FixtureTrainer"/>
        <StageIds><item value="FixtureTrial"/><item value="FixtureOrdinary"/></StageIds>
        <CompleteReward><ChangeClass value="FixtureAdvanced"/></CompleteReward>
      </item>
      """;
  static final String ACTION = """
      <allm><Actions type="array"><item><States type="array">
        <item type="Apple::Sdb::ActionInfo::State"><Id type="wstring" value="SummonFixedNpc"/>
          <Params type="associative_array"><item type="pair">
            <key type="wstring" value="Id"/><value type="wstring" value="FixtureTrainer"/>
          </item></Params>
        </item></States></item></Actions></allm>
      """;
  static final String MARKER = "SELECT count(*) FROM gameplay_import_state "
      + "WHERE source='promotion-local-npc-v1'";

  record Fixture(Path database, Path resource, Path questActions) {
    Database open() {
      return new Database(database.toString());
    }
  }

  static Fixture fixture(Path parent, String name) throws Exception {
    Path folder = Files.createDirectory(parent.resolve(name));
    Path resources = Files.createDirectory(folder.resolve("Resource"));
    Path source = resources.resolve("Common/Database");
    Path classes = Files.createDirectories(source.resolve("Class"));
    Files.writeString(classes.resolve("FixtureClass.xml"), DEFAULTS);
    var result = new Fixture(folder.resolve("test-only.db"), resources, source.resolve("Action/QuestNpc"));
    try (var db = result.open();
        var connection = db.open();
        var sql = connection.createStatement()) {
      schema(sql);
      try (var add = connection.prepareStatement("INSERT INTO quest_rule_definition VALUES(?, ?, ?, ?)")) {
        add.setString(1, "FixturePromotion");
        add.setString(2, "CLASS");
        add.setInt(3, 15);
        add.setString(4, RULE);
        add.executeUpdate();
      }
    }
    return result;
  }

  private static void schema(Statement sql) throws Exception {
    for (String query : """
        CREATE TABLE gameplay_import_state(source TEXT PRIMARY KEY,notes TEXT);
        CREATE TABLE gameplay_setting(key TEXT PRIMARY KEY,value TEXT,source TEXT);
        CREATE TABLE game_character(id INTEGER PRIMARY KEY);
        CREATE TABLE character_progress(character_id INTEGER PRIMARY KEY,tutorial_stage TEXT,tutorial_done INT);
        CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,DefaultStage TEXT,src_file TEXT);
        CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageSelectUIType TEXT);
        CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,_parent_row_id TEXT);
        CREATE TABLE Npc(Id TEXT,ActionListId TEXT);
        CREATE TABLE PopInfo(NpcId TEXT,_parent_row_id TEXT,_parent_type TEXT);
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INT,definition_xml TEXT);
        INSERT INTO ClassInfo VALUES(1,'FixtureClass','FixtureTrial','Class/FixtureClass.xml');
        INSERT INTO StageInfo VALUES(1,'FixtureTrial','TRAIN'),(2,'FixtureOrdinary','NORMAL');
        INSERT INTO Sector VALUES(11,'1'),(12,'2');
        INSERT INTO Npc VALUES('FixtureMentor','FixtureMentorActions');
        INSERT INTO PopInfo VALUES('FixtureMentor','11','Apple::Sdb::Sector');
        INSERT INTO PopInfo VALUES('FixtureMentor','12','Apple::Sdb::Sector');
        """.split(";")) {
      if (!query.isBlank()) {
        sql.execute(query);
      }
    }
  }

  static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }

  static int count(Statement sql, String query) throws Exception {
    try (var rows = sql.executeQuery(query)) {
      check(rows.next(), "missing count");
      return rows.getInt(1);
    }
  }

  static void migrate(Fixture fixture, boolean ready) throws Exception {
    try (var db = fixture.open()) {
      PromotionMigration.apply(db, fixture.resource().toString());
      var rules = new CharacterPromotionDao(db);
      check(rules.localNpc("FixturePromotion", "FixtureTrial", "FixtureTrainer") == ready, "trainer");
      check(rules.summonAllowed("FixtureTrial", "FixtureMentor", "FixtureTrainer") == ready, "mentor");
      check(!rules.localNpc("FixturePromotion", "FixtureOrdinary", "FixtureTrainer"), "normal sector trainer");
      check(!rules.mentor("FixtureOrdinary", "FixtureMentor"), "normal sector mentor");
      check(!rules.summonAllowed("FixtureTrial", "FixtureMentor", "WrongTrainer"), "wrong trainer");
      assertCounts(db, ready);
    }
  }

  private static void assertCounts(Database db, boolean ready) throws Exception {
    try (var connection = db.open();
        var sql = connection.createStatement()) {
      int expected = 0;
      if (ready) {
        expected = 1;
      }
      check(count(sql, MARKER) == expected, "only verified local evidence records success");
      check(count(sql, "SELECT count(*) FROM promotion_local_npc") == expected, "unique trainer record");
      check(count(sql, "SELECT count(*) FROM promotion_trial_mentor") == expected, "unique mentor record");
      check(count(sql, "SELECT count(*) FROM promotion_default_quick_slot "
          + "WHERE class_id='FixtureClass' AND slot=3 AND skill_id='FixtureSkill'") == 1, "quick slots");
      check(count(sql, "SELECT count(*) FROM gameplay_setting WHERE key='promotion.skill_tab_index'") == 1,
          "default promotion setting");
      check(count(sql, "SELECT count(*) FROM game_character") == 0, "no player state");
      if (ready) {
        try (var rows = sql.executeQuery("SELECT source FROM promotion_local_npc")) {
          check(rows.next() && rows.getString(1).replace('\\', '/')
              .equals("Action/QuestNpc/FixtureMentorActions.xml"), "actual source path");
        }
      }
    }
  }

  static Path putAction(Fixture fixture, String document) throws Exception {
    Files.createDirectories(fixture.questActions());
    return Files.writeString(fixture.questActions().resolve("FixtureMentorActions.xml"), document);
  }

  private static void rejects(Fixture fixture, Class<? extends Exception> expected) throws Exception {
    try (var db = fixture.open()) {
      try {
        PromotionMigration.apply(db, fixture.resource().toString());
        throw new AssertionError("malformed local assets did not abort");
      } catch (IllegalStateException failure) {
        check(expected.isInstance(failure.getCause()), "unexpected migration error: " + failure.getCause());
      }
      try (var connection = db.open();
          var sql = connection.createStatement()) {
        check(count(sql, MARKER) == 0, "recorded rejected assets");
        check(count(sql, "SELECT count(*) FROM gameplay_setting") == 0, "partial commit");
        check(count(sql, "SELECT count(*) FROM sqlite_master WHERE name='promotion_local_npc'") == 0,
            "partially installed evidence schema");
      }
    }
  }

  private static void delayed(Fixture fixture, boolean empty) throws Exception {
    if (empty) {
      Files.createDirectories(fixture.questActions());
    }
    migrate(fixture, false);
    if (empty) {
      Path unrelated = fixture.questActions().resolve("UnrelatedActions.xml");
      Files.writeString(unrelated, ACTION.replace("FixtureTrainer", "UnrelatedTrainer"));
      migrate(fixture, false);
    }
    putAction(fixture, ACTION);
    migrate(fixture, true);
    migrate(fixture, true);
  }

  private static void corrupt(Fixture fixture) throws Exception {
    Files.createDirectories(fixture.questActions().getParent());
    Files.writeString(fixture.questActions(), "not a directory");
    rejects(fixture, NotDirectoryException.class);
    Files.delete(fixture.questActions());
    Path action = putAction(fixture, "<allm>");
    rejects(fixture, SAXParseException.class);
    Files.writeString(action, ACTION);
    migrate(fixture, true);
    migrate(fixture, true);
  }

  static void abilitySchema(Statement sql) throws Exception {
    String tables = """
        CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INT,class_id INT,updated_at TEXT);
        CREATE TABLE character_progression(character_id INTEGER PRIMARY KEY,exp INT DEFAULT 0,skill_points INT,updated_at TEXT);
        CREATE TABLE ClassInfo(row_id INT,Id TEXT,ClassType TEXT,ActionListId TEXT,IsCreateableClass TEXT,DefaultSkills TEXT);
        CREATE TABLE Skill(row_id INT,Id TEXT,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillDetailInfo_MaxLevel INT,
          SkillDetailInfo_MinLevelToLearn INT,SkillDetailInfo_LearnInterval INT,SkillDetailInfo_LimitedLevel INT,
          SkillDetailInfo_SpToLearn INT,IncompatibleSkills TEXT,BeAwakenToLearn TEXT,IsAwakeningSkill TEXT,
          IsDeadlySkill TEXT,IsOvercome TEXT,SkillDetailInfo_AwakeningPointToLearn INT,SkillDetailInfo_TierAttackPowerToLearn INT,
          IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT);
        CREATE TABLE character_skill(character_id INT,skill_id TEXT,level INT,source TEXT,slot_order INT,created_at TEXT,
          updated_at TEXT,PRIMARY KEY(character_id,skill_id));
        CREATE TABLE character_item_quick_slot(character_id INT,skill_tab INT,slot INT,item_id TEXT,PRIMARY KEY(character_id,skill_tab,slot));
        CREATE TABLE character_inventory(character_id INT,item_id TEXT,stack_count INT,equipped INT);
        CREATE TABLE character_quick_slot_state(character_id INTEGER PRIMARY KEY,manually_changed INT);
        CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY,character_id INT,skill_id TEXT,catalapis_consume_count INT,
          bonus_point INT DEFAULT 0,bonus_cooldown REAL DEFAULT 0,overclock_point INT DEFAULT 0,UNIQUE(character_id,skill_id));
        CREATE TABLE character_skill_spending(character_id INT,skill_id TEXT,old_level INT,new_level INT,sp_cost INT);
        CREATE TABLE character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,
          skill_id TEXT NOT NULL,event_id TEXT NOT NULL,UNIQUE(character_id,skill_id,event_id));
        CREATE TABLE OverrideSkillInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,SpToLearn INT);
        CREATE TABLE PrecedingSkill(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillId TEXT,Level INT);
        CREATE TABLE EventOptionInfo(row_id INT,_parent_table TEXT,_parent_row_id TEXT,SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT);
        INSERT INTO game_character VALUES(7,5,1,''),(8,5,1,'');
        INSERT INTO character_progression(character_id,skill_points) VALUES(7,10),(8,9);
        INSERT INTO ClassInfo VALUES(1,'FixtureBase','1','FixtureBase','true','');
        INSERT INTO Skill(row_id,Id,OwnerClassType,SkillDetailInfo_MaxLevel,SkillDetailInfo_MinLevelToLearn,
          SkillDetailInfo_LearnInterval,SkillDetailInfo_SpToLearn) VALUES(1,'FixtureLearnA','FixtureBase',8,1,0,2),(2,'FixtureLearnB','FixtureBase',8,1,0,3);
        INSERT INTO character_skill(character_id,skill_id,level,slot_order) VALUES(7,'BarA',1,1),(7,'BarB',1,2),(8,'Other',1,1);
        INSERT INTO character_inventory VALUES(7,'Tonic',2,0),(8,'OtherTonic',1,0)
        """;
    for (String statement : tables.split(";")) {
      sql.execute(statement);
    }
  }

  private static boolean primaryRollback(Runnable change, String expected) {
    try {
      change.run();
    } catch (IllegalStateException failure) {
      var primary = failure.getCause();
      return primary != null && primary.getMessage().contains(expected) && primary.getSuppressed().length == 1;
    }
    throw new AssertionError("expected automatic database rollback");
  }

  private static boolean quickSlotCases(Database db, Statement sql) throws Exception {
    var slots = new QuickSlotDao(db);
    slots.set(7, 2, 0, 1, "BarA");
    check(count(sql, "SELECT count(*) FROM character_skill WHERE character_id=7 AND "
        + "((skill_id='BarA' AND slot_order=2) OR (skill_id='BarB' AND slot_order=1))") == 2,
        "swap learned skills");
    slots.set(7, 3, 0, 0, "Tonic");
    slots.set(7, 3, 0, 1, "BarA");
    check(count(sql, "SELECT count(*) FROM character_item_quick_slot WHERE character_id=7 AND item_id='Tonic' AND slot=2") == 1,
        "displaced item follows skill to its old slot");
    check(count(sql, "SELECT count(*) FROM character_skill WHERE skill_id='Other' AND slot_order=1") == 1,
        "other character untouched");
    slots.set(7, 0, 0, 1, "BarA");
    check(count(sql, "SELECT count(*) FROM character_skill WHERE skill_id='BarA' AND slot_order IS NULL") == 1, "remove binding");
    sql.execute("CREATE TRIGGER reject_slot BEFORE INSERT ON character_quick_slot_state "
        + "BEGIN SELECT RAISE(ROLLBACK,'fixture-quick-slot-primary'); END");
    boolean original = primaryRollback(() -> slots.set(7, 5, 0, 0, "Tonic"), "fixture-quick-slot-primary");
    check(count(sql, "SELECT count(*) FROM character_item_quick_slot WHERE slot=5") == 0, "failed assignment restored");
    sql.execute("DROP TRIGGER reject_slot");
    slots.set(7, 5, 0, 0, "Tonic");
    check(count(sql, "SELECT count(*) FROM character_item_quick_slot WHERE slot=5") == 1, "normal retry");
    return original;
  }

  private static SkillActionCodec.Target target(String skill, int level) {
    return new SkillActionCodec.Target(SkillInstanceDao.hash(skill), level, 0);
  }

  private static boolean skillCases(Database db, Statement sql) throws Exception {
    var skills = new SkillLearningDao(db);
    var targets = List.of(target("FixtureLearnA", 1), target("FixtureLearnB", 1));
    var first = skills.learn(7, new SkillActionCodec.Request(0, targets));
    check(first.oldSp() == 10 && first.newSp() == 5 && first.levels().size() == 2,
        "two independent learning costs");
    check(count(sql, "SELECT sum(sp_cost) FROM character_skill_spending WHERE character_id=7") == 5, "native spending ledger");
    var next = new SkillActionCodec.Request(0, List.of(target("FixtureLearnA", 2)));
    sql.execute("CREATE TRIGGER reject_learn BEFORE INSERT ON character_skill_spending "
        + "BEGIN SELECT RAISE(ROLLBACK,'fixture-ability-primary'); END");
    boolean original = primaryRollback(() -> skills.learn(7, next), "fixture-ability-primary");
    check(count(sql, "SELECT level FROM character_skill WHERE character_id=7 AND skill_id='FixtureLearnA'") == 1, "rolled back skill");
    check(count(sql, "SELECT count(*) FROM character_skill_spending WHERE character_id=7") == 2, "no partial ledger");
    sql.execute("DROP TRIGGER reject_learn");
    check(skills.learn(7, next).newSp() == 3, "repeated failed change works once");
    check(count(sql, "SELECT skill_points FROM character_progression WHERE character_id=8") == 9, "other wallet untouched");
    return original;
  }

  static void promotionSchema(Statement sql) throws Exception {
    String setup = """
        ALTER TABLE Skill ADD COLUMN SkillDetailInfo_AutoLearnSkillLevel INT;
        ALTER TABLE Skill ADD COLUMN SkillType TEXT;
        CREATE TABLE skill_level_growth_rule(skill_id TEXT,enabled INT);
        CREATE TABLE quest_rule_definition(quest_id TEXT PRIMARY KEY,category TEXT,level INT,definition_xml TEXT);
        CREATE TABLE character_quest(character_id INT,quest_id TEXT,state TEXT);
        CREATE TABLE character_quest_history(character_id INT,quest_id TEXT);
        CREATE TABLE character_promotion_skill_backup(character_id INT,quest_id TEXT,skill_id TEXT,level INT,source TEXT,slot_order INT);
        CREATE TABLE character_promotion_sp_backup(character_id INT,quest_id TEXT,old_sp INT,new_sp INT);
        CREATE TABLE promotion_default_quick_slot(class_id TEXT,skill_id TEXT,slot INT);
        CREATE TABLE character_class_change(character_id INT,quest_id TEXT,old_class TEXT,new_class TEXT);
        INSERT INTO ClassInfo VALUES(2,'FixtureAdvanced','2','FixtureBase','false','FixtureLearnB|FixtureLearnB|FixtureLearnA');
        INSERT INTO promotion_default_quick_slot VALUES('FixtureAdvanced','FixtureLearnB',6);
        UPDATE game_character SET level=1 WHERE id=7
        """;
    for (String statement : setup.split(";")) {
      sql.execute(statement);
    }
  }

  static void promotionRule(java.sql.Connection connection, String id, List<String> classes)
      throws Exception {
    var xml = new StringBuilder("<item><AcceptCondition><Classes>");
    for (String name : classes) {
      xml.append("<item value=\"").append(name).append("\"/>");
    }
    xml.append("</Classes></AcceptCondition><CompleteReward>")
        .append("<ChangeClass value=\"FixtureAdvanced\"/></CompleteReward></item>");
    try (var insert = connection.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,'MAIN',1,?)")) {
      insert.setString(1, id);
      insert.setString(2, xml.toString());
      insert.executeUpdate();
    }
  }

  private static void promotionCases(Database db, java.sql.Connection connection, Statement sql) throws Exception {
    promotionSchema(sql);
    promotionRule(connection, "Promotion", List.of("FixtureBase"));
    promotionRule(connection, "OldOffer", List.of("FixtureBase"));
    promotionRule(connection, "BothOffer", List.of("FixtureBase", "FixtureAdvanced"));
    promotionRule(connection, "FutureOffer", List.of("FixtureAdvanced"));
    var promotions = new CharacterPromotionDao(db);
    check(promotions.blocksMain(7, "FutureOffer"), "future-class offer blocked before promotion");
    sql.execute("INSERT INTO character_quest_history VALUES(7,'FutureOffer')");
    check(!promotions.blocksMain(7, "FutureOffer"), "completed ancestor no longer blocks");
    sql.execute("INSERT INTO character_quest VALUES(7,'OldOffer','AVAILABLE'),(7,'BothOffer','AVAILABLE'),(8,'OldOffer','AVAILABLE')");
    connection.setAutoCommit(false);
    try {
      var change = CharacterPromotionDao.grant(connection, 7, QuestRulesDao.find(connection, "Promotion"));
      check(change.oldType() == 1 && change.newType() == 2 && change.oldSp() == 3 && change.newSp() == 10,
          "promotion receipts");
      var expected = List.of("FixtureLearnB", "FixtureLearnA");
      check(change.grantedSkills().equals(expected) && change.oldSlots().contains(1),
          "duplicates do not duplicate a grant; original slot retained in receipt");
      connection.commit();
    } catch (Exception failure) {
      connection.rollback();
      throw failure;
    } finally {
      connection.setAutoCommit(true);
    }
    check(count(sql, "SELECT count(*) FROM character_promotion_skill_backup WHERE character_id=7") == 4, "all old skills archived");
    check(count(sql, "SELECT count(*) FROM character_class_change WHERE character_id=7 AND new_class='FixtureAdvanced'") == 1,
        "single persisted class promotion");
    check(count(sql, "SELECT count(*) FROM character_quest WHERE character_id=7 AND quest_id='OldOffer'") == 0, "old-only offer removed");
    check(count(sql, "SELECT count(*) FROM character_quest WHERE quest_id='BothOffer' OR character_id=8") == 2,
        "compatible offer and other player preserved");
    check(count(sql, "SELECT slot_order FROM character_skill WHERE character_id=7 AND skill_id='FixtureLearnB'") == 6,
        "configured advanced skill slot");
  }

  private static void ordinaryAbilities(Path root) throws Exception {
    try (var db = new Database(root.resolve("ordinary-abilities.sqlite").toString());
        var connection = db.open(); var sql = connection.createStatement()) {
      abilitySchema(sql);
      boolean slotPrimary = quickSlotCases(db, sql);
      boolean skillPrimary = skillCases(db, sql);
      promotionCases(db, connection, sql);
      System.out.printf("ordinary slots, swaps, spending and retries pass; primary quick=%s learn=%s%n",
          slotPrimary, skillPrimary);
      check(slotPrimary && skillPrimary, "preserve both original SQLite errors after automatic rollback");
    }
  }

  private static void missingReceipt(Fixture fixture, String mode) throws Exception {
    boolean mentor = mode.equals("mentor-marker");
    if (mentor) {
      putAction(fixture, ACTION);
    }
    try (var db = fixture.open();
        var connection = db.open();
        var sql = connection.createStatement()) {
      if (mode.equals("slot")) {
        sql.execute("CREATE TABLE promotion_default_quick_slot(class_id TEXT,slot INTEGER,"
            + "skill_id TEXT,source TEXT,PRIMARY KEY(class_id,slot))");
        sql.execute("CREATE TRIGGER ignored_write BEFORE INSERT ON promotion_default_quick_slot"
            + " BEGIN SELECT RAISE(IGNORE); END");
      } else {
        String marker = mentor ? "promotion-local-npc-v1" : "promotion-default-slots-v1";
        sql.execute("CREATE TRIGGER ignored_write BEFORE INSERT ON gameplay_import_state"
            + " WHEN new.source='" + marker + "' BEGIN SELECT RAISE(IGNORE); END");
      }
    }
    try {
      rejects(fixture, java.sql.SQLException.class);
    } catch (AssertionError failure) {
      if (failure.getMessage().contains("malformed local assets did not abort")) {
        throw new AssertionError("unwritten promotion migration reported success", failure);
      }
      throw failure;
    }
    try (var db = fixture.open();
        var connection = db.open();
        var sql = connection.createStatement()) {
      sql.execute("DROP TRIGGER ignored_write");
    }
    migrate(fixture, mentor);
    migrate(fixture, mentor);
    System.out.println("PASS ordinary promotion import receipt " + mode);
  }

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory(Path.of(args[0]).toRealPath(), "promotion-action-test-");
    if (args.length == 3 && "--grant-receipt".equals(args[1])) {
      PromotionGrantReceiptCases.run(root, args[2]);
      return;
    }
    if (args.length == 2 && "--ability-edits".equals(args[1])) {
      ordinaryAbilities(root);
      return;
    }
    if (args.length == 3 && "--mentor-receipt".equals(args[1])) {
      PromotionMentorReceiptCases.run(fixture(root, "mentor-receipt"), args[2]);
      return;
    }
    if (args.length == 3 && "--import-receipt".equals(args[1])) {
      missingReceipt(fixture(root, "receipt"), args[2]);
      return;
    }
    delayed(fixture(root, "missing"), false);
    delayed(fixture(root, "empty"), true);
    corrupt(fixture(root, "corrupt"));
    System.out.println("PromotionOptionalActionRegression: 3 isolated stores; missing/empty/unrelated retry; "
        + "malformed XML and non-directory roll back; exact TRAIN mentor; stable restart");
  }
}
