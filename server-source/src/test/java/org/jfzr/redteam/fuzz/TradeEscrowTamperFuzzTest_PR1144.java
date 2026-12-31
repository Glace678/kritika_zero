// 【模块职责】L067 面对面交易空间距离校验与切图/进本/超距自动撤单实弹靶场与资产守恒回归套件。
// 【上游入口与下游输出】独立创建临时 SQLite 库，联调 L067_TradeProximityAndLifecycleGuard 与 TradeTransactionService。
// 【线程模型与不变量】覆盖离线、跨频道、跨城镇、副本内、死亡、超距、切图撤单与 120 轮随机 Fuzz；总金币、钻石与唯一装备 UID 严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行本类，确保全部断言与守恒检查 100% 通过。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard.CancelSummary;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard.ParticipantSnapshot;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard.ReasonCode;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard.TransitionTrigger;
import org.jfzr.redteam.guards.L067_TradeProximityAndLifecycleGuard.ValidationResult;

public final class TradeEscrowTamperFuzzTest_PR1144 {
  private static final double MAX_DIST = 15.0d;
  private static final long INIT_GOLD_EACH = 5000L;
  private static final long INIT_DIA_EACH = 1000L;
  private static final long ALICE_ITEM_UID = 901001L;
  private static final long BOB_ITEM_UID = 902002L;

  private static int checks;

  private TradeEscrowTamperFuzzTest_PR1144() {}

  public static void main(String[] args) throws Exception {
    verifySameTownCloseRangeNormalTrade();
    verifyRemoteAndInvalidTradeVectorsBlocked();
    verifyLifecycleAutoCancelAndAssetConservation();
    verifyInRangeMovementPreservesActiveTrade();
    verifyRandomizedFuzzMatrix();
    System.out.println(
        "PASS TradeEscrowTamperFuzzTest checks=" + checks + " conservationViolations=0");
  }

  private static void verifySameTownCloseRangeNormalTrade() throws Exception {
    try (Database db = openFixture("normal")) {
      ParticipantSnapshot alice = townSnap(1L, "ch-1", "Town_01", 10.0, 0.0, 10.0);
      ParticipantSnapshot bob = townSnap(2L, "ch-1", "Town_01", 13.0, 0.0, 14.0);
      ValidationResult res =
          L067_TradeProximityAndLifecycleGuard.validateFaceToFace(alice, bob, MAX_DIST);
      check(res.allowed() && res.errorCode() == 0, "close-range same-town trade must allow");

      ParticipantSnapshot bobEdge = townSnap(2L, "ch-1", "Town_01", 25.0, 0.0, 10.0);
      ValidationResult edge =
          L067_TradeProximityAndLifecycleGuard.validateFaceToFace(alice, bobEdge, MAX_DIST);
      check(edge.allowed(), "exact maxDistance boundary must allow");

      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      L067_TradeProximityAndLifecycleGuard.requireFaceToFace(alice, bob, MAX_DIST);
      TradeSession pending = svc.beginTrade(1L, "Bob");
      TradeSession open = svc.answerTrade(2L, pending.tradeId(), true);
      svc.putItem(1L, open.tradeId(), 0, 0, 1, ALICE_ITEM_UID);
      svc.putItem(2L, open.tradeId(), 0, 0, 1, BOB_ITEM_UID);
      svc.putCurrencyOffer(1L, open.tradeId(), 1200L, 200L);
      svc.putCurrencyOffer(2L, open.tradeId(), 800L, 100L);
      int ver1 = svc.getSession(open.tradeId()).version();
      TradeSession first = svc.firstConfirm(1L, open.tradeId(), ver1);
      var settled = svc.secondConfirmAndSettle(2L, open.tradeId(), first.version());

      check("COMMITTED".equals(settled.status()), "normal trade settled as COMMITTED");
      long totalGold = scalar(db, "SELECT sum(gold) FROM game_character WHERE id IN (1,2)");
      long totalDia = scalar(db, "SELECT sum(dia) FROM game_character WHERE id IN (1,2)");
      check(totalGold == INIT_GOLD_EACH * 2L, "normal trade total gold conserved");
      check(totalDia + settled.diaFee() == INIT_DIA_EACH * 2L, "normal trade total dia conserved");
      check(ownerOfUid(db, ALICE_ITEM_UID) == 2L, "Alice item transferred to Bob");
      check(ownerOfUid(db, BOB_ITEM_UID) == 1L, "Bob item transferred to Alice");
      assertUniqueItemCount(db, ALICE_ITEM_UID);
      assertUniqueItemCount(db, BOB_ITEM_UID);
    }
  }

