// 【模块职责】复现 L082 Probe 3D 穿戴与背包同槽位碰撞拒单，并验证 L082 消歧胶囊与并发稳定性。
// 【上游入口与下游输出】通过 P12WaveRouter 驱动 OP_MAKE_JEWEL_SOCKET 并直测 L082_JewelSlotDisambiguationGuard。
// 【线程模型与不变量】每组测试使用独立临时 SQLite 库与 XML 夹具；真重复脏数据必须严格返回 null 拒单。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 java -ea 运行本类；接线 JewelSocketSchema 后同步复核 Probe 3D 断言。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.Database;
import org.jfzr.feature.JewelRuleCatalog;
import org.jfzr.feature.JewelSocketService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L082_JewelSlotDisambiguationGuard;
import org.jfzr.redteam.guards.L082_JewelSlotDisambiguationGuard.OwnedItemRow;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;

public final class JewelImprintCraftRaceTest {
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static int assertions;

  private JewelImprintCraftRaceTest() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyProbe3dLiveCollisionAndGuardDisambiguation();
      verifySingleRowCompatibility();
      verifyTrueDuplicateDirtyDataRejected();
      verifyInvalidStackExpiryAndBoundsRejected();
      verifyRequirePermanentAndResolvedTabContract();
      verifyConcurrentDisambiguationConsistency();
      System.out.println("PASS JewelImprintCraftRaceTest assertions=" + assertions);
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      System.clearProperty(JewelRuleCatalog.DATABASE_DIR_PROP);
      P12WaveRouter.shutdownAllBatchEngines();
    }
  }

  private static void verifyProbe3dLiveCollisionAndGuardDisambiguation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l082-probe3d-");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dir.resolve("probe3d.db").toString())) {
      seedStockTables(db);
      insertCharacter(db, 1001, "Probe3D", 50_000L);
      long equippedRowId = insertItem(db, 1001, EQUIP_TAB, 0, "Weapon_Test_01", 1, 1, null);
      long backpackRowId = insertItem(db, 1001, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 1001, MATERIAL_TAB, 0, "Mat_Drill_01", 3, 0, null);

      Session session = makeSession(1001, "Probe3D");
      Map<String, Object> reply =
          dispatchReply(
              db,
              session,
              P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0));
      check(
          intVal(reply, "Result") == 1,
          "Probe 3D baseline: unpatched OP_MAKE_JEWEL_SOCKET rejects slot 0 collision with Result=1");
      check(queryGold(db, 1001) == 50_000L, "Probe 3D baseline rejection preserves gold");

      try (Connection conn = db.open()) {
        OwnedItemRow defaultTarget =
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
                conn, 1001, EQUIP_TAB, 0, null);
        check(
            defaultTarget != null && defaultTarget.id() == backpackRowId && defaultTarget.equipped() == 0,
            "guard default policy deterministically selects backpack item (equipped=0) on slot 0 collision");

        OwnedItemRow explicitBackpack =
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
                conn, 1001, EQUIP_TAB, 0, Boolean.FALSE);
        check(
            explicitBackpack != null && explicitBackpack.id() == backpackRowId,
            "guard explicit expectedEquipped=FALSE targets backpack row");

        OwnedItemRow explicitEquipped =
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
                conn, 1001, EQUIP_TAB, 0, Boolean.TRUE);
        check(
            explicitEquipped != null && explicitEquipped.id() == equippedRowId && explicitEquipped.equipped() == 1,
            "guard explicit expectedEquipped=TRUE targets equipped row");
      }
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifySingleRowCompatibility() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l082-single-");
    try (Database db = new Database(dir.resolve("single.db").toString())) {
      seedStockTables(db);
      insertCharacter(db, 1002, "Single", 10_000L);
      long onlyEquippedId = insertItem(db, 1002, EQUIP_TAB, 1, "Weapon_Test_01", 1, 1, null);
      long onlyBackpackId = insertItem(db, 1002, EQUIP_TAB, 2, "Weapon_Test_01", 1, 0, null);

      try (Connection conn = db.open()) {
        OwnedItemRow eqNull =
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
                conn, 1002, EQUIP_TAB, 1, null);
        OwnedItemRow eqTrue =
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
                conn, 1002, EQUIP_TAB, 1, Boolean.TRUE);
        OwnedItemRow eqFalse =
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
                conn, 1002, EQUIP_TAB, 1, Boolean.FALSE);
        check(eqNull != null && eqNull.id() == onlyEquippedId, "equipped-only slot resolves when expectedEquipped=null");
        check(eqTrue != null && eqTrue.id() == onlyEquippedId, "equipped-only slot resolves when expectedEquipped=TRUE");
        check(eqFalse == null, "equipped-only slot returns null when expectedEquipped=FALSE");

        OwnedItemRow bagNull =
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
                conn, 1002, EQUIP_TAB, 2, null);
        OwnedItemRow bagFalse =
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
                conn, 1002, EQUIP_TAB, 2, Boolean.FALSE);
        OwnedItemRow bagTrue =
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
                conn, 1002, EQUIP_TAB, 2, Boolean.TRUE);
        check(bagNull != null && bagNull.id() == onlyBackpackId, "backpack-only slot resolves when expectedEquipped=null");
        check(bagFalse != null && bagFalse.id() == onlyBackpackId, "backpack-only slot resolves when expectedEquipped=FALSE");
        check(bagTrue == null, "backpack-only slot returns null when expectedEquipped=TRUE");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyTrueDuplicateDirtyDataRejected() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l082-dups-");
    try (Database db = new Database(dir.resolve("dups.db").toString())) {
      seedStockTables(db);
      insertCharacter(db, 1003, "Dirty", 10_000L);
      // Slot 0: 2 rows with equipped=0 (true duplicate backpack)
      insertItem(db, 1003, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 1003, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);
      // Slot 1: 2 rows with equipped=1 (true duplicate equipped)
      insertItem(db, 1003, EQUIP_TAB, 1, "Weapon_Test_01", 1, 1, null);
      insertItem(db, 1003, EQUIP_TAB, 1, "Weapon_Test_01", 1, 1, null);
      // Slot 2: 2 rows equipped=0 + 1 row equipped=1 (mixed dirty collision)
      insertItem(db, 1003, EQUIP_TAB, 2, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 1003, EQUIP_TAB, 2, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 1003, EQUIP_TAB, 2, "Weapon_Test_01", 1, 1, null);
      // Slot 3: 1 row equipped=0 + 2 rows equipped=1 (mixed dirty collision)
      insertItem(db, 1003, EQUIP_TAB, 3, "Weapon_Test_01", 1, 0, null);
      insertItem(db, 1003, EQUIP_TAB, 3, "Weapon_Test_01", 1, 1, null);
      insertItem(db, 1003, EQUIP_TAB, 3, "Weapon_Test_01", 1, 1, null);

      try (Connection conn = db.open()) {
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1003, EQUIP_TAB, 0, null) == null,
            "2x equipped=0 rejected under null policy");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1003, EQUIP_TAB, 0, Boolean.FALSE) == null,
            "2x equipped=0 rejected under explicit FALSE");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1003, EQUIP_TAB, 1, null) == null,
            "2x equipped=1 rejected under null policy");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1003, EQUIP_TAB, 1, Boolean.TRUE) == null,
            "2x equipped=1 rejected under explicit TRUE");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1003, EQUIP_TAB, 2, null) == null,
            "2x equipped=0 + 1x equipped=1 rejected under null policy");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1003, EQUIP_TAB, 3, null) == null,
            "1x equipped=0 + 2x equipped=1 rejected under null policy");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyInvalidStackExpiryAndBoundsRejected() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l082-bounds-");
    try (Database db = new Database(dir.resolve("bounds.db").toString())) {
      seedStockTables(db);
      insertCharacter(db, 1004, "Bounds", 10_000L);
      String pastIso = Instant.now().minusSeconds(3600).toString();
      String futureIso = Instant.now().plusSeconds(3600).toString();
      insertItem(db, 1004, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, pastIso);
      insertItem(db, 1004, EQUIP_TAB, 1, "Weapon_Test_01", 1, 0, "not-a-timestamp");
      insertItem(db, 1004, EQUIP_TAB, 2, "Weapon_Test_01", 0, 0, null);
      long validFutureId = insertItem(db, 1004, EQUIP_TAB, 3, "Weapon_Test_01", 1, 0, futureIso);

      try (Connection conn = db.open()) {
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1004, EQUIP_TAB, 0, null) == null,
            "expired item rejected");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1004, EQUIP_TAB, 1, null) == null,
            "malformed expire_time rejected");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1004, EQUIP_TAB, 2, null) == null,
            "zero stack_count rejected");
        OwnedItemRow futureRow =
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1004, EQUIP_TAB, 3, null);
        check(futureRow != null && futureRow.id() == validFutureId, "future expire_time accepted");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1004, EQUIP_TAB, 99, null) == null,
            "empty slot returns null");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(null, 1004, EQUIP_TAB, 3, null) == null,
            "null connection returns null");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 0, EQUIP_TAB, 3, null) == null,
            "non-positive characterId returns null");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1004, -1, 3, null) == null,
            "negative tab returns null");
        check(
            L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1004, EQUIP_TAB, -1, null) == null,
            "negative slotIndex returns null");
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyRequirePermanentAndResolvedTabContract() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l082-permanent-");
    try (Database db = new Database(dir.resolve("permanent.db").toString())) {
      seedStockTables(db);
      insertCharacter(db, 1006, "Permanent", 10_000L);
      String pastIso = Instant.now().minusSeconds(3600).toString();
      String futureIso = Instant.now().plusSeconds(3600).toString();
      long nullExpId = insertItem(db, 1006, MATERIAL_TAB, 0, "Jewel_Ruby_01", 2, 0, null);
      long blankExpId = insertItem(db, 1006, MATERIAL_TAB, 1, "Jewel_Ruby_01", 2, 0, "  \t ");
      long futureIsoId = insertItem(db, 1006, MATERIAL_TAB, 2, "Jewel_Ruby_01", 2, 0, futureIso);
      long futureUtcId = insertItem(db, 1006, MATERIAL_TAB, 3, "Jewel_Ruby_01", 2, 0, "2099-01-01 00:00:00");
      insertItem(db, 1006, MATERIAL_TAB, 4, "Jewel_Ruby_01", 2, 0, pastIso);
      insertItem(db, 1006, EQUIP_TAB, 5, "Weapon_Test_01", 1, 0, futureIso);
      long permEqId = insertItem(db, 1006, EQUIP_TAB, 5, "Weapon_Test_01", 1, 1, null);

      try (Connection conn = db.open()) {
        assertRequirePermanentMatrix(conn, nullExpId, blankExpId, futureIsoId, futureUtcId, permEqId);
      }
      verifyLegacyNoTabResolvedTabZero(dir);
    } finally {
      cleanupDir(dir);
    }
  }

  private static void assertRequirePermanentMatrix(
      Connection conn, long nullExpId, long blankExpId, long futureIsoId, long futureUtcId, long permEqId)
      throws Exception {
    OwnedItemRow nullRow = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
        conn, 1006, MATERIAL_TAB, 0, Boolean.FALSE, true);
    check(nullRow != null && nullRow.id() == nullExpId && nullRow.tab() == MATERIAL_TAB
        && nullRow.slotIndex() == 0, "requirePermanent allows null expire_time and preserves resolvedTab");
    OwnedItemRow blankRow = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
        conn, 1006, MATERIAL_TAB, 1, Boolean.FALSE, true);
    check(blankRow != null && blankRow.id() == blankExpId && blankRow.tab() == MATERIAL_TAB,
        "requirePermanent treats blank expire_time as permanent");
    check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
        conn, 1006, MATERIAL_TAB, 2, Boolean.FALSE, true) == null,
        "requirePermanent=true rejects future ISO expire_time");
    OwnedItemRow allowedFuture = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
        conn, 1006, MATERIAL_TAB, 2, Boolean.FALSE, false);
    check(allowedFuture != null && allowedFuture.id() == futureIsoId,
        "requirePermanent=false allows future ISO expire_time");
    check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
        conn, 1006, MATERIAL_TAB, 3, Boolean.FALSE, true) == null,
        "requirePermanent=true rejects future UTC expire_time");
    OwnedItemRow allowedUtc = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
        conn, 1006, MATERIAL_TAB, 3, Boolean.FALSE, false);
    check(allowedUtc != null && allowedUtc.id() == futureUtcId,
        "requirePermanent=false allows future UTC expire_time");
    check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
        conn, 1006, MATERIAL_TAB, 4, Boolean.FALSE, false) == null
        && L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
        conn, 1006, MATERIAL_TAB, 4, Boolean.FALSE, true) == null,
        "expired item rejected regardless of requirePermanent");
    check(L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
        conn, 1006, EQUIP_TAB, 5, null, true) == null,
        "collision selecting time-limited backpack row rejected under requirePermanent=true");
    OwnedItemRow permEq = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
        conn, 1006, EQUIP_TAB, 5, Boolean.TRUE, true);
    check(permEq != null && permEq.id() == permEqId && permEq.tab() == EQUIP_TAB,
        "explicit equipped permanent row accepted under requirePermanent=true");
  }

  private static void verifyLegacyNoTabResolvedTabZero(Path dir) throws Exception {
    try (Database legacyDb = new Database(dir.resolve("legacy-notab.db").toString());
        Connection conn = legacyDb.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, "
          + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO character_inventory(character_id, slot_index, item_id, stack_count, equipped) "
          + "VALUES (1007, 4, 'Jewel_Ruby_01', 3, 0)");
      OwnedItemRow row = L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(
          conn, 1007, MATERIAL_TAB, 4, Boolean.FALSE, true);
      check(row != null && row.tab() == 0 && row.slotIndex() == 4 && row.stackCount() == 3,
          "legacy table without tab column resolves resolvedTab=0 and preserves slotIndex");
    }
  }

  private static void verifyConcurrentDisambiguationConsistency() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l082-race-");
    try (Database db = new Database(dir.resolve("race.db").toString())) {
      seedStockTables(db);
      insertCharacter(db, 1005, "Racer", 10_000L);
      long equippedRowId = insertItem(db, 1005, EQUIP_TAB, 0, "Weapon_Test_01", 1, 1, null);
      long backpackRowId = insertItem(db, 1005, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0, null);

      ExecutorService pool = Executors.newFixedThreadPool(8);
      try {
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
          boolean askEquipped = (i % 2 == 0);
          tasks.add(() -> verifySingleConcurrentQuery(db, askEquipped, equippedRowId, backpackRowId));
        }
        List<Future<Boolean>> results = pool.invokeAll(tasks);
        for (Future<Boolean> result : results) {
          check(Boolean.TRUE.equals(result.get()), "concurrent disambiguation returned exact expected row");
        }
      } finally {
        pool.shutdownNow();
      }
    } finally {
      cleanupDir(dir);
    }
  }

  private static boolean verifySingleConcurrentQuery(
      Database db, boolean askEquipped, long equippedRowId, long backpackRowId) throws Exception {
    try (Connection conn = db.open()) {
      Boolean expected = askEquipped ? Boolean.TRUE : null;
      OwnedItemRow row =
          L082_JewelSlotDisambiguationGuard.loadOwnedItemDisambiguated(conn, 1005, EQUIP_TAB, 0, expected);
      long wantId = askEquipped ? equippedRowId : backpackRowId;
      return row != null && row.id() == wantId;
    }
  }

  private static Path writeXmlFixture(Path baseDir) throws Exception {
    Path itemDir = baseDir.resolve("Database").resolve("Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        itemDir.resolve("EquipmentJewelSocketInfo.xml"),
        """
        <EquipmentJewelSocketInfo>
          <SocketRule EquipmentItemId="Weapon_Test_01" SocketIndex="0" InitialShapeId="Shape_Circle_Lv1"
                      MaterialItemId="Mat_Drill_01" MaterialCount="1" GoldCost="1000"/>
        </EquipmentJewelSocketInfo>
        """);
    Files.writeString(itemDir.resolve("JewelInfo.xml"), "<JewelInfo/>");
    Files.writeString(itemDir.resolve("EnchantJewelCombineInfo.xml"), "<EnchantJewelCombineInfo/>");
    return baseDir.resolve("Database");
  }

  private static void seedStockTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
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
      Database db, int charId, int tab, int slot, String itemId, int stack, int equipped, String expireTime)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
                + "item_serial_hi, item_id, item_row_id, stack_count, equipped, tab, expire_time) "
                + "VALUES (?, ?, ?, ?, 0, ?, 0, ?, ?, ?, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, 21346 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, charId * 1000L + tab * 100L + slot + 1);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, equipped);
      ps.setInt(8, tab);
      ps.setString(9, expireTime);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static Map<String, Object> dispatchReply(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "dispatch emitted 1 reply for 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static Session makeSession(int charId, String account) {
    Session s = new Session("l082-test-" + charId, null, null);
    s.characterId(charId);
    s.account(account);
    return s;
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

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("JewelImprintCraftRaceTest failed: " + label);
    }
  }

  private static void cleanupDir(Path dir) {
    P12WaveRouter.shutdownAllBatchEngines();
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(JewelImprintCraftRaceTest::deleteQuietly);
    } catch (Exception cleanupFailure) {
      System.err.println("Temp dir cleanup warning: " + cleanupFailure.getMessage());
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception deleteFailure) {
      System.err.println("Temp file delete warning: " + deleteFailure.getMessage());
    }
  }
}
