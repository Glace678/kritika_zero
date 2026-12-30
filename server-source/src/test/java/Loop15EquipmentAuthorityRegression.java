// 【模块职责】回归验证 Loop 15 装备快照准入过滤、同 UID/序列号去重、零耐久属性归零与双层缓存到期失效。
// 【上游入口与下游输出】独立运行于临时 SQLite 库，验证 EquipmentDao、StatusItemProjection 与 PlayerStatusCalculator。
// 【线程模型与不变量】单线程隔离临时库，不修改生产存档，结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 直接执行，全项 PASS 方可交付。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.feature.TitleSelection;
import org.jfzr.game.PlayerStatusCalculator;

public final class Loop15EquipmentAuthorityRegression {
  private static final String PAST = "2000-01-01 00:00:00";

  private Loop15EquipmentAuthorityRegression() {}

  public static void main(String[] args) throws Exception {
    Path resourceRoot = Path.of(args.length > 0 ? args[0] : "resource-minimal").toAbsolutePath();
    Path tempDir = Files.createTempDirectory("loop15-equip-authority-");
    try {
      verifyInv1ExpiredAndNaturalCacheExpiry(tempDir, resourceRoot);
      verifyInv1TimedTitleCacheExpiry(tempDir, resourceRoot);
      verifyInv2ZeroDurabilityProjection(tempDir, resourceRoot);
      verifyInv3DuplicateUidAndSerial(tempDir, resourceRoot);
      verifyInv4SlotAndClassAdmission(tempDir, resourceRoot);
      verifyMinimalSchemaDegradation(tempDir, resourceRoot);
      System.out.println("PASS Loop15EquipmentAuthorityRegression: all checks succeeded");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyInv1ExpiredAndNaturalCacheExpiry(Path dir, Path resourceRoot)
      throws Exception {
    Path dbPath = dir.resolve("inv1-equip.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      seedCacheRevTables(db);
      exec(
          db,
          "INSERT INTO game_character VALUES(1,1,1,50,NULL)",
          "INSERT INTO item_detail VALUES(101,'ITEM_EXPIRED',50,'NORMAL',NULL,'')",
          "INSERT INTO item_detail VALUES(102,'ITEM_TIMED',50,'NORMAL',NULL,'')",
          "INSERT INTO ItemInfo VALUES(101,'ITEM_EXPIRED','CriticalRating','80','','100','ARMOR','(1,99)','')",
          "INSERT INTO ItemInfo VALUES(102,'ITEM_TIMED','CriticalRating','40','','100','ARMOR','(1,99)','')",
          "INSERT INTO character_inventory VALUES(10,1,1001,0,'ITEM_EXPIRED',101,'NORMAL',100,1,1,0,'"
              + PAST
              + "')",
          "INSERT INTO character_inventory VALUES(11,1,1002,0,'ITEM_TIMED',102,'NORMAL',100,1,1,0,"
              + "strftime('%Y-%m-%d %H:%M:%f','now','+1.2 seconds'))",
          "INSERT INTO character_equipment VALUES(1,'UPPER',101,10)",
          "INSERT INTO character_equipment VALUES(1,'HEAD',102,11)");

      EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());
      double baseCrit = calc.calculate("WARRIOR", 50, new EquipmentSnapshot(1L, List.of(), "empty")).values()
          .getOrDefault("CriticalRating", 0.0);

      EquipmentSnapshot before = dao.snapshot(1L);
      check(before.items().size() == 1 && before.items().get(0).inventoryId() == 11L,
          "INV-1: expired item 10 must be excluded while active timed item 11 is present, got "
              + before.items());
      double critBefore = calc.calculate("WARRIOR", 50, before).values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((critBefore - baseCrit) - 40.0) < 0.01,
          "INV-1: active timed item must contribute +40 CriticalRating, got delta=" + (critBefore - baseCrit));

      // Wait past natural expiry without ANY DB write (p3_status_revision remains unchanged).
      Thread.sleep(1600L);
      EquipmentSnapshot after = dao.snapshot(1L);
      check(after.items().isEmpty(),
          "INV-1: naturally expired item 11 must invalidate snapshot cache and be excluded, got "
              + after.items());
      double critAfter = calc.calculate("WARRIOR", 50, after).values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs(critAfter - baseCrit) < 0.01,
          "INV-1: naturally expired item must contribute 0 after cache invalidation, got delta="
              + (critAfter - baseCrit));
      System.out.println("PASS INV-1a/1b: expired item filtered & natural wall-clock cache expiry");
    }
  }

  private static void verifyInv1TimedTitleCacheExpiry(Path dir, Path resourceRoot) throws Exception {
    Path dbPath = dir.resolve("inv1-title.db");
    try (Database db = openSoloDb(dbPath)) {
      seedFullSchema(db);
      seedCacheRevTables(db);
      exec(
          db,
          "INSERT INTO game_character VALUES(1,1,1,50,NULL)",
          "INSERT INTO quest_title_definition VALUES('Title_Short',"
              + "'<item><PeriodOption><Days value=\"1\"/><Status type=\"associative_array\">"
              + "<item type=\"pair\"><key value=\"CriticalRating\"/><value value=\"33\"/></item>"
              + "</Status></PeriodOption></item>')",
          "INSERT INTO character_quest_title(character_id,title_id,source_quest) VALUES(1,'Title_Short','Q1')");
      try (Connection conn = db.open()) {
        QuestAuxiliaryDao.ensureExtSchema(conn);
      }
      long expiresAtSec = Instant.now().getEpochSecond() + 2L;
      exec(
          db,
          "INSERT INTO character_quest_title_meta(character_id,title_id,event_options,expires_at)"
              + " VALUES(1,'Title_Short','',"
              + expiresAtSec
              + ")");
      TitleSelection.set(db, 1L, 0, "Title_Short");

      EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());
      EquipmentSnapshot snap = dao.snapshot(1L);
      double critActive = calc.calculate("WARRIOR", 50, snap).values().getOrDefault("CriticalRating", 0.0);

      // Sleep past title expiry with ZERO DB writes and reuse the SAME EquipmentSnapshot.
      Thread.sleep(2400L);
      double critExpired = calc.calculate("WARRIOR", 50, snap).values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((critActive - critExpired) - 33.0) < 0.01,
          "INV-1c: timed title must invalidate PlayerStatusCalculator cache on natural expiry, active="
              + critActive + " expired=" + critExpired);
      System.out.println("PASS INV-1c: timed title wall-clock cache expiry in PlayerStatusCalculator");
    }
  }

  private static void verifyInv2ZeroDurabilityProjection(Path dir, Path resourceRoot) throws Exception {
    Path dbPath = dir.resolve("inv2-durability.db");
    try (Database db = openVanillaDb(dbPath)) {
      seedFullSchema(db);
      exec(
          db,
          "INSERT INTO game_character VALUES(1,1,1,50,NULL)",
          "INSERT INTO item_detail VALUES(201,'BROKEN_HELM',50,'NORMAL',NULL,'')",
          "INSERT INTO item_detail VALUES(202,'HEALTHY_HELM',50,'NORMAL',NULL,'')",
          "INSERT INTO item_detail VALUES(203,'NO_DURA_NECK',50,'NORMAL',NULL,'')",
          "INSERT INTO ItemInfo VALUES(201,'BROKEN_HELM','CriticalRating','50','','100','ARMOR','(1,99)','')",
          "INSERT INTO ItemInfo VALUES(202,'HEALTHY_HELM','CriticalRating','50','','100','ARMOR','(1,99)','')",
          "INSERT INTO ItemInfo VALUES(203,'NO_DURA_NECK','CriticalRating','25','','0','ACCESSORY','(1,99)','')",
          "INSERT INTO character_inventory VALUES(20,1,2001,0,'BROKEN_HELM',201,'NORMAL',0,1,1,0,NULL)",
          "INSERT INTO character_inventory VALUES(21,1,2002,0,'HEALTHY_HELM',202,'NORMAL',50,1,1,0,NULL)",
          "INSERT INTO character_inventory VALUES(22,1,2003,0,'NO_DURA_NECK',203,'NORMAL',0,1,1,0,NULL)");

      EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());
      double baseCrit = calc.calculate("WARRIOR", 50, dao.snapshot(1L)).values()
          .getOrDefault("CriticalRating", 0.0);

      // Broken helmet: kept in snapshot metadata for repair, but contributes 0.0 stats.
      exec(db, "INSERT INTO character_equipment VALUES(1,'HEAD',201,20)");
      EquipmentSnapshot brokenSnap = dao.snapshot(1L);
      check(brokenSnap.items().size() == 1 && brokenSnap.items().get(0).inventoryId() == 20L,
          "INV-2: broken helmet should remain in snapshot metadata for display/repair");
      double brokenCrit = calc.calculate("WARRIOR", 50, brokenSnap).values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs(brokenCrit - baseCrit) < 0.01,
          "INV-2: zero-durability helmet must contribute 0.0 CriticalRating, got delta="
              + (brokenCrit - baseCrit));

      // Non-durability accessory (maxDurability=0, durability=0) still contributes +25.
      exec(db, "INSERT INTO character_equipment VALUES(1,'NECK',203,22)");
      double neckCrit = calc.calculate("WARRIOR", 50, dao.snapshot(1L)).values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((neckCrit - baseCrit) - 25.0) < 0.01,
          "INV-2: maxDurability=0 accessory must still contribute +25, got delta=" + (neckCrit - baseCrit));

      // Replace broken helmet with healthy helmet (durability=50): contributes +50 + 25 = +75.
      exec(db, "UPDATE character_equipment SET equip_id=202, instance_id=21 WHERE character_id=1 AND slot='HEAD'");
      double healthyCrit = calc.calculate("WARRIOR", 50, dao.snapshot(1L)).values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((healthyCrit - baseCrit) - 75.0) < 0.01,
          "INV-2: healthy helmet + accessory must contribute +75, got delta=" + (healthyCrit - baseCrit));
      System.out.println("PASS INV-2: zero-durability stat zeroing, non-durability & healthy controls");
    }
  }

  private static void verifyInv3DuplicateUidAndSerial(Path dir, Path resourceRoot) throws Exception {
    Path dbPath = dir.resolve("inv3-dedup.db");
    try (Database db = openVanillaDb(dbPath)) {
      seedFullSchema(db);
      exec(
          db,
          "INSERT INTO game_character VALUES(1,1,1,50,NULL)",
          "INSERT INTO item_detail VALUES(301,'DUP_RING',50,'NORMAL',NULL,'')",
          "INSERT INTO ItemInfo VALUES(301,'DUP_RING','CriticalRating','30','','100','ACCESSORY','(1,99)','')",
          // Instance 30 mounted in two slots (EAR & FINGER).
          "INSERT INTO character_inventory VALUES(30,1,3001,7,'DUP_RING',301,'NORMAL',100,1,1,0,NULL)",
          // Instance 31 has the EXACT SAME 64-bit serial (3001, hi=7) mounted in NECK.
          "INSERT INTO character_inventory VALUES(31,1,3001,7,'DUP_RING',301,'NORMAL',100,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES(1,'EAR',301,30)",
          "INSERT INTO character_equipment VALUES(1,'FINGER',301,30)",
          "INSERT INTO character_equipment VALUES(1,'NECK',301,31)");

      EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());
      double baseCrit = calc.calculate("WARRIOR", 50, new EquipmentSnapshot(1L, List.of(), "empty")).values()
          .getOrDefault("CriticalRating", 0.0);

      EquipmentSnapshot snap = dao.snapshot(1L);
      check(snap.items().size() == 1 && "EAR".equals(snap.items().get(0).slot()),
          "INV-3: duplicate instance_id and duplicate 64-bit serial must deduplicate to 1 item (EAR), got "
              + snap.items());
      double crit = calc.calculate("WARRIOR", 50, snap).values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((crit - baseCrit) - 30.0) < 0.01,
          "INV-3: deduplicated item must contribute only once (+30), got delta=" + (crit - baseCrit));

      // Direct defensive dedup in PlayerStatusCalculator.assembleStatus() with manual duplicate snapshot.
      EquipmentSnapshot.Item item = snap.items().get(0);
      EquipmentSnapshot manualDup = new EquipmentSnapshot(1L, List.of(item, item), "manual-dup");
      double manualCrit = calc.calculate("WARRIOR", 50, manualDup).values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((manualCrit - baseCrit) - 30.0) < 0.01,
          "INV-3: PlayerStatusCalculator defensive dedup must apply duplicate inventoryId once, got delta="
              + (manualCrit - baseCrit));
      System.out.println("PASS INV-3: instance_id, 64-bit itemSerial, and calculator defensive dedup");
    }
  }

  private static void verifyInv4SlotAndClassAdmission(Path dir, Path resourceRoot) throws Exception {
    Path dbPath = dir.resolve("inv4-admission.db");
    try (Database db = openVanillaDb(dbPath)) {
      seedFullSchema(db);
      exec(
          db,
          "INSERT INTO game_character VALUES(1,1,1,50,NULL)",
          "INSERT INTO game_character VALUES(2,1,1,50,NULL)",
          "INSERT INTO item_detail VALUES(401,'WARRIOR_SWORD',50,'NORMAL',NULL,'')",
          "INSERT INTO item_detail VALUES(402,'MAGE_STAFF',50,'NORMAL',NULL,'')",
          "INSERT INTO item_detail VALUES(403,'WARRIOR_HELM',50,'NORMAL',NULL,'')",
          "INSERT INTO item_detail VALUES(404,'LOCKED_BELT',50,'NORMAL',NULL,'')",
          "INSERT INTO item_detail VALUES(405,'DISABLED_TALISMAN',50,'NORMAL',NULL,'')",
          "INSERT INTO item_detail VALUES(406,'HIGH_LEVEL_UPPER',70,'NORMAL',NULL,'')",
          "INSERT INTO ItemInfo VALUES(401,'WARRIOR_SWORD','CriticalRating','10','','100','SWORD','(1,99)','')",
          "INSERT INTO ItemInfo VALUES(402,'MAGE_STAFF','CriticalRating','99','','100','STAFF','(1,99)','')",
          "INSERT INTO ItemInfo VALUES(403,'WARRIOR_HELM','CriticalRating','20','','100','ARMOR','(1,99)','')",
          "INSERT INTO ItemInfo VALUES(404,'LOCKED_BELT','CriticalRating','40','','100','ARMOR','(1,99)','')",
          "INSERT INTO ItemInfo VALUES(405,'DISABLED_TALISMAN','CriticalRating','60','','100','ARMOR','(1,99)','')",
          "INSERT INTO ItemInfo VALUES(406,'HIGH_LEVEL_UPPER','CriticalRating','70','','100','ARMOR','(60,99)','')",
          "INSERT INTO character_inventory VALUES(41,1,4001,0,'WARRIOR_SWORD',401,'NORMAL',100,1,1,0,NULL)",
          "INSERT INTO character_inventory VALUES(42,1,4002,0,'MAGE_STAFF',402,'NORMAL',100,1,1,0,NULL)",
          "INSERT INTO character_inventory VALUES(43,1,4003,0,'WARRIOR_HELM',403,'NORMAL',100,1,1,0,NULL)",
          "INSERT INTO character_inventory VALUES(44,1,4004,0,'LOCKED_BELT',404,'NORMAL',100,1,1,0,NULL)",
          "INSERT INTO character_inventory VALUES(45,1,4005,0,'DISABLED_TALISMAN',405,'NORMAL',100,1,1,0,NULL)",
          "INSERT INTO character_inventory VALUES(46,1,4006,0,'HIGH_LEVEL_UPPER',406,'NORMAL',100,1,1,0,NULL)",
          "INSERT INTO character_equipment VALUES(1,'MAIN_WEAPON',401,41)",
          "INSERT INTO character_equipment VALUES(1,'HEAD',403,43)",
          "INSERT INTO character_equipment VALUES(1,'BELT',404,44)",
          "INSERT INTO character_equipment VALUES(1,'TALISMAN',405,45)",
          "INSERT INTO character_equipment VALUES(1,'UPPER',406,46)");

      EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
      PlayerStatusCalculator calc = new PlayerStatusCalculator(db, resourceRoot.toString());
      double baseCrit = calc.calculate("WARRIOR", 50, new EquipmentSnapshot(1L, List.of(), "empty")).values()
          .getOrDefault("CriticalRating", 0.0);

      // Before unlocking BELT: only HEAD (20) and MAIN_WEAPON (10) are admissible.
      EquipmentSnapshot snap1 = dao.snapshot(1L);
      List<String> slots1 = snap1.items().stream().map(EquipmentSnapshot.Item::slot).toList();
      check(slots1.equals(List.of("HEAD", "MAIN_WEAPON")),
          "INV-4: expected only [HEAD, MAIN_WEAPON], got " + slots1);
      double crit1 = calc.calculate("WARRIOR", 50, snap1).values().getOrDefault("CriticalRating", 0.0);
      check(Math.abs((crit1 - baseCrit) - 30.0) < 0.01,
          "INV-4: expected +30 CriticalRating, got delta=" + (crit1 - baseCrit));

      // Unlock BELT -> now BELT is included (+40 => total +70).
      exec(db, "INSERT INTO character_quest_equip_unlock VALUES(1,'BELT','Q_BELT')");
      EquipmentSnapshot snap2 = dao.snapshot(1L);
      List<String> slots2 = snap2.items().stream().map(EquipmentSnapshot.Item::slot).toList();
      check(slots2.equals(List.of("BELT", "HEAD", "MAIN_WEAPON")),
          "INV-4: expected [BELT, HEAD, MAIN_WEAPON] after unlock, got " + slots2);

      // Simulate class promotion to class_id=2 (MAGE: STAFF|ARMOR) -> WARRIOR_SWORD (SWORD) excluded.
      exec(db, "UPDATE game_character SET class_id=2 WHERE id=1");
      EquipmentSnapshot snap3 = dao.snapshot(1L);
      List<String> slots3 = snap3.items().stream().map(EquipmentSnapshot.Item::slot).toList();
      check(slots3.equals(List.of("BELT", "HEAD")),
          "INV-4: cross-class SWORD must be excluded after class promotion, got " + slots3);
      System.out.println("PASS INV-4: locked BELT, disabled TALISMAN, level limit, and cross-class filtering");
    }
  }

  private static void verifyMinimalSchemaDegradation(Path dir, Path resourceRoot) throws Exception {
    Path dbPath = dir.resolve("minimal.db");
    try (Database db = openVanillaDb(dbPath)) {
      // Minimal schema without equipment_slot_map, character_quest_equip_unlock, ClassInfo, or expire_time.
      exec(
          db,
          "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,grade TEXT,attack_power REAL,src_file TEXT)",
          "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability TEXT,src_file TEXT)",
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_serial INTEGER,item_serial_hi INTEGER,item_id TEXT,item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,equipped INTEGER,enhance_level INTEGER)",
          "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER,PRIMARY KEY(character_id,slot))",
          "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
          "CREATE TABLE item_status_by_level(level INTEGER,attack_power REAL)",
          "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,value REAL)",
          "INSERT INTO item_detail VALUES(1,'MIN_HELM',1,'NORMAL',NULL,'')",
          "INSERT INTO ItemInfo VALUES(1,'MIN_HELM','CriticalRating','15','','100','')",
          "INSERT INTO character_inventory VALUES(1,1,101,0,'MIN_HELM',1,'NORMAL',100,1,1,0)",
          "INSERT INTO character_equipment VALUES(1,'HEAD',1,1)");
      EquipmentDao dao = new EquipmentDao(db, resourceRoot.toString());
      EquipmentSnapshot snap = dao.snapshot(1L);
      check(snap.items().size() == 1 && "HEAD".equals(snap.items().get(0).slot()),
          "Minimal schema degradation must still load valid equipped items, got " + snap.items());
      System.out.println("PASS minimal schema degradation: optional tables/columns safely skipped");
    }
  }

  private static void seedFullSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,class_id INTEGER,level INTEGER,delete_at TEXT)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,EquipCategories TEXT)",
        "INSERT INTO ClassInfo VALUES(1,1,'SWORD|ARMOR|ACCESSORY'),(2,2,'STAFF|ARMOR|ACCESSORY')",
        "CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT,tab_index INTEGER,slot_index INTEGER,inventory_tab TEXT,enabled INTEGER,required_unlock TEXT)",
        "INSERT INTO equipment_slot_map VALUES"
            + "('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL),"
            + "('HEAD','BASIC',0,1,'EQUIPMENT_TAB',1,NULL),"
            + "('UPPER','BASIC',0,2,'EQUIPMENT_TAB',1,NULL),"
            + "('NECK','BASIC',0,6,'EQUIPMENT_TAB',1,NULL),"
            + "('EAR','BASIC',0,7,'EQUIPMENT_TAB',1,NULL),"
            + "('FINGER','BASIC',0,8,'EQUIPMENT_TAB',1,NULL),"
            + "('TALISMAN','BASIC',0,12,'EQUIPMENT_TAB',0,NULL),"
            + "('BELT','BASIC',0,20,'EQUIPMENT_TAB',1,'BELT')",
        "CREATE TABLE character_quest_equip_unlock(character_id INTEGER NOT NULL,equip_part TEXT NOT NULL,source_quest TEXT NOT NULL,PRIMARY KEY(character_id,equip_part))",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,grade TEXT,attack_power REAL,src_file TEXT)",
        "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability TEXT,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,src_file TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_serial INTEGER,item_serial_hi INTEGER,item_id TEXT,item_row_id INTEGER,grade TEXT,durability REAL,stack_count INTEGER,equipped INTEGER,enhance_level INTEGER,expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE item_status_by_level(level INTEGER,attack_power REAL)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,value REAL)",
        "CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)",
        "INSERT INTO DefaultStatusData VALUES"
            + "(1,'AttackPower','Int','(0,999999999)'),"
            + "(2,'MaxHp','Int','(0,999999999)'),"
            + "(3,'CriticalRating','Float','(0,999999999)'),"
            + "(4,'DamagePlusRate','Float','(0,999999999)')",
        "CREATE TABLE vip_effect_status(vip_step TEXT,step_level INTEGER,status_key TEXT,status_value REAL)",
        "CREATE TABLE character_quest_permanent_stat(character_id INTEGER NOT NULL,status_key TEXT NOT NULL,value INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(character_id,status_key))");
  }

  private static void seedCacheRevTables(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY,revision INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE account_vip(account_id INTEGER PRIMARY KEY,vip_point INTEGER DEFAULT 0,membership_expire TEXT)",
        "CREATE TABLE vip_level_rule(level INTEGER PRIMARY KEY,tier TEXT,sub INTEGER,min_point INTEGER)",
        "CREATE TABLE p3_worn(character_id INTEGER,tab INTEGER,slot INTEGER,instance INTEGER,visible INTEGER)",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,visible INTEGER)",
        "CREATE TABLE solo_guild_progress(character_id INTEGER PRIMARY KEY,guild_level INTEGER DEFAULT 1)",
        "CREATE TABLE GuildLevelInfo(row_id INTEGER PRIMARY KEY,Level INTEGER,Status_key TEXT,Status_value TEXT)",
        "INSERT INTO GuildLevelInfo VALUES(1,1,'','')",
        "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,title_id TEXT NOT NULL,source_quest TEXT NOT NULL,UNIQUE(character_id,title_id))",
        "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))"
    );
  }

  private static Database openSoloDb(Path dbPath) {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath.toString(), SoloBalance.from(props));
  }

  private static Database openVanillaDb(Path dbPath) {
    return new Database(dbPath.toString(), SoloBalance.VANILLA);
  }

  private static void exec(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void deleteRecursively(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var paths = Files.walk(dir)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
