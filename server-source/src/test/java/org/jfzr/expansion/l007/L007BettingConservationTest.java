/* 【模块职责】验证 L007 选项白名单拒单、3 人均分粉尘零误差守恒、超限赔率封顶与遗留退本旁路检出。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中驱动 L007 引擎、巡检器与 P12StockSaveBridge 遗留方法并断言结果。
 * 【线程模型与不变量】单测独占临时库，覆盖 SETTLED/VOID、非法状态票据过滤与满钱包邮件回退兼容性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea -Djfzr.p12.stockSync=true org.jfzr.expansion.l007.L007BettingConservationTest 运行。
 */

package org.jfzr.expansion.l007;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l007.L007BettingAuditPatrol.AuditPatrolReport;
import org.jfzr.expansion.l007.L007BettingAuditPatrol.RoundConservationAudit;
import org.jfzr.expansion.l007.L007BettingConservationEngine.ClaimOutcome;
import org.jfzr.expansion.l007.L007BettingConservationEngine.SettlementSnapshot;
import org.jfzr.expansion.l007.L007BettingOddsAndOptionGuard.CappedPayoutQuote;
import org.jfzr.expansion.l007.L007BettingOddsAndOptionGuard.DisplayOddsQuote;
import org.jfzr.feature.P12StockSaveBridge;

public final class L007BettingConservationTest {
  private static int assertions;

  private L007BettingConservationTest() {}

  public static void main(String[] args) throws Exception {
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    testIllegalOptionIdsRejected();
    testThreeWayDustZeroErrorConservation();
    testOddsCapWithoutOverflowAndReserveConservation();
    testVoidRoundAndInvalidTicketFiltering();
    testLegacySystemBettingBypassDetectedByPatrol();
    testRollbackAndCrossDbWhitelistIsolation();
    testSoftDeletedCharacterRejected();
    System.out.println("PASS L007BettingConservationTest assertions=" + assertions);
  }

  private static void testIllegalOptionIdsRejected() throws Exception {
    try (TestFixture fx = new TestFixture("l007-opt-")) {
      L007BettingConservationEngine.openRound(
          fx.dao, 1001, System.currentTimeMillis() + 60_000L, 0, 1_000_000L, List.of(1, 2));
      check(!L007BettingOddsAndOptionGuard.isOptionAllowed(1001, -1), "optionId=-1 rejected");
      check(!L007BettingOddsAndOptionGuard.isOptionAllowed(1001, 0), "optionId=0 rejected");
      check(!L007BettingOddsAndOptionGuard.isOptionAllowed(1001, 999_999), "optionId=999999 rejected");
      check(L007BettingOddsAndOptionGuard.isOptionAllowed(1001, 1), "whitelisted option 1 allowed");

      expectRejection(
          () -> L007BettingOddsAndOptionGuard.requireAllowedRawOptionU32(0xFFFFFFFFL, 1001),
          "raw u32 0xFFFFFFFF rejected");
      expectRejection(
          () -> L007BettingConservationEngine.placeBet(fx.dao, 1, 1001, -1, 100L),
          "placeBet optionId=-1 rejected");
      expectRejection(
          () -> L007BettingConservationEngine.placeBet(fx.dao, 1, 1001, 0, 100L),
          "placeBet optionId=0 rejected");
      expectRejection(
          () -> L007BettingConservationEngine.placeBet(fx.dao, 1, 1001, 999_999, 100L),
          "placeBet optionId=999999 rejected");

      check(fx.goldOf(1) == 1_000_000L, "rejected bets must not debit character wallet");
      check(fx.scalar("SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 1001") == 0L,
          "rejected bets must not insert tickets");
    }
  }

