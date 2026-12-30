/* 【模块职责】验证赛事竞猜默认开关、10 票上限、非法包体拒绝、复式账本与零赢家全额退款守恒。
 * 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12 竞猜协议并回查角色钱包、注单表与复式账本。
 * 【线程模型与不变量】单测独占临时库，覆盖未设 stockSync 默认启动与显式 stockSync=false 回滚路径。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.economy.zenith.LoopG11BettingClosureRegression 运行。
 */

package org.jfzr.economy.zenith;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class LoopG11BettingClosureRegression {
  private static int assertions;

  private LoopG11BettingClosureRegression() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("LoopG11BettingClosureRegression failed: " + label);
    }
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("g11-bet-" + charId, null, null);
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
    exec(db, "INSERT INTO account VALUES(1,'Alice',5000,0),(2,'Bob',5000,0),(3,'Carol',5000,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(101,1,'Alice',100000,1000,NULL,''),"
        + "(102,2,'Bob',100000,1000,NULL,''),"
        + "(103,3,'Carol',100000,1000,NULL,'')");
    exec(db, "CREATE TABLE IF NOT EXISTS track2_mail ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
        + "milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
        + "sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
        + "item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
        + "is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
        + "deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(db, "CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
        + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
        + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
  }

  private static void verifyDefaultFlagAndPayoutLedger(Database db, P12WaveStateDao dao) throws Exception {
    check(System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG) == null,
        "default startup has jfzr.p12.stockSync unset");
    check(P12StockSaveBridge.isEnabled(), "P12StockSaveBridge.isEnabled() defaults to true");

    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    Session carol = makeSession(103, 3L, "Carol");
    long aliceBefore = goldOf(db, 101);
    long bobBefore = goldOf(db, 102);
    long carolBefore = goldOf(db, 103);

    P12EconomyService.openBettingRound(dao, 101, System.currentTimeMillis() + 60_000L, 500);
    // 8-byte payload (u32 opt, u32 stake)
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray())) == 0, "Alice bets 1000 on opt1 by default");
    // 12-byte native array payload (u32 opt, u16 tag, u16 14652, u32 count=30 -> 3000)
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u16(1).u16(14652).u32(30).toByteArray())) == 0, "Bob bets 3000 via array wire");
    // 16-byte payload (u32 opt, u32 0, u64 stake=1000)
    check(resultCode(dispatch(db, carol, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(0).u64(1000L).toByteArray())) == 0, "Carol bets 1000 via 16-byte payload");

    // Close round rejects late bet
    P12EconomyService.closeBettingRound(dao, 101);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(500).toByteArray())) == 1, "closed round rejects late bet");

    // Settle round: opt1 wins -> pool=5000, fee=250, distributable=4750, Alice & Carol get 2375 each
    P12EconomyService.settleBettingRound(dao, 101, 1, "ChampDefault");
    long journalBeforePayout = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
    check(journalBeforePayout == 6L, "3 stakes wrote 6 double-entry journal rows");

    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Alice claims winning payout under default flag");
    check(goldOf(db, 101) == aliceBefore - 1000L + 2375L, "Alice received exact 2375 payout");
    check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Alice double-claim blocked");
    check(goldOf(db, 101) == aliceBefore - 1000L + 2375L, "Alice wallet unchanged after double-claim");

    check(Boolean.TRUE.equals(dispatch(db, carol, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Carol claims winning payout");
    check(goldOf(db, 103) == carolBefore - 1000L + 2375L, "Carol received exact 2375 payout");
    check(Boolean.FALSE.equals(dispatch(db, bob, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Bob losing bet receives no payout");
    check(goldOf(db, 102) == bobBefore - 3000L, "Bob wallet reflects lost stake only");

    long journalAfterPayout = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
    check(journalAfterPayout == journalBeforePayout + 4L, "2 payouts wrote 4 double-entry journal rows");
    verifyJournalBalanced(db);
  }

  private static void verifyTicketCapAndInvalidPayloads(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    P12EconomyService.openBettingRound(dao, 102, System.currentTimeMillis() + 60_000L, 0);
    long startGold = goldOf(db, 101);

    // Invalid payloads must be rejected without silent 100L fallback
    byte[][] badPayloads = {
        new byte[0],
        new byte[4],
        new PacketWriter().u32(1).u32(0).toByteArray(),
        new PacketWriter().u32(1).u32(-1).toByteArray(),
        new PacketWriter().u32(1).u16(1).u16(14652).u32(0).toByteArray(),
        new PacketWriter().u32(1).u16(99).u16(9999).u32(5).toByteArray(),
        new PacketWriter().u32(1).u32(0).u64(-500L).toByteArray()
    };
    for (int i = 0; i < badPayloads.length; i++) {
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, badPayloads[i])) == 1,
          "invalid betting payload #" + i + " rejected");
    }
    check(goldOf(db, 101) == startGold, "invalid payloads leave wallet untouched");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 102") == 0L,
        "invalid payloads create 0 tickets");

    // 10 tickets accepted, 11th rejected
    for (int i = 1; i <= 10; i++) {
      byte[] body = i == 10
          ? new PacketWriter().u32(1).u32(0).u32(100).toByteArray()
          : new PacketWriter().u32(1).u32(100).toByteArray();
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, body)) == 0,
          "ticket #" + i + " accepted");
    }
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(100).toByteArray())) == 1, "11th ticket rejected by 10-ticket cap");
    check(goldOf(db, 101) == startGold - 1000L, "11th ticket did not deduct gold");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 102 AND character_id = 101") == 10L,
        "exactly 10 tickets persisted for round 102");
    Map<String, Object> info = dispatch(db, alice, P12EconomyService.OP_BETTING_INFO, new byte[0]);
    check(((Number) info.get("MyBettedTicketCount")).longValue() == 10L
        && ((Number) info.get("MyBettableTicketCount")).longValue() == 0L,
        "0xBCE9 reports 10 betted and 0 bettable tickets");
    P12EconomyService.settleBettingRound(dao, 102, 1, "CapChamp");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "round 102 settled and claimed cleanly");
  }

  private static void verifyZeroWinnerRefundConservation(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    long aliceBefore = goldOf(db, 101);
    long bobBefore = goldOf(db, 102);

    P12EconomyService.openBettingRound(dao, 103, System.currentTimeMillis() + 60_000L, 500);
    // Alice bets on options 1 and 2; Bob bets on option 2; winning option is 9 (winPool == 0)
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1200).toByteArray())) == 0, "Alice bets 1200 opt1");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(800).toByteArray())) == 0, "Alice bets 800 opt2");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(2500).toByteArray())) == 0, "Bob bets 2500 opt2");

    P12EconomyService.settleBettingRound(dao, 103, 9, "NoWinner");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Alice receives zero-winner full refund");
    check(goldOf(db, 101) == aliceBefore, "Alice full 2000 stake refunded without fee loss");
    check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Alice cannot double-claim refund");

    check(Boolean.TRUE.equals(dispatch(db, bob, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Bob receives zero-winner full refund");
    check(goldOf(db, 102) == bobBefore, "Bob full 2500 stake refunded");
    check(aliceBefore + bobBefore == goldOf(db, 101) + goldOf(db, 102),
        "total gold strictly conserved on zero-winner round");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 103 AND status = 'REFUNDED'") == 3L,
        "all 3 zero-winner tickets marked REFUNDED");
    long round103Net = queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
            + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal",
        "betting:round:103", "betting:round:103");
    check(round103Net == 0L, "betting:round:103 pool ledger balance returns to 0 after full refund");
    verifyJournalBalanced(db);
  }

  private static void verifyStockSyncFalseRollback(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    P12EconomyService.openBettingRound(dao, 104, System.currentTimeMillis() + 60_000L, 0);
    long beforeGold = goldOf(db, 101);
    String prev = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
    try {
      check(!P12StockSaveBridge.isEnabled(), "explicit stockSync=false disables bridge");
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
          new PacketWriter().u32(1).u32(500).toByteArray())) == 1,
          "stockSync=false rejects betting request");
      check(goldOf(db, 101) == beforeGold, "stockSync=false leaves wallet untouched on bet");
      P12EconomyService.settleBettingRound(dao, 104, 1, "Disabled");
      check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
          .get("IsSucceeded")), "stockSync=false rejects betting reward");
    } finally {
      if (prev == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prev);
      }
    }
  }

  private static void verifyFullWalletMailFallbackAndPendingGuard(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    check(!P12EconomyService.hasPendingBettingTickets(dao, 101L),
        "Alice has no pending betting tickets before round 105");

    P12EconomyService.openBettingRound(dao, 105, System.currentTimeMillis() + 60_000L, 500);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray())) == 0, "Alice bets 1000 on opt1 in round 105");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(3000).toByteArray())) == 0, "Bob bets 3000 on opt2 in round 105");
    check(P12EconomyService.hasPendingBettingTickets(dao, 101L),
        "Alice has pending betting ticket while round 105 is OPEN");
    try (Connection conn = db.open()) {
      check(P12EconomyService.hasPendingBettingTickets(conn, 101L),
          "Connection overload reports pending betting ticket for Alice");
    }

    // PROBE8: Winner wallet at MAX_GOLD (Integer.MAX_VALUE) -> payout 3800 must fall back to currency mail.
    P12EconomyService.settleBettingRound(dao, 105, 1, "Probe8Winner");
    check(P12EconomyService.hasPendingBettingTickets(dao, 101L),
        "Alice still has pending betting ticket after settle before claim");
    exec(db, "UPDATE game_character SET gold = " + Integer.MAX_VALUE + " WHERE id = 101");

    // Verify atomic rollback when mail delivery fails.
    long journalBeforeFail = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
    exec(db, "CREATE TRIGGER fail_bet_mail BEFORE INSERT ON track2_mail"
        + " BEGIN SELECT RAISE(ABORT, 'mail_delivery_failed'); END");
    Map<String, Object> failedReward = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    exec(db, "DROP TRIGGER fail_bet_mail");
    check(Boolean.FALSE.equals(failedReward.get("IsSucceeded")),
        "mail delivery failure rejects betting reward");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 105 AND character_id = 101"
        + " AND status = 'PLACED'") == 1L, "mail failure rolled back ticket status to PLACED");
    check(P12EconomyService.hasPendingBettingTickets(dao, 101L),
        "pending ticket guard remains true after mail failure rollback");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == journalBeforeFail,
        "mail failure rolled back double-entry journal");
    check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = 101") == 0L,
        "mail failure created zero mail rows");

    // Now claim succeeds via system currency mail.
    Map<String, Object> reward = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.TRUE.equals(reward.get("IsSucceeded")), "PROBE8 full-wallet winner claim succeeds");
    check(goldOf(db, 101) == Integer.MAX_VALUE, "PROBE8 full-wallet stays at MAX_GOLD");
    check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = 101 AND gold = 3800 AND claimed = 0") == 1L,
        "PROBE8 winner received unclaimed 3800 Gold system mail");
    check(queryLong(db, "SELECT COUNT(*) FROM mail_currency_meta m JOIN track2_mail t ON t.id = m.mail_id"
        + " WHERE t.owner = 101 AND m.mail_kind = 'BETTING'") == 1L,
        "PROBE8 payout mail tagged with BETTING mail_kind");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 105 AND character_id = 101"
        + " AND status = 'CLAIMED'") == 1L, "PROBE8 ticket marked CLAIMED");
    check(!P12EconomyService.hasPendingBettingTickets(dao, 101L),
        "pending ticket guard returns false after full-wallet claim");

    // Repeat claim must be blocked idempotently with no duplicate mail.
    Map<String, Object> dupReward = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.FALSE.equals(dupReward.get("IsSucceeded")),
        "PROBE8 repeat claim blocked idempotently");
    check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = 101") == 1L,
        "PROBE8 repeat claim did not create duplicate mail");
    long round105Net = queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
            + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal",
        "betting:round:105", "betting:round:105");
    check(round105Net == 200L, "betting:round:105 retains exact 200 fee after 3800 mail payout");
    verifyJournalBalanced(db);
  }

  private static void verifyBigIntegerFullWalletAndCeilingBoundary(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session carol = makeSession(103, 3L, "Carol");

    // Huge pool where stake * distributable >> Long.MAX_VALUE and Alice wallet is MAX_GOLD -> mail fallback.
    P12EconomyService.openBettingRound(dao, 106, System.currentTimeMillis() + 60_000L, 500);
    long chunk = Long.MAX_VALUE / 1000L;
    for (int i = 0; i < 10; i++) {
      exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
          + " VALUES(102, 106, 1, " + chunk + ", 'PLACED', 1)");
    }
    long aliceStake = 1_000_000_000L;
    exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
        + " VALUES(101, 106, 1, " + aliceStake + ", 'PLACED', 1)");
    P12EconomyService.settleBettingRound(dao, 106, 1, "BigIntFullWallet");
    long totalPool = chunk * 10L + aliceStake;
    long expectedPayout = BigInteger.valueOf(aliceStake)
        .multiply(BigInteger.valueOf(P12EconomyService.computeDistributablePool(totalPool, 500)))
        .divide(BigInteger.valueOf(totalPool))
        .longValueExact();
    exec(db, "UPDATE game_character SET gold = " + Integer.MAX_VALUE + " WHERE id = 101");
    Map<String, Object> bigReward = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.TRUE.equals(bigReward.get("IsSucceeded")),
        "BigInteger huge pool full-wallet claim succeeds via mail");
    check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = 101 AND gold = ? AND claimed = 0",
        expectedPayout) == 1L, "BigInteger exact floor payout delivered to mail");
    check(!P12EconomyService.hasPendingBettingTickets(dao, 101L),
        "Alice has no pending tickets after BigInteger full-wallet claim");

    // Multi-ticket combined payout exceeding Integer.MAX_VALUE must reject and roll back cleanly.
    P12EconomyService.openBettingRound(dao, 107, System.currentTimeMillis() + 60_000L, 0);
    exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
        + " VALUES(103, 107, 1, 1500000000, 'PLACED', 1)");
    exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
        + " VALUES(103, 107, 1, 1500000000, 'PLACED', 1)");
    P12EconomyService.settleBettingRound(dao, 107, 1, "MultiTicketOverflow");
    Map<String, Object> overflowReward = dispatch(db, carol, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.FALSE.equals(overflowReward.get("IsSucceeded")),
        "combined payout exceeding Integer.MAX_VALUE rejected cleanly");
    check(P12EconomyService.hasPendingBettingTickets(dao, 103L),
        "Carol tickets remain PLACED after combined payout ceiling rejection");
    check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = 103") == 0L,
        "no mail sent on combined payout ceiling rejection");
    verifyJournalBalanced(db);
  }

  private static void verifyJournalBalanced(Database db) throws Exception {
    long totalRows = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
    check(totalRows > 0L, "double-entry journal is non-empty");
    long unbalanced = queryLong(db,
        "SELECT COUNT(*) FROM (SELECT tx_id, pair_no FROM economy_double_entry_journal"
            + " GROUP BY tx_id, pair_no HAVING COUNT(*) <> 2 OR SUM(delta_amount) <> 0)");
    check(unbalanced == 0L, "every double-entry journal pair is strictly balanced");
  }

  public static void main(String[] args) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    Path dir = Files.createTempDirectory("loop-g11-betting-closure-");
    Path dbPath = dir.resolve("betting.db");
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedSchema(db);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        verifyDefaultFlagAndPayoutLedger(db, dao);
        verifyTicketCapAndInvalidPayloads(db, dao);
        verifyZeroWinnerRefundConservation(db, dao);
        verifyStockSyncFalseRollback(db, dao);
        verifyFullWalletMailFallbackAndPendingGuard(db, dao);
        verifyBigIntegerFullWalletAndCeilingBoundary(db, dao);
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
    System.out.println("LOOP_G11_BETTING_CLOSURE_REGRESSION PASS assertions=" + assertions);
  }
}
