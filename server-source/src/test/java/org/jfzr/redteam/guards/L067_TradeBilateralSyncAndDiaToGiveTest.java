/* 【模块职责】L067 双边交易推送、背包同步标志与 200 钻税后 DiaToGive 实弹验证测试。
 * 【上游入口与下游输出】直接调用 TradeTransactionService 与 L067_TradeBilateralSyncGuard 验证 7 阶段推送、双边同步与断线降级。
 * 【线程模型与不变量】使用临时隔离 SQLite 库并在 finally 清理；断言 0 未捕获异常且已落库成交状态不受推送故障破坏。
 * 【安全修改指南（供人类与轻量 AI 阅读）】先执行 python3 server-source/build.py，再编译运行本类 main 入口。
 */

package org.jfzr.redteam.guards;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.redteam.guards.L067_TradeBilateralSyncGuard.BilateralSyncPlan;
import org.jfzr.redteam.guards.L067_TradeBilateralSyncGuard.PeerPushCommand;
import org.jfzr.redteam.guards.L067_TradeBilateralSyncGuard.TradeOp;

public final class L067_TradeBilateralSyncAndDiaToGiveTest {
  private static int checks;

  private record CapturedPush(int characterId, int opcode, byte[] payload) {}

  private L067_TradeBilateralSyncAndDiaToGiveTest() {}

  public static void main(String[] args) throws Exception {
    verifyAllSevenTradeSubOperationsPush();
    verifyLive200DiaBilateralSettlementSyncAndDiaToGive();
    verifyAsymmetric200DiaSettlementDiaToGive();
    verifyGracefulDegradationOnPushFailureAndOfflinePeer();
    verifySecondConfirmGuardrails();
    System.out.println("PASS L067_TradeBilateralSyncAndDiaToGiveTest checks=" + checks);
  }

  private static void verifyAllSevenTradeSubOperationsPush() {
    List<CapturedPush> captured = new ArrayList<>();
    P12SocialService.SocialPacketPusher recorder = recordingPusher(captured);

    verifyOpPush(L067_TradeBilateralSyncGuard.planBegin(1L, 2L, "Alice", "Bob"),
        TradeOp.BEGIN, 2, L067_TradeBilateralSyncGuard.S2C_TRADE_BEGIN, recorder, captured);
    Map<String, Object> beginDecoded = decodeLast(captured);
    check("Alice".equals(beginDecoded.get("Requester")) && "Bob".equals(beginDecoded.get("Target")),
        "BEGIN peer payload decoded");

    verifyOpPush(L067_TradeBilateralSyncGuard.planAnswer(2L, 1L, "Bob", true),
        TradeOp.ANSWER, 1, L067_TradeBilateralSyncGuard.S2C_TRADE_BEGIN_RESULT, recorder, captured);
    check(((Number) decodeLast(captured).get("Result")).intValue() == 0, "ANSWER accept decoded");

    verifyOpPush(L067_TradeBilateralSyncGuard.planPutItem(1L, 2L, 0, 3, 2, 7001L),
        TradeOp.PUT_ITEM, 2, L067_TradeBilateralSyncGuard.S2C_TRADE_PUT_ITEM, recorder, captured);
    CapturedPush putItemFrame = captured.get(captured.size() - 1);
    var putItemDecoded = P12ConditionalS2cCodec.decodeItemResult(
        putItemFrame.opcode(), putItemFrame.payload());
    check(putItemDecoded.result() == 0 && putItemDecoded.extraInt() == 3
            && putItemDecoded.item().serial() == 7001L && putItemDecoded.item().stackCount() == 2,
        "PUT_ITEM conditional S2C 0x3985 round-trip decoded");

    verifyOpPush(L067_TradeBilateralSyncGuard.planPutGold(1L, 2L, 0L, 200L),
        TradeOp.PUT_GOLD, 2, L067_TradeBilateralSyncGuard.S2C_TRADE_PUT_GOLD, recorder, captured);
    Map<String, Object> putGoldDecoded = decodeLast(captured);
    check(((Number) putGoldDecoded.get("Gold")).intValue() == 0
            && ((Number) putGoldDecoded.get("Dia")).intValue() == 200,
        "PUT_GOLD peer payload decoded");

    verifyOpPush(L067_TradeBilateralSyncGuard.planFirstConfirm(1L, 2L, "Alice"),
        TradeOp.FIRST_CONFIRM, 2, L067_TradeBilateralSyncGuard.S2C_TRADE_FIRST_CONFIRM,
        recorder, captured);
    check("Alice".equals(decodeLast(captured).get("Confirmer")), "FIRST_CONFIRM decoded");

    verifyOpPush(L067_TradeBilateralSyncGuard.planSecondConfirmBilateral(2L, 1L, "Bob", 200L, 200L),
        TradeOp.SECOND_CONFIRM, 1, L067_TradeBilateralSyncGuard.S2C_TRADE_SECOND_CONFIRM,
        recorder, captured);
    Map<String, Object> secondDecoded = decodeLast(captured);
    check("Bob".equals(secondDecoded.get("Confirmer"))
            && ((Number) secondDecoded.get("DiaToGive")).longValue() == 190L
            && ((Number) secondDecoded.get("DiaFee")).longValue() == 10L,
        "SECOND_CONFIRM peer payload decoded with net DiaToGive=190");

    verifyOpPush(L067_TradeBilateralSyncGuard.planCancel(1L, 2L),
        TradeOp.CANCEL, 2, L067_TradeBilateralSyncGuard.S2C_TRADE_CANCEL, recorder, captured);
    check(((Number) decodeLast(captured).get("Result")).intValue() == 0, "CANCEL decoded");
    check(captured.size() == 7, "All 7 trade sub-operations produced 1 peer push each");
  }

