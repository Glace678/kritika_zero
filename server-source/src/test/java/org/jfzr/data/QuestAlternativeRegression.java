/* 【模块职责】在小型全新数据库中复跑原版多目标键的实际任务业务路径。
 * 【上游入口与下游输出】从核验过的原版任务定义走接取、击杀进度和数据库重开。
 * 【线程模型与不变量】一个独立进程一个全新的库，逐项核对目标键与进度计数。
 * 【安全修改指南】不接收现有 SQLite，不改变原版任务物品。只验证接取/击杀进度和重开，不冒充 TCP。
 */
package org.jfzr.data;

import static org.jfzr.testing.GameAssertions.require;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRuntimeDao;
import java.sql.Connection;
import java.sql.DriverManager;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

public final class QuestAlternativeRegression {
  private static final String FIRST = "Rg09Village01_GrowUp_042";
  private static final String SECOND = "Rg09Village01_GrowUp_043";
  private static final String SINGLE = "Ep01Stage03_006";
  private static final String VILLAGE = "Rg09Village01";
  private static final String[] NPC = {"ActionBoss_Briky", "ActionBoss_Ryvius",
      "ActionBoss_Alisha", "ActionBoss_Warrior"};
  private static final String[] STAGES = {"Action01_St01", "Action01_St02", "Action01_St03", "Action01_St04"};

  public static void main(String[] args) throws Exception {
    ruleValueReading();
    if (args.length == 2 && "--static-values".equals(args[0])) {
      verifyStaticValues(Path.of(args[1]).toRealPath());
      return;
    }
    Path original = Path.of(args[0]);
    Path scratch = Path.of(args[1]).toRealPath();
    Path file = scratch.resolve("owned-alternatives.db");
    Files.createFile(file);
    try (var db = new Database(file.toString())) {
      db.applySchema();
      setup(db, original);
      if (args.length == 3) {
        ignoredAvailability(db, args[2].equals("indexed"));
        return;
      }
      ignoredAvailability(db, false);
      ignoredAvailability(db, true);
      registrationRollback(db);
      indexedEligibilityAfterLevelChange(db);
      initialObjectiveRollback(db);
      run(db);
    }
    try (var reopened = new Database(file.toString())) {
      verify(reopened, true);
    }
    System.out.printf("quest alternatives OK pid=%d%n", ProcessHandle.current().pid());
  }

  private static void verifyStaticValues(Path file) throws Exception {
    List<String> definitions = new ArrayList<>();
    String readOnly = "jdbc:sqlite:" + file.toUri() + "?mode=ro&immutable=1";
    try (var db = DriverManager.getConnection(readOnly);
        var statement = db.createStatement();
        var rows = statement.executeQuery("SELECT definition_xml FROM quest_rule_definition ORDER BY quest_id")) {
      while (rows.next()) {
        definitions.add(rows.getString(1));
      }
    }
    require(!definitions.isEmpty(), "static quest input contains no definitions");
    var bean = ManagementFactory.getPlatformMXBean(com.sun.management.ThreadMXBean.class);
    require(bean.isThreadAllocatedMemorySupported(), "thread allocation measurements unavailable");
    bean.setThreadAllocatedMemoryEnabled(true);
    for (int i = 0; i < Math.min(64, definitions.size()); i++) {
      QuestRulesDao.parse(definitions.get(i));
    }
    int directChildren = 0;
    long before = bean.getCurrentThreadAllocatedBytes();
    for (String raw : definitions) {
      directChildren += QuestRulesDao.parse(raw).children().size();
    }
    long allocated = bean.getCurrentThreadAllocatedBytes() - before;
    long allNodes = 0;
    for (String raw : definitions) {
      var reference = QuestRulesDao.read(QuestRulesDao.documentText(raw).getDocumentElement());
      require(reference.equals(QuestRulesDao.parse(raw)), "quest value did not preserve the reference tree");
      allNodes += countNodes(reference);
    }
    System.out.printf("static quest value corpus: definitions=%d direct=%d nodes=%d allocated=%d%n",
        definitions.size(), directChildren, allNodes, allocated);
  }

  private static int countNodes(QuestRulesDao.Value value) {
    int count = 1;
    for (var child : value.children()) {
      count += countNodes(child);
    }
    return count;
  }