  private static void testThreeWayDustZeroErrorConservation() throws Exception {
    try (TestFixture fx = new TestFixture("l007-dust-")) {
      int roundId = 2001;
      L007BettingConservationEngine.openRound(
          fx.dao, roundId, System.currentTimeMillis() + 60_000L, 0, 1_000_000L, List.of(1, 2));
      // 3 winners bet 100 each on option 1 (winPool = 300), 1 loser bets 700 on option 2 -> totalPool = 1000
      L007BettingConservationEngine.placeBet(fx.dao, 1, roundId, 1, 100L);
      L007BettingConservationEngine.placeBet(fx.dao, 2, roundId, 1, 100L);
      L007BettingConservationEngine.placeBet(fx.dao, 3, roundId, 1, 100L);
      L007BettingConservationEngine.placeBet(fx.dao, 4, roundId, 2, 700L);

      SettlementSnapshot snap =
          L007BettingConservationEngine.settleRound(fx.dao, roundId, 1, "TeamA", 1_000_000L);
      check(snap.totalPool() == 1000L, "totalPool is 1000");
      check(snap.feeCollected() == 0L, "feeCollected is 0");
      check(snap.plannedTotalPayout() == 999L, "3 winners get floor(1000/3)*3 = 999");
      check(snap.roundingDust() == 1L, "roundingDust is 1 gold");
      check(snap.oddsCapReserve() == 0L, "oddsCapReserve is 0");

      long dustBalance = fx.accountBalance(L007BettingConservationEngine.SYSTEM_BETTING_DUST_ACCOUNT);
      check(dustBalance == 1L, "1 gold dust transferred to system:betting_dust");

      // Audit before claims: unclaimedPlanned == 999, roundAccountNet == 999, error == 0
      AuditPatrolReport preClaim = L007BettingAuditPatrol.runPatrol(fx.dao);
      check(preClaim.passed(), "pre-claim audit patrol passes with zero error");
      RoundConservationAudit preRound = preClaim.roundAudits().get(0);
      check(preRound.conservationError() == 0L, "pre-claim conservation error is 0");
      check(preRound.unclaimedPlanned() == 999L, "pre-claim unclaimedPlanned is 999");
      check(preRound.roundAccountNet() == 999L, "pre-claim roundAccountNet is 999");
      check(preRound.dustTransferred() == 1L, "pre-claim dustTransferred is 1");

      // All 3 winners + 1 loser claim
      ClaimOutcome c1 = L007BettingConservationEngine.claimRoundOutcome(fx.dao, roundId, 1);
      ClaimOutcome c2 = L007BettingConservationEngine.claimRoundOutcome(fx.dao, roundId, 2);
      ClaimOutcome c3 = L007BettingConservationEngine.claimRoundOutcome(fx.dao, roundId, 3);
      ClaimOutcome c4 = L007BettingConservationEngine.claimRoundOutcome(fx.dao, roundId, 4);
      check(c1.paidGold() == 333L && c2.paidGold() == 333L && c3.paidGold() == 333L,
          "each winner receives 333 gold");
      check(c4.paidGold() == 0L, "loser receives 0 gold");

      AuditPatrolReport postClaim = L007BettingAuditPatrol.runPatrol(fx.dao);
      check(postClaim.passed() && postClaim.violations() == 0, "post-claim audit patrol passes");
      RoundConservationAudit postRound = postClaim.roundAudits().get(0);
      check(postRound.claimed() == 999L, "claimed is 999");
      check(postRound.unclaimedPlanned() == 0L, "unclaimedPlanned is 0");
      check(postRound.dustTransferred() == 1L, "dustTransferred is 1");
      check(postRound.roundAccountNet() == 0L, "roundAccountNet is strictly 0 after all claims");
      check(postRound.conservationError() == 0L, "final conservation error is strictly 0");
    }
  }

