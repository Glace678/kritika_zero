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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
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
      verifyOnlineEnvelopedFullLifecycle();
      verifyOnlineEmptyCombineAndTamperedEnvelopeRejected();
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

  private static void verifyOnlineEnvelopedFullLifecycle() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-online-ok-");
    Path dbPath = dir.resolve("online-ok.db");
    Path xmlRoot = writeOnlineXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 501, "OnlineHero", 20_000L);
      long equipMatRow = insertItem(db, 501, EQUIP_TAB, 0, "Weapon_Test_01", 1, 1);
      long equipNoMatRow = insertItem(db, 501, EQUIP_TAB, 1, "Weapon_NoMat_01", 1, 0);
      insertItem(db, 501, MATERIAL_TAB, 0, "Mat_Drill_01", 2, 0);
      insertItem(db, 501, MATERIAL_TAB, 1, "Mat_Polish_01", 1, 0);
      insertItem(db, 501, MATERIAL_TAB, 2, "Mat_Catalyst_01", 1, 0);
      insertItem(db, 501, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0);
      insertItem(db, 501, JEWEL_TAB, 1, "Jewel_Sapphire_Lv1", 2, 0);

      Session online = makeOnlineSession(501, "OnlineHero", channel);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 0x0459 (23B = 20B + 3B trailer) with material
      byte[] make23 = wrapNativeEnvelope(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0), 1);
      check(make23.length == 23, "online 0x0459 with material is 23B");
      Map<String, Object> ovMake23 = P12WaveHandlers.applyBusinessLogic(
          dao, online, P12BinaryWireCodec.route(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET),
          new Packet(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET, make23));
      check(intVal(ovMake23, "Result") == 0, "online 23B 0x0459 succeeds");
      check(Boolean.TRUE.equals(ovMake23.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "online 23B 0x0459 sets STOCK_GOLD_SYNC_KEY");

      // 0x0459 (15B = 12B + 3B trailer) without material
      byte[] make15 = wrapNativeEnvelope(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          encodeCompactSocketRequest(EQUIP_TAB, 1, 0), 2);
      check(make15.length == 15, "online 0x0459 compact is 15B");
      Map<String, Object> rMake15 = dispatchReply(
          db, online, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET, make15);
      check(intVal(rMake15, "Result") == 0, "online 15B 0x0459 succeeds");

      // 0x8CA4 (23B = 20B + 3B trailer) with material
      byte[] upg23 = wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1), 3);
      check(upg23.length == 23, "online 0x8CA4 with material is 23B");
      Map<String, Object> rUpg23 = dispatchReply(
          db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET, upg23);
      check(intVal(rUpg23, "Result") == 0, "online 23B 0x8CA4 succeeds");

      // 0x8CA4 (15B = 12B + 3B trailer) without material
      byte[] upg15 = wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          encodeCompactSocketRequest(EQUIP_TAB, 1, 0), 4);
      check(upg15.length == 15, "online 0x8CA4 compact is 15B");
      Map<String, Object> rUpg15 = dispatchReply(
          db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET, upg15);
      check(intVal(rUpg15, "Result") == 0, "online 15B 0x8CA4 succeeds");

      // 0xCC18 (19B = 16B + 3B trailer) with catalyst material
      byte[] comb19 = wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 2), 5);
      check(comb19.length == 19, "online 0xCC18 with material is 19B");
      Map<String, Object> rComb19 = dispatchReply(
          db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, comb19);
      check(intVal(rComb19, "Result") == 0
          && "Jewel_Ruby_Lv2".equals(rComb19.get("OutputJewelId"))
          && longVal(rComb19, "StackCount") == 1L,
          "online 19B 0xCC18 succeeds with real output");

      // 0xCC18 (11B = 8B + 3B trailer) without material
      byte[] comb11 = wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          encodeCompactCombineRequest(JEWEL_TAB, 1), 6);
      check(comb11.length == 11, "online 0xCC18 compact is 11B");
      Map<String, Object> rComb11 = dispatchReply(
          db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, comb11);
      check(intVal(rComb11, "Result") == 0
          && "Jewel_Sapphire_Lv2".equals(rComb11.get("OutputJewelId"))
          && longVal(rComb11, "StackCount") == 1L,
          "online 11B 0xCC18 succeeds with real output");

      // 0xF1D8 (23B = 20B + 3B trailer) insert combined Jewel_Ruby_Lv2
      int rubyLv2Slot = findSlot(db, 501, JEWEL_TAB, "Jewel_Ruby_Lv2");
      check(rubyLv2Slot >= 0, "online combined Jewel_Ruby_Lv2 placed in JEWEL_TAB");
      byte[] ins23 = wrapNativeEnvelope(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, rubyLv2Slot), 7);
      check(ins23.length == 23, "online 0xF1D8 is 23B");
      Map<String, Object> rIns23 = dispatchReply(
          db, online, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM, ins23);
      check(intVal(rIns23, "Result") == 0, "online 23B 0xF1D8 succeeds");

      // Verify gold (20000 - 1000 - 500 - 1500 - 400 - 1200 - 600 - 300 = 14500) and DB persistence
      check(queryGold(db, 501) == 14_500L, "online lifecycle deducts exact gold");
      check(queryStack(db, 501, "Mat_Drill_01") == 1, "online 0x0459 consumed 1 drill");
      check(queryStack(db, 501, "Mat_Polish_01") == 0, "online 0x8CA4 consumed 1 polish");
      check(queryStack(db, 501, "Mat_Catalyst_01") == 0, "online 0xCC18 consumed 1 catalyst");
      check(queryStack(db, 501, "Jewel_Ruby_Lv2") == 0, "online 0xF1D8 consumed Ruby Lv2");
      check(queryStack(db, 501, "Jewel_Sapphire_Lv2") == 1, "online 11B 0xCC18 granted Sapphire Lv2");

      P12WaveRouter.flushBatchEngine(db);
      JewelSocketService.ItemSocketState stMat =
          JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), 501, equipMatRow).orElseThrow();
      check(stMat.socketCount() == 1
          && "Shape_Circle_Lv2".equals(stMat.primarySocketShapeId())
          && "Jewel_Ruby_Lv2".equals(stMat.primaryJewelId()),
          "online 23B socket & jewel state persisted");
      JewelSocketService.ItemSocketState stNoMat =
          JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), 501, equipNoMatRow).orElseThrow();
      check(stNoMat.socketCount() == 1
          && "Shape_Free_Lv2".equals(stNoMat.primarySocketShapeId()),
          "online 15B compact socket state persisted");
    } finally {
      channel.finishAndReleaseAll();
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifyOnlineEmptyCombineAndTamperedEnvelopeRejected() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-online-neg-");
    Path dbPath = dir.resolve("online-neg.db");
    Path xmlRoot = writeXmlFixture(dir);
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 601, "OnlineGuard", 10_000L);
      insertItem(db, 601, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0);
      insertItem(db, 601, MATERIAL_TAB, 0, "Mat_Drill_01", 3, 0);
      insertItem(db, 601, MATERIAL_TAB, 1, "Mat_Polish_01", 2, 0);
      insertItem(db, 601, MATERIAL_TAB, 2, "Mat_Catalyst_01", 2, 0);
      insertItem(db, 601, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 4, 0);
      insertItem(db, 601, JEWEL_TAB, 1, "Jewel_Ruby_Lv2", 1, 0);
      int initialInvRows = countInventoryRows(db, 601);

      Session online = makeOnlineSession(601, "OnlineGuard", channel);

      // 1. Online empty 0xCC18 WITHOUT XML loaded must reject and never mint Jewel_Tier_1
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      System.clearProperty(JewelRuleCatalog.DATABASE_DIR_PROP);
      Map<String, Object> emptyNoXml = dispatchReply(
          db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, new byte[0]);
      check(intVal(emptyNoXml, "Result") == 1
          && "".equals(emptyNoXml.get("OutputJewelId"))
          && longVal(emptyNoXml, "StackCount") == 0L,
          "online empty 0xCC18 without XML rejected with empty output");

      // 2. Online empty 0xCC18 (0B) & enveloped empty (3B) WITH XML loaded must reject
      JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
      Map<String, Object> emptyWithXml = dispatchReply(
          db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, new byte[0]);
      check(intVal(emptyWithXml, "Result") == 1
          && "".equals(emptyWithXml.get("OutputJewelId"))
          && longVal(emptyWithXml, "StackCount") == 0L,
          "online empty 0xCC18 with XML rejected with empty output");
      Map<String, Object> envelopedEmpty = dispatchReply(
          db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, new byte[0], 1));
      check(intVal(envelopedEmpty, "Result") == 1
          && "".equals(envelopedEmpty.get("OutputJewelId"))
          && longVal(envelopedEmpty, "StackCount") == 0L,
          "online 3B enveloped empty 0xCC18 rejected");

      // 3. Online bare packets (no CRC16 trailer) rejected on all 4 opcodes
      byte[] rawMake = JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0);
      byte[] rawUpgrade = JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1);
      byte[] rawInsert = JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 1);
      byte[] rawCombine = JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 2);

      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          rawMake), "Result") == 1, "online bare 0x0459 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          rawUpgrade), "Result") == 1, "online bare 0x8CA4 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          rawInsert), "Result") == 1, "online bare 0xF1D8 rejected");
      Map<String, Object> bareCombine = dispatchReply(
          db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, rawCombine);
      check(intVal(bareCombine, "Result") == 1
          && "".equals(bareCombine.get("OutputJewelId"))
          && longVal(bareCombine, "StackCount") == 0L,
          "online bare 0xCC18 rejected with empty output");

      // 4. Online tampered CRC16 trailer rejected on all 4 opcodes
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          tamperLastByte(wrapNativeEnvelope(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET, rawMake, 2))),
          "Result") == 1, "online tampered CRC16 0x0459 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          tamperLastByte(wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET, rawUpgrade, 3))),
          "Result") == 1, "online tampered CRC16 0x8CA4 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          tamperLastByte(wrapNativeEnvelope(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM, rawInsert, 4))),
          "Result") == 1, "online tampered CRC16 0xF1D8 rejected");
      Map<String, Object> tamperedCombine = dispatchReply(
          db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          tamperLastByte(wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, rawCombine, 5)));
      check(intVal(tamperedCombine, "Result") == 1
          && "".equals(tamperedCombine.get("OutputJewelId"))
          && longVal(tamperedCombine, "StackCount") == 0L,
          "online tampered CRC16 0xCC18 rejected with empty output");

      // 5. Zero DB mutations across all rejected online attempts
      check(queryGold(db, 601) == 10_000L, "rejected online requests leave gold untouched");
      check(countInventoryRows(db, 601) == initialInvRows,
          "rejected online requests leave inventory row count untouched");
      check(queryStack(db, 601, "Jewel_Tier_1") == 0,
          "rejected online empty 0xCC18 never mints Jewel_Tier_1");
      check(queryStack(db, 601, "Mat_Drill_01") == 3
          && queryStack(db, 601, "Jewel_Ruby_Lv1") == 4,
          "rejected online requests leave material and jewel stacks untouched");
    } finally {
      channel.finishAndReleaseAll();
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      System.clearProperty(JewelRuleCatalog.DATABASE_DIR_PROP);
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

  private static Path writeOnlineXmlFixture(Path baseDir) throws Exception {
    Path dbDir = baseDir.resolve("Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        itemDir.resolve("EquipmentJewelSocketInfo.xml"),
        """
        <EquipmentJewelSocketInfo>
          <SocketRule EquipmentItemId="Weapon_Test_01" SocketIndex="0" InitialShapeId="Shape_Circle_Lv1"
                      MaterialItemId="Mat_Drill_01" MaterialCount="1" GoldCost="1000"/>
          <SocketRule EquipmentItemId="Weapon_NoMat_01" SocketIndex="0" InitialShapeId="Shape_Free_Lv1"
                      MaterialItemId="" MaterialCount="0" GoldCost="500"/>
          <SocketUpgradeRule FromShapeId="Shape_Circle_Lv1" ToShapeId="Shape_Circle_Lv2"
                             MaterialItemId="Mat_Polish_01" MaterialCount="1" GoldCost="1500"/>
          <SocketUpgradeRule FromShapeId="Shape_Free_Lv1" ToShapeId="Shape_Free_Lv2"
                             MaterialItemId="" MaterialCount="0" GoldCost="400"/>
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
          <Recipe RecipeId="Combine_Sapphire_1_to_2" InputJewelId="Jewel_Sapphire_Lv1" InputCount="2"
                  MaterialItemId="" MaterialCount="0" GoldCost="600"
                  OutputJewelId="Jewel_Sapphire_Lv2" OutputCount="1" OutputTab="JEWEL_TAB"/>
        </EnchantJewelCombineInfo>
        """);
    return dbDir;
  }

  private static Session makeSession(int charId, String account) {
    Session s = new Session("jewel-test-" + charId, null, null);
    s.characterId(charId);
    s.account(account);
    return s;
  }

  private static Session makeOnlineSession(int charId, String account, EmbeddedChannel channel) {
    Session s = new Session("jewel-online-" + charId, channel, null);
    s.characterId(charId);
    s.account(account);
    return s;
  }

  private static byte[] encodeCompactSocketRequest(int equipTab, int equipSlot, int socketIndex) {
    return new PacketWriter().u32(equipTab).u32(equipSlot).u32(socketIndex).toByteArray();
  }

  private static byte[] encodeCompactCombineRequest(int jewelTab, int jewelSlot) {
    return new PacketWriter().u32(jewelTab).u32(jewelSlot).toByteArray();
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int sequence) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    body[payload.length] = (byte) sequence;
    byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, opcode, body);
    int checksum = 0;
    for (int offset = 0; offset < frame.length - 2; offset++) {
      checksum ^= Byte.toUnsignedInt(frame[offset]) << 8;
      for (int bit = 0; bit < Byte.SIZE; bit++) {
        int poly = (checksum & 0x8000) == 0 ? 0 : 0x8005;
        checksum = ((checksum << 1) ^ poly) & 0xFFFF;
      }
    }
    body[payload.length + 1] = (byte) (checksum >>> 8);
    body[payload.length + 2] = (byte) checksum;
    return body;
  }

  private static byte[] tamperLastByte(byte[] enveloped) {
    byte[] copy = Arrays.copyOf(enveloped, enveloped.length);
    copy[copy.length - 1] ^= 0x01;
    return copy;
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
