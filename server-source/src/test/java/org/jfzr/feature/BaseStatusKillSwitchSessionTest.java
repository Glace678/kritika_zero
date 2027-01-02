/* 【模块职责】独立验证 BaseStatusProgressionService 三入口的 stockSync 熔断、会话角色归属与空参数 fail-closed 守卫。
 * 【上游入口与下游输出】直接调用包内 handleIncrease/handleOverride/handleChange 并经 P12WaveRouter 派发，断言零建表与零写库。
 * 【线程模型与不变量】独占临时目录与 SQLite 库并在 finally 恢复系统属性，不依赖基线已有无关测试夹具。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 BaseStatusProgressionService 入口门禁后以 java -ea org.jfzr.feature.BaseStatusKillSwitchSessionTest 复测。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class BaseStatusKillSwitchSessionTest {
  private static final int CHAR_ID = 1001;
  private static final int OTHER_CHAR_ID = 2002;
  private static final long INITIAL_GOLD = 50000L;
  private static int assertions;

  private BaseStatusKillSwitchSessionTest() {}

  public static void main(String[] args) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    Path tempRoot = Files.createTempDirectory("base-status-killswitch-session-");
    Path resourceRoot = tempRoot.resolve("Resource");
    Path dbPath = tempRoot.resolve("stock.db");
    Path isolatedDbPath = tempRoot.resolve("isolated.db");
    try {
      writeXmlFixtures(resourceRoot);
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      try (Database db = new Database(dbPath.toString())) {
        try {
          seedStockDatabase(db);
          P12WaveStateDao dao = new P12WaveStateDao(db);
          Session ownerSession = makeSession(CHAR_ID, "owner");
          Session otherSession = makeSession(OTHER_CHAR_ID, "other");

          verifyKillSwitchBlocked(db, dao, ownerSession);
          verifyCrossCharacterSessionBlocked(db, dao, otherSession);
          verifyNullSessionAndBadArgsBlocked(db, dao, ownerSession);
          verifyPositiveControls(db, dao, ownerSession);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
      verifyIsolatedCompatibilityPreserved(isolatedDbPath);
      System.out.println(
          "{\"baseStatusKillSwitchSessionAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      restoreProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      restoreProperty("jfzr.resourceRoot", prevResourceRoot);
      deleteRecursively(tempRoot);
    }
  }

  private static void verifyKillSwitchBlocked(
      Database db, P12WaveStateDao dao, Session ownerSession) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
    try {
      assertAllThreeDirectRejected(dao, CHAR_ID, ownerSession, "stockSync=false direct");

      check(
          dispatchResult(
                  db, ownerSession, P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0))
              == 1,
          "stockSync=false router 0x3028 must return Result=1");
      check(
          dispatchResult(
                  db,
                  ownerSession,
                  P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS,
                  overrideSlotBody(0, 0, 1, 2))
              == 1,
          "stockSync=false router 0x3161 must return Result=1");
      check(
          dispatchResult(
                  db,
                  ownerSession,
                  P12InventoryTransformService.OP_CHANGE_BASE_STATUS,
                  changeBody(0, 0, "AGI"))
              == 1,
          "stockSync=false router 0xEF6B must return Result=1");

      assertZeroSideEffects(db, "stockSync=false");
    } finally {
      System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    }
  }

  private static void verifyCrossCharacterSessionBlocked(
      Database db, P12WaveStateDao dao, Session otherSession) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    assertAllThreeDirectRejected(dao, CHAR_ID, otherSession, "cross-character session");
    assertZeroSideEffects(db, "cross-character session");
  }

  private static void verifyNullSessionAndBadArgsBlocked(
      Database db, P12WaveStateDao dao, Session ownerSession) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    assertAllThreeDirectRejected(dao, CHAR_ID, null, "null session");
    assertAllThreeDirectRejected(dao, 0, ownerSession, "non-positive characterId");

    Map<String, Object> nullPktInc = new LinkedHashMap<>();
    BaseStatusProgressionService.handleIncrease(dao, CHAR_ID, ownerSession, null, nullPktInc);
    assertRejectedOverrides(nullPktInc, "null packet handleIncrease");

    Map<String, Object> nullPktOv = new LinkedHashMap<>();
    BaseStatusProgressionService.handleOverride(dao, CHAR_ID, ownerSession, null, nullPktOv);
    assertRejectedOverrides(nullPktOv, "null packet handleOverride");

    Map<String, Object> nullPktChg = new LinkedHashMap<>();
    BaseStatusProgressionService.handleChange(dao, CHAR_ID, ownerSession, null, nullPktChg);
    assertRejectedOverrides(nullPktChg, "null packet handleChange");

    assertZeroSideEffects(db, "null session and invalid args");
  }

  private static void verifyPositiveControls(
      Database db, P12WaveStateDao dao, Session ownerSession) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");

    Map<String, Object> incOut = new LinkedHashMap<>();
    BaseStatusProgressionService.handleIncrease(
        dao,
        CHAR_ID,
        ownerSession,
        new Packet(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0)),
        incOut);
    check(Integer.valueOf(0).equals(incOut.get("Result")), "positive handleIncrease Result=0");
    check(
        Math.abs(((Number) incOut.get("Value")).floatValue() - 15.0f) < 0.001f,
        "positive handleIncrease Value=15.0");
    check(readGold(db, CHAR_ID) == 49000L, "positive handleIncrease deducted 1000 gold");
    check(readStack(db, CHAR_ID, "MAT_BASE_UP") == 4, "positive handleIncrease consumed 1 MAT_BASE_UP");

    Map<String, Object> ovOut = new LinkedHashMap<>();
    BaseStatusProgressionService.handleOverride(
        dao,
        CHAR_ID,
        ownerSession,
        new Packet(
            P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 2)),
        ovOut);
    check(Integer.valueOf(0).equals(ovOut.get("Result")), "positive handleOverride Result=0");
    check("INT".equals(ovOut.get("StatusId")), "positive handleOverride StatusId=INT");
    check(
        Math.abs(((Number) ovOut.get("Value")).floatValue() - 40.0f) < 0.001f,
        "positive handleOverride Value=40.0");
    check(readGold(db, CHAR_ID) == 47500L, "positive handleOverride deducted 1500 gold");
    check(readStack(db, CHAR_ID, "STONE_INT_40") == 1, "positive handleOverride consumed 1 stone");

    Map<String, Object> chgOut = new LinkedHashMap<>();
    BaseStatusProgressionService.handleChange(
        dao,
        CHAR_ID,
        ownerSession,
        new Packet(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "AGI")),
        chgOut);
    check(Integer.valueOf(0).equals(chgOut.get("Result")), "positive handleChange Result=0");
    check("AGI".equals(chgOut.get("ChangedBaseStatusId")), "positive handleChange status=AGI");
    check(readGold(db, CHAR_ID) == 45500L, "positive handleChange deducted 2000 gold");
    check(readStack(db, CHAR_ID, "MAT_BASE_CHG") == 2, "positive handleChange consumed 1 MAT_BASE_CHG");
    check(
        "AGI".equals(queryString(db, "SELECT base_status_id FROM p12_base_status_state WHERE instance_id = 5001")),
        "positive control persisted p12_base_status_state");
  }

  private static void verifyIsolatedCompatibilityPreserved(Path isolatedDbPath) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
    try (Database isolatedDb = new Database(isolatedDbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(isolatedDb);
      Session session = makeSession(CHAR_ID, "isolated");
      Map<String, Object> overrides = new LinkedHashMap<>();
      BaseStatusProgressionService.handleChange(
          dao,
          CHAR_ID,
          session,
          new Packet(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "AGI")),
          overrides);
      check(
          "AGI".equals(overrides.get("ChangedBaseStatusId")),
          "isolated compatibility mode must remain before authoritative guard");
      check(
          !overrides.containsKey("Result"),
          "isolated compatibility mode 0xEF6B preserves legacy override shape");
    } finally {
      System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    }
  }

  private static void assertAllThreeDirectRejected(
      P12WaveStateDao dao, int characterId, Session session, String context) {
    Map<String, Object> incOut = new LinkedHashMap<>();
    BaseStatusProgressionService.handleIncrease(
        dao,
        characterId,
        session,
        new Packet(P12InventoryTransformService.OP_INCREASE_BASE_STATUS, increaseBody(0, 0)),
        incOut);
    assertRejectedOverrides(incOut, context + " handleIncrease");

    Map<String, Object> ovOut = new LinkedHashMap<>();
    BaseStatusProgressionService.handleOverride(
        dao,
        characterId,
        session,
        new Packet(
            P12InventoryTransformService.OP_OVERRIDE_BASE_STATUS, overrideSlotBody(0, 0, 1, 2)),
        ovOut);
    assertRejectedOverrides(ovOut, context + " handleOverride");

    Map<String, Object> chgOut = new LinkedHashMap<>();
    BaseStatusProgressionService.handleChange(
        dao,
        characterId,
        session,
        new Packet(P12InventoryTransformService.OP_CHANGE_BASE_STATUS, changeBody(0, 0, "AGI")),
        chgOut);
    assertRejectedOverrides(chgOut, context + " handleChange");
  }

  private static void assertRejectedOverrides(Map<String, Object> overrides, String context) {
    check(Integer.valueOf(1).equals(overrides.get("Result")), context + " must return Result=1");
    check(
        !overrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
        context + " must not emit STOCK_GOLD_SYNC_KEY");
    check(
        !overrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
        context + " must not emit STOCK_INVENTORY_SYNC_KEY");
  }

  private static void assertZeroSideEffects(Database db, String context) throws Exception {
    check(readGold(db, CHAR_ID) == INITIAL_GOLD, context + ": gold unchanged");
    check(readStack(db, CHAR_ID, "MAT_BASE_UP") == 5, context + ": MAT_BASE_UP unchanged");
    check(readStack(db, CHAR_ID, "MAT_BASE_CHG") == 3, context + ": MAT_BASE_CHG unchanged");
    check(readStack(db, CHAR_ID, "STONE_INT_40") == 2, context + ": STONE_INT_40 unchanged");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='p12_base_status_state'")
            == 0L,
        context + ": p12_base_status_state DDL must not execute");
    check(
        queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status") == 0L,
        context + ": equipment_instance_status unchanged");
  }

  private static int dispatchResult(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "Expected 1 reply for 0x" + Integer.toHexString(opcode));
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static void seedStockDatabase(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, "
              + "dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 1, grade TEXT DEFAULT 'RARE', "
              + "durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
              + "enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, src_file TEXT, "
              + "InventoryTab TEXT, EquipInfo_EquipPart TEXT, "
              + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT, "
              + "EquipInfo_MaxDurability TEXT)");
      st.execute(
          "CREATE TABLE equipment_instance_status(instance_id INTEGER NOT NULL, "
              + "kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')), "
              + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, "
              + "PRIMARY KEY(instance_id, kind, status_key))");
      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (1001, 50000, 100)");
      st.execute("INSERT INTO game_character(id, gold, dia) VALUES (2002, 50000, 100)");
      st.execute(
          "INSERT INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, EquipInfo_BaseStatusId, EquipInfo_MaxDurability) "
              + "VALUES (1, 'WEAPON_TEST_01', 'EQUIPMENT_TAB', 'MAIN_WEAPON', 'BASE_OPT_MAIN', '100')");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, item_row_id, stack_count, equipped, tab) "
              + "VALUES (5001, 1001, 0, 10001, 'WEAPON_TEST_01', 1, 1, 0, 0)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5002, 1001, 0, 10002, 'MAT_BASE_UP', 5, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5003, 1001, 1, 10003, 'MAT_BASE_CHG', 3, 0, 1)");
      st.execute(
          "INSERT INTO character_inventory(id, character_id, slot_index, item_serial, item_id, stack_count, equipped, tab) "
              + "VALUES (5004, 1001, 2, 10004, 'STONE_INT_40', 2, 0, 1)");
    }
  }

  private static void writeXmlFixtures(Path resourceRoot) throws Exception {
    Path itemDir = resourceRoot.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    String baseXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::BaseStatusOptionDetail">
            <Id value="BASE_OPT_MAIN"/>
            <Statuses>
              <item><Id value="STR"/><ValueRange value="(10,50)"/></item>
              <item><Id value="AGI"/><ValueRange value="(12,60)"/></item>
              <item><Id value="INT"/><ValueRange value="(12,60)"/></item>
            </Statuses>
            <IncreaseStep value="5"/>
            <MaxValue value="50"/>
            <MaxSteps value="2"/>
            <IncreaseGoldCost value="1000"/>
            <IncreaseMaterialItemId value="MAT_BASE_UP"/>
            <IncreaseMaterialCount value="1"/>
            <ChangeGoldCost value="2000"/>
            <ChangeMaterialItemId value="MAT_BASE_CHG"/>
            <ChangeMaterialCount value="1"/>
            <CooldownSeconds value="3600"/>
          </item>
        </allm>
        """;
    String overrideXml =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <item type="Apple::Sdb::OverrideItemBaseStatusInfo">
            <ItemId value="STONE_INT_40"/>
            <StatusId value="INT"/>
            <ValueRange value="(30,50)"/>
            <Value value="40"/>
            <GoldCost value="1500"/>
            <MaterialCount value="1"/>
          </item>
        </allm>
        """;
    Files.writeString(itemDir.resolve("BaseStatusOptionInfo.xml"), baseXml, StandardCharsets.UTF_8);
    Files.writeString(
        itemDir.resolve("OverrideItemBaseStatusInfo.xml"), overrideXml, StandardCharsets.UTF_8);
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("base-status-guard-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(characterId);
    session.account(account);
    return session;
  }

  private static byte[] increaseBody(int tab, int slot) {
    return new PacketWriter().u32(0).u16(1).u32(tab).u16(slot).toByteArray();
  }

  private static byte[] overrideSlotBody(int targetTab, int targetSlot, int stoneTab, int stoneSlot) {
    return new PacketWriter()
        .u32(0).u16(1).u32(targetTab).u16(targetSlot).u32(stoneTab).u16(stoneSlot).toByteArray();
  }

  private static byte[] changeBody(int tab, int slot, String statusId) {
    return new PacketWriter()
        .u32(0).u16(1).u32(tab).u16(slot).bytes(RoleListBuilder.wstr(statusId)).toByteArray();
  }

  private static long readGold(Database db, int characterId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id = " + characterId);
  }

  private static int readStack(Database db, int characterId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("BaseStatusKillSwitchSessionTest failed: " + label);
    }
  }
}
