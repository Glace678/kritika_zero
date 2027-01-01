// 【模块职责】验证 JewelSocketService 的缺配 fail-closed、全链路双孔持久化与单事务原子回滚。
// 【上游入口与下游输出】通过 P12WaveRouter 与 P12WaveHandlers 驱动 0x0459/0x8CA4/0xF1D8/0xCC18，核对 SQLite 实态。
// 【线程模型与不变量】每组测试使用独立临时 SQLite 库与 XML 夹具；测试结束后清理系统属性与夹具覆盖。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整宝石规则或协议编码时同步更新本回归并用 java -ea 运行。

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.HashMap;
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
      verifyOnlineEnvelopedFullLifecycle();
      verifyOnlineEmptyCombineAndTamperedEnvelopeRejected();
      verifyInventorySlotSyncAndWire60812();
      verifyEquippedTargetStatusRefresh();
      verifyOnlineP12GuardsAndEmptyCc18Block();
      verifyOnlineEnvelopeValidation();
      verifySingleStackOverwriteAndStrictOccupiedUpgrade();
      verifyPermanentCombineUidAndTabCapacity();
      verifyItemInfoEquipmentCatalogGuard();
      verifyTimeLimitedJewelRejectedForCombineAndInsert();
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

      Session online = makeOnlineSession(501, "OnlineHero", channel, true, 100.0);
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

  private static void verifyOnlineP12GuardsAndEmptyCc18Block() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-p12-online-guards-");
    Path dbPath = dir.resolve("online-guards.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      try {
      seedStockTables(db);
      insertCharacter(db, 501, "OnlineHero", 10_000L);
      insertItem(db, 501, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0);
      insertItem(db, 501, MATERIAL_TAB, 0, "Mat_Catalyst_01", 1, 0);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS ClassInfo("
                + "ClassType INTEGER NOT NULL, EquipCategories TEXT NOT NULL)");
        st.execute(
            "INSERT OR REPLACE INTO ClassInfo(ClassType, EquipCategories) "
                + "VALUES (1, 'AVATAR_ALL')");
        st.execute(
            "CREATE TABLE IF NOT EXISTS ItemInfo("
                + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT, EquipInfo_EquipPart TEXT, "
                + "EquipInfo_EquipCategory TEXT, EquipInfo_LimitLevel TEXT, StatusCondition_key TEXT)");
        st.execute(
            "INSERT OR REPLACE INTO ItemInfo(row_id, Id, InventoryTab, EquipInfo_EquipPart, "
                + "EquipInfo_EquipCategory, EquipInfo_LimitLevel, StatusCondition_key) "
                + "VALUES (1, 'Avatar_Face_01', 'AVATAR_TAB', 'FACE', 'AVATAR_ALL', '(1,70)', '')");
      }
      long avatarSerial = 501_401L;
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
                  + "item_serial_hi, item_id, item_row_id, stack_count, equipped, tab) "
                  + "VALUES (501, 21346, 0, ?, 0, 'Avatar_Face_01', 1, 1, 0, 4)")) {
        ps.setLong(1, avatarSerial);
        ps.executeUpdate();
      }

      Session online = makeOnlineSession(501, "OnlineHero", channel, true, 100.0);

      // 1. Online empty-body 0xCC18 must fail closed with Result=1, OutputJewelId="", StackCount=0
      Map<String, Object> emptyCc18 =
          dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, new byte[0]);
      check(intVal(emptyCc18, "Result") == 1, "online empty 0xCC18 returns Result=1");
      check("".equals(emptyCc18.get("OutputJewelId")) && longVal(emptyCc18, "StackCount") == 0L,
          "online empty 0xCC18 returns empty OutputJewelId and StackCount=0");
      check(queryGold(db, 501) == 10_000L, "online empty 0xCC18 leaves gold unchanged");
      check(queryStack(db, 501, "Jewel_Tier_1") == 0, "online empty 0xCC18 does not mint Jewel_Tier_1");
      check(countInventoryRows(db, 501) == 3, "online empty 0xCC18 leaves inventory row count unchanged");

      // 2. Online non-town and dead states reject 0xCC18 (even valid payload) and 0x2483
      byte[] validCombine = JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 0);
      byte[] slotZero = new PacketWriter()
          .u32(0)
          .u16(org.jfzr.protocol.OpcodeHash.hash16("RegistSerialInfos"))
          .u16(P12BinaryWireCodec.MAP_TYPE_TAG)
          .u32(1)
          .u32(0)
          .u64(avatarSerial)
          .toByteArray();
      byte[] equipSlotZero = new PacketWriter().u32(0).toByteArray();
      online.villageEntry(false);
      Map<String, Object> nonTownCc18 =
          dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, validCombine);
      check(intVal(nonTownCc18, "Result") == 1 && "".equals(nonTownCc18.get("OutputJewelId"))
              && longVal(nonTownCc18, "StackCount") == 0L,
          "online non-town 0xCC18 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, slotZero),
              "Result") == 1,
          "online non-town 0x2483 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, equipSlotZero),
              "Result") == 1,
          "online non-town 0x951F rejected");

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
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, equipSlotZero),
              "Result") == 1,
          "online dead 0x951F rejected");
      check(queryGold(db, 501) == 10_000L, "non-town/dead 0xCC18 leaves gold unchanged");

      // 2b. Online dungeon+dead session rejects unimplemented InventorySystem 0x2A78 and 6 growth routes
      online.villageEntry(false);
      online.combatPlayerHp(0.0);
      check(intVal(dispatchReply(db, online, 0x2A78, new byte[0]), "Result") == 1,
          "online dungeon+dead unimplemented 0x2A78 returns Result=1");
      byte[] envMakeSocket = wrapNativeEnvelope(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0), 1);
      byte[] envUpgradeSocket = wrapNativeEnvelope(
          P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0), 2);
      byte[] envInsertJewel = wrapNativeEnvelope(
          P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0), 3);
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET, envMakeSocket),
              "Result") == 1,
          "online dungeon+dead 0x0459 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET, envUpgradeSocket),
              "Result") == 1,
          "online dungeon+dead 0x8CA4 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM, envInsertJewel),
              "Result") == 1,
          "online dungeon+dead 0xF1D8 rejected");
      Map<String, Object> deadStarPiece = dispatchReply(
          db, online, P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
          StarEngraveService.encodeMakePieceRequest(1L, 0));
      check(intVal(deadStarPiece, "Result") == 1
              && Boolean.FALSE.equals(deadStarPiece.get("IsMakeSuccess")),
          "online dungeon+dead 0x1BF1 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(1L)), "Result") == 1,
          "online dungeon+dead 0xD7DA rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
              new PacketWriter().u32(0).toByteArray()), "Result") == 1,
          "online dungeon+dead 0x951F rejected");
      check(countProgressionRows(db, 501) == 0,
          "online dungeon+dead 0x2A78 and growth routes wrote zero progression rows");

      // 3. Alive in town: unvalidated write routes (including unimplemented InventorySystem 0x2A78) fail closed
      online.villageEntry(true);
      online.combatPlayerHp(100.0);
      int[] blockedOpcodes = {
        0x2A78,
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

      // Valid slot 0 in town alive persists quickslot in p12_avatar_quickslot
      List<Packet> validSlotSink = new ArrayList<>();
      boolean validSlotHandled =
          P12WaveRouter.dispatch(
              db,
              online,
              new Packet(P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, slotZero),
              validSlotSink::add);
      check(validSlotHandled && validSlotSink.size() == 1 && validSlotSink.get(0).bodyLength() >= 8,
          "online 0x2483 emits reply for valid slot 0 in town alive");
      org.jfzr.protocol.PacketReader validSlotReader =
          new org.jfzr.protocol.PacketReader(validSlotSink.get(0).body());
      long validSlotResult = validSlotReader.u32();
      long validSlotIndex = validSlotReader.u32();
      check(validSlotResult == 0L && validSlotIndex == 0L,
          "online 0x2483 accepts valid slot 0 in town alive");
      P12WaveRouter.flushBatchEngine(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(
          Long.valueOf(avatarSerial).equals(
              P12TownAvatarQuickSlotService.loadAvatarQuickSlots(db, 501)
                  .getOrDefault(0, Map.of())
                  .get(0)),
          "online 0x2483 persisted avatar quickslot slot 0");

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
      Map<String, Object> nullEquipQuickslot = new HashMap<>();
      P12InventoryTransformService.handle(dao, 501, null, "InventorySystem",
          new Packet(P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, equipSlotZero),
          nullEquipQuickslot);
      check(intVal(nullEquipQuickslot, "Result") == 1, "null session 0x951F fails closed");
      check(countProgressionRows(db, 501) == 0,
          "null session calls added zero rows to p12_wave_progression_state");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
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

  private static void verifyOnlineEnvelopeValidation() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-envelope-");
    Path dbPath = dir.resolve("envelope.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 501, "OnlineHero", 20_000L);
      long equipRow = insertItem(db, 501, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0);
      insertItem(db, 501, MATERIAL_TAB, 0, "Mat_Drill_01", 3, 0);
      insertItem(db, 501, MATERIAL_TAB, 1, "Mat_Polish_01", 2, 0);
      insertItem(db, 501, MATERIAL_TAB, 2, "Mat_Catalyst_01", 2, 0);
      insertItem(db, 501, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 2, 0);

      Session online = new Session("jewel-online-501", channel, null);
      online.characterId(501);
      online.account("OnlineHero");
      online.villageEntry(true);
      online.combatPlayerHp(100.0);

      byte[] makeRaw = JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0);
      byte[] upgradeRaw = JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1);
      byte[] insertRaw = JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0);
      byte[] combineRaw = JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 2);

      // Bare packets without NativeRequestEnvelope rejected on all 4 opcodes
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET, makeRaw), "Result") == 1,
          "online bare 0x0459 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET, upgradeRaw), "Result") == 1,
          "online bare 0x8CA4 rejected");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM, insertRaw), "Result") == 1,
          "online bare 0xF1D8 rejected");
      Map<String, Object> bareCombine = dispatchReply(
          db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, combineRaw);
      check(intVal(bareCombine, "Result") == 1 && longVal(bareCombine, "StackCount") == 0L,
          "online bare 0xCC18 rejected");
      check(queryGold(db, 501) == 20_000L && countSocketRows(db) == 0,
          "online bare rejections leave gold and sockets untouched");

      // Blank account rejected even with valid NativeRequestEnvelope
      Session blankAccount = new Session("jewel-online-blank", channel, null);
      blankAccount.characterId(501);
      blankAccount.account("   ");
      blankAccount.villageEntry(true);
      blankAccount.combatPlayerHp(100.0);
      check(intVal(dispatchReply(db, blankAccount, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          wrapNativeEnvelope(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET, makeRaw, 1)), "Result") == 1,
          "online blank account rejected even with envelope");

      // Valid enveloped packets succeed end-to-end on online session
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          wrapNativeEnvelope(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET, makeRaw, 1)), "Result") == 0,
          "online enveloped 0x0459 succeeds");
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET, upgradeRaw, 2)), "Result") == 0,
          "online enveloped 0x8CA4 succeeds");
      Map<String, Object> envCombine = dispatchReply(db, online, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM, combineRaw, 3));
      check(intVal(envCombine, "Result") == 0 && "Jewel_Ruby_Lv2".equals(envCombine.get("OutputJewelId")),
          "online enveloped 0xCC18 succeeds");
      int lv2Slot = findSlot(db, 501, JEWEL_TAB, "Jewel_Ruby_Lv2");
      byte[] envInsert = wrapNativeEnvelope(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, lv2Slot), 4);
      check(intVal(dispatchReply(db, online, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM, envInsert), "Result") == 0,
          "online enveloped 0xF1D8 succeeds");

      P12WaveRouter.flushBatchEngine(db);
      JewelSocketService.ItemSocketState st =
          JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), 501, equipRow).orElseThrow();
      check("Shape_Circle_Lv2".equals(st.primarySocketShapeId()) && "Jewel_Ruby_Lv2".equals(st.primaryJewelId()),
          "online enveloped flow persisted upgraded shape and jewel");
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

      Session online = makeOnlineSession(601, "OnlineGuard", channel, true, 100.0);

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

  private static void verifySingleStackOverwriteAndStrictOccupiedUpgrade() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-strict-");
    Path dbPath = dir.resolve("strict.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 601, "StrictHero", 20_000L);
      long stackedEquip = insertItem(db, 601, EQUIP_TAB, 0, "Weapon_Test_01", 2, 0);
      long equipRow = insertItem(db, 601, EQUIP_TAB, 1, "Weapon_Test_01", 1, 0);
      insertItem(db, 601, MATERIAL_TAB, 0, "Mat_Drill_01", 4, 0);
      insertItem(db, 601, MATERIAL_TAB, 1, "Mat_Polish_01", 3, 0);
      insertItem(db, 601, JEWEL_TAB, 0, "Jewel_Ruby_Compat", 2, 0);
      insertItem(db, 601, JEWEL_TAB, 1, "Jewel_Ruby_Lv2", 2, 0);
      Session hero = makeSession(601, "StrictHero");

      // 1. Stacked equipment (stack_count == 2) rejected on make/upgrade/insert
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)), "Result") == 1,
          "stacked equipment rejected on 0x0459");
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1)), "Result") == 1,
          "stacked equipment rejected on 0x8CA4");
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0)), "Result") == 1,
          "stacked equipment rejected on 0xF1D8");
      check(queryGold(db, 601) == 20_000L && queryStack(db, 601, "Mat_Drill_01") == 4
          && stackedEquip > 0L && countSocketRows(db) == 0,
          "stacked equipment rejections leave state untouched");

      // 2. Open socket 0 on single-stack equip and insert Jewel_Ruby_Compat (compatible with both Lv1 & Lv2 shapes)
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 1, 0, MATERIAL_TAB, 0)), "Result") == 0,
          "single-stack primary socket open succeeds");
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 1, 0, JEWEL_TAB, 0)), "Result") == 0,
          "insert compatible Lv1 jewel succeeds");

      long goldBeforeGuards = queryGold(db, 601);
      int polishBefore = queryStack(db, 601, "Mat_Polish_01");
      int compatBefore = queryStack(db, 601, "Jewel_Ruby_Compat");

      // 3. Overwrite insert on occupied socket rejected without consuming jewel or gold
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 1, 0, JEWEL_TAB, 0)), "Result") == 1,
          "overwrite insert into occupied socket rejected");
      check(queryGold(db, 601) == goldBeforeGuards && queryStack(db, 601, "Jewel_Ruby_Compat") == compatBefore,
          "overwrite rejection rolls back gold and jewel");

      // 4. Strict fail-closed: upgrading occupied socket rejected even when jewel is compatible with target shape
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 1, 0, MATERIAL_TAB, 1)), "Result") == 1,
          "upgrade occupied socket strictly rejected even for compatible jewel");
      check(queryGold(db, 601) == goldBeforeGuards && queryStack(db, 601, "Mat_Polish_01") == polishBefore,
          "occupied upgrade rejection rolls back gold and polish material");

      P12WaveRouter.flushBatchEngine(db);
      JewelSocketService.ItemSocketState st =
          JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), 601, equipRow).orElseThrow();
      check("Shape_Circle_Lv1".equals(st.primarySocketShapeId()) && "Jewel_Ruby_Compat".equals(st.primaryJewelId()),
          "occupied socket shape and jewel preserved after strict rejections");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifyPermanentCombineUidAndTabCapacity() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-combine-guard-");
    Path dbPath = dir.resolve("combine.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE economy_auction_escrow(id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
        st.execute("INSERT INTO economy_auction_escrow(id, item_uid) VALUES (1, 9000000000)");
      }
      insertCharacter(db, 701, "Alchemist", 20_000L);
      long expiredRow = insertItemWithExpire(db, 701, JEWEL_TAB, 0, "Jewel_Ruby_Lv2", 1, "2020-01-01T00:00:00Z");
      long timedRow = insertItemWithExpire(db, 701, JEWEL_TAB, 1, "Jewel_Ruby_Lv2", 1, "2099-01-01T00:00:00Z");
      insertItem(db, 701, JEWEL_TAB, 2, "Jewel_Ruby_Lv1", 4, 0);
      insertItem(db, 701, MATERIAL_TAB, 0, "Mat_Catalyst_01", 2, 0);
      Session alch = makeSession(701, "Alchemist");

      // First combine must NOT merge into expired or timed rows; creates new permanent row with UID > escrow max
      Map<String, Object> r1 = dispatchReply(db, alch, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 2, MATERIAL_TAB, 0));
      check(intVal(r1, "Result") == 0, "first permanent combine succeeds");
      check(queryStackById(db, expiredRow) == 1 && queryStackById(db, timedRow) == 1,
          "expired and timed Jewel_Ruby_Lv2 rows untouched by permanent combine");
      check(countPermanentRows(db, 701, "Jewel_Ruby_Lv2") == 1,
          "permanent combine created 1 permanent Jewel_Ruby_Lv2 row");
      long permUid = queryPermanentUid(db, 701, "Jewel_Ruby_Lv2");
      check(permUid > 9_000_000_000L, "new jewel row allocated DB-unique UID above escrow max");

      // Second combine stacks onto the permanent row, still leaving expired/timed untouched
      Map<String, Object> r2 = dispatchReply(db, alch, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 2, MATERIAL_TAB, 0));
      check(intVal(r2, "Result") == 0, "second permanent combine stacks onto permanent row");
      check(queryStackById(db, expiredRow) == 1 && queryStackById(db, timedRow) == 1,
          "second combine still leaves expired and timed rows untouched");
      check(countPermanentRows(db, 701, "Jewel_Ruby_Lv2") == 1
          && queryPermanentStack(db, 701, "Jewel_Ruby_Lv2") == 2,
          "permanent Jewel_Ruby_Lv2 stacked to 2");

      // Tab capacity check via inventory_tab_map + InventoryCapacityDao (cap=2)
      Path capDbPath = dir.resolve("capacity.db");
      try (Database capDb = new Database(capDbPath.toString())) {
        seedStockTablesWithCapacity(capDb, JEWEL_TAB, 2);
        insertCharacterWithLevel(capDb, 702, "FullBag", 10_000L, 1);
        insertItemWithExpire(capDb, 702, JEWEL_TAB, 0, "Jewel_Ruby_Lv2", 1, "2020-01-01T00:00:00Z");
        insertItem(capDb, 702, JEWEL_TAB, 1, "Jewel_Ruby_Lv1", 4, 0);
        insertItem(capDb, 702, MATERIAL_TAB, 0, "Mat_Catalyst_01", 1, 0);
        Session fullBag = makeSession(702, "FullBag");

        Map<String, Object> fullReply = dispatchReply(capDb, fullBag,
            P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
            JewelSocketService.encodeCombineRequest(JEWEL_TAB, 1, MATERIAL_TAB, 0));
        check(intVal(fullReply, "Result") == 1 && longVal(fullReply, "StackCount") == 0L,
            "combine rejected when JEWEL_TAB reaches inventory_tab_map capacity");
        check(queryGold(capDb, 702) == 10_000L && queryStack(capDb, 702, "Jewel_Ruby_Lv1") == 4
            && queryStack(capDb, 702, "Mat_Catalyst_01") == 1,
            "capacity rejection rolls back gold, input jewel, and catalyst");
      }
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifyItemInfoEquipmentCatalogGuard() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-iteminfo-");
    Path dbPath = dir.resolve("iteminfo.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE ItemInfo("
                + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, "
                + "InventoryTab TEXT, EquipInfo_EquipPart TEXT)");
        st.execute("INSERT INTO ItemInfo VALUES (1, 'Weapon_Test_01', 'EQUIPMENT_TAB', 'WEAPON')");
        st.execute("INSERT INTO ItemInfo VALUES (2, 'Costume_Test_01', 'AVATAR_TAB', 'WEAPON')");
        st.execute("INSERT INTO ItemInfo VALUES (3, 'Potion_Test_01', 'CONSUME_TAB', '')");
        st.execute("INSERT INTO ItemInfo VALUES (4, 'NoPart_Test_01', 'EQUIPMENT_TAB', '')");
      }
      insertCharacter(db, 801, "CatalogHero", 20_000L);
      insertItem(db, 801, EQUIP_TAB, 0, "Costume_Test_01", 1, 0);
      insertItem(db, 801, EQUIP_TAB, 1, "Potion_Test_01", 1, 0);
      insertItem(db, 801, EQUIP_TAB, 2, "NoPart_Test_01", 1, 0);
      insertItem(db, 801, EQUIP_TAB, 3, "Weapon_Test_01", 1, 0);
      insertItem(db, 801, MATERIAL_TAB, 0, "Mat_Drill_01", 5, 0);
      Session hero = makeSession(801, "CatalogHero");

      // Non-equipment catalog entries rejected even though XML SocketRule permits them
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)), "Result") == 1,
          "AVATAR_TAB item rejected when ItemInfo exists");
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 1, 0, MATERIAL_TAB, 0)), "Result") == 1,
          "CONSUME_TAB item rejected when ItemInfo exists");
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 2, 0, MATERIAL_TAB, 0)), "Result") == 1,
          "empty EquipInfo_EquipPart item rejected when ItemInfo exists");
      check(queryGold(db, 801) == 20_000L && queryStack(db, 801, "Mat_Drill_01") == 5
          && countSocketRows(db) == 0,
          "non-equipment catalog rejections leave gold, drills, and sockets untouched");

      // Valid EQUIPMENT_TAB + non-empty EquipInfo_EquipPart item succeeds
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 3, 0, MATERIAL_TAB, 0)), "Result") == 0,
          "valid EQUIPMENT_TAB item succeeds when ItemInfo exists");
      check(queryGold(db, 801) == 19_000L && queryStack(db, 801, "Mat_Drill_01") == 4,
          "valid equipment deducted gold and drill");
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifyTimeLimitedJewelRejectedForCombineAndInsert() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-permanent-only-");
    Path dbPath = dir.resolve("permanent-only.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    try (Database db = new Database(dbPath.toString())) {
      seedStockTables(db);
      insertCharacter(db, 901, "TimedTester", 20_000L);
      long permEquipRow = insertItem(db, 901, EQUIP_TAB, 0, "Weapon_Test_01", 1, 0);
      long timedEquipRow = insertItemWithExpire(
          db, 901, EQUIP_TAB, 1, "Weapon_Test_01", 1, "2099-01-01T00:00:00Z");
      insertItem(db, 901, MATERIAL_TAB, 0, "Mat_Drill_01", 4, 0);
      insertItem(db, 901, MATERIAL_TAB, 1, "Mat_Catalyst_01", 2, 0);
      long timedMatRow = insertItemWithExpire(
          db, 901, MATERIAL_TAB, 2, "Mat_Catalyst_01", 2, "2099-01-01T00:00:00Z");
      long timedLv1Row = insertItemWithExpire(
          db, 901, JEWEL_TAB, 0, "Jewel_Ruby_Lv1", 4, "2099-01-01T00:00:00Z");
      insertItem(db, 901, JEWEL_TAB, 1, "Jewel_Ruby_Lv1", 2, 0);
      long timedCompatRow = insertItemWithExpire(
          db, 901, JEWEL_TAB, 2, "Jewel_Ruby_Compat", 2, "2099-01-01T00:00:00Z");
      insertItem(db, 901, JEWEL_TAB, 3, "Jewel_Ruby_Compat", 2, 0);
      Session hero = makeSession(901, "TimedTester");

      // 负例 1a：未过期限时源宝石调用 0xCC18 合成，必须返回 Result=1、零消耗、无永久产出
      Map<String, Object> timedJewelCombine = dispatchReply(
          db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 1));
      check(intVal(timedJewelCombine, "Result") == 1
              && "".equals(timedJewelCombine.get("OutputJewelId"))
              && longVal(timedJewelCombine, "StackCount") == 0L,
          "未过期限时源宝石走 0xCC18 必须返回 Result=1 且无产出");
      check(queryGold(db, 901) == 20_000L && queryStackById(db, timedLv1Row) == 4
              && queryStack(db, 901, "Mat_Catalyst_01") == 4
              && countPermanentRows(db, 901, "Jewel_Ruby_Lv2") == 0,
          "未过期限时源宝石合成被拒后金币/道具零消耗且无永久 Jewel_Ruby_Lv2");

      // 负例 1b：永久源宝石 + 未过期限时合成材料调用 0xCC18，必须返回 Result=1、零消耗、无永久产出
      Map<String, Object> timedMatCombine = dispatchReply(
          db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 1, MATERIAL_TAB, 2));
      check(intVal(timedMatCombine, "Result") == 1
              && "".equals(timedMatCombine.get("OutputJewelId"))
              && longVal(timedMatCombine, "StackCount") == 0L,
          "未过期限时合成材料走 0xCC18 必须返回 Result=1 且无产出");
      check(queryGold(db, 901) == 20_000L && queryStackById(db, timedMatRow) == 2
              && queryPermanentStack(db, 901, "Jewel_Ruby_Lv1") == 2
              && countPermanentRows(db, 901, "Jewel_Ruby_Lv2") == 0,
          "未过期限时合成材料被拒后金币/道具零消耗且无永久 Jewel_Ruby_Lv2");

      // 正例：永久源宝石 + 永久合成材料调用 0xCC18 仍正常成功
      Map<String, Object> permCombine = dispatchReply(
          db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          JewelSocketService.encodeCombineRequest(JEWEL_TAB, 1, MATERIAL_TAB, 1));
      check(intVal(permCombine, "Result") == 0
              && "Jewel_Ruby_Lv2".equals(permCombine.get("OutputJewelId"))
              && longVal(permCombine, "StackCount") == 1L
              && countPermanentRows(db, 901, "Jewel_Ruby_Lv2") == 1,
          "永久宝石与永久材料走 0xCC18 正常产出永久 Jewel_Ruby_Lv2");

      // 负例 2：先为装备开孔，再使用未过期限时宝石调用 0xF1D8 镶嵌，必须返回 Result=1 且孔位无写入
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0)), "Result") == 0,
          "永久装备主孔开孔成功");
      long goldBeforeInsert = queryGold(db, 901);
      JewelSocketService.ItemSocketState beforeInsert =
          JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), 901, permEquipRow).orElseThrow();

      Map<String, Object> timedInsert = dispatchReply(
          db, hero, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 2));
      check(intVal(timedInsert, "Result") == 1, "未过期限时宝石走 0xF1D8 必须返回 Result=1");
      check(queryGold(db, 901) == goldBeforeInsert && queryStackById(db, timedCompatRow) == 2,
          "未过期限时宝石镶嵌被拒后金币与限时宝石零消耗");
      JewelSocketService.ItemSocketState afterTimedInsert =
          JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), 901, permEquipRow).orElseThrow();
      check("".equals(afterTimedInsert.primaryJewelId())
              && afterTimedInsert.updatedAt() == beforeInsert.updatedAt(),
          "未过期限时宝石镶嵌被拒后 p12_item_jewel_sockets 无写入");

      // 正例：未过期限时装备开孔并镶嵌永久宝石仍正常放行（不误伤限时体验装备）
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          JewelSocketService.encodeSocketRequest(EQUIP_TAB, 1, 0, MATERIAL_TAB, 0)), "Result") == 0,
          "未过期限时装备开孔成功");
      check(intVal(dispatchReply(db, hero, P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          JewelSocketService.encodeInsertRequest(EQUIP_TAB, 1, 0, JEWEL_TAB, 3)), "Result") == 0,
          "未过期限时装备镶嵌永久宝石成功");
      JewelSocketService.ItemSocketState timedEquipState =
          JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), 901, timedEquipRow).orElseThrow();
      check("Jewel_Ruby_Compat".equals(timedEquipState.primaryJewelId()),
          "未过期限时装备的永久宝石镶嵌状态已持久化");
      P12WaveRouter.shutdownBatchEngine(db);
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
          <SocketRule EquipmentItemId="Costume_Test_01" SocketIndex="0" InitialShapeId="Shape_Circle_Lv1"
                      MaterialItemId="Mat_Drill_01" MaterialCount="1" GoldCost="1000"/>
          <SocketRule EquipmentItemId="Potion_Test_01" SocketIndex="0" InitialShapeId="Shape_Circle_Lv1"
                      MaterialItemId="Mat_Drill_01" MaterialCount="1" GoldCost="1000"/>
          <SocketRule EquipmentItemId="NoPart_Test_01" SocketIndex="0" InitialShapeId="Shape_Circle_Lv1"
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
          <Jewel JewelId="Jewel_Ruby_Compat" CompatibleShapes="Shape_Circle_Lv1,Shape_Circle_Lv2"
                 CompatibleEquipIds="Weapon_Test_01" InsertGoldCost="200"/>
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

  private static byte[] encodeCompactSocketRequest(int equipTab, int equipSlot, int socketIndex) {
    return new PacketWriter().u32(equipTab).u32(equipSlot).u32(socketIndex).toByteArray();
  }

  private static byte[] encodeCompactCombineRequest(int jewelTab, int jewelSlot) {
    return new PacketWriter().u32(jewelTab).u32(jewelSlot).toByteArray();
  }

  private static byte[] tamperLastByte(byte[] enveloped) {
    byte[] copy = Arrays.copyOf(enveloped, enveloped.length);
    copy[copy.length - 1] ^= 0x01;
    return copy;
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

  private static long insertItemWithExpire(
      Database db, int charId, int tab, int slot, String itemId, int stack, String expireTime)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, "
                + "item_serial_hi, item_id, item_row_id, stack_count, equipped, tab, expire_time) "
                + "VALUES (?, ?, ?, ?, 0, ?, 0, ?, 0, ?, ?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, 21346 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, charId * 1000L + tab * 100L + slot + 1);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, tab);
      ps.setString(8, expireTime);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static void seedStockTablesWithCapacity(Database db, int tabValue, int slotSize)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
              + "level INTEGER NOT NULL DEFAULT 1, gold INTEGER NOT NULL, "
              + "dia INTEGER NOT NULL, updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
              + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
              + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
              + "tab INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
      st.execute(
          "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES (" + tabValue + ", 'JEWEL_TAB', 'ROLE')");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES (1, " + slotSize + ", 0, 'GeneralInfo_CN.xml')");
    }
  }

  private static void insertCharacterWithLevel(Database db, int id, String name, long gold, int level)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_character(id, name, account_id, level, gold, dia) VALUES (?, ?, ?, ?, ?, 0)")) {
      ps.setInt(1, id);
      ps.setString(2, name);
      ps.setInt(3, id);
      ps.setInt(4, level);
      ps.setLong(5, gold);
      ps.executeUpdate();
    }
  }

  private static int queryStackById(Database db, long rowId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countPermanentRows(Database db, int charId, String itemId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM character_inventory "
                + "WHERE character_id = ? AND item_id = ? AND COALESCE(expire_time, '') = ''")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryPermanentStack(Database db, int charId, String itemId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                + "WHERE character_id = ? AND item_id = ? AND COALESCE(expire_time, '') = ''")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryPermanentUid(Database db, int charId, String itemId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT ((COALESCE(item_serial_hi, 0) << 32) | (item_serial & 4294967295)) "
                + "FROM character_inventory "
                + "WHERE character_id = ? AND item_id = ? AND COALESCE(expire_time, '') = '' LIMIT 1")) {
      ps.setInt(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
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
            + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, ItemLevel INTEGER, EquipInfo_EquipPart TEXT, "
            + "src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_MaxDurability TEXT)");
        st.execute("INSERT INTO ItemInfo(row_id, Id, InventoryTab, ItemLevel, EquipInfo_EquipPart) "
            + "VALUES (1, 'Weapon_Test_01', 'EQUIPMENT_TAB', 60, 'WEAPON')");
        st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
        st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
        st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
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
      online.playerSerial(501);
      online.account("SyncHero");
      online.villageEntry(true);
      online.combatPlayerHp(100.0);
      ctx.sessions().claimAccountOwnership(online);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. 0x0459 partial deduction (3 -> 2) via P12WaveRouter.tryHandle emits 60812 for material + target equip
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          wrapNativeEnvelope(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0), 1))),
          "0x0459 partial tryHandle succeeds");
      List<Packet> makePartial = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(makePartial.size() == 2, "0x0459 partial emits 2 60812 frames (material + target equip)");
      assertSlotSync60812(makePartial.get(0), MATERIAL_TAB, 0, 2);
      assertSlotSync60812(makePartial.get(1), EQUIP_TAB, 0, 1);

      // 2. 0x0459 full depletion (2 -> deleted) emits 60812 for empty material slot + target equip
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          wrapNativeEnvelope(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 1, MATERIAL_TAB, 0), 2))),
          "0x0459 full depletion tryHandle succeeds");
      List<Packet> makeEmpty = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(makeEmpty.size() == 2, "0x0459 depletion emits 2 60812 frames (material + target equip)");
      assertSlotSync60812(makeEmpty.get(0), MATERIAL_TAB, 0, 0);
      assertSlotSync60812(makeEmpty.get(1), EQUIP_TAB, 0, 1);

      // 3. 0x8CA4 upgrade socket (1 -> deleted) emits 60812 for empty material slot + target equip
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1), 3))),
          "0x8CA4 tryHandle succeeds");
      List<Packet> upFrames = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(upFrames.size() == 2, "0x8CA4 emits 2 60812 frames (material + target equip)");
      assertSlotSync60812(upFrames.get(0), MATERIAL_TAB, 1, 0);
      assertSlotSync60812(upFrames.get(1), EQUIP_TAB, 0, 1);

      // 4. 0xCC18 combine into new free slot (JEWEL_TAB, 1)
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
          wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
              JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 2), 4))),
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
          wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
              JewelSocketService.encodeCombineRequest(JEWEL_TAB, 0, MATERIAL_TAB, 2), 5))),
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
          wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_ITEM,
              JewelSocketService.encodeCombineRequest(JEWEL_TAB, 3, JEWEL_TAB, 3), 6)), sameSlotOverrides);
      check(Integer.valueOf(0).equals(sameSlotOverrides.get("Result")), "same-slot combine succeeds");
      check(List.of(
          new InventorySlotSync(JEWEL_TAB, 3, 0),
          new InventorySlotSync(JEWEL_TAB, 1, 1))
          .equals(sameSlotOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
          "same-slot combine deduplicates consumed slot and includes granted slot");

      // 7. 0xF1D8 insert jewel (3 -> 2) syncs jewel slot + unequipped target equipment slot
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          wrapNativeEnvelope(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
              JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 1), 7))),
          "0xF1D8 insert tryHandle succeeds");
      List<Packet> insFrames = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(insFrames.size() == 2, "0xF1D8 emits 2 60812 frames (jewel slot + target equip)");
      assertSlotSync60812(insFrames.get(0), JEWEL_TAB, 1, 2);
      assertSlotSync60812(insFrames.get(1), EQUIP_TAB, 0, 1);

      // 8. Failure rollback emits no STOCK_INVENTORY_SYNC_KEY / STOCK_EQUIP_STATUS_REFRESH_KEY and zero 60812 frames
      Map<String, Object> failOverrides = new LinkedHashMap<>();
      JewelSocketService.makeJewelSocket(dao, 501, online, new Packet(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          wrapNativeEnvelope(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0), 8)), failOverrides);
      check(Integer.valueOf(1).equals(failOverrides.get("Result")), "failed 0x0459 returns Result=1");
      check(!failOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "failed 0x0459 omits STOCK_INVENTORY_SYNC_KEY");
      check(!failOverrides.containsKey(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY),
          "failed 0x0459 omits STOCK_EQUIP_STATUS_REFRESH_KEY");
      drainPackets(channel);
      P12WaveRouter.tryHandle(ctx, online, new Packet(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          wrapNativeEnvelope(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0), 9)));
      check(drainPackets(channel).stream().noneMatch(p -> p.opcode() == 60812),
          "failed 0x0459 emits zero 60812 frames");
    } finally {
      channel.finishAndReleaseAll();
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void verifyEquippedTargetStatusRefresh() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-jewel-equip-refresh-");
    Path dbPath = dir.resolve("equip-refresh.db");
    Path xmlRoot = writeXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlRoot));
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbPath.toString());
        GameContext ctx = openGameContext(dbPath, db)) {
      seedStockTables(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TABLE game_character");
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, slot_index INTEGER NOT NULL DEFAULT 0, "
            + "name TEXT DEFAULT 'EquipHero', class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60, "
            + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
            + "part_head INTEGER DEFAULT 0, part_upper INTEGER DEFAULT 0, part_lower INTEGER DEFAULT 0, "
            + "part_hand INTEGER DEFAULT 0, part_foot INTEGER DEFAULT 0, part_face INTEGER DEFAULT 0, part_eye INTEGER DEFAULT 0, "
            + "color_head INTEGER DEFAULT 0, color_upper INTEGER DEFAULT 0, color_lower INTEGER DEFAULT 0, "
            + "color_hand INTEGER DEFAULT 0, color_foot INTEGER DEFAULT 0, color_face INTEGER DEFAULT 0, color_eye INTEGER DEFAULT 0, "
            + "updated_at TEXT)");
        st.execute("ALTER TABLE character_inventory ADD COLUMN enhance_level INTEGER NOT NULL DEFAULT 0");
        st.execute("ALTER TABLE character_inventory ADD COLUMN option_choice TEXT");
        st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, ItemLevel INTEGER, EquipInfo_EquipPart TEXT, "
            + "EquipInfo_BaseStatusId TEXT, src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, "
            + "EquipInfo_MaxDurability TEXT)");
        st.execute("INSERT INTO ItemInfo(row_id, Id, InventoryTab, ItemLevel, EquipInfo_EquipPart) "
            + "VALUES (20, 'Weapon_Test_01', 'EQUIPMENT_TAB', 60, 'WEAPON')");
        st.execute("CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT, item_level INTEGER, grade TEXT, "
            + "attack_power REAL, src_file TEXT)");
        st.execute("INSERT INTO item_detail(equip_id, item_def_id, item_level, grade, attack_power, src_file) "
            + "VALUES (20, 'Weapon_Test_01', 60, 'MIDDLE', 120.0, 'Item.xml')");
        st.execute("CREATE TABLE IF NOT EXISTS character_equipment("
            + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL, "
            + "instance_id INTEGER, source TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP, "
            + "PRIMARY KEY(character_id, slot))");
        st.execute("CREATE TABLE IF NOT EXISTS weapon_display_config("
            + "equip_id INTEGER PRIMARY KEY, panel_attack_power REAL)");
        st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData("
            + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
        st.execute("INSERT INTO DefaultStatusData(row_id, Key, StatusType, Range) "
            + "VALUES (1, 'AttackPower', 'Float', ''), (2, 'MaxHp', 'Float', ''), (3, 'AttackSpeed', 'Float', '')");
        st.execute("CREATE TABLE IF NOT EXISTS ClassInfo("
            + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, BaseStatusId TEXT DEFAULT 'STR')");
        st.execute("INSERT OR IGNORE INTO ClassInfo(row_id, ClassType, Id, BaseStatusId) "
            + "VALUES (1, '1', 'WARRIOR', 'STR')");
        st.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default("
            + "class_id TEXT, status_key TEXT, status_type TEXT, value TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status("
            + "status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule("
            + "level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS vip_scene_step_enum(tier TEXT PRIMARY KEY, wire_value INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS account_vip("
            + "account_id INTEGER, membership_expire INTEGER, vip_point INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
            + "character_id INTEGER, status_key TEXT, value INTEGER)");
        st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT PRIMARY KEY, value TEXT)");
        st.execute("INSERT INTO stage_combat_power_setting(key, value) VALUES "
            + "('attack_factor', '1.0'), ('critical_BaseProbability', '0.05'), "
            + "('critical_DeltaPerValueDiff', '0.01'), ('critical_Max', '1.0'), ('critical_Min', '0.0'), "
            + "('percent', '100.0'), ('primary_linear', '1.0'), ('primary_step', '10.0'), ('primary_step_bonus', '0.0')");
        st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
            + "level INTEGER, required_rating REAL)");
        st.execute("INSERT INTO stage_combat_power_critical_requirement(level, required_rating) VALUES (60, 100.0)");
        st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status(level INTEGER, status_key TEXT, factor REAL)");
        st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level(level INTEGER, attack_power REAL)");
        st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL)");
      }
      insertCharacter(db, 502, "EquipHero", 50_000L);
      long equipRowId = insertItem(db, 502, EQUIP_TAB, 0, "Weapon_Test_01", 1, 1);
      insertItem(db, 502, MATERIAL_TAB, 0, "Mat_Drill_01", 2, 0);
      insertItem(db, 502, MATERIAL_TAB, 1, "Mat_Polish_01", 2, 0);
      insertItem(db, 502, JEWEL_TAB, 0, "Jewel_Ruby_Lv2", 2, 0);
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "INSERT INTO character_equipment(character_id, slot, equip_id, instance_id, source) "
                  + "VALUES (502, 'MAIN_WEAPON', 20, ?, 'TEST')")) {
        ps.setLong(1, equipRowId);
        ps.executeUpdate();
      }
      Session online = new Session("jewel-equip-502", channel, Stage.GAME);
      online.characterId(502);
      online.playerSerial(502);
      online.account("EquipHero");
      online.villageEntry(true);
      online.combatPlayerHp(100.0);
      ctx.sessions().claimAccountOwnership(online);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      // 1. 0x0459 on equipped weapon sets STOCK_EQUIP_STATUS_REFRESH_KEY and omits weapon from STOCK_INVENTORY_SYNC_KEY
      Map<String, Object> makeOverrides = new LinkedHashMap<>();
      JewelSocketService.makeJewelSocket(dao, 502, online, new Packet(
          P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
          wrapNativeEnvelope(P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0), 1)), makeOverrides);
      check(Integer.valueOf(0).equals(makeOverrides.get("Result")), "equipped 0x0459 succeeds");
      check(Long.valueOf(equipRowId).equals(makeOverrides.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
          "equipped 0x0459 sets STOCK_EQUIP_STATUS_REFRESH_KEY");
      check(List.of(new InventorySlotSync(MATERIAL_TAB, 0, 0))
          .equals(makeOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
          "equipped 0x0459 only puts material slot in STOCK_INVENTORY_SYNC_KEY");
      drainPackets(channel);
      P12StockSyncSender.PostCommitSync postSync1 = new P12StockSyncSender.PostCommitSync();
      postSync1.collect(makeOverrides);
      postSync1.flush(ctx, online);
      List<Packet> frames1 = drainPackets(channel);
      check(frames1.stream().filter(p -> p.opcode() == 19427).count() == 1L,
          "equipped 0x0459 flush emits 19427 EquipmentSync.delta");
      check(frames1.stream().filter(p -> p.opcode() == 8730).count() == 1L,
          "equipped 0x0459 flush emits 8730 ActorEquipmentStatusSync");
      check(frames1.stream().filter(p -> p.opcode() == 60812).count() == 1L,
          "equipped 0x0459 flush emits only 1 60812 frame (material slot)");

      // 2. 0x8CA4 upgrade socket on equipped weapon
      Map<String, Object> upOverrides = new LinkedHashMap<>();
      JewelSocketService.upgradeJewelSocket(dao, 502, online, new Packet(
          P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
          wrapNativeEnvelope(P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
              JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1), 2)), upOverrides);
      check(Integer.valueOf(0).equals(upOverrides.get("Result")), "equipped 0x8CA4 succeeds");
      check(Long.valueOf(equipRowId).equals(upOverrides.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
          "equipped 0x8CA4 sets STOCK_EQUIP_STATUS_REFRESH_KEY");
      check(List.of(new InventorySlotSync(MATERIAL_TAB, 1, 0))
          .equals(upOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
          "equipped 0x8CA4 only puts material slot in STOCK_INVENTORY_SYNC_KEY");
      online.actorStatusPublishedRevision(null);
      drainPackets(channel);
      P12StockSyncSender.PostCommitSync postSync2 = new P12StockSyncSender.PostCommitSync();
      postSync2.collect(upOverrides);
      postSync2.flush(ctx, online);
      List<Packet> frames2 = drainPackets(channel);
      check(frames2.stream().filter(p -> p.opcode() == 19427).count() == 1L,
          "equipped 0x8CA4 flush emits 19427 EquipmentSync.delta");
      check(frames2.stream().filter(p -> p.opcode() == 8730).count() == 1L,
          "equipped 0x8CA4 flush emits 8730 ActorEquipmentStatusSync");
      check(frames2.stream().filter(p -> p.opcode() == 60812).count() == 1L,
          "equipped 0x8CA4 flush emits only 1 60812 frame (material slot)");

      // 3. 0xF1D8 insert jewel on equipped weapon
      Map<String, Object> insOverrides = new LinkedHashMap<>();
      JewelSocketService.insertJewelItem(dao, 502, online, new Packet(
          P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
          wrapNativeEnvelope(P12InventoryTransformService.OP_INSERT_JEWEL_ITEM,
              JewelSocketService.encodeInsertRequest(EQUIP_TAB, 0, 0, JEWEL_TAB, 0), 3)), insOverrides);
      check(Integer.valueOf(0).equals(insOverrides.get("Result")), "equipped 0xF1D8 succeeds");
      check(Long.valueOf(equipRowId).equals(insOverrides.get(P12StockSaveBridge.STOCK_EQUIP_STATUS_REFRESH_KEY)),
          "equipped 0xF1D8 sets STOCK_EQUIP_STATUS_REFRESH_KEY");
      check(List.of(new InventorySlotSync(JEWEL_TAB, 0, 0))
          .equals(insOverrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
          "equipped 0xF1D8 only puts jewel slot in STOCK_INVENTORY_SYNC_KEY");
      online.actorStatusPublishedRevision(null);
      drainPackets(channel);
      P12StockSyncSender.PostCommitSync postSync3 = new P12StockSyncSender.PostCommitSync();
      postSync3.collect(insOverrides);
      postSync3.flush(ctx, online);
      List<Packet> frames3 = drainPackets(channel);
      check(frames3.stream().filter(p -> p.opcode() == 19427).count() == 1L,
          "equipped 0xF1D8 flush emits 19427 EquipmentSync.delta");
      check(frames3.stream().filter(p -> p.opcode() == 8730).count() == 1L,
          "equipped 0xF1D8 flush emits 8730 ActorEquipmentStatusSync");
      check(frames3.stream().filter(p -> p.opcode() == 60812).count() == 1L,
          "equipped 0xF1D8 flush emits only 1 60812 frame (jewel slot)");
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
    String prevResource = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    if (prevResource == null && Files.isDirectory(Path.of("../resource-minimal"))) {
      System.setProperty("jfzr.resource.root", Path.of("../resource-minimal").toAbsolutePath().normalize().toString());
    }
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
      if (prevResource == null) {
        System.clearProperty("jfzr.resource.root");
      } else {
        System.setProperty("jfzr.resource.root", prevResource);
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
