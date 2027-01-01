/* 【模块职责】回归验证附魔线协议按 inventory_id/character_id 隔离、高位序列号穿戴查询与服务层校验加固。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库，覆盖 InventoryItemBusiness、EnchantService 与 NativeItemCodec。
 * 【线程模型与不变量】仅读写临时库并清理；验证零跨角色串读、零自身附魔漏查、部位白名单与市场绑定归属隔离。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更附魔查询或物品编解码后独立运行本回归与 PhaseDProgressionRegression。
 */

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TimeZone;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.economy.EnchantService;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.NativeItemCodec;

public final class EnchantIsolationRegression {
  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "MaxStackCount INT, Grade TEXT, EquipInfo_MaxDurability REAL, EquipInfo_EquipPart TEXT, "
        + "ItemLevel TEXT, UsableInfo_UseEffect TEXT, src_file TEXT, "
        + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
        + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
    exec(db, "CREATE TABLE item_detail(equip_id INT, attack_power REAL)");
    exec(db, "CREATE TABLE equipment_level_status(level INT, status_key TEXT, factor REAL)");
    exec(db, "INSERT INTO equipment_level_status VALUES(40,'AttackPower',1.0)");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, "
        + "character_id INT, slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, "
        + "item_id TEXT, item_row_id INT, grade TEXT, durability REAL, stack_count INT, "
        + "equipped INT, tab INT, enhance_level INT DEFAULT 0, expire_time TEXT, "
        + "option_choice TEXT)");
    exec(db, "CREATE TABLE equipment_instance_status(instance_id INT, kind TEXT, "
        + "status_key TEXT, value REAL)");
    exec(db, "INSERT INTO inventory_tab_map VALUES"
        + "('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',3,'ROLE')");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,Grade,"
        + "EquipInfo_MaxDurability,EquipInfo_EquipPart,ItemLevel,UsableInfo_UseEffect,"
        + "EquipInfo_Status_key,EquipInfo_Status_value,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
        + "(1,'Sword_A','EQUIPMENT_TAB',1,'RARE',100.0,'MAIN_WEAPON','40','',NULL,NULL,NULL,NULL),"
        + "(2,'Enchant_Attack_Rare','CONSUME_TAB',10,'RARE',0.0,'','40','ENCHANT',"
        + "'AttackPower','120.0','TargetEquipPart|IncreaseType','MAIN_WEAPON,EAR,NECK|ADD'),"
        + "(3,'Enchant_Crit_High','CONSUME_TAB',10,'HIGH',0.0,'','40','ENCHANT',"
        + "'CriticalRating','45.0','TargetEquipPart|IncreaseType','MAIN_WEAPON|ADD'),"
        + "(4,'Earring_Test','EQUIPMENT_TAB',1,'RARE',100.0,'EARRING','40','',NULL,NULL,NULL,NULL),"
        + "(5,'Necklace_Test','EQUIPMENT_TAB',1,'RARE',100.0,'NECKLACE','40','',NULL,NULL,NULL,NULL),"
        + "(6,'Quest_Relic','QUEST_TAB',1,'RARE',100.0,'MAIN_WEAPON','40','',NULL,NULL,NULL,NULL)");
    // Char A (id=1): inv 100 has serial=50,hi=0; inv 101 has serial=50,hi=1 (equipped).
    // Char B (id=2): inv 50 has serial=999,hi=0 (id collides numerically with Char A's serial=50!).
    exec(db, "INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
        + "grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
        + "(100,1,0,0,50,0,'Sword_A',1,'RARE',100.0,1,0,0,5,NULL),"
        + "(101,1,0,-1,50,1,'Sword_A',1,'RARE',100.0,1,1,0,7,NULL),"
        + "(50,2,0,0,999,0,'Sword_A',1,'RARE',100.0,1,0,0,0,NULL),"
        + "(200,1,1,1,6001,0,'Enchant_Attack_Rare',2,'RARE',0.0,10,0,1,0,NULL),"
        + "(201,1,2,2,6002,0,'Enchant_Crit_High',3,'HIGH',0.0,5,0,1,0,NULL),"
        + "(300,1,3,3,7001,0,'Earring_Test',4,'RARE',100.0,1,0,0,0,NULL),"
        + "(301,1,4,4,7002,0,'Necklace_Test',5,'RARE',100.0,1,0,0,0,'2099-12-31 23:59:59'),"
        + "(302,1,5,5,7003,0,'Sword_A',1,'RARE',100.0,1,0,0,0,'2020-01-01 00:00:00'),"
        + "(303,1,6,6,7004,0,'Enchant_Attack_Rare',2,'RARE',0.0,2,0,1,0,'2020-01-01 00:00:00'),"
        + "(304,1,7,7,7005,0,'Sword_A',1,'RARE',100.0,1,0,-1,0,NULL),"
        + "(305,1,8,8,7006,0,'Quest_Relic',6,'RARE',100.0,1,0,4,0,NULL),"
        + "(306,1,9,9,7007,0,'Sword_A',1,'RARE',100.0,1,0,1,0,NULL),"
        + "(307,1,10,-1,7008,0,'Sword_A',1,'RARE',100.0,1,0,0,0,NULL)");
  }

  private static void testCrossCharAndHighSerialIsolation(Database db, EnchantService svc)
      throws Exception {
    var r100 = svc.applyEnchant(1L, 100L, 200L, 0, new Random(11));
    var r101 = svc.applyEnchant(1L, 101L, 201L, 0, new Random(22));
    check(!r100.targetEquipped() && r101.targetEquipped(),
        "ApplyResult.targetEquipped must reflect backpack(false) vs equipped(true)");
    check("AttackPower".equals(r100.entry().statKey())
        && "ADD".equals(r100.entry().increaseType())
        && r100.entry().statValue() == 120.0f,
        "SDB exact stat must be persisted for Enchant_Attack_Rare");
    check("CriticalRating".equals(r101.entry().statKey())
        && "ADD".equals(r101.entry().increaseType())
        && r101.entry().statValue() == 45.0f,
        "SDB exact stat must be persisted for Enchant_Crit_High");
    var batch = svc.queryEnchantsByInstanceIds(1L, List.of(100L, 101L, 9999L));
    check(batch.size() == 2 && batch.get(100L).size() == 1 && batch.get(101L).size() == 1,
        "queryEnchantsByInstanceIds must return grouped entries for owner");
    check(svc.queryEnchantsByInstanceIds(2L, List.of(100L, 101L)).isEmpty(),
        "queryEnchantsByInstanceIds must enforce character isolation");

    // Char B's unenchanted backpack item (id=50, serial=999) must NOT receive Char A's enchant.
    FeatureDb.InvRow charBItem = new FeatureDb.InvRow(50L, 0, 0, 1L, "Sword_A", 1, false, null);
    Map<String, Object> charBWire = InventoryItemBusiness.inventory(charBItem, 1);
    var charBDecoded = NativeItemCodec.decode(NativeItemCodec.encode(charBWire));
    List<?> charBEnchants = (List<?>) charBDecoded.values().get("Enchants");
    check(charBEnchants.isEmpty(),
        "P6-ENCHANT-WIRE-CROSS-CHAR-LEAK: Char B item id=50 leaked enchants: " + charBEnchants);
    check(Long.valueOf(50L).equals(charBDecoded.values().get("Serial")),
        "Char B wire Serial must remain invRow.id()=50");

    // Char A's enchanted backpack item (id=100, serial=50) must return exactly 1 enchant.
    FeatureDb.InvRow charAItem = new FeatureDb.InvRow(100L, 0, 0, 1L, "Sword_A", 1, false, null);
    Map<String, Object> charAWire = InventoryItemBusiness.inventory(charAItem, 1);
    var charADecoded = NativeItemCodec.decode(NativeItemCodec.encode(charAWire));
    List<?> charAEnchants = (List<?>) charADecoded.values().get("Enchants");
    check(charAEnchants.size() == 1,
        "Char A backpack item id=100 must return 1 enchant, got: " + charAEnchants.size());
    check(Long.valueOf(100L).equals(charADecoded.values().get("Serial")),
        "Char A wire Serial must remain invRow.id()=100");

    // Direct EnchantService character isolation checks.
    check(EnchantService.loadWireEnchants(2L, 100L).isEmpty(),
        "loadWireEnchants(charB, charAInvId) must return 0");
    check(EnchantService.loadWireEnchants(1L, 100L).size() == 1,
        "loadWireEnchants(charA, charAInvId) must return 1");
    check(EnchantService.loadWireEnchantsByInventoryId(50L).isEmpty(),
        "loadWireEnchantsByInventoryId(50) must return 0");
    check(EnchantService.loadWireEnchantsByInventoryId(100L).size() == 1,
        "loadWireEnchantsByInventoryId(100) must return 1");

    // High-32-bit equipped item (id=101, serial=(1L<<32)|50L) must return its own enchant.
    long hiSerial = (1L << 32) | 50L;
    EquipmentSnapshot.Item equippedHi = new EquipmentSnapshot.Item(
        "MAIN_WEAPON", 1L, 101L, "Sword_A", 100.0, ItemHash.of("Sword_A"), hiSerial, 40,
        "RARE", 100.0f, 1, Map.of("AttackPower", 50f), Map.of(), 100.0f, 7, Map.of());
    Map<String, Object> equippedWire = InventoryItemBusiness.equipped(equippedHi);
    var equippedDecoded = NativeItemCodec.decode(NativeItemCodec.encode(equippedWire));
    List<?> equippedEnchants = (List<?>) equippedDecoded.values().get("Enchants");
    check(equippedEnchants.size() == 1,
        "High-serial equipped item id=101 must return 1 enchant, got: " + equippedEnchants.size());
    check(Long.valueOf(hiSerial).equals(equippedDecoded.values().get("Serial")),
        "Equipped wire Serial must preserve 64-bit composite serial");
    @SuppressWarnings("unchecked")
    Map<String, Object> hiEnchVal =
        (Map<String, Object>) ((Map<String, Object>) equippedEnchants.get(0)).get("Value");
    check("Enchant_Crit_High".equals(hiEnchVal.get("Id")),
        "Equipped item id=101 must carry Enchant_Crit_High, got: " + hiEnchVal.get("Id"));

    // Legacy 64-bit serial lookup with character isolation must separate hi=1 vs hi=0.
    var byHiSerial = EnchantService.loadWireEnchantsBySerial(1L, hiSerial);
    var byLoSerial = EnchantService.loadWireEnchantsBySerial(1L, 50L);
    check(byHiSerial.size() == 1 && byLoSerial.size() == 1,
        "64-bit serial lookup must distinguish hi=1 and hi=0");
    check(EnchantService.loadWireEnchantsBySerial(2L, hiSerial).isEmpty(),
        "64-bit serial lookup must enforce character isolation");
    @SuppressWarnings("unchecked")
    String hiId = (String) ((Map<String, Object>) byHiSerial.get(0).get("Value")).get("Id");
    @SuppressWarnings("unchecked")
    String loId = (String) ((Map<String, Object>) byLoSerial.get(0).get("Value")).get("Id");
    check("Enchant_Crit_High".equals(hiId) && "Enchant_Attack_Rare".equals(loId),
        "64-bit serial split mismatch: hi=" + hiId + " lo=" + loId);
    System.out.println("PASS cross-char isolation + high-32-bit equipped + 64-bit serial split");
  }

  private static void assertApplyRejected(
      Database db, EnchantService svc, long charId, long targetId, long scrollId, String reason)
      throws Exception {
    long before = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + scrollId);
    boolean rejected = false;
    try {
      svc.applyEnchant(charId, targetId, scrollId, 0, new Random(33));
    } catch (IllegalArgumentException expected) {
      rejected = true;
    }
    long after = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=" + scrollId);
    check(rejected && before == after, reason);
  }

  private static void testAccessoriesExpiryTabsAndMarketBind(Database db, EnchantService svc)
      throws Exception {
    // EARRING & NECKLACE (with future expire_time) must succeed.
    var earRes = svc.applyEnchant(1L, 300L, 200L, 0, new Random(44));
    check(earRes.entry().inventoryId() == 300L, "EARRING enchant must succeed");
    var neckRes = svc.applyEnchant(1L, 301L, 200L, 0, new Random(55));
    check(neckRes.entry().inventoryId() == 301L, "NECKLACE with future expiry must succeed");

    // Expired target, expired scroll, negative tab, QUEST_TAB, and mismatched tab must be rejected.
    assertApplyRejected(db, svc, 1L, 302L, 200L, "expired target must be rejected");
    assertApplyRejected(db, svc, 1L, 300L, 303L, "expired scroll must be rejected");
    assertApplyRejected(db, svc, 1L, 304L, 200L, "negative tab must be rejected");
    assertApplyRejected(db, svc, 1L, 305L, 200L, "QUEST_TAB item must be rejected");
    assertApplyRejected(db, svc, 1L, 306L, 200L, "tab mismatch vs inventory_tab_map must fail");

    // bindMarketProductEnchants must enforce character_id isolation and affected row count.
    try (Connection conn = db.open()) {
      boolean wrongOwnerRejected = false;
      try {
        EnchantService.bindMarketProductEnchants(conn, 2L, -88L, 100L);
      } catch (IllegalArgumentException expected) {
        wrongOwnerRejected = true;
      }
      check(wrongOwnerRejected, "bindMarketProductEnchants must reject non-owner characterId");
      check(EnchantService.loadMarketEnchantIds(-88L).isEmpty(),
          "rejected bind must not attach market_product_id");

      boolean emptyRowsRejected = false;
      try {
        EnchantService.bindMarketProductEnchants(conn, 2L, -89L, 50L);
      } catch (IllegalArgumentException expected) {
        emptyRowsRejected = true;
      }
      check(emptyRowsRejected, "bindMarketProductEnchants must reject 0 affected rows");

      int bound = EnchantService.bindMarketProductEnchants(conn, 1L, -88L, 100L);
      check(bound == 1, "owner bindMarketProductEnchants must return 1, got: " + bound);
      check("Enchant_Attack_Rare".equals(EnchantService.loadMarketEnchantIds(-88L).get(0)),
          "owner market enchant lookup must return bound enchant");
    }
    System.out.println("PASS EARRING/NECKLACE + expiry/tab validation + market bind isolation");
  }

  private static void testReadOnlySnapshotQueries(Path emptyDbPath, Path populatedDbPath)
      throws Exception {
    try (Database emptyRo = Database.readOnlySnapshot(emptyDbPath, SoloBalance.VANILLA)) {
      EnchantService.installDefaultDatabase(emptyRo);
      EnchantService roSvc = new EnchantService(emptyRo);
      check(roSvc.queryEnchants(1L, 100L).isEmpty(),
          "read-only snapshot without character_item_enchants must return empty queryEnchants");
      check(EnchantService.loadMarketEnchantIds(-88L).isEmpty(),
          "read-only snapshot without character_item_enchants must return empty market enchants");
    } finally {
      EnchantService.clearDefaultDatabase();
    }

    try (Database populatedRo = Database.readOnlySnapshot(populatedDbPath, SoloBalance.VANILLA)) {
      EnchantService.installDefaultDatabase(populatedRo);
      EnchantService roSvc = new EnchantService(populatedRo);
      var enchants = roSvc.queryEnchants(1L, 100L);
      check(enchants.size() == 1 && "Enchant_Attack_Rare".equals(enchants.get(0).enchantId()),
          "read-only snapshot with table must return persisted enchants via queryEnchants");
      var marketEnchants = EnchantService.loadMarketEnchantIds(-88L);
      check(marketEnchants.size() == 1
              && "Enchant_Attack_Rare".equals(marketEnchants.get(0)),
          "read-only snapshot with table must return persisted market enchant IDs");
    } finally {
      EnchantService.clearDefaultDatabase();
    }
    System.out.println("PASS read-only snapshot queries (missing table + populated table)");
  }

  private static void testSdbPartValidationStatsAndReadOnlyAggregation(
      Path dir, Database db, EnchantService svc) throws Exception {
    exec(db, "CREATE TABLE EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT)");
    exec(db, "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
        + "_parent_row_id TEXT, _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
    exec(db, "INSERT INTO EnchantInfo VALUES(10,'Elemental_SoulFire','MAIN_WEAPON')");
    exec(db, "INSERT INTO IncreaseStatus VALUES(1,'EnchantInfo','10','0','WeaponElemental_Fire','ADD','1')");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,Grade,"
        + "EquipInfo_MaxDurability,EquipInfo_EquipPart,ItemLevel,UsableInfo_UseEffect,"
        + "EquipInfo_Status_key,EquipInfo_Status_value,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
        + "(20,'Boots_Test','EQUIPMENT_TAB',1,'RARE',100.0,'FOOT','40','',NULL,NULL,NULL,NULL),"
        + "(21,'Orb_WeaponFire','CONSUME_TAB',10,'RARE',0.0,'','40','ENCHANT',NULL,NULL,'EnchantId','Elemental_SoulFire'),"
        + "(22,'Orb_MissingSdb','CONSUME_TAB',10,'RARE',0.0,'','40','ENCHANT',NULL,NULL,NULL,NULL),"
        + "(23,'Orb_BootSpeedRate','CONSUME_TAB',10,'RARE',0.0,'','40','ENCHANT',NULL,NULL,"
        + "'TargetEquipPart|StatKey|IncreaseType|ValueRange|RelativeRate','FOOT|MoveSpeed|RATE|(0.02, 0.05)|0.25'),"
        + "(24,'Orb_XmlTailFire','CONSUME_TAB',10,'RARE',0.0,'','40','ENCHANT',NULL,NULL,'EnchantId','XmlTail_Fire')");
    exec(db, "INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
        + "grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
        + "(400,1,10,10,8001,0,'Boots_Test',20,'RARE',100.0,1,0,0,0,NULL),"
        + "(401,1,11,11,8002,0,'Orb_WeaponFire',21,'RARE',0.0,3,0,1,0,NULL),"
        + "(402,1,12,12,8003,0,'Orb_MissingSdb',22,'RARE',0.0,2,0,1,0,NULL),"
        + "(403,1,13,13,8004,0,'Orb_BootSpeedRate',23,'RARE',0.0,2,0,1,0,NULL),"
        + "(404,1,14,14,8005,0,'Orb_XmlTailFire',24,'RARE',0.0,2,0,1,0,NULL),"
        + "(405,1,15,15,8006,0,'Sword_A',1,'RARE',100.0,1,0,0,0,NULL)");

    // Weapon-only fire orb must be strictly rejected on FOOT without consuming scroll.
    assertApplyRejected(db, svc, 1L, 400L, 401L,
        "weapon-only fire enchant orb must be rejected on FOOT without consuming");
    check(svc.queryEnchants(1L, 400L).isEmpty(), "rejected FOOT target must have 0 enchants");

    // Missing SDB definition scroll must be strictly rejected (no AttackPower fallback).
    assertApplyRejected(db, svc, 1L, 100L, 402L,
        "scroll missing SDB enchant definition must be rejected without AttackPower fallback");

    // Weapon-only fire orb succeeds on MAIN_WEAPON at slot 0 with exact SDB fields.
    var fireRes = svc.applyEnchant(1L, 405L, 401L, 0, new Random(77));
    check("Elemental_SoulFire".equals(fireRes.entry().enchantId())
        && "WeaponElemental_Fire".equals(fireRes.entry().statKey())
        && "ADD".equals(fireRes.entry().increaseType())
        && fireRes.entry().statValue() == 1.0f
        && fireRes.entry().relativeRate() == 0.0f,
        "weapon fire orb must persist exact SDB WeaponElemental_Fire/ADD/1.0");

    // Non-zero slotIndex must be rejected without consuming scroll (single-slot enforcement).
    long orbBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=401");
    boolean nonZeroRejected = false;
    try {
      svc.applyEnchant(1L, 405L, 401L, 1, new Random(78));
    } catch (IllegalArgumentException expected) {
      nonZeroRejected = true;
    }
    check(nonZeroRejected
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=401") == orbBefore,
        "non-zero slotIndex=1 must be rejected without consuming scroll");

    // RATE + (min, max) range + RelativeRate on FOOT.
    var bootRes = svc.applyEnchant(1L, 400L, 403L, 0, new Random(88));
    check("MoveSpeed".equals(bootRes.entry().statKey())
        && "RATE".equals(bootRes.entry().increaseType())
        && bootRes.entry().statValue() >= 0.02f && bootRes.entry().statValue() <= 0.05f
        && bootRes.entry().relativeRate() == 0.25f,
        "FOOT speed orb must persist RATE, range value, and RelativeRate");

    // SDB XML EnchantInfoList.xml + trailing fragment after </allm>.
    Path xmlRoot = dir.resolve("res");
    Path itemDir = xmlRoot.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(xmlRoot.resolve("Common/Database/EnchantInfoList.xml"),
        "<allm><EnchantInfoList><item type=\"resource\" value=\"/Database/Item/EnchantInfo.xml\"/></EnchantInfoList></allm>",
        StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("EnchantInfo.xml"),
        "<allm><EnchantInfo><item type=\"Apple::Sdb::EnchantInfo\"><Id value=\"XmlHead_Test\"/>"
            + "<Statuses><item type=\"Apple::IncreaseStatus\"><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/><Value value=\"50\"/></item></Statuses>"
            + "<AvailableEquipPartInfos><item type=\"array\"><item type=\"wstring\" value=\"MAIN_WEAPON\"/></item></AvailableEquipPartInfos>"
            + "</item></EnchantInfo></allm>"
            + "<item type=\"Apple::Sdb::EnchantInfo\"><Id value=\"XmlTail_Fire\"/>"
            + "<Statuses><item type=\"Apple::IncreaseStatus\"><Id value=\"ElementalEnchantFire\"/><IncreaseType value=\"ADD\"/><Value value=\"18\"/></item></Statuses>"
            + "<AvailableEquipPartInfos><item type=\"array\"><item type=\"wstring\" value=\"MAIN_WEAPON\"/></item></AvailableEquipPartInfos>"
            + "</item>",
        StandardCharsets.UTF_8);
    EnchantService xmlSvc = new EnchantService(db, xmlRoot);
    assertApplyRejected(db, xmlSvc, 1L, 400L, 404L,
        "XML weapon-only fire orb must be rejected on FOOT");
    var xmlRes = xmlSvc.applyEnchant(1L, 405L, 404L, 0, new Random(99));
    check("XmlTail_Fire".equals(xmlRes.entry().enchantId())
        && "ElementalEnchantFire".equals(xmlRes.entry().statKey())
        && "ADD".equals(xmlRes.entry().increaseType())
        && xmlRes.entry().statValue() == 18.0f,
        "XML trailing-fragment EnchantInfo must resolve exact SDB stat");

    // Legacy multi-slot rows remain readable via queryEnchantsByInstanceIds for backward compatibility.
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,applied_at) "
        + "VALUES(1,405,1,'Legacy_Slot1','Orb_WeaponFire','RARE','AttackPower','ADD',10.0,0.0,1)");
    var legacyBatch = svc.queryEnchantsByInstanceIds(1L, List.of(405L));
    check(legacyBatch.containsKey(405L) && legacyBatch.get(405L).size() == 2,
        "queryEnchantsByInstanceIds must remain compatible with historical multi-slot rows");

    // Read-only connection on empty DB without character_item_enchants must not write DDL.
    Path roDbPath = dir.resolve("ro-empty.db");
    try (Database initRo = new Database(roDbPath.toString())) {
      exec(initRo, "CREATE TABLE dummy(id INT)");
    }
    try (Database roDb = Database.readOnlySnapshot(roDbPath, SoloBalance.VANILLA);
        Connection roConn = roDb.open()) {
      check(EnchantService.loadEnchantsByInstanceIds(roConn, 1L, List.of(100L)).isEmpty(),
          "read-only loadEnchantsByInstanceIds must return empty without DDL");
    }
    System.out.println("PASS SDB stats + weapon-vs-FOOT rejection + XML fallback + read-only aggregation");
  }

  private static void testMarketEscrowSlotAndUtcExpiry(Database db, EnchantService svc)
      throws Exception {
    // 1. Escrowed enchant (market_product_id = -88) must resist removeEnchant and replaceEnchant
    // both while still in character_inventory and after being removed from character_inventory.
    long scrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=200");
    boolean removeEscrowRejected = false;
    try {
      svc.removeEnchant(1L, 100L, 0);
    } catch (IllegalStateException expected) {
      removeEscrowRejected = true;
    }
    check(removeEscrowRejected,
        "removeEnchant must throw IllegalStateException on market-escrowed enchant while item row exists");
    check(queryLong(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=100 AND market_product_id=-88") == 1,
        "market-escrowed enchant row must remain intact after removeEnchant");
    boolean replaceEscrowRejected = false;
    try {
      svc.replaceEnchant(1L, 100L, 200L, 0, new Random(66));
    } catch (IllegalStateException expected) {
      replaceEscrowRejected = true;
    }
    check(replaceEscrowRejected
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=200") == scrollBefore
        && "Enchant_Attack_Rare".equals(EnchantService.loadMarketEnchantIds(-88L).get(0)),
        "replaceEnchant on market-escrowed row must throw IllegalStateException and roll back scroll");

    exec(db, "DELETE FROM character_inventory WHERE id=100");
    boolean removeMissingRejected = false;
    try {
      svc.removeEnchant(1L, 100L, 0);
    } catch (IllegalArgumentException expected) {
      removeMissingRejected = true;
    }
    check(removeMissingRejected
        && "Enchant_Attack_Rare".equals(EnchantService.loadMarketEnchantIds(-88L).get(0)),
        "removeEnchant on removed/escrowed item must throw IllegalArgumentException and preserve row");
    boolean replaceMissingRejected = false;
    try {
      svc.replaceEnchant(1L, 100L, 200L, 0, new Random(67));
    } catch (IllegalArgumentException expected) {
      replaceMissingRejected = true;
    }
    check(replaceMissingRejected
        && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=200") == scrollBefore
        && "Enchant_Attack_Rare".equals(EnchantService.loadMarketEnchantIds(-88L).get(0)),
        "replaceEnchant on removed/escrowed item must throw IllegalArgumentException and roll back scroll");

    // 2. Unequipped negative slot_index=-1 must be rejected, while equipped=1, slot_index=-1 still works.
    assertApplyRejected(db, svc, 1L, 307L, 200L, "unequipped slot_index=-1 must be rejected");
    var equippedExtra = svc.applyEnchant(1L, 101L, 200L, 0, new Random(68));
    check(equippedExtra.entry().inventoryId() == 101L && equippedExtra.entry().slotIndex() == 0,
        "equipped item with slot_index=-1 must remain enchantable");

    // 3. Expiration check must compare against UTC regardless of non-UTC JVM default timezone.
    DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    String plus2hUtc = LocalDateTime.now(ZoneOffset.UTC).plusHours(2).format(fmt);
    String minus2hUtc = LocalDateTime.now(ZoneOffset.UTC).minusHours(2).format(fmt);
    exec(db, "INSERT INTO character_inventory("
        + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
        + "grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
        + "(308,1,11,11,7009,0,'Sword_A',1,'RARE',100.0,1,0,0,0,'" + plus2hUtc + "'),"
        + "(309,1,12,12,7010,0,'Sword_A',1,'RARE',100.0,1,0,0,0,'" + minus2hUtc + "')");
    TimeZone origTz = TimeZone.getDefault();
    try {
      TimeZone.setDefault(TimeZone.getTimeZone("GMT+08:00"));
      var utcFutureRes = svc.applyEnchant(1L, 308L, 200L, 0, new Random(69));
      check(utcFutureRes.entry().inventoryId() == 308L,
          "UTC+2h item must be accepted even when JVM default timezone is GMT+08:00");
      TimeZone.setDefault(TimeZone.getTimeZone("GMT-08:00"));
      assertApplyRejected(db, svc, 1L, 309L, 200L,
          "UTC-2h expired item must be rejected even when JVM default timezone is GMT-08:00");
    } finally {
      TimeZone.setDefault(origTz);
    }
    System.out.println("PASS market escrow guard + unequipped negative slot guard + UTC expiry check");
  }

  private static void testSoftDeleteAndCatalogJoinMismatch(Path dir) throws Exception {
    Path softDbPath = dir.resolve("soft-delete-catalog.db");
    try (Database db = new Database(softDbPath.toString())) {
      seedSchema(db);
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, delete_at TEXT)");
      exec(db, "INSERT INTO game_character VALUES(1, NULL), (2, '2026-01-01 00:00:00')");
      exec(db, "INSERT INTO character_inventory("
          + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
          + "grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
          + "(501,1,15,15,9001,0,'Spoofed_Sword',1,'RARE',100.0,1,0,0,0,NULL),"
          + "(502,1,16,16,9002,0,'Spoofed_Scroll',2,'RARE',0.0,3,0,1,0,NULL),"
          + "(503,2,1,1,9003,0,'Enchant_Attack_Rare',2,'RARE',0.0,3,0,1,0,NULL)");
      EnchantService svc = new EnchantService(db);
      try (Connection conn = db.open()) {
        EnchantService.ensureSchema(conn);
      }
      exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
          + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,applied_at) "
          + "VALUES(2,50,0,'Enchant_Attack_Rare','Enchant_Attack_Rare','RARE','AttackPower','ADD',120.0,0.0,1)");

      // item_row_id vs item_id mismatch must be rejected for both target and scroll.
      assertApplyRejected(db, svc, 1L, 501L, 200L,
          "readOwnedItem must reject target with mismatched item_row_id and item_id");
      assertApplyRejected(db, svc, 1L, 100L, 502L,
          "readOwnedItem must reject scroll with mismatched item_row_id and item_id");
      check(svc.queryEnchants(1L, 100L).isEmpty() && svc.queryEnchants(1L, 501L).isEmpty(),
          "mismatched item_row_id/item_id rejections must not persist enchants");

      // Soft-deleted character (id=2) must be rejected on apply, replace, and remove.
      assertApplyRejected(db, svc, 2L, 50L, 503L,
          "soft-deleted character must be rejected by applyEnchant");
      long char2ScrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=503");
      boolean replaceRejected = false;
      try {
        svc.replaceEnchant(2L, 50L, 503L, 0, new Random(71));
      } catch (IllegalArgumentException expected) {
        replaceRejected = true;
      }
      boolean removeRejected = false;
      try {
        svc.removeEnchant(2L, 50L, 0);
      } catch (IllegalArgumentException expected) {
        removeRejected = true;
      }
      check(replaceRejected && removeRejected
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=503") == char2ScrollBefore
          && svc.queryEnchants(2L, 50L).size() == 1,
          "soft-deleted character replaceEnchant/removeEnchant must throw and preserve scroll and enchant");

      // Active character (id=1, delete_at IS NULL) must still succeed on apply and remove.
      var ok = svc.applyEnchant(1L, 100L, 200L, 0, new Random(72));
      check(ok.entry().inventoryId() == 100L && svc.removeEnchant(1L, 100L, 0),
          "active character with delete_at IS NULL must still apply and remove enchant");
      System.out.println("PASS soft-deleted character block + item_row_id/item_id join mismatch rejection");
    } finally {
      Files.deleteIfExists(softDbPath);
    }
  }

  private static void testInstanceGradeNullLevelTradeAndXmlFallback(Path dir) throws Exception {
    Path guardDbPath = dir.resolve("grade-null-trade-xml.db");
    Path xmlRoot = dir.resolve("xml-fallback-res");
    Path itemDir = xmlRoot.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(xmlRoot.resolve("Common/Database/EnchantInfoList.xml"),
        "<allm><EnchantInfoList><item type=\"resource\" value=\"/Database/Item/EnchantInfo.xml\"/></EnchantInfoList></allm>",
        StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("EnchantInfo.xml"),
        "<allm><EnchantInfo><item type=\"Apple::Sdb::EnchantInfo\"><Id value=\"Scroll_XmlByItemId\"/>"
            + "<Statuses><item type=\"Apple::IncreaseStatus\"><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/><Value value=\"66\"/></item></Statuses>"
            + "<AvailableEquipPartInfos><item type=\"array\"><item type=\"wstring\" value=\"MAIN_WEAPON\"/></item></AvailableEquipPartInfos>"
            + "</item></EnchantInfo></allm>",
        StandardCharsets.UTF_8);
    try (Database db = new Database(guardDbPath.toString())) {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, delete_at TEXT)");
      exec(db, "INSERT INTO game_character VALUES(1, NULL, NULL), (2, 65, NULL)");
      exec(db, "CREATE TABLE trade_sessions(trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, "
          + "partner_id INTEGER NOT NULL DEFAULT 0, target_name TEXT NOT NULL, status TEXT NOT NULL)");
      exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
          + "MaxStackCount INT, Grade TEXT, EquipInfo_EquipPart TEXT, ItemLevel TEXT, "
          + "UsableInfo_UseEffect TEXT, UsableInfo_TargetLimitGrade TEXT, "
          + "UsableInfo_TargetLimitItemLevel TEXT, UsableInfo_LimitLevel TEXT, "
          + "UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
      exec(db, "CREATE TABLE EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT, "
          + "StatKey TEXT, IncreaseType TEXT, StatValue TEXT, RelativeRate TEXT)");
      exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INT, "
          + "slot_index INT, item_id TEXT, item_row_id INT, grade TEXT, stack_count INT, equipped INT, tab INT)");
      exec(db, "INSERT INTO ItemInfo VALUES"
          + "(1,'Sword_RandomGrade','EQUIPMENT_TAB',1,'LOW','MAIN_WEAPON','60','','','','','',''),"
          + "(2,'Scroll_Grade35','CONSUME_TAB',10,'RARE','','60','ENCHANT','(3,5)','(0,0)','(0,0)','',''),"
          + "(3,'Scroll_Lv6070','CONSUME_TAB',10,'RARE','','60','ENCHANT','(0,0)','(0,0)','(60,70)','',''),"
          + "(4,'Scroll_XmlByItemId','CONSUME_TAB',10,'RARE','','60','ENCHANT','(0,0)','(0,0)','(0,0)','','')");
      exec(db, "INSERT INTO EnchantInfo VALUES"
          + "(1,'Scroll_Grade35','MAIN_WEAPON','AttackPower','ADD','90','0'),"
          + "(2,'Scroll_Lv6070','MAIN_WEAPON','AttackPower','ADD','110','0')");
      exec(db, "INSERT INTO character_inventory VALUES"
          + "(101,1,0,'Sword_RandomGrade',1,'RARE',1,0,0),"
          + "(102,1,1,'Scroll_Grade35',2,'RARE',3,0,1),"
          + "(103,1,2,'Scroll_Lv6070',3,'RARE',3,0,1),"
          + "(104,1,3,'Scroll_XmlByItemId',4,'RARE',3,0,1)");

      EnchantService svc = new EnchantService(db, xmlRoot);
      // 1. ItemInfo.Grade='LOW' but instance grade='RARE' (rank 3) passes TargetLimitGrade='(3,5)'.
      var gradeRes = svc.applyEnchant(1L, 101L, 102L, 0, new Random(81));
      check("Scroll_Grade35".equals(gradeRes.entry().enchantId()) && gradeRes.remainingScrolls() == 2,
          "instance grade='RARE' must override ItemInfo.Grade='LOW' for (3,5) scroll");

      // 2. LimitLevel='(60,70)' with game_character.level IS NULL must fail-closed.
      assertApplyRejected(db, svc, 1L, 101L, 103L,
          "LimitLevel='(60,70)' with game_character.level IS NULL must be rejected");

      // 3. No explicit EnchantId param falls back to item_id in XML catalog.
      var xmlByItemRes = svc.applyEnchant(1L, 101L, 104L, 0, new Random(82));
      check("Scroll_XmlByItemId".equals(xmlByItemRes.entry().enchantId())
          && xmlByItemRes.entry().statValue() == 66.0f,
          "XML catalog fallback by lookupId (item_id) must succeed without explicit EnchantId param");

      // 4. Active face-to-face trade_sessions(status='OPEN') blocks applyEnchant and removeEnchant.
      exec(db, "INSERT INTO trade_sessions VALUES('t-open-1',1,2,'Bob','OPEN')");
      long scrollBeforeTrade = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=102");
      boolean tradeApplyBlocked = false;
      try {
        svc.applyEnchant(1L, 101L, 102L, 0, new Random(83));
      } catch (IllegalStateException expected) {
        tradeApplyBlocked = true;
      }
      boolean tradeRemoveBlocked = false;
      try {
        svc.removeEnchant(1L, 101L, 0);
      } catch (IllegalStateException expected) {
        tradeRemoveBlocked = true;
      }
      check(tradeApplyBlocked && tradeRemoveBlocked
          && queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=102") == scrollBeforeTrade
          && svc.queryEnchants(1L, 101L).size() == 1,
          "active trade_sessions(status='OPEN') must block applyEnchant and removeEnchant without mutation");
      System.out.println("PASS instance grade + null char level fail-closed + XML lookupId fallback + active trade guard");
    } finally {
      Files.deleteIfExists(guardDbPath);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("enchant-isolation-reg-");
    Path dbPath = dir.resolve("test.db");
    Path emptyDbPath = dir.resolve("empty.db");
    try {
      try (Database emptyDb = new Database(emptyDbPath.toString())) {
        seedSchema(emptyDb);
      }
      try (Database db = new Database(dbPath.toString())) {
        seedSchema(db);
        EnchantService.installDefaultDatabase(db);
        InventoryItemBusiness.bind(db, new EquipmentDao(db));
        EnchantService svc = new EnchantService(db);
        testCrossCharAndHighSerialIsolation(db, svc);
        testAccessoriesExpiryTabsAndMarketBind(db, svc);
        testSdbPartValidationStatsAndReadOnlyAggregation(dir, db, svc);
        testMarketEscrowSlotAndUtcExpiry(db, svc);
      } finally {
        EnchantService.clearDefaultDatabase();
      }
      testReadOnlySnapshotQueries(emptyDbPath, dbPath);
      testSoftDeleteAndCatalogJoinMismatch(dir);
      testInstanceGradeNullLevelTradeAndXmlFallback(dir);
      System.out.println("ALL ENCHANT ISOLATION REGRESSION CHECKS PASSED");
    } finally {
      EnchantService.clearDefaultDatabase();
      try (var walk = Files.walk(dir)) {
        walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
          try {
            Files.deleteIfExists(p);
          } catch (Exception ignored) {
          }
        });
      }
    }
  }
}
