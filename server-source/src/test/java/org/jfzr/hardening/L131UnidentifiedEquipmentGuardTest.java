/* 【模块职责】回归验证 L131 未鉴定装备穿戴拦截、快照过滤、预设处理与缺列兼容契约。
 * 【上游入口与下游输出】直接驱动 EquipmentActionDao、EquipmentDao.snapshot 与 EquipmentPresetDao 操作隔离 SQLite 库。
 * 【线程模型与不变量】覆盖单件/双槽穿戴拒绝与回滚、鉴定后放行、快照过滤脏行、预设保存/预览/应用及缺列向后兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 javac + java 运行 org.jfzr.hardening.L131UnidentifiedEquipmentGuardTest。
 */
package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentActionDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentPresetDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.protocol.EquipmentActionCodec;

public final class L131UnidentifiedEquipmentGuardTest {
  private static final String MARKER = "p3:SDB-identify";
  private static final String EXPECTED_ERROR = "Equipment must be identified before equipping";
  private static final String PRESET_FLAG = "jfzr.p14.ordinaryEquipmentPresets";

  private L131UnidentifiedEquipmentGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifyMarkerContractSync();
    Path tempDir = Files.createTempDirectory("jfzr-l131-unidentified-");
    String priorFlag = System.getProperty(PRESET_FLAG);
    System.setProperty(PRESET_FLAG, "true");
    try {
      verifyEquipAndPairGuards(tempDir.resolve("equip.db"));
      verifySnapshotFiltering(tempDir.resolve("snapshot.db"));
      verifyPresetHandling(tempDir.resolve("preset.db"));
      verifyMissingIdentifiedColumnCompat(tempDir.resolve("no-identified-col.db"));
      verifyMissingOptionChoiceColumnCompat(tempDir.resolve("no-option-choice-col.db"));
      System.out.println("PASS L131UnidentifiedEquipmentGuardTest");
    } finally {
      if (priorFlag == null) {
        System.clearProperty(PRESET_FLAG);
      } else {
        System.setProperty(PRESET_FLAG, priorFlag);
      }
      deleteRecursively(tempDir);
    }
  }

  private static void verifyMarkerContractSync() throws Exception {
    Class<?> valuesClass = Class.forName("org.jfzr.economy.EquipmentIdentificationValues");
    Field sourceField = valuesClass.getDeclaredField("SOURCE");
    sourceField.setAccessible(true);
    String economySource = (String) sourceField.get(null);

    Field daoMarkerField = EquipmentActionDao.class.getDeclaredField("IDENTIFIED_MARKER");
    daoMarkerField.setAccessible(true);
    String daoMarker = (String) daoMarkerField.get(null);

    require(MARKER.equals(economySource), "EquipmentIdentificationValues.SOURCE drifted: " + economySource);
    require(economySource.equals(daoMarker), "DAO IDENTIFIED_MARKER drifted from EquipmentIdentificationValues.SOURCE");
  }

  private static void verifyEquipAndPairGuards(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, true, true);
      var dao = new EquipmentActionDao(db);

      exec(db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,option_choice,expire_time) VALUES"
              + "(101,1,0,0,101,0,'UNID_HELM',1,1,0,4,'',''),"
              + "(102,1,1,1,102,0,'UNID_CHEST_SPACE',2,1,0,4,'other-tag',''),"
              + "(103,1,2,2,103,0,'TRUE_HELM',3,1,0,4,'',''),"
              + "(104,1,3,3,104,0,'NULL_CHEST',4,1,0,4,'','')");

      // Unidentified item with empty option_choice must fail.
      expectUnidentifiedFailure(
          () -> dao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true),
          "unidentified helm with empty option_choice must be rejected");
      require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=101") == 0,
          "rejected unidentified helm must remain equipped=0");
      require(scalar(db, "SELECT count(*) FROM character_equipment WHERE character_id=1") == 0,
          "rejected unidentified helm must not write character_equipment");

      // Whitespace/lowercase ' false ' with unrelated option_choice must fail.
      expectUnidentifiedFailure(
          () -> dao.change(1L, new EquipmentActionCodec.Request("BASIC", 1, "EQUIPMENT_TAB", 1), true),
          "unidentified chest with unrelated option_choice must be rejected");
      require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=102") == 0,
          "rejected unidentified chest must remain equipped=0");

      // equipPair with one valid item (103) and one unidentified item (102) must roll back atomically.
      expectUnidentifiedFailure(
          () -> dao.equipPair(
              1L,
              new EquipmentActionDao.PairSlot(0, 103L),
              new EquipmentActionDao.PairSlot(1, 102L)),
          "equipPair containing unidentified item must fail and roll back");
      require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=103") == 0,
          "equipPair rollback must revert first valid item to equipped=0");
      require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=102") == 0,
          "equipPair rollback must keep unidentified item at equipped=0");
      require(scalar(db, "SELECT count(*) FROM character_equipment WHERE character_id=1") == 0,
          "equipPair rollback must leave character_equipment empty");

      // EquipInfo_Identified='True' and NULL must equip normally.
      var trueEquip = dao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 2), true);
      require(trueEquip.equippedInstance() == 103L, "EquipInfo_Identified='True' must equip");
      var nullEquip = dao.change(1L, new EquipmentActionCodec.Request("BASIC", 1, "EQUIPMENT_TAB", 3), true);
      require(nullEquip.equippedInstance() == 104L, "EquipInfo_Identified=NULL must equip");
      dao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 2), false);
      dao.change(1L, new EquipmentActionCodec.Request("BASIC", 1, "EQUIPMENT_TAB", 3), false);

      // Identify item 101 by writing p3:SDB-identify into option_choice -> equip must succeed.
      exec(db, "UPDATE character_inventory SET option_choice='" + MARKER + "' WHERE id=101");
      var identifiedEquip =
          dao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true);
      require(identifiedEquip.equippedInstance() == 101L, "identified helm must equip");
      require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=101") == 1,
          "identified helm must be marked equipped=1");
      require(scalar(db, "SELECT instance_id FROM character_equipment WHERE character_id=1 AND slot='HEAD'") == 101L,
          "identified helm must be persisted in character_equipment");
    }
  }

  private static void verifySnapshotFiltering(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, true, true);
      // Historical dirty state: unidentified helm (201) + identified chest (202) both equipped=1.
      exec(db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,option_choice,expire_time) VALUES"
              + "(201,1,0,-1,201,0,'UNID_HELM',1,1,1,4,'',''),"
              + "(202,1,0,-1,202,0,'UNID_CHEST_SPACE',2,1,1,4,'" + MARKER + "','')",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source) VALUES"
              + "(1,'HEAD',1,201,'legacy-dirty'),"
              + "(1,'CHEST',2,202,'legacy-identified')");

      EquipmentSnapshot filtered = new EquipmentDao(db).snapshot(1L);
      require(filtered.items().size() == 1,
          "snapshot must filter unidentified equipped item, got size=" + filtered.items().size());
      require(filtered.items().getFirst().inventoryId() == 202L,
          "snapshot must keep identified chest (202)");
      require(Math.abs(filtered.items().getFirst().status().getOrDefault("AttackPower", 0f) - 250f) < 0.01f,
          "identified chest stats must remain intact");

      // After identifying 201, snapshot must include both items and their stats.
      exec(db, "UPDATE character_inventory SET option_choice='rolled|" + MARKER + "' WHERE id=201");
      EquipmentSnapshot full = new EquipmentDao(db).snapshot(1L);
      require(full.items().size() == 2,
          "snapshot must include newly identified helm, got size=" + full.items().size());
      boolean saw201 = full.items().stream().anyMatch(item -> item.inventoryId() == 201L);
      boolean saw202 = full.items().stream().anyMatch(item -> item.inventoryId() == 202L);
      require(saw201 && saw202, "snapshot must contain both 201 and 202 after identification");
    }
  }

  private static void verifyPresetHandling(Path dbPath) throws Exception {
    SoloBalance rules = new SoloBalance(true, 0, 0, 0, 1, 1, 0);
    var owner = new EquipmentPresetDao.Owner(8L, 1L);
    try (Database db = new Database(dbPath.toString(), rules)) {
      seedFullSchema(db, true, true);
      var presetDao = new EquipmentPresetDao(db);

      // Worn: slot 0 = unidentified helm (301, uid 3001), slot 1 = identified chest (302, uid 3002).
      // Bag: slot 0 = unidentified gloves (303, uid 3003), slot 1 = identified shoes (304, uid 3004).
      exec(db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,option_choice,expire_time) VALUES"
              + "(301,1,0,-1,3001,0,'UNID_HELM',1,1,1,4,'',''),"
              + "(302,1,0,-1,3002,0,'UNID_CHEST_SPACE',2,1,1,4,'" + MARKER + "',''),"
              + "(303,1,0,0,3003,0,'UNID_GLOVES',5,1,0,4,'',''),"
              + "(304,1,1,1,3004,0,'ID_SHOES',6,1,0,4,'" + MARKER + "','')",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source) VALUES"
              + "(1,'HEAD',1,301,'legacy-dirty'),"
              + "(1,'CHEST',2,302,'identified')");

      // 1. save() must skip worn unidentified HEAD (301) and only save identified CHEST (302).
      List<EquipmentPresetDao.Slot> saved = presetDao.save(owner, 1);
      require(saved.equals(List.of(new EquipmentPresetDao.Slot(1, 3002L))),
          "preset save must exclude worn unidentified equipment, got: " + saved);

      // 2. Seed historical preset 2 with:
      //    slot 0 -> 3001 (worn unidentified same-UID -> CLEAR)
      //    slot 1 -> 3002 (worn identified same-UID -> KEEP)
      //    slot 2 -> 3003 (bag unidentified -> MISSING)
      //    slot 3 -> 3004 (bag identified -> EQUIP)
      exec(db,
          "INSERT INTO p14_ordinary_preset(character_id,preset) VALUES(1,2),(1,3),(1,4)",
          "INSERT INTO p14_ordinary_preset_slot(character_id,preset,slot,uid) VALUES"
              + "(1,2,0,3001),(1,2,1,3002),(1,2,2,3003),(1,2,3,3004),"
              + "(1,3,1,3002),(1,3,3,3004),(1,3,2,3003),"
              + "(1,4,0,3001),(1,4,1,3002)");

      // Verify previewOffline via reflection.
      try (Connection conn = db.open()) {
        List<?> preview = invokePreviewOffline(conn, owner, 2);
        require(preview.size() == 4, "expected 4 preview rows, got " + preview.size());
        assertPreviewRow(preview.get(0), "HEAD", "CLEAR", null);
        assertPreviewRow(preview.get(1), "CHEST", "KEEP", "UNID_CHEST_SPACE");
        assertPreviewRow(preview.get(2), "GLOVES", "MISSING", null);
        assertPreviewRow(preview.get(3), "SHOES", "EQUIP", "ID_SHOES");
      }

      // 3. apply(preset 3) has valid bag target 3004 AND unidentified bag target 3003 -> must roll back atomically.
      boolean presetRejected = false;
      try {
        presetDao.apply(owner, 3);
      } catch (IllegalArgumentException expected) {
        presetRejected = EXPECTED_ERROR.equals(expected.getMessage());
      }
      require(presetRejected, "preset apply with unidentified bag target must throw expected IllegalArgumentException");
      require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=304") == 0,
          "preset rollback must leave identified shoes (304) unequipped");
      require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=303") == 0,
          "preset rollback must leave unidentified gloves (303) unequipped");
      require(scalar(db, "SELECT count(*) FROM character_equipment WHERE character_id=1 AND slot='HEAD'") == 1,
          "preset rollback must keep prior HEAD state intact");

      // 4. apply(preset 4) has same-UID worn unidentified HEAD (3001) + identified CHEST (3002) -> must unequip HEAD safely.
      var applied = presetDao.apply(owner, 4);
      require(applied.size() == 1 && !applied.getFirst().equip() && "HEAD".equals(applied.getFirst().slot()),
          "preset apply must unequip same-UID worn unidentified HEAD");
      require(scalar(db, "SELECT equipped FROM character_inventory WHERE id=301") == 0,
          "unequipped unidentified HEAD must return to bag");
      require(scalar(db, "SELECT count(*) FROM character_equipment WHERE character_id=1 AND slot='HEAD'") == 0,
          "HEAD slot must be cleared in character_equipment");
      require(scalar(db, "SELECT count(*) FROM character_equipment WHERE character_id=1 AND slot='CHEST'") == 1,
          "identified CHEST must remain equipped");
    }
  }

  private static void verifyMissingIdentifiedColumnCompat(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, false, true);
      var actionDao = new EquipmentActionDao(db);
      exec(db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,option_choice,expire_time) VALUES"
              + "(401,1,0,0,401,0,'UNID_HELM',1,1,0,4,'','')");

      var equipped = actionDao.change(1L, new EquipmentActionCodec.Request("BASIC", 0, "EQUIPMENT_TAB", 0), true);
      require(equipped.equippedInstance() == 401L, "missing EquipInfo_Identified column must allow equip");
      EquipmentSnapshot snap = new EquipmentDao(db).snapshot(1L);
      require(snap.items().size() == 1 && snap.items().getFirst().inventoryId() == 401L,
          "missing EquipInfo_Identified column must include item in snapshot");
    }
  }

  private static void verifyMissingOptionChoiceColumnCompat(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedFullSchema(db, true, false);
      exec(db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab,expire_time) VALUES"
              + "(501,1,0,-1,501,0,'UNID_HELM',1,1,1,4,'')",
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id,source) VALUES"
              + "(1,'HEAD',1,501,'legacy')");

      EquipmentSnapshot snap = new EquipmentDao(db).snapshot(1L);
      require(snap.items().size() == 1 && snap.items().getFirst().inventoryId() == 501L,
          "missing option_choice column must include item in snapshot under legacy contract");
    }
  }

  private static void seedFullSchema(
      Database db, boolean withIdentifiedCol, boolean withOptionChoiceCol) throws Exception {
    String identifiedDef = withIdentifiedCol ? ",EquipInfo_Identified TEXT" : "";
    String optionChoiceDef = withOptionChoiceCol ? ",option_choice TEXT DEFAULT ''" : "";
    String itemRows = withIdentifiedCol
        ? "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_Status_key,EquipInfo_Status_value,EquipInfo_BaseStatusId,EquipInfo_MaxDurability,EquipInfo_EquipPart,EquipInfo_EquipCategory,EquipInfo_LimitLevel,StatusCondition_key,EquipInfo_Identified) VALUES"
            + "(1,'UNID_HELM','',NULL,NULL,NULL,100,'HEAD','ARMOR','(1,99)','','False'),"
            + "(2,'UNID_CHEST_SPACE','',NULL,NULL,NULL,100,'CHEST','ARMOR','(1,99)','',' false '),"
            + "(3,'TRUE_HELM','',NULL,NULL,NULL,100,'HEAD','ARMOR','(1,99)','','True'),"
            + "(4,'NULL_CHEST','',NULL,NULL,NULL,100,'CHEST','ARMOR','(1,99)','',NULL),"
            + "(5,'UNID_GLOVES','',NULL,NULL,NULL,100,'GLOVES','ARMOR','(1,99)','','FALSE'),"
            + "(6,'ID_SHOES','',NULL,NULL,NULL,100,'SHOES','ARMOR','(1,99)','','False')"
        : "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_Status_key,EquipInfo_Status_value,EquipInfo_BaseStatusId,EquipInfo_MaxDurability,EquipInfo_EquipPart,EquipInfo_EquipCategory,EquipInfo_LimitLevel,StatusCondition_key) VALUES"
            + "(1,'UNID_HELM','',NULL,NULL,NULL,100,'HEAD','ARMOR','(1,99)',''),"
            + "(2,'UNID_CHEST_SPACE','',NULL,NULL,NULL,100,'CHEST','ARMOR','(1,99)',''),"
            + "(3,'TRUE_HELM','',NULL,NULL,NULL,100,'HEAD','ARMOR','(1,99)',''),"
            + "(4,'NULL_CHEST','',NULL,NULL,NULL,100,'CHEST','ARMOR','(1,99)',''),"
            + "(5,'UNID_GLOVES','',NULL,NULL,NULL,100,'GLOVES','ARMOR','(1,99)',''),"
            + "(6,'ID_SHOES','',NULL,NULL,NULL,100,'SHOES','ARMOR','(1,99)','')";

    exec(db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER,class_id INTEGER,level INTEGER,delete_at INTEGER)",
        "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,Id TEXT,ClassType INTEGER,EquipCategories TEXT)",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER,paid_expand_level INTEGER)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER,SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)",
        "CREATE TABLE inventory_tab_map(code TEXT,scope TEXT,tab_value INTEGER)",
        "CREATE TABLE equipment_slot_map(slot TEXT,required_unlock TEXT,inventory_tab TEXT,equip_tab TEXT,slot_index INTEGER,tab_index INTEGER,enabled INTEGER)",
        "CREATE TABLE character_quest_equip_unlock(character_id INTEGER,equip_part TEXT,PRIMARY KEY(character_id,equip_part))",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,EquipInfo_Status_key TEXT,EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability REAL,EquipInfo_EquipPart TEXT,EquipInfo_EquipCategory TEXT,EquipInfo_LimitLevel TEXT,StatusCondition_key TEXT"
            + identifiedDef + ")",
        "CREATE TABLE item_detail(equip_id INTEGER PRIMARY KEY,item_def_id TEXT,item_level INTEGER,grade TEXT,attack_power REAL,src_file TEXT)",
        "CREATE TABLE weapon_display_config(equip_id INTEGER PRIMARY KEY,panel_attack_power REAL)",
        "CREATE TABLE equipment_level_status(level INTEGER,status_key TEXT,factor REAL)",
        "CREATE TABLE item_status_by_level(level INTEGER,attack_power REAL)",
        "CREATE TABLE equipment_instance_status(instance_id INTEGER,kind TEXT,status_key TEXT,value REAL,source TEXT)",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,slot_key INTEGER,slot_index INTEGER,item_serial INTEGER,item_serial_hi INTEGER DEFAULT 0,item_id TEXT,item_row_id INTEGER,grade TEXT DEFAULT 'NORMAL',durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,enhance_level INTEGER DEFAULT 0,equipped INTEGER DEFAULT 0,tab INTEGER"
            + optionChoiceDef + ",expire_time TEXT)",
        "CREATE TABLE character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER,source TEXT,updated_at TEXT DEFAULT CURRENT_TIMESTAMP,PRIMARY KEY(character_id,slot))",
        "INSERT INTO game_character VALUES(1,8,1,20,NULL)",
        "INSERT INTO ClassInfo VALUES(1,'WARRIOR',1,'ARMOR')",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')",
        "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB','ROLE',4)",
        "INSERT INTO equipment_slot_map VALUES"
            + "('HEAD','','EQUIPMENT_TAB','BASIC',0,0,1),"
            + "('CHEST','','EQUIPMENT_TAB','BASIC',1,0,1),"
            + "('GLOVES','','EQUIPMENT_TAB','BASIC',2,0,1),"
            + "('SHOES','','EQUIPMENT_TAB','BASIC',3,0,1)",
        itemRows,
        "INSERT INTO item_detail VALUES"
            + "(1,'UNID_HELM',10,'RARE',150,''),"
            + "(2,'UNID_CHEST_SPACE',10,'RARE',250,''),"
            + "(3,'TRUE_HELM',10,'RARE',120,''),"
            + "(4,'NULL_CHEST',10,'RARE',180,''),"
            + "(5,'UNID_GLOVES',10,'RARE',90,''),"
            + "(6,'ID_SHOES',10,'RARE',110,'')");
  }

  private static List<?> invokePreviewOffline(
      Connection conn, EquipmentPresetDao.Owner owner, int preset) throws Exception {
    Method method = EquipmentPresetDao.class.getDeclaredMethod(
        "previewOffline", Connection.class, EquipmentPresetDao.Owner.class, int.class);
    method.setAccessible(true);
    return (List<?>) method.invoke(null, conn, owner, preset);
  }

  private static void assertPreviewRow(
      Object row, String expectedSlot, String expectedAction, String expectedDesired)
      throws Exception {
    Method slotMethod = row.getClass().getDeclaredMethod("slot");
    Method actionMethod = row.getClass().getDeclaredMethod("action");
    Method desiredMethod = row.getClass().getDeclaredMethod("desired");
    slotMethod.setAccessible(true);
    actionMethod.setAccessible(true);
    desiredMethod.setAccessible(true);
    String slot = (String) slotMethod.invoke(row);
    String action = String.valueOf(actionMethod.invoke(row));
    String desired = (String) desiredMethod.invoke(row);
    require(expectedSlot.equals(slot) && expectedAction.equals(action)
            && java.util.Objects.equals(expectedDesired, desired),
        "preview row mismatch: expected=(" + expectedSlot + "," + expectedAction + ","
            + expectedDesired + ") actual=(" + slot + "," + action + "," + desired + ")");
  }

  private static void expectUnidentifiedFailure(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalStateException failure) {
      Throwable cause = failure.getCause();
      if (cause instanceof IllegalArgumentException && EXPECTED_ERROR.equals(cause.getMessage())) {
        return;
      }
      throw new AssertionError(message + " (unexpected cause: " + cause + ")", failure);
    }
    throw new AssertionError(message + " (succeeded unexpectedly)");
  }

  private static long scalar(Database db, String query) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(query)) {
      require(rs.next(), "missing scalar row for: " + query);
      return rs.getLong(1);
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

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
