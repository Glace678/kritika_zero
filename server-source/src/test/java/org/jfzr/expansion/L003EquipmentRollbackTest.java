// 【模块职责】离线回归验证 L003EquipmentCompatibilityService 双表扫描、恰好满槽成功、少 1 格整笔回滚及重连后副表完整性。
// 【上游入口与下游输出】在独立临时 SQLite 库中模拟转职扣券 + 改职 + 原子卸装完整 WriteTxn。
// 【线程模型与不变量】覆盖 EQUIPMENT_TAB 与 AVATAR_TAB 分别满包回滚、PET_TAB 联动卸下、零 slot_index=-1 孤儿行与零旧时装属性残留。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.expansion.L003EquipmentRollbackTest 运行验证。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.expansion.l003.InsufficientInventorySpaceException;
import org.jfzr.expansion.l003.L003EquipmentCompatibilityService;
import org.jfzr.expansion.l003.L003EquipmentCompatibilityService.UnequipResult;
import org.jfzr.expansion.l003.L003EquipmentCompatibilityService.UnequippedItem;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.SlotKey;

public final class L003EquipmentRollbackTest {
  private static final long CHAR_ID = 1001L;
  private static final int CLASS_WARRIOR = 1;
  private static final int CLASS_MAGE = 2;

  private static final int TAB_EQUIPMENT = 0;
  private static final int TAB_CONSUME = 1;
  private static final int TAB_AVATAR = 4;
  private static final int TAB_PET = 11;

  private static final long VOUCHER_INSTANCE = 500L;

  private L003EquipmentRollbackTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l003-equip-rollback-");
    try {
      verifyEquipmentTabShortByOneRollsBack(tempDir.resolve("eq_short.db"));
      verifyAvatarTabFullRollsBack(tempDir.resolve("avatar_full.db"));
      verifyExactFitJointUnequipAndReconnectPersistence(tempDir.resolve("exact_fit.db"));
      verifyNoUnequipClassChangeBumpsStatusRevision(tempDir.resolve("no_unequip_rev.db"));
      verifyImprintingSlotUnequipAndFullBagRollback(tempDir.resolve("imprinting.db"));
      verifyItemRowIdDriftDetectedAndRollsBackWhenFull(tempDir.resolve("row_id_drift.db"));
      System.out.println("PASS L003EquipmentRollbackTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyEquipmentTabShortByOneRollsBack(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseFixture(db, 8);
      // 3 incompatible regular items need 3 slots, fill 6 of 8 slots -> only 2 free slots.
      fillBagSlots(db, TAB_EQUIPMENT, 6, 6000L);

      InsufficientInventorySpaceException caught =
          expectInsufficientSpace(() -> runSimulatedClassChange(db, CHAR_ID, CLASS_MAGE));
      require("EQUIPMENT_TAB".equals(caught.bagTabCode()), "expected EQUIPMENT_TAB failure");
      require(caught.requiredSlots() == 3, "expected requiredSlots=3, got " + caught.requiredSlots());
      require(caught.availableSlots() == 2, "expected availableSlots=2, got " + caught.availableSlots());

      assertRollbackInvariants(db);
    }
  }

