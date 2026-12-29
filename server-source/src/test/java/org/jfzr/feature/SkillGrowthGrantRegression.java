// 【职责】验证真实 SQLite 中免费被动技能的成长等级与事件一起提交。
// 【上下游】从自有 SkillGrowthDao.synchronize 进入；只使用本用例创建的角色、规则和数据库。
// 【不变量】未写入技能或成长事件就不能算成功；重复同步和其他职业均不记账。
// 【复核】普通首次成长、已有付费来源、拒写、完整回滚以及再次同步。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.CharacterStatusDao;
import org.jfzr.data.dao.CharacterTutorialDao;
import org.jfzr.data.dao.SkillGrowthDao;

public final class SkillGrowthGrantRegression {
  private static void require(boolean ok, String why) {
    if (!ok) {
      throw new AssertionError(why);
    }
  }

  static void schema(Connection db) throws SQLException {
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,exp INTEGER,class_id INTEGER)");
      sql.execute("CREATE TABLE ClassInfo(Id TEXT, ClassType INTEGER)");
      sql.execute("CREATE TABLE skill_level_growth_rule(skill_id TEXT PRIMARY KEY,enabled INTEGER)");
      sql.execute("""
          CREATE TABLE Skill(Id TEXT PRIMARY KEY,OwnerClassType TEXT,UsableClassTypeList TEXT,SkillType TEXT,
            SkillDetailInfo_SpToLearn INTEGER,SkillDetailInfo_MinLevelToLearn INTEGER,
            SkillDetailInfo_LearnInterval INTEGER,SkillDetailInfo_MaxLevel INTEGER,
            SkillDetailInfo_AutoLearnSkillLevel INTEGER,SkillDetailInfo_LimitedLevel INTEGER)
          """);
      sql.execute("""
          CREATE TABLE character_skill(character_id INTEGER,skill_id TEXT,level INTEGER,slot_order INTEGER,
            source TEXT,created_at TEXT,updated_at TEXT,PRIMARY KEY(character_id,skill_id))
          """);
      sql.execute("""
          CREATE TABLE character_skill_growth_event(character_id INTEGER,skill_id TEXT,old_level INTEGER,new_level INTEGER)
          """);
      sql.execute("INSERT INTO game_character VALUES(71,7,0,3),(73,7,0,77)");
      sql.execute("INSERT INTO ClassInfo VALUES('Warrior',3),('Other',77)");
    }
  }

  static int number(Connection db, String select) throws SQLException {
    try (var sql = db.createStatement(); var rows = sql.executeQuery(select)) {
      require(rows.next(), "no numeric result");
      return rows.getInt(1);
    }
  }

  private static void seed(Connection db) throws SQLException {
    try (var sql = db.createStatement()) {
      sql.execute("""
          INSERT INTO Skill VALUES('A','Warrior','','PASSIVE',0,1,2,20,8,4),
            ('B','Guest','Warrior|Guest','PASSIVE',0,1,0,9,2,NULL),
            ('C','Other','','PASSIVE',0,1,0,9,2,NULL),('Active','Warrior','','ACTIVE',0,1,0,9,2,NULL),
            ('Paid','Warrior','','PASSIVE',3,1,0,9,2,NULL),('Off','Warrior','','PASSIVE',0,1,0,9,2,NULL)
          """);
      sql.execute("INSERT INTO skill_level_growth_rule SELECT Id,(Id<>'Off') FROM Skill");
      sql.execute("INSERT INTO character_skill(character_id,skill_id,level,source) VALUES(71,'A',2,'paid')");
    }
  }

  private static void ordinary(Connection db) throws Exception {
    try (var transaction = new WriteTxn(db)) {
      SkillGrowthDao.synchronize(db, 71);
      transaction.commit();
    }
  }

  private static void mustRollback(Connection db, String table, String row) throws Exception {
    String trigger = "CREATE TRIGGER ignored_write BEFORE INSERT ON " + table
        + " WHEN NEW.skill_id='" + row + "' BEGIN SELECT RAISE(IGNORE); END";
    try (var sql = db.createStatement()) {
      sql.execute(trigger);
      boolean rejected = false;
      try {
        ordinary(db);
      } catch (SQLException failure) {
        rejected = true;
      }
      require(rejected, "ignored " + table + " write reported as granted");
      require(number(db, "SELECT count(*) FROM character_skill_growth_event") == 0, "phantom event");
      require(number(db, "SELECT level FROM character_skill WHERE skill_id='A'") == 2, "earlier skill not rolled back");
      sql.execute("DROP TRIGGER ignored_write");
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].equals("--ordinary-skill-status-tutorial")) {
      ordinarySkillStatusTutorial(Path.of(args[1]));
      return;
    }
    if (args.length == 2 && args[0].equals("--static-catalog")) {
      staticClassCatalog(Path.of(args[1]));
      return;
    }
    Path path = Path.of(args[0]).toAbsolutePath();
    require(!Files.exists(path), "fresh owned fixture only");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + path)) {
      schema(db);
      seed(db);
      mustRollback(db, "character_skill", "B");
      mustRollback(db, "character_skill_growth_event", "B");
      ordinary(db);
      ordinary(db);
      require(number(db, "SELECT count(*) FROM character_skill") == 2, "ineligible rule applied");
      require(number(db, "SELECT count(*) FROM character_skill_growth_event") == 2, "duplicate grant");
      require(number(db, "SELECT count(*) FROM character_skill WHERE skill_id='A' AND level=4 AND source='paid'") == 1,
          "paid source or level changed");
      String newGrant = "SELECT count(*) FROM character_skill_growth_event WHERE skill_id='B'"
          + " AND old_level IS NULL AND new_level=2";
      require(number(db, newGrant) == 1,
          "new skill must not invent an old level");
    }
    skillEventInstances(path.getParent());
    System.out.println("PASS actual skill grants with two ignored writes, exact rollback, retry" +
        " and no duplicate event");
  }
  private static void ordinarySkillStatusTutorial(Path path) throws Exception {
    require(!Files.exists(path), "fresh ordinary fixture only");
    try (var db = new Database(path.toString())) {
      try (var connection = db.open()) {
        schema(connection);
        seedOrdinaryViews(connection);
      }
      ordinarySkillViews(db);
      ordinaryStatusViews(db);
      ordinaryTutorialViews(db);
    }
    System.out.println("ORDINARY_SKILL_STATUS_TUTORIAL unchanged slot/transfer/status/tutorial views");
  }

  private static void seedOrdinaryViews(Connection connection) throws SQLException {
    try (var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE character_quick_slot_state(character_id INTEGER PRIMARY KEY)");
      sql.execute("CREATE TABLE character_item_quick_slot(character_id INTEGER)");
      sql.execute("CREATE TABLE promotion_default_quick_slot(class_id TEXT,slot INTEGER,skill_id TEXT)");
      sql.execute("INSERT INTO promotion_default_quick_slot VALUES('Warrior',1,'A'),('Warrior',2,'B')");
      sql.execute("INSERT INTO game_character VALUES(81,1,0,3),(82,1,0,3)");
      sql.execute("""
          INSERT INTO Skill VALUES('A','Warrior','','ACTIVE',0,1,0,9,2,NULL),
            ('B','Guest','Warrior|Guest','ACTIVE',0,1,0,9,2,NULL),
            ('C','Other','','ACTIVE',0,1,0,9,2,NULL),('Unknown','UNKNOWN','','ACTIVE',0,1,0,9,2,NULL)
          """);
      sql.execute("""
          INSERT INTO character_skill VALUES
            (81,'A',1,NULL,'initial','2025-01-01','2025-01-02'),
            (81,'B',1,NULL,'initial','2025-01-01','2025-01-01'),
            (82,'A',1,NULL,'initial','2025-01-01','2025-01-01'),
            (82,'B',1,NULL,'initial','2025-01-01','2025-01-01'),
            (82,'C',1,NULL,'initial','2025-01-01','2025-01-01'),
            (82,'Unknown',1,NULL,'initial','2025-01-01','2025-01-01'),
            (82,'Missing',1,NULL,'initial','2025-01-01','2025-01-01'),
            (82,'RoleSkill_Fixture',1,NULL,'initial','2025-01-01','2025-01-01')
          """);
      sql.execute("""
          CREATE TABLE character_status(character_id INTEGER,status_key TEXT,value REAL,source TEXT,
            PRIMARY KEY(character_id,status_key))
          """);
      sql.execute("CREATE TABLE character_progress(character_id INTEGER PRIMARY KEY,tutorial_done INTEGER)");
      sql.execute("INSERT INTO character_progress VALUES(81,1),(82,0)");
      sql.execute("CREATE TABLE tutorial_progress_marker(tutorial_id TEXT PRIMARY KEY,enabled INTEGER)");
      sql.execute("INSERT INTO tutorial_progress_marker VALUES('Auto',1),('Manual',0)");
      sql.execute("""
          CREATE TABLE character_tutorial_state(character_id INTEGER,tutorial_id TEXT,
            PRIMARY KEY(character_id,tutorial_id))
          """);
    }
  }

  private static void ordinarySkillViews(Database db) {
    var skills = new ClassSkillDao(db);
    skills.ensureInitialSkills(81, "Warrior");
    skills.ensureInitialSkills(82, "Warrior");
    require(skills.slotOrderMap(81).isEmpty(), "adjusted slots must not be populated");
    require(skills.slotOrderMap(82).equals(Map.of(1, "A", 2, "B")), "default slots");
    require(skills.transferSkillIds(82, "Warrior").equals(List.of("B", "C")), "exact transfer skill order");
    require(skills.transferSkillIds(82, "").isEmpty(), "blank class");
    require(skills.transferSkillIds(99, "Warrior").isEmpty(), "missing role");
    skills.setSlotOrder(82, "A", 2);
    require(skills.slotOrderMap(82).equals(Map.of(1, "B", 2, "A")), "slot collision swap");
    skills.setSlotOrder(82, "A", 0);
    require(skills.slotOrderMap(82).equals(Map.of(1, "B")), "slot removal");
    skills.ensureInitialSkills(82, "Warrior");
    require(skills.slotOrderMap(82).equals(Map.of(1, "B")), "saved adjustment survives initialization");
    require(skills.slotOrderMap(81).isEmpty(), "second role unaffected");
    System.out.println("ORDINARY_SKILL adjusted/default/swap/clear/reinit/transfer/hole/other role");
  }

  private static void ordinaryStatusViews(Database db) {
    var statuses = new CharacterStatusDao(db);
    require(statuses.all(81).isEmpty(), "empty status");
    statuses.put(81, "FixturePower", 7.5, "fixture");
    statuses.put(82, "FixturePower", 11., null);
    statuses.put(81, "FixturePower", 8.25, "fixture-update");
    require(statuses.all(81).equals(Map.of("FixturePower", 8.25)), "updated status");
    require(statuses.all(82).equals(Map.of("FixturePower", 11.)), "independent status");
    require(statuses.all(99).isEmpty(), "missing status");
    System.out.println("ORDINARY_STATUS empty/update/other/missing role");
  }

  private static void ordinaryTutorialViews(Database db) {
    var tutorial = new CharacterTutorialDao(db);
    var done = tutorial.state(81);
    var open = tutorial.state(82);
    require(done.tutorialDone() && done.managed().equals(Set.of("Auto", "Manual"))
        && done.markers().equals(Set.of("Auto")), "completed auto marker");
    require(!open.tutorialDone() && open.managed().equals(done.managed())
        && open.markers().isEmpty(), "unfinished tutorial");
    require(!tutorial.state(99).tutorialDone() && tutorial.state(99).markers().isEmpty(), "missing progress");
    tutorial.report(82, "Manual");
    tutorial.report(82, "Manual");
    tutorial.report(82, "Custom");
    require(tutorial.state(82).markers().equals(Set.of("Manual", "Custom")), "manual and custom reports");
    require(tutorial.derivedMarkers(82).equals(Set.of("Manual")), "derived marker intersection");
    require(tutorial.state(81).equals(done), "independent tutorial");
    System.out.println("ORDINARY_TUTORIAL done/open/missing/report/replay/custom/derived/other role");
  }

  private static void staticClassCatalog(Path path) throws Exception {
    require(path.getFileName().toString().equals("class-skill-static-only.sqlite")
        && Files.isRegularFile(path), "isolated static projection only");
    try (var db = new org.jfzr.data.Database(path.toString());
        var connection = db.open(); var sql = connection.createStatement()) {
      require(number(connection, "SELECT count(*) FROM owned_class_catalog WHERE marker='static-only'") == 1,
          "unregistered static projection");
      var dao = new org.jfzr.data.dao.ClassSkillDao(db);
      var classes = new java.util.ArrayList<String>();
      try (var rows = sql.executeQuery("SELECT DISTINCT class_code FROM class_skill ORDER BY class_code")) {
        while (rows.next()) {
          classes.add(rows.getString(1));
        }
      }
      require(classes.size() == 32, "original 32 class static catalog");
      int total = 0;
      for (var cls : classes) {
        var rows = dao.listByClass(cls);
        total += rows.size();
        System.out.println("STATIC_SKILL " + cls + " " + rows);
        System.out.println("STATIC_SKILL defaults " + cls + " " + dao.listDefaults(cls));
        System.out.println("STATIC_SKILL mastery " + cls + " " + dao.findSpecial(cls, "mastery"));
        System.out.println("STATIC_SKILL dodge " + cls + " " + dao.findSpecial(cls, "dodge"));
      }
      require(total == 1635 && dao.listByClass("").isEmpty(), "complete original catalog count");
      require(dao.findSpecial(null, "mastery") == null && dao.findSpecial(classes.getFirst(), "other") == null,
          "invalid class or kind");
      System.out.println("STATIC_SKILL all_defaults " + dao.defaultSkillNamesByClass());
    }
  }

  private static void skillEventInstances(Path parent) throws Exception {
    Path dir = Files.createTempDirectory(parent, "owned-skill-events-");
    Path file = dir.resolve("skill-events.db");
    try (var db = new org.jfzr.data.Database(file.toString())) {
      seedEventSchema(db);
      var dao = new org.jfzr.data.dao.SkillInstanceDao(db);
      try {
        dao.value(71, "FixtureSkill", 1);
        throw new AssertionError("ignored skill event identity reported as persisted");
      } catch (IllegalStateException failure) {
        require(failure.getCause() instanceof SQLException
            && failure.getCause().getMessage().contains("Skill event instance was not persisted"),
            "missing explicit ignored event receipt failure");
      }
      try (var connection = db.open(); var sql = connection.createStatement()) {
        require(number(connection, "SELECT count(*) FROM character_protocol_skill") == 0, "partial skill identity");
        require(number(connection, "SELECT count(*) FROM character_skill_event") == 0, "partial event identity");
        sql.execute("DROP TRIGGER rejected_event");
      }
      verifyEventInstances(db, dao);
    } finally {
      for (String suffix : java.util.List.of("", "-wal", "-shm", "-journal")) {
        Files.deleteIfExists(dir.resolve("skill-events.db" + suffix));
      }
      Files.deleteIfExists(dir);
    }
    System.out.println("SKILL_EVENT_IDENTITY ordinary ordering, ignored second event rollback, retry and replay");
  }

  private static void seedEventSchema(org.jfzr.data.Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE Skill(row_id INTEGER PRIMARY KEY,Id TEXT,IsCatalapisSkill TEXT,UseEventOptionInPvp TEXT)");
      sql.execute("INSERT INTO Skill VALUES(1,'FixtureSkill','true','false')");
      sql.execute("""
          CREATE TABLE EventOptionInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,_parent_row_id TEXT,
            SkillLevelRange TEXT,EventOptionIds TEXT,Id TEXT)
          """);
      sql.execute("""
          INSERT INTO EventOptionInfo VALUES(1,'Skill','1','(1,2)','Alpha|Beta|Alpha',''),
            (2,'Skill','1','(3,4)','Gamma',''),(3,'Event','','','','Alpha'),
            (4,'Event','','','','Beta'),(5,'Event','','','','Gamma')
          """);
      sql.execute("""
          CREATE TABLE character_protocol_skill(oid INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER,skill_id TEXT,bonus_point INTEGER DEFAULT 0,bonus_cooldown REAL DEFAULT 0,
            catalapis_consume_count INTEGER,overclock_point INTEGER DEFAULT 0,UNIQUE(character_id,skill_id))
          """);
      sql.execute("""
          CREATE TABLE character_skill_event(serial INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER,skill_id TEXT,event_id TEXT,UNIQUE(character_id,skill_id,event_id))
          """);
      sql.execute("CREATE TRIGGER rejected_event BEFORE INSERT ON character_skill_event WHEN NEW.event_id='Beta'"
          + " BEGIN SELECT RAISE(IGNORE); END");
    }
  }

  private static void verifyEventInstances(org.jfzr.data.Database db,
      org.jfzr.data.dao.SkillInstanceDao dao) throws Exception {
    var actual = dao.value(71, "FixtureSkill", 1);
    require(actual.equals(dao.value(71, "FixtureSkill", 1)) && actual.get("CatalapisConsumeCount").equals(1L),
        "replayed skill changed identity or catalytic count");
    var events = (java.util.List<?>) actual.get("EventOptions");
    require(events.size() == 2, "duplicate or missing authored event");
    for (int index = 0; index < 2; index++) {
      var row = (java.util.Map<?, ?>) ((java.util.Map<?, ?>) events.get(index)).get("Value");
      String id = java.util.List.of("Alpha", "Beta").get(index);
      require(row.get("Hash").equals(Integer.toUnsignedLong(org.jfzr.data.dao.SkillInstanceDao.hash(id)))
          && row.get("SkillLevel").equals(1L) && row.get("UseInPvp").equals(0L)
          && ((Long) row.get("Serial")) > 0, "wrong authored skill event identity");
    }
    require(((java.util.List<?>) dao.value(71, "FixtureSkill", 0).get("EventOptions")).isEmpty(),
        "unlearned skill has events");
    require(((java.util.List<?>) dao.value(71, "FixtureSkill", 3).get("EventOptions")).size() == 1,
        "wrong event level range");
    try (var connection = db.open()) {
      require(number(connection, "SELECT count(*) FROM character_protocol_skill") == 1, "duplicate instance");
      require(number(connection, "SELECT count(*) FROM character_skill_event") == 3, "duplicate event or wrong range");
    }
  }

}
