// 【模块职责】验证 L007UnifiedWiringFacade 全部入口签名、启停零线程泄漏、主城门禁路由、守恒巡检汇总与小游戏清理钩子。
// 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 L007UnifiedWiringFacade 并断言返回结果与线程状态。
// 【线程模型与不变量】单测独占临时库；installAll 后 close() 必须释放全部调度线程，不修改存量共享文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea -Djfzr.p12.stockSync=true org.jfzr.expansion.L007UnifiedWiringFacadeTest 运行。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l007.L007ActionAntiCheatShield;
import org.jfzr.expansion.l007.L007BettingConservationEngine;
import org.jfzr.expansion.l007.L007BettingProtocolHandler;
import org.jfzr.expansion.l007.L007BettingProtocolHandler.ActivatedBettingEntry;
import org.jfzr.expansion.l007.L007EscapePenaltyLedger;
import org.jfzr.expansion.l007.L007PartySyncLifecycleGuard;
import org.jfzr.expansion.l007.L007UnifiedWiringFacade;
import org.jfzr.expansion.l007.L007UnifiedWiringFacade.BettingAuditSummary;
import org.jfzr.expansion.l007.L007UnifiedWiringFacade.MiniGameLifecycleEvent;
import org.jfzr.expansion.l007.L007UnifiedWiringFacade.MiniGameLifecycleOutcome;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.session.Session;

public final class L007UnifiedWiringFacadeTest {
  private static int assertions;

  private L007UnifiedWiringFacadeTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    testInstallAndCloseHasZeroThreadLeak();
    testWave2BettingRoutingAndSceneGate();
    testBettingAuditPatrolSummaryAndViolations();
    testPartyAndMiniGameLifecycleCleanup();
    System.out.println("PASS L007UnifiedWiringFacadeTest assertions=" + assertions);
  }

  private static void testInstallAndCloseHasZeroThreadLeak() throws Exception {
    try (TestFixture fx = new TestFixture("l007-facade-life-")) {
      List<Packet> pushed = new ArrayList<>();
      L007UnifiedWiringFacade facade =
          L007UnifiedWiringFacade.installAll(
              null, fx.db, 50L, (charId, pkt) -> pushed.add(pkt));
      check(!facade.isClosed(), "facade should be open after installAll");
      check(facade.bettingEngine() != null, "bettingEngine must be initialized");
      check(waitForThreadState("l007-betting-lifecycle", true, 1500L),
          "l007-betting-lifecycle thread should start");

      facade.close();
      check(facade.isClosed(), "facade should be closed after close()");
      facade.close(); // idempotent second close
      check(waitForThreadState("l007-betting-lifecycle", false, 2000L),
          "l007-betting-lifecycle thread must terminate after close()");
      check(waitForThreadState("minigame-timeout-scheduler", false, 2000L),
          "minigame-timeout-scheduler thread must not remain active after close()");
    }
  }

  private static void testWave2BettingRoutingAndSceneGate() throws Exception {
    try (TestFixture fx = new TestFixture("l007-facade-route-")) {
      long now = System.currentTimeMillis();
      L007BettingConservationEngine.openRound(
          fx.dao, 701, now + 60_000L, 500, 1_000_000L, List.of(1, 2));

      Session dungeonSession = makeSession(1, 1001L, "hero1", false);
      List<Packet> dungeonReplies = new ArrayList<>();
      boolean blockedList =
          L007UnifiedWiringFacade.tryHandleWave2Betting(
              fx.db,
              dungeonSession,
              new Packet(L007UnifiedWiringFacade.OP_BETTING_ACTIVATED_LIST, new byte[0]),
              dungeonReplies::add);
      check(blockedList, "0xC5DB outside town must be intercepted by scene gate");
      check(dungeonReplies.isEmpty(), "0xC5DB outside town must not emit 0x5C6E");

      boolean blockedBet =
          L007UnifiedWiringFacade.tryHandleWave2Betting(
              fx.db,
              dungeonSession,
              new Packet(L007UnifiedWiringFacade.OP_BETTING_REQUEST, new byte[8]),
              dungeonReplies::add);
      check(blockedBet, "0x30A2 outside town must be intercepted by scene gate");
      check(dungeonReplies.size() == 1, "0x30A2 outside town should emit rejection reply");

      Session townSession = makeSession(1, 1001L, "hero1", true);
      List<Packet> townReplies = new ArrayList<>();
      boolean handledList =
          L007UnifiedWiringFacade.tryHandleWave2Betting(
              fx.db,
              townSession,
              new Packet(L007UnifiedWiringFacade.OP_BETTING_ACTIVATED_LIST, new byte[0]),
              townReplies::add);
      check(handledList, "0xC5DB in town must be handled");
      check(townReplies.size() == 1, "0xC5DB in town must emit 1 reply packet");
      check(
          townReplies.get(0).opcode() == L007BettingProtocolHandler.OP_S2C_ACTIVATED_LIST_RESULT,
          "0xC5DB reply must be 0x5C6E");
      List<ActivatedBettingEntry> entries =
          L007BettingProtocolHandler.decodeActivatedBettingList(townReplies.get(0).body());
      check(entries.size() == 1 && entries.get(0).roundId() == 701,
          "0x5C6E must contain active round 701");

      byte[] betBody = new PacketWriter().u32(1).u64(500L).toByteArray();
      List<Packet> betReplies = new ArrayList<>();
      boolean handledBet =
          L007UnifiedWiringFacade.tryHandleWave2Betting(
              fx.db,
              townSession,
              new Packet(L007UnifiedWiringFacade.OP_BETTING_REQUEST, betBody),
              betReplies::add);
      check(handledBet, "0x30A2 in town must be handled");
      check(betReplies.size() == 1, "0x30A2 in town must emit reply");

      List<Packet> rewardReplies = new ArrayList<>();
      boolean handledReward =
          L007UnifiedWiringFacade.tryHandleWave2Betting(
              fx.db,
              townSession,
              new Packet(L007UnifiedWiringFacade.OP_BETTING_REWARD, new byte[0]),
              rewardReplies::add);
      check(handledReward, "0xAB57 in town must be handled");
      check(rewardReplies.size() == 1, "0xAB57 in town must emit reply");

      List<Packet> otherReplies = new ArrayList<>();
      boolean unhandled =
          L007UnifiedWiringFacade.tryHandleWave2Betting(
              fx.db, townSession, new Packet(0x1234, new byte[0]), otherReplies::add);
      check(!unhandled && otherReplies.isEmpty(), "unrelated opcode must return false");

      List<Packet> loginPushes = new ArrayList<>();
      L007UnifiedWiringFacade.pushBettingRewardStatusOnLogin(fx.dao, 1, loginPushes::add);
      check(
          loginPushes.size() == 1
              && loginPushes.get(0).opcode() == L007BettingProtocolHandler.OP_S2C_NOTICE_REWARD_STATUS,
          "login reward notice must emit 0x00A7");
    }
  }

  private static void testBettingAuditPatrolSummaryAndViolations() throws Exception {
    try (TestFixture fx = new TestFixture("l007-facade-audit-")) {
      int roundId = 801;
      long now = System.currentTimeMillis();
      L007BettingConservationEngine.openRound(
          fx.dao, roundId, now + 60_000L, 0, 1_000_000L, List.of(1, 2));
      L007BettingConservationEngine.placeBet(fx.dao, 1, roundId, 1, 100L);
      L007BettingConservationEngine.placeBet(fx.dao, 2, roundId, 2, 200L);
      L007BettingConservationEngine.settleRound(fx.dao, roundId, 1, "winner", now + 61_000L);

      int bettingChecked = 0;
      int violations = 0;
      try (Connection conn = fx.db.open()) {
        BettingAuditSummary clean = L007UnifiedWiringFacade.runBettingAuditPatrol(conn);
        bettingChecked = clean.checked();
        violations += clean.violations();
        check(clean.passed(), "clean settled round must pass audit patrol");
        check(bettingChecked == 1, "expected 1 checked round, got " + bettingChecked);
        check(violations == 0, "expected 0 violations on clean round");
      }

      // Trigger unauthorized legacy system:betting bypass on a second OPEN round
      L007BettingConservationEngine.openRound(
          fx.dao, 802, now + 60_000L, 0, 1_000_000L, List.of(1, 2));
      L007BettingConservationEngine.placeBet(fx.dao, 3, 802, 1, 500L);
      P12StockSaveBridge.claimBettingRewardAtomic(fx.dao, 3);

      try (Connection conn = fx.db.open()) {
        BettingAuditSummary flagged = L007UnifiedWiringFacade.runBettingAuditPatrol(conn);
        violations += flagged.violations();
        check(!flagged.passed(), "legacy system:betting bypass must fail audit patrol");
        check(flagged.legacyBypassCount() >= 1, "legacyBypassCount must be >= 1");
        check(violations >= 1, "accumulated violations must reflect bypass alert");
      }
    }
  }

  private static void testPartyAndMiniGameLifecycleCleanup() throws Exception {
    try (TestFixture fx = new TestFixture("l007-facade-pmg-")) {
      long now = System.currentTimeMillis();
      L007EscapePenaltyLedger.ensureSchema(fx.dao);

      long matchId = PartyMiniGameService.autoMatch(fx.dao, 1, "hero1", 1);
      long matchId2 = PartyMiniGameService.autoMatch(fx.dao, 2, "hero2", 1);
      check(matchId > 0L && matchId == matchId2, "both players should join same match");

      MiniGameLifecycleOutcome joined =
          L007UnifiedWiringFacade.onMiniGameLifecycleEvent(
              fx.db, MiniGameLifecycleEvent.MATCH_JOINED, matchId, 1L, now);
      check(joined.rewardEligible(), "fresh player should be reward eligible on join");

      PartyMiniGameService.setReady(fx.dao, matchId, 1, true);
      PartyMiniGameService.setReady(fx.dao, matchId, 2, true);
      PartyMiniGameService.startMatchDetailed(fx.dao, matchId, 1, now);

      L007PartySyncLifecycleGuard.DepartureOutcome departure =
          L007UnifiedWiringFacade.onPartyMemberRemoved(fx.db, null, 1L, true);
      check(departure.kicked(), "kicked flag must be preserved");
      check(departure.escapeResolution().escaped(), "mid-match kick/leave must record escape");

      check(
          !L007UnifiedWiringFacade.canClaimMiniGameReward(fx.db, 1L, now + 5_000L),
          "escaped player must be blocked during 60s cooldown");
      try (Connection conn = fx.db.open()) {
        check(
            !L007UnifiedWiringFacade.canClaimMiniGameRewardInTx(conn, 1L, now + 5_000L),
            "in-tx escape read check must block during 60s cooldown");
      }

      MiniGameLifecycleOutcome closed =
          L007UnifiedWiringFacade.onMiniGameLifecycleEvent(
              null, MiniGameLifecycleEvent.MATCH_SETTLED, matchId, 2L, now + 10_000L);
      check(closed.matchId() == matchId, "MATCH_SETTLED outcome should echo matchId");

      // Verify shield index was cleaned up (no active match cached for char 1)
      L007ActionAntiCheatShield.ShieldDecision decision =
          L007ActionAntiCheatShield.shared()
              .guardPacket(fx.dao, 1, PartyMiniGameService.OP_ACTION, new byte[4], now + 11_000L);
      check(!decision.allowed(), "departed character must not remain allowed in shield index");
    }
  }

  private static boolean waitForThreadState(String threadName, boolean expectedAlive, long timeoutMs)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      boolean alive = isThreadAlive(threadName);
      if (alive == expectedAlive) {
        return true;
      }
      Thread.sleep(20L);
    }
    return isThreadAlive(threadName) == expectedAlive;
  }

  private static boolean isThreadAlive(String threadName) {
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (threadName.equals(thread.getName()) && thread.isAlive()) {
        return true;
      }
    }
    return false;
  }

  private static Session makeSession(int charId, long accountId, String name, boolean inTown) {
    Session session = new Session("l007-facade-" + charId + "-" + inTown, null, null);
    session.characterId(charId);
    session.accountId(accountId);
    session.playerSerial(charId * 10);
    session.account(name);
    session.villageEntry(inTown);
    return session;
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L007UnifiedWiringFacadeTest failed: " + label);
    }
  }

  private static final class TestFixture implements AutoCloseable {
    final Path dir;
    final Database db;
    final P12WaveStateDao dao;

    TestFixture(String prefix) throws Exception {
      this.dir = Files.createTempDirectory(prefix);
      this.db = new Database(dir.resolve("test.db").toString(), SoloBalance.VANILLA);
      this.dao = new P12WaveStateDao(db);
      seedCharacters();
    }

    private void seedCharacters() throws Exception {
      exec(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 0,"
              + " name TEXT NOT NULL DEFAULT '', gold INTEGER NOT NULL DEFAULT 0,"
              + " dia INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0)");
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT OR REPLACE INTO game_character(id, account_id, name, gold) VALUES(?,?,?,?)")) {
        for (int i = 1; i <= 4; i++) {
          ps.setInt(1, i);
          ps.setLong(2, 1000L + i);
          ps.setString(3, "hero" + i);
          ps.setLong(4, 1_000_000L);
          ps.executeUpdate();
        }
      }
    }

    void exec(String sql) throws Exception {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(sql);
      }
    }

    @Override
    public void close() throws Exception {
      db.close();
      Files.walk(dir)
          .sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // temporary directory cleanup best-effort
                }
              });
    }
  }
}