  private static void testOddsCapWithoutOverflowAndReserveConservation() throws Exception {
    // Pure BigInteger extreme odds & u32 non-truncation check
    long bigStake = 100_000_000L;
    long hugeDistributable = 50_000_000_000L; // 500x uncapped -> capped at 100x = 10,000,000,000 (> u32 max)
    CappedPayoutQuote bigQuote =
        L007BettingOddsAndOptionGuard.computeCappedTicketPayout(
            bigStake, hugeDistributable, bigStake, L007BettingOddsAndOptionGuard.DEFAULT_MAX_ODDS_BPS);
    check(bigQuote.capped(), "500x odds is capped at 100x");
    check(bigQuote.cappedPayout() == 10_000_000_000L, "capped payout is exact 10B without u32 truncation");
    check(bigQuote.exceedsU32(), "exceedsU32 flag accurately reports > 0xFFFFFFFF");
    check(bigQuote.oddsCapOverflow() == 40_000_000_000L, "overflow is exact 40B");
    check(L007BettingOddsAndOptionGuard.clampForU32Display(bigQuote.cappedPayout()) == 0xFFFFFFFFL,
        "display helper clamps only for u32 display");

    DisplayOddsQuote displayQuote =
        L007BettingOddsAndOptionGuard.computeDisplayOdds(
            1_000_000L, 1_000L, 500, L007BettingOddsAndOptionGuard.DEFAULT_MAX_ODDS_BPS);
    check(displayQuote.displayOnly(), "display odds quote is marked displayOnly");
    check(displayQuote.capped() && displayQuote.cappedOddsBps() == 1_000_000L,
        "display odds capped at 100x (1,000,000 bps)");

    // End-to-end DB test with 5% fee + 100x odds cap
    try (TestFixture fx = new TestFixture("l007-cap-")) {
      int roundId = 3001;
      L007BettingConservationEngine.openRound(
          fx.dao, roundId, System.currentTimeMillis() + 60_000L, 500, 1_000_000L, List.of(1, 2));
      // Winner bets 10 on option 1; loser bets 999,990 on option 2 -> totalPool = 1,000,000
      // 5% fee = 50,000, distributable = 950,000 -> uncapped payout = 950,000 (95,000x)
      // Capped at 100x -> cappedPayout = 1,000, oddsCapReserve = 949,000, roundingDust = 0
      L007BettingConservationEngine.placeBet(fx.dao, 1, roundId, 1, 10L);
      L007BettingConservationEngine.placeBet(fx.dao, 2, roundId, 2, 999_990L);

      SettlementSnapshot snap =
          L007BettingConservationEngine.settleRound(fx.dao, roundId, 1, "Underdog", 1_000_000L);
      check(snap.feeCollected() == 50_000L, "5% fee collected");
      check(snap.plannedTotalPayout() == 1_000L, "payout capped at 100x = 1,000");
      check(snap.oddsCapReserve() == 949_000L, "excess routed to oddsCapReserve");
      check(snap.roundingDust() == 0L, "roundingDust is 0");
      check(fx.accountBalance(L007BettingConservationEngine.SYSTEM_BETTING_FEE_ACCOUNT) == 50_000L,
          "system:betting_fee received 50,000");
      check(fx.accountBalance(L007BettingConservationEngine.SYSTEM_BETTING_RESERVE_ACCOUNT) == 949_000L,
          "system:betting_reserve received 949,000");

      ClaimOutcome winClaim = L007BettingConservationEngine.claimRoundOutcome(fx.dao, roundId, 1);
      check(winClaim.paidGold() == 1_000L, "winner paid exactly capped 1,000");

      AuditPatrolReport report = L007BettingAuditPatrol.runPatrol(fx.dao);
      check(report.passed() && report.violations() == 0, "capped odds round passes zero-error audit");
      RoundConservationAudit audit = report.roundAudits().get(0);
      check(audit.roundAccountNet() == 0L && audit.conservationError() == 0L,
          "capped odds roundAccountNet == 0 and error == 0");
    }
  }

  private static void testVoidRoundAndInvalidTicketFiltering() throws Exception {
    try (TestFixture fx = new TestFixture("l007-void-")) {
      int roundId = 4001;
      L007BettingConservationEngine.openRound(
          fx.dao, roundId, System.currentTimeMillis() + 60_000L, 500, 1_000_000L, List.of(1, 2));
      L007BettingConservationEngine.placeBet(fx.dao, 1, roundId, 1, 400L);
      L007BettingConservationEngine.placeBet(fx.dao, 2, roundId, 2, 600L);
      // Inject a cancelled/corrupt ticket row to ensure patrol ignores non-valid statuses
      fx.exec(
          "INSERT INTO p12_betting_ticket(character_id, round_id, option_id, stake, status, updated_at)"
              + " VALUES (3, 4001, 1, 99999, 'CANCELLED', 1)");

      SettlementSnapshot snap = L007BettingConservationEngine.voidRound(fx.dao, roundId);
      check("VOID".equals(snap.mode()), "round mode is VOID");
      check(snap.plannedTotalRefund() == 1000L, "VOID plannedTotalRefund equals totalPool");
      check(snap.feeCollected() == 0L && snap.roundingDust() == 0L, "VOID fee and dust are 0");

      ClaimOutcome r1 = L007BettingConservationEngine.claimRoundOutcome(fx.dao, roundId, 1);
      ClaimOutcome r2 = L007BettingConservationEngine.claimRoundOutcome(fx.dao, roundId, 2);
      check(r1.paidGold() == 400L && r2.paidGold() == 600L, "VOID full refunds disbursed");

      AuditPatrolReport report = L007BettingAuditPatrol.runPatrol(fx.dao);
      check(report.passed() && report.violations() == 0, "VOID round passes patrol and ignores CANCELLED ticket");
      RoundConservationAudit audit = report.roundAudits().get(0);
      check(audit.totalStake() == 1000L && audit.refunded() == 1000L && audit.roundAccountNet() == 0L,
          "VOID round audit exact conservation");
    }
  }

