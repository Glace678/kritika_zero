/*
 * 【模块职责】用新建 SQLite 库与真实迁移入口核对可选考官动作源的重试、权限与回滚。
 * 【上游入口与下游输出】输入隔离工作目录；写三份私有测试库，调用生产 PromotionMigration 和角色 DAO。
 * 【线程模型与不变量】每次检查关闭再重开连接；假角色数据不来自原版存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不得用现有玩家库替换夹具，也不将空目录当成功来源。
 */
import java.nio.file.Files;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.sql.Statement;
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
  private static final String RULE = """
      <item><AcceptNpc value="FixtureTrainer"/><CompleteNpc value="FixtureTrainer"/>
        <StageIds><item value="FixtureTrial"/><item value="FixtureOrdinary"/></StageIds>
        <CompleteReward><ChangeClass value="FixtureAdvanced"/></CompleteReward>
      </item>
      """;
  private static final String ACTION = """
      <allm><Actions type="array"><item><States type="array">
        <item type="Apple::Sdb::ActionInfo::State"><Id type="wstring" value="SummonFixedNpc"/>
          <Params type="associative_array"><item type="pair">
            <key type="wstring" value="Id"/><value type="wstring" value="FixtureTrainer"/>
          </item></Params>
        </item></States></item></Actions></allm>
      """;
  private static final String MARKER = "SELECT count(*) FROM gameplay_import_state "
      + "WHERE source='promotion-local-npc-v1'";

  private record Fixture(Path database, Path resource, Path questActions) {
    Database open() {
      return new Database(database.toString());
    }
  }

  private static Fixture fixture(Path parent, String name) throws Exception {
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

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }

  private static int count(Statement sql, String query) throws Exception {
    try (var rows = sql.executeQuery(query)) {
      check(rows.next(), "missing count");
      return rows.getInt(1);
    }
  }

  private static void migrate(Fixture fixture, boolean ready) throws Exception {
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

  private static Path putAction(Fixture fixture, String document) throws Exception {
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

  public static void main(String[] args) throws Exception {
    Path root = Files.createTempDirectory(Path.of(args[0]).toRealPath(), "promotion-action-test-");
    delayed(fixture(root, "missing"), false);
    delayed(fixture(root, "empty"), true);
    corrupt(fixture(root, "corrupt"));
    System.out.println("PromotionOptionalActionRegression: 3 isolated stores; missing/empty/unrelated retry; "
        + "malformed XML and non-directory roll back; exact TRAIN mentor; stable restart");
  }
}
