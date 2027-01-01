// 【模块职责】L067 面对面交易在线近距校验与切频道/城镇传送自动撤单 7 场景实弹验证套件。
// 【上游入口与下游输出】创建隔离 SQLite 靶场，联调 L067_TradeProximityAndLifecycleGuard、P12SocialService.SocialPresenceLookup 与 TradeTransactionService。
// 【线程模型与不变量】覆盖离线、跨频道、跨图、超距、切频道撤单、城镇传送撤单及合法同图近距成交 7 类场景；验证总金币、总钻石与唯一装备 UID 严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，确保全部断言与守恒检查 100% 通过。

package org.jfzr.redteam.guards;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongFunction;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.OnlineCharacterPresence;
import org.jfzr.feature.P12SocialService.SocialPresenceLookup;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard.CancelSummary;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard.ParticipantSnapshot;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard.ReasonCode;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard.TransitionTrigger;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard.ValidationResult;
import org.jfzr.session.Session;

public final class L067_TradeProximityAndTownCancelTest {
  private static final double MAX_DIST = 15.0d;
  private static final long INIT_GOLD = 5000L;
  private static final long INIT_DIA = 1000L;
  private static final long ALICE_UID = 967001L;
  private static final long BOB_UID = 967002L;
  private static final long CHARLIE_UID = 967003L;

  private static int checks;

  private L067_TradeProximityAndTownCancelTest() {}

  public static void main(String[] args) throws Exception {
    verifyOfflineBlockedOnBeginAndSecondConfirm();
    verifyCrossChannelBlockedOnBeginAndSecondConfirm();
    verifyCrossMapBlockedOnBeginAndSecondConfirm();
    verifyOutOfRange3DBlockedOnBeginAndSecondConfirm();
    verifySwitchChannelAutoCancelAndIdempotency();
    verifyTownTravelAutoCancelRequestCompleteAndMultiDrain();
    verifyLegalSameTownCloseRangeSettlement();
    System.out.println(
        "PASS L067_TradeProximityAndTownCancelTest checks=" + checks + " conservationViolations=0");
  }

