// 【职责】L147 专项回归测试：校验 WardrobeStatusBonuses.earliestActiveExpiryMs 对限时时装/宠物的权威到期查询与边界防护。
// 【上下游】独立临时 SQLite 库验证 Connection 与 Database 重载输出，供 Phase B 在 StatusItemProjection 单行接入复用。
// 【不变量】仅统计角色本人已穿戴（equipped=1）且 tab IN (1,3) 的有效未来限时项；tab=2、永久、过期、畸形日期、未穿戴及缺表缺列均返回 Long.MAX_VALUE。
// 【验证入口】编译后运行 org.jfzr.hardening.L147WardrobeStatusCacheExpiryTest，并复跑 WardrobeExpiredBonusRegression 与 CharacterAppearanceRegression。

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.feature.WardrobeStatusBonuses;
import org.jfzr.game.PlayerStatusCalculator;

public final class L147WardrobeStatusCacheExpiryTest {
  private static final DateTimeFormatter SQLITE_UTC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
  private static int checks;

  private L147WardrobeStatusCacheExpiryTest() {}

  public static void main(String[] args) throws Exception {
    Path resourceRoot = resolveResourceRoot(args);
    Path work = Files.createTempDirectory("l147-wardrobe-expiry-");
    try {
      testTimedAvatarPetAndEarliestSelection(work.resolve("timed-avatar-pet.db"));
      testLookTabExcluded(work.resolve("look-tab.db"));
      testPermanentExpiredMalformedAndUnequipped(work.resolve("non-expiring.db"));
      testMissingTablesAndColumnAndInvalidArgs(work.resolve("missing-schema"));
      testEndToEndTimedAvatarAndSetBonusCacheExpiry(
          work.resolve("e2e-avatar-set.db"), resourceRoot);
      testEndToEndTimedPetCacheExpiry(work.resolve("e2e-pet.db"), resourceRoot);
      testMixedEquipmentAndWardrobeEarliestExpiry(
          work.resolve("e2e-mixed-expiry.db"), resourceRoot);
      System.out.println("PASS L147WardrobeStatusCacheExpiryTest checks=" + checks);
    } finally {
      deleteTree(work);
    }
  }

  private static void testTimedAvatarPetAndEarliestSelection(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      String petExpiry = "2099-06-15 12:30:00";
      String avatarExpiry = "2099-06-15T10:15:30Z";
      String otherCharEarlier = "2099-01-01 00:00:00";
      sql(db,
          "INSERT INTO game_character VALUES(2)",
          "INSERT INTO character_inventory VALUES"
              + "(101,1,0,-1,101,0,1,'TimedPet',5,1,'RARE',100.0,0,'" + petExpiry + "'),"
              + "(102,1,0,-1,102,0,2,'TimedAvatar',4,1,'RARE',100.0,0,'" + avatarExpiry + "'),"
              + "(201,2,0,-1,201,0,3,'OtherCharAvatar',4,1,'RARE',100.0,0,'" + otherCharEarlier + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,3,0,101,1)");

      long expectedPetMs = Instant.parse("2099-06-15T12:30:00Z").toEpochMilli();
      long expectedAvatarMs = Instant.parse("2099-06-15T10:15:30Z").toEpochMilli();

      try (var conn = db.open()) {
        long petOnly = WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L);
        require(Math.abs(petOnly - expectedPetMs) <= 1L,
            "tab=3 timed pet returns expected UTC epoch ms, got=" + petOnly);
      }
      require(Math.abs(WardrobeStatusBonuses.earliestActiveExpiryMs(db, 1L) - expectedPetMs) <= 1L,
          "Database overload matches Connection overload for tab=3 pet");

      sql(db,
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,102,1),(2,1,1,201,1)");

