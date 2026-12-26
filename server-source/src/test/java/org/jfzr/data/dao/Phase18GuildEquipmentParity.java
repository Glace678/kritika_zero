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

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && "--ordinary-class-defaults".equals(args[0])) {
      verifyStaticClassCatalog(Path.of(args[1]));
      return;
    }
    if (args.length == 3 && "--ordinary-guild-restart".equals(args[0])) {
      ordinaryRestarts(Files.createDirectory(Path.of(args[1])), Path.of(args[2]));
      return;
    }
    var root = Files.createDirectory(Path.of(args[0]));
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
