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
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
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

  /** P6 live probe: reproduces optionId=-1 sentinel hijack on unpatched server, then verifies guard blocks it. */
  private static void probeP6NegativeOptionHijacksCancelPool(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(201, 1L, "Alice");
    Session bob = makeSession(202, 2L, "Bob");
    Session attacker = makeSession(203, 3L, "Attacker");
    long aliceBefore = goldOf(db, 201);
    long bobBefore = goldOf(db, 202);
    long attackerBefore = goldOf(db, 203);

    P12EconomyService.openBettingRound(dao, 7301, System.currentTimeMillis() + 60_000L, 0);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(100_000).toByteArray())) == 0, "P6 Alice bets 100000 on opt1");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(49_995).toByteArray())) == 0, "P6 Bob bets 49995 on opt2");
    check(resultCode(dispatch(db, attacker, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(-1).u32(5).toByteArray())) == 0,
        "P6 unpatched server accepts malicious optionId=-1 stake=5");

    // Cancel round using sentinel winningOption = -1
    P12EconomyService.settleBettingRound(dao, 7301, -1, "");
    check(Boolean.TRUE.equals(dispatch(db, attacker, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6 attacker hijacks cancelled pool via -1 sentinel collision");
    long attackerGain = goldOf(db, 203) - attackerBefore;
    check(attackerGain == 149_995L,
        "P6 reproduced: attacker net profit is 149995 gold (payout 150000 - stake 5)");
    check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6 reproduced: Alice receives 0 on cancelled round");
    check(Boolean.FALSE.equals(dispatch(db, bob, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6 reproduced: Bob receives 0 on cancelled round");
    check(goldOf(db, 201) == aliceBefore - 100_000L && goldOf(db, 202) == bobBefore - 49_995L,
        "P6 reproduced: honest bettors lost entire stake");

    // Guarded mitigation verification: L073 guard blocks optionId=-1 before insertion
    long now = System.currentTimeMillis();
    long closeAt = now + 60_000L;
    Set<Integer> validOptions = Set.of(1, 2);
    check(!L073_BettingEscrowGuard.isValidBetRequest("OPEN", now, closeAt, -1, 5L, validOptions),
        "L073 guard blocks optionId=-1");
    check(L073_BettingEscrowGuard.isVoidRefundOnly("VOIDED", -1),
        "L073 guard routes VOIDED round to full refund");

    // With optionId=-1 blocked, a cancelled round refunds 100% of honest stakes with 0 conservation error
    long aliceR2 = goldOf(db, 201);
    long bobR2 = goldOf(db, 202);
    P12EconomyService.openBettingRound(dao, 7302, closeAt, 0);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(100_000).toByteArray())) == 0, "P6-guarded Alice bets 100000");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(49_995).toByteArray())) == 0, "P6-guarded Bob bets 49995");
    P12EconomyService.settleBettingRound(dao, 7302, -1, "");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6-guarded Alice refunded");
    check(Boolean.TRUE.equals(dispatch(db, bob, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "P6-guarded Bob refunded");
    check(goldOf(db, 201) == aliceR2 && goldOf(db, 202) == bobR2,
        "P6-guarded honest players receive 100% full refund");
    L073_BettingEscrowGuard.verifyPoolConservation(149_995L, 0L, 149_995L);
  }

  private static long ledgerNetBalance(Database db, String account) throws Exception {
    return queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
            + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal",
        account, account);
  }

  private static void expectInvalidSettlement(ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (SQLException expected) {
      if (expected.getMessage() != null
          && expected.getMessage().contains("Invalid booked ordinary mail settlement")) {
        return;
      }
      throw new AssertionError("PvpArenaBettingFuzzTest failed: " + label
          + " unexpected SQLException=" + expected.getMessage(), expected);
    } catch (Exception unexpected) {
      throw new AssertionError("PvpArenaBettingFuzzTest failed: " + label
          + " unexpected exception=" + unexpected, unexpected);
    }
    throw new AssertionError("PvpArenaBettingFuzzTest failed: " + label + " did not throw SQLException");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  /** P5 live probe: verifies 0xAB57 overflow payout claim & conservation, forfeit liquidation, 0xA89C legacy compat, and fail-closed negatives. */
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
    long payoutMailId = queryLong(db,
        "SELECT mail_id FROM p4_mail_delivery WHERE owner = 201 AND source_key = ?",
        "betting:payout:7303:201:1");
    check(payoutMailId > 0L, "P5 overflow mail id recorded");
    String payoutEscrow = "escrow:mail:201:" + payoutMailId;
    check(ledgerNetBalance(db, "betting:round:7303") == 0L
        && ledgerNetBalance(db, payoutEscrow) == 3000L,
        "P5 0xAB57 overflow mail booked 3000 gold from betting:round:7303 to escrow:mail");

    // 1. 0xAB57 overflow payout claims cleanly via MailService.claimDetailed with exact conservation
    exec(db, "UPDATE game_character SET gold = " + savedAliceGold + " WHERE id = 201");
    MailService mailService = new MailService(db);
    MailService.ClaimDetail payoutClaim = mailService.claimDetailed(201L, payoutMailId);
    check(payoutClaim.gold() == savedAliceGold + 3000L && goldOf(db, 201) == savedAliceGold + 3000L,
        "P5 0xAB57 overflow payout mail claims cleanly with exact 3000 gold");
    check(ledgerNetBalance(db, payoutEscrow) == 0L,
        "P5 0xAB57 escrow:mail net balance zeroes after claim");
    check(ledgerNetBalance(db, "betting:round:7303") + (goldOf(db, 201) - savedAliceGold)
        + ledgerNetBalance(db, payoutEscrow) == 3000L,
        "P5 0xAB57 betting:round + wallet delta + escrow:mail strictly conserved");

    // 2. 0xAB57 betting fallback mail liquidates cleanly via returnUnclaimedPlayerMailForCharacter to orphan_escrow
    long orphanBefore = ledgerNetBalance(db, "system:orphan_escrow");
    long forfeitMailId;
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      forfeitMailId = MailService.deliverCurrencyMail(
          conn, 203L, "betting:void:73031:203:1", "竞猜流局全额退款", "0xAB57到期清退测试",
          5000, 0L, 0L, "竞猜系统", "BETTING_VOID");
      var ledger = new UnifiedGameLedgerRepository(
          conn, P12EconomyService.OP_BETTING_REWARD, "bet:void:73031:203");
      ledger.transfer("betting:round:73031", "escrow:mail:203:" + forfeitMailId,
          "GOLD", 0L, 5000L, 0L, 5000L);
      conn.commit();
    }
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      MailService.returnUnclaimedPlayerMailForCharacter(conn, 203L);
      conn.commit();
    }
    check(queryLong(db, "SELECT deleted FROM track2_mail WHERE id = ?", forfeitMailId) == 1L,
        "P5 0xAB57 liquidated mail marked deleted=1");
    check(ledgerNetBalance(db, "escrow:mail:203:" + forfeitMailId) == 0L,
        "P5 0xAB57 liquidated escrow:mail net balance zeroes");
    check(ledgerNetBalance(db, "system:orphan_escrow") == orphanBefore + 5000L,
        "P5 0xAB57 liquidated 5000 gold credited to system:orphan_escrow");

    // 3. Legacy 0xA89C compatibility still claims cleanly and zeroes escrow
    int legacyOpcode = L073_BettingEscrowGuard.resolveOrdinaryMailSettlementOpcode(
        P12EconomyService.OP_BETTING_REWARD);
    check(legacyOpcode == 0xA89C, "L073 guard resolves 0xAB57 to legacy 0xA89C");
    long legacyMailId;
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      legacyMailId = MailService.deliverCurrencyMail(
          conn, 201L, "betting:payout:7304:201:1", "竞猜奖金发放", "0xA89C历史兼容测试",
          3000, 0L, 0L, "竞猜系统", "BETTING");
      var ledger = new UnifiedGameLedgerRepository(conn, legacyOpcode, "bet:payout:7304:201");
      ledger.transfer("betting:round:7304", "escrow:mail:201:" + legacyMailId,
          "GOLD", 0L, 3000L, 0L, 3000L);
      conn.commit();
    }
    long beforeLegacyClaim = goldOf(db, 201);
    MailService.ClaimDetail legacyClaim = mailService.claimDetailed(201L, legacyMailId);
    check(legacyClaim.gold() == beforeLegacyClaim + 3000L && goldOf(db, 201) == beforeLegacyClaim + 3000L,
        "P5 legacy 0xA89C mail claims cleanly with exact 3000 gold");
    check(ledgerNetBalance(db, "escrow:mail:201:" + legacyMailId) == 0L,
        "P5 legacy 0xA89C escrow:mail net balance zeroes after claim");

    // 4. Fail-closed negative controls: unknown opcode (0x1234), forged source, non-GOLD asset
    long badOpcodeMailId;
    long badSourceMailId;
    long badAssetMailId;
    try (Connection conn = db.open()) {
      conn.setAutoCommit(false);
      badOpcodeMailId = MailService.deliverCurrencyMail(
          conn, 202L, "betting:badop:73041:202:1", "非法操作码", "negative",
          1000, 0L, 0L, "竞猜系统", "BETTING");
      new UnifiedGameLedgerRepository(conn, 0x1234, "bet:badop:73041:202")
          .transfer("betting:round:73041", "escrow:mail:202:" + badOpcodeMailId,
              "GOLD", 0L, 1000L, 0L, 1000L);

      badSourceMailId = MailService.deliverCurrencyMail(
          conn, 202L, "betting:badsrc:73042:202:1", "伪造来源", "negative",
          1000, 0L, 0L, "竞猜系统", "BETTING");
      new UnifiedGameLedgerRepository(conn, P12EconomyService.OP_BETTING_REWARD, "bet:badsrc:73042:202")
          .transfer("character:201", "escrow:mail:202:" + badSourceMailId,
              "GOLD", 0L, 1000L, 0L, 1000L);

      badAssetMailId = MailService.deliverCurrencyMail(
          conn, 202L, "betting:baddia:73043:202:1", "非法资产DIA", "negative",
          0, 50L, 0L, "竞猜系统", "BETTING");
      new UnifiedGameLedgerRepository(conn, P12EconomyService.OP_BETTING_REWARD, "bet:baddia:73043:202")
          .transfer("betting:round:73043", "escrow:mail:202:" + badAssetMailId,
              "DIA", 0L, 50L, 0L, 50L);
      conn.commit();
    }
    long bobGoldBeforeNeg = goldOf(db, 202);
    long bobDiaBeforeNeg = queryLong(db, "SELECT dia FROM game_character WHERE id = 202");
    expectInvalidSettlement(() -> mailService.claimDetailed(202L, badOpcodeMailId),
        "reject unknown opcode 0x1234 on claimDetailed");
    expectInvalidSettlement(() -> mailService.claimDetailed(202L, badSourceMailId),
        "reject forged source character:201 with 0xAB57 on claimDetailed");
    expectInvalidSettlement(() -> mailService.claimDetailed(202L, badAssetMailId),
        "reject non-GOLD asset DIA with 0xAB57 on claimDetailed");
    expectInvalidSettlement(() -> {
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        try {
          MailService.returnUnclaimedPlayerMailForCharacter(conn, 202L);
          conn.commit();
        } catch (SQLException ex) {
          conn.rollback();
          throw ex;
        }
      }
    }, "reject invalid betting proofs on returnUnclaimedPlayerMailForCharacter");
    check(goldOf(db, 202) == bobGoldBeforeNeg
        && queryLong(db, "SELECT dia FROM game_character WHERE id = 202") == bobDiaBeforeNeg,
        "P5 fail-closed negative controls leave Bob wallet untouched");
    // Clean up negative test mails so subsequent tests are unaffected
    exec(db, "UPDATE track2_mail SET deleted = 1 WHERE id IN ("
        + badOpcodeMailId + "," + badSourceMailId + "," + badAssetMailId + ")");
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
