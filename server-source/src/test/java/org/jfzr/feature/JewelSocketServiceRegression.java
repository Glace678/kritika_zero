// 【模块职责】验证 JewelSocketService 的缺配 fail-closed、全链路双孔持久化与单事务原子回滚。
// 【上游入口与下游输出】通过 P12WaveRouter 与 P12WaveHandlers 驱动 0x0459/0x8CA4/0xF1D8/0xCC18，核对 SQLite 实态。
// 【线程模型与不变量】每组测试使用独立临时 SQLite 库与 XML 夹具；测试结束后清理系统属性与夹具覆盖。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整宝石规则或协议编码时同步更新本回归并用 java -ea 运行。

package org.jfzr.feature;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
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
      verifyOnlineP12GuardsAndEmptyCc18Block();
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

  private static void verifyOnlineP12GuardsAndEmptyCc18Block() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-p12-online-guards-");
    Path dbPath = dir.resolve("online-guards.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 501, "OnlineHero", 10_000L);
      insertItem(db, 501, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0);
      insertItem(db, 501, MATERIAL_TAB, 0, "Mat_Catalyst_01", 1, 0);

      Session online = makeOnlineSession(501, "OnlineHero", channel, true, 100.0);

      // 1. Online empty-body 0xCC18 must fail closed with Result=1, OutputJewelId="", StackCount=0
      Map<String, Object> emptyCc18 =
          dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, new byte[0]);
      check(intVal(emptyCc18, "Result") == 1, "online empty 0xCC18 returns Result=1");
      check("".equals(emptyCc18.get("OutputJewelId")) && longVal(emptyCc18, "StackCount") == 0L,
          "online empty 0xCC18 returns empty OutputJewelId and StackCount=0");
      check(queryGold(db, 501) == 10_000L, "online empty 0xCC18 leaves gold unchanged");
      check(queryStack(db, 501, "Jewel_Tier_1") == 0, "online empty 0xCC18 does not mint Jewel_Tier_1");
      check(countInventoryRows(db, 501) == 2, "online empty 0xCC18 leaves inventory row count unchanged");

      // 2. Online non-town and dead states reject 0xCC18 (even valid payload) and 0x2483
      byte[] validCombine = JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 0);
      byte[] slotZero = new PacketWriter().u32(0).toByteArray();
      online.villageEntry(false);
      Map<String, Object> nonTownCc18 =
          dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, validCombine);
      check(intVal(nonTownCc18, "Result") == 1 && "".equals(nonTownCc18.get("OutputJewelId"))
              && longVal(nonTownCc18, "StackCount") == 0L,
          "online non-town 0xCC18 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, slotZero),
              "Result") == 1,
          "online non-town 0x2483 rejected");

      online.villageEntry(true);
      online.combatPlayerHp(0.0);
      Map<String, Object> deadCc18 =
          dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, validCombine);
      check(intVal(deadCc18, "Result") == 1 && "".equals(deadCc18.get("OutputJewelId"))
              && longVal(deadCc18, "StackCount") == 0L,
          "online dead 0xCC18 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, slotZero),
              "Result") == 1,
          "online dead 0x2483 rejected");
      check(queryGold(db, 501) == 10_000L, "non-town/dead 0xCC18 leaves gold unchanged");

      // 3. Alive in town: unvalidated write routes fail closed with zero progression writes
      online.combatPlayerHp(100.0);
      int[] blockedOpcodes = {
        P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT,
        P12InventoryTransformService.OP_UNLOCK_BANK_EXPIRED,
        P12InventoryTransformService.OP_SHOP_TELEPORT_VILLAGE,
        P12InventoryTransformService.OP_EVOLVE_PET,
        P12InventoryTransformService.OP_TRANSFER_PET_TALENT,
        P12InventoryTransformService.OP_PLAY_MINI_SLOT_GAME,
        P12InventoryTransformService.OP_REQUEST_RENAME,
        P12InventoryTransformService.OP_SEND_PARCEL_BOX
      };
      for (int opcode : blockedOpcodes) {
        var route = P12BinaryWireCodec.route(opcode);
        List<Packet> sink = new ArrayList<>();
        boolean handled = P12WaveRouter.dispatch(db, online, new Packet(opcode, new byte[0]), sink::add);
        check(handled, "online unvalidated route 0x" + Integer.toHexString(opcode) + " handled");
        if (!sink.isEmpty()) {
          Map<String, Object> reply = P12BinaryWireCodec.decodeReply(route, sink.get(0).body());
          check(intVal(reply, "Result") == 1,
              "online unvalidated route 0x" + Integer.toHexString(opcode) + " rejected");
        } else {
          Map<String, Object> ov =
              P12WaveHandlers.applyBusinessLogic(
                  new P12WaveStateDao(db), online, route, new Packet(opcode, new byte[0]));
          check(intVal(ov, "Result") == 1,
              "online fire-and-forget route 0x" + Integer.toHexString(opcode) + " rejected");
        }
      }
      check(countProgressionRows(db, 501) == 0,
          "blocked online write routes wrote zero rows to p12_wave_progression_state");

      // 4. Online 0x2483 rejects negative (-999), >= capacity (8), empty, and oversized (>4) payloads
      byte[] negSlot = new PacketWriter().u32(-999).toByteArray();
      byte[] oobSlot = new PacketWriter().u32(8).toByteArray();
      byte[] oversized = new PacketWriter().u32(0).u32(1).toByteArray();
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, negSlot),
              "Result") == 1,
          "online 0x2483 rejects negative slot -999");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, oobSlot),
              "Result") == 1,
          "online 0x2483 rejects slot >= capacity (8)");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, new byte[0]),
              "Result") == 1,
          "online 0x2483 rejects empty payload");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, oversized),
              "Result") == 1,
          "online 0x2483 rejects oversized payload");
      check(countProgressionRows(db, 501) == 0,
          "rejected online 0x2483 wrote zero rows to p12_wave_progression_state");

      // Valid slot 0 in town alive persists avatar_quickslot_last=0
      Map<String, Object> validSlotReply =
          dispatchReply(db, online, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, slotZero);
      check(intVal(validSlotReply, "Result") == 0 && longVal(validSlotReply, "Index") == 0L,
          "online 0x2483 accepts valid slot 0 in town alive");
      P12WaveRouter.flushBatchEngine(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(dao.loadProgressionLevel(501, "avatar_quickslot_last", -1) == 0,
          "online 0x2483 persisted avatar_quickslot_last=0");

      // 5. Null clientSession fails closed without NPE across direct service calls
      Map<String, Object> nullCc18 = new HashMap<>();
      P12InventoryTransformService.handle(dao, 501, null, "ItemTransformSystem",
          new Packet(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, new byte[0]), nullCc18);
      check(intVal(nullCc18, "Result") == 1 && "".equals(nullCc18.get("OutputJewelId"))
              && longVal(nullCc18, "StackCount") == 0L,
          "null session 0xCC18 fails closed");
      Map<String, Object> nullBank = new HashMap<>();
      P12InventoryTransformService.handle(dao, 501, null, "BankSystem",
          new Packet(P12InventoryTransformService.OP_UNLOCK_BANK_EXPIRED, new byte[0]), nullBank);
      check(intVal(nullBank, "Result") == 1, "null session BankSystem fails closed");
      Map<String, Object> nullQuickslot = new HashMap<>();
      P12InventoryTransformService.handle(dao, 501, null, "InventorySystem",
          new Packet(P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, slotZero), nullQuickslot);
      check(intVal(nullQuickslot, "Result") == 1, "null session 0x2483 fails closed");
      check(countProgressionRows(db, 501) == 1,
          "null session calls added zero rows to p12_wave_progression_state");
      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      channel.finishAndReleaseAll();
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static Session makeOnlineSession(
      int charId, String account, EmbeddedChannel channel, boolean inVillage, double hp) {
    Session s = new Session("jewel-online-" + charId, channel, Stage.GAME);
    s.characterId(charId);
    s.account(account);
    s.villageEntry(inVillage);
    s.combatPlayerHp(hp);
    return s;
  }

  private static int countInventoryRows(Database db, int charId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM character_inventory WHERE character_id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int countProgressionRows(Database db, int charId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "p12_progression_state")) {
        return 0;
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT COUNT(*) FROM p12_progression_state WHERE character_id = ?")) {
        ps.setInt(1, charId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getInt(1) : -1;
        }
      }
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
