// 【模块职责】复现 L065 F1 负槽吞没与硬编码超限堆叠、限时打孔/升孔材料放行，并验证守卫胶囊正反向断言。
// 【上游入口与下游输出】驱动现役 JewelSocketService 0xCC18/0x0459/0x8CA4 与 L065_JewelCombineSlotGuard，核对 SQLite 实态与同步包。
// 【线程模型与不变量】每组用例隔离于独立临时 SQLite 库与 XML 规则夹具；结束时统一清理批写引擎与规则缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】次日接线合入 JewelSocketSchema/JewelSocketService 后，将基线复现预期切换为拦截态。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.feature.JewelSocketService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.feature.P12WaveHandlers;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L065_JewelCombineSlotGuard;
import org.jfzr.redteam.guards.L065_JewelCombineSlotGuard.StackTarget;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;

public final class L065_JewelCombineSlotFuzzTest {
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int JEWEL_TAB = InventoryTabIndex.of("JEWEL_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static int assertions;

  private L065_JewelCombineSlotFuzzTest() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyF1LiveNegativeSlotSwallowAndGuardFix();
      verifyF1LiveHardcodedOverStackAndCatalogCap();
      verifyGuardExcludesImprintingBoundRows();
      verifyTimedSocketMaterialLiveAndGuardReject();
      verifyNormalCombineStackAndSocketLifecycle();
      verifyMinimalSchemaFallbackCompatibility();
      System.out.println("PASS L065_JewelCombineSlotFuzzTest assertions=" + assertions);
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      P12WaveRouter.shutdownAllBatchEngines();
    }
  }

  private static void verifyF1LiveNegativeSlotSwallowAndGuardFix() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-f1-negslot-");
    try (Database db = openFixtureDb(dir, "f1-neg.db")) {
      insertCharacter(db, 1001, "F1Probe", 50_000L);
      insertItem(db, 1001, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 4, 0, null);
      insertItem(db, 1001, MATERIAL_TAB, 0, "Mat_Catalyst_01", 2, 0, null);
      long negRow = insertItem(db, 1001, JEWEL_TAB, -1, "Jewel_Ruby_Lv2", 1, 0, null);
      long validRow = insertItem(db, 1001, JEWEL_TAB, 5, "Jewel_Ruby_Lv2", 1, 0, null);

      Session hero = makeOfflineSession(1001, "F1Probe");
      Map<String, Object> liveOv = applyLogic(
          db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 0));
      check(intVal(liveOv, "Result") == 0, "live F1 0xCC18 returns Result=0");
      List<InventorySlotSync> liveSynced = syncedSlots(liveOv);
      check(L065_JewelCombineSlotGuard.hasNegativeSlotSync(liveSynced),
          "live F1 0xCC18 emits negative slot_index=-1 sync packet");
      check(queryStackById(db, negRow) == 2 && queryStackById(db, validRow) == 1,
          "live F1 0xCC18 swallows output into slot_index=-1 instead of slot_index=5");

      try (Connection conn = db.open()) {
        InventorySlotSync guarded = L065_JewelCombineSlotGuard.tryStackExistingJewelInTx(
            conn, 1001, "Jewel_Ruby_Lv2", 1, JEWEL_TAB, true);
        check(guarded != null && guarded.slot() == 5 && guarded.tab() == JEWEL_TAB,
            "guard routes stack to visible slot_index=5");
        check(!L065_JewelCombineSlotGuard.hasNegativeSlotSync(List.of(guarded)),
            "guard sync packet contains zero negative slot indices");
      }
      check(queryStackById(db, negRow) == 2 && queryStackById(db, validRow) == 2,
          "guard leaves slot_index=-1 untouched and increments slot_index=5");

      try (Connection conn = db.open();
          PreparedStatement del = conn.prepareStatement("DELETE FROM character_inventory WHERE id = ?")) {
        del.setLong(1, validRow);
        del.executeUpdate();
        InventorySlotSync onlyNeg = L065_JewelCombineSlotGuard.tryStackExistingJewelInTx(
            conn, 1001, "Jewel_Ruby_Lv2", 1, JEWEL_TAB, true);
        check(onlyNeg == null, "guard returns null when only slot_index=-1 exists (forces new legal slot)");
      }
      check(queryStackById(db, negRow) == 2, "slot_index=-1 remains untouched when no valid slot exists");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyF1LiveHardcodedOverStackAndCatalogCap() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-f1-cap-");
    try (Database db = openFixtureDb(dir, "f1-cap.db")) {
      seedItemInfoCatalog(db);
      insertCharacter(db, 1002, "CapProbe", 50_000L);
      insertItem(db, 1002, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0, null);
      insertItem(db, 1002, MATERIAL_TAB, 0, "Mat_Catalyst_01", 1, 0, null);
      long slot5 = insertItem(db, 1002, JEWEL_TAB, 5, "Jewel_Ruby_Lv2", 2, 0, null);
      long singleRow = insertItem(db, 1002, JEWEL_TAB, 6, "Jewel_Unique_Lv2", 1, 0, null);

      Session hero = makeOfflineSession(1002, "CapProbe");
      Map<String, Object> liveOv = applyLogic(
          db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 0));
      check(intVal(liveOv, "Result") == 0, "live 0xCC18 completes against catalog-capped stack");
      check(queryStackById(db, slot5) == 3,
          "live 0xCC18 ignores ItemInfo.MaxStackCount=2 due to hardcoded 9999");

      try (Connection conn = db.open()) {
        check(L065_JewelCombineSlotGuard.resolveMaxStackCount(conn, "Jewel_Ruby_Lv2") == 2,
            "guard resolves ItemInfo.MaxStackCount=2 for Jewel_Ruby_Lv2");
        check(L065_JewelCombineSlotGuard.resolveMaxStackCount(conn, "Jewel_Unique_Lv2") == 1,
            "guard resolves ItemInfo.MaxStackCount=1 for Jewel_Unique_Lv2");
        check(L065_JewelCombineSlotGuard.resolveMaxStackCount(conn, "Jewel_BadMeta") == 1,
            "guard fails closed to 1 for malformed MaxStackCount catalog row");
        check(L065_JewelCombineSlotGuard.resolveMaxStackCount(conn, "Jewel_Unknown")
            == L065_JewelCombineSlotGuard.DEFAULT_FALLBACK_MAX_STACK,
            "guard falls back to DEFAULT_FALLBACK_MAX_STACK when itemId absent from ItemInfo");
        check(L065_JewelCombineSlotGuard.tryStackExistingJewelInTx(
            conn, 1002, "Jewel_Ruby_Lv2", 1, JEWEL_TAB, true) == null,
            "guard refuses to over-stack Jewel_Ruby_Lv2 past MaxStackCount=2");
        check(L065_JewelCombineSlotGuard.tryStackExistingJewelInTx(
            conn, 1002, "Jewel_Unique_Lv2", 1, JEWEL_TAB, true) == null,
            "guard refuses to merge MaxStackCount=1 item");
      }
      check(queryStackById(db, singleRow) == 1, "non-stackable item remains stack_count=1");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyGuardExcludesImprintingBoundRows() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-imprint-");
    try (Database db = openFixtureDb(dir, "imprint.db")) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE p8_imprinting_slot("
                + "character_id INTEGER NOT NULL, slot_type INTEGER NOT NULL, "
                + "imprinting_id TEXT NOT NULL, imprinting_grade INTEGER NOT NULL DEFAULT 1, "
                + "instance_id INTEGER)");
      }
      insertCharacter(db, 1003, "ImprintHero", 50_000L);
      long boundRow = insertItem(db, 1003, JEWEL_TAB, 2, "Jewel_Ruby_Lv2", 1, 0, null);
      long freeRow = insertItem(db, 1003, JEWEL_TAB, 7, "Jewel_Ruby_Lv2", 1, 0, null);
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "INSERT INTO p8_imprinting_slot(character_id, slot_type, imprinting_id, imprinting_grade, instance_id) "
                  + "VALUES (1003, 1, 'Jewel_Ruby_Lv2', 1, ?)")) {
        ps.setLong(1, boundRow);
        ps.executeUpdate();
      }
      try (Connection conn = db.open()) {
        Optional<StackTarget> target = L065_JewelCombineSlotGuard.findSafeStackTarget(
            conn, 1003, "Jewel_Ruby_Lv2", 1, JEWEL_TAB, true);
        check(target.isPresent() && target.get().rowId() == freeRow && target.get().slotIndex() == 7,
            "guard skips p8_imprinting_slot-bound slot 2 and picks unbound slot 7");
        InventorySlotSync sync = L065_JewelCombineSlotGuard.tryStackExistingJewelInTx(
            conn, 1003, "Jewel_Ruby_Lv2", 1, JEWEL_TAB, true);
        check(sync != null && sync.slot() == 7, "guard stacks onto unbound slot 7");
        expectRejected(() -> L065_JewelCombineSlotGuard.assertSocketMaterialSlotPermanent(
            conn, 1003, JEWEL_TAB, 2), "guard rejects p8_imprinting_slot-bound item as socket material");
      }
      check(queryStackById(db, boundRow) == 1 && queryStackById(db, freeRow) == 2,
          "imprinting-bound row untouched while unbound row incremented");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyTimedSocketMaterialLiveAndGuardReject() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-timed-mat-");
    try (Database db = openFixtureDb(dir, "timed-mat.db")) {
      insertCharacter(db, 1004, "TimedProbe", 50_000L);
      insertItem(db, 1004, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      long timedDrill = insertItem(
          db, 1004, MATERIAL_TAB, 0, "Mat_Drill_01", 2, 0, "2099-12-31T23:59:59Z");
      long timedPolish = insertItem(
          db, 1004, MATERIAL_TAB, 1, "Mat_Polish_01", 2, 0, "2099-12-31 23:59:59");
      long permDrill = insertItem(db, 1004, MATERIAL_TAB, 2, "Mat_Drill_01", 2, 0, null);
      long permPolish = insertItem(db, 1004, MATERIAL_TAB, 3, "Mat_Polish_01", 2, 0, "   ");

      try (Connection conn = db.open()) {
        expectRejected(() -> L065_JewelCombineSlotGuard.assertSocketMaterialPermanent(
            "2099-12-31T23:59:59Z"), "direct guard rejects ISO future expire_time");
        expectRejected(() -> L065_JewelCombineSlotGuard.assertSocketMaterialPermanent(
            "2020-01-01 00:00:00"), "direct guard rejects expired timestamp");
        expectRejected(() -> L065_JewelCombineSlotGuard.assertSocketMaterialSlotPermanent(
            conn, 1004, MATERIAL_TAB, 0), "slot guard rejects timed 0x0459 drill material");
        expectRejected(() -> L065_JewelCombineSlotGuard.assertSocketMaterialSlotPermanent(
            conn, 1004, MATERIAL_TAB, 1), "slot guard rejects timed 0x8CA4 polish material");
        expectRejected(() -> L065_JewelCombineSlotGuard.assertSocketMaterialSlotPermanent(
            conn, 1004, MATERIAL_TAB, -1), "slot guard rejects negative material slot");
        L065_JewelCombineSlotGuard.assertSocketMaterialPermanent(null);
        L065_JewelCombineSlotGuard.assertSocketMaterialPermanent("");
        L065_JewelCombineSlotGuard.assertSocketMaterialSlotPermanent(conn, 1004, MATERIAL_TAB, 2);
        L065_JewelCombineSlotGuard.assertSocketMaterialSlotPermanent(conn, 1004, MATERIAL_TAB, 3);
        assertions += 4;
      }
      check(queryGold(db, 1004) == 50_000L
          && queryStackById(db, timedDrill) == 2 && queryStackById(db, timedPolish) == 2,
          "guard rejections leave gold and timed materials untouched");

      Session hero = makeOfflineSession(1004, "TimedProbe");
      Map<String, Object> liveMake = applyLogic(
          db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0));
      Map<String, Object> liveUpg = applyLogic(
          db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1));
      check(intVal(liveMake, "Result") == 0 && intVal(liveUpg, "Result") == 0,
          "live unpatched 0x0459/0x8CA4 confirm baseline gap accepting timed materials");
      check(queryStackById(db, permDrill) == 2 && queryStackById(db, permPolish) == 2,
          "permanent materials remained available for normal flow");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyNormalCombineStackAndSocketLifecycle() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-normal-");
    try (Database db = openFixtureDb(dir, "normal.db")) {
      seedItemInfoCatalog(db);
      insertCharacter(db, 1005, "NormalHero", 50_000L);
      insertItem(db, 1005, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 1005, MATERIAL_TAB, 0, "Mat_Drill_01", 2, 0, null);
      insertItem(db, 1005, MATERIAL_TAB, 1, "Mat_Polish_01", 1, 0, null);
      insertItem(db, 1005, MATERIAL_TAB, 2, "Mat_Catalyst_01", 1, 0, null);
      insertItem(db, 1005, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0, null);
      long existingLv2 = insertItem(db, 1005, JEWEL_TAB, 4, "Jewel_Ruby_Lv2", 1, 0, null);

      try (Connection conn = db.open()) {
        L065_JewelCombineSlotGuard.assertSocketMaterialSlotPermanent(conn, 1005, MATERIAL_TAB, 0);
        L065_JewelCombineSlotGuard.assertSocketMaterialSlotPermanent(conn, 1005, MATERIAL_TAB, 1);
        InventorySlotSync stacked = L065_JewelCombineSlotGuard.tryStackExistingJewelInTx(
            conn, 1005, "Jewel_Ruby_Lv2", 1, JEWEL_TAB, true);
        check(stacked != null && stacked.slot() == 4 && stacked.acquiredDelta() == 1,
            "normal stack within ItemInfo.MaxStackCount=2 succeeds on slot 4");
      }
      check(queryStackById(db, existingLv2) == 2, "normal stack updated slot 4 from 1 to 2");

      Session hero = makeOfflineSession(1005, "NormalHero");
      Map<String, Object> mk = applyLogic(
          db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0));
      Map<String, Object> up = applyLogic(
          db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1));
      Map<String, Object> cb = applyLogic(
          db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 2));
      check(intVal(mk, "Result") == 0 && intVal(up, "Result") == 0 && intVal(cb, "Result") == 0,
          "normal permanent 0x0459, 0x8CA4, and 0xCC18 all succeed");
      check(!L065_JewelCombineSlotGuard.hasNegativeSlotSync(syncedSlots(cb)),
          "normal combine sync contains no negative slot");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyMinimalSchemaFallbackCompatibility() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l065-minimal-");
    try (Database db = new Database(dir.resolve("minimal.db").toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
                + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, "
                + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "INSERT INTO character_inventory(character_id, slot_index, item_id, stack_count, equipped) "
                + "VALUES (2001, -1, 'Jewel_Ruby_Lv2', 1, 0)");
        st.execute(
            "INSERT INTO character_inventory(character_id, slot_index, item_id, stack_count, equipped) "
                + "VALUES (2001, 3, 'Jewel_Ruby_Lv2', 1, 0)");
      }
      try (Connection conn = db.open()) {
        check(L065_JewelCombineSlotGuard.resolveMaxStackCount(conn, "Jewel_Ruby_Lv2")
            == L065_JewelCombineSlotGuard.DEFAULT_FALLBACK_MAX_STACK,
            "minimal DB without ItemInfo falls back to DEFAULT_FALLBACK_MAX_STACK");
        InventorySlotSync sync = L065_JewelCombineSlotGuard.tryStackExistingJewelInTx(
            conn, 2001, "Jewel_Ruby_Lv2", 2, 0, false);
        check(sync != null && sync.tab() == 0 && sync.slot() == 3 && sync.acquiredDelta() == 2,
            "minimal DB without tab/expire_time/ItemInfo/p8_imprinting_slot skips -1 and stacks slot 3");
        L065_JewelCombineSlotGuard.assertSocketMaterialSlotPermanent(conn, 2001, 0, 3);
        assertions++;
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static Database openFixtureDb(Path dir, String name) throws Exception {
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    Database db = new Database(dir.resolve(name).toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
              + "level INTEGER NOT NULL DEFAULT 60, class_id INTEGER NOT NULL DEFAULT 1, "
              + "gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
              + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
    }
    return db;
  }

  private static void seedItemInfoCatalog(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT, "
              + "EquipInfo_EquipPart TEXT, MaxStackCount TEXT)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, MaxStackCount) "
              + "VALUES (1, 'Weapon_Test_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', '1')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, MaxStackCount) "
              + "VALUES (2, 'Jewel_Ruby_Lv2', 'JEWEL_TAB', '', '2')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, MaxStackCount) "
              + "VALUES (3, 'Jewel_Unique_Lv2', 'JEWEL_TAB', '', '1')");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, MaxStackCount) "
              + "VALUES (4, 'Jewel_BadMeta', 'JEWEL_TAB', '', 'NaN')");
    }
  }

  private static Path writeXmlFixture(Path baseDir) throws Exception {
    Path dbDir = baseDir.resolve("Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        itemDir.resolve("EquipmentJewelSocketInfo.xml"),
        """
        <EquipmentJewelSocketInfo>
          <SocketRule EquipmentItemId="Weapon_Test_01" SocketIndex="0" InitialShapeId="Shape_Circle_Lv1"
                      MaterialItemId="Mat_Drill_01" MaterialCount="1" GoldCost="1000"/>
          <SocketUpgradeRule FromShapeId="Shape_Circle_Lv1" ToShapeId="Shape_Circle_Lv2"
                             MaterialItemId="Mat_Polish_01" MaterialCount="1" GoldCost="1500"/>
        </EquipmentJewelSocketInfo>
        """);
    Files.writeString(
        itemDir.resolve("JewelInfo.xml"),
        """
        <JewelInfo>
          <Jewel JewelId="Jewel_Ruby_Lv2" CompatibleShapes="Shape_Circle_Lv2"
                 CompatibleEquipIds="Weapon_Test_01" InsertGoldCost="300"/>
        </JewelInfo>
        """);
    Files.writeString(
        itemDir.resolve("EnchantJewelCombineInfo.xml"),
        """
        <EnchantJewelCombineInfo>
          <Recipe RecipeId="Combine_Ruby_1_to_2" InputJewelId="Jewel_Ruby_Lv1" InputCount="2"
                  MaterialItemId="Mat_Catalyst_01" MaterialCount="1" GoldCost="1200"
                  OutputJewelId="Jewel_Ruby_Lv2" OutputCount="1" OutputTab="JEWEL_TAB"/>
        </EnchantJewelCombineInfo>
        """);
    return dbDir;
  }

  private static Map<String, Object> applyLogic(
      Database db, Session session, int opcode, byte[] payload) {
    return P12WaveHandlers.applyBusinessLogic(
        new P12WaveStateDao(db), session, P12BinaryWireCodec.route(opcode), new Packet(opcode, payload));
  }

  @SuppressWarnings("unchecked")
  private static List<InventorySlotSync> syncedSlots(Map<String, Object> overrides) {
    Object raw = overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY);
    return raw instanceof List<?> list ? (List<InventorySlotSync>) list : List.of();
  }

  private static Session makeOfflineSession(int charId, String account) {
    Session s = new Session("l065-fuzz-" + charId, null, null);
    s.characterId(charId);
    s.account(account);
    return s;
  }

  private static void insertCharacter(Database db, int id, String name, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id, name, account_id, gold, dia) VALUES (?, ?, ?, ?, 0)")) {
      ps.setInt(1, id);
      ps.setString(2, name);
      ps.setInt(3, id);
      ps.setLong(4, gold);
      ps.executeUpdate();
    }
  }

  private static long insertItem(
      Database db, int charId, int tab, int slot, String itemId, int stack, int equipped, String expire)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
                + "item_serial_hi, item_id, item_row_id, stack_count, equipped, tab, expire_time) "
                + "VALUES (?, ?, ?, ?, 0, ?, 0, ?, ?, ?, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, 21346 + Math.max(0, slot));
      ps.setInt(3, slot);
      ps.setLong(4, charId * 10000L + tab * 100L + (slot + 10));
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, equipped);
      ps.setInt(8, tab);
      ps.setString(9, expire);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static int queryStackById(Database db, long rowId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryGold(Database db, int charId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int intVal(Map<String, Object> map, String key) {
    Object v = map.get(key);
    return v instanceof Number n ? n.intValue() : -1;
  }

  @FunctionalInterface
  private interface ThrowingCheck {
    void run() throws Exception;
  }

  private static void expectRejected(ThrowingCheck checkCall, String label) throws Exception {
    try {
      checkCall.run();
      throw new AssertionError("Expected BusinessRejectionException: " + label);
    } catch (BusinessRejectionException expected) {
      assertions++;
    }
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L065_JewelCombineSlotFuzzTest failed: " + label);
    }
  }

  private static void cleanupDir(Path dir) {
    P12WaveRouter.shutdownAllBatchEngines();
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // temp dir cleanup best-effort
        }
      });
    } catch (Exception ignored) {
      // temp dir cleanup best-effort
    }
  }
}
