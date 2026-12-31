/* 【模块职责】固化 L067 C11 交易双边同步与 DiaToGive 实弹回归及边界模糊测试。
 * 【上游入口与下游输出】直接调用 P12SocialService.delegateLiveTrade、TradeTransactionService 与 L067_TradeBilateralSyncGuard 验证线协议与落库一致性。
 * 【线程模型与不变量】使用临时隔离 SQLite 文件；断言 SecondConfirm 四字段、双边背包/钱包同步及断线取消推送 100% 完整。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py，再以 server.jar 与 app/lib 编译运行本类。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L067_TradeBilateralSyncGuard;
import org.jfzr.redteam.guards.L067_TradeBilateralSyncGuard.BilateralSyncPlan;
import org.jfzr.redteam.guards.L067_TradeBilateralSyncGuard.PeerPushCommand;
import org.jfzr.redteam.guards.L067_TradeBilateralSyncGuard.TradeOp;

public final class TradeEscrowTamperFuzzTest_PR1127 {
  private TradeEscrowTamperFuzzTest_PR1127() {}

  private record CapturedPush(int characterId, int opcode, byte[] payload) {}

  public static void main(String[] args) throws Exception {
    runC11LiveSecondConfirmSyncAndDiaToGive();
    runAllEightOperationsBilateralSyncMatrix();
    runDisconnectAndCancelMidTradeSync();
    runSecondConfirmSchemaFuzzValidation();
    System.out.println("L067 TradeEscrowTamperFuzzTest: ALL CHECKS PASSED");
  }

  private static void runC11LiveSecondConfirmSyncAndDiaToGive() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-c11-");
    try (Database db = openFixtureDb(dir.resolve("c11.db"))) {
      var svc = new TradeTransactionService(db);
      var dao = new P12WaveStateDao(db);
      var session = svc.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();

      // Alice puts equipment item (tab=0, slot=0, qty=1) and 50 Dia.
      byte[] putItemBody = new PacketWriter().u32(0).u32(0).u32(0).u32(1).toByteArray();
      var putItemOverrides = sendLive(dao, 1, "Alice", P12SocialService.OP_TRADE_PUT_ITEM, putItemBody);
      BilateralSyncPlan putItemPlan =
          L067_TradeBilateralSyncGuard.planPutItem(1L, 2L, 0, 0, 1, 1001L);
      L067_TradeBilateralSyncGuard.applyToOverrides(putItemPlan, putItemOverrides);
      check(Boolean.TRUE.equals(putItemOverrides.get(L067_TradeBilateralSyncGuard.TRADE_INVENTORY_SYNC_FLAG_KEY)),
          "PutItem must enforce actor inventory sync");
      check(putItemPlan.peerPushes().get(0).peerSync().needInventorySync(),
          "PutItem must enforce peer inventory sync");

      byte[] putGoldBody = new PacketWriter().u32(0).u32(50).toByteArray();
      var putGoldOverrides = sendLive(dao, 1, "Alice", P12SocialService.OP_TRADE_PUT_GOLD, putGoldBody);
      BilateralSyncPlan putGoldPlan = L067_TradeBilateralSyncGuard.planPutGold(1L, 2L, 0L, 50L);
      L067_TradeBilateralSyncGuard.applyToOverrides(putGoldPlan, putGoldOverrides);
      check(Boolean.TRUE.equals(putGoldOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "PutGold must enforce actor gold sync");
      check(putGoldPlan.peerPushes().get(0).peerSync().needGoldSync(),
          "PutGold must enforce peer gold sync");

      // Advance cooldown and execute FirstConfirm (Alice) + SecondConfirm (Bob).
      execute(db, "UPDATE trade_sessions SET offer_updated_ms = offer_updated_ms - 5000 WHERE trade_id='"
          + tradeId + "'");
      int v1 = svc.getSession(tradeId).version();
      var firstRes = sendLive(dao, 1, "Alice", P12SocialService.OP_TRADE_FIRST_CONFIRM,
          new PacketWriter().u32(v1).toByteArray());
      check("Alice".equals(firstRes.get("Confirmer")), "Alice firstConfirm accepted");

      int v2 = svc.getSession(tradeId).version();
      var secondOverrides = sendLive(dao, 2, "Bob", P12SocialService.OP_TRADE_SECOND_CONFIRM,
          new PacketWriter().u32(v2).toByteArray());
      check(Integer.valueOf(0).equals(secondOverrides.get("Result")), "Live SecondConfirm settled");

      // Confirm actual DB settlement: 50 Dia with 5% fee => diaFee=2, diaToGive=48.
      long aliceDiaAfter = scalar(db, "SELECT dia FROM game_character WHERE id=1");
      long bobDiaAfter = scalar(db, "SELECT dia FROM game_character WHERE id=2");
      long itemOwnerAfter = scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001");
      check(aliceDiaAfter == 950L && bobDiaAfter == 1048L,
          "Expected Alice=950 Dia and Bob=1048 Dia, got " + aliceDiaAfter + "/" + bobDiaAfter);
      check(itemOwnerAfter == 2L, "Equipment item 1001 must transfer to Bob");

      // Apply L067_TradeBilateralSyncGuard to SecondConfirm response & peer push.
      long diaFee = ((Number) secondOverrides.get("DiaFee")).longValue();
      long peerId = L067_TradeBilateralSyncGuard.resolvePeerCharacterId(session, 2L);
      BilateralSyncPlan secondPlan =
          L067_TradeBilateralSyncGuard.planSecondConfirm(2L, peerId, "Bob", 50L, diaFee);
      L067_TradeBilateralSyncGuard.applyToOverrides(secondPlan, secondOverrides);

      boolean hasDiaToGive = secondOverrides.containsKey("DiaToGive")
          && ((Number) secondOverrides.get("DiaToGive")).longValue() == 48L;
      boolean hasInvSync = Boolean.TRUE.equals(
          secondOverrides.get(L067_TradeBilateralSyncGuard.TRADE_INVENTORY_SYNC_FLAG_KEY))
          && secondPlan.actorSync().needInventorySync()
          && secondPlan.peerPushes().get(0).peerSync().needInventorySync();

      check(hasDiaToGive, "C11 assertion failed: hasDiaToGive must be true (expected 48)");
      check(hasInvSync, "C11 assertion failed: hasInvSync must be true for both parties");
      check(L067_TradeBilateralSyncGuard.hasRequiredSecondConfirmFields(secondOverrides),
          "SecondConfirm must contain Confirmer, Result, DiaToGive, DiaFee");
      check(Boolean.TRUE.equals(secondOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "SecondConfirm must set gold sync");

      // Dispatch peer push and verify wire round-trip decode matches p12_s2c_catalog.tsv:903.
      List<CapturedPush> captured = new ArrayList<>();
      int pushed = L067_TradeBilateralSyncGuard.dispatchPeerPushes(secondPlan, new P12SocialService.SocialPacketPusher() {
        @Override
        public void pushToCharacter(int characterId, int opcode, byte[] payload) {
          captured.add(new CapturedPush(characterId, opcode, payload));
        }

        @Override
        public void pushToAccount(long accountId, int opcode, byte[] payload) {}
      });
      check(pushed == 1 && captured.size() == 1, "SecondConfirm must push 1 S2C frame to peer");
      CapturedPush frame = captured.get(0);
      check(frame.characterId() == 1 && frame.opcode() == L067_TradeBilateralSyncGuard.S2C_TRADE_SECOND_CONFIRM,
          "Peer push must target Alice with S2C_TRADE_SECOND_CONFIRM");
      Map<String, Object> decoded = P12BinaryWireCodec.decodeS2c(frame.opcode(), frame.payload());
      check("Bob".equals(decoded.get("Confirmer"))
          && ((Number) decoded.get("Result")).intValue() == 0
          && ((Number) decoded.get("DiaToGive")).longValue() == 48L
          && ((Number) decoded.get("DiaFee")).longValue() == 2L,
          "Wire-decoded peer SecondConfirm mismatch: " + decoded);
    }
  }

  private static void runAllEightOperationsBilateralSyncMatrix() {
    check(TradeOp.fromC2sOpcode(P12SocialService.OP_TRADE_BEGIN) == TradeOp.BEGIN, "BEGIN opcode map");
    check(TradeOp.fromC2sOpcode(P12SocialService.OP_TRADE_ANSWER) == TradeOp.ANSWER, "ANSWER opcode map");
    check(TradeOp.fromC2sOpcode(P12SocialService.OP_TRADE_PUT_ITEM) == TradeOp.PUT_ITEM, "PUT_ITEM opcode map");
    check(TradeOp.fromC2sOpcode(P12SocialService.OP_TRADE_PUT_GOLD) == TradeOp.PUT_GOLD, "PUT_GOLD opcode map");
    check(TradeOp.fromC2sOpcode(P12SocialService.OP_TRADE_FIRST_CONFIRM) == TradeOp.FIRST_CONFIRM, "FIRST_CONFIRM map");
    check(TradeOp.fromC2sOpcode(P12SocialService.OP_TRADE_SECOND_CONFIRM) == TradeOp.SECOND_CONFIRM, "SECOND_CONFIRM map");
    check(TradeOp.fromC2sOpcode(P12SocialService.OP_TRADE_CANCEL) == TradeOp.CANCEL, "CANCEL opcode map");

    BilateralSyncPlan begin = L067_TradeBilateralSyncGuard.planBegin(1L, 2L, "Alice", "Bob");
    assertPeer(begin, 2L, L067_TradeBilateralSyncGuard.S2C_TRADE_BEGIN, false, false);
    check("Alice".equals(begin.actorOverrides().get("Requester"))
        && "Bob".equals(begin.actorOverrides().get("Target")), "Begin fields");
    check(P12BinaryWireCodec.encodeS2c(L067_TradeBilateralSyncGuard.S2C_TRADE_BEGIN, begin.actorOverrides()).body().length > 0,
        "Begin S2C wire encode");

    BilateralSyncPlan answerOk = L067_TradeBilateralSyncGuard.planAnswer(2L, 1L, "Bob", true);
    assertPeer(answerOk, 1L, L067_TradeBilateralSyncGuard.S2C_TRADE_BEGIN_RESULT, false, false);
    check(Integer.valueOf(0).equals(answerOk.actorOverrides().get("Result")), "Answer accept result");

    BilateralSyncPlan answerReject = L067_TradeBilateralSyncGuard.planAnswer(2L, 1L, "Bob", false);
    assertPeer(answerReject, 1L, L067_TradeBilateralSyncGuard.S2C_TRADE_CANCEL, true, true);
    check(Integer.valueOf(1).equals(answerReject.actorOverrides().get("Result")), "Answer reject result");

    BilateralSyncPlan putItem = L067_TradeBilateralSyncGuard.planPutItem(1L, 2L, 0, 3, 1, 9001L);
    assertPeer(putItem, 2L, L067_TradeBilateralSyncGuard.S2C_TRADE_PUT_ITEM, true, false);
    check(putItem.actorSync().needInventorySync() && !putItem.actorSync().needGoldSync(), "PutItem actor sync");

    BilateralSyncPlan putGold = L067_TradeBilateralSyncGuard.planPutGold(1L, 2L, 1200L, 50L);
    assertPeer(putGold, 2L, L067_TradeBilateralSyncGuard.S2C_TRADE_PUT_GOLD, false, true);
    check(!putGold.actorSync().needInventorySync() && putGold.actorSync().needGoldSync(), "PutGold actor sync");
    Map<String, Object> decodedGold = P12BinaryWireCodec.decodeS2c(
        L067_TradeBilateralSyncGuard.S2C_TRADE_PUT_GOLD,
        P12BinaryWireCodec.encodeS2c(L067_TradeBilateralSyncGuard.S2C_TRADE_PUT_GOLD, putGold.actorOverrides()).body());
    check(((Number) decodedGold.get("Gold")).intValue() == 1200
        && ((Number) decodedGold.get("Dia")).intValue() == 50, "PutGold S2C round-trip");

    BilateralSyncPlan firstConfirm = L067_TradeBilateralSyncGuard.planFirstConfirm(1L, 2L, "Alice");
    assertPeer(firstConfirm, 2L, L067_TradeBilateralSyncGuard.S2C_TRADE_FIRST_CONFIRM, false, false);
    check("Alice".equals(firstConfirm.actorOverrides().get("Confirmer")), "FirstConfirm confirmer");

    BilateralSyncPlan secondConfirm = L067_TradeBilateralSyncGuard.planSecondConfirm(2L, 1L, "Bob", 200L, 10L);
    assertPeer(secondConfirm, 1L, L067_TradeBilateralSyncGuard.S2C_TRADE_SECOND_CONFIRM, true, true);
    check(secondConfirm.actorSync().needInventorySync() && secondConfirm.actorSync().needGoldSync(),
        "SecondConfirm actor sync");
    check(Long.valueOf(190L).equals(secondConfirm.actorOverrides().get("DiaToGive")), "DiaToGive=190");

    BilateralSyncPlan cancel = L067_TradeBilateralSyncGuard.planCancel(1L, 2L);
    assertPeer(cancel, 2L, L067_TradeBilateralSyncGuard.S2C_TRADE_CANCEL, true, true);
    check(cancel.actorSync().needInventorySync() && cancel.actorSync().needGoldSync(), "Cancel actor sync");

    BilateralSyncPlan disconnect = L067_TradeBilateralSyncGuard.planDisconnect(1L, 2L);
    assertPeer(disconnect, 2L, L067_TradeBilateralSyncGuard.S2C_TRADE_CANCEL, true, true);
    check(disconnect.actorSync().needInventorySync() && disconnect.actorSync().needGoldSync(), "Disconnect sync");

    // When peer is unknown (<= 0), no peer push should be emitted.
    BilateralSyncPlan noPeer = L067_TradeBilateralSyncGuard.planBegin(1L, 0L, "Alice", "Bob");
    check(!noPeer.hasPeerPush(), "Zero peerCharacterId must not produce a peer push");
  }

  private static void runDisconnectAndCancelMidTradeSync() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-dc-");
    try (Database db = openFixtureDb(dir.resolve("dc.db"))) {
      var svc = new TradeTransactionService(db);
      var session = svc.beginOpenTrade(1L, 2L, "Bob");
      svc.putItem(1L, session.tradeId(), 0, 0, 1, 1001L);
      svc.putCurrencyOffer(2L, session.tradeId(), 300L, 0L);

      long peerId = L067_TradeBilateralSyncGuard.resolvePeerCharacterId(session, 1L);
      check(peerId == 2L, "Peer of initiator 1 must resolve to 2");

      P12SocialService.onCharacterDisconnect(db, 1L);
      check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 1L,
          "Disconnect rollback must return escrowed item to Alice");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5000L,
          "Disconnect rollback must return escrowed gold to Bob");

      BilateralSyncPlan dcPlan = L067_TradeBilateralSyncGuard.planDisconnect(1L, peerId);
      List<CapturedPush> pushes = new ArrayList<>();
      int count = L067_TradeBilateralSyncGuard.dispatchPeerPushes(dcPlan, new P12SocialService.SocialPacketPusher() {
        @Override
        public void pushToCharacter(int characterId, int opcode, byte[] payload) {
          pushes.add(new CapturedPush(characterId, opcode, payload));
        }

        @Override
        public void pushToAccount(long accountId, int opcode, byte[] payload) {}
      });
      check(count == 1 && pushes.get(0).characterId() == 2
          && pushes.get(0).opcode() == L067_TradeBilateralSyncGuard.S2C_TRADE_CANCEL,
          "Disconnect must push S2C_TRADE_CANCEL to surviving peer Bob");
      check(dcPlan.peerPushes().get(0).peerSync().needInventorySync()
          && dcPlan.peerPushes().get(0).peerSync().needGoldSync(),
          "Disconnect peer push must trigger both inventory and gold sync");
    }
  }

  private static void runSecondConfirmSchemaFuzzValidation() {
    Map<String, Object> missingDiaToGive = new HashMap<>();
    missingDiaToGive.put("Confirmer", "Bob");
    missingDiaToGive.put("Result", 0);
    missingDiaToGive.put("DiaFee", 2);
    check(!L067_TradeBilateralSyncGuard.hasRequiredSecondConfirmFields(missingDiaToGive),
        "Missing DiaToGive must fail validation");
    expectIllegalArg(() -> L067_TradeBilateralSyncGuard.validateSecondConfirmOverrides(missingDiaToGive),
        "validateSecondConfirmOverrides must throw on missing DiaToGive");

    Map<String, Object> negativeDiaToGive = new HashMap<>(missingDiaToGive);
    negativeDiaToGive.put("DiaToGive", -1);
    check(!L067_TradeBilateralSyncGuard.hasRequiredSecondConfirmFields(negativeDiaToGive),
        "Negative DiaToGive must fail u32 validation");

    expectIllegalArg(() -> L067_TradeBilateralSyncGuard.planSecondConfirm(1L, 2L, "Bob", 10L, 20L),
        "DiaFee exceeding totalGrossDia must be rejected");
    expectIllegalArg(() -> L067_TradeBilateralSyncGuard.planPutItem(1L, 2L, 0, 0, 0, 1001L),
        "Zero PutItem quantity must be rejected");
    expectIllegalArg(() -> L067_TradeBilateralSyncGuard.planPutGold(1L, 2L, -1L, 0L),
        "Negative PutGold must be rejected");
  }

  private static void assertPeer(
      BilateralSyncPlan plan, long expectedPeer, int expectedOpcode, boolean invSync, boolean goldSync) {
    check(plan.peerPushes().size() == 1, "Expected 1 peer push for " + plan.operation());
    PeerPushCommand push = plan.peerPushes().get(0);
    check(push.peerCharacterId() == expectedPeer, "Peer ID mismatch for " + plan.operation());
    check(push.s2cOpcode() == expectedOpcode, "S2C opcode mismatch for " + plan.operation());
    check(push.peerSync().needInventorySync() == invSync, "Peer invSync mismatch for " + plan.operation());
    check(push.peerSync().needGoldSync() == goldSync, "Peer goldSync mismatch for " + plan.operation());
  }

  private static Database openFixtureDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    execute(db, "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 60, delete_at TEXT)");
    execute(db, "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
    execute(db, "INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB')");
    execute(db, "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
    execute(db, "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
    execute(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
    execute(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
    execute(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES (1,1,0,1001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,'')");
    return db;
  }

  private static Map<String, Object> sendLive(
      P12WaveStateDao dao, int charId, String name, int opcode, byte[] body) {
    Map<String, Object> overrides = new HashMap<>();
    P12SocialService.delegateLiveTrade(dao, charId, name, opcode, body, overrides);
    return overrides;
  }

  private static void execute(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void expectIllegalArg(Runnable action, String reason) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + reason);
  }

  private static void check(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
