// 【模块职责】用两个独立临时 SQLite 库对照公会的成员事务和角色的装备视图。
// 【上游入口与下游输出】传入新的工作目录；同一测试类可在改动前后 JAR 分别运行并比较结果。
// 【线程模型与不变量】不访问线上库；失败发生在第二个写动作，前一步和另一角色的申请都须完整保留。
// 【安全修改指南】只使用普通游戏入口和合成角色、道具数据；不改变既有角色权限、返回码或装备顺序。
package org.jfzr.data.dao;

import static org.jfzr.testing.GameAssertions.require;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.GuildMigration;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

public final class Phase18GuildEquipmentParity {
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
      require(rows.next(), "missing expected count");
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
    require(store.find(1, "").id().equals("TEST"), "lookup changed the guild");
    require(store.apply(21, 1, "TEST", "first").changed(), "first applicant");
    require(store.apply(22, 1, "TEST", "second").changed(), "second applicant");
    require(store.approve(22, "TEST", 21, true).result() == 5, "only the guild officer approves");
    sql(db, "CREATE TRIGGER stop_clear BEFORE DELETE ON guild_application "
        + "BEGIN SELECT RAISE(ABORT,'fixture late failure'); END");
    boolean failed = false;
    try {
      store.approve(10, "TEST", 21, true);
    } catch (IllegalStateException failure) {
      failed = failure.getCause() != null;
    }
    require(failed && store.current(21) == null, "member insert must roll back");
    require(count(db, "SELECT COUNT(*) FROM guild_application") == 2, "requests survived failure");
    sql(db, "DROP TRIGGER stop_clear");
    var accepted = store.approve(10, "TEST", 21, true);
    require(accepted.result() == 0 && accepted.target() == 21, "approved wrong character");
    require(store.current(21).oid() == 1 && store.current(22) == null, "membership owner mismatch");
    require(count(db, "SELECT COUNT(*) FROM guild_application WHERE character_id=22") == 1,
        "another character lost its application");
  }

  private static void creationSetup(Database db) throws Exception {
    sql(db, "CREATE TABLE game_guild(id INTEGER PRIMARY KEY,guild_id TEXT UNIQUE,promotion,"
            + "master_character_id,level DEFAULT 1,capacity,novice DEFAULT 0,hidden DEFAULT 0,"
            + "notice_title DEFAULT '',notice_content DEFAULT '',notice_writer DEFAULT '',notice_time DEFAULT 0)",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER,grade,joined_at)",
        "CREATE TABLE guild_application(guild_id INTEGER,character_id INTEGER,memo,created_at,"
            + "PRIMARY KEY(guild_id,character_id))",
        "CREATE TABLE guild_invitation(character_id INTEGER)",
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,level INTEGER,gold INTEGER)",
        "CREATE TABLE guild_rule(key,value)",
        "INSERT INTO game_character VALUES(21,25,1000),(22,5,1000),(23,25,10)",
        "INSERT INTO guild_rule VALUES('MaxGuildIdLength','12'),('MaxPromotion','32'),"
            + "('GuildCreatableLevel','20'),('CostToCreateGuild','100'),"
            + "('DefaultMaxGuildMember','8'),('MaxApplicantCount','8')");
  }

  private static void expectOrdinaryFailure(Runnable action) {
    try {
      action.run();
      throw new AssertionError("ordinary guild persistence returned false success");
    } catch (IllegalStateException failure) {
      require(failure.getCause() instanceof java.sql.SQLException, "underlying SQLite failure lost");
    }
  }

  private static void verifyOrdinaryCreationLedger(Database db, GuildDao store, long guildOid) throws Exception {
    String key = "guild:creation:gold:" + guildOid;
    require(count(db, "SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=4224 AND request_key='" + key + "'") == 1,
        "missing non-solo guild creation ledger tx");
    require(count(db, "SELECT count(*) FROM economy_double_entry_journal j JOIN economy_ledger_tx t ON t.tx_id=j.tx_id "
        + "WHERE t.request_key='" + key + "' AND j.reason_opcode=4224 AND j.source_account='character:21' "
        + "AND j.sink_account='system:guild_creation' AND j.asset_type='GOLD' AND j.item_uid=0 "
        + "AND j.side=-1 AND j.delta_amount=-100 AND j.balance_after=900") == 1,
        "missing non-solo guild creation debit leg");
    require(count(db, "SELECT count(*) FROM economy_double_entry_journal j JOIN economy_ledger_tx t ON t.tx_id=j.tx_id "
        + "WHERE t.request_key='" + key + "' AND j.reason_opcode=4224 AND j.source_account='character:21' "
        + "AND j.sink_account='system:guild_creation' AND j.asset_type='GOLD' AND j.item_uid=0 "
        + "AND j.side=1 AND j.delta_amount=100 AND j.balance_after=100") == 1,
        "missing non-solo guild creation credit leg");
    sql(db, "INSERT INTO game_character VALUES(24,25,500)");
    require(store.create(24, "Practice", "memo").result() == 4, "duplicate guild name rejected");
    require(store.create(23, "PoorGuild", "memo").result() == 5, "insufficient gold rejected");
    require(count(db, "SELECT gold FROM game_character WHERE id=24") == 500, "duplicate failure changed gold");
    require(count(db, "SELECT gold FROM game_character WHERE id=23") == 10, "insufficient gold failure changed gold");
    sql(db, "UPDATE guild_rule SET value='0' WHERE key='CostToCreateGuild'");
    var free = store.create(24, "FreeGuild", "memo");
    require(free.changed() && free.result() == 0, "free guild creation");
    require(count(db, "SELECT gold FROM game_character WHERE id=24") == 500, "free creation debited gold");
    require(count(db, "SELECT count(*) FROM economy_ledger_tx") == 1, "failed or free creation wrote ledger tx");
    require(count(db, "SELECT count(*) FROM economy_double_entry_journal") == 2,
        "failed or free creation wrote journal rows");
  }

  private static void ordinaryCreate(Path root, String mode) throws Exception {
    try (var db = new Database(root.resolve("owned-guild-creation.db").toString())) {
      require(!db.solo().enabled() && UnifiedGameLedgerRepository.enabled(),
          "ordinary creation test requires non-solo mode with unified ledger enabled");
      creationSetup(db);
      var store = new GuildDao(db);
      if (mode.equals("normal")) {
        require(store.create(21, " BAD", "memo").result() == 3, "invalid name");
        require(store.create(21, "abcdefghijklz", "memo").result() == 10, "name limit");
        require(store.create(21, "Practice", "x".repeat(33)).result() == 11, "promotion limit");
        require(store.create(99, "Practice", "memo").result() == 1, "unknown role");
        require(store.create(22, "Practice", "memo").result() == 6, "original level rule");
        require(store.create(23, "Practice", "memo").result() == 5, "original cost rule");
        require(count(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_ledger_tx'") == 0,
            "rejected creations initialized ledger");
      } else {
        String fault = switch (mode) {
          case "fee-rewrite" -> "CREATE TRIGGER fault AFTER UPDATE OF gold ON game_character"
              + " BEGIN UPDATE game_character SET gold=old.gold WHERE id=new.id; END";
          case "promotion-rewrite" -> "CREATE TRIGGER fault AFTER INSERT ON game_guild"
              + " BEGIN UPDATE game_guild SET promotion='changed' WHERE id=new.id; END";
          case "capacity-rewrite" -> "CREATE TRIGGER fault AFTER INSERT ON game_guild"
              + " BEGIN UPDATE game_guild SET capacity=1 WHERE id=new.id; END";
          default -> throw new IllegalArgumentException(mode);
        };
        sql(db, fault);
        expectOrdinaryFailure(() -> store.create(21, "Practice", "memo"));
        require(count(db, "SELECT gold FROM game_character WHERE id=21") == 1000, "failed debit changed balance");
        require(count(db, "SELECT count(*) FROM game_guild") == 0, "failed creation left guild");
        require(count(db, "SELECT count(*) FROM guild_member") == 0, "failed creation left member");
        require(count(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_ledger_tx'") == 0,
            "rolled-back creation left ledger");
        sql(db, "DROP TRIGGER fault");
      }
      var created = store.create(21, "Practice", "memo");
      require(created.changed() && created.result() == 0 && created.guild().capacity() == 8, "normal creation");
      require(store.create(21, "Practice", "memo").result() == 8, "creation replay");
      require(count(db, "SELECT gold FROM game_character WHERE id=21") == 900, "exactly one debit");
      require(count(db, "SELECT count(*) FROM guild_member") == 1, "exactly one membership");
      require(count(db, "SELECT gold FROM game_character WHERE id=22") == 1000, "another role changed");
      verifyOrdinaryCreationLedger(db, store, created.guild().oid());
      System.out.println("PASS ordinary guild creation " + mode);
    }
  }

  private static void ordinaryApplication(Path root, String mode) throws Exception {
    try (var db = new Database(root.resolve("owned-guild-application.db").toString())) {
      seed(db);
      var store = new GuildDao(db);
      require(store.apply(22, 1, "TEST", "other").changed(), "another applicant");
      boolean replacement = mode.equals("application-rewrite");
      if (replacement) {
        require(store.apply(21, 1, "TEST", "first").changed(), "initial application");
      }
      String trigger = replacement
          ? "CREATE TRIGGER fault AFTER UPDATE ON guild_application WHEN new.character_id=21"
              + " BEGIN UPDATE guild_application SET memo=old.memo WHERE character_id=21; END"
          : "CREATE TRIGGER fault BEFORE INSERT ON guild_application WHEN new.character_id=21"
              + " BEGIN SELECT RAISE(IGNORE); END";
      sql(db, trigger);
      expectOrdinaryFailure(() -> store.apply(21, 1, "TEST", "latest"));
      require(count(db, "SELECT count(*) FROM guild_application WHERE character_id=21") == (replacement ? 1 : 0),
          "failed application changed row count");
      if (replacement) {
        require(count(db, "SELECT count(*) FROM guild_application WHERE character_id=21 AND memo='first'") == 1,
            "failed replacement lost last memo");
      }
      sql(db, "DROP TRIGGER fault");
      require(store.apply(21, 1, "TEST", "latest").changed(), "retry");
      require(count(db, "SELECT count(*) FROM guild_application WHERE character_id=21 AND memo='latest'") == 1,
          "memo not persisted");
      require(count(db, "SELECT count(*) FROM guild_application WHERE character_id=22 AND memo='other'") == 1,
          "unrelated applicant changed");
      System.out.println("PASS ordinary guild application " + mode);
    }
  }

  private static void equipment(Database db) {
    var store = new EquipmentDao(db);
    require(store.mainWeaponId(21) == 201L && store.mainWeaponId(22) == 301L, "gear owner mismatch");
    require(store.equipIdOf(22, "HEAD") == null, "missing slot changed to an item");
    require(store.equipIds(21).equals(List.of(201, 203, 202)), "source ordering changed");
    require(store.equipIds(22).equals(List.of(301)), "a second owner's equipment leaked");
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
      require(count(db, "SELECT COUNT(*) FROM game_guild WHERE novice=1") == 1, "one novice guild");
      require(count(db, "SELECT COUNT(*) FROM guild_member WHERE character_id=10") == 1, "new player joins");
      require(count(db, "SELECT COUNT(*) FROM character_novice_guild WHERE character_id=20 AND state='LEAVED'") == 1,
          "higher level player is not pulled back into the novice guild");
      sql(db, "UPDATE game_guild SET notice_title='local-edit' WHERE novice=1",
          "UPDATE guild_rule SET value='246' WHERE key='MaxPromotion'");
      for (int restart = 0; restart < 3; restart++) {
        GuildMigration.apply(db, resources.toString());
      }
      int last = count(db, "SELECT seq FROM sqlite_sequence WHERE name='game_guild'");
      System.out.println("ordinary guild sequence first=" + first + " afterThreeRestarts=" + last);
      require(first == last, "restarting the server must not allocate an unused guild identity");
      require(count(db, "SELECT COUNT(*) FROM game_guild WHERE notice_title='local-edit'") == 1, "notice preserved");
      require(count(db, "SELECT value FROM guild_rule WHERE key='MaxPromotion'") == 246, "custom rule preserved");
      sql(db, "INSERT INTO game_guild(guild_id,capacity) VALUES('ordinary-next',24)");
      require(count(db, "SELECT id FROM game_guild WHERE guild_id='ordinary-next'") == first + 1, "next normal guild id");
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
        require(count(db, "SELECT count(*) FROM class_default_equipment WHERE class_type=710 "
            + "AND slot='HEAD' AND item_id='kept' AND grade='custom'") == 1, "local default overwritten");
        require(count(db, "SELECT count(*) FROM class_default_equipment WHERE class_type=710 "
            + "AND slot='MAIN_WEAPON' AND item_id='blade' AND grade='HIGH'") == 1,
            "missing slot after partial migration");
        require(count(db, "SELECT count(*) FROM class_default_equipment WHERE class_type=711 "
            + "AND slot='HEAD' AND item_id='hood'") == 1, "unrelated class not restored");
        require(count(db, "SELECT count(*) FROM class_default_equipment") == 3, "duplicates or invalid arrays installed");
        sql(db, "DELETE FROM class_default_equipment WHERE class_type=711");
      }
    }
    System.out.println("PASS class default repair: kept edits, filled gaps, idempotent restart");
  }

  private static void verifyStaticClassCatalog(Path file) throws Exception {
    require(Files.isRegularFile(file), "provide a new isolated ClassInfo projection, not an installed database");
    try (var db = new Database(file.toString())) {
      require(count(db, "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name NOT IN "
          + "('ClassInfo','expected_class_defaults','class_default_equipment')") == 0,
          "not a fresh class-only projection");
      int expected = count(db, "SELECT count(*) FROM expected_class_defaults");
      require(expected > 1, "projection needs independent authored defaults");
      org.jfzr.data.EquipmentMigration.apply(db, file.toAbsolutePath().getParent().toString());
      String fields = "class_type,class_code,slot,item_id,grade";
      String source = "SELECT " + fields + " FROM expected_class_defaults";
      String materialized = "SELECT " + fields + " FROM class_default_equipment";
      require(count(db, "SELECT count(*) FROM (" + source + " EXCEPT " + materialized + ")") == 0, "missing authored row");
      require(count(db, "SELECT count(*) FROM (" + materialized + " EXCEPT " + source + ")") == 0, "extra default row");
      require(count(db, "SELECT count(*) FROM class_default_equipment") == expected, "duplicate authored defaults");
      System.out.println("PASS exact source projection: " + expected + " class defaults; no role records used");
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
    try {
      try (var db = new Database(folder.resolve("presets.sqlite").toString(), rules)) {
        presetSchema(db);
        var store = new EquipmentPresetDao(db);
        require(store.save(owner, 1).isEmpty(), "genuinely empty preset");
        verifyPresetWrites(db, store, owner, scenario);
      }
      if (scenario.equals("all") || scenario.equals("preset-expire")) {
        verifyPresetExpiry(folder, rules, owner);
      }
    } finally {
      if (prior == null) {
        System.clearProperty(flag);
      } else {
        System.setProperty(flag, prior);
      }
    }
  }

  private static void presetExpirySchema(Database db) throws Exception {
    sql(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,"
            + "class_id INTEGER,level INTEGER,delete_at INTEGER)",
        "CREATE TABLE ClassInfo(ClassType TEXT,EquipCategories TEXT)",
        "CREATE TABLE ItemInfo(row_id INTEGER,Id TEXT,EquipInfo_EquipPart TEXT,"
            + "EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT)",
        "CREATE TABLE equipment_slot_map(slot_index INTEGER,inventory_tab TEXT,equip_tab TEXT,"
            + "enabled INTEGER,tab_index INTEGER,slot TEXT,required_unlock TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,"
            + "CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,"
            + "instance_id INTEGER,source TEXT,updated_at TEXT)",
        "CREATE TABLE character_inventory(id INTEGER,character_id INTEGER,tab INTEGER,"
            + "slot_index INTEGER,slot_key INTEGER,item_row_id INTEGER,item_id TEXT,"
            + "stack_count INTEGER,option_choice TEXT,equipped INTEGER,item_serial INTEGER,"
            + "item_serial_hi INTEGER,expire_time TEXT)",
        "INSERT INTO game_character VALUES(77,8,1,50,NULL)",
        "INSERT INTO ClassInfo VALUES('1','EQ')",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,1,0,'GeneralInfo_CN.xml')",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE',4)",
        "INSERT INTO equipment_slot_map VALUES(0,'EQUIPMENT_TAB','BASIC',1,0,'HEAD',''),"
            + "(1,'EQUIPMENT_TAB','BASIC',1,0,'BODY',''),"
            + "(2,'EQUIPMENT_TAB','BASIC',1,0,'MAIN_WEAPON',''),"
            + "(3,'EQUIPMENT_TAB','BASIC',1,0,'GLOVES',''),"
            + "(4,'EQUIPMENT_TAB','BASIC',1,0,'SHOES','')",
        "INSERT INTO ItemInfo VALUES(101,'hat_exp','HEAD','EQ','(1,70)',''),"
            + "(102,'shirt_fut','BODY','EQ','(1,70)',''),"
            + "(103,'blade_perm','MAIN_WEAPON','EQ','(1,70)',''),"
            + "(104,'glove_empty','GLOVES','EQ','(1,70)',''),"
            + "(105,'shoe_bad','SHOES','EQ','(1,70)','')",
        "INSERT INTO character_inventory VALUES"
            + "(21,77,4,-1,0,101,'hat_exp',1,'',1,2001,0,'2020-01-01 00:00:00'),"
            + "(22,77,4,-1,0,102,'shirt_fut',1,'',1,2002,0,'2099-01-01 00:00:00'),"
            + "(23,77,4,-1,0,103,'blade_perm',1,'',1,2003,0,NULL),"
            + "(24,77,4,-1,0,104,'glove_empty',1,'',1,2004,0,''),"
            + "(25,77,4,-1,0,105,'shoe_bad',1,'',1,2005,0,'invalid-time')",
        "INSERT INTO character_equipment VALUES(77,'HEAD',101,21,'seed',''),"
            + "(77,'BODY',102,22,'seed',''),(77,'MAIN_WEAPON',103,23,'seed',''),"
            + "(77,'GLOVES',104,24,'seed',''),(77,'SHOES',105,25,'seed','')");
  }

  private static void verifyPresetExpiry(
      Path folder, org.jfzr.balance.SoloBalance rules, EquipmentPresetDao.Owner owner)
      throws Exception {
    Path expiryDb = folder.resolve("presets-expiry.sqlite");
    try (var db = new Database(expiryDb.toString(), rules)) {
      presetExpirySchema(db);
      var store = new EquipmentPresetDao(db);
      var saved1 = store.save(owner, 1);
      var expected1 = List.of(
          new EquipmentPresetDao.Slot(1, 2002),
          new EquipmentPresetDao.Slot(2, 2003),
          new EquipmentPresetDao.Slot(3, 2004));
      require(saved1.equals(expected1), "save must filter expired and malformed worn items");
      verifyPresetExpiryApply(db, store, owner);
      preparePresetExpiryPreview(db);
    }
    verifyPresetExpiryPreview(expiryDb, owner);
    System.out.println("PRESET_EXPIRY real SQLite: save filter, apply unequip+rollback, offline preview");
  }

  private static void verifyPresetExpiryApply(
      Database db, EquipmentPresetDao store, EquipmentPresetDao.Owner owner) throws Exception {
    sql(db, "UPDATE character_inventory SET expire_time='2099-01-01 00:00:00' WHERE id=21");
    require(store.save(owner, 2).size() == 4, "valid worn items saved to historical preset");
    sql(db, "UPDATE character_inventory SET expire_time='2020-01-01 00:00:00' WHERE id=21",
        "DELETE FROM character_equipment WHERE slot='SHOES'",
        "INSERT INTO character_inventory VALUES(99,77,4,0,0,101,'blocker',1,'',0,9999,0,NULL)");
    boolean rolledBack = false;
    try {
      store.apply(owner, 2);
    } catch (IllegalArgumentException fullBag) {
      rolledBack = fullBag.getMessage() != null;
    }
    require(rolledBack, "apply must fail when bag is full for expired unequip");
    require(count(db, "SELECT count(*) FROM character_equipment WHERE character_id=77 AND slot='HEAD'") == 1,
        "expired worn row must remain after full-bag rollback");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE id=21 AND equipped=1") == 1,
        "expired inventory row must stay equipped after rollback");
    sql(db, "DELETE FROM character_inventory WHERE id=99");
    var changes = store.apply(owner, 2);
    require(changes.size() == 1 && !changes.getFirst().equip() && "HEAD".equals(changes.getFirst().slot()),
        "apply must unequip expired same-UID worn item");
    require(count(db, "SELECT count(*) FROM character_equipment WHERE character_id=77 AND slot='HEAD'") == 0,
        "expired worn slot must be removed from character_equipment");
    require(count(db, "SELECT count(*) FROM character_inventory WHERE id=21 AND equipped=0 AND slot_index=0") == 1,
        "expired item must move to bag slot 0");
    require(count(db, "SELECT count(*) FROM character_equipment WHERE character_id=77 AND slot='BODY'") == 1,
        "valid worn slot must stay equipped");
  }

  private static void preparePresetExpiryPreview(Database db) throws Exception {
    sql(db, "UPDATE character_inventory SET equipped=1,slot_index=-1 WHERE id=21",
        "INSERT INTO character_equipment VALUES(77,'HEAD',101,21,'seed','')",
        "DELETE FROM character_equipment WHERE slot='GLOVES'",
        "UPDATE character_inventory SET equipped=0,slot_index=0,expire_time='2020-01-01 00:00:00' WHERE id=24",
        "UPDATE character_inventory SET equipped=0,slot_index=1,expire_time='' WHERE id=25",
        "INSERT INTO p14_ordinary_preset_slot VALUES(77,2,4,2005)",
        "PRAGMA wal_checkpoint(TRUNCATE)");
  }

  private static void verifyPresetExpiryPreview(Path expiryDb, EquipmentPresetDao.Owner owner)
      throws Exception {
    try (var ro = EquipmentPresetPreview.openReadOnly(expiryDb)) {
      var rows = EquipmentPresetDao.previewOffline(ro, owner, 2);
      require(rows.size() == 5, "expected five ordinary preview rows");
      require(rows.get(0).action() == EquipmentPresetDao.PreviewAction.CLEAR
          && rows.get(0).desired() == null, "expired worn same-UID must preview CLEAR");
      require(rows.get(1).action() == EquipmentPresetDao.PreviewAction.KEEP
          && "shirt_fut".equals(rows.get(1).desired()), "unexpired worn same-UID must preview KEEP");
      require(rows.get(2).action() == EquipmentPresetDao.PreviewAction.KEEP
          && "blade_perm".equals(rows.get(2).desired()), "permanent worn same-UID must preview KEEP");
      require(rows.get(3).action() == EquipmentPresetDao.PreviewAction.MISSING
          && rows.get(3).desired() == null, "expired bag target must preview MISSING");
      require(rows.get(4).action() == EquipmentPresetDao.PreviewAction.EQUIP
          && "shoe_bad".equals(rows.get(4).desired()), "permanent bag target must preview EQUIP");
    }
  }

  private static void expectPresetFailure(EquipmentPresetDao store, EquipmentPresetDao.Owner owner, int slot)
      throws Exception {
    try {
      store.save(owner, slot);
      throw new AssertionError("ignored preset write returned a saved layout");
    } catch (java.sql.SQLException | IllegalArgumentException expected) {
      require(expected.getMessage() != null, "missing write failure");
    }
  }

  private static void verifyPresetWrites(Database db, EquipmentPresetDao store, EquipmentPresetDao.Owner owner,
      String scenario) throws Exception {
    String size = "SELECT count(*) FROM p14_ordinary_preset_slot WHERE character_id=77 AND preset=1";
    if (scenario.equals("preset-header") || scenario.equals("all")) {
      sql(db, "CREATE TRIGGER no_header BEFORE INSERT ON p14_ordinary_preset BEGIN SELECT RAISE(IGNORE); END");
      expectPresetFailure(store, owner, 2);
      require(count(db, "SELECT count(*) FROM p14_ordinary_preset WHERE preset=2") == 0, "ignored header persisted");
      sql(db, "DROP TRIGGER no_header");
      require(store.save(owner, 2).isEmpty(), "retry after missing header");
    }
    sql(db, "INSERT INTO character_equipment VALUES(77,'HEAD',11),(77,'BODY',12)");
    var both = List.of(new EquipmentPresetDao.Slot(0, 1001), new EquipmentPresetDao.Slot(1, 1002));
    require(store.save(owner, 1).equals(both), "two selected ordinary items");
    sql(db, "DELETE FROM character_equipment WHERE slot='BODY'");
    if (scenario.equals("preset-insert") || scenario.equals("all")) {
      sql(db, "CREATE TRIGGER no_insert BEFORE INSERT ON p14_ordinary_preset_slot BEGIN SELECT RAISE(IGNORE); END");
      expectPresetFailure(store, owner, 1);
      require(count(db, size) == 2, "old snapshot lost after ignored replacement");
      sql(db, "DROP TRIGGER no_insert");
    }
    if (scenario.equals("preset-delete") || scenario.equals("all")) {
      sql(db, "CREATE TRIGGER no_delete BEFORE DELETE ON p14_ordinary_preset_slot WHEN old.slot=1 "
          + "BEGIN SELECT RAISE(IGNORE); END");
      expectPresetFailure(store, owner, 1);
      require(count(db, size) == 2, "old snapshot lost after incomplete removal");
      sql(db, "DROP TRIGGER no_delete");
    }
    require(store.save(owner, 1).equals(List.of(both.getFirst())) && count(db, size) == 1, "replacement retry");
    require(count(db, size + " AND slot=0 AND uid=1001") == 1, "wrong UID committed on retry");
    System.out.println("PRESET real SQLite: first header, ignored slot insert/delete, old snapshot, exact retry");
  }

  private static void prepareCatalog(Database db, int product, int empty, int disabled) throws Exception {
    sql(db, "DELETE FROM direct_purchase_catalog_entry", "DELETE FROM direct_purchase_package",
        "DELETE FROM direct_purchase_relation", "UPDATE direct_purchase_product SET enabled=1",
        "UPDATE direct_purchase_product SET enabled=0 WHERE oid_product=" + disabled,
        "WITH RECURSIVE entries(n) AS (VALUES(1) UNION ALL SELECT n+1 FROM entries WHERE n<257) "
            + "INSERT INTO direct_purchase_catalog_entry SELECT 2*n," + product + " FROM entries",
        "INSERT INTO direct_purchase_catalog_entry VALUES(0," + disabled + "),(999," + empty + ")",
        "INSERT INTO direct_purchase_package VALUES(" + product + ",8,701,'later','后','HIGH',88,3),("
            + product + ",2,702,'early','先','LOW',66,2)",
        "INSERT INTO direct_purchase_relation VALUES(" + product + ",7,601,'related','关联',12,1,308,305,5)",
        "INSERT INTO direct_purchase_package VALUES(" + disabled + ",3,811,'hidden','隐藏','X',0,1)");
  }

  private static java.util.Map<?, ?> catalogValue(Object entry) {
    return (java.util.Map<?, ?>) ((java.util.Map<?, ?>) entry).get("Value");
  }

  private static Object forward(Object target, Method method, Object[] args) throws Throwable {
    try {
      return method.invoke(target, args);
    } catch (InvocationTargetException failure) {
      throw failure.getCause();
    }
  }

  private static Connection observeQueries(Connection reader,
      AtomicInteger reads, Callable<Void> midRead) {
    var loader = Connection.class.getClassLoader();
    return (Connection) Proxy.newProxyInstance(loader,
        new Class<?>[] {Connection.class}, (proxy, method, args) -> {
          var result = forward(reader, method, args);
          if (!(result instanceof Statement statement)) {
            return result;
          }
          return Proxy.newProxyInstance(loader, new Class<?>[] {method.getReturnType()},
              (ignored, operation, params) -> {
                if (operation.getName().equals("executeQuery") && reads.incrementAndGet() == 2) {
                  midRead.call();
                }
                return forward(statement, operation, params);
              });
        });
  }

  private static void catalogGeneration(Database db, int product) throws Exception {
    var reads = new AtomicInteger();
    try (var reader = db.open();
        var writer = db.open();
        var change = writer.createStatement()) {
      require(count(db, "SELECT journal_mode='wal' FROM pragma_journal_mode") == 1, "WAL not active");
      int oldPrice = count(db, "SELECT price FROM direct_purchase_product WHERE oid_product=" + product);
      writer.setAutoCommit(false);
      var observed = observeQueries(reader, reads, () -> {
        change.executeUpdate("UPDATE direct_purchase_product SET price=price+17 WHERE oid_product=" + product);
        change.executeUpdate("UPDATE direct_purchase_relation SET discount_price=3999 WHERE parent_oid_product=" + product);
        writer.commit();
        return null;
      });
      var before = (List<?>) DirectPurchaseDao.catalog(observed).get("ProductList");
      var after = (List<?>) DirectPurchaseDao.catalog(reader).get("ProductList");
      for (var row : before.subList(0, 257)) {
        var item = catalogValue(row);
        var link = (List<?>) item.get("RelationList");
        require(item.get("Price").equals((long) oldPrice), "parent price changed mid-read");
        require(catalogValue(link.getFirst()).get("DiscountPrice").equals(305L), "child discount changed mid-read");
      }
      var next = catalogValue(after.getFirst());
      var links = (List<?>) next.get("RelationList");
      require(next.get("Price").equals(oldPrice + 17L), "next request missed the new parent");
      require(catalogValue(links.getFirst()).get("DiscountPrice").equals(3999L), "fresh child not visible");
      require(reads.get() == 3, "expected three populated catalog selects, got " + reads.get());
      System.out.println("DIRECT_CATALOG_WAL selects=3 isolated-old=257 new-price=+17 new-relation=3999");
    }
  }

  private static void directCatalog(Path root) throws Exception {
    try (var db = new Database(root.resolve("direct-purchase.sqlite").toString())) {
      org.jfzr.data.DirectPurchaseMigration.apply(db);
      var display = new DirectPurchaseDao(db);
      int product = count(db, "SELECT min(oid_product) FROM direct_purchase_product");
      int empty = count(db, "SELECT min(oid_product) FROM direct_purchase_product WHERE oid_product>" + product);
      int disabled = count(db, "SELECT min(oid_product) FROM direct_purchase_product WHERE oid_product>" + empty);
      require(product > 0 && empty > product && disabled > empty, "need three distinct seed definitions");
      prepareCatalog(db, product, empty, disabled);
      byte[] displayed = display.encodedCatalog();
      var entries = (List<?>) display.catalog().get("ProductList");
      require(entries.size() == 258, "hidden item shown or repeated display slots lost");
      var first = catalogValue(entries.getFirst());
      var last = catalogValue(entries.getLast());
      for (Object entry : entries.subList(0, 257)) {
        var item = catalogValue(entry);
        require(item.get("OidProduct").equals((long) product) && first.equals(item), "catalog occurrence");
      }
      var packages = (List<?>) first.get("PackageList");
      var related = (List<?>) first.get("RelationList");
      require(packages.size() == 2 && catalogValue(packages.get(0)).get("ProductId").equals("early")
          && catalogValue(packages.get(1)).get("Grade").equals("HIGH"), "package order and grade");
      require(related.size() == 1 && catalogValue(related.getFirst()).get("DiscountPrice").equals(305L),
          "relation columns crossed into package columns");
      require(last.get("OidProduct").equals((long) empty) && last.get("PackageList").equals(List.of())
          && last.get("RelationList").equals(List.of()), "product without children");
      var repeat = (List<?>) catalogValue(entries.get(1)).get("PackageList");
      require(catalogValue(packages.get(0)) != catalogValue(repeat.get(0)), "repeated slots share a child map");
      var decoded = org.jfzr.protocol.DirectPurchaseCodec.decode(displayed);
      require(java.util.Arrays.equals(displayed, org.jfzr.protocol.DirectPurchaseCodec.encode(decoded.values())),
          "normal encoded catalog did not round-trip");
      String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
          .digest(displayed));
      System.out.println("DIRECT_CATALOG visible=258 packages=514 relations=257 bytes=" + displayed.length
          + " sha256=" + digest);
      catalogGeneration(db, product);
      sql(db, "DELETE FROM direct_purchase_catalog_entry", "DROP TABLE direct_purchase_package",
          "DROP TABLE direct_purchase_relation");
      require(display.catalog().get("ProductList").equals(List.of()), "empty listing needs no child tables");
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length == 3 && "--ordinary-guild-create".equals(args[0])) {
      Path root = Path.of(args[1]);
      Files.createDirectories(root);
      if (args[2].startsWith("application-")) {
        ordinaryApplication(root, args[2]);
      } else {
        ordinaryCreate(root, args[2]);
      }
      return;
    }
    if (args.length == 2 && "--ordinary-direct-catalog".equals(args[0])) {
      directCatalog(Files.createDirectory(Path.of(args[1])));
      return;
    }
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
        StageDepartureRegression.verify(folder, args[2]);
      } else {
        presets(folder, args[2]);
      }
      return;
    }
    var root = Files.createDirectory(Path.of(args[0]));
    StageDepartureRegression.verify(root, "all");
    presets(root, "all");
    ordinaryCreate(root, "normal");
    try (var db = new Database(root.resolve("isolated.db").toString())) {
      seed(db);
      guild(db);
      equipment(db);
    }
    directCatalog(root);
    recoverPartialClassDefaults(root);
    GuildInvitationStorageRegression.run(root.resolve("guild-invitation-receipts"));
    GuildMigrationStorageCases.run(root.resolve("guild-migration-receipts"));
    GuildMigrationStorageCases.dungeon(root.resolve("ordinary-return-schema.sqlite"));
    DirectPurchaseSeedStorageCases.run(root.resolve("owned-purchase-seed"));
    System.out.println("guild: two applicants; officer rule; atomic rollback; one approval; owners isolated");
    System.out.println("gear: two owners; 201,203,202 / 301; absent slot stays null");
  }
}
