// 【模块职责】用两个独立临时 SQLite 库对照公会的成员事务和角色的装备视图。
// 【上游入口与下游输出】传入新的工作目录；同一测试类可在改动前后 JAR 分别运行并比较结果。
// 【线程模型与不变量】不访问线上库；失败发生在第二个写动作，前一步和另一角色的申请都须完整保留。
// 【安全修改指南】只使用普通游戏入口和合成角色、道具数据；不改变既有角色权限、返回码或装备顺序。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.GuildMigration;

public final class Phase18GuildEquipmentParity {
  private Phase18GuildEquipmentParity() {}

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static void sql(Database db, String... commands) throws Exception {
    try (var c = db.open(); var s = c.createStatement()) {
      for (String command : commands) {
        s.execute(command);
      }
    }
  }

  private static int count(Database db, String query) throws Exception {
    try (var c = db.open();
        var s = c.createStatement();
        var rows = s.executeQuery(query)) {
      check(rows.next(), "missing expected count");
      return rows.getInt(1);
    }
  }

  private static void seed(Database db) throws Exception {
    sql(db, "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,guild_id,promotion,master_character_id,"
            + "level,capacity,novice,hidden,notice_title,notice_content,notice_writer,notice_time)",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,grade,joined_at)",
        "CREATE TABLE guild_application(guild_id INTEGER,character_id INTEGER,memo,created_at,"
            + "PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE guild_invitation(character_id INTEGER)",
        "CREATE TABLE character_protocol_identity(character_id INTEGER,player_serial INTEGER)",
        "CREATE TABLE guild_rule(key,value)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot,equip_id INTEGER)",
        "INSERT INTO game_guild VALUES(1,'TEST','',10,1,8,0,0,'','','',0)",
        "INSERT INTO guild_member VALUES(10,1,'MASTER',0)",
        "INSERT INTO guild_rule VALUES('MaxApplicantCount','8')",
        "INSERT INTO character_equipment VALUES(21,'HEAD',202),(21,'MAIN_WEAPON',201),"
            + "(22,'MAIN_WEAPON',301),(21,'EVENT_WEAPON',203)");
  }

  private static void guild(Database db) throws Exception {
    var store = new GuildDao(db);
    check(store.find(1, "").id().equals("TEST"), "lookup changed the guild");
    check(store.apply(21, 1, "TEST", "first").changed(), "first applicant");
    check(store.apply(22, 1, "TEST", "second").changed(), "second applicant");
    check(store.approve(22, "TEST", 21, true).result() == 5, "only the guild officer approves");
    sql(db, "CREATE TRIGGER stop_clear BEFORE DELETE ON guild_application "
        + "BEGIN SELECT RAISE(ABORT,'fixture late failure'); END");
    boolean failed = false;
    try {
      store.approve(10, "TEST", 21, true);
    } catch (IllegalStateException failure) {
      failed = failure.getCause() != null;
    }
    check(failed && store.current(21) == null, "member insert must roll back");
    check(count(db, "SELECT COUNT(*) FROM guild_application") == 2, "requests survived failure");
    sql(db, "DROP TRIGGER stop_clear");
    var accepted = store.approve(10, "TEST", 21, true);
    check(accepted.result() == 0 && accepted.target() == 21, "approved wrong character");
    check(store.current(21).oid() == 1 && store.current(22) == null, "membership owner mismatch");
    check(count(db, "SELECT COUNT(*) FROM guild_application WHERE character_id=22") == 1,
        "another character lost its application");
  }

  private static void equipment(Database db) {
    var store = new EquipmentDao(db);
    check(store.mainWeaponId(21) == 201L && store.mainWeaponId(22) == 301L, "gear owner mismatch");
    check(store.equipIdOf(22, "HEAD") == null, "missing slot changed to an item");
    check(store.equipIds(21).equals(List.of(201, 203, 202)), "source ordering changed");
    check(store.equipIds(22).equals(List.of(301)), "a second owner's equipment leaked");
  }

  private static void restartSeeds(Database db, Path resources) throws Exception {
    sql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER NOT NULL)",
        "INSERT INTO game_character VALUES(10,5),(20,70)",
        "CREATE TABLE locale_text(key TEXT PRIMARY KEY,zh TEXT NOT NULL)");
    var xml = QuestRulesDao.document(resources.resolve("Common/Database/GuildInfo.xml"));
    var guild = (org.w3c.dom.Element) xml.getElementsByTagName("GuildInfo").item(0);
    var novice = QuestRulesDao.read(guild).child("NoviceGuild");
    try (var connection = db.open(); var text = connection.prepareStatement("INSERT INTO locale_text VALUES(?,?)")) {
      for (String field : List.of("GuildName", "GuildMasterName", "NoticeTitle", "NoticeDesc")) {
        text.setString(1, novice.value(field));
        text.setString(2, "test-" + field);
        text.executeUpdate();
      }
    }
  }

  private static void ordinaryRestarts(Path root, Path resources) throws Exception {
    try (var db = new Database(root.resolve("guild-boot.db").toString())) {
      restartSeeds(db, resources);
      GuildMigration.apply(db, resources.toString());
      int first = count(db, "SELECT seq FROM sqlite_sequence WHERE name='game_guild'");
      check(count(db, "SELECT COUNT(*) FROM game_guild WHERE novice=1") == 1, "one novice guild");
      check(count(db, "SELECT COUNT(*) FROM guild_member WHERE character_id=10") == 1, "new player joins");
      check(count(db, "SELECT COUNT(*) FROM character_novice_guild WHERE character_id=20 AND state='LEAVED'") == 1,
          "higher level player is not pulled back into the novice guild");
      sql(db, "UPDATE game_guild SET notice_title='local-edit' WHERE novice=1",
          "UPDATE guild_rule SET value='246' WHERE key='MaxPromotion'");
      for (int restart = 0; restart < 3; restart++) {
        GuildMigration.apply(db, resources.toString());
      }
      int last = count(db, "SELECT seq FROM sqlite_sequence WHERE name='game_guild'");
      System.out.println("ordinary guild sequence first=" + first + " afterThreeRestarts=" + last);
      check(first == last, "restarting the server must not allocate an unused guild identity");
      check(count(db, "SELECT COUNT(*) FROM game_guild WHERE notice_title='local-edit'") == 1, "notice preserved");
      check(count(db, "SELECT value FROM guild_rule WHERE key='MaxPromotion'") == 246, "custom rule preserved");
      sql(db, "INSERT INTO game_guild(guild_id,capacity) VALUES('ordinary-next',24)");
      check(count(db, "SELECT id FROM game_guild WHERE guild_id='ordinary-next'") == first + 1, "next normal guild id");
    }
    System.out.println("PASS ordinary guild bootstrap: repeated migration, next id, roster, existing edits");
  }

  private static void recoverPartialClassDefaults(Path root) throws Exception {
    try (var db = new Database(root.resolve("ordinary-class-defaults.sqlite").toString())) {
      sql(db, "CREATE TABLE ClassInfo(ClassType INTEGER,Id TEXT,DefaultEquipment_key TEXT,"
              + "DefaultEquipment_value_key TEXT,DefaultEquipment_value_value TEXT)",
          "CREATE TABLE class_default_equipment(class_type INTEGER,class_code TEXT,slot TEXT,item_id TEXT,grade TEXT)",
          "INSERT INTO class_default_equipment VALUES(710,'local','HEAD','kept','custom')",
          "INSERT INTO ClassInfo VALUES(710,'test.one','HEAD|MAIN_WEAPON','source-head|blade','LOW|HIGH'),"
              + "(711,'test.two','HEAD','hood','LOW'),"
              + "(712,'bad.shape','HEAD|BODY','ignored','LOW'),(713,'empty','','','')");
      for (int boot = 0; boot < 3; boot++) {
        org.jfzr.data.EquipmentMigration.apply(db, root.toString());
        check(count(db, "SELECT count(*) FROM class_default_equipment WHERE class_type=710 "
            + "AND slot='HEAD' AND item_id='kept' AND grade='custom'") == 1, "local default overwritten");
        check(count(db, "SELECT count(*) FROM class_default_equipment WHERE class_type=710 "
            + "AND slot='MAIN_WEAPON' AND item_id='blade' AND grade='HIGH'") == 1,
            "missing slot after partial migration");
        check(count(db, "SELECT count(*) FROM class_default_equipment WHERE class_type=711 "
            + "AND slot='HEAD' AND item_id='hood'") == 1, "unrelated class not restored");
        check(count(db, "SELECT count(*) FROM class_default_equipment") == 3, "duplicates or invalid arrays installed");
        sql(db, "DELETE FROM class_default_equipment WHERE class_type=711");
      }
    }
    System.out.println("PASS class default repair: kept edits, filled gaps, idempotent restart");
  }

  private static void verifyStaticClassCatalog(Path file) throws Exception {
    check(Files.isRegularFile(file), "provide a new isolated ClassInfo projection, not an installed database");
    try (var db = new Database(file.toString())) {
      check(count(db, "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name NOT IN "
          + "('ClassInfo','expected_class_defaults','class_default_equipment')") == 0,
          "not a fresh class-only projection");
      int expected = count(db, "SELECT count(*) FROM expected_class_defaults");
      check(expected > 1, "projection needs independent authored defaults");
      org.jfzr.data.EquipmentMigration.apply(db, file.toAbsolutePath().getParent().toString());
      String fields = "class_type,class_code,slot,item_id,grade";
      String source = "SELECT " + fields + " FROM expected_class_defaults";
      String materialized = "SELECT " + fields + " FROM class_default_equipment";
      check(count(db, "SELECT count(*) FROM (" + source + " EXCEPT " + materialized + ")") == 0, "missing authored row");
      check(count(db, "SELECT count(*) FROM (" + materialized + " EXCEPT " + source + ")") == 0, "extra default row");
      check(count(db, "SELECT count(*) FROM class_default_equipment") == expected, "duplicate authored defaults");
      System.out.println("PASS exact source projection: " + expected + " class defaults; no role records used");
    }
  }

  private static void departureSchema(Database db) throws Exception {
    sql(db, "CREATE TABLE StageInfo(row_id INTEGER PRIMARY KEY,Id TEXT,StageType TEXT)",
        "CREATE TABLE Sector(_parent_table TEXT,_parent_row_id TEXT,Id TEXT)",
        "CREATE TABLE character_dungeon_entry(id INTEGER PRIMARY KEY,character_id INTEGER,stage_id TEXT,"
            + "difficulty TEXT,origin_village TEXT,origin_sector TEXT,origin_x REAL,origin_y REAL,origin_z REAL)",
        "CREATE TABLE write_log(note TEXT)", "INSERT INTO StageInfo VALUES(1,'Harbor','VILLAGE'),(2,'Field','STAGE')",
        "INSERT INTO Sector VALUES('StageInfo','1','Pier'),('StageInfo','2','Gate')");
  }

  private static void departure(Path folder, String mode) throws Exception {
    try (var db = new Database(folder.resolve("departure.sqlite").toString())) {
      departureSchema(db);
      var service = new StageLicenseDao(db);
      var hit = new StageLicenseDao.ReturnPoint(77, "Harbor", "Pier", 1.25f, 0f, -2.5f);
      service.recordEntry(77, "Trial", "Normal", "Harbor", hit);
      check(hit.equals(service.latestOriginPoint(77, "Harbor")), "unchanged authored departure");
      check(service.latestOriginPoint(78, "Harbor") == null, "another role's return point");
      if (!mode.equals("departure-text")) {
        sql(db, "CREATE TRIGGER skip_entry BEFORE INSERT ON character_dungeon_entry "
            + "BEGIN INSERT INTO write_log VALUES('late'); SELECT RAISE(IGNORE); END");
        try {
          service.recordEntry(77, "Trial", "Normal", "Field");
          throw new AssertionError("ignored departure reported as recorded");
        } catch (IllegalStateException failure) {
          check(failure.getCause() instanceof java.sql.SQLException, "lost departure failure");
        }
        check(count(db, "SELECT count(*) FROM write_log") == 0, "unrecorded departure committed a side effect");
        check("Harbor".equals(service.latestOriginVillage(77)), "previous village lost");
        sql(db, "DROP TRIGGER skip_entry");
      }
      sql(db, "UPDATE character_dungeon_entry SET origin_x='not-a-number'");
      check(service.latestOriginPoint(77, "Harbor") == null, "malformed SQLite text became a real zero");
      service.recordEntry(77, "Trial", "Normal", "Harbor", hit);
      check(hit.equals(service.latestOriginPoint(77, "Harbor")), "valid next departure not recovered");
      var invalidStage = new StageLicenseDao.ReturnPoint(77, "Field", "Gate", 1, 2, 3);
      service.recordEntry(77, "Trial", "Normal", "Field", invalidStage);
      check(service.latestOriginPoint(77, "Harbor") == null, "borrowed an older point across villages");
      check(service.latestOriginPoint(77, "Field") == null, "accepted a non-village sector");
      System.out.println("DEPARTURE real SQLite: finite origin, ignored write+side effects, text, retry, owners and sectors");
    }
  }

  private static void presetSchema(Database db) throws Exception {
    sql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,delete_at INTEGER)",
        "CREATE TABLE equipment_slot_map(slot_index INTEGER,inventory_tab TEXT,equip_tab TEXT,enabled INTEGER,"
            + "tab_index INTEGER,slot TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,instance_id INTEGER)",
        "CREATE TABLE character_inventory(id INTEGER,character_id INTEGER,equipped INTEGER,stack_count INTEGER,"
            + "item_serial INTEGER,item_serial_hi INTEGER,item_id TEXT)",
        "INSERT INTO game_character VALUES(77,8,NULL),(78,9,NULL)",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE',4)",
        "INSERT INTO equipment_slot_map VALUES(0,'EQUIPMENT_TAB','BASIC',1,0,'HEAD'),"
            + "(1,'EQUIPMENT_TAB','BASIC',1,0,'BODY')",
        "INSERT INTO character_inventory VALUES(11,77,1,1,1001,0,'hat'),(12,77,1,1,1002,0,'shirt')");
  }

  private static void presets(Path folder, String scenario) throws Exception {
    var rules = new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 1, 0);
    var owner = new EquipmentPresetDao.Owner(8, 77);
    String flag = "jfzr.p14.ordinaryEquipmentPresets";
    String prior = System.getProperty(flag);
    System.setProperty(flag, "true");
    try (var db = new Database(folder.resolve("presets.sqlite").toString(), rules)) {
      presetSchema(db);
      var store = new EquipmentPresetDao(db);
      check(store.save(owner, 1).isEmpty(), "genuinely empty preset");
      verifyPresetWrites(db, store, owner, scenario);
    } finally {
      if (prior == null) {
        System.clearProperty(flag);
      } else {
        System.setProperty(flag, prior);
      }
    }
  }

  private static void expectPresetFailure(EquipmentPresetDao store, EquipmentPresetDao.Owner owner, int slot)
      throws Exception {
    try {
      store.save(owner, slot);
      throw new AssertionError("ignored preset write returned a saved layout");
    } catch (java.sql.SQLException | IllegalArgumentException expected) {
      check(expected.getMessage() != null, "missing write failure");
    }
  }

  private static void verifyPresetWrites(Database db, EquipmentPresetDao store, EquipmentPresetDao.Owner owner,
      String scenario) throws Exception {
    String size = "SELECT count(*) FROM p14_ordinary_preset_slot WHERE character_id=77 AND preset=1";
    if (scenario.equals("preset-header") || scenario.equals("all")) {
      sql(db, "CREATE TRIGGER no_header BEFORE INSERT ON p14_ordinary_preset BEGIN SELECT RAISE(IGNORE); END");
      expectPresetFailure(store, owner, 2);
      check(count(db, "SELECT count(*) FROM p14_ordinary_preset WHERE preset=2") == 0, "ignored header persisted");
      sql(db, "DROP TRIGGER no_header");
      check(store.save(owner, 2).isEmpty(), "retry after missing header");
    }
    sql(db, "INSERT INTO character_equipment VALUES(77,'HEAD',11),(77,'BODY',12)");
    var both = List.of(new EquipmentPresetDao.Slot(0, 1001), new EquipmentPresetDao.Slot(1, 1002));
    check(store.save(owner, 1).equals(both), "two selected ordinary items");
    sql(db, "DELETE FROM character_equipment WHERE slot='BODY'");
    if (scenario.equals("preset-insert") || scenario.equals("all")) {
      sql(db, "CREATE TRIGGER no_insert BEFORE INSERT ON p14_ordinary_preset_slot BEGIN SELECT RAISE(IGNORE); END");
      expectPresetFailure(store, owner, 1);
      check(count(db, size) == 2, "old snapshot lost after ignored replacement");
      sql(db, "DROP TRIGGER no_insert");
    }
    if (scenario.equals("preset-delete") || scenario.equals("all")) {
      sql(db, "CREATE TRIGGER no_delete BEFORE DELETE ON p14_ordinary_preset_slot WHEN old.slot=1 "
          + "BEGIN SELECT RAISE(IGNORE); END");
      expectPresetFailure(store, owner, 1);
      check(count(db, size) == 2, "old snapshot lost after incomplete removal");
      sql(db, "DROP TRIGGER no_delete");
    }
    check(store.save(owner, 1).equals(List.of(both.getFirst())) && count(db, size) == 1, "clean replacement retry");
    check(count(db, size + " AND slot=0 AND uid=1001") == 1, "wrong UID committed on retry");
    System.out.println("PRESET real SQLite: first header, ignored slot insert/delete, old snapshot, exact retry");
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && "--ordinary-class-defaults".equals(args[0])) {
      verifyStaticClassCatalog(Path.of(args[1]));
      return;
    }
    if (args.length == 3 && "--ordinary-guild-restart".equals(args[0])) {
      ordinaryRestarts(Files.createDirectory(Path.of(args[1])), Path.of(args[2]));
      return;
    }
    if (args.length == 3 && "--ordinary-persistence".equals(args[0])) {
      var folder = Files.createDirectory(Path.of(args[1]));
      if (args[2].startsWith("departure-")) {
        departure(folder, args[2]);
      } else {
        presets(folder, args[2]);
      }
      return;
    }
    var root = Files.createDirectory(Path.of(args[0]));
    departure(root, "all");
    presets(root, "all");
    try (var db = new Database(root.resolve("isolated.db").toString())) {
      seed(db);
      guild(db);
      equipment(db);
    }
    recoverPartialClassDefaults(root);
    System.out.println("guild: two applicants; officer rule; atomic rollback; one approval; owners isolated");
    System.out.println("gear: two owners; 201,203,202 / 301; absent slot stays null");
  }
}
