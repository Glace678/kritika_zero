// 【职责】通过现役 QuestDao 验证地图和前置任务的精确成员匹配、历史大小写与稳定顺序。
// 【上下游】W03 用新建角色空库和合成任务，读取正常 DAO，不连接客户端。
// 【不变量】前缀、下划线和百分号不得把另一张图或另一项任务混入；前置历史行保留重复。
// 【复核】普通单项、多项、标点、空输入、大小写与 NPC 精确查询。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import org.jfzr.data.Database;

public final class QuestListMembershipRegression {
  private static void same(List<String> actual, String... expected) {
    if (!actual.equals(List.of(expected))) {
      throw new AssertionError("wrong authored membership: " + actual);
    }
  }

  private static void seed(Connection db) throws Exception {
    try (var sql = db.createStatement()) {
      sql.execute("""
          CREATE TABLE Quest(row_id INTEGER PRIMARY KEY,Id TEXT,AcceptNpc TEXT,
                             StageIds TEXT,AcceptCondition_PrecedingQuests TEXT)
          """);
      sql.execute("""
          INSERT INTO Quest VALUES(1,'QuestB','NPC_1','Ep01|Map_A|Percent%|Bang!','Q10|NEED_A'),
            (2,'QuestC','Other','Ep010|MapXA|PercentX|BangX','Q100|NEEDXA'),
            (3,'QuestA','NPC_1','ep01','q10'),(4,'QuestB','NPC_1','Ep01','Q10'),
            (5,'   ','NPC_1',NULL,NULL)
          """);
    }
  }

  private static void indexPaths(Connection db, String sql, String index) throws Exception {
    int branches;
    try (var plan = db.prepareStatement("EXPLAIN QUERY PLAN " + sql)) {
      plan.setString(1, "Ep01");
      plan.setString(2, "%|Ep01|%");
      try (var rows = plan.executeQuery()) {
        branches = countIndexSearches(rows, index);
      }
    }
    if (branches != 2) {
      throw new AssertionError("single and list branches must both seek " + index + ": " + branches);
    }
  }

  private static int countIndexSearches(java.sql.ResultSet rows, String index) throws Exception {
    int count = 0;
    while (rows.next()) {
      String detail = rows.getString("detail");
      if (detail.contains("SEARCH Quest") && detail.contains(index)) {
        count++;
      }
    }
    return count;
  }

  private static int schemaVersion(Database db) throws Exception {
    try (var connection = db.open();
        var query = connection.createStatement();
        var row = query.executeQuery("PRAGMA schema_version")) {
      if (!row.next()) {
        throw new AssertionError("missing schema version");
      }
      return row.getInt(1);
    }
  }