  private static void testLegacySystemBettingBypassDetectedByPatrol() throws Exception {
    try (TestFixture fx = new TestFixture("l007-bypass-")) {
      int roundId = 5001;
      L007BettingConservationEngine.openRound(
          fx.dao, roundId, System.currentTimeMillis() + 60_000L, 500, 1_000_000L, List.of(1, 2));
      L007BettingConservationEngine.placeBet(fx.dao, 1, roundId, 1, 500L);

      // Deliberately invoke legacy P12StockSaveBridge.claimBettingRewardAtomic on OPEN (unsettled) round
      var bypass = P12StockSaveBridge.claimBettingRewardAtomic(fx.dao, 1);
      check(bypass.applied(), "legacy P12StockSaveBridge.claimBettingRewardAtomic injected unsettled refund");

      // Also inject a historical system:betting bypass journal row and an orphan claimed ticket
      fx.exec(
          "INSERT INTO economy_ledger_tx(timestamp_ms, reason_opcode, request_key)"
              + " VALUES (1700000000000, 43863, 'legacy:system:betting:1')");
      long legacyTxId = fx.scalar("SELECT MAX(tx_id) FROM economy_ledger_tx");
      fx.exec(
          "INSERT INTO economy_double_entry_journal"
              + "(tx_id, timestamp_ms, source_account, sink_account, asset_type, item_uid,"
              + " delta_amount, reason_opcode, balance_after, pair_no, side) VALUES "
              + "(" + legacyTxId + ", 1700000000000, 'system:betting', 'character:2', 'GOLD', 0, -250, 43863, -250, 1, -1),"
              + "(" + legacyTxId + ", 1700000000000, 'system:betting', 'character:2', 'GOLD', 0, 250, 43863, 1000250, 1, 1)");
      fx.exec(
          "INSERT INTO p12_betting_ticket(character_id, round_id, option_id, stake, status, updated_at)"
              + " VALUES (3, 9999, 1, 300, 'CLAIMED', 1700000000000)");

      AuditPatrolReport report = L007BettingAuditPatrol.runPatrol(fx.dao);
      check(!report.passed(), "audit patrol MUST fail when legacy bypasses or orphan tickets occur");
      check(report.legacyBypassAlerts().size() >= 3, "all bypass and orphan alerts recorded");
      check(report.violations() >= 3, "violation count incremented for all alerts");

      var ticketKeyAlert =
          report.legacyBypassAlerts().stream()
              .filter(a -> a.reason().contains("bet:payout:ticket:"))
              .findFirst()
              .orElse(null);
      check(ticketKeyAlert != null, "alert flags request_key LIKE 'bet:payout:ticket:%'");
      check(
          "betting:round:5001".equals(ticketKeyAlert.sourceAccount())
              && "character:1".equals(ticketKeyAlert.sinkAccount())
              && ticketKeyAlert.amount() == 500L,
          "request_key alert captures betting:round source, sink character, and exact 500 gold");

      var legacyAccountAlert =
          report.legacyBypassAlerts().stream()
              .filter(a -> "system:betting".equals(a.sourceAccount()))
              .findFirst()
              .orElse(null);
      check(legacyAccountAlert != null, "alert flags historical source_account=system:betting");
      check(
          "character:2".equals(legacyAccountAlert.sinkAccount())
              && legacyAccountAlert.amount() == 250L,
          "historical alert captures sink character:2 and exact 250 gold");

      var orphanAlert =
          report.legacyBypassAlerts().stream()
              .filter(a -> a.reason().contains("Orphan") && "character:3".equals(a.sinkAccount()))
              .findFirst()
              .orElse(null);
      check(orphanAlert != null && orphanAlert.amount() == 300L,
          "LEFT JOIN catches orphan claimed ticket with missing round_id=9999");
    }
  }