  private static void verifyRemoteAndInvalidTradeVectorsBlocked() throws Exception {
    try (Database db = openFixture("c05-block")) {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      ParticipantSnapshot alice = townSnap(1L, "ch-1", "Town_01", 10.0, 0.0, 10.0);

      assertBlocked(db, svc, alice,
          new ParticipantSnapshot(2L, false, "ch-1", "Town_01", true, true, 10.0, 0.0, 10.0),
          ReasonCode.TARGET_OFFLINE, "C05 offline target");
      assertBlocked(db, svc,
          new ParticipantSnapshot(1L, false, "ch-1", "Town_01", true, true, 10.0, 0.0, 10.0),
          townSnap(2L, "ch-1", "Town_01", 10.0, 0.0, 10.0),
          ReasonCode.INITIATOR_OFFLINE, "offline initiator");
      assertBlocked(db, svc, alice, townSnap(2L, "ch-2", "Town_01", 10.0, 0.0, 10.0),
          ReasonCode.CHANNEL_MISMATCH, "cross-channel");
      assertBlocked(db, svc, alice, townSnap(2L, "ch-1", "Town_02", 10.0, 0.0, 10.0),
          ReasonCode.STAGE_MISMATCH, "cross-town");
      assertBlocked(db, svc, alice,
          new ParticipantSnapshot(2L, true, "ch-1", "Stage_Dungeon_01", false, true, 10.0, 0.0, 10.0),
          ReasonCode.TARGET_NOT_IN_TOWN, "target inside dungeon");
      assertBlocked(db, svc,
          new ParticipantSnapshot(1L, true, "ch-1", "Stage_Dungeon_01", false, true, 10.0, 0.0, 10.0),
          townSnap(2L, "ch-1", "Town_01", 10.0, 0.0, 10.0),
          ReasonCode.INITIATOR_NOT_IN_TOWN, "initiator inside dungeon");
      assertBlocked(db, svc, alice,
          new ParticipantSnapshot(2L, true, "ch-1", "Town_01", true, false, 10.0, 0.0, 10.0),
          ReasonCode.TARGET_DEAD, "target dead");
      assertBlocked(db, svc,
          new ParticipantSnapshot(1L, true, "ch-1", "Town_01", true, false, 10.0, 0.0, 10.0),
          townSnap(2L, "ch-1", "Town_01", 10.0, 0.0, 10.0),
          ReasonCode.INITIATOR_DEAD, "initiator dead");
      assertBlocked(db, svc, alice, townSnap(2L, "ch-1", "Town_01", 25.01, 0.0, 10.0),
          ReasonCode.OUT_OF_RANGE, "just beyond maxDistance");
      assertBlocked(db, svc, alice, townSnap(2L, "ch-1", "Town_01", Double.NaN, 0.0, 10.0),
          ReasonCode.INVALID_COORDINATES, "NaN coordinates");
      assertBlocked(db, svc, alice, townSnap(1L, "ch-1", "Town_01", 10.0, 0.0, 10.0),
          ReasonCode.SELF_TRADE, "self trade");
      check(scalar(db, "SELECT count(*) FROM trade_sessions") == 0L,
          "zero rows written to trade_sessions after all blocked attacks");
    }
  }

  private static void verifyLifecycleAutoCancelAndAssetConservation() throws Exception {
    TransitionTrigger[] triggers = {
        TransitionTrigger.ENTER_DUNGEON,
        TransitionTrigger.CROSS_STAGE_TRANSFER,
        TransitionTrigger.TOWN_TRAVEL,
        TransitionTrigger.SWITCH_CHANNEL,
        TransitionTrigger.OUT_OF_RANGE,
        TransitionTrigger.DEATH,
        TransitionTrigger.DISCONNECT
    };
    for (int i = 0; i < triggers.length; i++) {
      boolean firstConfirmed = (i % 2 == 1);
      verifySingleLifecycleRollback(triggers[i], firstConfirmed);
    }
  }

  private static void verifySingleLifecycleRollback(
      TransitionTrigger trigger, boolean firstConfirmed) throws Exception {
    try (Database db = openFixture("cancel-" + trigger.name())) {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      String tradeId = openAndEscrowBothSides(svc, firstConfirmed);
      List<CancelSummary> notified = new ArrayList<>();

      CancelSummary summary = invokeCancelTrigger(db, trigger, notified);
      check(summary.cancelled(), "cancel must trigger for " + trigger);
      check(tradeId.equals(summary.tradeId()), "summary tradeId matches");
      check(summary.counterpartyCharacterId() == 2L, "counterparty id is Bob (2)");
      check("ROLLED_BACK".equals(summary.finalStatus()), "final status ROLLED_BACK");
      check(notified.size() == 1 && notified.getFirst().equals(summary),
          "counterparty notifier invoked exactly once");

      assertFullRollbackConservation(db, tradeId, trigger.name());

      CancelSummary replay =
          L067_TradeProximityAndLifecycleGuard.cancelIfSceneTransitionOrOutOfRange(
              db, 1L, trigger, notified::add);
      check(!replay.cancelled(), "second cancel must be idempotent no-op");
      assertFullRollbackConservation(db, tradeId, trigger.name() + "-replay");
      assertPostCancelConfirmRejected(svc, tradeId);
    }
  }