  private static void verifyLocationBoundaries(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
      sql.execute("CREATE TABLE Sector(row_id INTEGER PRIMARY KEY,_parent_table,_parent_row_id,Id TEXT)");
      sql.execute("CREATE TABLE SectorSpecificEventInfo(row_id INTEGER PRIMARY KEY,_parent_table,"
          + "_parent_row_id,Id TEXT,Condition_SpecificConditionType TEXT)");
      sql.execute("CREATE TABLE LocationConditionInfo(row_id INTEGER PRIMARY KEY,_parent_table,"
          + "_parent_row_id,Position TEXT,Range TEXT,UserCount INTEGER)");
      sql.execute("INSERT INTO StageInfo VALUES(1,'scene')");
      sql.execute("INSERT INTO Sector VALUES(2,'StageInfo',1,'room')");
      sql.execute("INSERT INTO SectorSpecificEventInfo VALUES(3,'Sector',2,'B','ENTER_LOCATION'),"
          + "(4,'Sector',2,'A','ENTER_LOCATION'),(5,'Sector',2,'team','ENTER_LOCATION')");
      sql.execute("INSERT INTO LocationConditionInfo VALUES(10,'SectorSpecificEventInfo',3,'(0,0)','(4,4)',1),"
          + "(11,'SectorSpecificEventInfo',3,'(0,0)','(4,4)',1),"
          + "(12,'SectorSpecificEventInfo',4,'(0,0)','(4,4)',1),"
          + "(13,'SectorSpecificEventInfo',5,'(0,0)','(4,4)',2)");
      same(QuestSceneDao.locationsAt(connection, "scene", "room", 2, -2), "A", "B");
      same(QuestSceneDao.locationsAt(connection, "scene", "room", Math.nextUp(2.0), -2));
      same(QuestSceneDao.locationsAt(connection, "scene", "other", 0, 0));
      same(QuestSceneDao.locationsAt(connection, "scene", "room", Double.NaN, 0));
    }
  }

  private static void verifyReadOnlyPanels(Database db) throws Exception {
    var store = new QuestAuxiliaryDao(db);
    int empty = schemaVersion(db);
    var absent = store.titleMeta(90, "missing");
    if (!absent.eventOptions().isEmpty() || absent.expiresAt() != 0
        || !store.extendedRewards(90, "Q").isEmpty()) {
      throw new AssertionError("empty optional panel was not neutral");
    }
    if (schemaVersion(db) != empty) {
      throw new AssertionError("opening an empty quest panel wrote its optional schema");
    }
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE VIEW character_quest_title_meta AS SELECT 90 AS character_id, 'T' AS title_id,"
          + " 'open|close' AS event_options, 300 AS expires_at");
      sql.execute("CREATE VIEW character_quest_reward_ext AS SELECT 90 AS character_id, 'Q' AS quest_id,"
          + " 'one' AS reward_key, 'real-value' AS reward_payload");
    }
    int withViews = schemaVersion(db);
    var title = store.titleMeta(90, "T");
    same(title.eventOptions(), "open", "close");
    if (!title.activeAt(299) || title.activeAt(300) || !store.titleMeta(91, "T").eventOptions().isEmpty()) {
      throw new AssertionError("title expiry or role filter changed");
    }
    if (!store.extendedRewards(90, "Q").equals(java.util.Map.of("one", "real-value"))
        || !store.extendedRewards(91, "Q").isEmpty() || schemaVersion(db) != withViews) {
      throw new AssertionError("reward view or another role changed");
    }
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("DROP VIEW character_quest_title_meta");
      sql.execute("DROP VIEW character_quest_reward_ext");
      QuestAuxiliaryDao.ensureExtSchema(connection);
    }
  }

  private record FrozenIndex(List<QuestAvailabilityIndex.AcceptRule> rules, java.util.BitSet listed) {
    List<String> visible() {
      return listed.stream().mapToObj(i -> rules.get(i).id()).toList();
    }
  }

  // Inspect the actual startup reader without adding a test hook or changing its public API.
  private static FrozenIndex readAvailability(java.sql.Statement query) throws Exception {
    var type = QuestAvailabilityIndex.AvailabilityIndex.class;
    var read = type.getDeclaredMethod("readRules", java.sql.Statement.class);
    var rules = type.getDeclaredField("rules");
    var listed = type.getDeclaredField("listedQuests");
    read.setAccessible(true);
    rules.setAccessible(true);
    listed.setAccessible(true);
    var index = read.invoke(null, query);
    var values = (List<?>) rules.get(index);
    var typed = values.stream().map(QuestAvailabilityIndex.AcceptRule.class::cast).toList();
    return new FrozenIndex(typed, (java.util.BitSet) listed.get(index));
  }

  private static void checkPublishedGeneration(Path file) throws Exception {
    if (Files.exists(file)) {
      throw new IllegalArgumentException("new private membership fixture only");
    }
    String url = "jdbc:sqlite:" + file.toAbsolutePath();
    try (var connection = java.sql.DriverManager.getConnection(url);
        var writer = java.sql.DriverManager.getConnection(url);
        var query = connection.createStatement()) {
      query.execute("PRAGMA journal_mode=WAL");
      query.execute("CREATE TABLE membership(id TEXT COLLATE NOCASE)");
      query.execute("INSERT INTO membership VALUES('first'),('first'),('CaseOnly'),('01'),('火'),(NULL)");
      query.execute("CREATE VIEW Quest AS SELECT captured_id(id) AS Id FROM membership");
      query.execute("CREATE TABLE quest_rule_definition(quest_id TEXT,category TEXT,level INT,definition_xml TEXT)");
      query.execute("INSERT INTO quest_rule_definition SELECT value,'fixture',1,'<Quest />' "
          + "FROM json_each('[\"1\",\"01\",\"caseonly\",\"first\",\"火\"]')");
      boolean[] changed = {false};
      org.sqlite.Function.create(connection, "captured_id", new org.sqlite.Function() {
        @Override
        protected void xFunc() throws java.sql.SQLException {
          if (!changed[0]) {
            publishSecondGeneration(writer);
            changed[0] = true;
          }
          result(value_text(0));
        }
      });
      var first = readAvailability(query);
      var next = readAvailability(query);
      if (!changed[0] || !first.visible().equals(List.of("01", "first", "火"))
          || !next.visible().equals(List.of("01", "second", "火"))) {
        throw new AssertionError("mixed catalog generations: " + first.visible() + " then " + next.visible());
      }
      System.out.println("Atomic catalog membership: " + first.visible() + " then " + next.visible());
    }
  }

  private static void publishSecondGeneration(Connection writer) throws java.sql.SQLException {
    writer.setAutoCommit(false);
    try (var update = writer.createStatement()) {
      update.executeUpdate("UPDATE membership SET id='second' WHERE id='first'");
      update.executeUpdate("UPDATE quest_rule_definition SET quest_id='second' WHERE quest_id='first'");
      writer.commit();
    }
  }

  private static void writeStaticProjection(Path input, Path output) throws Exception {
    String uri = input.toAbsolutePath().toUri().toASCIIString();
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + uri + "?mode=ro&immutable=1");
        var query = db.createStatement();
        var bytes = new java.io.DataOutputStream(Files.newOutputStream(output,
            java.nio.file.StandardOpenOption.CREATE_NEW))) {
      var frozen = readAvailability(query);
      bytes.writeInt(frozen.rules().size());
      for (int i = 0; i < frozen.rules().size(); i++) {
        var rule = frozen.rules().get(i);
        bytes.writeBoolean(frozen.listed().get(i));
        for (var field : QuestAvailabilityIndex.AcceptRule.class.getRecordComponents()) {
          writeRuleValue(bytes, field.getAccessor().invoke(rule));
        }
      }
      System.out.println("Static quest rules=" + frozen.rules().size()
          + " listed=" + frozen.listed().cardinality());
    }
  }

  private static void writeRuleValue(java.io.DataOutputStream bytes, Object field) throws Exception {
    if (field instanceof java.util.Map<?, ?> values) {
      var texts = new java.util.TreeMap<String, String>();
      values.forEach((name, value) -> texts.put((String) name, (String) value));
      bytes.writeInt(texts.size());
      for (var pair : texts.entrySet()) {
        bytes.writeUTF(pair.getKey());
        bytes.writeUTF(pair.getValue());
      }
      return;
    }
    if (field instanceof java.util.Collection<?> values) {
      var elements = values.stream().map(String.class::cast);
      if (field instanceof java.util.Set<?>) {
        elements = elements.sorted();
      }
      bytes.writeInt(values.size());
      for (String text : elements.toList()) {
        bytes.writeUTF(text);
      }
      return;
    }
    bytes.writeBoolean(field != null);
    if (field != null) {
      bytes.writeUTF(field.toString());
    }
  }

  private static QuestRulesDao.Rule completionRule(String fields) throws Exception {
    String xml = "<item><CompleteCondition>" + fields + "</CompleteCondition></item>";
    return new QuestRulesDao.Rule("own", "NORMAL", 1, QuestRulesDao.parse(xml));
  }

  private static int measuredPending(Connection db, QuestRulesDao.Rule rule) throws Exception {
    var calls = new java.util.concurrent.atomic.AtomicInteger();
    var counter = new org.sqlite.ProgressHandler() {
      @Override
      protected int progress() {
        calls.incrementAndGet();
        return 0;
      }
    };
    org.sqlite.ProgressHandler.setHandler(db, 1, counter);
    try {
      if (QuestCollectionProgress.ready(db, 7, rule)) {
        throw new AssertionError("completed a quest with pending objectives");
      }
    } finally {
      org.sqlite.ProgressHandler.clearHandler(db);
    }
    return calls.get();
  }

  private static void sameReady(Connection db, boolean expected, String fields) throws Exception {
    boolean actual = QuestCollectionProgress.ready(db, 7, completionRule(fields));
    if (expected != actual) {
      throw new AssertionError("unexpected completion condition " + fields + ": " + actual);
    }
  }

  private static void collectionReadiness() throws Exception {
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
        var sql = db.createStatement()) {
      sql.execute("CREATE TABLE character_quest_objective(character_id,quest_id,remaining_count)");
      sql.execute("CREATE INDEX by_owner ON character_quest_objective(character_id,quest_id)");
      sql.execute("WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<8192)"
          + " INSERT INTO character_quest_objective SELECT 7,'own',1 FROM n");
      // With an unfinished objective, the counter table is not required at all.
      int steps = measuredPending(db, completionRule(""));
      sql.execute("CREATE TABLE character_quest_counter(character_id,quest_id,remaining_count)");
      sql.execute("UPDATE character_quest_objective SET remaining_count=0");
      sql.execute("INSERT INTO character_quest_counter VALUES(7,'own',1),(8,'own',1),(7,'other',1)");
      sameReady(db, false, "");
      sql.execute("UPDATE character_quest_counter SET remaining_count=0"
          + " WHERE character_id=7 AND quest_id='own'");
      sameReady(db, true, "");
      sameReady(db, true, "<FutureField/>");
      sameReady(db, false, "<FutureField value='1'/>");
      String stage = "<StageConditions><item type='pair'><key value='A'/>"
          + "<value>%s</value></item></StageConditions>";
      sameReady(db, true, stage.formatted("<EnterCount value='2'/>"));
      sameReady(db, false, stage.formatted("<UnknownGoal value='2'/>"));
      sql.execute("CREATE TABLE character_quest_history(character_id,quest_id)");
      sql.execute("INSERT INTO character_quest_history VALUES(7,'A'),(7,'A'),(8,'B')");
      if (!QuestEligibilityRules.hasHistory(db, 7, "A") || QuestEligibilityRules.hasHistory(db, 7, "B")) {
        throw new AssertionError("another role or an extra history row changed eligibility");
      }
      System.out.println("PASS original completion order, unknown/empty/stage predicates and owner history");
      System.out.println("SQLITE_VM_STEPS " + steps);
    }
  }

  private static int scalar(Connection db, String query) throws Exception {
    try (var sql = db.createStatement(); var rows = sql.executeQuery(query)) {
      if (!rows.next()) {
        throw new AssertionError("missing SQLite result");
      }
      return rows.getInt(1);
    }
  }

  private static void rejectedSchema(Database game, Connection db, java.sql.Statement sql) throws Exception {
    sql.execute("CREATE TABLE solo_clear_income(fixture_value INTEGER)");
    sql.execute("INSERT INTO solo_clear_income VALUES(37)");
    try {
      game.applySchema();
      throw new AssertionError("expected the incompatible private catalog to fail");
    } catch (IllegalStateException expected) {
      if (!(expected.getCause() instanceof java.sql.SQLException)) {
        throw expected;
      }
    }
    int added = scalar(db, "SELECT count(*) FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%'");
    int saved = scalar(db, "SELECT fixture_value FROM solo_clear_income");
    System.out.println("BOOTSTRAP_REJECT objects=" + added + " preserved=" + saved);
    if (added != 1 || saved != 37) {
      throw new AssertionError("failed bootstrap installed part of its schema");
    }
    sql.execute("DROP TABLE solo_clear_income");
  }

  private static void freshSchema(Path file, String check) throws Exception {
    if (Files.exists(file)) {
      throw new IllegalArgumentException("new private fixture only");
    }
    try (var game = new Database(file.toString());
        var db = game.open(); var sql = db.createStatement()) {
      if (check.equals("rollback")) {
        rejectedSchema(game, db, sql);
      } else if (!check.equals("case") && !check.equals("ordinary") && !check.equals("partial")) {
        throw new IllegalArgumentException(check);
      }
      if (check.equals("case")) {
        seedMixedCaseCatalog(sql);
      } else if (check.equals("partial")) {
        sql.execute("CREATE VIEW Skill AS SELECT 'start' AS ActionListInfo_StartActionId,"
            + " 'ACTIVE' AS SkillType");
        sql.execute("CREATE TABLE Projectile(Id TEXT)");
      }
      game.applySchema();
      int installed = scalar(db, "SELECT count(*) FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%'");
      int version = schemaVersion(game);
      game.applySchema();
      int after = scalar(db, "SELECT count(*) FROM sqlite_schema WHERE name NOT LIKE 'sqlite_%'");
      if (installed < 10 || after != installed || schemaVersion(game) != version) {
        throw new AssertionError("ordinary schema must be complete and idempotent");
      }
      if (check.equals("case")) {
        verifyMixedCaseIndexes(db);
        verifyCombatCatalogIndexes(db, true);
      } else if (check.equals("partial")) {
        verifyCombatCatalogIndexes(db, false);
      }
      System.out.println("BOOTSTRAP_READY " + check + " objects=" + installed);
    }
  }

  private static void seedMixedCaseCatalog(java.sql.Statement sql) throws Exception {
    sql.execute("CREATE TABLE cLaSsInFo(cLaSsTyPe TEXT)");
    sql.execute("CREATE TABLE sEcToR(_PaReNt_TaBlE TEXT,_PArEnT_RoW_Id TEXT,iD TEXT)");
    sql.execute("CREATE TABLE qUeSt(iD TEXT,sTaGeIdS TEXT,AcCePtCondition_PrEcEdInGqUeStS TEXT)");
    sql.execute("CREATE TABLE pRoJeCtIlE(sKiLlIdS TEXT,iD TEXT,aTtAcKpOwErRaTe TEXT)");
    sql.execute("INSERT INTO Projectile VALUES ('a','p1','1'),(NULL,'p2','2'),('a','p3',NULL),('b','p4','3')");
    sql.execute("CREATE TABLE sKiLl(aCtIoNLiStInFo_StArTaCtIoNiD TEXT,sKiLlTyPe TEXT)");
    sql.execute("INSERT INTO Skill VALUES('start','ACTIVE'),('start','PASSIVE'),('other','ACTIVE')");
  }

  private static void verifyMixedCaseIndexes(Connection db) throws Exception {
    int count = scalar(db, "SELECT count(*) FROM sqlite_schema WHERE name IN "
        + "('idx_track4_class_type_numeric','idx_track4_sector_parent_id',"
        + "'idx_quest_stage_members','idx_quest_prerequisite_members')");
    System.out.println("BOOTSTRAP_INDEX actual=" + count);
    if (count != 4) {
      throw new AssertionError("ordinary case-insensitive SQLite column names lost indexes");
    }
  }

  private static void verifyCombatCatalogIndexes(Connection db, boolean expected) throws Exception {
    int count = scalar(db, "SELECT count(*) FROM sqlite_schema WHERE name IN "
        + "('idx_p22_projectile_skill_rate','idx_p22_skill_active_start')");
    System.out.println("BOOTSTRAP_COMBAT_INDEX actual=" + count);
    if (count != (expected ? 2 : 0)) {
      throw new AssertionError("ordinary combat index real table/column boundary failed");
    }
    if (!expected) {
      return;
    }
    requirePlanIndex(db, "SELECT Id,AttackPowerRate FROM Projectile"
        + " WHERE SkillIds='a' AND AttackPowerRate IS NOT NULL", "idx_p22_projectile_skill_rate");
    requirePlanIndex(db, "SELECT ActionListInfo_StartActionId FROM Skill"
        + " WHERE SkillType='ACTIVE' AND ActionListInfo_StartActionId='start'", "idx_p22_skill_active_start");
    if (scalar(db, "SELECT count(*) FROM Projectile") != 4
        || scalar(db, "SELECT count(*) FROM Skill") != 3) {
      throw new AssertionError("authored index creation changed source rows");
    }
  }

  private static void requirePlanIndex(Connection db, String query, String name) throws Exception {
    try (var sql = db.createStatement(); var rows = sql.executeQuery("EXPLAIN QUERY PLAN " + query)) {
      while (rows.next()) {
        if (rows.getString("detail").contains(name)) {
          return;
        }
      }
    }
    throw new AssertionError("SQLite did not choose " + name);
  }

  private static void acceptanceOnly() throws Exception {
    for (String xml : List.of(
        "<Quest><CompleteCondition><AcceptCondition value='wrong'/></CompleteCondition></Quest>",
        "<Quest><AcceptCondition><A value='one'/><A value='two'/></AcceptCondition></Quest>",
        "<Quest><AcceptCondition value='first'/><AcceptCondition value='second'/></Quest>",
        "<AcceptCondition><AcceptCondition value='child'/></AcceptCondition>")) {
      var expected = QuestRulesDao.read(QuestRulesDao.documentText(xml).getDocumentElement())
          .child("AcceptCondition");
      if (!QuestRulesDao.parseAcceptance(xml).equals(expected)) {
        throw new AssertionError("selected direct acceptance differs from the complete tree");
      }
    }
    try {
      QuestRulesDao.parseAcceptance("<Quest><AcceptCondition/><CompleteCondition></Quest>");
      throw new AssertionError("malformed suffix discarded after acceptance");
    } catch (org.xml.sax.SAXParseException expected) {
      if (expected.getLineNumber() < 1) {
        throw new AssertionError("missing original XML error location", expected);
      }
    }
    if (!QuestRulesDao.parseAcceptance("<Quest><AcceptCondition value='next'/></Quest>").text().equals("next")) {
      throw new AssertionError("parser did not recover after the failed suffix");
    }
  }

  private static void licenseWrites(String mode) throws Exception {
    try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite::memory:");
        var sql = db.createStatement()) {
      sql.execute("CREATE TABLE character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT,"
          + " oid INTEGER UNIQUE, license_type INTEGER, source TEXT,"
          + " PRIMARY KEY(character_id,stage_id,difficulty))");
      sql.execute("INSERT INTO character_stage_license VALUES(1,'Old','NORMAL',1,0,'before'),"
          + "(1,'Old','HARD',2,0,'before'),(2,'Old','NORMAL',3,0,'other')");
      var rule = new QuestRulesDao.Rule("OwnedQuest", "MAIN", 1, QuestRulesDao.parse("""
          <Quest><CompleteReward><LicensesToGive><item type="pair"><key value="New"/>
          <value value="NORMAL"/></item></LicensesToGive>
          <LicensesToRemove><item value="Old"/></LicensesToRemove></CompleteReward></Quest>
          """));
      String trigger = mode.equals("insert")
          ? "BEFORE INSERT ON character_stage_license WHEN NEW.stage_id='New'"
          : "BEFORE DELETE ON character_stage_license WHEN OLD.difficulty='HARD'";
      sql.execute("CREATE TRIGGER ignore_license " + trigger + " BEGIN SELECT RAISE(IGNORE); END");
      boolean refused = false;
      sql.execute("BEGIN IMMEDIATE");
      try {
        QuestAcceptanceRules.grantLicenses(db, 1, rule, "COMPLETE");
        sql.execute("COMMIT");
      } catch (java.sql.SQLException failure) {
        sql.execute("ROLLBACK");
        refused = failure.getMessage().contains("Quest stage license was not");
      }
      long oldCount = QuestEligibilityRules.number(db, "SELECT COUNT(*) FROM character_stage_license WHERE character_id=1 AND stage_id='Old'");
      long newCount = QuestEligibilityRules.number(db, "SELECT COUNT(*) FROM character_stage_license WHERE character_id=1 AND stage_id='New'");
      System.out.printf("owned-license %s refused=%s previous=%d new=%d%n", mode, refused, oldCount, newCount);
      if (!refused || oldCount != 2 || newCount != 0) {
        throw new AssertionError("incomplete quest license reward was committed");
      }
      sql.execute("DROP TRIGGER ignore_license");
      for (int repetition = 0; repetition < 2; repetition++) {
        sql.execute("BEGIN IMMEDIATE");
        QuestAcceptanceRules.grantLicenses(db, 1, rule, "COMPLETE");
        sql.execute("COMMIT");
      }
      long count = QuestEligibilityRules.number(db, "SELECT COUNT(*) FROM character_stage_license");
      if (count != 2 || QuestEligibilityRules.number(db,
          "SELECT COUNT(*) FROM character_stage_license WHERE character_id=2 AND stage_id='Old'") != 1) {
        throw new AssertionError("license retry or other owner changed");
      }
      System.out.println("PASS quest reward SQLite grant/remove rollback and replay");
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].equals("--license-writes")) {
      licenseWrites(args[1]);
      return;
    }
    acceptanceOnly();
    if (args.length == 3 && args[1].equals("--schema-startup")) {
      freshSchema(Path.of(args[0]), args[2]);
      return;
    }
    if (args.length == 1 && args[0].equals("--collection")) {
      collectionReadiness();
      return;
    }
    if (args.length == 2 && args[1].equals("availability-generation")) {
      checkPublishedGeneration(Path.of(args[0]));
      return;
    }
    if (args.length == 3 && args[1].equals("snapshot-bytes")) {
      writeStaticProjection(Path.of(args[0]), Path.of(args[2]));
      return;
    }
    Path file = Path.of(args[0]).toAbsolutePath();
    if (Files.exists(file)) {
      throw new IllegalArgumentException("new private fixture only");
    }
    try (var db = new Database(file.toString())) {
      verifyLocationBoundaries(db);
      verifyReadOnlyPanels(db);
      try (var connection = db.open(); var setup = connection.createStatement()) {
        setup.execute("CREATE VIEW Quest AS SELECT 'x' AS Id,'y' AS StageIds,'z' AS AcceptCondition_PrecedingQuests");
      }
      db.applySchema();
      try (var connection = db.open(); var setup = connection.createStatement()) {
        setup.execute("DROP VIEW Quest");
        seed(connection);
      }
      db.applySchema();
      try (var connection = db.open()) {
        indexPaths(connection, QuestDefinitionStore.STAGE_MEMBERS, "idx_quest_stage_members");
        indexPaths(connection, QuestDefinitionStore.PREREQUISITE_MEMBERS, "idx_quest_prerequisite_members");
      }
      var quest = new QuestDao(db);
      same(quest.questsOfStage("Ep01"), "QuestA", "QuestB");
      same(quest.questsOfStage("Map_A"), "QuestB");
      same(quest.questsOfStage("Percent%"), "QuestB");
      same(quest.questsOfStage("Bang!"), "QuestB");
      same(quest.questsOfStage("Ep01|Map_A"));
      same(quest.questsOfStage(null));
      same(quest.questsPrecedingOf("Q10"), "QuestB", "QuestA", "QuestB");
      same(quest.questsPrecedingOf("NEED_A"), "QuestB");
      same(quest.questsPrecedingOf("  "));
      same(quest.acceptQuestsOfNpc("NPC_1"), "QuestA", "QuestB");
    }
    System.out.println("PASS literal quest and stage membership, order, duplicates and NPC selectors");
  }
}