  public static void ruleValueReading() throws Exception {
    String raw = """
        <?xml version="1.0"?>
        <q:Quest xmlns:q="urn:owned"><Name type="string" value="A &amp; B"/>
          ignored text <Step value="one"/><!-- no value --> <Step value="two"/>
          <Outer extra="kept out of the value model"><Inner type="empty"/></Outer>
          <Unicode value="&#x6708;"/><Empty/><q:Namespaced value="z"/>
        </q:Quest>""";
    var expected = QuestRulesDao.read(QuestRulesDao.documentText(raw).getDocumentElement());
    require(QuestRulesDao.parse(raw).equals(expected), "full ordered quest value tree differs from DOM");
    var ordered = QuestRulesDao.parse(raw);
    require(ordered.value("Step").equals("one"), "lookup did not keep the first duplicate");
    require(ordered.child("absent") == QuestRulesDao.EMPTY, "missing child sentinel changed");
    String layered = "<Quest><A><Inner value='x'/></A><Empty/>"
        + "<B><Deep><Leaf value='y'/></Deep></B><After value='z'/></Quest>";
    var layeredDom = QuestRulesDao.read(QuestRulesDao.documentText(layered).getDocumentElement());
    var firstRead = QuestRulesDao.parse(layered);
    require(firstRead.equals(layeredDom), "finished sibling frame leaked children to its next sibling");
    QuestRulesDao.parse("<Quest><Different value='later'/></Quest>");
    require(firstRead.equals(layeredDom), "the next parse modified an already published quest tree");
    String similar = "<Quest><Field type='number' value='Aa'/><Field type='number' value='BB'/>"
        + "<Field type='text' value='Aa'/><Field type='number' value='Aa'><Child/></Field></Quest>";
    var reference = QuestRulesDao.read(QuestRulesDao.documentText(similar).getDocumentElement());
    require(QuestRulesDao.parse(similar).equals(reference), "hash collision or nested field fused different data");
    try {
      QuestRulesDao.parse("<Quest><unfinished></Quest>");
      throw new AssertionError("incomplete quest accepted");
    } catch (org.xml.sax.SAXParseException expectedFailure) {
      require(expectedFailure.getLineNumber() > 0, "missing XML error location");
    }
    String next = "<Quest><Only value='again'/></Quest>";
    require(QuestRulesDao.parse(next).children().size() == 1, "partial previous quest survived");
    require(QuestRulesDao.parse(next).value("Only").equals("again"), "next valid quest was damaged");
  }

  private static void executeResource(Connection connection, String resource) throws Exception {
    try (var input = QuestAlternativeRegression.class.getResourceAsStream(resource);
        var sql = connection.createStatement()) {
      require(input != null, "missing required test schema");
      var text = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      for (var statement : Database.splitStatements(text)) {
        sql.execute(statement);
      }
    }
  }

