// 【模块职责】回归验证 Loop 15 装备快照准入过滤、同 UID/序列号双层去重、零耐久属性归零与双层缓存自然到期失效。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，验证 EquipmentDao、EquipmentLoadoutSnapshot、StatusItemProjection 与 PlayerStatusCalculator。
// 【线程模型与不变量】单线程隔离临时库，不读写生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac + java 直接执行，全项 PASS 方可交付。

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.feature.TitleSelection;
import org.jfzr.game.PlayerStatusCalculator;

public final class Loop15EquipmentAuthorityRegression {
  private static final DateTimeFormatter SQLITE_UTC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("FAILED: " + detail);
    }
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  @SuppressWarnings("unchecked")
  private static void attachDummyCatalog(Database db) throws Exception {
    Field catalogsField = SoloGuildProgress.class.getDeclaredField("CATALOGS");
    catalogsField.setAccessible(true);
    Map<Database, Object> catalogs = (Map<Database, Object>) catalogsField.get(null);
    Class<?> catalogClass = Class.forName("org.jfzr.feature.AppearanceCatalog");
    var ctor = catalogClass.getDeclaredConstructors()[0];
    ctor.setAccessible(true);
    Object[] args = new Object[ctor.getParameterCount()];
    Class<?>[] types = ctor.getParameterTypes();
    for (int i = 0; i < types.length; i++) {
      if (types[i] == int.class) {
        args[i] = 0;
      } else if (types[i] == String.class) {
        args[i] = "";
      } else if (types[i] == List.class) {
        args[i] = List.of();
      } else if (types[i] == java.util.Set.class) {
        args[i] = java.util.Set.of();
      } else if (types[i] == Map.class) {
        args[i] = Map.of();
      }
    }
    catalogs.put(db, ctor.newInstance(args));
  }

  private static void seedFullSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,class_id INTEGER,"
            + "level INTEGER,delete_at TEXT)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)",
        "CREATE TABLE vip_effect_status(vip_step TEXT,step_level INTEGER,status_key TEXT,status_value REAL)",
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER,membership_expire TEXT)",
        "CREATE TABLE vip_level_rule(level INTEGER PRIMARY KEY,min_point INTEGER,tier TEXT,sub INTEGER)",
        "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY,revision INTEGER NOT NULL)",
        "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,"
            + "visible INTEGER DEFAULT 1,pet TEXT DEFAULT '')",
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
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
            + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,"
            + "EquipInfo_MaxDurability REAL,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,"
            + "EquipInfo_PetInfoId TEXT DEFAULT '',EquipInfo_EquipmentSetInfoId TEXT DEFAULT '')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,tab INTEGER,"
            + "slot_index INTEGER,slot_key INTEGER,item_serial INTEGER,item_serial_hi INTEGER,"
            + "item_id TEXT,item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,"
            + "equipped INTEGER,enhance_level INTEGER,expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,"
            + "instance_id INTEGER,source TEXT,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT NOT NULL)",
        "CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,title_id TEXT NOT NULL,source_quest TEXT NOT NULL,"
            + "UNIQUE(character_id,title_id))",
        "CREATE TABLE p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,"
            + "oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value REAL)",
        "INSERT INTO DefaultStatusData VALUES"
            + "(1,'AttackPower','Float',''),"
            + "(2,'CriticalRating','Float',''),"
            + "(3,'Strength','Float',''),"
            + "(4,'MaxHp','Float',''),"
            + "(5,'Defense','Float','')",
        "INSERT INTO ClassInfo VALUES(1,1,'SWORD|HELM|BELT_CAT|RING_CAT'),(2,2,'STAFF|HELM')",
        "INSERT INTO equipment_slot_map VALUES"
            + "('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL),"
            + "('HEAD','BASIC',0,1,'EQUIPMENT_TAB',1,NULL),"
            + "('FINGER','BASIC',0,8,'EQUIPMENT_TAB',1,NULL),"
            + "('EAR','BASIC',0,7,'EQUIPMENT_TAB',1,NULL),"
            + "('NECK','BASIC',0,6,'EQUIPMENT_TAB',1,NULL),"
            + "('TALISMAN','BASIC',0,12,'EQUIPMENT_TAB',0,NULL),"
            + "('BELT','BASIC',0,20,'EQUIPMENT_TAB',1,'BELT')",
        "INSERT INTO game_character VALUES(1,100,1,30,NULL),(2,200,1,30,NULL)",
        "INSERT INTO p3_status_revision VALUES(1,1),(2,1)");
    try (Connection conn = db.open()) {
      QuestAuxiliaryDao.ensureExtSchema(conn);
    }
  }

  private static void seedCatalogItems(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO item_detail VALUES"
            + "(101,'EXPIRED_RING',30,'RARE',NULL,NULL),"
            + "(102,'TIMED_RING',30,'RARE',NULL,NULL),"
            + "(103,'ZERO_DURA_HELM',30,'RARE',NULL,NULL),"
            + "(104,'NODURA_EAR',30,'RARE',NULL,NULL),"
            + "(105,'DUP_SWORD',30,'RARE',NULL,NULL),"
            + "(106,'LOCKED_BELT',30,'RARE',NULL,NULL),"
            + "(107,'DISABLED_TALI',30,'RARE',NULL,NULL),"
            + "(108,'MAGE_STAFF',30,'RARE',NULL,NULL),"
            + "(109,'HIGH_LVL_SWORD',30,'RARE',NULL,NULL)",
        "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_Status_key,EquipInfo_Status_value,"
            + "EquipInfo_BaseStatusId,EquipInfo_MaxDurability,EquipInfo_EquipCategory,"
            + "EquipInfo_LimitLevel) VALUES"
            + "(101,'EXPIRED_RING',NULL,'CriticalRating','40.0',NULL,100.0,'RING_CAT','(1,70)'),"
            + "(102,'TIMED_RING',NULL,'CriticalRating','35.0',NULL,100.0,'RING_CAT','(1,70)'),"
            + "(103,'ZERO_DURA_HELM',NULL,'CriticalRating','50.0',NULL,100.0,'HELM','(1,70)'),"
            + "(104,'NODURA_EAR',NULL,'CriticalRating','20.0',NULL,0.0,'RING_CAT','(1,70)'),"
            + "(105,'DUP_SWORD',NULL,'Strength','30.0',NULL,100.0,'SWORD','(1,70)'),"
            + "(106,'LOCKED_BELT',NULL,'Strength','25.0',NULL,100.0,'BELT_CAT','(1,70)'),"
            + "(107,'DISABLED_TALI',NULL,'Strength','45.0',NULL,100.0,'RING_CAT','(1,70)'),"
            + "(108,'MAGE_STAFF',NULL,'Strength','60.0',NULL,100.0,'STAFF','(1,70)'),"
            + "(109,'HIGH_LVL_SWORD',NULL,'Strength','80.0',NULL,100.0,'SWORD','(50,70)')");
  }

  private static void verifyInv1ExpiryAndCacheInvalidation(
      Path tempDir, Path resourceRoot) throws Exception {
    Path dbPath = tempDir.resolve("inv1-expiry.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      seedCatalogItems(db);
      attachDummyCatalog(db);

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());

      double baseCrit = calc.calculate("DEFAULT", 30, eqDao.snapshot(1L))
          .values().getOrDefault("CriticalRating", 0.0);

      String past = SQLITE_UTC.format(Instant.now().minusSeconds(60));
      String soon = SQLITE_UTC.format(Instant.now().plusSeconds(2));

      // Instance 10: already expired; Instance 11: expires in ~2s.
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(10,1,4,-1,0,1010,0,'EXPIRED_RING',101,'RARE',100.0,1,1,0,'" + past + "'),"
              + "(11,1,4,-1,0,1011,0,'TIMED_RING',102,'RARE',100.0,1,1,0,'" + soon + "')",
          "INSERT INTO character_equipment VALUES"
              + "(1,'FINGER',101,10,'test'),"
              + "(1,'EAR',102,11,'test')",
          "UPDATE p3_status_revision SET revision=2 WHERE character_id=1");

      // Warm BOTH caches while timed ring (instance 11) is active.
      EquipmentSnapshot snapBefore = eqDao.snapshot(1L);
      check(snapBefore.items().size() == 1 && snapBefore.items().get(0).inventoryId() == 11L,
          "INV-1: expired instance 10 must be excluded, active timed instance 11 included");
      double critBefore = calc.calculate("DEFAULT", 30, snapBefore)
          .values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((critBefore - baseCrit) - 35.0) < 1e-6,
          "INV-1: active timed ring should add +35 CriticalRating, got " + (critBefore - baseCrit));

      // Wait for natural expiration WITHOUT any DB write (p3_status_revision stays 2).
      Thread.sleep(2500L);

      EquipmentSnapshot snapAfter = eqDao.snapshot(1L);
      check(snapAfter.items().isEmpty(),
          "INV-1: timed ring must expire and invalidate EquipmentDao cache without DB DML");
      double critAfter = calc.calculate("DEFAULT", 30, snapAfter)
          .values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs(critAfter - baseCrit) < 1e-6,
          "INV-1: expired timed ring must contribute 0.0 after cache expiry, got "
              + (critAfter - baseCrit));

      // Also verify timed title natural expiry invalidates PlayerStatusCalculator cache without DML.
      long titleExpireSec = Instant.now().getEpochSecond() + 2L;
      exec(
          db,
          "INSERT INTO quest_title_definition VALUES('T_SOON',"
              + "'<item><PeriodOption><Days value=\"1\"/><Status type=\"associative_array\">"
              + "<item type=\"pair\"><key value=\"CriticalRating\"/><value value=\"15\"/></item>"
              + "</Status></PeriodOption></item>')",
          "INSERT INTO character_quest_title(character_id,title_id,source_quest) VALUES(1,'T_SOON','Q')",
          "INSERT INTO character_quest_title_meta(character_id,title_id,event_options,expires_at)"
              + " VALUES(1,'T_SOON',''," + titleExpireSec + ")",
          "INSERT INTO p4_selected_title VALUES(1,0,1)",
          "UPDATE p3_status_revision SET revision=3 WHERE character_id=1");

      double critWithTitle = calc.calculate("DEFAULT", 30, snapAfter)
          .values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((critWithTitle - baseCrit) - 15.0) < 1e-6,
          "INV-1 title: active timed title should add +15 CriticalRating");

      Thread.sleep(2500L);

      // Same snapAfter, same p3_status_revision=3; calculator cache must still expire!
      double critAfterTitle = calc.calculate("DEFAULT", 30, snapAfter)
          .values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs(critAfterTitle - baseCrit) < 1e-6,
          "INV-1 title: expired timed title must invalidate PlayerStatusCalculator cache");
    }
    System.out.println("PASS: INV-1 expired item filtering and wall-clock cache invalidation");
  }

  private static void verifyInv2ZeroDurability(Path tempDir, Path resourceRoot) throws Exception {
    Path dbPath = tempDir.resolve("inv2-durability.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      seedCatalogItems(db);

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());

      double baseCrit = calc.calculate("DEFAULT", 30, eqDao.snapshot(1L))
          .values().getOrDefault("CriticalRating", 0.0);

      // Equip zero-durability helmet (maxDurability=100, durability=0) + durability-less earring (max=0, dura=0).
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(20,1,4,-1,0,2020,0,'ZERO_DURA_HELM',103,'RARE',0.0,1,1,0,NULL),"
              + "(21,1,4,-1,0,2021,0,'NODURA_EAR',104,'RARE',0.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES"
              + "(1,'HEAD',103,20,'test'),"
              + "(1,'EAR',104,21,'test')");

      EquipmentSnapshot snap = eqDao.snapshot(1L);
      check(snap.items().size() == 2,
          "INV-2: zero-durability helmet should remain in snapshot metadata for display/repair");
      double critZero = calc.calculate("DEFAULT", 30, snap)
          .values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((critZero - baseCrit) - 20.0) < 1e-6,
          "INV-2: zero-durability helmet must contribute 0.0 while durability-less earring contributes 20.0, got "
              + (critZero - baseCrit));

      // Repair helmet durability to 100 -> must restore +50 CriticalRating (total +70).
      exec(db, "UPDATE character_inventory SET durability=100.0 WHERE id=20");
      double critRepaired = calc.calculate("DEFAULT", 30, eqDao.snapshot(1L))
          .values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((critRepaired - baseCrit) - 70.0) < 1e-6,
          "INV-2: repaired helmet should restore +50 CriticalRating, got " + (critRepaired - baseCrit));
    }
    System.out.println("PASS: INV-2 zero-durability helmet contributes 0.0 and restores on repair");
  }

  private static void verifyInv3DuplicateUidAndSerial(
      Path tempDir, Path resourceRoot) throws Exception {
    Path dbPath = tempDir.resolve("inv3-dedup.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      seedCatalogItems(db);

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());

      double baseStr = calc.calculate("DEFAULT", 30, eqDao.snapshot(1L))
          .values().getOrDefault("Strength", 0.0);

      // 1) Same instance_id=30 mounted in two slots (MAIN_WEAPON and NECK).
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(30,1,4,-1,0,3030,1,'DUP_SWORD',105,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES"
              + "(1,'MAIN_WEAPON',105,30,'test'),"
              + "(1,'NECK',105,30,'test')");

      EquipmentSnapshot snap = eqDao.snapshot(1L);
      check(snap.items().size() == 1,
          "INV-3: same instance_id mounted in 2 slots must appear only once, got " + snap.items().size());
      double strOnce = calc.calculate("DEFAULT", 30, snap).values().getOrDefault("Strength", 0.0);
      check(Math.abs((strOnce - baseStr) - 30.0) < 1e-6,
          "INV-3: same instance_id must add +30 Strength only once, got " + (strOnce - baseStr));

      // 2) Distinct instance_id=31 with SAME nonzero 64-bit serial (hi=1, lo=3030) in EAR slot.
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(31,1,4,-1,0,3030,1,'DUP_SWORD',105,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES(1,'EAR',105,31,'test')");

      EquipmentSnapshot snapSerial = eqDao.snapshot(1L);
      check(snapSerial.items().size() == 1,
          "INV-3: duplicate nonzero 64-bit itemSerial must appear only once, got "
              + snapSerial.items().size());

      // 3) Defensive dedup in PlayerStatusCalculator when caller constructs duplicate EquipmentSnapshot directly.
      EquipmentSnapshot.Item item = snap.items().get(0);
      EquipmentSnapshot syntheticDup =
          new EquipmentSnapshot(1L, List.of(item, item), "synthetic-dup", snap.slotIndices());
      double strSynthetic = calc.calculate("DEFAULT", 30, syntheticDup)
          .values().getOrDefault("Strength", 0.0);
      check(Math.abs((strSynthetic - baseStr) - 30.0) < 1e-6,
          "INV-3: PlayerStatusCalculator must defensively deduplicate identical inventoryId");
    }
    System.out.println("PASS: INV-3 duplicate instance_id and 64-bit serial deduplication");
  }

  private static void verifyInv4SlotAndClassAdmission(
      Path tempDir, Path resourceRoot) throws Exception {
    Path dbPath = tempDir.resolve("inv4-admission.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      seedCatalogItems(db);

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());

      double baseStr = calc.calculate("DEFAULT", 30, eqDao.snapshot(1L))
          .values().getOrDefault("Strength", 0.0);

      // Mount:
      // - 40: valid sword in MAIN_WEAPON (+30 STR)
      // - 41: locked BELT (no character_quest_equip_unlock row) (+25 STR if leaked)
      // - 42: disabled TALISMAN (enabled=0) (+45 STR if leaked)
      // - 43: cross-class MAGE_STAFF in NECK (+60 STR if leaked)
      // - 44: over-level HIGH_LVL_SWORD (50,70) for level 30 char in EAR (+80 STR if leaked)
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(40,1,4,-1,0,4040,0,'DUP_SWORD',105,'RARE',100.0,1,1,0,NULL),"
              + "(41,1,4,-1,0,4041,0,'LOCKED_BELT',106,'RARE',100.0,1,1,0,NULL),"
              + "(42,1,4,-1,0,4042,0,'DISABLED_TALI',107,'RARE',100.0,1,1,0,NULL),"
              + "(43,1,4,-1,0,4043,0,'MAGE_STAFF',108,'RARE',100.0,1,1,0,NULL),"
              + "(44,1,4,-1,0,4044,0,'HIGH_LVL_SWORD',109,'RARE',100.0,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES"
              + "(1,'MAIN_WEAPON',105,40,'test'),"
              + "(1,'BELT',106,41,'test'),"
              + "(1,'TALISMAN',107,42,'test'),"
              + "(1,'NECK',108,43,'test'),"
              + "(1,'EAR',109,44,'test')");

      EquipmentSnapshot snap = eqDao.snapshot(1L);
      check(snap.items().size() == 1 && "MAIN_WEAPON".equals(snap.items().get(0).slot()),
          "INV-4: locked BELT, disabled TALISMAN, cross-class staff, and over-level sword must be excluded; got "
              + snap.items().stream().map(EquipmentSnapshot.Item::slot).toList());
      double strValidOnly = calc.calculate("DEFAULT", 30, snap).values().getOrDefault("Strength", 0.0);
      check(Math.abs((strValidOnly - baseStr) - 30.0) < 1e-6,
          "INV-4: only valid MAIN_WEAPON should contribute +30 Strength, got " + (strValidOnly - baseStr));

      // Unlock BELT -> BELT should now be admitted (+25 STR, total +55 STR).
      exec(db, "INSERT INTO character_quest_equip_unlock VALUES(1,'BELT')");
      EquipmentSnapshot snapUnlocked = eqDao.snapshot(1L);
      check(snapUnlocked.items().size() == 2,
          "INV-4: unlocked BELT must be admitted alongside MAIN_WEAPON");
      double strUnlocked = calc.calculate("DEFAULT", 30, snapUnlocked)
          .values().getOrDefault("Strength", 0.0);
      check(Math.abs((strUnlocked - baseStr) - 55.0) < 1e-6,
          "INV-4: unlocked BELT should add +25 Strength, got " + (strUnlocked - baseStr));
    }
    System.out.println("PASS: INV-4 locked/disabled slot, cross-class, and level-limit filtering");
  }

  private static void verifyMinimalSchemaDegradation(
      Path tempDir, Path resourceRoot) throws Exception {
    Path dbPath = tempDir.resolve("minimal-schema.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      exec(
          db,
          "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
          "CREATE TABLE item_status_by_level(level INTEGER PRIMARY KEY,attack_power REAL)",
          "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
          "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,value REAL)",
          "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,"
              + "grade TEXT,attack_power REAL,src_file TEXT)",
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,"
              + "EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,"
              + "EquipInfo_MaxDurability REAL)",
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,"
              + "item_serial INTEGER,item_serial_hi INTEGER,item_id TEXT,item_row_id INTEGER,"
              + "grade TEXT,durability REAL,stack_count INTEGER,equipped INTEGER,enhance_level INTEGER)",
          "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,"
              + "instance_id INTEGER,PRIMARY KEY(character_id,slot))",
          "INSERT INTO item_detail VALUES(1,'BASIC_SWORD',10,'NORMAL',NULL,NULL)",
          "INSERT INTO ItemInfo VALUES(1,'BASIC_SWORD',NULL,'Strength','12.0',NULL,100.0)",
          "INSERT INTO character_inventory VALUES(1,1,100,0,'BASIC_SWORD',1,'NORMAL',100.0,1,1,0)",
          "INSERT INTO character_equipment VALUES(1,'MAIN_WEAPON',1,1)");

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      EquipmentSnapshot snap = eqDao.snapshot(1L);
      check(snap.items().size() == 1 && "BASIC_SWORD".equals(snap.items().get(0).definitionId()),
          "Minimal schema without optional tables/columns must still load valid equipped items");
    }
    System.out.println("PASS: minimal schema graceful degradation");
  }

  private static void verifyInv5PartConditionAndIdentifyAdmission(
      Path tempDir, Path resourceRoot) throws Exception {
    Path dbPath = tempDir.resolve("inv5-admission-filter.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      attachDummyCatalog(db);
      exec(
          db,
          "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_EquipPart TEXT",
          "ALTER TABLE ItemInfo ADD COLUMN StatusCondition_key TEXT",
          "ALTER TABLE ItemInfo ADD COLUMN EquipInfo_Identified TEXT",
          "ALTER TABLE character_inventory ADD COLUMN option_choice TEXT",
          "INSERT INTO item_detail VALUES"
              + "(201,'UNID_SWORD',30,'RARE',120.0,NULL),"
              + "(202,'EXEMPT_TRUE_RING',30,'RARE',NULL,NULL),"
              + "(203,'EXEMPT_NULL_NECK',30,'RARE',NULL,NULL),"
              + "(204,'EXEMPT_BLANK_HEAD',30,'RARE',NULL,NULL),"
              + "(205,'WRONG_SLOT_SWORD',30,'RARE',200.0,NULL),"
              + "(206,'COND_LOCKED_SWORD',30,'RARE',180.0,NULL),"
              + "(207,'VALID_SWORD',30,'RARE',150.0,NULL)",
          "INSERT INTO weapon_display_config VALUES"
              + "(201,160.0),(205,260.0),(206,240.0),(207,210.0)",
          "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_Status_key,EquipInfo_Status_value,"
              + "EquipInfo_BaseStatusId,EquipInfo_MaxDurability,EquipInfo_EquipCategory,"
              + "EquipInfo_LimitLevel,EquipInfo_EquipPart,StatusCondition_key,EquipInfo_Identified)"
              + " VALUES"
              + "(201,'UNID_SWORD',NULL,'Strength','40.0',NULL,100.0,'SWORD','(1,70)',"
              + "'MAIN_WEAPON','','False'),"
              + "(202,'EXEMPT_TRUE_RING',NULL,'CriticalRating','15.0',NULL,100.0,'RING_CAT',"
              + "'(1,70)','FINGER','','True'),"
              + "(203,'EXEMPT_NULL_NECK',NULL,'CriticalRating','10.0',NULL,100.0,'RING_CAT',"
              + "'(1,70)','NECK',NULL,NULL),"
              + "(204,'EXEMPT_BLANK_HEAD',NULL,'Strength','12.0',NULL,100.0,'HELM','(1,70)',"
              + "'HEAD','   ',''),"
              + "(205,'WRONG_SLOT_SWORD',NULL,'Strength','50.0',NULL,100.0,'SWORD','(1,70)',"
              + "'MAIN_WEAPON','','True'),"
              + "(206,'COND_LOCKED_SWORD',NULL,'Strength','60.0',NULL,100.0,'SWORD','(1,70)',"
              + "'MAIN_WEAPON','QUEST_LOCK','True'),"
              + "(207,'VALID_SWORD',NULL,'Strength','35.0',NULL,100.0,'SWORD','(1,70)',"
              + "'MAIN_WEAPON','','True')");

      EquipmentDao eqDao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());

      Map<String, Double> baseStats = calc.calculate("DEFAULT", 30, eqDao.snapshot(1L)).values();
      double baseAtk = baseStats.getOrDefault("AttackPower", 0.0);
      double baseStr = baseStats.getOrDefault("Strength", 0.0);
      double baseCrit = baseStats.getOrDefault("CriticalRating", 0.0);

      // 1) Unidentified weapon (EquipInfo_Identified='False', option_choice='' / NULL) is filtered.
      exec(
          db,
          "INSERT INTO character_inventory VALUES"
              + "(2001,1,4,-1,0,5001,0,'UNID_SWORD',201,'RARE',100.0,1,1,0,NULL,'')",
          "INSERT INTO character_equipment VALUES(1,'MAIN_WEAPON',201,2001,'test')",
          "UPDATE p3_status_revision SET revision=2 WHERE character_id=1");
      EquipmentSnapshot snapUnidEmpty = eqDao.snapshot(1L);
      check(snapUnidEmpty.items().isEmpty(),
          "INV-5.1: unidentified weapon with empty option_choice must be filtered");
      double atkUnidEmpty = calc.calculate("DEFAULT", 30, snapUnidEmpty)
          .values().getOrDefault("AttackPower", 0.0);
      check(Math.abs(atkUnidEmpty - baseAtk) < 1e-6,
          "INV-5.1: unidentified weapon must add 0.0 AttackPower, got " + (atkUnidEmpty - baseAtk));

      exec(
          db,
          "UPDATE character_inventory SET option_choice=NULL WHERE id=2001",
          "UPDATE p3_status_revision SET revision=3 WHERE character_id=1");
      EquipmentSnapshot snapUnidNull = eqDao.snapshot(1L);
      check(snapUnidNull.items().isEmpty(),
          "INV-5.1: unidentified weapon with NULL option_choice must be filtered");
      double atkUnidNull = calc.calculate("DEFAULT", 30, snapUnidNull)
          .values().getOrDefault("AttackPower", 0.0);
      check(Math.abs(atkUnidNull - baseAtk) < 1e-6,
          "INV-5.1: unidentified weapon (NULL option_choice) must add 0.0 AttackPower, got "
              + (atkUnidNull - baseAtk));

      // 2) Identifying the same weapon admits it; True / NULL / blank EquipInfo_Identified load without marker.
      exec(
          db,
          "UPDATE character_inventory SET option_choice='p3:SDB-identify' WHERE id=2001",
          "INSERT INTO character_inventory VALUES"
              + "(2002,1,4,-1,0,5002,0,'EXEMPT_TRUE_RING',202,'RARE',100.0,1,1,0,NULL,''),"
              + "(2003,1,4,-1,0,5003,0,'EXEMPT_NULL_NECK',203,'RARE',100.0,1,1,0,NULL,NULL),"
              + "(2004,1,4,-1,0,5004,0,'EXEMPT_BLANK_HEAD',204,'RARE',100.0,1,1,0,NULL,'')",
          "INSERT INTO character_equipment VALUES"
              + "(1,'FINGER',202,2002,'test'),"
              + "(1,'NECK',203,2003,'test'),"
              + "(1,'HEAD',204,2004,'test')",
          "UPDATE p3_status_revision SET revision=4 WHERE character_id=1");
      EquipmentSnapshot snapIdentified = eqDao.snapshot(1L);
      check(snapIdentified.items().size() == 4,
          "INV-5.2: identified weapon + True/NULL/blank exempt items must all load, got "
              + snapIdentified.items().size());
      EquipmentSnapshot.Item loadedWeapon = snapIdentified.items().stream()
          .filter(it -> "MAIN_WEAPON".equals(it.slot()))
          .findFirst()
          .orElseThrow(() -> new AssertionError("INV-5.2: MAIN_WEAPON missing after identification"));
      check(loadedWeapon.panelAttackPower() != null
              && Math.abs(loadedWeapon.panelAttackPower() - 160.0) < 1e-6,
          "INV-5.2: identified weapon panelAttackPower must be 160.0, got "
              + loadedWeapon.panelAttackPower());
      Map<String, Double> statsIdentified = calc.calculate("DEFAULT", 30, snapIdentified).values();
      check(Math.abs((statsIdentified.getOrDefault("AttackPower", 0.0) - baseAtk) - 160.0) < 1e-6,
          "INV-5.2: identified weapon must add +160.0 AttackPower (panel_attack_power), got "
              + (statsIdentified.getOrDefault("AttackPower", 0.0) - baseAtk));
      check(Math.abs((statsIdentified.getOrDefault("Strength", 0.0) - baseStr) - 52.0) < 1e-6,
          "INV-5.2: identified weapon + blank-flag head must add +52.0 Strength, got "
              + (statsIdentified.getOrDefault("Strength", 0.0) - baseStr));
      check(Math.abs((statsIdentified.getOrDefault("CriticalRating", 0.0) - baseCrit) - 25.0) < 1e-6,
          "INV-5.2: True/NULL exempt accessories must add +25.0 CriticalRating, got "
              + (statsIdentified.getOrDefault("CriticalRating", 0.0) - baseCrit));

      // 3) Main weapon mounted in wrong slots (FINGER / EAR) is filtered and does not stack dual-weapon attack.
      exec(
          db,
          "DELETE FROM character_equipment WHERE character_id=1",
          "DELETE FROM character_inventory WHERE character_id=1",
          "INSERT INTO character_inventory VALUES"
              + "(2010,1,4,-1,0,5010,0,'VALID_SWORD',207,'RARE',100.0,1,1,0,NULL,''),"
              + "(2011,1,4,-1,0,5011,0,'WRONG_SLOT_SWORD',205,'RARE',100.0,1,1,0,NULL,''),"
              + "(2012,1,4,-1,0,5012,0,'WRONG_SLOT_SWORD',205,'RARE',100.0,1,1,0,NULL,'')",
          "INSERT INTO character_equipment VALUES"
              + "(1,'MAIN_WEAPON',207,2010,'test'),"
              + "(1,'FINGER',205,2011,'test'),"
              + "(1,'EAR',205,2012,'test')",
          "UPDATE p3_status_revision SET revision=5 WHERE character_id=1");
      EquipmentSnapshot snapWrongSlot = eqDao.snapshot(1L);
      check(snapWrongSlot.items().size() == 1
              && "MAIN_WEAPON".equals(snapWrongSlot.items().get(0).slot())
              && snapWrongSlot.items().get(0).inventoryId() == 2010L,
          "INV-5.3: weapons mounted in FINGER/EAR must be filtered, got "
              + snapWrongSlot.items().stream().map(EquipmentSnapshot.Item::slot).toList());
      double atkWrongSlot = calc.calculate("DEFAULT", 30, snapWrongSlot)
          .values().getOrDefault("AttackPower", 0.0);
      check(Math.abs((atkWrongSlot - baseAtk) - 210.0) < 1e-6,
          "INV-5.3: wrong-slot weapons must not stack AttackPower, got " + (atkWrongSlot - baseAtk));

      // 4) Non-empty StatusCondition_key is filtered even when part and identification are valid.
      exec(
          db,
          "DELETE FROM character_equipment WHERE character_id=1",
          "DELETE FROM character_inventory WHERE character_id=1",
          "INSERT INTO character_inventory VALUES"
              + "(2020,1,4,-1,0,5020,0,'COND_LOCKED_SWORD',206,'RARE',100.0,1,1,0,NULL,'')",
          "INSERT INTO character_equipment VALUES(1,'MAIN_WEAPON',206,2020,'test')",
          "UPDATE p3_status_revision SET revision=6 WHERE character_id=1");
      EquipmentSnapshot snapCond = eqDao.snapshot(1L);
      check(snapCond.items().isEmpty(),
          "INV-5.4: item with non-empty StatusCondition_key must be filtered");
      double atkCond = calc.calculate("DEFAULT", 30, snapCond)
          .values().getOrDefault("AttackPower", 0.0);
      check(Math.abs(atkCond - baseAtk) < 1e-6,
          "INV-5.4: status-conditioned weapon must add 0.0 AttackPower, got " + (atkCond - baseAtk));

      // 5) Same instance_id in lexicographically earlier illegal slot EAR and legal MAIN_WEAPON keeps MAIN_WEAPON.
      exec(
          db,
          "DELETE FROM character_equipment WHERE character_id=1",
          "DELETE FROM character_inventory WHERE character_id=1",
          "INSERT INTO character_inventory VALUES"
              + "(2030,1,4,-1,0,5030,9,'VALID_SWORD',207,'RARE',100.0,1,1,0,NULL,'')",
          "INSERT INTO character_equipment VALUES"
              + "(1,'EAR',207,2030,'test'),"
              + "(1,'MAIN_WEAPON',207,2030,'test')",
          "UPDATE p3_status_revision SET revision=7 WHERE character_id=1");
      EquipmentSnapshot snapSameInstance = eqDao.snapshot(1L);
      check(snapSameInstance.items().size() == 1
              && "MAIN_WEAPON".equals(snapSameInstance.items().get(0).slot())
              && snapSameInstance.items().get(0).inventoryId() == 2030L,
          "INV-5.5: illegal EAR row must be filtered before instance_id dedup so MAIN_WEAPON survives, got "
              + snapSameInstance.items().stream().map(EquipmentSnapshot.Item::slot).toList());

      // 6) Distinct instance_ids sharing nonzero 64-bit itemSerial in EAR (illegal) and MAIN_WEAPON (legal) keeps MAIN_WEAPON.
      exec(
          db,
          "DELETE FROM character_equipment WHERE character_id=1",
          "DELETE FROM character_inventory WHERE character_id=1",
          "INSERT INTO character_inventory VALUES"
              + "(2040,1,4,-1,0,6040,77,'VALID_SWORD',207,'RARE',100.0,1,1,0,NULL,''),"
              + "(2041,1,4,-1,0,6040,77,'VALID_SWORD',207,'RARE',100.0,1,1,0,NULL,'')",
          "INSERT INTO character_equipment VALUES"
              + "(1,'EAR',207,2040,'test'),"
              + "(1,'MAIN_WEAPON',207,2041,'test')",
          "UPDATE p3_status_revision SET revision=8 WHERE character_id=1");
      EquipmentSnapshot snapSameSerial = eqDao.snapshot(1L);
      check(snapSameSerial.items().size() == 1
              && "MAIN_WEAPON".equals(snapSameSerial.items().get(0).slot())
              && snapSameSerial.items().get(0).inventoryId() == 2041L,
          "INV-5.6: illegal EAR row must be filtered before itemSerial dedup so MAIN_WEAPON survives, got "
              + snapSameSerial.items().stream().map(EquipmentSnapshot.Item::slot).toList());
    }
    System.out.println(
        "PASS: INV-5 equip part, status condition, identification admission and pre-dedup ordering");
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path resourceRoot = args.length > 0
        ? Path.of(args[0]).toAbsolutePath().normalize()
        : Path.of("resource-minimal").toAbsolutePath().normalize();
    Path tempDir = Files.createTempDirectory("loop15-equip-authority-");
    try {
      verifyInv1ExpiryAndCacheInvalidation(tempDir, resourceRoot);
      verifyInv2ZeroDurability(tempDir, resourceRoot);
      verifyInv3DuplicateUidAndSerial(tempDir, resourceRoot);
      verifyInv4SlotAndClassAdmission(tempDir, resourceRoot);
      verifyInv5PartConditionAndIdentifyAdmission(tempDir, resourceRoot);
      verifyMinimalSchemaDegradation(tempDir, resourceRoot);
      System.out.println("ALL PASS: Loop15EquipmentAuthorityRegression");
    } finally {
      deleteRecursively(tempDir);
    }
  }
}
