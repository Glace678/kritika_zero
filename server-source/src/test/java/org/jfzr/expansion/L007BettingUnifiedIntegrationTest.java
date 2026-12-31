/* 【模块职责】跨模块集成验证 L007 三组竞猜模块的守恒账本、VOID/VOID_REFUNDING 流局、封盘铁闸与 100x 展示赔率契约。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中协同驱动 ConservationEngine、RiskGateway、LifecycleEngine、ProtocolHandler 与 AuditPatrol。
 * 【线程模型与不变量】单测独占临时库与确定性时钟；校验 0%/5%/10% 抽水与 100x 封顶总账误差为 0、流局幂等退款 0 误报。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea -Djfzr.p12.stockSync=true org.jfzr.expansion.L007BettingUnifiedIntegrationTest 运行。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l007.L007BettingAuditPatrol;
import org.jfzr.expansion.l007.L007BettingAuditPatrol.AuditPatrolReport;
import org.jfzr.expansion.l007.L007BettingConservationEngine;
import org.jfzr.expansion.l007.L007BettingConservationEngine.ClaimOutcome;
import org.jfzr.expansion.l007.L007BettingConservationEngine.SettlementSnapshot;
import org.jfzr.expansion.l007.L007BettingLifecycleEngine;
import org.jfzr.expansion.l007.L007BettingOddsAndOptionGuard;
import org.jfzr.expansion.l007.L007BettingProtocolHandler;
import org.jfzr.expansion.l007.L007BettingProtocolHandler.ActivatedBettingEntry;
import org.jfzr.expansion.l007.L007BettingRiskGateway;
import org.jfzr.expansion.l007.L007BettingRiskGateway.BetPlacementResult;
import org.jfzr.expansion.l007.L007BettingRiskGateway.PayoutClaimResult;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L007BettingUnifiedIntegrationTest {
  private static int assertions;

  private L007BettingUnifiedIntegrationTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    testCrossModuleConservationWithFeeAndOddsCap();
    testRiskGatewayAndLifecycleSettlementAuditZeroViolations();
    testUnifiedVoidStateMachineBothEntrypoints();
    testUnifiedCloseLockAndEarlySettlementRejection();
    testUnderdogDisplayOddsCappedAt100x();
    System.out.println("PASS L007BettingUnifiedIntegrationTest assertions=" + assertions);
  }

  private static void testCrossModuleConservationWithFeeAndOddsCap() throws Exception {
    try (Fixture fx = new Fixture("l007-unify-cap-")) {
      int[] feeRates = {0, 500, 1000};
      for (int idx = 0; idx < feeRates.length; idx++) {
        int roundId = 7100 + idx;
        int feeBps = feeRates[idx];
        long closeAt = System.currentTimeMillis() + 60_000L;
        L007BettingConservationEngine.openRound(
            fx.dao, roundId, closeAt, feeBps, L007BettingOddsAndOptionGuard.DEFAULT_MAX_ODDS_BPS,
            List.of(1, 2));
        L007BettingConservationEngine.placeBet(fx.dao, 1, roundId, 1, 10L);
        L007BettingConservationEngine.placeBet(fx.dao, 2, roundId, 2, 999_990L);

        SettlementSnapshot snap =
            L007BettingConservationEngine.settleRound(
                fx.dao, roundId, 1, "Underdog", L007BettingOddsAndOptionGuard.DEFAULT_MAX_ODDS_BPS,
                closeAt);
        long expectedFee = 1_000_000L * feeBps / 10_000L;
        check(snap.feeCollected() == expectedFee, "fee collected matches " + feeBps + "bps");
        check(snap.plannedTotalPayout() == 1_000L, "100x capped payout is 1000");

        long goldBefore = fx.goldOf(1);
        Session winnerSession = new Session("win-" + roundId, null, null);
        winnerSession.characterId(1);
        Map<String, Object> overrides = new LinkedHashMap<>();
        boolean routed =
            L007BettingRiskGateway.routeBettingReward(
                fx.dao, 1, winnerSession,
                new Packet(P12EconomyService.OP_BETTING_REWARD, new byte[0]), overrides);
        check(routed && Boolean.TRUE.equals(overrides.get("IsSucceeded")),
            "RiskGateway.routeBettingReward succeeds after ConservationEngine.settleRound (" + feeBps + "bps)");
        check(fx.goldOf(1) == goldBefore + 1_000L, "winner received exact 100x capped payout");
      }

      AuditPatrolReport report = L007BettingAuditPatrol.runPatrol(fx.dao);
      check(report.passed() && report.violations() == 0,
          "AuditPatrol reports 0 violations across 0%/5%/10% fee + 100x capped rounds");
      check(report.roundsChecked() == 3, "all 3 rounds checked by AuditPatrol");
    }
  }

  private static void testRiskGatewayAndLifecycleSettlementAuditZeroViolations() throws Exception {
    try (Fixture fx = new Fixture("l007-unify-settle-")) {
      AtomicLong clock = new AtomicLong(100_000L);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);

      // Round 7201: opened, bet, closed, settled via RiskGateway (5% fee + 3-way dust)
      gateway.openBettingRound(fx.dao, 7201, 110_000L, 500);
      check(gateway.placeBet(fx.dao, 1, null, 1, 100L, 1L, "rg-1").accepted(), "char 1 bet");
      check(gateway.placeBet(fx.dao, 2, null, 1, 100L, 1L, "rg-2").accepted(), "char 2 bet");
      check(gateway.placeBet(fx.dao, 3, null, 1, 100L, 1L, "rg-3").accepted(), "char 3 bet");
      check(gateway.placeBet(fx.dao, 4, null, 2, 700L, 1L, "rg-4").accepted(), "char 4 bet");
      check(gateway.closeBettingRound(fx.dao, 7201), "close round 7201");
      clock.set(110_000L);
      gateway.settleBettingRound(fx.dao, 7201, 1, "TeamRG");

      AuditPatrolReport preClaim = L007BettingAuditPatrol.runPatrol(fx.dao);
      check(preClaim.passed() && preClaim.violations() == 0,
          "RiskGateway settlement passes AuditPatrol before claims");
      for (int charId = 1; charId <= 3; charId++) {
        PayoutClaimResult claim =
            gateway.claimPayoutOrRefund(fx.dao, charId, null, 7201, 2L, "rg-claim-" + charId);
        check(claim.claimed() && claim.payoutGold() == 316L, "winner " + charId + " gets floor(950/3)=316");
      }

      // Round 7202: settled via LifecycleEngine (10% fee + 100x cap)
      try (L007BettingLifecycleEngine lifecycle = new L007BettingLifecycleEngine(fx.dao, clock::get, null)) {
        clock.set(120_000L);
        check(lifecycle.openRound(7202, 120_000L, 130_000L, 1000), "open round 7202");
        check(gateway.placeBet(fx.dao, 1, null, 1, 10L, 3L, "lc-1").accepted(), "underdog bet");
        check(gateway.placeBet(fx.dao, 2, null, 2, 999_990L, 3L, "lc-2").accepted(), "favorite bet");
        var outcome = lifecycle.settleRound(7202, 1, "TeamLC", 130_000L);
        check(outcome.transitioned(), "LifecycleEngine atomically closes and settles at closeAt");
        PayoutClaimResult lcClaim = gateway.claimPayoutOrRefund(fx.dao, 1, null, 7202, 4L, "lc-claim-1");
        check(lcClaim.claimed() && lcClaim.payoutGold() == 1_000L, "LifecycleEngine 100x capped claim = 1000");
      }

      AuditPatrolReport postAll = L007BettingAuditPatrol.runPatrol(fx.dao);
      check(postAll.passed() && postAll.violations() == 0,
          "AuditPatrol passes with 0 violations for both RiskGateway and LifecycleEngine settlements");
    }
  }

  private static void testUnifiedVoidStateMachineBothEntrypoints() throws Exception {
    try (Fixture fx = new Fixture("l007-unify-void-")) {
      AtomicLong clock = new AtomicLong(200_000L);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);

      // Path A: LifecycleEngine.voidRound -> VOID_REFUNDING -> RiskGateway + ConservationEngine claims
      try (L007BettingLifecycleEngine lifecycle = new L007BettingLifecycleEngine(fx.dao, clock::get, null)) {
        check(lifecycle.openRound(7301, 200_000L, 260_000L, 500), "open round 7301");
        long g1Before = fx.goldOf(1);
        long g2Before = fx.goldOf(2);
        check(gateway.placeBet(fx.dao, 1, null, 1, 1_000L, 1L, "v1-1").accepted(), "char 1 bet 7301");
        check(gateway.placeBet(fx.dao, 2, null, 2, 2_000L, 1L, "v1-2").accepted(), "char 2 bet 7301");

        var voidA = lifecycle.voidRound(7301, "CANCEL_A", 210_000L);
        check(voidA.transitioned(), "LifecycleEngine voidRound 7301");
        check(L007BettingProtocolHandler.hasAcquireableReward(fx.dao, 1), "char 1 red-dot true in VOID_REFUNDING");
        check(L007BettingProtocolHandler.hasAcquireableReward(fx.dao, 2), "char 2 red-dot true in VOID_REFUNDING");

        // Char 1 refunds via RiskGateway; AuditPatrol must report 0 false alerts during VOID_REFUNDING
        PayoutClaimResult r1 = gateway.claimPayoutOrRefund(fx.dao, 1, null, 7301, 2L, "v1-r1");
        check(r1.claimed() && r1.payoutGold() == 1_000L, "RiskGateway refunds VOID_REFUNDING ticket");
        check(!gateway.claimPayoutOrRefund(fx.dao, 1, null, 7301, 3L, "v1-r1-dup").claimed(),
            "RiskGateway repeat void refund is idempotent");
        AuditPatrolReport midPatrol = L007BettingAuditPatrol.runPatrol(fx.dao);
        check(midPatrol.passed() && midPatrol.violations() == 0 && midPatrol.legacyBypassAlerts().isEmpty(),
            "AuditPatrol reports 0 false alerts during VOID_REFUNDING partial refund");

        // Char 2 refunds via ConservationEngine -> transitions VOID_REFUNDING -> VOID
        ClaimOutcome r2 = L007BettingConservationEngine.claimRoundOutcome(fx.dao, 7301, 2);
        check(r2.paidGold() == 2_000L, "ConservationEngine refunds VOID_REFUNDING ticket");
        ClaimOutcome r2Dup = L007BettingConservationEngine.claimRoundOutcome(fx.dao, 7301, 2);
        check(r2Dup.paidGold() == 0L, "ConservationEngine repeat void refund is idempotent");
        check(fx.goldOf(1) == g1Before && fx.goldOf(2) == g2Before, "balances restored on Path A");
        check("VOID".equals(fx.scalarStr("SELECT state FROM p12_betting_round WHERE round_id = 7301")),
            "round 7301 finalized to VOID");
        check(!L007BettingProtocolHandler.hasAcquireableReward(fx.dao, 1)
            && !L007BettingProtocolHandler.hasAcquireableReward(fx.dao, 2),
            "red-dot false after Path A refunds");

        // Path B: ConservationEngine.voidRound -> VOID -> RiskGateway + ConservationEngine + LifecycleEngine claims
        long g1b = fx.goldOf(1);
        long g2b = fx.goldOf(2);
        long g3b = fx.goldOf(3);
        long closeAtB = System.currentTimeMillis() + 60_000L;
        L007BettingConservationEngine.openRound(
            fx.dao, 7302, closeAtB, 500, L007BettingOddsAndOptionGuard.DEFAULT_MAX_ODDS_BPS, List.of(1, 2));
        L007BettingConservationEngine.placeBet(fx.dao, 1, 7302, 1, 400L);
        L007BettingConservationEngine.placeBet(fx.dao, 2, 7302, 2, 600L);
        L007BettingConservationEngine.placeBet(fx.dao, 3, 7302, 1, 800L);

        SettlementSnapshot voidB = L007BettingConservationEngine.voidRound(fx.dao, 7302);
        check("VOID".equals(voidB.mode()), "ConservationEngine.voidRound sets VOID");
        check(L007BettingProtocolHandler.hasAcquireableReward(fx.dao, 1)
            && L007BettingProtocolHandler.hasAcquireableReward(fx.dao, 2)
            && L007BettingProtocolHandler.hasAcquireableReward(fx.dao, 3),
            "ProtocolHandler.hasAcquireableReward returns true for VOID round");

        PayoutClaimResult b1 = gateway.claimPayoutOrRefund(fx.dao, 1, null, 7302, 5L, "v2-r1");
        check(b1.claimed() && b1.payoutGold() == 400L, "RiskGateway refunds ConservationEngine VOID");
        ClaimOutcome b2 = L007BettingConservationEngine.claimRoundOutcome(fx.dao, 7302, 2);
        check(b2.paidGold() == 600L, "ConservationEngine refunds its own VOID");
        long b3 = lifecycle.claimVoidRefund(7302, 3, 220_000L);
        check(b3 == 800L, "LifecycleEngine refunds VOID round");
        check(lifecycle.claimVoidRefund(7302, 3, 221_000L) == 0L, "LifecycleEngine repeat void refund is 0");
        check(fx.goldOf(1) == g1b && fx.goldOf(2) == g2b && fx.goldOf(3) == g3b, "balances restored on Path B");
      }

      AuditPatrolReport finalPatrol = L007BettingAuditPatrol.runPatrol(fx.dao);
      check(finalPatrol.passed() && finalPatrol.violations() == 0,
          "AuditPatrol reports 0 violations after both VOID entrypoints");
    }
  }

  private static void testUnifiedCloseLockAndEarlySettlementRejection() throws Exception {
    try (Fixture fx = new Fixture("l007-unify-lock-")) {
      AtomicLong clock = new AtomicLong(500_000L);
      L007BettingRiskGateway gateway = new L007BettingRiskGateway(clock::get);
      try (L007BettingLifecycleEngine lifecycle = new L007BettingLifecycleEngine(fx.dao, clock::get, null)) {
        // 1) close_at = 0 rejected across all 3 modules
        expectRejection(() -> gateway.openBettingRound(fx.dao, 7401, 0L, 500), "RiskGateway close_at=0");
        expectRejection(() -> lifecycle.openRound(7401, 500_000L, 0L, 500), "LifecycleEngine close_at=0");
        expectRejection(
            () -> L007BettingConservationEngine.openRound(fx.dao, 7401, 0L, 500, 1_000_000L, List.of(1, 2)),
            "ConservationEngine close_at=0");

        // 2) Early settlement (txNow < close_at) rejected across all 3 modules
        gateway.openBettingRound(fx.dao, 7402, 560_000L, 500);
        check(gateway.closeBettingRound(fx.dao, 7402), "close 7402 early");
        clock.set(559_999L);
        expectRejection(() -> gateway.settleBettingRound(fx.dao, 7402, 1, "EarlyRG"),
            "RiskGateway early settle before close_at");

        check(lifecycle.openRound(7403, 500_000L, 560_000L, 500), "open 7403");
        expectRejection(() -> lifecycle.settleRound(7403, 1, "EarlyLC", 559_999L),
            "LifecycleEngine early settle before close_at");

        long openC = System.currentTimeMillis();
        long closeC = openC + 60_000L;
        L007BettingConservationEngine.openRound(fx.dao, 7404, openC, closeC, 500, 1_000_000L, List.of(1, 2));
        expectRejection(
            () -> L007BettingConservationEngine.settleRound(fx.dao, 7404, 1, "EarlyCE", 1_000_000L, closeC - 1L),
            "ConservationEngine early settle before close_at");

        // 3) Dirty close_at = 0 row rejected for bet placement in ConservationEngine & RiskGateway
        fx.exec("UPDATE p12_betting_round SET close_at = 0 WHERE round_id = 7404");
        expectRejection(
            () -> L007BettingConservationEngine.placeBet(fx.dao, 1, 7404, 1, 100L),
            "ConservationEngine rejects bet when close_at = 0");
        BetPlacementResult dirtyRes = gateway.placeBet(fx.dao, 1, null, 1, 100L, 9L, "dirty-0");
        check(!dirtyRes.accepted(), "RiskGateway rejects bet when close_at = 0");
      }
    }
  }

  private static void testUnderdogDisplayOddsCappedAt100x() throws Exception {
    try (Fixture fx = new Fixture("l007-unify-odds-")) {
      double capped = L007BettingProtocolHandler.computeOptionOdds(1_000_000L, 500, 10L);
      check(Math.abs(capped - 100.0) < 1e-9, "computeOptionOdds caps 95000x underdog at 100.0");

      long closeAt = System.currentTimeMillis() + 60_000L;
      L007BettingConservationEngine.openRound(
          fx.dao, 7501, closeAt, 500, L007BettingOddsAndOptionGuard.DEFAULT_MAX_ODDS_BPS, List.of(1, 2));
      L007BettingConservationEngine.placeBet(fx.dao, 1, 7501, 1, 10L);
      L007BettingConservationEngine.placeBet(fx.dao, 2, 7501, 2, 999_990L);

      Packet pkt = L007BettingProtocolHandler.handleActivatedBettingList(fx.dao);
      List<ActivatedBettingEntry> entries =
          L007BettingProtocolHandler.decodeActivatedBettingList(pkt.body());
      check(entries.size() == 1, "0x5C6E returns 1 active round");
      check(entries.get(0).maxEstimatedOdds() <= 100.0 && Math.abs(entries.get(0).maxEstimatedOdds() - 100.0) < 1e-9,
          "0x5C6E maxEstimatedOdds capped at exactly 100.0");
    }
  }

  private static void expectRejection(Runnable action, String label) {
    try {
      action.run();
      throw new AssertionError("Expected BusinessRejectionException: " + label);
    } catch (BusinessRejectionException expected) {
      assertions++;
    }
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L007BettingUnifiedIntegrationTest failed: " + label);
    }
  }

  private static final class Fixture implements AutoCloseable {
    final Path dir;
    final Database db;
    final P12WaveStateDao dao;

    Fixture(String prefix) throws Exception {
      L007BettingOddsAndOptionGuard.clearAllInMemoryOptions();
      this.dir = Files.createTempDirectory(prefix);
      this.db = new Database(dir.resolve("l007.db").toString(), SoloBalance.VANILLA);
      this.dao = new P12WaveStateDao(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 0,"
                + " name TEXT NOT NULL DEFAULT '', gold INTEGER NOT NULL DEFAULT 0,"
                + " dia INTEGER NOT NULL DEFAULT 0, delete_at TEXT, updated_at TEXT)");
        for (int id = 1; id <= 4; id++) {
          st.execute(
              "INSERT INTO game_character(id, account_id, name, gold, dia, delete_at, updated_at)"
                  + " VALUES (" + id + ", " + (100 + id) + ", 'U" + id + "', 10000000, 1000, NULL, datetime('now'))");
        }
      }
      L007BettingConservationEngine.ensureSchema(dao);
    }

    void exec(String sql) throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(sql);
      }
    }

    long goldOf(int charId) throws Exception {
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
        ps.setInt(1, charId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getLong(1) : 0L;
        }
      }
    }

    String scalarStr(String sql) throws Exception {
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }

    @Override
    public void close() throws Exception {
      db.close();
      L007BettingOddsAndOptionGuard.clearAllInMemoryOptions();
    }
  }
}