  private static void verifyLive200DiaBilateralSettlementSyncAndDiaToGive() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-bilateral-200-");
    try (Database db = openFixtureDb(dir.resolve("bilateral200.db"))) {
      TradeTransactionService svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var session = svc.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();

      svc.putItem(1L, tradeId, 0, 0, 1, 1001L);
      svc.putItem(2L, tradeId, 0, 0, 1, 2001L);
      svc.putCurrencyOffer(1L, tradeId, 500L, 200L);
      svc.putCurrencyOffer(2L, tradeId, 300L, 200L);

      int v1 = svc.getSession(tradeId).version();
      svc.firstConfirm(1L, tradeId, v1);
      int v2 = svc.getSession(tradeId).version();
      var settled = svc.secondConfirmAndSettle(2L, tradeId, v2);

      check("COMMITTED".equals(settled.status()), "200 Dia bilateral trade committed");
      check(settled.diaFee() == 20L, "Total 5% diaFee for 200+200 Dia must be 20");
      check(settled.initiatorDiaAfter() == 990L && settled.partnerDiaAfter() == 990L,
          "Each party spent 200 and received 190 net Dia (1000 - 200 + 190 = 990)");
      check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L,
          "Item 1001 transferred to Bob");
      check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 1L,
          "Item 2001 transferred to Alice");

      long peerId = L067_TradeBilateralSyncGuard.resolvePeerCharacterId(session, 2L);
      BilateralSyncPlan plan =
          L067_TradeBilateralSyncGuard.planSecondConfirmBilateral(2L, peerId, "Bob", 200L, 200L);
      Map<String, Object> actorOverrides = new HashMap<>();
      Map<String, Object> peerOverrides = new HashMap<>();
      L067_TradeBilateralSyncGuard.applyToOverrides(plan, actorOverrides);
      L067_TradeBilateralSyncGuard.applyPeerPushToOverrides(plan.peerPushes().get(0), peerOverrides);

      assertSyncAndDiaToGive(actorOverrides, "Bob", 190L, 10L);
      assertSyncAndDiaToGive(peerOverrides, "Bob", 190L, 10L);
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyAsymmetric200DiaSettlementDiaToGive() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-asym-200-");
    try (Database db = openFixtureDb(dir.resolve("asym200.db"))) {
      TradeTransactionService svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var session = svc.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();

      svc.putCurrencyOffer(1L, tradeId, 0L, 200L);
      svc.putItem(2L, tradeId, 0, 0, 1, 2001L);

      int v1 = svc.getSession(tradeId).version();
      svc.firstConfirm(1L, tradeId, v1);
      int v2 = svc.getSession(tradeId).version();
      var settled = svc.secondConfirmAndSettle(2L, tradeId, v2);

      check(settled.diaFee() == 10L, "Asymmetric 200 Dia fee must be 10");
      check(settled.initiatorDiaAfter() == 800L && settled.partnerDiaAfter() == 1190L,
          "Alice=800 Dia, Bob=1190 Dia (190 net received)");

      BilateralSyncPlan plan =
          L067_TradeBilateralSyncGuard.planSecondConfirmBilateral(2L, 1L, "Bob", 0L, 200L);
      Map<String, Object> bobOverrides = new HashMap<>();
      Map<String, Object> aliceOverrides = new HashMap<>();
      L067_TradeBilateralSyncGuard.applyToOverrides(plan, bobOverrides);
      L067_TradeBilateralSyncGuard.applyPeerPushToOverrides(plan.peerPushes().get(0), aliceOverrides);

      assertSyncAndDiaToGive(bobOverrides, "Bob", 190L, 10L);
      assertSyncAndDiaToGive(aliceOverrides, "Bob", 0L, 0L);
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifyGracefulDegradationOnPushFailureAndOfflinePeer() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-degrade-");
    try (Database db = openFixtureDb(dir.resolve("degrade.db"))) {
      TradeTransactionService svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var session = svc.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      svc.putCurrencyOffer(1L, tradeId, 0L, 200L);
      int v1 = svc.getSession(tradeId).version();
      svc.firstConfirm(1L, tradeId, v1);
      int v2 = svc.getSession(tradeId).version();
      svc.secondConfirmAndSettle(2L, tradeId, v2);

      BilateralSyncPlan plan =
          L067_TradeBilateralSyncGuard.planSecondConfirmBilateral(2L, 1L, "Bob", 0L, 200L);
      P12SocialService.SocialPacketPusher throwingPusher = new P12SocialService.SocialPacketPusher() {
        @Override
        public void pushToCharacter(int characterId, int opcode, byte[] payload) {
          throw new IllegalStateException("peer disconnected mid-push");
        }

        @Override
        public void pushToAccount(long accountId, int opcode, byte[] payload) {
          throw new IllegalStateException("account channel closed");
        }
      };

      int sentOnError = L067_TradeBilateralSyncGuard.dispatchPeerPushes(plan, throwingPusher);
      check(sentOnError == 0, "Throwing pusher must degrade gracefully and return 0");

      P12SocialService.SocialPresenceLookup offlineLookup = new P12SocialService.SocialPresenceLookup() {
        @Override
        public Optional<P12SocialService.OnlineCharacterPresence> findOnlineCharacter(int cid) {
          return Optional.empty();
        }

        @Override
        public boolean isAccountOnline(long accountId) {
          return false;
        }
      };
      int sentOffline = L067_TradeBilateralSyncGuard.dispatchPeerPushes(
          plan, throwingPusher, offlineLookup);
      check(sentOffline == 0, "Offline peer must be skipped without invoking pusher");
      check(L067_TradeBilateralSyncGuard.dispatchPeerPushes(plan, null) == 0,
          "Null pusher must degrade gracefully");
      check(L067_TradeBilateralSyncGuard.dispatchPeerPushes(
              plan, P12SocialService.socialPacketPusher()) >= 0,
          "NOOP pusher must not throw");

      check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == 800L
              && scalar(db, "SELECT dia FROM game_character WHERE id=2") == 1190L,
          "Committed SQLite settlement must remain intact after push failure");
      check("COMMITTED".equals(svc.getSession(tradeId).status()),
          "Trade session remains COMMITTED after push degradation");
    } finally {
      deleteRecursively(dir);
    }
  }

  private static void verifySecondConfirmGuardrails() {
    expectIllegalArg(
        () -> L067_TradeBilateralSyncGuard.planSecondConfirmBilateral(1L, 2L, "Alice", -1L, 0L),
        "Negative actorOfferedDia rejected");
    expectIllegalArg(
        () -> L067_TradeBilateralSyncGuard.planSecondConfirmBilateral(1L, 2L, "Alice", 0L, -5L),
        "Negative peerOfferedDia rejected");
    expectIllegalArg(
        () -> L067_TradeBilateralSyncGuard.planSecondConfirm(1L, 2L, "Alice", 10L, 11L),
        "diaFee > totalGrossDia rejected");
    Map<String, Object> incomplete = Map.of("Confirmer", "Bob", "Result", 0, "DiaFee", 10);
    check(!L067_TradeBilateralSyncGuard.hasRequiredSecondConfirmFields(incomplete),
        "Missing DiaToGive rejected by hasRequiredSecondConfirmFields");
  }

  private static void verifyOpPush(
      BilateralSyncPlan plan,
      TradeOp expectedOp,
      int expectedPeerId,
      int expectedS2cOpcode,
      P12SocialService.SocialPacketPusher recorder,
      List<CapturedPush> captured) {
    check(plan.operation() == expectedOp && plan.hasPeerPush(),
        expectedOp + " must emit peer push");
    PeerPushCommand cmd = plan.peerPushes().get(0);
    check(cmd.peerCharacterId() == expectedPeerId && cmd.s2cOpcode() == expectedS2cOpcode,
        expectedOp + " targets peer=" + expectedPeerId + " op=" + expectedS2cOpcode);
    int before = captured.size();
    int sent = L067_TradeBilateralSyncGuard.dispatchPeerPushes(plan, recorder);
    check(sent == 1 && captured.size() == before + 1, expectedOp + " dispatched 1 frame");
    CapturedPush frame = captured.get(captured.size() - 1);
    check(frame.characterId() == expectedPeerId && frame.opcode() == expectedS2cOpcode,
        expectedOp + " captured frame matches peer and opcode");
  }

  private static void assertSyncAndDiaToGive(
      Map<String, Object> overrides, String confirmer, long expectedDiaToGive, long expectedDiaFee) {
    check(Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "STOCK_GOLD_SYNC_KEY must be true");
    check(Boolean.TRUE.equals(overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
        "STOCK_INVENTORY_SYNC_KEY must be true");
    check(Boolean.TRUE.equals(overrides.get(L067_TradeBilateralSyncGuard.TRADE_INVENTORY_SYNC_FLAG_KEY)),
        "TRADE_INVENTORY_SYNC_FLAG_KEY must be true");
    check(L067_TradeBilateralSyncGuard.hasRequiredSecondConfirmFields(overrides),
        "SecondConfirm required fields complete");
    check(confirmer.equals(overrides.get("Confirmer")), "Confirmer matches");
    check(((Number) overrides.get("DiaToGive")).longValue() == expectedDiaToGive,
        "DiaToGive expected=" + expectedDiaToGive + " actual=" + overrides.get("DiaToGive"));
    check(((Number) overrides.get("DiaFee")).longValue() == expectedDiaFee,
        "DiaFee expected=" + expectedDiaFee + " actual=" + overrides.get("DiaFee"));
  }

  private static Map<String, Object> decodeLast(List<CapturedPush> captured) {
    CapturedPush last = captured.get(captured.size() - 1);
    return P12BinaryWireCodec.decodeS2c(last.opcode(), last.payload());
  }

  private static P12SocialService.SocialPacketPusher recordingPusher(List<CapturedPush> captured) {
    return new P12SocialService.SocialPacketPusher() {
      @Override
      public void pushToCharacter(int characterId, int opcode, byte[] payload) {
        captured.add(new CapturedPush(characterId, opcode, payload));
      }

      @Override
      public void pushToAccount(long accountId, int opcode, byte[] payload) {}
    };
  }

  private static Database openFixtureDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character ("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
          + "gold INTEGER NOT NULL, dia INTEGER NOT NULL, level INTEGER DEFAULT 60, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0, 'EQUIPMENT_TAB')");
      st.execute("CREATE TABLE character_inventory ("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + "slot_key INTEGER, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
          + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL,"
          + "item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, durability REAL NOT NULL,"
          + "stack_count INTEGER NOT NULL, equipped INTEGER DEFAULT 0, tab INTEGER NOT NULL,"
          + "enhance_level INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo ("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT,"
          + "MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'RARE',"
          + "MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0,"
          + "EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("INSERT INTO game_character VALUES (1, 101, 'Alice', 5000, 1000, 60, NULL)");
      st.execute("INSERT INTO game_character VALUES (2, 102, 'Bob', 5000, 1000, 60, NULL)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
          + "enhance_level,option_choice) VALUES (1,1,0,1001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,'')");
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
          + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
          + "enhance_level,option_choice) VALUES (2,1,0,2001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,'')");
    }
    TradeTransactionService.installSchema(db);
    return db;
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          // Best-effort temporary fixture cleanup in test teardown.
        }
      });
    }
  }

  private static void expectIllegalArg(Runnable action, String label) {
    checks++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("L067_TradeBilateralSyncAndDiaToGiveTest failed: " + message);
    }
  }
}