  // Scenario 1: Offline initiator / offline target blocked on begin & secondConfirm
  private static void verifyOfflineBlockedOnBeginAndSecondConfirm() throws Exception {
    try (Database db = openFixture("offline")) {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      byte[] beginBob = encodeWideString("Bob");

      SocialPresenceLookup targetOffline =
          presenceMap(Map.of(1, presence(1, "CH-01", "Town_01")));
      assertLiveBlocked(db, 1, "Alice", P12SocialService.OP_TRADE_BEGIN, beginBob,
          targetOffline, posMap(1L, 0f, 0f, 0f, 2L, 1f, 0f, 0f), "TARGET_OFFLINE");
      check(scalar(db, "SELECT count(*) FROM trade_sessions") == 0L,
          "offline target begin creates zero trade_sessions");

      SocialPresenceLookup initiatorOffline =
          presenceMap(Map.of(2, presence(2, "CH-01", "Town_01")));
      assertLiveBlocked(db, 1, "Alice", P12SocialService.OP_TRADE_BEGIN, beginBob,
          initiatorOffline, posMap(1L, 0f, 0f, 0f, 2L, 1f, 0f, 0f), "INITIATOR_OFFLINE");

      assertLiveBlocked(db, 1, "Alice", P12SocialService.OP_TRADE_BEGIN,
          encodeWideString("NoSuchPlayer"), targetOffline, null, "TARGET_OFFLINE");

      String tradeId = openAndEscrowBothSides(svc, true);
      assertLiveBlocked(db, 1, "Alice", P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0],
          targetOffline, posMap(1L, 0f, 0f, 0f, 2L, 1f, 0f, 0f), "TARGET_OFFLINE");
      check("FIRST_CONFIRMED".equals(svc.getSession(tradeId).status()),
          "offline secondConfirm leaves trade unsettled");
    }
  }

  // Scenario 2: Cross-channel blocked on begin & secondConfirm
  private static void verifyCrossChannelBlockedOnBeginAndSecondConfirm() throws Exception {
    try (Database db = openFixture("cross-channel")) {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      SocialPresenceLookup crossCh = presenceMap(Map.of(
          1, presence(1, "CH-01", "Town_01"),
          2, presence(2, "CH-02", "Town_01")));
      LongFunction<float[]> samePos = posMap(1L, 10f, 0f, 10f, 2L, 11f, 0f, 10f);

      assertLiveBlocked(db, 1, "Alice", P12SocialService.OP_TRADE_BEGIN, encodeWideString("Bob"),
          crossCh, samePos, "CHANNEL_MISMATCH");
      check(scalar(db, "SELECT count(*) FROM trade_sessions") == 0L,
          "cross-channel begin creates zero trade_sessions");

      String tradeId = openAndEscrowBothSides(svc, true);
      assertLiveBlocked(db, 2, "Bob", P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0],
          crossCh, samePos, "CHANNEL_MISMATCH");
      check("FIRST_CONFIRMED".equals(svc.getSession(tradeId).status()),
          "cross-channel secondConfirm leaves trade unsettled");
    }
  }

  // Scenario 3: Cross-map / dungeon blocked on begin & secondConfirm
  private static void verifyCrossMapBlockedOnBeginAndSecondConfirm() throws Exception {
    try (Database db = openFixture("cross-map")) {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      SocialPresenceLookup crossTown = presenceMap(Map.of(
          1, presence(1, "CH-01", "Town_01"),
          2, presence(2, "CH-01", "Town_02")));
      LongFunction<float[]> samePos = posMap(1L, 10f, 0f, 10f, 2L, 10f, 0f, 10f);

      assertLiveBlocked(db, 1, "Alice", P12SocialService.OP_TRADE_BEGIN, encodeWideString("Bob"),
          crossTown, samePos, "STAGE_MISMATCH");
      check(scalar(db, "SELECT count(*) FROM trade_sessions") == 0L,
          "cross-map begin creates zero trade_sessions");

      ValidationResult dungeonCheck = L067_TradeProximityAndLifecycleGuard.validateFaceToFace(
          new ParticipantSnapshot(1L, true, "CH-01", "Town_01", true, true, 10, 0, 10),
          new ParticipantSnapshot(2L, true, "CH-01", "Stage_Dungeon_01", false, true, 10, 0, 10),
          MAX_DIST);
      check(!dungeonCheck.allowed() && dungeonCheck.reason() == ReasonCode.TARGET_NOT_IN_TOWN,
          "dungeon participant rejected as TARGET_NOT_IN_TOWN");

      String tradeId = openAndEscrowBothSides(svc, true);
      assertLiveBlocked(db, 2, "Bob", P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0],
          crossTown, samePos, "STAGE_MISMATCH");
      check("FIRST_CONFIRMED".equals(svc.getSession(tradeId).status()),
          "cross-map secondConfirm leaves trade unsettled");
    }
  }

  // Scenario 4: Out-of-range 3D coordinates blocked on begin & secondConfirm
  private static void verifyOutOfRange3DBlockedOnBeginAndSecondConfirm() throws Exception {
    try (Database db = openFixture("out-of-range")) {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      SocialPresenceLookup sameTown = presenceMap(Map.of(
          1, presence(1, "CH-01", "Town_01"),
          2, presence(2, "CH-01", "Town_01")));
      // 3D distance = sqrt(9^2 + 8^2 + 10^2) = 15.652 > 15.0
      LongFunction<float[]> far3d = posMap(1L, 0f, 0f, 0f, 2L, 9f, 8f, 10f);

      assertLiveBlocked(db, 1, "Alice", P12SocialService.OP_TRADE_BEGIN, encodeWideString("Bob"),
          sameTown, far3d, "OUT_OF_RANGE");
      check(scalar(db, "SELECT count(*) FROM trade_sessions") == 0L,
          "out-of-range 3D begin creates zero trade_sessions");

      LongFunction<float[]> missingPos = charId -> charId == 1L ? new float[] {0f, 0f, 0f} : null;
      assertLiveBlocked(db, 1, "Alice", P12SocialService.OP_TRADE_BEGIN, encodeWideString("Bob"),
          sameTown, missingPos, "INVALID_COORDINATES");

      // Exact boundary: sqrt(9^2 + 12^2 + 0^2) == 15.0 -> allowed
      LongFunction<float[]> exactEdge = posMap(1L, 0f, 0f, 0f, 2L, 9f, 12f, 0f);
      L067_TradeProximityAndLifecycleGuard.requireLiveTradeProximity(
          db, 1, "Alice", P12SocialService.OP_TRADE_BEGIN, encodeWideString("Bob"),
          sameTown, exactEdge, MAX_DIST);
      checks++;

      String tradeId = openAndEscrowBothSides(svc, true);
      assertLiveBlocked(db, 2, "Bob", P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0],
          sameTown, far3d, "OUT_OF_RANGE");
      check("FIRST_CONFIRMED".equals(svc.getSession(tradeId).status()),
          "out-of-range 3D secondConfirm leaves trade unsettled");
    }
  }

  // Scenario 5: Switch-channel auto-cancel, asset conservation, idempotency, zero side effects
  private static void verifySwitchChannelAutoCancelAndIdempotency() throws Exception {
    try (Database db = openFixture("switch-channel")) {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      String tradeId = openAndEscrowBothSides(svc, true);

      Session charlieSession = sessionFor(3);
      CancelSummary noTrade =
          L067_TradeProximityAndLifecycleGuard.cancelOnSwitchChannel(db, charlieSession);
      check(!noTrade.cancelled(), "switch-channel with no active trade is no-op");
      check("FIRST_CONFIRMED".equals(svc.getSession(tradeId).status()),
          "unrelated character switch-channel does not affect Alice-Bob trade");

      Session aliceSession = sessionFor(1);
      CancelSummary summary =
          L067_TradeProximityAndLifecycleGuard.cancelOnSwitchChannel(db, aliceSession);
      check(summary.cancelled(), "switch-channel cancels Alice-Bob trade");
      check(tradeId.equals(summary.tradeId()), "switch-channel summary tradeId matches");
      check(summary.trigger() == TransitionTrigger.SWITCH_CHANNEL, "trigger is SWITCH_CHANNEL");
      check("ROLLED_BACK".equals(summary.finalStatus()), "status becomes ROLLED_BACK");
      assertFullRollbackConservation(db, tradeId, "switch-channel");

      CancelSummary replay =
          L067_TradeProximityAndLifecycleGuard.cancelOnSwitchChannel(db, aliceSession);
      check(!replay.cancelled(), "repeat switch-channel cancel is idempotent no-op");
      assertFullRollbackConservation(db, tradeId, "switch-channel-replay");
      assertPostCancelConfirmRejected(svc, tradeId);
    }
  }

  // Scenario 6: Town-travel auto-cancel (request & completion stages + multi-trade drain)
  private static void verifyTownTravelAutoCancelRequestCompleteAndMultiDrain() throws Exception {
    try (Database db = openFixture("town-travel")) {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      String openTradeId = openAndEscrowBothSides(svc, false);

      // Inject a second unfinished PENDING invite targeting Alice to verify full drain
      String pendingId = "tr-3-pending-invite";
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,"
            + "status,first_confirmer_id,version,created_at,updated_at,offer_updated_ms) "
            + "VALUES ('" + pendingId + "',3,0,'Alice','PENDING',0,0,1,1,0)");
      }

      List<CancelSummary> notified = new ArrayList<>();
      List<CancelSummary> drained =
          L067_TradeProximityAndLifecycleGuard.cancelAllOnSceneTransition(
              db, 1L, TransitionTrigger.TOWN_TRAVEL, notified::add);
      check(drained.size() == 2, "town-travel drains both OPEN and PENDING trades");
      check(notified.size() == 2, "counterparty notifier called once per cancelled trade");
      assertFullRollbackConservation(db, openTradeId, "town-travel-open");
      check(scalar(db, "SELECT count(*) FROM trade_sessions WHERE status IN "
          + "('PENDING','OPEN','FIRST_CONFIRMED')") == 0L, "zero unfinished trades remain");

      // Simulate completion stage calling cancelOnTownTravel again -> idempotent no-op
      Session aliceSession = sessionFor(1);
      CancelSummary completionReplay =
          L067_TradeProximityAndLifecycleGuard.cancelOnTownTravel(db, aliceSession);
      check(!completionReplay.cancelled(), "town-travel completion replay is idempotent no-op");
      assertFullRollbackConservation(db, openTradeId, "town-travel-completion-replay");

      // Also verify direct cancelOnTownTravel on FIRST_CONFIRMED trade
      String secondTrade = openAndEscrowBothSides(svc, true);
      CancelSummary townCancel =
          L067_TradeProximityAndLifecycleGuard.cancelOnTownTravel(db, sessionFor(2));
      check(townCancel.cancelled() && townCancel.trigger() == TransitionTrigger.TOWN_TRAVEL,
          "partner cancelOnTownTravel cancels FIRST_CONFIRMED trade");
      assertFullRollbackConservation(db, secondTrade, "town-travel-partner");
    }
  }

  // Scenario 7: Valid same-town close-range bilateral trade settles cleanly
  private static void verifyLegalSameTownCloseRangeSettlement() throws Exception {
    try (Database db = openFixture("legal-trade")) {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      SocialPresenceLookup sameTown = presenceMap(Map.of(
          1, presence(1, "CH-01", "Town_01"),
          2, presence(2, "CH-01", "Town_01")));
      // 3D distance = sqrt(6^2 + 3^2 + 8^2) = 10.44 <= 15.0
      LongFunction<float[]> nearPos = posMap(1L, 10f, 2f, 10f, 2L, 16f, 5f, 18f);

      L067_TradeProximityAndLifecycleGuard.requireLiveTradeProximity(
          db, 1, "Alice", P12SocialService.OP_TRADE_BEGIN, encodeWideString("Bob"),
          sameTown, nearPos, MAX_DIST);
      TradeSession pending = svc.beginTrade(1L, "Bob");
      TradeSession open = svc.answerTrade(2L, pending.tradeId(), true);
      svc.putItem(1L, open.tradeId(), 0, 0, 1, ALICE_UID);
      svc.putItem(2L, open.tradeId(), 0, 0, 1, BOB_UID);
      svc.putCurrencyOffer(1L, open.tradeId(), 1200L, 200L);
      svc.putCurrencyOffer(2L, open.tradeId(), 800L, 100L);

      int ver = svc.getSession(open.tradeId()).version();
      L067_TradeProximityAndLifecycleGuard.requireLiveTradeProximity(
          db, 1, "Alice", P12SocialService.OP_TRADE_FIRST_CONFIRM, new byte[0],
          sameTown, nearPos, MAX_DIST);
      TradeSession first = svc.firstConfirm(1L, open.tradeId(), ver);

      L067_TradeProximityAndLifecycleGuard.requireLiveTradeProximity(
          db, 2, "Bob", P12SocialService.OP_TRADE_SECOND_CONFIRM, new byte[0],
          sameTown, nearPos, MAX_DIST);
      var settled = svc.secondConfirmAndSettle(2L, open.tradeId(), first.version());

      check("COMMITTED".equals(settled.status()), "legal close-range trade settles COMMITTED");
      check(scalar(db, "SELECT sum(gold) FROM game_character WHERE id IN (1,2)") == INIT_GOLD * 2L,
          "legal trade total gold conserved");
      check(scalar(db, "SELECT sum(dia) FROM game_character WHERE id IN (1,2)") + settled.diaFee()
          == INIT_DIA * 2L, "legal trade total dia + fee conserved");
      check(ownerOfUid(db, ALICE_UID) == 2L, "Alice item transferred to Bob");
      check(ownerOfUid(db, BOB_UID) == 1L, "Bob item transferred to Alice");
      assertUniqueItemCount(db, ALICE_UID);
      assertUniqueItemCount(db, BOB_UID);
    }
  }

  private static String openAndEscrowBothSides(
      TradeTransactionService svc, boolean firstConfirmed) throws Exception {
    TradeSession open = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.putItem(1L, open.tradeId(), 0, 0, 1, ALICE_UID);
    svc.putItem(2L, open.tradeId(), 0, 0, 1, BOB_UID);
    svc.putCurrencyOffer(1L, open.tradeId(), 2500L, 400L);
    svc.putCurrencyOffer(2L, open.tradeId(), 1500L, 300L);
    if (firstConfirmed) {
      int ver = svc.getSession(open.tradeId()).version();
      svc.firstConfirm(1L, open.tradeId(), ver);
    }
    return open.tradeId();
  }

  private static void assertLiveBlocked(
      Database db, int charId, String actorName, int opcode, byte[] body,
      SocialPresenceLookup presence, LongFunction<float[]> pos, String expectedToken)
      throws Exception {
    try {
      L067_TradeProximityAndLifecycleGuard.requireLiveTradeProximity(
          db, charId, actorName, opcode, body, presence, pos, MAX_DIST);
      throw new AssertionError("Expected IllegalStateException containing " + expectedToken);
    } catch (IllegalStateException ex) {
      check(ex.getMessage() != null && ex.getMessage().contains(expectedToken),
          "expected " + expectedToken + " got: " + ex.getMessage());
    }
  }

  private static void assertFullRollbackConservation(
      Database db, String tradeId, String label) throws Exception {
    check(scalar(db, "SELECT count(*) FROM trade_sessions WHERE trade_id='"
        + tradeId + "' AND status='ROLLED_BACK'") == 1L, label + ": status ROLLED_BACK");
    check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE state='HELD'") == 0L,
        label + ": zero HELD escrow items");
    check(scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE state='HELD'") == 0L,
        label + ": zero HELD escrow currency");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == INIT_GOLD,
        label + ": Alice gold restored");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == INIT_GOLD,
        label + ": Bob gold restored");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == INIT_DIA,
        label + ": Alice dia restored");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == INIT_DIA,
        label + ": Bob dia restored");
    check(ownerOfUid(db, ALICE_UID) == 1L, label + ": Alice item returned");
    check(ownerOfUid(db, BOB_UID) == 2L, label + ": Bob item returned");
    check(ownerOfUid(db, CHARLIE_UID) == 3L, label + ": Charlie item untouched");
    assertUniqueItemCount(db, ALICE_UID);
    assertUniqueItemCount(db, BOB_UID);
    assertUniqueItemCount(db, CHARLIE_UID);
  }

  private static void assertPostCancelConfirmRejected(
      TradeTransactionService svc, String tradeId) throws Exception {
    int ver = svc.getSession(tradeId).version();
    boolean rejected = false;
    try {
      svc.secondConfirmAndSettle(2L, tradeId, ver);
    } catch (IllegalArgumentException | IllegalStateException expected) {
      rejected = true;
    }
    check(rejected, "post-cancel secondConfirmAndSettle must fail");
  }

  private static Session sessionFor(int characterId) {
    Session s = new Session("sess-" + characterId, null, org.jfzr.session.Stage.GAME);
    s.characterId(characterId);
    return s;
  }

  private static OnlineCharacterPresence presence(int charId, String ch, String stage) {
    return new OnlineCharacterPresence(charId, ch, ch, stage, stage.hashCode(), false, 0);
  }

  private static SocialPresenceLookup presenceMap(Map<Integer, OnlineCharacterPresence> entries) {
    Map<Integer, OnlineCharacterPresence> copy = new HashMap<>(entries);
    return new SocialPresenceLookup() {
      @Override
      public Optional<OnlineCharacterPresence> findOnlineCharacter(int characterId) {
        return Optional.ofNullable(copy.get(characterId));
      }

      @Override
      public boolean isAccountOnline(long accountId) {
        return false;
      }
    };
  }

  private static LongFunction<float[]> posMap(
      long id1, float x1, float y1, float z1, long id2, float x2, float y2, float z2) {
    Map<Long, float[]> map = Map.of(id1, new float[] {x1, y1, z1}, id2, new float[] {x2, y2, z2});
    return map::get;
  }

  private static byte[] encodeWideString(String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    int codeUnits = text.length() + 1;
    byte[] out = new byte[2 + codeUnits * 2];
    out[0] = (byte) (codeUnits & 0xFF);
    out[1] = (byte) ((codeUnits >> 8) & 0xFF);
    System.arraycopy(utf16, 0, out, 2, utf16.length);
    return out;
  }

  private static Database openFixture(String tag) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-town-" + tag + "-");
    Database db = new Database(dir.resolve("l067.db").toString(), SoloBalance.VANILLA);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
          + "dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),"
          + "(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
          + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
          + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
          + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
          + "Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES "
          + "(1,'Alice'," + INIT_GOLD + "," + INIT_DIA + ",60),"
          + "(2,'Bob'," + INIT_GOLD + "," + INIT_DIA + ",60),"
          + "(3,'Charlie'," + INIT_GOLD + "," + INIT_DIA + ",60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',"
          + "60,'RARE',1)");
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES "
          + "(1,0,0," + ALICE_UID + ",'Equip_Blade_01',10,'RARE',100.0,1,0,0),"
          + "(2,0,0," + BOB_UID + ",'Equip_Blade_01',10,'RARE',100.0,1,0,0),"
          + "(3,0,0," + CHARLIE_UID + ",'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
    }
    TradeTransactionService.installSchema(db);
    return db;
  }

  private static long ownerOfUid(Database db, long uid) throws Exception {
    return scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=" + uid);
  }

  private static void assertUniqueItemCount(Database db, long uid) throws Exception {
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=" + uid) == 1L,
        "unique UID=" + uid + " must exist exactly once");
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("L067 check failed: " + message);
    }
    checks++;
  }
}
