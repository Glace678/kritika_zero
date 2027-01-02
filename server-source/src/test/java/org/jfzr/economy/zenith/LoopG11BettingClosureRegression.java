/* 【模块职责】验证赛事竞猜默认开关、10 票上限、非法包体拒绝、复式账本与零赢家全额退款守恒。
 * 【上游入口与下游输出】在隔离临时 SQLite 上分发 P12 竞猜协议并回查角色钱包、注单表与复式账本。
 * 【线程模型与不变量】单测独占临时库，覆盖未设 stockSync 默认启动与显式 stockSync=false 回滚路径。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.economy.zenith.LoopG11BettingClosureRegression 运行。
 */

package org.jfzr.economy.zenith;

import io.netty.channel.embedded.EmbeddedChannel;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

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

  private static Session makeOnlineSession(EmbeddedChannel ch, int charId, long accountId, String name) {
    Session s = new Session("g11-bet-online-" + charId, ch, Stage.GAME);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    s.villageEntry(true);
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

  private static Packet dispatchRaw(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    return sink.isEmpty() ? null : sink.get(0);
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    Packet reply = dispatchRaw(db, actor, opcode, body);
    if (reply == null) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    byte[] raw = reader.bytes(codeUnits * 2);
    return new String(raw, 0, raw.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private static Map<String, Object> decodeBettingInfoReply(byte[] body) {
    PacketReader r = new PacketReader(body);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Type", (int) r.u32());
    out.put("TotalTicketCount", r.u32());
    out.put("MyBettedTicketCount", r.u32());
    out.put("MyBettableTicketCount", r.u32());
    out.put("BettingState", (int) r.u32());
    int caseTag = r.u16();
    int caseType = r.u16();
    check(caseTag == 38225 && caseType == P12BinaryWireCodec.ARRAY_TYPE_TAG, "BettingCaseList array header valid");
    int count = (int) r.u32();
    List<long[]> cases = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      int itemTag = r.u16();
      int elemType = r.u16();
      check(itemTag == P12BinaryWireCodec.itemTag16(i) && elemType == P12EconomyService.BETTING_CASE_ENTRY_TYPE16,
          "BettingCaseList item#" + i + " tag/type valid");
      cases.add(new long[] {r.u32(), r.u32(), r.u64(), r.u32()});
    }
    out.put("BettingCaseList", cases);
    out.put("WinCaseIndex", r.u64());
    out.put("WinCasePlayerId", readWideString(r));
    out.put("ShowWinPlayerId", readWideString(r));
    out.put("IsWin", r.u8() == 1);
    out.put("MyBettingTicketCount", r.u32());
    out.put("RewardRate", Double.longBitsToDouble(r.u64()));
    out.put("RewardTicketCount", r.u32());
    out.put("ReturnTicketCount", r.u32());
    out.put("RewardTicketFeeCount", r.u32());
    check(r.remaining() == 0, "0xBCE9 reply fully consumed with 0 trailing bytes");
    return out;
  }

  private static byte[] wrapNativeEnvelope(int opcode, byte[] payload, int seq) {
    byte[] out = new byte[payload.length + 3];
    System.arraycopy(payload, 0, out, 0, payload.length);
    out[payload.length] = (byte) (seq & 0xFF);
    int total = FrameCodec.HEADER_LEN + out.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = crc16Step(0, total);
    crc = crc16Step(crc, total >>> 8);
    crc = crc16Step(crc, stream);
    crc = crc16Step(crc, stream >>> 8);
    crc = crc16Step(crc, opcode);
    crc = crc16Step(crc, opcode >>> 8);
    for (int i = 0; i < out.length - 2; i++) {
      crc = crc16Step(crc, out[i]);
    }
    out[out.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    out[out.length - 1] = (byte) (crc & 0xFF);
    return out;
  }

  private static int crc16Step(int value, int input) {
    int x = ((value >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      x = ((x << 1) ^ ((x & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((value << 8) & 0xFFFF) ^ x;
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

  private static void verifyNoOpenRoundRejectionAndNoLegacyRefund(Database db, P12WaveStateDao dao)
      throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    long aliceBefore = goldOf(db, 101);

    // PROBE5: empty p12_betting_round must reject bet with zero gold deduction and zero pool delta
    Map<String, Object> betReply = dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray());
    check(resultCode(betReply) == 1, "empty p12_betting_round rejects betting request");
    check(goldOf(db, 101) == aliceBefore, "empty-round rejection leaves player gold unchanged");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket") == 0L,
        "empty-round rejection creates 0 betting tickets");
    check(journalRowCount(db) == 0L, "empty-round rejection writes 0 ledger rows");

    Map<String, Object> emptyReward = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.FALSE.equals(emptyReward.get("IsSucceeded")),
        "empty p12_betting_round rejects reward claim");
    check(goldOf(db, 101) == aliceBefore, "empty-round reward rejection leaves gold unchanged");

    // Even with an orphan PLACED ticket and explicit stockSync=true, legacy bridge refund is blocked
    exec(db, "INSERT INTO p12_betting_ticket(character_id, round_id, option_id, stake, status, updated_at)"
        + " VALUES(101, 1, 1, 1000, 'PLACED', 1)");
    String prev = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    try {
      Map<String, Object> legacyReward = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
      check(Boolean.FALSE.equals(legacyReward.get("IsSucceeded")),
          "no-round orphan ticket cannot trigger legacy bridge refund under stockSync=true");
      check(goldOf(db, 101) == aliceBefore,
          "blocked legacy refund leaves player gold unchanged");
      check(journalRowCount(db) == 0L,
          "blocked legacy refund writes 0 ledger rows");
    } finally {
      if (prev == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prev);
      }
      exec(db, "DELETE FROM p12_betting_ticket WHERE round_id = 1");
    }
  }

  private static long journalRowCount(Database db) throws Exception {
    long exists = queryLong(db,
        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'economy_double_entry_journal'");
    if (exists == 0L) {
      return 0L;
    }
    return queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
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
    Packet infoPkt = dispatchRaw(db, alice, P12EconomyService.OP_BETTING_INFO, new byte[0]);
    Map<String, Object> info = decodeBettingInfoReply(infoPkt.body());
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

  private static void seedBettingPoolFunding(Database db, int roundId, long amount) throws Exception {
    try (Connection conn = db.open()) {
      var ledger = new UnifiedGameLedgerRepository(
          conn, P12EconomyService.OP_BETTING_REQUEST, "test:fund:" + roundId);
      long remaining = amount;
      long poolBalance = 0L;
      while (remaining > 0L) {
        long chunk = Math.min(remaining, (long) Integer.MAX_VALUE);
        poolBalance += chunk;
        ledger.transfer("test:seed:" + roundId, "betting:round:" + roundId, "GOLD", 0L, chunk, 0L, poolBalance);
        remaining -= chunk;
      }
    }
  }

  private static void verifyFullWalletMailFallbackAndPendingGuard(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    check(!P12EconomyService.hasPendingBettingTickets(dao, 101L),
        "Alice has no pending betting tickets before round 105");

    long savedAliceGold = goldOf(db, 101);
    long aliceMailBefore = queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = 101");
    P12EconomyService.openBettingRound(dao, 110, System.currentTimeMillis() + 60_000L, 500);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray())) == 0, "Alice bets 1000 on opt1 in round 110");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(3000).toByteArray())) == 0, "Bob bets 3000 on opt2 in round 110");
    check(P12EconomyService.hasPendingBettingTickets(dao, 101L),
        "Alice has pending betting ticket while round 110 is OPEN");
    try (Connection conn = db.open()) {
      check(P12EconomyService.hasPendingBettingTickets(conn, 101L),
          "Connection overload reports pending betting ticket for Alice");
    }

    // PROBE8: Winner wallet at MAX_GOLD (Integer.MAX_VALUE) -> payout 3800 must fall back to currency mail.
    P12EconomyService.settleBettingRound(dao, 110, 1, "Probe8Winner");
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
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 110 AND character_id = 101"
        + " AND status = 'PLACED'") == 1L, "mail failure rolled back ticket status to PLACED");
    check(P12EconomyService.hasPendingBettingTickets(dao, 101L),
        "pending ticket guard remains true after mail failure rollback");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == journalBeforeFail,
        "mail failure rolled back double-entry journal");
    check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = 101") == aliceMailBefore,
        "mail failure created zero new mail rows");

    // Now claim succeeds via system currency mail.
    Map<String, Object> reward = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.TRUE.equals(reward.get("IsSucceeded")), "PROBE8 full-wallet winner claim succeeds");
    check(goldOf(db, 101) == Integer.MAX_VALUE, "PROBE8 full-wallet stays at MAX_GOLD");
    check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = 101 AND gold = 3800 AND claimed = 0") == 1L,
        "PROBE8 winner received unclaimed 3800 Gold system mail");
    check(queryLong(db, "SELECT COUNT(*) FROM mail_currency_meta m JOIN track2_mail t ON t.id = m.mail_id"
        + " WHERE t.owner = 101 AND m.mail_kind = 'BETTING'") >= 1L,
        "PROBE8 payout mail tagged with BETTING mail_kind");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 110 AND character_id = 101"
        + " AND status = 'CLAIMED'") == 1L, "PROBE8 ticket marked CLAIMED");
    check(!P12EconomyService.hasPendingBettingTickets(dao, 101L),
        "pending ticket guard returns false after full-wallet claim");

    // Repeat claim must be blocked idempotently with no duplicate mail.
    Map<String, Object> dupReward = dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.FALSE.equals(dupReward.get("IsSucceeded")),
        "PROBE8 repeat claim blocked idempotently");
    check(queryLong(db, "SELECT COUNT(*) FROM track2_mail WHERE owner = 101") == aliceMailBefore + 1L,
        "PROBE8 repeat claim did not create duplicate mail");
    long round110Net = queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
            + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal",
        "betting:round:110", "betting:round:110");
    check(round110Net == 200L, "betting:round:110 retains exact 200 fee after 3800 mail payout");
    exec(db, "UPDATE game_character SET gold = " + savedAliceGold + " WHERE id = 101");
    verifyJournalBalanced(db);
  }

  private static void verifyBigIntegerFullWalletAndCeilingBoundary(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session carol = makeSession(103, 3L, "Carol");

    // Huge pool where stake * distributable >> Long.MAX_VALUE and Alice wallet is MAX_GOLD -> mail fallback.
    long savedAliceGold = goldOf(db, 101);
    P12EconomyService.openBettingRound(dao, 111, System.currentTimeMillis() + 60_000L, 500);
    long chunk = Long.MAX_VALUE / 1000L;
    for (int i = 0; i < 10; i++) {
      exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
          + " VALUES(102, 111, 1, " + chunk + ", 'PLACED', 1)");
    }
    long aliceStake = 1_000_000_000L;
    exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
        + " VALUES(101, 111, 1, " + aliceStake + ", 'PLACED', 1)");
    seedBettingPoolFunding(db, 111, aliceStake);
    P12EconomyService.settleBettingRound(dao, 111, 1, "BigIntFullWallet");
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
    exec(db, "UPDATE game_character SET gold = " + savedAliceGold + " WHERE id = 101");

    // Multi-ticket combined payout exceeding Integer.MAX_VALUE delivered cleanly via chunked currency mails.
    P12EconomyService.openBettingRound(dao, 112, System.currentTimeMillis() + 60_000L, 0);
    exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
        + " VALUES(103, 112, 1, 1500000000, 'PLACED', 1)");
    exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
        + " VALUES(103, 112, 1, 1500000000, 'PLACED', 1)");
    seedBettingPoolFunding(db, 112, 3_000_000_000L);
    P12EconomyService.settleBettingRound(dao, 112, 1, "MultiTicketChunked");
    Map<String, Object> chunkedReward = dispatch(db, carol, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.TRUE.equals(chunkedReward.get("IsSucceeded")),
        "combined payout exceeding Integer.MAX_VALUE succeeds via chunked mail delivery");
    check(!P12EconomyService.hasPendingBettingTickets(dao, 103L),
        "Carol tickets cleared after chunked payout delivery");
    check(queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM track2_mail WHERE owner = 103") == 3_000_000_000L,
        "chunked payout mails sum to exact 3000000000");
    verifyJournalBalanced(db);
  }

  private static boolean openRejected(P12WaveStateDao dao, int roundId, long closeAt, int feeBps) {
    try {
      P12EconomyService.openBettingRound(dao, roundId, closeAt, feeBps);
      return false;
    } catch (BusinessRejectionException expected) {
      return true;
    }
  }

  private static void verifyProbe4ReopenBlockedAndPoolConserved(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    Session carol = makeSession(103, 3L, "Carol");
    long aliceBefore = goldOf(db, 101);
    long bobBefore = goldOf(db, 102);
    long carolBefore = goldOf(db, 103);

    // 1. 已开盘/已封盘/已结算轮次均禁止 openBettingRound 覆盖重开
    P12EconomyService.openBettingRound(dao, 201, System.currentTimeMillis() + 60_000L, 500);
    check(openRejected(dao, 201, System.currentTimeMillis() + 60_000L, 500), "已 OPEN 轮次禁止重复开盘覆盖");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray())) == 0, "Alice 首轮下注 1000");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(1000).toByteArray())) == 0, "Bob 首轮下注 1000");
    P12EconomyService.closeBettingRound(dao, 201);
    check(openRejected(dao, 201, System.currentTimeMillis() + 60_000L, 500), "已 CLOSED 轮次禁止重开覆盖");
    P12EconomyService.settleBettingRound(dao, 201, 1, "Probe4Champ");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Alice 领取首轮奖金 1900");
    check(goldOf(db, 101) == aliceBefore - 1000L + 1900L, "Alice 实得 1900");

    // 复现 PROBE4：尝试重开已结算轮次 201 必须抛出 BusinessRejectionException，且后续下注被拒
    check(openRejected(dao, 201, System.currentTimeMillis() + 60_000L, 500), "已 SETTLED 轮次禁止重开覆盖");
    check(resultCode(dispatch(db, carol, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray())) == 1, "已结算轮次保持终态并拒绝追加下注");
    check(goldOf(db, 103) == carolBefore, "被拒下注不扣 Carol 金币");
    check(queryLong(db, "SELECT settled_total_pool FROM p12_betting_round WHERE round_id = 201") == 2000L,
        "已结算轮次奖池快照未被篡改");
    long totalStaked = (aliceBefore - goldOf(db, 101) + 1900L) + (bobBefore - goldOf(db, 102));
    check(totalStaked == 2000L && 1900L <= totalStaked, "实付派彩严守不超奖池实收金额");
    verifyJournalBalanced(db);
  }

  private static void verifyConcurrentOpenAndSettledTicketExclusion(Database db, P12WaveStateDao dao) throws Exception {
    // 2. 多线程并发 openBettingRound 同一轮次仅允许一次成功
    var start = new CountDownLatch(1);
    var okCount = new AtomicInteger();
    var rejectCount = new AtomicInteger();
    try (var pool = Executors.newFixedThreadPool(4)) {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        futures.add(pool.submit(() -> {
          start.await();
          try {
            P12EconomyService.openBettingRound(dao, 202, System.currentTimeMillis() + 60_000L, 500);
            okCount.incrementAndGet();
          } catch (BusinessRejectionException rejected) {
            rejectCount.incrementAndGet();
          }
          return null;
        }));
      }
      start.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    }
    check(okCount.get() == 1 && rejectCount.get() == 3, "并发 openBettingRound 仅允许一次成功");

    // 3. 历史终态票据（CLAIMED/LOST/REFUNDED）绝不参与 settleBettingRound 奖池聚合
    Session carol = makeSession(103, 3L, "Carol");
    long carolBefore = goldOf(db, 103);
    exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at) VALUES"
        + "(101,202,1,1000,'CLAIMED',1),(102,202,2,1000,'LOST',1),(102,202,2,500,'REFUNDED',1)");
    check(resultCode(dispatch(db, carol, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray())) == 0, "Carol 在 202 轮下注 1000");
    P12EconomyService.settleBettingRound(dao, 202, 1, "OnlyPlaced");
    check(queryLong(db, "SELECT settled_total_pool FROM p12_betting_round WHERE round_id = 202") == 1000L
        && queryLong(db, "SELECT settled_win_pool FROM p12_betting_round WHERE round_id = 202") == 1000L,
        "settleBettingRound 仅聚合 PLACED 票据，排除历史终态票据");
    check(Boolean.TRUE.equals(dispatch(db, carol, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Carol 仅按本轮 1000 奖池领取 950");
    check(goldOf(db, 103) == carolBefore - 1000L + 950L, "Carol 派彩 950 未包含历史终态票据");
    verifyJournalBalanced(db);
  }

  private static void verifyPoolOverdraftHardRejectRollback(Database db, P12WaveStateDao dao) throws Exception {
    // 4. 奖池余额不足（poolBalance < payout）必须硬拒绝并完整回滚事务，禁止静默归零
    Session alice = makeSession(101, 1L, "Alice");
    long aliceBefore = goldOf(db, 101);
    P12EconomyService.openBettingRound(dao, 203, System.currentTimeMillis() + 60_000L, 0);
    exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
        + " VALUES(101,203,1,1000,'PLACED',1)");
    P12EconomyService.settleBettingRound(dao, 203, 1, "UnfundedPool");
    long journalBefore = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
    check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "奖池余额不足时领奖必须被拒绝");
    check(goldOf(db, 101) == aliceBefore, "奖池透支拒绝后角色钱包必须回滚不变");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 203 AND status = 'PLACED'") == 1L,
        "奖池透支拒绝后票据状态必须回滚为 PLACED");
    check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == journalBefore,
        "奖池透支拒绝后复式账本不得写入截断分录");
    verifyJournalBalanced(db);
    exec(db, "DELETE FROM p12_betting_ticket WHERE round_id = 203");
  }

  private static void verifyOnlineEnvelopeAndReplayProtection(Database db, P12WaveStateDao dao) throws Exception {
    P12EconomyService.openBettingRound(dao, 204, System.currentTimeMillis() + 60_000L, 0);
    EmbeddedChannel aliceCh = new EmbeddedChannel();
    EmbeddedChannel bobCh = new EmbeddedChannel();
    try {
      Session alice = makeOnlineSession(aliceCh, 101, 1L, "Alice");
      Session bob = makeOnlineSession(bobCh, 102, 2L, "Bob");
      long aliceBefore = goldOf(db, 101);
      long bobBefore = goldOf(db, 102);

      // PROBE5: valid 11-byte online bet (8-byte payload + 3-byte seq/CRC16 trailer)
      byte[] rawBet8 = new PacketWriter().u32(1).u32(1000).toByteArray();
      byte[] envBet11 = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, rawBet8, 1);
      check(envBet11.length == 11, "online 8-byte bet wrapped to 11 bytes");
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, envBet11)) == 0,
          "PROBE5 valid 11-byte online betting request accepted");
      check(goldOf(db, 101) == aliceBefore - 1000L, "11-byte online bet deducted 1000 gold");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 204 AND character_id = 101") == 1L,
          "11-byte online bet persisted ticket");

      // Replayed sequence number (same seq=1) must be rejected with 0 gold deducted
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, envBet11)) == 1,
          "replayed online betting seq=1 rejected");
      check(goldOf(db, 101) == aliceBefore - 1000L, "replayed online betting seq deducts 0 gold");

      // Tampered checksum on 11-byte online bet must be rejected with 0 gold deducted
      byte[] badCrc11 = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, rawBet8, 2);
      badCrc11[badCrc11.length - 1] ^= 0x01;
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, badCrc11)) == 1,
          "tampered CRC16 11-byte online bet rejected");
      check(goldOf(db, 101) == aliceBefore - 1000L, "tampered CRC16 11-byte bet deducts 0 gold");

      // Bare 8-byte and bare 12-byte native array payloads on online channel must be rejected
      byte[] rawArr12 = new PacketWriter().u32(2).u16(1).u16(14652).u32(15).toByteArray();
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, rawBet8)) == 1,
          "bare 8-byte bet rejected on online channel");
      check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST, rawArr12)) == 1,
          "bare 12-byte native array bet rejected on online channel");

      // Tampered 15-byte native array packet must NOT bypass envelope validation
      byte[] badArr15 = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, rawArr12, 1);
      badArr15[badArr15.length - 2] ^= 0x55;
      check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST, badArr15)) == 1,
          "tampered 15-byte native array bet rejected (no bypass)");
      check(goldOf(db, 102) == bobBefore, "tampered 15-byte native array bet deducts 0 gold");

      // Valid 15-byte native array bet (12+3) and 19-byte u64 bet (16+3) succeed on online channel
      byte[] envArr15 = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, rawArr12, 1);
      check(envArr15.length == 15, "online 12-byte array bet wrapped to 15 bytes");
      check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST, envArr15)) == 0,
          "valid 15-byte online native array bet accepted");
      check(goldOf(db, 102) == bobBefore - 1500L, "15-byte online native array bet deducted 1500 gold");

      byte[] rawBet16 = new PacketWriter().u32(1).u32(0).u64(500L).toByteArray();
      byte[] envBet19 = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, rawBet16, 2);
      check(envBet19.length == 19, "online 16-byte bet wrapped to 19 bytes");
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, envBet19)) == 0,
          "valid 19-byte online bet accepted");
      check(goldOf(db, 101) == aliceBefore - 1500L, "19-byte online bet deducted 500 gold");

      // Settle round 204 (opt 1 wins -> pool 3000, Alice wins 2000 + 1000 = 3000)
      P12EconomyService.settleBettingRound(dao, 204, 1, "OnlineChamp");
      check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
          .get("IsSucceeded")), "bare online betting reward rejected");
      byte[] badReward = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REWARD, new byte[0], 3);
      badReward[badReward.length - 1] ^= (byte) 0xFF;
      check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, badReward)
          .get("IsSucceeded")), "tampered online betting reward rejected");
      byte[] replayReward = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REWARD, new byte[0], 2);
      check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, replayReward)
          .get("IsSucceeded")), "replayed seq=2 online betting reward rejected");
      check(goldOf(db, 101) == aliceBefore - 1500L, "rejected online reward claims leave wallet untouched");

      byte[] validReward = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REWARD, new byte[0], 3);
      check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, validReward)
          .get("IsSucceeded")), "valid 3-byte online betting reward accepted");
      check(goldOf(db, 101) == aliceBefore - 1500L + 3000L, "valid online reward credited full 3000 payout");
      verifyJournalBalanced(db);
    } finally {
      aliceCh.finishAndReleaseAll();
      bobCh.finishAndReleaseAll();
    }
  }

  private static void verifyJournalBalanced(Database db) throws Exception {
    long totalRows = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
    check(totalRows > 0L, "double-entry journal is non-empty");
    long unbalanced = queryLong(db,
        "SELECT COUNT(*) FROM (SELECT tx_id, pair_no FROM economy_double_entry_journal"
            + " GROUP BY tx_id, pair_no HAVING COUNT(*) <> 2 OR SUM(delta_amount) <> 0)");
    check(unbalanced == 0L, "every double-entry journal pair is strictly balanced");
  }

  private static void verifyUninitializedRoundRejected(Database db) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    long before = goldOf(db, 101);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(500).toByteArray())) == 1,
        "uninitialized round rejects 0x30A2 bet");
    check(goldOf(db, 101) == before, "uninitialized round bet leaves wallet untouched");
    check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "uninitialized round rejects 0xAB57 reward");
    Packet infoPkt = dispatchRaw(db, alice, P12EconomyService.OP_BETTING_INFO, new byte[0]);
    Map<String, Object> info = decodeBettingInfoReply(infoPkt.body());
    check(((Number) info.get("WinCaseIndex")).longValue() == -1L
        && ((Number) info.get("BettingState")).intValue() == 0,
        "0xBCE9 reports WinCaseIndex=-1 and state=0 before any round opens");
  }

  @SuppressWarnings("unchecked")
  private static void verifyBettingInfoAndGuildCompWire(Database db, P12WaveStateDao dao) throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    P12EconomyService.openBettingRound(dao, 105, System.currentTimeMillis() + 60_000L, 500);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray())) == 0, "Alice bets 1000 on opt1 in round 105");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(3000).toByteArray())) == 0, "Bob bets 3000 on opt2 in round 105");

    // Unsettled 0xBCE9 full 15-field check
    Map<String, Object> openInfo = decodeBettingInfoReply(
        dispatchRaw(db, alice, P12EconomyService.OP_BETTING_INFO, new byte[0]).body());
    List<long[]> openCases = (List<long[]>) openInfo.get("BettingCaseList");
    check(((Number) openInfo.get("Type")).intValue() == 1, "0xBCE9 Type=1 on active round");
    check(((Number) openInfo.get("BettingState")).intValue() == 1, "0xBCE9 BettingState=1 (OPEN)");
    check(((Number) openInfo.get("WinCaseIndex")).longValue() == -1L, "0xBCE9 unsettled WinCaseIndex == -1");
    check("".equals(openInfo.get("ShowWinPlayerId")), "0xBCE9 unsettled ShowWinPlayerId empty");
    check(Boolean.FALSE.equals(openInfo.get("IsWin")), "0xBCE9 unsettled IsWin false");
    check(openCases.size() == 2 && openCases.get(0)[0] == 1L && openCases.get(0)[2] == 1000L
        && openCases.get(1)[0] == 2L && openCases.get(1)[2] == 3000L,
        "0xBCE9 BettingCaseList contains accurate per-option pool stats");

    // 0xD133 independent Infos array check
    Packet guildCompPkt = dispatchRaw(db, alice, P12EconomyService.OP_BETTING_GUILD_COMP_INFO, new byte[0]);
    List<byte[]> infos = P12BinaryWireCodec.decodeFixedArrayS2c(64971, guildCompPkt.body(), 40, true);
    check(!infos.isEmpty(), "0xD133 Infos array is non-empty");
    PacketReader topInfo = new PacketReader(infos.get(0));
    check(topInfo.u32() == 105L && topInfo.u32() == 1L && topInfo.u64() == 4000L
        && topInfo.u32() == 2L && topInfo.u64() == -1L && topInfo.u32() == 500L,
        "0xD133 top Infos entry matches active round 105");

    // Settle round 105: total=4000, fee=200 (5%), distributable=3800, winPool=1000 -> rate=3.8, reward=3800, fee=200
    P12EconomyService.settleBettingRound(dao, 105, 1, "HeroAlice");
    Map<String, Object> winInfo = decodeBettingInfoReply(
        dispatchRaw(db, alice, P12EconomyService.OP_BETTING_INFO, new byte[0]).body());
    check(((Number) winInfo.get("WinCaseIndex")).longValue() == 1L
        && "HeroAlice".equals(winInfo.get("ShowWinPlayerId"))
        && Boolean.TRUE.equals(winInfo.get("IsWin"))
        && ((Number) winInfo.get("RewardTicketCount")).longValue() == 3800L
        && ((Number) winInfo.get("RewardTicketFeeCount")).longValue() == 200L
        && Math.abs(((Number) winInfo.get("RewardRate")).doubleValue() - 3.8) < 1e-6,
        "0xBCE9 settled winner fields and net RewardRate accurate");
    Map<String, Object> loseInfo = decodeBettingInfoReply(
        dispatchRaw(db, bob, P12EconomyService.OP_BETTING_INFO, new byte[0]).body());
    check(Boolean.FALSE.equals(loseInfo.get("IsWin"))
        && ((Number) loseInfo.get("RewardTicketCount")).longValue() == 0L,
        "0xBCE9 settled loser IsWin=false and RewardTicketCount=0");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Alice claims round 105 reward cleanly");
  }

  private static void verifyOnlineEnvelopeValidation(Database db, P12WaveStateDao dao) throws Exception {
    P12EconomyService.openBettingRound(dao, 106, System.currentTimeMillis() + 60_000L, 0);
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session onlineAlice = makeOnlineSession(ch, 101, 1L, "Alice");
      byte[] p8 = new PacketWriter().u32(1).u32(100).toByteArray();
      byte[] p12 = new PacketWriter().u32(1).u32(0).u32(200).toByteArray();
      byte[] p16 = new PacketWriter().u32(1).u32(0).u64(300L).toByteArray();
      byte[] pArr = new PacketWriter().u32(2).u16(1).u16(14652).u32(4).toByteArray();

      check(resultCode(dispatch(db, onlineAlice, P12EconomyService.OP_BETTING_REQUEST,
          wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, p8, 1))) == 0,
          "online 8B+3B scalar packet accepted");
      check(resultCode(dispatch(db, onlineAlice, P12EconomyService.OP_BETTING_REQUEST,
          wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, p12, 2))) == 0,
          "online 12B+3B scalar packet accepted");
      check(resultCode(dispatch(db, onlineAlice, P12EconomyService.OP_BETTING_REQUEST,
          wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, p16, 3))) == 0,
          "online 16B+3B scalar packet accepted");
      check(resultCode(dispatch(db, onlineAlice, P12EconomyService.OP_BETTING_REQUEST,
          wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, pArr, 4))) == 0,
          "online 12B+3B array packet accepted");

      byte[] tampered = wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, p8, 5);
      tampered[tampered.length - 1] ^= 0x01;
      check(resultCode(dispatch(db, onlineAlice, P12EconomyService.OP_BETTING_REQUEST, tampered)) == 1,
          "tampered 3B envelope trailer rejected");
      check(resultCode(dispatch(db, onlineAlice, P12EconomyService.OP_BETTING_REQUEST, pArr)) == 1,
          "bare array packet without 3B envelope rejected on online session");
    } finally {
      ch.finishAndReleaseAll();
    }
    P12EconomyService.settleBettingRound(dao, 106, 1, "EnvChamp");
    check(Boolean.TRUE.equals(dispatch(db, makeSession(101, 1L, "Alice"),
        P12EconomyService.OP_BETTING_REWARD, new byte[0]).get("IsSucceeded")),
        "round 106 claimed cleanly");
  }

  private static void verifyFullWalletMailFallbackAndBigIntegerPayout(Database db, P12WaveStateDao dao)
      throws Exception {
    long hugeDist = Long.MAX_VALUE / 2L;
    long exact = P12EconomyService.computeTicketPayout(1_000_000_000L, hugeDist, 1_000_000_000L);
    check(exact == hugeDist, "computeTicketPayout handles stake*distributable > Long.MAX_VALUE without overflow");

    // Case 1: Full wallet fallback (gold = Integer.MAX_VALUE - 10)
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    P12EconomyService.openBettingRound(dao, 107, System.currentTimeMillis() + 60_000L, 0);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(1000).toByteArray())) == 0, "Alice bets 1000 in round 107");
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(2000).toByteArray())) == 0, "Bob bets 2000 in round 107");
    P12EconomyService.settleBettingRound(dao, 107, 1, "FullWalletChamp");
    long savedAliceGold = goldOf(db, 101);
    long nearCap = (long) Integer.MAX_VALUE - 10L;
    exec(db, "UPDATE game_character SET gold = " + nearCap + " WHERE id = 101");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "full-wallet winner claim succeeds via mail fallback");
    check(goldOf(db, 101) == nearCap, "full-wallet winner wallet unchanged");
    long mailId = queryLong(db, "SELECT mail_id FROM p4_mail_delivery WHERE owner = 101 AND source_key = ?",
        "betting:payout:107:101:1");
    check(mailId > 0L, "mail delivery receipt recorded for round 107");
    check(queryLong(db, "SELECT gold FROM track2_mail WHERE id = ?", mailId) == 3000L,
        "track2_mail received exact 3000 gold payout");
    long round107Net = queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
            + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal",
        "betting:round:107", "betting:round:107");
    long mailEscrowNet = queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
            + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal",
        "escrow:mail:101:" + mailId, "escrow:mail:101:" + mailId);
    check(round107Net == 0L && mailEscrowNet == 3000L,
        "betting:round:107 cleared to 0 and escrow:mail:101:<mailId> holds exact 3000");
    exec(db, "UPDATE game_character SET gold = " + savedAliceGold + " WHERE id = 101");

    // Case 2: Single payout > Integer.MAX_VALUE split into multiple currency mails
    P12EconomyService.openBettingRound(dao, 108, System.currentTimeMillis() + 60_000L, 0);
    exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
        + " VALUES(103, 108, 2, 3000000000, 'PLACED', 1),(102, 108, 1, 1000, 'PLACED', 1)");
    seedBettingPoolFunding(db, 108, 3_000_001_000L);
    P12EconomyService.settleBettingRound(dao, 108, 1, "MegaChamp");
    long bobBeforeMega = goldOf(db, 102);
    check(Boolean.TRUE.equals(dispatch(db, bob, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "payout > Integer.MAX_VALUE succeeds via chunked mail delivery");
    check(goldOf(db, 102) == bobBeforeMega, "mega payout does not overflow wallet");
    long part1Id = queryLong(db, "SELECT mail_id FROM p4_mail_delivery WHERE owner = 102 AND source_key = ?",
        "betting:payout:108:102:1");
    long part2Id = queryLong(db, "SELECT mail_id FROM p4_mail_delivery WHERE owner = 102 AND source_key = ?",
        "betting:payout:108:102:2");
    long part1Gold = queryLong(db, "SELECT gold FROM track2_mail WHERE id = ?", part1Id);
    long part2Gold = queryLong(db, "SELECT gold FROM track2_mail WHERE id = ?", part2Id);
    check(part1Id > 0L && part2Id > 0L && part1Gold == Integer.MAX_VALUE
        && part1Gold + part2Gold == 3_000_001_000L,
        "mega payout split into 2 mails summing to exact 3000001000");
    Session carol = makeSession(103, 3L, "Carol");
    check(Boolean.FALSE.equals(dispatch(db, carol, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "losing Carol ticket in round 108 settles cleanly as LOST");
    verifyJournalBalanced(db);
  }

  private static void verifyCrossPathUnifiedPoolFallbackAndIdempotency(Database db, P12WaveStateDao dao)
      throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    try {
      // 1. Bridge stake + Service settle/payout cross-path conservation on betting:round:206
      long aliceBefore = goldOf(db, 101);
      long bobBefore = goldOf(db, 102);
      P12EconomyService.openBettingRound(dao, 206, System.currentTimeMillis() + 60_000L, 0);
      var aliceStake = P12StockSaveBridge.placeBettingStakeAtomic(dao, 101, 206, 1, 1200L);
      var bobStake = P12StockSaveBridge.placeBettingStakeAtomic(dao, 102, 206, 2, 1800L);
      check(aliceStake.applied() && bobStake.applied(),
          "P12StockSaveBridge stakes committed for round 206");
      P12EconomyService.settleBettingRound(dao, 206, 1, "CrossPathChamp");
      check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
          .get("IsSucceeded")), "P12EconomyService payout succeeds against bridge-funded betting:round:206");
      check(goldOf(db, 101) == aliceBefore - 1200L + 3000L, "Alice receives exact 3000 cross-path payout");
      check(goldOf(db, 102) == bobBefore - 1800L, "Bob reflects 1800 lost stake");
      long round206Net = queryLong(db,
          "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
              + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
              + " FROM economy_double_entry_journal",
          "betting:round:206", "betting:round:206");
      check(round206Net == 0L, "betting:round:206 net balance returns to 0 after cross-path settlement");
      check(queryLong(db,
          "SELECT COUNT(*) FROM economy_double_entry_journal"
              + " WHERE source_account = 'system:betting' OR sink_account = 'system:betting'") == 0L,
          "zero system:betting ledger entries across both betting paths");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key = ?",
          "bet:stake:206:" + aliceStake.primaryId()) == 1L,
          "bridge stake recorded deterministic request_key bet:stake:206:<ticketId>");

      // 2. Duplicate request_key triggers idempotency rejection
      boolean dupRejected = false;
      try {
        dao.runAtomic(true, conn -> {
          new UnifiedGameLedgerRepository(
              conn, P12EconomyService.OP_BETTING_REQUEST, "bet:stake:206:" + aliceStake.primaryId());
          return null;
        });
      } catch (BusinessRejectionException expected) {
        dupRejected = true;
      }
      check(dupRejected, "duplicate betting request_key rejected idempotently");

      // 3. Bridge claimBettingRewardAtomic overdraft hard-rejects and rolls back wallet & ticket
      long aliceOverdraftBefore = goldOf(db, 101);
      long journalBeforeOverdraft = journalRowCount(db);
      exec(db, "INSERT INTO p12_betting_ticket(character_id,round_id,option_id,stake,status,updated_at)"
          + " VALUES(101, 207, 1, 700, 'PLACED', 1)");
      var overdraft = P12StockSaveBridge.claimBettingRewardAtomic(dao, 101);
      check(overdraft.rejected(), "bridge claimBettingRewardAtomic rejects insufficient round pool balance");
      check(goldOf(db, 101) == aliceOverdraftBefore, "bridge overdraft rejection rolls back player wallet");
      check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 207 AND status = 'PLACED'") == 1L,
          "bridge overdraft rejection rolls back ticket status to PLACED");
      check(journalRowCount(db) == journalBeforeOverdraft, "bridge overdraft rejection writes 0 journal rows");
      exec(db, "DELETE FROM p12_betting_ticket WHERE round_id = 207");

      // 4. -Djfzr.ledger.legacyFallback=true writes 0 ledger rows
      String prevFallback = System.getProperty("jfzr.ledger.legacyFallback");
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      try {
        long journalBeforeFallback = journalRowCount(db);
        P12EconomyService.openBettingRound(dao, 208, System.currentTimeMillis() + 60_000L, 0);
        check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
            new PacketWriter().u32(1).u32(100).toByteArray())) == 1,
            "legacyFallback=true rejects service betting request with 0 ledger writes");
        check(P12StockSaveBridge.placeBettingStakeAtomic(dao, 101, 208, 1, 100L).outcome()
            == P12StockSaveBridge.Outcome.NOT_APPLICABLE,
            "legacyFallback=true disables bridge betting stake");
        check(journalRowCount(db) == journalBeforeFallback,
            "legacyFallback=true writes 0 ledger rows");
      } finally {
        if (prevFallback == null) {
          System.clearProperty("jfzr.ledger.legacyFallback");
        } else {
          System.setProperty("jfzr.ledger.legacyFallback", prevFallback);
        }
      }
      verifyJournalBalanced(db);
    } finally {
      if (prevStockSync == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      }
    }
  }

  private static void verifyNativeArrayElementPayloads(Database db, P12WaveStateDao dao) throws Exception {
    P12EconomyService.openBettingRound(dao, 301, System.currentTimeMillis() + 60_000L, 0);
    Session alice = makeSession(101, 1L, "Alice");
    long aliceBefore = goldOf(db, 101);

    // 合法原生数组元素体：16B (1x u32)、20B (2x u32)、28B (2x u64)
    byte[] arr16 = new PacketWriter().u32(1).u16(1).u16(14652).u32(1).u32(11).toByteArray();
    byte[] arr20 = new PacketWriter().u32(1).u16(1).u16(14652).u32(2).u32(21).u32(22).toByteArray();
    byte[] arr28 = new PacketWriter().u32(1).u16(1).u16(14652).u32(2).u64(31L).u64(32L).toByteArray();
    check(arr16.length == 16 && arr20.length == 20 && arr28.length == 28,
        "native array payloads have exact 16B/20B/28B lengths");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, arr16)) == 0,
        "16B native array (1x u32) accepted");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, arr20)) == 0,
        "20B native array (2x u32) accepted");
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, arr28)) == 0,
        "28B native array (2x u64) accepted");
    check(goldOf(db, 101) == aliceBefore - 500L, "16B/20B/28B native array bets deducted exact 500 gold");

    // 在线 3B 信封包裹版 (19B / 23B / 31B)
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      Session onlineCarol = makeOnlineSession(ch, 103, 3L, "Carol");
      long carolBefore = goldOf(db, 103);
      check(resultCode(dispatch(db, onlineCarol, P12EconomyService.OP_BETTING_REQUEST,
          wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, arr16, 1))) == 0,
          "online 16B+3B native array accepted");
      check(resultCode(dispatch(db, onlineCarol, P12EconomyService.OP_BETTING_REQUEST,
          wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, arr20, 2))) == 0,
          "online 20B+3B native array accepted");
      check(resultCode(dispatch(db, onlineCarol, P12EconomyService.OP_BETTING_REQUEST,
          wrapNativeEnvelope(P12EconomyService.OP_BETTING_REQUEST, arr28, 3))) == 0,
          "online 28B+3B native array accepted");
      check(goldOf(db, 103) == carolBefore - 500L, "online wrapped native array bets deducted exact 500 gold");
    } finally {
      ch.finishAndReleaseAll();
    }

    // 非法数组与尾随垃圾载荷必须 100% 拒绝且 0 扣款
    long aliceMid = goldOf(db, 101);
    long ticketsMid = queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 301");
    byte[][] malformed = {
        new PacketWriter().u32(1).u16(1).u16(14652).u32(2).u32(11).toByteArray(),
        new PacketWriter().u32(1).u16(1).u16(14652).u32(1).bytes(new byte[] {1, 2, 3}).toByteArray(),
        new PacketWriter().u32(1).u16(1).u16(14652).u32(1).bytes(new byte[] {1, 2, 3, 4, 5}).toByteArray(),
        new PacketWriter().u32(1).u16(1).u16(14652).u32(0).toByteArray(),
        new PacketWriter().u32(1).u16(1).u16(14652).u32(1001).toByteArray(),
        new PacketWriter().u32(1).u16(0).u16(0).u64(100L).u32(999).toByteArray(),
        new byte[10]
    };
    for (int i = 0; i < malformed.length; i++) {
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST, malformed[i])) == 1,
          "malformed array/trailing payload #" + i + " rejected");
    }
    check(goldOf(db, 101) == aliceMid, "malformed array payloads deduct 0 gold");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 301") == ticketsMid,
        "malformed array payloads create 0 tickets");

    P12EconomyService.settleBettingRound(dao, 301, 1, "ArrayChamp");
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "round 301 Alice claimed cleanly");
    check(Boolean.TRUE.equals(dispatch(db, makeSession(103, 3L, "Carol"), P12EconomyService.OP_BETTING_REWARD,
        new byte[0]).get("IsSucceeded")), "round 301 Carol claimed cleanly");
    verifyJournalBalanced(db);
  }

  private static void verifyHistoricalLossDoesNotBlockZeroWinnerRefund(Database db, P12WaveStateDao dao)
      throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session carol = makeSession(103, 3L, "Carol");

    // 历史败局 Round 302：Alice 押 1 输，暂不触发 0xAB57 清理
    P12EconomyService.openBettingRound(dao, 302, System.currentTimeMillis() + 60_000L, 0);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(100).toByteArray())) == 0, "Alice bets 100 opt1 in round 302");
    check(resultCode(dispatch(db, carol, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(100).toByteArray())) == 0, "Carol bets 100 opt2 in round 302");
    P12EconomyService.settleBettingRound(dao, 302, 2, "Round302Carol");

    // 较新流局 Round 303：无人押中 opt9，settled_win_pool = 0, settled_total_pool > 0
    P12EconomyService.openBettingRound(dao, 303, System.currentTimeMillis() + 60_000L, 500);
    check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(250).toByteArray())) == 0, "Alice bets 250 opt1 in round 303");
    check(resultCode(dispatch(db, carol, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(150).toByteArray())) == 0, "Carol bets 150 opt1 in round 303");
    P12EconomyService.settleBettingRound(dao, 303, 9, "Round303NoWinner");

    long aliceBeforeClaim = goldOf(db, 101);
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "first 0xAB57 prioritizes zero-winner refund over historical loss");
    check(goldOf(db, 101) == aliceBeforeClaim + 250L, "first 0xAB57 refunds exact 250 principal");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 303 AND character_id = 101"
        + " AND status = 'REFUNDED'") == 1L, "round 303 Alice ticket marked REFUNDED");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 302 AND character_id = 101"
        + " AND status = 'PLACED'") == 1L, "historical loss round 302 ticket still PLACED before second claim");

    // 第二次 0xAB57 独立清理历史败局 Round 302
    check(Boolean.FALSE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "second 0xAB57 cleans historical loss with IsSucceeded=false");
    check(goldOf(db, 101) == aliceBeforeClaim + 250L, "cleaning historical loss does not alter gold");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 302 AND character_id = 101"
        + " AND status = 'LOST'") == 1L, "historical loss round 302 ticket marked LOST");

    // 清理 Carol 在 302/303 的票据
    check(Boolean.TRUE.equals(dispatch(db, carol, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Carol claims round 302 win");
    check(Boolean.TRUE.equals(dispatch(db, carol, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Carol claims round 303 refund");
    verifyJournalBalanced(db);
  }

  private static void verifyMergedCharacterMultiTicketPayoutAndZeroStrandedPool(Database db, P12WaveStateDao dao)
      throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    Session carol = makeSession(103, 3L, "Carol");

    // 场景 A：单角色单轮 3 票各押 100（赢家池 300，可分配奖池 1000），预告与实发严格等于 1000 且托管池归零
    P12EconomyService.openBettingRound(dao, 304, System.currentTimeMillis() + 60_000L, 0);
    for (int i = 0; i < 3; i++) {
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
          new PacketWriter().u32(1).u32(100).toByteArray())) == 0, "Alice round 304 ticket #" + (i + 1));
    }
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(700).toByteArray())) == 0, "Bob bets 700 opt2 in round 304");
    P12EconomyService.settleBettingRound(dao, 304, 1, "MergedSingleWinner");

    Map<String, Object> preview304 = decodeBettingInfoReply(
        dispatchRaw(db, alice, P12EconomyService.OP_BETTING_INFO, new byte[0]).body());
    long previewReward304 = ((Number) preview304.get("RewardTicketCount")).longValue();
    check(previewReward304 == 1000L, "0xBCE9 preview reports exact 1000 for 3x100 winning tickets");
    long aliceBefore304 = goldOf(db, 101);
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "0xAB57 claims merged multi-ticket reward");
    long actual304 = goldOf(db, 101) - aliceBefore304;
    check(actual304 == previewReward304 && actual304 == 1000L,
        "0xAB57 payout matches 0xBCE9 preview exactly (1000 == 1000)");
    long round304Net = queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
            + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal",
        "betting:round:304", "betting:round:304");
    check(round304Net == 0L, "betting:round:304 has 0 stranded remainder after single-winner multi-ticket claim");
    check(Boolean.FALSE.equals(dispatch(db, bob, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Bob losing ticket in round 304 settles cleanly as LOST");

    // 场景 B：多角色多票（Alice 3x100=300, Carol 4x100=400, Bob 300 败；总池 1000，赢家池 700）
    P12EconomyService.openBettingRound(dao, 305, System.currentTimeMillis() + 60_000L, 0);
    for (int i = 0; i < 3; i++) {
      check(resultCode(dispatch(db, alice, P12EconomyService.OP_BETTING_REQUEST,
          new PacketWriter().u32(1).u32(100).toByteArray())) == 0, "Alice round 305 ticket #" + (i + 1));
    }
    for (int i = 0; i < 4; i++) {
      check(resultCode(dispatch(db, carol, P12EconomyService.OP_BETTING_REQUEST,
          new PacketWriter().u32(1).u32(100).toByteArray())) == 0, "Carol round 305 ticket #" + (i + 1));
    }
    check(resultCode(dispatch(db, bob, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(2).u32(300).toByteArray())) == 0, "Bob bets 300 opt2 in round 305");
    P12EconomyService.settleBettingRound(dao, 305, 1, "MergedMultiWinner");

    long alicePreview305 = ((Number) decodeBettingInfoReply(
        dispatchRaw(db, alice, P12EconomyService.OP_BETTING_INFO, new byte[0]).body())
        .get("RewardTicketCount")).longValue();
    long carolPreview305 = ((Number) decodeBettingInfoReply(
        dispatchRaw(db, carol, P12EconomyService.OP_BETTING_INFO, new byte[0]).body())
        .get("RewardTicketCount")).longValue();
    check(alicePreview305 == 428L && carolPreview305 == 571L,
        "multi-winner 0xBCE9 previews match floor(300*1000/700)=428 and floor(400*1000/700)=571");

    long aliceBefore305 = goldOf(db, 101);
    long carolBefore305 = goldOf(db, 103);
    check(Boolean.TRUE.equals(dispatch(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Alice claims merged multi-winner payout");
    check(Boolean.TRUE.equals(dispatch(db, carol, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Carol claims merged multi-winner payout");
    long aliceActual305 = goldOf(db, 101) - aliceBefore305;
    long carolActual305 = goldOf(db, 103) - carolBefore305;
    check(aliceActual305 == alicePreview305 && carolActual305 == carolPreview305,
        "multi-winner 0xAB57 payouts match 0xBCE9 previews exactly");
    long round305Net = queryLong(db,
        "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
            + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
            + " FROM economy_double_entry_journal",
        "betting:round:305", "betting:round:305");
    check(aliceActual305 + carolActual305 + round305Net == 1000L && round305Net == 1L,
        "round 305 conserves 1000 pool exactly (999 paid + 1 indivisible cross-winner remainder)");
    check(Boolean.FALSE.equals(dispatch(db, bob, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "Bob losing ticket in round 305 settles cleanly as LOST");
    verifyJournalBalanced(db);
  }

  private static void verifyRoundImmutabilityAndSoftDeleteGuard(Database db, P12WaveStateDao dao)
      throws Exception {
    boolean reopenRejected = false;
    try {
      P12EconomyService.openBettingRound(dao, 101, System.currentTimeMillis() + 60_000L, 0);
    } catch (BusinessRejectionException expected) {
      reopenRejected = true;
    }
    check(reopenRejected, "reopening SETTLED round 101 throws BusinessRejectionException");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_betting_round WHERE round_id = 101 AND state = 'SETTLED'") == 1L,
        "round 101 remains SETTLED after rejected reopen");

    // Soft-deleted character cannot bet or claim
    P12EconomyService.openBettingRound(dao, 205, System.currentTimeMillis() + 60_000L, 0);
    Session carol = makeSession(103, 3L, "Carol");
    check(resultCode(dispatch(db, carol, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(500).toByteArray())) == 0, "active Carol places bet before soft-delete");
    exec(db, "UPDATE game_character SET delete_at = '2026-12-29T00:00:00Z' WHERE id = 103");
    long carolGoldDeleted = goldOf(db, 103);
    check(resultCode(dispatch(db, carol, P12EconomyService.OP_BETTING_REQUEST,
        new PacketWriter().u32(1).u32(500).toByteArray())) == 1, "soft-deleted Carol cannot place bet");
    check(goldOf(db, 103) == carolGoldDeleted, "soft-deleted Carol wallet untouched on rejected bet");
    P12EconomyService.settleBettingRound(dao, 205, 1, "DeletedWinner");
    check(Boolean.FALSE.equals(dispatch(db, carol, P12EconomyService.OP_BETTING_REWARD, new byte[0])
        .get("IsSucceeded")), "soft-deleted Carol cannot claim betting reward");
    check(goldOf(db, 103) == carolGoldDeleted, "soft-deleted Carol wallet untouched on rejected reward");
    verifyJournalBalanced(db);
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
        verifyUninitializedRoundRejected(db);
        verifyNoOpenRoundRejectionAndNoLegacyRefund(db, dao);
        verifyDefaultFlagAndPayoutLedger(db, dao);
        verifyTicketCapAndInvalidPayloads(db, dao);
        verifyZeroWinnerRefundConservation(db, dao);
        verifyStockSyncFalseRollback(db, dao);
        verifyBettingInfoAndGuildCompWire(db, dao);
        verifyOnlineEnvelopeValidation(db, dao);
        verifyFullWalletMailFallbackAndBigIntegerPayout(db, dao);
        verifyFullWalletMailFallbackAndPendingGuard(db, dao);
        verifyBigIntegerFullWalletAndCeilingBoundary(db, dao);
        verifyProbe4ReopenBlockedAndPoolConserved(db, dao);
        verifyConcurrentOpenAndSettledTicketExclusion(db, dao);
        verifyPoolOverdraftHardRejectRollback(db, dao);
        verifyOnlineEnvelopeAndReplayProtection(db, dao);
        verifyCrossPathUnifiedPoolFallbackAndIdempotency(db, dao);
        verifyRoundImmutabilityAndSoftDeleteGuard(db, dao);
        exec(db, "UPDATE game_character SET delete_at = NULL WHERE id = 103");
        verifyNativeArrayElementPayloads(db, dao);
        verifyHistoricalLossDoesNotBlockZeroWinnerRefund(db, dao);
        verifyMergedCharacterMultiTicketPayoutAndZeroStrandedPool(db, dao);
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