  private static CancelSummary invokeCancelTrigger(
      Database db, TransitionTrigger trigger, List<CancelSummary> notified) {
    if (trigger == TransitionTrigger.OUT_OF_RANGE) {
      ParticipantSnapshot movedAlice = townSnap(1L, "ch-1", "Town_01", 80.0, 0.0, 10.0);
      ParticipantSnapshot bob = townSnap(2L, "ch-1", "Town_01", 10.0, 0.0, 10.0);
      return L067_TradeProximityAndLifecycleGuard.cancelIfSceneTransitionOrOutOfRange(
          db, movedAlice, bob, MAX_DIST, TransitionTrigger.OUT_OF_RANGE, notified::add);
    }
    return L067_TradeProximityAndLifecycleGuard.cancelIfSceneTransitionOrOutOfRange(
        db, 1L, trigger, notified::add);
  }

  private static void verifyInRangeMovementPreservesActiveTrade() throws Exception {
    try (Database db = openFixture("in-range-move")) {
      var svc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      String tradeId = openAndEscrowBothSides(svc, false);
      ParticipantSnapshot alice = townSnap(1L, "ch-1", "Town_01", 10.0, 0.0, 10.0);
      ParticipantSnapshot bob = townSnap(2L, "ch-1", "Town_01", 18.0, 0.0, 16.0);
      List<CancelSummary> notified = new ArrayList<>();

      CancelSummary summary =
          L067_TradeProximityAndLifecycleGuard.cancelIfSceneTransitionOrOutOfRange(
              db, alice, bob, MAX_DIST, TransitionTrigger.OUT_OF_RANGE, notified::add);
      check(!summary.cancelled(), "in-range movement (10.0m <= 15.0m) must not cancel trade");
      check(notified.isEmpty(), "no cancel notification on in-range movement");
      check("OPEN".equals(svc.getSession(tradeId).status()), "trade remains OPEN");
    }
  }

  private static void verifyRandomizedFuzzMatrix() throws Exception {
    Random rng = new Random(0x0067CAFEL);
    int blockedCount = 0;
    int allowedCount = 0;
    for (int i = 0; i < 120; i++) {
      boolean aOnline = rng.nextInt(10) > 1;
      boolean bOnline = rng.nextInt(10) > 1;
      boolean aAlive = rng.nextInt(10) > 1;
      boolean bAlive = rng.nextInt(10) > 1;
      boolean aTown = rng.nextInt(10) > 1;
      boolean bTown = rng.nextInt(10) > 1;
      String aCh = rng.nextBoolean() ? "ch-1" : "ch-2";
      String bCh = rng.nextInt(4) == 0 ? "ch-2" : aCh;
      String aStage = pickStage(aTown, rng, "Dungeon_01");
      String bStage = pickStage(bTown, rng, "Dungeon_02");
      double dx = rng.nextDouble() * 30.0d;
      double dz = rng.nextDouble() * 30.0d;

      ParticipantSnapshot a = new ParticipantSnapshot(1L, aOnline, aCh, aStage, aTown, aAlive, 0.0, 0.0, 0.0);
      ParticipantSnapshot b = new ParticipantSnapshot(2L, bOnline, bCh, bStage, bTown, bAlive, dx, 0.0, dz);
      double dist = Math.hypot(dx, dz);
      boolean expectedAllow = aOnline && bOnline && aAlive && bAlive
          && aTown && bTown && aCh.equals(bCh) && aStage.equals(bStage) && dist <= MAX_DIST;

      ValidationResult actual =
          L067_TradeProximityAndLifecycleGuard.validateFaceToFace(a, b, MAX_DIST);
      check(actual.allowed() == expectedAllow, "fuzz #" + i + " expected=" + expectedAllow);
      if (actual.allowed()) {
        allowedCount++;
      } else {
        blockedCount++;
      }
    }
    check(blockedCount > 0 && allowedCount > 0,
        "fuzz covered both allow (" + allowedCount + ") and block (" + blockedCount + ")");
  }

  private static String pickStage(boolean inTown, Random rng, String dungeonStage) {
    if (!inTown) {
      return dungeonStage;
    }
    return rng.nextInt(4) == 0 ? "Town_02" : "Town_01";
  }