      try (var conn = db.open()) {
        long earliest = WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L);
        require(Math.abs(earliest - expectedAvatarMs) <= 1L,
            "multiple timed items across tab=1 and tab=3 return earliest for character 1, got=" + earliest);
      }
    }
  }

  private static void testLookTabExcluded(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      String lookEarlier = "2099-02-01 00:00:00";
      String statLater = "2099-08-01 00:00:00";
      sql(db,
          "INSERT INTO character_inventory VALUES"
              + "(301,1,0,-1,301,0,1,'TimedLook',4,1,'RARE',100.0,0,'" + lookEarlier + "'),"
              + "(302,1,0,-1,302,0,2,'TimedStatAvatar',4,1,'RARE',100.0,0,'" + statLater + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,2,1,301,1)");

      try (var conn = db.open()) {
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L) == Long.MAX_VALUE,
            "tab=2 look-only timed avatar returns Long.MAX_VALUE");
      }

      sql(db, "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,1,1,302,1)");
      long expectedStatMs = Instant.parse("2099-08-01T00:00:00Z").toEpochMilli();
      try (var conn = db.open()) {
        long earliest = WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L);
        require(Math.abs(earliest - expectedStatMs) <= 1L,
            "earlier tab=2 look item does not override later tab=1 stat item");
      }
    }
  }

  private static void testPermanentExpiredMalformedAndUnequipped(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedFullSchema(db);
      sql(db,
          "INSERT INTO character_inventory VALUES"
              + "(401,1,0,-1,401,0,1,'PermNull',4,1,'RARE',100.0,0,NULL),"
              + "(402,1,0,-1,402,0,2,'PermEmpty',4,1,'RARE',100.0,0,''),"
              + "(403,1,0,-1,403,0,3,'PermBlank',4,1,'RARE',100.0,0,' \t\r\n '),"
              + "(404,1,0,-1,404,0,4,'ExpiredSpace',4,1,'RARE',100.0,0,'2020-01-01 00:00:00'),"
              + "(405,1,0,-1,405,0,5,'ExpiredIso',5,1,'RARE',100.0,0,'2020-01-01T00:00:00Z'),"
              + "(406,1,0,-1,406,0,6,'MalformedDate',4,1,'RARE',100.0,0,'not-a-valid-date'),"
              + "(407,1,0,-1,407,0,7,'UnequippedFuture',4,0,'RARE',100.0,0,'2099-03-01 00:00:00')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,1,401,1),(1,1,2,402,1),(1,1,3,403,1),(1,1,4,404,1),"
              + "(1,3,0,405,1),(1,1,5,406,1),(1,1,6,407,1)");

      try (var conn = db.open()) {
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L) == Long.MAX_VALUE,
            "permanent, expired, malformed, and equipped=0 rows all yield Long.MAX_VALUE");
      }
    }
  }

  private static void testMissingTablesAndColumnAndInvalidArgs(Path dir) throws Exception {
    Files.createDirectories(dir);
    require(WardrobeStatusBonuses.earliestActiveExpiryMs((Connection) null, 1L) == Long.MAX_VALUE,
        "null Connection returns Long.MAX_VALUE");
    require(WardrobeStatusBonuses.earliestActiveExpiryMs((Database) null, 1L) == Long.MAX_VALUE,
        "null Database returns Long.MAX_VALUE");

    try (var noWornDb = new Database(dir.resolve("no-worn.db").toString(), SoloBalance.VANILLA)) {
      sql(noWornDb,
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,"
              + "equipped INTEGER,expire_time TEXT)");
      try (var conn = noWornDb.open()) {
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L) == Long.MAX_VALUE,
            "missing p3_worn table returns Long.MAX_VALUE");
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 0L) == Long.MAX_VALUE,
            "non-positive characterId returns Long.MAX_VALUE");
      }
    }

    try (var noInvDb = new Database(dir.resolve("no-inv.db").toString(), SoloBalance.VANILLA)) {
      sql(noInvDb,
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER)");
      try (var conn = noInvDb.open()) {
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L) == Long.MAX_VALUE,
            "missing character_inventory table returns Long.MAX_VALUE");
      }
    }

    try (var noColDb = new Database(dir.resolve("no-col.db").toString(), SoloBalance.VANILLA)) {
      sql(noColDb,
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER)",
          "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER)",
          "INSERT INTO character_inventory VALUES(1,1,1)",
          "INSERT INTO p3_worn VALUES(1,1,1,1,1)");
      try (var conn = noColDb.open()) {
        require(WardrobeStatusBonuses.earliestActiveExpiryMs(conn, 1L) == Long.MAX_VALUE,
            "missing expire_time column returns Long.MAX_VALUE");
      }
    }
  }

  private static void testEndToEndTimedAvatarAndSetBonusCacheExpiry(
      Path dbPath, Path resourceRoot) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedCalculatorSchema(db);
      attachDummyCatalog(db);
      var eqDao = new EquipmentDao(db, resourceRoot.toString());
      var calc = new PlayerStatusCalculator(db, resourceRoot.toString());
      EquipmentSnapshot snap = eqDao.snapshot(1L);
      double baseCrit = calc.calculate("DEFAULT", 30, snap).values().getOrDefault("CriticalRating", 0.0);

      String soon = SQLITE_UTC.format(Instant.now().plusSeconds(2));
      sql(db,
          "INSERT INTO ItemInfo(row_id,Id,Grade,EquipInfo_PetInfoId,EquipInfo_EquipmentSetInfoId,"
              + "EquipInfo_Status_key,EquipInfo_Status_value) VALUES"
              + "(1,'PermUpper','RARE','','SET_2','CriticalRating','20.0'),"
              + "(2,'TimedHead','RARE','','SET_2','CriticalRating','100.0')",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,equipped,grade,durability,enhance_level,"
              + "expire_time) VALUES"
              + "(501,1,0,-1,501,0,1,'PermUpper',4,1,'RARE',100.0,0,NULL),"
              + "(502,1,0,-1,502,0,2,'TimedHead',4,1,'RARE',100.0,0,'" + soon + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(1,1,4,501,1),(1,1,1,502,1)",
          "UPDATE p3_status_revision SET revision=2 WHERE character_id=1");

      var before = calc.calculate("DEFAULT", 30, snap);
      double deltaBefore = before.values().getOrDefault("CriticalRating", 0.0) - baseCrit;
      require(Math.abs(deltaBefore - 320.0) < 1e-6,
          "before expiry: perm(20) + timed(100) + 2pc set(200) = 320, got=" + deltaBefore);
      var cachedHit = calc.calculate("DEFAULT", 30, snap);
      require(cachedHit == before, "before expiry: second calculate hits PlayerStatusCalculator cache");

      Thread.sleep(2500L);
      var after = calc.calculate("DEFAULT", 30, snap);
      double deltaAfter = after.values().getOrDefault("CriticalRating", 0.0) - baseCrit;
      require(Math.abs(deltaAfter - 20.0) < 1e-6,
          "after expiry without revision change: timed avatar & set bonus zeroed, perm(20) remains, got="
              + deltaAfter);
    }
  }

  private static void testEndToEndTimedPetCacheExpiry(Path dbPath, Path resourceRoot)
      throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedCalculatorSchema(db);
      attachDummyCatalog(db);
      var eqDao = new EquipmentDao(db, resourceRoot.toString());
      var calc = new PlayerStatusCalculator(db, resourceRoot.toString());
      EquipmentSnapshot snap = eqDao.snapshot(1L);
      double baseStr = calc.calculate("DEFAULT", 30, snap).values().getOrDefault("Strength", 0.0);

      String soon = SQLITE_UTC.format(Instant.now().plusSeconds(2));
      sql(db,
          "INSERT INTO ItemInfo(row_id,Id,Grade,EquipInfo_PetInfoId,EquipInfo_EquipmentSetInfoId,"
              + "EquipInfo_Status_key,EquipInfo_Status_value) VALUES"
              + "(1,'TimedPet','RARE','PET_01','','Strength','55.0')",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,equipped,grade,durability,enhance_level,"
              + "expire_time) VALUES"
              + "(601,1,0,-1,601,0,1,'TimedPet',5,1,'RARE',100.0,0,'" + soon + "')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,3,0,601,1)",
          "UPDATE p3_status_revision SET revision=2 WHERE character_id=1");

      double deltaBefore =
          calc.calculate("DEFAULT", 30, snap).values().getOrDefault("Strength", 0.0) - baseStr;
      require(Math.abs(deltaBefore - 55.0) < 1e-6,
          "before expiry: timed pet adds +55 Strength, got=" + deltaBefore);

      Thread.sleep(2500L);
      double deltaAfter =
          calc.calculate("DEFAULT", 30, snap).values().getOrDefault("Strength", 0.0) - baseStr;
      require(Math.abs(deltaAfter) < 1e-6,
          "after expiry without revision change: timed pet Strength zeroed, got=" + deltaAfter);
    }
  }

  private static void testMixedEquipmentAndWardrobeEarliestExpiry(
      Path dbPath, Path resourceRoot) throws Exception {
    try (var db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedCalculatorSchema(db);
      attachDummyCatalog(db);
      var eqDao = new EquipmentDao(db, resourceRoot.toString());
      var calc = new PlayerStatusCalculator(db, resourceRoot.toString());
      double baseCrit =
          calc.calculate("DEFAULT", 30, eqDao.snapshot(1L)).values().getOrDefault("CriticalRating", 0.0);
      double baseStr =
          calc.calculate("DEFAULT", 30, eqDao.snapshot(1L)).values().getOrDefault("Strength", 0.0);

      long nowSec = Instant.now().getEpochSecond();
      String wardrobeSoon = SQLITE_UTC.format(Instant.ofEpochSecond(nowSec + 2L));
      String equipLater = SQLITE_UTC.format(Instant.ofEpochSecond(nowSec + 8L));
      sql(db,
          "INSERT INTO item_detail VALUES(101,'TIMED_RING',30,'RARE',NULL,NULL)",
          "INSERT INTO ItemInfo(row_id,Id,Grade,EquipInfo_PetInfoId,EquipInfo_EquipmentSetInfoId,"
              + "EquipInfo_Status_key,EquipInfo_Status_value,EquipInfo_MaxDurability,"
              + "EquipInfo_EquipCategory,EquipInfo_LimitLevel) VALUES"
              + "(101,'TIMED_RING','RARE','','','CriticalRating','35.0',100.0,'RING_CAT','(1,70)'),"
              + "(102,'TIMED_AVATAR','RARE','','','Strength','60.0',100.0,'','')",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_row_id,item_id,tab,equipped,grade,durability,enhance_level,"
              + "stack_count,expire_time) VALUES"
              + "(701,1,0,-1,701,0,101,'TIMED_RING',4,1,'RARE',100.0,0,1,'" + equipLater + "'),"
              + "(702,1,0,-1,702,0,102,'TIMED_AVATAR',4,1,'RARE',100.0,0,1,'" + wardrobeSoon + "')",
          "INSERT INTO character_equipment VALUES(1,'FINGER',101,701,'test')",
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(1,1,1,702,1)",
          "UPDATE p3_status_revision SET revision=2 WHERE character_id=1");

      long expectedWardrobeMs = (nowSec + 2L) * 1000L;
      long projectedExpiry = invokeNextExpiryEpochMs(db, 1L);
      require(Math.abs(projectedExpiry - expectedWardrobeMs) <= 1000L,
          "nextExpiryEpochMs selects earlier wardrobe expiry over later equipment expiry, got="
              + projectedExpiry);

      EquipmentSnapshot snap = eqDao.snapshot(1L);
      var before = calc.calculate("DEFAULT", 30, snap);
      require(
          Math.abs((before.values().getOrDefault("CriticalRating", 0.0) - baseCrit) - 35.0) < 1e-6
              && Math.abs((before.values().getOrDefault("Strength", 0.0) - baseStr) - 60.0) < 1e-6,
          "before earlier expiry: both equipment (+35 Crit) and wardrobe (+60 Str) are active");

      Thread.sleep(2500L);
      var after = calc.calculate("DEFAULT", 30, snap);
      require(
          Math.abs((after.values().getOrDefault("CriticalRating", 0.0) - baseCrit) - 35.0) < 1e-6
              && Math.abs(after.values().getOrDefault("Strength", 0.0) - baseStr) < 1e-6,
          "after wardrobe expiry: wardrobe zeroed while later timed equipment (+35 Crit) remains");

      long nextAfterWardrobe = invokeNextExpiryEpochMs(db, 1L);
      long expectedEquipMs = (nowSec + 8L) * 1000L;
      require(Math.abs(nextAfterWardrobe - expectedEquipMs) <= 1000L,
          "after wardrobe expiry: nextExpiryEpochMs falls back to remaining equipment expiry");
    }
  }

  private static long invokeNextExpiryEpochMs(Database db, long characterId) throws Exception {
    Class<?> projection = Class.forName("org.jfzr.game.StatusItemProjection");
    Method method =
        projection.getDeclaredMethod(
            "nextExpiryEpochMs", Database.class, long.class, Phase3Gear.Revision.class, List.class);
    method.setAccessible(true);
    return (long) method.invoke(null, db, characterId, null, List.of());
  }

  private static Path resolveResourceRoot(String[] args) {
    if (args.length > 0) {
      return Path.of(args[0]).toAbsolutePath().normalize();
    }
    Path direct = Path.of("resource-minimal").toAbsolutePath().normalize();
    return Files.isDirectory(direct)
        ? direct
        : Path.of("../resource-minimal").toAbsolutePath().normalize();
  }

  @SuppressWarnings("unchecked")
  private static void attachDummyCatalog(Database db) throws Exception {
    Field catalogsField = SoloGuildProgress.class.getDeclaredField("CATALOGS");
    catalogsField.setAccessible(true);
    Map<Database, Object> catalogs = (Map<Database, Object>) catalogsField.get(null);
    Class<?> catalogClass = Class.forName("org.jfzr.feature.AppearanceCatalog");
    var ctor = catalogClass.getDeclaredConstructors()[0];
    ctor.setAccessible(true);
    Class<?>[] types = ctor.getParameterTypes();
    Object[] args = new Object[types.length];
    for (int i = 0; i < types.length; i++) {
      args[i] = defaultCatalogArg(types[i]);
    }
    catalogs.put(db, ctor.newInstance(args));
  }

  private static Object defaultCatalogArg(Class<?> type) {
    if (type == int.class) {
      return 0;
    }
    if (type == String.class) {
      return "";
    }
    if (type == List.class) {
      return List.of();
    }
    if (type == java.util.Set.class) {
      return java.util.Set.of();
    }
    return type == Map.class ? Map.of() : null;
  }

  private static void seedCalculatorSchema(Database db) throws Exception {
    sql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,class_id INTEGER,"
            + "level INTEGER,delete_at TEXT)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)",
        "CREATE TABLE vip_effect_status(vip_step TEXT,step_level INTEGER,status_key TEXT,status_value REAL)",
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER,membership_expire TEXT)",
        "CREATE TABLE vip_level_rule(level INTEGER PRIMARY KEY,min_point INTEGER,tier TEXT,sub INTEGER)",
        "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY,revision INTEGER NOT NULL)",
        "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,"
            + "visible INTEGER DEFAULT 1,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,"
            + "visible INTEGER,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY,guild_id INTEGER)",
        "CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT,tab_index INTEGER,"
            + "slot_index INTEGER,inventory_tab TEXT,enabled INTEGER,required_unlock TEXT)",
        "CREATE TABLE character_quest_equip_unlock(character_id INTEGER,equip_part TEXT,"
            + "PRIMARY KEY(character_id,equip_part))",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
        "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,"
            + "value REAL,source TEXT)",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,"
            + "grade TEXT,attack_power REAL,src_file TEXT)",
        "CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipParts TEXT,src_file TEXT)",
        "CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
            + "_parent_row_id TEXT,MinEquipedCount INTEGER)",
        "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY,_parent_table TEXT,"
            + "_parent_row_id TEXT,Id TEXT,IncreaseType TEXT,Value REAL)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,Grade TEXT DEFAULT 'RARE',"
            + "src_file TEXT,EquipInfo_PetInfoId TEXT DEFAULT '',EquipInfo_EquipPart TEXT DEFAULT '',"
            + "EquipInfo_EquipmentSetInfoId TEXT DEFAULT '',EquipInfo_Status_key TEXT,"
            + "EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,"
            + "EquipInfo_MaxDurability REAL DEFAULT 100.0,EquipInfo_EquipCategory TEXT DEFAULT '',"
            + "EquipInfo_LimitLevel TEXT DEFAULT '')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,slot_key INTEGER,"
            + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
            + "item_id TEXT,tab INTEGER,equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
            + "enhance_level INTEGER DEFAULT 0,stack_count INTEGER DEFAULT 1,expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,"
            + "instance_id INTEGER,source TEXT,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL)",
        "CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,title_id TEXT NOT NULL,source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id,title_id))",
        "CREATE TABLE p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,"
            + "oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value REAL)",
        "INSERT INTO DefaultStatusData VALUES(1,'AttackPower','Float',''),"
            + "(2,'CriticalRating','Float',''),(3,'Strength','Float',''),(4,'MaxHp','Float','')",
        "INSERT INTO ClassInfo VALUES(1,1,'RING_CAT')",
        "INSERT INTO equipment_slot_map VALUES('FINGER','BASIC',0,8,'EQUIPMENT_TAB',1,NULL)",
        "INSERT INTO EquipmentSetInfo VALUES(1,'SET_2','HEAD|UPPER','Item/EquipmentSetAvatarInfo_CN.xml')",
        "INSERT INTO EquipEffectInfo VALUES(10,'EquipmentSetInfo','1',2)",
        "INSERT INTO IncreaseStatus VALUES(100,'EquipEffectInfo','10','CriticalRating','ADD',200.0)",
        "INSERT INTO game_character VALUES(1,100,1,30,NULL)",
        "INSERT INTO p3_status_revision VALUES(1,1)");
    try (var conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
    }
  }

  private static void seedFullSchema(Database db) throws Exception {
    sql(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY)",
        "INSERT INTO game_character VALUES(1)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,slot_key INTEGER,"
            + "slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_row_id INTEGER,"
            + "item_id TEXT,tab INTEGER,equipped INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100.0,"
            + "enhance_level INTEGER DEFAULT 0,expire_time TEXT)",
        "CREATE TABLE IF NOT EXISTS p3_worn(character_id INTEGER NOT NULL REFERENCES"
            + " game_character(id) ON DELETE CASCADE,tab INTEGER NOT NULL,slot INTEGER NOT"
            + " NULL,instance INTEGER NOT NULL UNIQUE REFERENCES character_inventory(id) ON"
            + " DELETE CASCADE,visible INTEGER NOT NULL DEFAULT 1 CHECK(visible IN(0,1)),PRIMARY"
            + " KEY(character_id,tab,slot))");
  }

  private static void sql(Database db, String... statements) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.executeUpdate(sql);
      }
    }
  }

  private static void require(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // best-effort temp cleanup
        }
      });
    }
  }
}