  private static void verifyAvatarTabFullRollsBack(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseFixture(db, 16);
      // EQUIPMENT_TAB has plenty of space (16 free), but AVATAR_TAB is completely full.
      fillBagSlots(db, TAB_AVATAR, FeatureConfig.INVENTORY_CAP, 7000L);

      InsufficientInventorySpaceException caught =
          expectInsufficientSpace(() -> runSimulatedClassChange(db, CHAR_ID, CLASS_MAGE));
      require("AVATAR_TAB".equals(caught.bagTabCode()), "expected AVATAR_TAB failure");
      require(caught.requiredSlots() == 1, "expected requiredSlots=1, got " + caught.requiredSlots());
      require(caught.availableSlots() == 0, "expected availableSlots=0, got " + caught.availableSlots());

      assertRollbackInvariants(db);
    }
  }

  private static void verifyExactFitJointUnequipAndReconnectPersistence(Path dbPath)
      throws Exception {
    UnequipResult result;
    try (Database db = new Database(dbPath.toString())) {
      seedBaseFixture(db, 8);
      // Leave exactly 3 free slots in EQUIPMENT_TAB (slots 2, 5, 7) out of capacity 8.
      fillSpecificBagSlots(db, TAB_EQUIPMENT, List.of(0, 1, 3, 4, 6), 8000L);
      // Leave exactly 1 free slot in AVATAR_TAB (slot 10) out of FeatureConfig.INVENTORY_CAP.
      fillAllExcept(db, TAB_AVATAR, FeatureConfig.INVENTORY_CAP, 10, 8100L);
      // Leave exactly 1 free slot in PET_TAB (slot 3) out of FeatureConfig.INVENTORY_CAP.
      fillAllExcept(db, TAB_PET, FeatureConfig.INVENTORY_CAP, 3, 8200L);

      result = runSimulatedClassChange(db, CHAR_ID, CLASS_MAGE);
      require(result.unequippedItems().size() == 5, "expected 5 unequipped items");

      assertExactFitPostState(db, result);
    }

    // Reopen Database on the same SQLite file to verify post-reconnect persistence & metadata.
    try (Database reconnected = new Database(dbPath.toString())) {
      assertReconnectAndMetadataIntact(reconnected);
    }
  }

  private static void verifyNoUnequipClassChangeBumpsStatusRevision(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseFixture(db, 8);
      exec(
          db,
          "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL)",
          "DELETE FROM character_equipment WHERE instance_id IN (101,102,103)",
          "DELETE FROM p3_worn WHERE instance IN (105,107)",
          "UPDATE character_inventory SET equipped=0, slot_index=0 WHERE id IN (101,102,103,105,107)",
          "UPDATE character_inventory SET stack_count=2 WHERE id=500");

      UnequipResult first = runSimulatedClassChange(db, CHAR_ID, CLASS_MAGE);
      require(first.unequippedItems().isEmpty(), "expected zero unequipped items");
      require(
          scalar(db, "SELECT revision FROM p3_status_revision WHERE character_id=1001") == 1L,
          "no-unequip class change must insert p3_status_revision=1");

      UnequipResult second = runSimulatedClassChange(db, CHAR_ID, CLASS_WARRIOR);
      require(second.unequippedItems().isEmpty(), "expected zero unequipped items on 2nd change");
      require(
          scalar(db, "SELECT revision FROM p3_status_revision WHERE character_id=1001") == 2L,
          "second no-unequip class change must increment p3_status_revision to 2");
    }
  }

  private static void verifyImprintingSlotUnequipAndFullBagRollback(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseFixture(db, 8);
      exec(
          db,
          "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL)",
          "CREATE TABLE p8_imprinting_slot(character_id INTEGER NOT NULL, slot_type INTEGER NOT NULL,"
              + " imprinting_id TEXT NOT NULL, imprinting_grade INTEGER NOT NULL,"
              + " instance_id INTEGER, PRIMARY KEY(character_id, slot_type))",
          "INSERT INTO inventory_tab_map VALUES(3,'ROLE','MATERIAL_TAB')",
          "UPDATE ClassInfo SET EquipCategories = EquipCategories || '|WARRIOR_IMPRINT' WHERE ClassType=1",
          "INSERT INTO ItemInfo VALUES"
              + "(11,'WAR_IMPRINT_BLADE','MATERIAL_TAB','IMPRINT','WARRIOR_IMPRINT','','','',''),"
              + "(12,'COMMON_IMPRINT_STONE','MATERIAL_TAB','IMPRINT','','','','','')",
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,enhance_level,tab) VALUES"
              + "(201,1001,0,-1,900201,0,'WAR_IMPRINT_BLADE',11,1,1,3,3),"
              + "(202,1001,0,-1,900202,0,'COMMON_IMPRINT_STONE',12,1,1,3,3)",
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,instance_id) VALUES"
              + "(1001,0,'WAR_IMPRINT_BLADE',3,201),"
              + "(1001,1,'COMMON_IMPRINT_STONE',3,202)");

      // Fill MATERIAL_TAB (tab 3) to capacity 8/8 -> full bag must roll back entire class change.
      fillBagSlots(db, 3, 8, 9000L);
      InsufficientInventorySpaceException caught =
          expectInsufficientSpace(() -> runSimulatedClassChange(db, CHAR_ID, CLASS_MAGE));
      require("MATERIAL_TAB".equals(caught.bagTabCode()), "expected MATERIAL_TAB failure, got " + caught.bagTabCode());
      require(caught.requiredSlots() == 1, "expected requiredSlots=1");
      require(caught.availableSlots() == 0, "expected availableSlots=0");
      assertRollbackInvariants(db);
      require(
          scalar(db, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=1001") == 2,
          "both p8_imprinting_slot rows must remain after rollback");
      require(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE id=201 AND equipped=1 AND slot_index=-1") == 1,
          "incompatible imprinting instance 201 must remain equipped on rollback");
      require(
          scalar(db, "SELECT count(*) FROM p3_status_revision WHERE character_id=1001") == 0,
          "p3_status_revision must roll back on failure");

      // Free slot 4 in MATERIAL_TAB -> exact-fit unequip succeeds for all 6 incompatible items.
      exec(db, "DELETE FROM character_inventory WHERE character_id=1001 AND tab=3 AND slot_index=4");
      UnequipResult result = runSimulatedClassChange(db, CHAR_ID, CLASS_MAGE);
      require(result.unequippedItems().size() == 6, "expected 6 unequipped items including imprinting");
      List<UnequippedItem> impMoved =
          result.unequippedItems().stream()
              .filter(item -> L003EquipmentCompatibilityService.SOURCE_IMPRINTING.equals(item.sourceTable()))
              .toList();
      require(impMoved.size() == 1, "expected 1 p8_imprinting_slot unequipped item");
      require(impMoved.get(0).instanceId() == 201L, "expected imprinting instance 201");
      require(impMoved.get(0).bagTabValue() == 3 && impMoved.get(0).bagSlotIndex() == 4,
          "imprinting must return to MATERIAL_TAB slot 4");
      require(impMoved.get(0).bagSlotKey() == SlotKey.of(4), "imprinting slot_key mismatch");
      require(
          scalar(db, "SELECT count(*) FROM p8_imprinting_slot WHERE character_id=1001") == 1,
          "only universal imprinting 202 should remain in p8_imprinting_slot");
      require(
          scalar(db, "SELECT slot_index FROM character_inventory WHERE id=201 AND tab=3 AND equipped=0") == 4,
          "imprinting 201 must be unequipped in MATERIAL_TAB slot 4");
      require(
          scalar(db, "SELECT revision FROM p3_status_revision WHERE character_id=1001") == 1L,
          "p3_status_revision must increment to 1 on commit");
    }
  }

  private static void verifyItemRowIdDriftDetectedAndRollsBackWhenFull(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseFixture(db, 8);
      exec(
          db,
          "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL)",
          // Add duplicate ItemInfo.Id row to ensure COALESCE join never duplicates scan rows.
          "INSERT INTO ItemInfo VALUES"
              + "(99,'WAR_GREATSWORD','EQUIPMENT_TAB','MAIN_WEAPON','WARRIOR_SWORD','','','','')",
          // Drift item_row_id on equipped weapon (101) and avatar (105).
          "UPDATE character_inventory SET item_row_id=99999 WHERE id=101",
          "UPDATE character_inventory SET item_row_id=0 WHERE id=105");

      // Fill 6 of 8 slots in EQUIPMENT_TAB -> only 2 free slots, drifted weapon must still count as 3rd.
      fillBagSlots(db, TAB_EQUIPMENT, 6, 9500L);
      InsufficientInventorySpaceException caught =
          expectInsufficientSpace(() -> runSimulatedClassChange(db, CHAR_ID, CLASS_MAGE));
      require("EQUIPMENT_TAB".equals(caught.bagTabCode()), "expected EQUIPMENT_TAB failure with drifted row_id");
      require(caught.requiredSlots() == 3, "drifted weapon must be counted: requiredSlots=3, got " + caught.requiredSlots());
      assertRollbackInvariants(db);

      // Clear filler slots -> drifted weapon & drifted avatar must both unequip cleanly once.
      exec(db, "DELETE FROM character_inventory WHERE id >= 9500");
      UnequipResult result = runSimulatedClassChange(db, CHAR_ID, CLASS_MAGE);
      require(result.unequippedItems().size() == 5, "expected exactly 5 unequipped items with drifted row_ids");
      require(
          scalar(db, "SELECT equipped FROM character_inventory WHERE id=101") == 0,
          "drifted weapon 101 must be unequipped");
      require(
          scalar(db, "SELECT equipped FROM character_inventory WHERE id=105") == 0,
          "drifted avatar 105 must be unequipped");
      require(
          scalar(db, "SELECT count(*) FROM character_equipment WHERE character_id=1001") == 2,
          "only 2 compatible regular items may remain equipped");
    }
  }

  private static void assertExactFitPostState(Database db, UnequipResult result) throws Exception {
    require(scalar(db, "SELECT class_id FROM game_character WHERE id=1001") == CLASS_MAGE,
        "class_id must be updated to MAGE");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=500") == 0,
        "voucher must be deducted");
    require(scalar(db, "SELECT count(*) FROM character_equipment WHERE character_id=1001") == 2,
        "only universal ring + shared belt should remain in character_equipment");
    require(scalar(db, "SELECT count(*) FROM p3_worn WHERE character_id=1001") == 1,
        "only universal avatar should remain in p3_worn");
    require(
        scalar(
                db,
                "SELECT count(*) FROM character_inventory"
                    + " WHERE character_id=1001 AND equipped=0 AND slot_index<0")
            == 0,
        "zero slot_index=-1 orphan rows allowed");

    // Verify ascending free slot assignment and SlotKey consistency.
    List<UnequippedItem> eqMoved =
        result.unequippedItems().stream()
            .filter(item -> "EQUIPMENT_TAB".equals(item.bagTabCode()))
            .toList();
    require(eqMoved.size() == 3, "expected 3 EQUIPMENT_TAB unequipped items");
    require(eqMoved.get(0).bagSlotIndex() == 2, "first free slot must be 2");
    require(eqMoved.get(1).bagSlotIndex() == 5, "second free slot must be 5");
    require(eqMoved.get(2).bagSlotIndex() == 7, "third free slot must be 7");
    for (UnequippedItem item : result.unequippedItems()) {
      require(item.bagSlotKey() == SlotKey.of(item.bagSlotIndex()), "slot_key mismatch");
    }

    // Verify Phase3Gear.worn() and WardrobeStatusBonuses have zero residual old-class avatar stats.
    List<Phase3Gear.Worn> remainingWorn = Phase3Gear.worn(db, CHAR_ID);
    require(remainingWorn.size() == 1, "expected 1 remaining worn item");
    require(remainingWorn.get(0).instance() == 106L, "universal avatar 106 must stay worn");
    Map<String, Double> bonuses = Phase3Gear.bonuses(db, CHAR_ID);
    require(!bonuses.containsKey("WARRIOR_ONLY_ATK"), "old class avatar stat must be 0");
    require(
        Double.compare(bonuses.getOrDefault("COMMON_HP", 0.0), 50.0) == 0,
        "universal avatar stat must remain active");
  }

  private static void assertReconnectAndMetadataIntact(Database db) throws Exception {
    // Check unequipped weapon (id=101) instance identity, serial, enhance_level, and bag placement.
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT equipped, tab, slot_index, slot_key, item_serial, item_serial_hi,"
                    + " enhance_level FROM character_inventory WHERE id=101")) {
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "weapon instance 101 must survive reconnect");
        require(rs.getInt(1) == 0, "weapon must be unequipped");
        require(rs.getInt(2) == TAB_EQUIPMENT, "weapon must be in EQUIPMENT_TAB");
        int slotIdx = rs.getInt(3);
        require(slotIdx == 2 || slotIdx == 5 || slotIdx == 7, "weapon in valid free slot");
        require(rs.getInt(4) == SlotKey.of(slotIdx), "weapon slot_key must match");
        require(rs.getLong(5) == 900101L && rs.getLong(6) == 7L, "weapon serial intact");
        require(rs.getInt(7) == 15, "weapon enhance_level +15 intact");
      }
    }

    // Check avatar (id=105) in AVATAR_TAB slot 10 and pet (id=107) in PET_TAB slot 3.
    require(scalar(db, "SELECT slot_index FROM character_inventory WHERE id=105 AND tab=4 AND equipped=0") == 10,
        "avatar 105 must be in AVATAR_TAB slot 10");
    require(scalar(db, "SELECT slot_index FROM character_inventory WHERE id=107 AND tab=11 AND equipped=0") == 3,
        "pet 107 must be in PET_TAB slot 3");

    // Verify equipment_instance_status, equipment_instance_socket, equipment_instance_enchant intact.
    require(
        scalar(
                db,
                "SELECT count(*) FROM equipment_instance_status"
                    + " WHERE instance_id=101 AND kind='ENHANCE' AND status_key='ATK' AND value=777")
            == 1,
        "equipment_instance_status must be 100% preserved");
    require(
        scalar(
                db,
                "SELECT count(*) FROM equipment_instance_socket"
                    + " WHERE instance_id=101 AND socket_slot=0 AND jewel_id='RUBY_T9'")
            == 1,
        "equipment_instance_socket must be 100% preserved");
    require(
        scalar(
                db,
                "SELECT count(*) FROM equipment_instance_enchant"
                    + " WHERE instance_id=101 AND enchant_id='DRAGON_FLAME' AND enchant_value=120")
            == 1,
        "equipment_instance_enchant must be 100% preserved");
  }

  private static void assertRollbackInvariants(Database db) throws Exception {
    require(scalar(db, "SELECT class_id FROM game_character WHERE id=1001") == CLASS_WARRIOR,
        "class_id must roll back to WARRIOR");
    require(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=500") == 1,
        "class-change voucher must not be deducted on rollback");
    require(scalar(db, "SELECT count(*) FROM character_equipment WHERE character_id=1001") == 5,
        "all 5 character_equipment rows must remain equipped");
    require(scalar(db, "SELECT count(*) FROM p3_worn WHERE character_id=1001") == 3,
        "all 3 p3_worn rows must remain worn");
    require(
        scalar(
                db,
                "SELECT count(*) FROM character_inventory"
                    + " WHERE id IN (101,102,103,105,107) AND equipped=1 AND slot_index=-1")
            == 5,
        "all 5 incompatible items must remain equipped");
    require(
        scalar(
                db,
                "SELECT count(*) FROM character_inventory"
                    + " WHERE character_id=1001 AND equipped=0 AND slot_index<0")
            == 0,
        "no slot_index=-1 orphan rows allowed");
  }

  private static UnequipResult runSimulatedClassChange(
      Database db, long characterId, int targetClassId) throws Exception {
    try (Connection conn = db.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      try (PreparedStatement debit =
          conn.prepareStatement(
              "UPDATE character_inventory SET stack_count=stack_count-1"
                  + " WHERE id=? AND character_id=? AND stack_count>=1")) {
        debit.setLong(1, VOUCHER_INSTANCE);
        debit.setLong(2, characterId);
        require(debit.executeUpdate() == 1, "voucher debit failed");
      }
      try (PreparedStatement updateClass =
          conn.prepareStatement("UPDATE game_character SET class_id=? WHERE id=?")) {
        updateClass.setInt(1, targetClassId);
        updateClass.setLong(2, characterId);
        require(updateClass.executeUpdate() == 1, "class update failed");
      }
      UnequipResult result =
          L003EquipmentCompatibilityService.unequipIncompatibleInTxn(
              conn, characterId, targetClassId);
      tx.commit();
      return result;
    }
  }

  private static void seedBaseFixture(Database db, int roleBagCap) throws Exception {
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,class_id INTEGER,level INTEGER)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY,scope TEXT NOT NULL,code TEXT NOT NULL)",
        "CREATE TABLE equipment_slot_map(slot TEXT PRIMARY KEY,equip_tab TEXT,tab_index INTEGER,slot_index INTEGER,inventory_tab TEXT,enabled INTEGER,required_unlock TEXT)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,InventoryTab TEXT,EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,EquipInfo_PetInfoId TEXT,EquipInfo_EquipmentSetInfoId TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_id TEXT,item_row_id INTEGER,grade TEXT DEFAULT 'RARE',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,enhance_level INTEGER DEFAULT 0,tab INTEGER DEFAULT 0,option_choice TEXT DEFAULT '',expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER,source TEXT,PRIMARY KEY(character_id,slot))",
        "CREATE TABLE p3_worn(character_id INTEGER NOT NULL,tab INTEGER NOT NULL,slot INTEGER NOT NULL,instance INTEGER NOT NULL UNIQUE,visible INTEGER NOT NULL DEFAULT 1,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE p4_avatar_visibility(character_id INTEGER,tab INTEGER,slot INTEGER,visible INTEGER,PRIMARY KEY(character_id,tab,slot))",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL,kind TEXT NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL,source TEXT NOT NULL,PRIMARY KEY(instance_id,kind,status_key))",
        "CREATE TABLE equipment_instance_socket(instance_id INTEGER NOT NULL,socket_slot INTEGER NOT NULL,jewel_id TEXT NOT NULL,PRIMARY KEY(instance_id,socket_slot))",
        "CREATE TABLE equipment_instance_enchant(instance_id INTEGER NOT NULL,enchant_id TEXT NOT NULL,enchant_value REAL NOT NULL,PRIMARY KEY(instance_id,enchant_id))",
        "INSERT INTO game_character VALUES(1001,1,60)",
        "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1,'WARRIOR_SWORD|WARRIOR_HEAVY|COMMON_BELT|WARRIOR_AVATAR|COMMON_AVATAR|WARRIOR_PET')",
        "INSERT INTO ClassInfo VALUES(2,'MAGE',2,'MAGE_STAFF|MAGE_CLOTH|COMMON_BELT|MAGE_AVATAR|COMMON_AVATAR|MAGE_PET')",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1," + roleBagCap + ",0,'GeneralInfo_CN.xml')",
        "INSERT INTO inventory_tab_map VALUES(0,'ROLE','EQUIPMENT_TAB'),(1,'ROLE','CONSUME_TAB'),(4,'AVATAR','AVATAR_TAB'),(11,'PET','PET_TAB')",
        "INSERT INTO equipment_slot_map VALUES"
            + "('MAIN_WEAPON','BASIC',0,0,'EQUIPMENT_TAB',1,NULL),"
            + "('UPPER','BASIC',0,2,'EQUIPMENT_TAB',1,NULL),"
            + "('LOWER','BASIC',0,3,'EQUIPMENT_TAB',1,NULL),"
            + "('FINGER','BASIC',0,8,'EQUIPMENT_TAB',1,NULL),"
            + "('BELT','BASIC',0,20,'EQUIPMENT_TAB',1,NULL)",
        "INSERT INTO ItemInfo VALUES"
            + "(1,'WAR_GREATSWORD','EQUIPMENT_TAB','MAIN_WEAPON','WARRIOR_SWORD','','','',''),"
            + "(2,'WAR_PLATE_TOP','EQUIPMENT_TAB','UPPER','WARRIOR_HEAVY','','','',''),"
            + "(3,'WAR_PLATE_BOT','EQUIPMENT_TAB','LOWER','WARRIOR_HEAVY','','','',''),"
            + "(4,'UNIVERSAL_RING','EQUIPMENT_TAB','FINGER','','','','',''),"
            + "(5,'SHARED_BELT','EQUIPMENT_TAB','BELT','COMMON_BELT','','','',''),"
            + "(6,'WAR_AVATAR_TOP','AVATAR_TAB','UPPER','WARRIOR_AVATAR','','','WARRIOR_ONLY_ATK','999'),"
            + "(7,'COMMON_AVATAR_HAT','AVATAR_TAB','HEAD','COMMON_AVATAR','','','COMMON_HP','50'),"
            + "(8,'WAR_PET_WOLF','PET_TAB','PET','WARRIOR_PET','PET_WOLF','','',''),"
            + "(9,'CLASS_CHANGE_VOUCHER','CONSUME_TAB','NONE','','','','',''),"
            + "(10,'FILLER_GEAR','EQUIPMENT_TAB','HEAD','','','','','')",
        // Equipped regular gear: 3 incompatible (101,102,103) + 2 compatible (104 universal, 108 shared).
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,enhance_level,tab) VALUES"
            + "(101,1001,0,-1,900101,7,'WAR_GREATSWORD',1,1,1,15,0),"
            + "(102,1001,0,-1,900102,0,'WAR_PLATE_TOP',2,1,1,12,0),"
            + "(103,1001,0,-1,900103,0,'WAR_PLATE_BOT',3,1,1,10,0),"
            + "(104,1001,0,-1,900104,0,'UNIVERSAL_RING',4,1,1,8,0),"
            + "(108,1001,0,-1,900108,0,'SHARED_BELT',5,1,1,9,0),"
            // Equipped p3_worn: 1 incompatible avatar (105), 1 compatible avatar (106), 1 incompatible pet (107).
            + "(105,1001,0,-1,900105,0,'WAR_AVATAR_TOP',6,1,1,0,4),"
            + "(106,1001,0,-1,900106,0,'COMMON_AVATAR_HAT',7,1,1,0,4),"
            + "(107,1001,0,-1,900107,0,'WAR_PET_WOLF',8,1,1,0,11),"
            // Class-change voucher in CONSUME_TAB.
            + "(500,1001," + SlotKey.of(0) + ",0,900500,0,'CLASS_CHANGE_VOUCHER',9,1,0,0,1)",
        "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source) VALUES"
            + "(1001,'MAIN_WEAPON',1,101,'test'),"
            + "(1001,'UPPER',2,102,'test'),"
            + "(1001,'LOWER',3,103,'test'),"
            + "(1001,'FINGER',4,104,'test'),"
            + "(1001,'BELT',5,108,'test')",
        "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
            + "(1001,1,4,105,1),"
            + "(1001,1,1,106,1),"
            + "(1001,3,0,107,1)",
        "INSERT INTO equipment_instance_status VALUES(101,'ENHANCE','ATK',777,'test')",
        "INSERT INTO equipment_instance_socket VALUES(101,0,'RUBY_T9')",
        "INSERT INTO equipment_instance_enchant VALUES(101,'DRAGON_FLAME',120)");
  }

  private static void fillBagSlots(Database db, int tab, int count, long idBase) throws Exception {
    List<Integer> slots = new java.util.ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      slots.add(i);
    }
    fillSpecificBagSlots(db, tab, slots, idBase);
  }

  private static void fillAllExcept(
      Database db, int tab, int cap, int freeSlot, long idBase) throws Exception {
    List<Integer> slots = new java.util.ArrayList<>(cap - 1);
    for (int i = 0; i < cap; i++) {
      if (i != freeSlot) {
        slots.add(i);
      }
    }
    fillSpecificBagSlots(db, tab, slots, idBase);
  }

  private static void fillSpecificBagSlots(
      Database db, int tab, List<Integer> slots, long idBase) throws Exception {
    String sql =
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_id,item_row_id,stack_count,equipped,tab)"
            + " VALUES(?,?,?,?,?,?,?,?,0,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      long seq = 0L;
      for (int slot : slots) {
        long id = idBase + seq++;
        ps.setLong(1, id);
        ps.setLong(2, CHAR_ID);
        ps.setInt(3, SlotKey.of(slot));
        ps.setInt(4, slot);
        ps.setLong(5, id);
        ps.setString(6, "FILLER_GEAR");
        ps.setLong(7, 10L);
        ps.setInt(8, 1);
        ps.setInt(9, tab);
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static InsufficientInventorySpaceException expectInsufficientSpace(ThrowingAction action)
      throws Exception {
    try {
      action.run();
    } catch (InsufficientInventorySpaceException expected) {
      return expected;
    }
    throw new AssertionError("Expected InsufficientInventorySpaceException but action succeeded");
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      require(rs.next(), "scalar query returned no rows: " + sql);
      return rs.getLong(1);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