  private static void setup(Database db, Path original) throws Exception {
    try (var connection = db.open()) {
      executeResource(connection, "/gameplay_defaults.sql");
      executeResource(connection, "/quest_runtime_defaults.sql");
      try (var sql = connection.createStatement()) {
        int limit = Integer.parseInt(Files.readString(original.resolve("quest-limit.txt")).strip());
        sql.execute("INSERT INTO gameplay_setting VALUES('quest.max_accepted','" + limit + "','QuestSetting.xml')");
        sql.execute("ALTER TABLE character_quest ADD COLUMN quest_type TEXT");
        sql.execute("ALTER TABLE character_quest_history ADD COLUMN quest_type TEXT");
        sql.execute("CREATE TABLE ClassInfo(ClassType INTEGER,Id TEXT,EquipCategories TEXT)");
        sql.execute("INSERT INTO ClassInfo VALUES(27,'F_WARRIOR','')");
        sql.execute("CREATE TABLE Quest(Id TEXT,src_file TEXT)");
        sql.execute("INSERT INTO Quest VALUES('" + FIRST + "','Quest/Quest_CN.xml')");
        sql.execute("INSERT INTO Quest VALUES('" + SECOND + "','Quest/Quest_CN.xml')");
        sql.execute("INSERT INTO Quest VALUES('" + SINGLE + "','Quest/Quest_CN.xml')");
        sql.execute("CREATE TABLE quest_category_zh(category TEXT PRIMARY KEY,zh TEXT)");
        sql.execute("INSERT INTO account(id,login) VALUES(1,'OwnQuestAlt')");
        for (int i = 1; i <= 9; i++) {
          sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
              + " VALUES(" + i + ",1," + i + ",'Own" + i + "',27,75)");
        }
        sql.execute("INSERT INTO character_quest_history(character_id,quest_id)"
            + " SELECT id,'Rg09Village01_GrowUp_041' FROM game_character WHERE id<=4");
        sql.execute("INSERT INTO character_quest_history(character_id,quest_id)"
            + " SELECT id,'Rg09Village01_GrowUp_042' FROM game_character WHERE id BETWEEN 5 AND 8");
        sql.execute("INSERT INTO character_quest(character_id,quest_id,state,source) VALUES"
            + " (9,'Ep01Stage03_006','ACCEPTED','test-control')");
      }
      saveRules(connection, original);
    }
  }

  private static void saveRules(Connection connection, Path original) throws Exception {
    try (var insert = connection.prepareStatement("INSERT INTO quest_rule_definition VALUES(?,?,?,?,?)")) {
      for (int index = 0; index < 3; index++) {
        var xml = Files.readString(original.resolve("mission-" + index + ".xml"));
        var rule = QuestRulesDao.parse(xml);
        String expected = java.util.List.of(FIRST, SECOND, SINGLE).get(index);
        require(rule.value("Id").equals(expected), "wrong real authored quest");
        insert.setString(1, expected);
        insert.setString(2, rule.value("Category"));
        insert.setInt(3, (int) rule.number("Level", 1));
        insert.setString(4, xml);
        insert.setString(5, "Quest/Quest_CN.xml");
        require(insert.executeUpdate() == 1, "missing rule");
      }
    }
  }

  private static void ignoredAvailability(Database db, boolean indexed) throws Exception {
    int owner = indexed ? 2 : 1;
    var runtime = new QuestRuntimeDao(db, indexed);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TRIGGER ignored_available BEFORE INSERT ON character_quest "
          + "WHEN NEW.character_id=" + owner + " BEGIN UPDATE game_character SET level=99 "
          + "WHERE id=" + owner + "; SELECT RAISE(IGNORE); END");
      try {
        var candidates = List.of(FIRST, FIRST);
        int result = indexed ? runtime.registerStageAvailable(owner, candidates, false)
            : runtime.registerAvailable(owner, candidates);
        throw new AssertionError("ignored availability reported normally: " + result);
      } catch (IllegalStateException failure) {
        require(failure.getCause() instanceof java.sql.SQLException
            && failure.getCause().getMessage().contains("was not"), "lost missing availability receipt");
      }
      checkCount(sql, "SELECT level FROM game_character WHERE id=" + owner, 75);
      checkCount(sql, "SELECT count(*) FROM character_quest WHERE character_id=" + owner, 0);
      sql.execute("DROP TRIGGER ignored_available");
    }
    System.out.println("IGNORED_AVAILABLE rollback indexed=" + indexed + "; normal registration retry follows");
  }

  private static void registrationRollback(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var duplicate = java.util.List.of(FIRST, FIRST);
    String trigger = """
        CREATE TRIGGER registration_reject BEFORE INSERT ON character_quest WHEN NEW.character_id=1
        BEGIN SELECT RAISE(ROLLBACK,'ordinary quest registration store failure'); END
        """;
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute(trigger);
      try {
        runtime.registerAvailable(1, duplicate);
        throw new AssertionError("registration reported success after database rollback");
      } catch (IllegalStateException failed) {
        var cause = failed.getCause();
        require(cause instanceof java.sql.SQLException, "missing database cause");
        require(cause.getMessage().contains("ordinary quest registration store failure"),
            "original registration failure was lost: " + cause.getMessage());
      } finally {
        sql.execute("DROP TRIGGER registration_reject");
      }
      try (var rows = sql.executeQuery("SELECT count(*) FROM character_quest WHERE character_id IN (1,2)")) {
        require(rows.next() && rows.getInt(1) == 0, "failed registration changed either player");
      }
    }
    require(runtime.registerAvailable(1, duplicate) == 1, "one real registration after retry");
    require(runtime.registerAvailable(1, duplicate) == 0, "duplicate replay changed a registration");
    System.out.println("registrationRollback=original-cause-preserved retry=1 replay=0 other-owner=0");
  }

  private static void indexedEligibilityAfterLevelChange(Database db) throws Exception {
    var indexed = new QuestRuntimeDao(db, true);
    require(indexed.hasStageIndex(), "missing real fixture index");
    var candidate = java.util.List.of(FIRST, FIRST);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      require(sql.executeUpdate("UPDATE game_character SET level=74 WHERE id=2") == 1, "role level 74");
      require(indexed.registerStageAvailable(2, candidate, false) == 0, "offered below level 75");
      require(sql.executeUpdate("UPDATE game_character SET level=75 WHERE id=2") == 1, "role level 75");
      require(indexed.registerStageAvailable(2, candidate, false) == 1, "missing at minimum level");
      require(indexed.registerStageAvailable(2, candidate, false) == 0, "indexed ordinary replay wrote again");
    }
    System.out.println("indexedRegistration=original-minimum-75 below=0 at=1 replay=0");
  }

  private static void initialObjectiveRollback(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TRIGGER objective_fault BEFORE INSERT ON character_quest_objective "
          + "WHEN NEW.character_id=3 BEGIN UPDATE game_character SET level=99 WHERE id=3; "
          + "SELECT RAISE(IGNORE); END");
      try {
        var accepted = runtime.accept(3, FIRST);
        throw new AssertionError("missing initial NPC objective accepted: " + accepted.code());
      } catch (IllegalStateException failure) {
        require(failure.getCause() instanceof java.sql.SQLException, "missing database failure");
        require(failure.getCause().getMessage().contains("Quest NPC objective was not persisted"),
            "lost initial NPC objective failure");
      }
      checkCount(sql, "SELECT level FROM game_character WHERE id=3", 75);
      checkCount(sql, "SELECT count(*) FROM character_quest WHERE character_id=3", 0);
      checkCount(sql, "SELECT count(*) FROM character_quest_objective WHERE character_id=3", 0);
      sql.execute("DROP TRIGGER objective_fault");
    }
    // The existing run below retries the same acceptance and proves one durable kill, then replay.
    System.out.println("NPC_OBJECTIVE_FAULT initial acceptance and level rollback; ordinary retry follows");
  }

  private static void checkCount(java.sql.Statement sql, String query, int expected) throws Exception {
    try (var rows = sql.executeQuery(query)) {
      require(rows.next() && rows.getInt(1) == expected && !rows.next(), "unexpected partial NPC write");
    }
  }

  private static void run(Database db) throws Exception {
    var runtime = new QuestRuntimeDao(db);
    var dao = new QuestDao(db);
    for (int owner = 1; owner <= 8; owner++) {
      int i = (owner - 1) % 4;
      String quest = owner <= 4 ? FIRST : SECOND;
      var accepted = runtime.accept(owner, quest);
      require(accepted.ok(), accepted.code());
      require(!dao.recordKill(owner, quest, VILLAGE, NPC[i]), "wrong stage accepted");
      require(!dao.recordKill(owner, quest, STAGES[i], NPC[i] + "_Extra"), "prefix collided");
      require(!dao.recordKill(owner, quest, STAGES[i], NPC[i].substring(11)), "suffix collided");
      require(dao.recordKill(owner, quest, STAGES[i], NPC[i]),
          "valid authored alternative ignored " + quest + "/" + NPC[i]);
      require(!dao.recordKill(owner, quest, STAGES[i], NPC[i]), "same objective advanced again");
    }
    runtime.refresh(9);
    require(!dao.recordKill(9, SINGLE, "Ep01Stage03", "Boggart_Ba_X"), "control accepted prefix");
    require(dao.recordKill(9, SINGLE, "Ep01Stage03", "Boggart_Ba"), "ordinary exact objective broke");
    verify(db, false);
  }

  private static void verify(Database db, boolean reopened) throws Exception {
    var dao = new QuestDao(db);
    String sql = "SELECT condition_key,required_count,remaining_count,approved_stages"
        + " FROM character_quest_objective WHERE character_id=? AND quest_id=?";
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      for (int owner = 1; owner <= 8; owner++) {
        String quest = owner <= 4 ? FIRST : SECOND;
        query.setLong(1, owner);
        query.setString(2, quest);
        try (var row = query.executeQuery()) {
          require(row.next() && row.getString(1).equals(String.join("|", NPC)), "authored key rewritten");
          require(row.getInt(2) == 1 && row.getInt(3) == 0, "not exactly one counted objective");
          require(row.getString(4).equals(String.join("|", STAGES)) && !row.next(), "objective scope changed");
        }
        require("COMPLETABLE".equals(dao.stateOf(owner, quest)), "ready state not durable");
        if (reopened) {
          require(!dao.recordKill(owner, quest, STAGES[0], NPC[0]), "reopened state allowed another kill");
        }
      }
      try (var queryState = connection.createStatement();
          var grants = queryState.executeQuery("SELECT count(*) FROM character_quest_reward_event WHERE event='COMPLETE'")) {
        require(grants.next() && grants.getInt(1) == 0, "kill was treated as a reward grant");
      }
    }
  }

}