  private static String openAndEscrowBothSides(
      TradeTransactionService svc, boolean firstConfirmed) throws Exception {
    TradeSession open = svc.beginOpenTrade(1L, 2L, "Bob");
    svc.putItem(1L, open.tradeId(), 0, 0, 1, ALICE_ITEM_UID);
    svc.putItem(2L, open.tradeId(), 0, 0, 1, BOB_ITEM_UID);
    svc.putCurrencyOffer(1L, open.tradeId(), 2500L, 400L);
    svc.putCurrencyOffer(2L, open.tradeId(), 1500L, 300L);
    if (firstConfirmed) {
      int ver = svc.getSession(open.tradeId()).version();
      svc.firstConfirm(1L, open.tradeId(), ver);
    }
    return open.tradeId();
  }

  private static void assertBlocked(
      Database db,
      TradeTransactionService svc,
      ParticipantSnapshot initiator,
      ParticipantSnapshot target,
      ReasonCode expectedReason,
      String label)
      throws Exception {
    ValidationResult res =
        L067_TradeProximityAndLifecycleGuard.validateFaceToFace(initiator, target, MAX_DIST);
    check(!res.allowed(), label + " must be rejected");
    check(res.reason() == expectedReason, label + " reason=" + res.reason());
    check(res.errorCode() == expectedReason.errorCode(), label + " errorCode");
    boolean threw = false;
    try {
      L067_TradeProximityAndLifecycleGuard.requireFaceToFace(initiator, target, MAX_DIST);
      svc.beginTrade(initiator.characterId(), "Bob");
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, label + " requireFaceToFace prevented beginTrade");
    check(scalar(db, "SELECT count(*) FROM trade_sessions") == 0L,
        label + " left zero rows in trade_sessions");
  }

  private static void assertFullRollbackConservation(
      Database db, String tradeId, String label) throws Exception {
    check(scalar(db, "SELECT count(*) FROM trade_sessions WHERE trade_id='"
        + tradeId + "' AND status='ROLLED_BACK'") == 1L, label + ": status ROLLED_BACK");
    check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE state='HELD'") == 0L,
        label + ": zero HELD escrow items");
    check(scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE state='HELD'") == 0L,
        label + ": zero HELD escrow currency");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == INIT_GOLD_EACH,
        label + ": Alice gold restored");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == INIT_GOLD_EACH,
        label + ": Bob gold restored");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == INIT_DIA_EACH,
        label + ": Alice dia restored");
    check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == INIT_DIA_EACH,
        label + ": Bob dia restored");
    check(ownerOfUid(db, ALICE_ITEM_UID) == 1L, label + ": Alice item returned");
    check(ownerOfUid(db, BOB_ITEM_UID) == 2L, label + ": Bob item returned");
    assertUniqueItemCount(db, ALICE_ITEM_UID);
    assertUniqueItemCount(db, BOB_ITEM_UID);
  }

  private static void assertPostCancelConfirmRejected(
      TradeTransactionService svc, String tradeId) throws Exception {
    int ver = svc.getSession(tradeId).version();
    boolean firstFailed = false;
    try {
      svc.firstConfirm(1L, tradeId, ver);
    } catch (IllegalArgumentException | IllegalStateException expected) {
      firstFailed = true;
    }
    check(firstFailed, "post-cancel firstConfirm must fail");

    boolean secondFailed = false;
    try {
      svc.secondConfirmAndSettle(2L, tradeId, ver);
    } catch (IllegalArgumentException | IllegalStateException expected) {
      secondFailed = true;
    }
    check(secondFailed, "post-cancel secondConfirmAndSettle must fail");
  }

  private static ParticipantSnapshot townSnap(
      long id, String ch, String stage, double x, double y, double z) {
    return new ParticipantSnapshot(id, true, ch, stage, true, true, x, y, z);
  }

  private static Database openFixture(String tag) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-" + tag + "-");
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
          + "(1,'Alice'," + INIT_GOLD_EACH + "," + INIT_DIA_EACH + ",60),"
          + "(2,'Bob'," + INIT_GOLD_EACH + "," + INIT_DIA_EACH + ",60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',"
          + "60,'RARE',1)");
      st.execute("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
          + "item_id,item_row_id,grade,durability,stack_count,equipped,tab) VALUES "
          + "(1,0,0," + ALICE_ITEM_UID + ",'Equip_Blade_01',10,'RARE',100.0,1,0,0),"
          + "(2,0,0," + BOB_ITEM_UID + ",'Equip_Blade_01',10,'RARE',100.0,1,0,0)");
    }
    TradeTransactionService.installSchema(db);
    return db;
  }

  private static long ownerOfUid(Database db, long uid) throws Exception {
    return scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=" + uid);
  }

  private static void assertUniqueItemCount(Database db, long uid) throws Exception {
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE item_serial=" + uid) == 1L,
        "unique UID=" + uid + " must exist exactly once in inventory");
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
