// 【模块职责】验证 JewelSocketService 的缺配 fail-closed、全链路双孔持久化与单事务原子回滚。
// 【上游入口与下游输出】通过 P12WaveRouter 与 P12WaveHandlers 驱动 0x0459/0x8CA4/0xF1D8/0xCC18，核对 SQLite 实态。
// 【线程模型与不变量】每组测试使用独立临时 SQLite 库与 XML 夹具；测试结束后清理系统属性与夹具覆盖。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整宝石规则或协议编码时同步更新本回归并用 java -ea 运行。

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.InventoryTabIndex;

public final class JewelSocketServiceRegression {
  private static final int JEWEL_TAB = InventoryTabIndex.of("JEWEL_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static int assertions;

  private JewelSocketServiceRegression() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyMissingConfigFailClosed();
      verifyFirstRejectionPreservesIndependentDdl();
      verifyFullLifecycleAndRelogPersistence();
      verifyNegativeAndAtomicRollbackCases();
      verifyInventorySlotSyncAndWire60812();
      System.out.println("PASS JewelSocketServiceRegression assertions=" + assertions);
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      System.clearProperty(JewelRuleCatalog.DATABASE_DIR_PROP);
    }
  }

  private static void verifyMissingConfigFailClosed() throws Exception {
    JewelRuleCatalog.clearTestOverride();
    JewelRuleCatalog.clearCache();
    System.clearProperty(JewelRuleCatalog.DATABASE_DIR_PROP);

    Path dir = Files.createTempDirectory("jfzr-jewel-failclosed-");
    Path dbPath = dir.resolve("failclosed.db");
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 101, "Alice", 50_000L);
      insertItem(db, 101, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0);
      insertItem(db, 101, MATERIAL_TAB, 0, "Mat_Drill_01", 5, 0);
      insertItem(db, 101, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 3, 0);

      Session alice = makeSession(101, "Alice");
      Map<String, Object> r1 = dispatchReply(db, alice, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0));
      check(intVal(r1, "Result") == 1, "missing config rejects 0x0459");

      Map<String, Object> r2 = dispatchReply(db, alice, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0));
      check(intVal(r2, "Result") == 1, "missing config rejects 0x8CA4");

      Map<String, Object> r3 = dispatchReply(db, alice, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0));
      check(intVal(r3, "Result") == 1, "missing config rejects 0xF1D8");

      Map<String, Object> r4 = dispatchReply(db, alice, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 0));
      check(intVal(r4, "Result") == 1, "missing config rejects non-empty 0xCC18");
      check("".equals(r4.get("OutputJewelId")) && longVal(r4, "StackCount") == 0L,
          "missing config 0xCC18 returns empty output");

      check(queryGold(db, 101) == 50_000L, "fail-closed leaves gold untouched");
      check(queryStack(db, 101, "Mat_Drill_01") == 5, "fail-closed leaves material untouched");
      check(queryStack(db, 101, "Jewel_Ruby_Lv1") == 3, "fail-closed leaves jewel untouched");
      check(countSocketRows(db) == 0, "fail-closed leaves p12_item_jewel_sockets empty");
    } finally {
      cleanupDir(dir);
    }
  }

  private static void verifyFirstRejectionPreservesIndependentDdl() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-ddl-");
    Path dbPath = dir.resolve("ddl.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 201, "Broke", 10L);
      insertItem(db, 201, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0);
      insertItem(db, 201, MATERIAL_TAB, 0, "Mat_Drill_01", 2, 0);

      Session broke = makeSession(201, "Broke");
      Map<String, Object> reply = dispatchReply(db, broke, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0));
      check(intVal(reply, "Result") == 1, "insufficient gold on very first op rejects");
      check(queryGold(db, 201) == 10L, "insufficient gold leaves wallet unchanged");
      check(queryStack(db, 201, "Mat_Drill_01") == 2, "insufficient gold rolls back material deduction");
      try (Connection conn = db.open()) {
        check(TradeModels.tableExists(conn, "p12_item_jewel_sockets"),
            "independent DDL table persists after first business rollback");
      }
      check(countSocketRows(db) == 0, "rolled-back first op leaves 0 socket rows");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifyFullLifecycleAndRelogPersistence() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-lifecycle-");
    Path dbPath = dir.resolve("lifecycle.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.clearTestOverride();
    JewelRuleCatalog.clearCache();
    System.setProperty(JewelRuleCatalog.DATABASE_DIR_PROP, xmlRoot.toString());
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 301, "Hero", 10_000L);
      long equipRowId = insertItem(db, 301, EQUIP_TAB, 0, "Weapon_Test_01", 1, 1);
      insertItem(db, 301, MATERIAL_TAB, 0, "Mat_Drill_01", 3, 0);
      insertItem(db, 301, MATERIAL_TAB, 1, "Mat_Polish_01", 2, 0);
      insertItem(db, 301, MATERIAL_TAB, 2, "Mat_Catalyst_01", 1, 0);
      insertItem(db, 301, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0);

      Session hero = makeSession(301, "Hero");
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. Primary socket open (0x0459): cost 1000 gold + 1x Mat_Drill_01
      Map<String, Object> ov1 = P12WaveHandlers.applyBusinessLogic(
          dao, hero, P12BinaryWireCodec.route(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET),
          new Packet(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)));
      check(intVal(ov1, "Result") == 0, "primary make socket succeeds");
      check(Boolean.TRUE.equals(ov1.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "primary make socket sets STOCK_GOLD_SYNC_KEY");
      check(queryGold(db, 301) == 9_000L, "primary make socket deducts 1000 gold");
      check(queryStack(db, 301, "Mat_Drill_01") == 2, "primary make socket deducts 1 drill");

      // 2. Secondary socket open (0x0459): cost 2000 gold + 2x Mat_Drill_01 (deletes stack)
      Map<String, Object> r2 = dispatchReply(db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 1, MATERIAL_TAB, 0));
      check(intVal(r2, "Result") == 0, "secondary make socket succeeds");
      check(queryGold(db, 301) == 7_000L, "secondary make socket deducts 2000 gold");
      check(queryStack(db, 301, "Mat_Drill_01") == 0, "secondary make socket consumes last 2 drills");

      // 3. Upgrade primary socket (0x8CA4): Shape_Circle_Lv1 -> Shape_Circle_Lv2, 1500 gold + 1x Mat_Polish_01
      Map<String, Object> ov3 = P12WaveHandlers.applyBusinessLogic(
          dao, hero, P12BinaryWireCodec.route(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET),
          new Packet(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1)));
      check(intVal(ov3, "Result") == 0, "upgrade primary socket succeeds");
      check(Boolean.TRUE.equals(ov3.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "upgrade socket sets STOCK_GOLD_SYNC_KEY");
      check(queryGold(db, 301) == 5_500L, "upgrade socket deducts 1500 gold");
      check(queryStack(db, 301, "Mat_Polish_01") == 1, "upgrade socket deducts 1 polish");

      // 4. Combine jewel (0xCC18 non-empty): 2x Jewel_Ruby_Lv1 + 1x Mat_Catalyst_01 + 1200 gold -> 1x Jewel_Ruby_Lv2
      Map<String, Object> r4 = dispatchReply(db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 2));
      check(intVal(r4, "Result") == 0, "non-empty combine jewel succeeds");
      check("Jewel_Ruby_Lv2".equals(r4.get("OutputJewelId")) && longVal(r4, "StackCount") == 1L,
          "combine reply reports real OutputJewelId and StackCount");
      check(queryGold(db, 301) == 4_300L, "combine deducts 1200 gold");
      check(queryStack(db, 301, "Jewel_Ruby_Lv1") == 0, "combine consumes 2x Lv1 jewel");
      check(queryStack(db, 301, "Mat_Catalyst_01") == 0, "combine consumes 1x catalyst");
      int lv2Slot = findSlot(db, 301, JEWEL_TAB, "Jewel_Ruby_Lv2");
      check(lv2Slot >= 0, "combined Jewel_Ruby_Lv2 placed in JEWEL_TAB");

      // 5. Insert combined jewel (0xF1D8) into upgraded primary socket: cost 300 gold
      Map<String, Object> ov5 = P12WaveHandlers.applyBusinessLogic(
          dao, hero, P12BinaryWireCodec.route(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM),
          new Packet(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
              JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, lv2Slot)));
      check(intVal(ov5, "Result") == 0, "insert jewel succeeds");
      check(Boolean.TRUE.equals(ov5.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "insert jewel sets STOCK_GOLD_SYNC_KEY");
      check(queryGold(db, 301) == 4_000L, "insert jewel deducts 300 gold");
      check(queryStack(db, 301, "Jewel_Ruby_Lv2") == 0, "insert jewel consumes 1x Jewel_Ruby_Lv2");

      // 6. Simulate relog with fresh P12WaveStateDao and verify persisted dual-socket state
      P12WaveRouter.flushBatchEngine(db);
      P12WaveStateDao relogDao = new P12WaveStateDao(db);
      Optional<JewelSocketService.ItemSocketState> loaded =
          JewelSocketService.loadItemSocketState(relogDao, 301, equipRowId);
      check(loaded.isPresent(), "relog loads persisted socket row");
      JewelSocketService.ItemSocketState state = loaded.get();
      check(state.socketCount() == 2, "relog socket_count == 2");
      check("Shape_Circle_Lv2".equals(state.primarySocketShapeId()), "relog primary shape upgraded");
      check("Shape_Square_Lv1".equals(state.secondarySocketShapeId()), "relog secondary shape preserved");
      check("Jewel_Ruby_Lv2".equals(state.primaryJewelId()), "relog primary jewel persisted");
      check("".equals(state.secondaryJewelId()), "relog secondary jewel empty");
    } finally {
      System.clearProperty(JewelRuleCatalog.DATABASE_DIR_PROP);
      JewelRuleCatalog.clearCache();
      cleanupDir(dir);
    }
  }

  private static void verifyNegativeAndAtomicRollbackCases() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-neg-");
    Path dbPath = dir.resolve("neg.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 401, "Owner", 10_000L);
      insertCharacter(db, 402, "Other", 10_000L);
      long equipRow = insertItem(db, 401, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0);
      insertItem(db, 402, EQUIP_TAB, 1, "Weapon_Test_01", 1, 0);
      insertItem(db, 401, MATERIAL_TAB, 0, "Mat_Drill_01", 1, 0);
      insertItem(db, 401, JEWEL_TAB, 0, "Jewel_Ruby_Lv2", 1, 0);
      insertItem(db, 402, JEWEL_TAB, 1, "Jewel_Ruby_Lv2", 1, 0);

      Session owner = makeSession(401, "Owner");

      // Out-of-bounds socket indices (-1, 2)
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, -1, MATERIAL_TAB, 0)), "Result") == 1,
          "negative socketIndex rejected");
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 2, MATERIAL_TAB, 0)), "Result") == 1,
          "socketIndex == 2 rejected");

      // Upgrade / insert on unopened socket
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)), "Result") == 1,
          "upgrade unopened socket rejected");
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0)), "Result") == 1,
          "insert into unopened socket rejected");

      // Unowned equipment (belongs to 402) and unowned jewel (belongs to 402)
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 1, 0, MATERIAL_TAB, 0)), "Result") == 1,
          "unowned equipment rejected");

      // Open primary socket legitimately (consumes 1 Mat_Drill_01, 1000 gold -> 9000 gold)
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)), "Result") == 0,
          "valid primary socket open succeeds");

      // Insufficient material for secondary socket (needs 2 Mat_Drill_01, 0 remaining)
      insertItem(db, 401, MATERIAL_TAB, 0, "Mat_Drill_01", 1, 0);
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 1, MATERIAL_TAB, 0)), "Result") == 1,
          "insufficient material rejected");
      check(queryGold(db, 401) == 9_000L && queryStack(db, 401, "Mat_Drill_01") == 1,
          "insufficient material leaves gold and stack untouched");

      // Duplicate open on primary socket
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)), "Result") == 1,
          "duplicate open on slot 0 rejected");

      // Incompatible jewel shape (Jewel_Ruby_Lv2 requires Shape_Circle_Lv2, slot 0 is Shape_Circle_Lv1)
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0)), "Result") == 1,
          "incompatible jewel shape rejected");

      // Unowned jewel slot (belongs to 402)
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 1)), "Result") == 1,
          "unowned jewel rejected");

      // Open secondary socket (give 2 drills), then attempt 3rd open
      insertItem(db, 401, MATERIAL_TAB, 2, "Mat_Drill_01", 2, 0);
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 1, MATERIAL_TAB, 2)), "Result") == 0,
          "valid secondary socket open succeeds");
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 1, MATERIAL_TAB, 0)), "Result") == 1,
          "3rd socket open beyond cap 2 rejected");

      // Malformed/truncated payloads do not throw
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          new byte[] {1, 2, 3}), "Result") == 1, "truncated 0x0459 rejected cleanly");
      check(intVal(dispatchReply(db, owner, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          new PacketWriter().u32(JEWEL_TAB).toByteArray()), "Result") == 1,
          "truncated 0xCC18 rejected cleanly");

      // Verify final state integrity
      P12WaveRouter.flushBatchEngine(db);
      JewelSocketService.ItemSocketState st =
          JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), 401, equipRow).orElseThrow();
      check(st.socketCount() == 2 && "".equals(st.primaryJewelId()) && "".equals(st.secondaryJewelId()),
          "negative cases caused zero dirty writes to socket state");
      check(queryGold(db, 401) == 7_000L, "only valid operations deducted gold (10000 - 1000 - 2000)");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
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
          <SocketRule EquipmentItemId="Weapon_Test_01" SocketIndex="1" InitialShapeId="Shape_Square_Lv1"
                      MaterialItemId="Mat_Drill_01" MaterialCount="2" GoldCost="2000"/>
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
      Database db, int charId, int tab, int slot, String itemId, int stack, int equipped)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
                + "item_serial_hi, item_id, item_row_id, stack_count, equipped, tab) "
                + "VALUES (?, ?, ?, ?, 0, ?, 0, ?, ?, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, 21346 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, charId * 1000L + tab * 100L + slot + 1);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, equipped);
      ps.setInt(8, tab);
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
    Session s = new Session("jewel-test-" + charId, null, null);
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

  private static int queryStack(Database db, int charId, String itemId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int findSlot(Database db, int charId, int tab, String itemId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT slot_index FROM character_inventory "
                + "WHERE character_id = ? AND tab = ? AND item_id = ? LIMIT 1")) {
      ps.setInt(1, charId);
      ps.setInt(2, tab);
      ps.setString(3, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int countSocketRows(Database db) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM p12_item_jewel_sockets")) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static int intVal(Map<String, Object> map, String key) {
    Object v = map.get(key);
    return v instanceof Number n ? n.intValue() : -1;
  }

  private static long longVal(Map<String, Object> map, String key) {
    Object v = map.get(key);
    return v instanceof Number n ? n.longValue() : -1L;
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("JewelSocketServiceRegression failed: " + label);
    }
  }

  private static void verifyInventorySlotSyncAndWire60812() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-sync60812-");
    Path dbPath = dir.resolve("sync.db");
    Path xmlRoot = writeXmlFixture(dir);
    Files.writeString(
        xmlRoot.resolve("Item/EnchantJewelCombineInfo.xml"),
        """
        <EnchantJewelCombineInfo>
          <Recipe RecipeId="Combine_Ruby_1_to_2" InputJewelId="Jewel_Ruby_Lv1" InputCount="2"
                  MaterialItemId="Mat_Catalyst_01" MaterialCount="1" GoldCost="1200"
                  OutputJewelId="Jewel_Ruby_Lv2" OutputCount="1" OutputTab="JEWEL_TAB"/>
          <Recipe RecipeId="Combine_Same_Slot" InputJewelId="Jewel_Self_Lv1" InputCount="1"
                  MaterialItemId="Jewel_Self_Lv1" MaterialCount="1" GoldCost="500"
                  OutputJewelId="Jewel_Ruby_Lv2" OutputCount="1" OutputTab="JEWEL_TAB"/>
        </EnchantJewelCombineInfo>
        """);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString());
        GameContext ctx = openGameContext(dbPath, db)) {
      seedStockTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TABLE game_character");
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, slot_index INTEGER NOT NULL DEFAULT 0, "
            + "name TEXT DEFAULT 'SyncHero', class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60, "
            + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
            + "part_head INTEGER DEFAULT 0, part_upper INTEGER DEFAULT 0, part_lower INTEGER DEFAULT 0, "
            + "part_hand INTEGER DEFAULT 0, part_foot INTEGER DEFAULT 0, part_face INTEGER DEFAULT 0, part_eye INTEGER DEFAULT 0, "
            + "color_head INTEGER DEFAULT 0, color_upper INTEGER DEFAULT 0, color_lower INTEGER DEFAULT 0, "
            + "color_hand INTEGER DEFAULT 0, color_foot INTEGER DEFAULT 0, color_face INTEGER DEFAULT 0, color_eye INTEGER DEFAULT 0, "
            + "updated_at TEXT)");
        st.execute("ALTER TABLE character_inventory ADD COLUMN enhance_level INTEGER NOT NULL DEFAULT 0");
        st.execute("ALTER TABLE character_inventory ADD COLUMN option_choice TEXT");
        st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, EquipInfo_EquipPart TEXT, "
            + "src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_MaxDurability TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
        st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL)");
      }
      insertCharacter(db, 501, "SyncHero", 50_000L);
      insertItem(db, 501, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0);
      insertItem(db, 501, MATERIAL_TAB, 0, "Mat_Drill_01", 3, 0);
      insertItem(db, 501, MATERIAL_TAB, 1, "Mat_Polish_01", 1, 0);
      insertItem(db, 501, MATERIAL_TAB, 2, "Mat_Catalyst_01", 2, 0);
      insertItem(db, 501, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 4, 0);
      insertItem(db, 501, JEWEL_TAB, 3, "Jewel_Self_Lv1", 2, 0);

      Session online = new Session("jewel-online-501", channel, Stage.GAME);
      online.characterId(501);
      online.account("SyncHero");
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. 0x0459 partial deduction (3 -> 2) via P12WaveRouter.tryHandle emits 60812 remaining=2
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0))),
          "0x0459 partial tryHandle succeeds");
      List<Packet> makePartial = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(makePartial.size() == 1, "0x0459 partial emits 1 60812 frame");
      assertSlotSync60812(makePartial.get(0), MATERIAL_TAB, 0, 2);

      // 2. 0x0459 full depletion (2 -> deleted) emits 60812 empty slot
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 1, MATERIAL_TAB, 0))),
          "0x0459 full depletion tryHandle succeeds");
      List<Packet> makeEmpty = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(makeEmpty.size() == 1, "0x0459 depletion emits 1 60812 frame");
      assertSlotSync60812(makeEmpty.get(0), MATERIAL_TAB, 0, 0);

      // 3. 0x8CA4 upgrade socket (1 -> deleted) emits 60812 empty slot
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1))),
          "0x8CA4 tryHandle succeeds");
      List<Packet> upFrames = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(upFrames.size() == 1, "0x8CA4 emits 1 60812 frame");
      assertSlotSync60812(upFrames.get(0), MATERIAL_TAB, 1, 0);

      // 4. 0xCC18 combine into new free slot (JEWEL_TAB, 1)
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 2))),
          "0xCC18 new-slot combine tryHandle succeeds");
      List<Packet> combNew = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(combNew.size() == 3, "0xCC18 new-slot combine emits 3 60812 frames");
      assertSlotSync60812(combNew.get(0), JEWEL_TAB, 0, 2);
      assertSlotSync60812(combNew.get(1), MATERIAL_TAB, 2, 1);
      assertSlotSync60812(combNew.get(2), JEWEL_TAB, 1, 1);

      // 5. 0xCC18 combine merging into existing stack (JEWEL_TAB, 1: 1 -> 2), depleting input & catalyst
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 2))),
          "0xCC18 merge-stack combine tryHandle succeeds");
      List<Packet> combMerge = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(combMerge.size() == 3, "0xCC18 merge-stack combine emits 3 60812 frames");
      assertSlotSync60812(combMerge.get(0), JEWEL_TAB, 0, 0);
      assertSlotSync60812(combMerge.get(1), MATERIAL_TAB, 2, 0);
      assertSlotSync60812(combMerge.get(2), JEWEL_TAB, 1, 2);

      // 6. 0xCC18 same-slot input+material dedupe via overrides inspection
      Map<String, Object> sameSlotOverrides = new LinkedHashMap<>();
      JewelSocketService.upgradeJewelItem(dao, 501, online, new Packet(
          P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 3, JEWEL_TAB, 3)), sameSlotOverrides);
      check(Integer.valueOf(0).equals(sameSlotOverrides.get("Result")), "same-slot combine succeeds");
      check(List.of(
          new InventorySlotSync(JEWEL_TAB, 3, 0),
          new InventorySlotSync(JEWEL_TAB, 1, 1))
          .equals(sameSlotOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
          "same-slot combine deduplicates consumed slot and includes granted slot");

      // 7. 0xF1D8 insert jewel (3 -> 2) syncs only jewel slot, never equipment slot
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 1))),
          "0xF1D8 insert tryHandle succeeds");
      List<Packet> insFrames = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(insFrames.size() == 1, "0xF1D8 emits 1 60812 frame (jewel slot only)");
      assertSlotSync60812(insFrames.get(0), JEWEL_TAB, 1, 2);

      // 8. Failure rollback emits no STOCK_INVENTORY_SYNC_KEY and zero 60812 frames
      Map<String, Object> failOverrides = new LinkedHashMap<>();
      JewelSocketService.makeJewelSocket(dao, 501, online, new Packet(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)), failOverrides);
      check(Integer.valueOf(1).equals(failOverrides.get("Result")), "failed 0x0459 returns Result=1");
      check(!failOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "failed 0x0459 omits STOCK_INVENTORY_SYNC_KEY");
      drainPackets(channel);
      P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)));
      check(drainPackets(channel).stream().noneMatch(p -> p.opcode() == 60812),
          "failed 0x0459 emits zero 60812 frames");
    } finally {
      channel.finishAndReleaseAll();
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static GameContext openGameContext(Path dbPath, Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS character_quest("
          + "character_id INTEGER, quest_id TEXT, on_notice INTEGER NOT NULL DEFAULT 0, notice_order INTEGER)");
    }
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dbPath.toString());
    try {
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(ServerConfig.load(), db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            out.add(new Packet(op, Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len)));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static void assertSlotSync60812(Packet packet, int expectedTab, int expectedSlot, int expectedStack) {
    Map<String, Object> decoded = ActorInventoryNativeCodec.decode(60812, packet.body()).values();
    check(((Number) decoded.get("TabIndex")).intValue() == expectedTab, "60812 TabIndex=" + expectedTab);
    check(((Number) decoded.get("SlotIndex")).intValue() == expectedSlot, "60812 SlotIndex=" + expectedSlot);
    Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
    if (expectedStack == 0) {
      check(((Number) itemInfo.get("ItemHash")).longValue() == 0L, "60812 empty slot ItemHash=0");
    } else {
      check(((Number) itemInfo.get("StackCount")).intValue() == expectedStack, "60812 StackCount=" + expectedStack);
    }
  }

  private static void cleanupDir(Path dir) {
    P12WaveRouter.shutdownAllBatchEngines();
    try (var walk = Files.walk(dir)) {
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // temp directory cleanup best-effort
        }
      });
    } catch (Exception ignored) {
      // temp directory cleanup best-effort
    }
  }
}