  private static void testRollbackAndCrossDbWhitelistIsolation() throws Exception {
    try (TestFixture fx1 = new TestFixture("l007-iso1-");
        TestFixture fx2 = new TestFixture("l007-iso2-")) {
      // Rolled-back transaction must NOT pollute option whitelist cache or DB
      boolean rolledBack = false;
      try {
        fx1.dao.runAtomic(
            true,
            conn -> {
              L007BettingOddsAndOptionGuard.registerRoundOptionsInTx(conn, 6001, List.of(1, 2));
              throw new BusinessRejectionException("FORCE_ROLLBACK");
            });
      } catch (BusinessRejectionException expected) {
        rolledBack = true;
      }
      check(rolledBack, "forced rollback triggered");
      check(!L007BettingOddsAndOptionGuard.isOptionAllowed(fx1.db, 6001, 1),
          "rolled-back options must not appear in DB cache");
      try (Connection conn1 = fx1.db.open()) {
        check(!L007BettingOddsAndOptionGuard.isOptionAllowed(conn1, 6001, 1),
            "rolled-back options must not appear in SQLite");
      }

      // Cross-DB isolation: round 6002 registered on fx1 must NOT leak into fx2
      L007BettingConservationEngine.openRound(
          fx1.dao, 6002, System.currentTimeMillis() + 60_000L, 0, 1_000_000L, List.of(1, 2));
      check(L007BettingOddsAndOptionGuard.isOptionAllowed(fx1.db, 6002, 1),
          "fx1 sees its own committed options");
      check(!L007BettingOddsAndOptionGuard.isOptionAllowed(fx2.db, 6002, 1),
          "fx2 DB cache must not see fx1 options");
      try (Connection conn2 = fx2.db.open()) {
        check(!L007BettingOddsAndOptionGuard.isOptionAllowed(conn2, 6002, 1),
            "fx2 SQLite connection must not see fx1 options");
      }
    }
  }

  private static void testSoftDeletedCharacterRejected() throws Exception {
    try (TestFixture fx = new TestFixture("l007-softdel-")) {
      fx.exec("ALTER TABLE game_character ADD COLUMN delete_at TEXT");
      fx.exec("UPDATE game_character SET delete_at = datetime('now') WHERE id = 4");
      int roundId = 7001;
      L007BettingConservationEngine.openRound(
          fx.dao, roundId, System.currentTimeMillis() + 60_000L, 0, 1_000_000L, List.of(1, 2));

      // Soft-deleted character 4 cannot place bet
      expectRejection(
          () -> L007BettingConservationEngine.placeBet(fx.dao, 4, roundId, 1, 500L),
          "soft-deleted character rejected on placeBet");

      // Active character 1 places bet, wins, then gets soft-deleted before claim -> claim rejected
      L007BettingConservationEngine.placeBet(fx.dao, 1, roundId, 1, 500L);
      L007BettingConservationEngine.placeBet(fx.dao, 2, roundId, 2, 500L);
      L007BettingConservationEngine.settleRound(fx.dao, roundId, 1, "Hero1", 1_000_000L);
      fx.exec("UPDATE game_character SET delete_at = datetime('now') WHERE id = 1");
      expectRejection(
          () -> L007BettingConservationEngine.claimRoundOutcome(fx.dao, roundId, 1),
          "soft-deleted character rejected on claimRoundOutcome");
    }
  }

  private static void expectRejection(Runnable action, String label) {
    try {
      action.run();
      throw new AssertionError("Expected BusinessRejectionException for: " + label);
    } catch (BusinessRejectionException expected) {
      assertions++;
    }
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L007BettingConservationTest failed: " + label);
    }
  }

  private static final class TestFixture implements AutoCloseable {
    final Path dir;
    final Database db;
    final P12WaveStateDao dao;

    TestFixture(String prefix) throws Exception {
      L007BettingOddsAndOptionGuard.clearAllInMemoryOptions();
      this.dir = Files.createTempDirectory(prefix);
      this.db = new Database(dir.resolve("l007.db").toString(), SoloBalance.VANILLA);
      this.dao = new P12WaveStateDao(db);
      initStockCharacterTable();
      L007BettingConservationEngine.ensureSchema(dao);
    }

    private void initStockCharacterTable() throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
                + " name TEXT NOT NULL, gold INTEGER NOT NULL DEFAULT 0,"
                + " dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS character_inventory ("
                + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
                + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
                + " slot_key INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0,"
                + " stack_count INTEGER NOT NULL DEFAULT 1, item_id TEXT NOT NULL DEFAULT '')");
        for (int id = 1; id <= 4; id++) {
          st.execute(
              "INSERT INTO game_character(id, account_id, name, gold, dia, updated_at)"
                  + " VALUES (" + id + ", " + (100 + id) + ", 'Tester" + id + "', 1000000, 1000, datetime('now'))");
        }
      }
    }

    void exec(String sql) throws Exception {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(sql);
      }
    }

    long scalar(String sql) throws Exception {
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }

    long goldOf(int charId) throws Exception {
      return scalar("SELECT gold FROM game_character WHERE id = " + charId);
    }

    long accountBalance(String account) throws Exception {
      try (Connection conn = db.open()) {
        return L007BettingConservationEngine.queryAccountBalance(conn, account);
      }
    }

    @Override
    public void close() throws Exception {
      db.close();
      L007BettingOddsAndOptionGuard.clearAllInMemoryOptions();
    }
  }
}
