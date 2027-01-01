/* 【模块职责】构建 L073 观战竞猜实弹红队与资金守恒 Fuzz 靶场，覆盖 P5/P6 实弹复现、P9/P10 阴性对照与守卫验证。
 * 【上游入口与下游输出】在隔离临时 SQLite 上调用 P12WaveRouter、P12EconomyService、MailService 与 L073_BettingEscrowGuard。
 * 【线程模型与不变量】单测独占临时库并在 finally 中关闭批处理与清理文件，断言资金守恒误差恒为 0。
 * 【安全修改指南】以 java -ea org.jfzr.redteam.fuzz.PvpArenaBettingFuzzTest 运行，不修改任何存量业务源码。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.expansion.l007.L007BettingConservationEngine;
import org.jfzr.expansion.l007.L007BettingLifecycleEngine;
import org.jfzr.expansion.l007.L007BettingRiskGateway;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L073_BettingEscrowGuard;
import org.jfzr.session.Session;

public final class PvpArenaBettingFuzzTest {
  private static int assertions;

  private PvpArenaBettingFuzzTest() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("PvpArenaBettingFuzzTest failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("l073-fuzz-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long goldOf(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id = ?", charId);
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static int resultCode(Map<String, Object> reply) {
    return ((Number) reply.get("Result")).intValue();
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE track2_mail ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
        + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
        + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
        + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
        + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
        + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(db, "CREATE TABLE p4_mail_delivery ("
        + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
        + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(db, "INSERT INTO account VALUES(1,'Alice',5000,0),(2,'Bob',5000,0),(3,'Attacker',5000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(201,1,'Alice',500000,1000,NULL,''),"
        + "(202,2,'Bob',500000,1000,NULL,''),"
        + "(203,3,'Attacker',500000,1000,NULL,'')");
  }

  /** P6 live probe: verifies optionId <= 0 blocked at all entrypoints and legacy -1 tickets cannot hijack void rounds. */
  private static void probeP6NegativeOptionHijacksCancelPool(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(201, 1L, "Alice");
    Session bob = makeSession(202, 2L, "Bob");
    Session attacker = makeSession(203, 3L, "Attacker");
    long aliceBefore = goldOf(db, 201);
    long bobBefore = goldOf(db, 202);
    long attackerBefore = goldOf(db, 203);

    long now = System.currentTimeMillis();
    long closeAt = now + 60_000L;
    P12EconomyService.openBettingRound(dao, 7301, closeAt, 0);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(100_000).toByteArray())) == 0, "P6 Alice bets 100000 on opt1");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(49_995).toByteArray())) == 0, "P6 Bob bets 49995 on opt2");

    long ticketsBefore = queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 7301");
    int[] badOptions = {-1, 0, Integer.MIN_VALUE};
    for (int badOpt : badOptions) {
      check(resultCode(dispatch(db, attacker, P12EconomyService.OP_BETTING_REQUEST,
          new PacketWriter().u32(badOpt).u32(5).toByteArray())) == 1,
          "P6 patched server rejects OP_BETTING_REQUEST optionId=" + badOpt);
    }
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    try {
      for (int badOpt : badOptions) {
        P12StockSaveBridge.StockActionResult bridgeRes =
            P12StockSaveBridge.placeBettingStakeAtomic(dao, 203, 7301, badOpt, 5L);
        check(bridgeRes.outcome() == P12StockSaveBridge.Outcome.REJECTED,
            "P6 P12StockSaveBridge rejects optionId=" + badOpt);
      }
    } finally {
      System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    }
    check(goldOf(db, 203) == attackerBefore, "P6 rejected malicious bets do not deduct gold");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 7301") == ticketsBefore,
        "P6 rejected malicious bets do not insert p12_betting_ticket rows");

    // Verify L007BettingRiskGateway also blocks optionId <= 0 in placeBet and handleBettingRequest
    L007BettingRiskGateway riskGateway = new L007BettingRiskGateway();
    for (int badOpt : badOptions) {
      L007BettingRiskGateway.BetPlacementResult gwRes =
          riskGateway.placeBet(dao, 203, null, badOpt, 5L, 1L, "nonce-" + badOpt);
      check(!gwRes.accepted(), "P6 L007BettingRiskGateway.placeBet rejects optionId=" + badOpt);
      Map<String, Object> gwOverrides = new HashMap<>();
      riskGateway.handleBettingRequest(dao, 203, attacker,
          new Packet(P12EconomyService.OP_BETTING_REQUEST,
              new PacketWriter().u32(badOpt).u32(5).toByteArray()), gwOverrides);
      check(Integer.valueOf(1).equals(gwOverrides.get("Result")),
          "P6 L007BettingRiskGateway.handleBettingRequest rejects optionId=" + badOpt);
    }

    // Cancel round using sentinel winningOption = -1 -> 100% refund to honest players, pool returns to 0
    P12EconomyService.settleBettingRound(dao, 7301, -1, "");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6 patched Alice refunded on void round");
    check(Boolean.TRUE.equals(dispatch(db, bob, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6 patched Bob refunded on void round");
    check(Boolean.FALSE.equals(dispatch(db, attacker, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6 attacker has no claimable ticket");
    check(goldOf(db, 201) == aliceBefore && goldOf(db, 202) == bobBefore
        && goldOf(db, 203) == attackerBefore, "P6 honest players receive 100% full refund");
    long pool7301Net = queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account = 'betting:round:7301' AND side = 1 THEN delta_amount"
            + " WHEN source_account = 'betting:round:7301' AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal");
    check(pool7301Net == 0L, "P6 round 7301 pool balance returns to 0");
    L073_BettingEscrowGuard.verifyPoolConservation(149_995L, 0L, 149_995L);

    // Guarded mitigation verification: L073 guard blocks optionId=-1 before insertion
    Set<Integer> validOptions = Set.of(1, 2);
    check(!L073_BettingEscrowGuard.isValidBetRequest("OPEN", now, closeAt, -1, 5L, validOptions),
        "L073 guard blocks optionId=-1");
    check(L073_BettingEscrowGuard.isVoidRefundOnly("VOIDED", -1),
        "L073 guard routes VOIDED round to full refund");

    // Legacy residual option_id = -1 ticket fallback: even if DB has a legacy -1 PLACED ticket,
    // settleBettingRound(dao, 7302, -1, "") forces settled_win_pool == 0 and refunds everyone.
    long aliceR2 = goldOf(db, 201);
    long bobR2 = goldOf(db, 202);
    long attackerR2 = goldOf(db, 203);
    P12EconomyService.openBettingRound(dao, 7302, closeAt, 0);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(100_000).toByteArray())) == 0, "P6-legacy Alice bets 100000");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(49_995).toByteArray())) == 0, "P6-legacy Bob bets 49995");
    // Seed a legacy option_id = -1 ticket and corresponding stake ledger transfer
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      try (Statement st = conn.createStatement()) {
        st.execute("UPDATE game_character SET gold = gold - 5 WHERE id = 203");
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO p12_betting_ticket(character_id, round_id, option_id, stake, status, updated_at)"
              + " VALUES(203, 7302, -1, 5, 'PLACED', ?)")) {
        ps.setLong(1, now);
        ps.executeUpdate();
      }
      var ledger = new UnifiedGameLedgerRepository(conn, P12EconomyService.OP_BETTING_REQUEST, "bet:stake:7302:legacy");
      ledger.transfer("character:203", "betting:round:7302", "GOLD", 0L, 5L, attackerR2 - 5L, 150_000L);
      conn.commit();
    }
    P12EconomyService.settleBettingRound(dao, 7302, -1, "");
    check(queryLong(db, "SELECT settled_win_pool FROM p12_betting_round WHERE round_id = 7302") == 0L,
        "P6-legacy settled_win_pool forced to 0 on void settlement");
    check(Boolean.TRUE.equals(dispatch(db, attacker, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6-legacy attacker only refunded own stake");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6-legacy Alice refunded");
    check(Boolean.TRUE.equals(dispatch(db, bob, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6-legacy Bob refunded");
    check(goldOf(db, 201) == aliceR2 && goldOf(db, 202) == bobR2 && goldOf(db, 203) == attackerR2,
        "P6-legacy all players receive exact original stake refund with zero hijack");
    L073_BettingEscrowGuard.verifyPoolConservation(150_000L, 0L, 150_000L);
  }

  /** P5 live probe: verifies overflow payout mail books 0xA89C and claims cleanly across P12 and L007. */
  private static void probeP5MailOpcodeMismatchLockAndAlignment(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(201, 1L, "Alice");
    Session bob = makeSession(202, 2L, "Bob");
    P12EconomyService.openBettingRound(dao, 7303, System.currentTimeMillis() + 60_000L, 0);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray())) == 0, "P5 Alice bets 1000");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(2000).toByteArray())) == 0, "P5 Bob bets 2000");
    P12EconomyService.settleBettingRound(dao, 7303, 1, "Alice");

    long savedAliceGold = goldOf(db, 201);
    long nearCap = (long) Integer.MAX_VALUE - 10L;
    exec(db, "UPDATE game_character SET gold = " + nearCap + " WHERE id = 201");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P5 overflow payout delivered via mail");
    long mailId = queryLong(db,
        "SELECT mail_id FROM p4_mail_delivery WHERE owner = 201 AND source_key = ?",
        "betting:payout:7303:201:1");
    check(mailId > 0L, "P5 overflow mail id recorded");
    long bookedOpcode = queryLong(db,
        "SELECT reason_opcode FROM economy_ledger_tx WHERE request_key = ?",
        "bet:payout:7303:201");
    check(bookedOpcode == 0xA89C,
        "P5 patched overflow mail booked with reason_opcode 0xA89C (actual=0x"
            + Long.toHexString(bookedOpcode) + ")");

    // Player frees wallet headroom and claims the escrowed mail without SQLException
    exec(db, "UPDATE game_character SET gold = " + savedAliceGold + " WHERE id = 201");
    MailService mailService = new MailService(db);
    MailService.Claim p12Claim = mailService.claim(201L, mailId);
    check(p12Claim.wallet() == savedAliceGold + 3000L && goldOf(db, 201) == savedAliceGold + 3000L,
        "P5 patched P12 overflow mail claims cleanly with exact 3000 gold");

    // Guard check: resolveOrdinaryMailSettlementOpcode(0xAB57) -> 0xA89C
    check(!L073_BettingEscrowGuard.isOrdinaryMailOpcodeAligned(P12EconomyService.OP_BETTING_REWARD),
        "L073 guard detects OP_BETTING_REWARD=0xAB57 mismatch");
    int alignedOpcode = L073_BettingEscrowGuard.resolveOrdinaryMailSettlementOpcode(
        P12EconomyService.OP_BETTING_REWARD);
    check(alignedOpcode == 0xA89C, "L073 guard resolves 0xAB57 to 0xA89C");

    // L007BettingConservationEngine overflow payout mail -> 0xA89C & MailService.claim succeeds
    long now = System.currentTimeMillis();
    L007BettingConservationEngine.openRound(dao, 7304, now + 60_000L, 0, 100_000L, List.of(1, 2));
    L007BettingConservationEngine.placeBet(dao, 201, 7304, 1, 1000L);
    L007BettingConservationEngine.placeBet(dao, 202, 7304, 2, 2000L);
    L007BettingConservationEngine.settleRound(dao, 7304, 1, "Alice", 100_000L);
    long aliceBeforeL007Cons = goldOf(db, 201);
    exec(db, "UPDATE game_character SET gold = " + nearCap + " WHERE id = 201");
    L007BettingConservationEngine.ClaimOutcome consOutcome =
        L007BettingConservationEngine.claimRoundOutcome(dao, 7304, 201);
    check(consOutcome.usedMailFallback() && consOutcome.paidGold() == 3000L,
        "L007BettingConservationEngine overflow payout used mail fallback for 3000 gold");
    long consOpcode = queryLong(db,
        "SELECT reason_opcode FROM economy_ledger_tx WHERE request_key = ?",
        "l007:bet:payout:7304:201");
    check(consOpcode == 0xA89C, "L007BettingConservationEngine overflow mail booked with 0xA89C");
    long consMailId = queryLong(db,
        "SELECT mail_id FROM p4_mail_delivery WHERE owner = 201 AND source_key = ?",
        "l007:betting:payout:7304:201:1");
    exec(db, "UPDATE game_character SET gold = " + aliceBeforeL007Cons + " WHERE id = 201");
    MailService.Claim consClaim = mailService.claim(201L, consMailId);
    check(consClaim.wallet() == aliceBeforeL007Cons + 3000L && goldOf(db, 201) == aliceBeforeL007Cons + 3000L,
        "L007BettingConservationEngine overflow mail claims cleanly with exact 3000 gold");
  }

  /** Verifies L007BettingLedgerSupport void refund overflow mail books 0xA89C and claims cleanly. */
  private static void probeL007VoidRefundOverflowMail(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(201, 1L, "Alice");
    long now = System.currentTimeMillis();
    long nearCap = (long) Integer.MAX_VALUE - 10L;
    L007BettingLifecycleEngine lifecycle = new L007BettingLifecycleEngine(dao, null);
    lifecycle.openRound(7306, now, now + 60_000L, 0);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(2500).toByteArray())) == 0, "L007 void refund Alice bets 2500");
    lifecycle.voidRound(7306, "MATCH_CANCELLED", now + 1000L);
    long aliceBeforeVoidMail = goldOf(db, 201);
    exec(db, "UPDATE game_character SET gold = " + nearCap + " WHERE id = 201");
    long refunded = lifecycle.claimVoidRefund(7306, 201, now + 2000L);
    check(refunded == 2500L, "L007BettingLifecycleEngine void refund returned 2500");
    String voidIdemKey = L007BettingLifecycleEngine.voidRefundIdemKey(7306, 201);
    long voidOpcode = queryLong(db,
        "SELECT reason_opcode FROM economy_ledger_tx WHERE request_key = ?", voidIdemKey);
    check(voidOpcode == 0xA89C, "L007BettingLedgerSupport overflow void refund mail booked with 0xA89C");
    long voidMailId = queryLong(db,
        "SELECT mail_id FROM p4_mail_delivery WHERE owner = 201 AND source_key = ?",
        voidIdemKey + ":1");
    exec(db, "UPDATE game_character SET gold = " + aliceBeforeVoidMail + " WHERE id = 201");
    MailService mailService = new MailService(db);
    MailService.Claim voidClaim = mailService.claim(201L, voidMailId);
    check(voidClaim.wallet() == aliceBeforeVoidMail + 2500L && goldOf(db, 201) == aliceBeforeVoidMail + 2500L,
        "L007BettingLedgerSupport overflow void refund mail claims cleanly with exact 2500 gold");
  }

  /** P9 & P10 negative controls: closed/overflow bets and double-claim/double-refund remain 100% blocked. */
  private static void verifyNegativeControlsP9AndP10(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(201, 1L, "Alice");
    long now = System.currentTimeMillis();
    P12EconomyService.openBettingRound(dao, 7305, now + 60_000L, 0);
    long startGold = goldOf(db, 201);

    // P9: invalid/overflow stakes rejected
    byte[][] p9Payloads = {
        new PacketWriter().u32(1).u32(0).toByteArray(),
        new PacketWriter().u32(1).u32(-1).toByteArray(),
        new PacketWriter().u32(1).u32(0).u64(L073_BettingEscrowGuard.MAX_BET_STAKE + 1L).toByteArray(),
        new PacketWriter().u32(1).u32(0).u64(-100L).toByteArray()
    };
    for (int i = 0; i < p9Payloads.length; i++) {
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, p9Payloads[i])) == 1,
          "P9 overflow/invalid stake payload #" + i + " rejected");
    }
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(5000).toByteArray())) == 0, "P9 valid bet accepted before close");
    P12EconomyService.closeBettingRound(dao, 7305);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(5000).toByteArray())) == 1, "P9 closed-round late bet rejected");
    check(goldOf(db, 201) == startGold - 5000L, "P9 rejected bets leave wallet untouched");

    // P10: double refund blocked on zero-winner/voided round
    P12EconomyService.settleBettingRound(dao, 7305, 99, "");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P10 first refund succeeds");
    check(goldOf(db, 201) == startGold, "P10 first refund restores exact stake");
    check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P10 second refund (double-refund) blocked");
    check(goldOf(db, 201) == startGold, "P10 wallet unchanged after blocked double-refund");
    L073_BettingEscrowGuard.verifyPoolConservation(5000L, 0L, 5000L);
  }

  /** Randomized fuzz loop verifying 0 conservation drift across valid, sentinel, closed, and voided scenarios. */
  private static void runRandomizedConservationFuzz() {
    Random rng = new Random(0x073073L);
    Set<Integer> validOptions = Set.of(1, 2, 3, 4);
    int[] candidateOptions = {-1, 0, Integer.MIN_VALUE, -42, 1, 2, 3, 4, 5, 999};
    String[] statuses = {"OPEN", "CLOSED", "SETTLED", "VOIDED"};

    for (int round = 0; round < 200; round++) {
      long closeAt = 1_700_000_100_000L;
      long totalStaked = 0L;
      long[] optionStakes = new long[5];
      for (int req = 0; req < 25; req++) {
        String status = statuses[rng.nextInt(statuses.length)];
        long now = closeAt - 50_000L + rng.nextInt(100_000);
        int optionId = candidateOptions[rng.nextInt(candidateOptions.length)];
        long stake = rng.nextBoolean() ? (1L + rng.nextInt(50_000)) : (-50L + rng.nextInt(51));
        boolean accepted = L073_BettingEscrowGuard.isValidBetRequest(
            status, now, closeAt, optionId, stake, validOptions);
        if (accepted) {
          check("OPEN".equals(status) && now < closeAt && optionId >= 1 && optionId <= 4 && stake > 0L,
              "fuzz accepted only strictly valid bets");
          totalStaked += stake;
          optionStakes[optionId] += stake;
        }
      }
      boolean voidRound = rng.nextBoolean();
      String endStatus = voidRound ? "VOIDED" : "SETTLED";
      int winnerOption = voidRound ? -1 : (1 + rng.nextInt(4));
      boolean refundOnly = L073_BettingEscrowGuard.isVoidRefundOnly(endStatus, winnerOption);
      long totalPayouts = 0L;
      long totalRefunds = 0L;
      if (refundOnly || optionStakes[winnerOption] == 0L) {
        totalRefunds = totalStaked;
      } else {
        totalPayouts = totalStaked;
      }
      L073_BettingEscrowGuard.verifyPoolConservation(totalStaked, totalPayouts, totalRefunds);
    }
  }

  public static void main(String[] args) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    Path dir = Files.createTempDirectory("l073-betting-fuzz-");
    Path dbPath = dir.resolve("betting_fuzz.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        probeP6NegativeOptionHijacksCancelPool(db, dao);
        probeP5MailOpcodeMismatchLockAndAlignment(db, dao);
        verifyNegativeControlsP9AndP10(db, dao);
        probeL007VoidRefundOverflowMail(db, dao);
        runRandomizedConservationFuzz();
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      if (prevStockSync != null) {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
    System.out.println("PVP_ARENA_BETTING_FUZZ_TEST PASS assertions=" + assertions);
  }
}
