/* 【模块职责】确定性验证 L007 竞猜扩展包的 0xC5DB/0x5C6E 往返、动态赔率、0x00A7 翻转、变长数组解码与显式流局退款。
 * 【上游入口与下游输出】在隔离临时 SQLite 上驱动 L007BettingLifecycleEngine、L007BettingProtocolHandler 与 P12WaveRouter。
 * 【线程模型与不变量】单测独占临时库与确定性时钟；验证资金守恒、幂等键防重领与零修改存量文件契约。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.expansion.L007BettingLifecycleTest 运行。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l007.L007BettingLifecycleEngine;
import org.jfzr.expansion.l007.L007BettingLifecycleEngine.RoundStateSnapshot;
import org.jfzr.expansion.l007.L007BettingLifecycleEngine.SettlementOutcome;
import org.jfzr.expansion.l007.L007BettingLifecycleEngine.VoidOutcome;
import org.jfzr.expansion.l007.L007BettingProtocolHandler;
import org.jfzr.expansion.l007.L007BettingProtocolHandler.ActivatedBettingEntry;
import org.jfzr.expansion.l007.L007BettingWireDecoder;
import org.jfzr.expansion.l007.L007BettingWireDecoder.DecodedBettingRequest;
import org.jfzr.expansion.l007.L007BettingWireDecoder.WireFormat;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class L007BettingLifecycleTest {
  private static int assertions;

  private L007BettingLifecycleTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L007BettingLifecycleTest failed: " + label);
    }
  }

  private static void checkClose(double actual, double expected, String label) {
    check(Math.abs(actual - expected) < 1e-6, label + " (actual=" + actual + ", expected=" + expected + ")");
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("l007-bet-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String queryString(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static long goldOf(Database db, int charId) throws Exception {
    return queryLong(db, "SELECT gold FROM game_character WHERE id = ?", charId);
  }

  private static Map<String, Object> dispatchP12(
      Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    check(!sink.isEmpty(), "P12WaveRouter emitted reply for opcode 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static boolean decodeRewardNotice(Packet packet) {
    check(packet != null, "0x00A7 packet non-null");
    check(
        packet.opcode() == L007BettingProtocolHandler.OP_S2C_NOTICE_REWARD_STATUS,
        "0x00A7 opcode matches");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(
            L007BettingProtocolHandler.OP_S2C_NOTICE_REWARD_STATUS, packet.body());
    return Boolean.TRUE.equals(decoded.get("IsAcquireable"));
  }

  private static void seedSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
            + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
            + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE track2_mail ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
            + " milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,"
            + " sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),"
            + " item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),"
            + " is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,"
            + " deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
    exec(
        db,
        "CREATE TABLE p4_mail_delivery ("
            + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(db, "INSERT INTO account VALUES(1,'Alice',5000,0),(2,'Bob',5000,0),(3,'Carol',5000,0)");
    exec(
        db,
        "INSERT INTO game_character VALUES"
            + "(101,1,'Alice',100000,1000,NULL,''),"
            + "(102,2,'Bob',100000,1000,NULL,''),"
            + "(103,3,'Carol',100000,1000,NULL,'')");
  }

  private static void verifyWireDecoder() {
    // 8B compact scalar
    byte[] p8 = new PacketWriter().u32(2).u32(1500).toByteArray();
    DecodedBettingRequest d8 = L007BettingWireDecoder.decode(p8);
    check(
        d8 != null && d8.optionId() == 2 && d8.stake() == 1500L && d8.format() == WireFormat.COMPACT_8B,
        "8B compact payload decoded");

    // 12B zero-tagged scalar
    byte[] p12 = new PacketWriter().u32(1).u16(0).u16(0).u32(2500).toByteArray();
    DecodedBettingRequest d12 = L007BettingWireDecoder.decode(p12);
    check(
        d12 != null && d12.stake() == 2500L && d12.format() == WireFormat.SCALAR_12B,
        "12B scalar payload decoded");

    // 16B zero-tagged scalar
    byte[] p16 = new PacketWriter().u32(3).u16(0).u16(0).u64(5000L).toByteArray();
    DecodedBettingRequest d16 = L007BettingWireDecoder.decode(p16);
    check(
        d16 != null && d16.stake() == 5000L && d16.format() == WireFormat.SCALAR_16B,
        "16B scalar payload decoded");

    // 12B native array header only
    byte[] arrHeader = new PacketWriter().u32(1).u16(7).u16(14652).u32(5).toByteArray();
    DecodedBettingRequest dArrH = L007BettingWireDecoder.decode(arrHeader);
    check(
        dArrH != null
            && dArrH.stake() == 500L
            && dArrH.elementCount() == 5
            && dArrH.format() == WireFormat.ARRAY_HEADER_12B,
        "12B native array header decoded");

    // Variable-length native array (12 + count * 4): count = 4 -> 28 bytes (was truncated before!)
    PacketWriter wU32 = new PacketWriter().u32(2).u16(11).u16(14652).u32(4);
    for (int i = 0; i < 4; i++) {
      wU32.u32(1000 + i);
    }
    byte[] arrU32 = wU32.toByteArray();
    check(arrU32.length == 12 + 4 * 4, "u32 array length is 28B");
    DecodedBettingRequest dU32 = L007BettingWireDecoder.decode(arrU32);
    check(
        dU32 != null
            && dU32.optionId() == 2
            && dU32.stake() == 400L
            && dU32.elementCount() == 4
            && dU32.format() == WireFormat.ARRAY_U32_ELEMENTS,
        "12 + count*4 native array decoded without truncation");

    // Variable-length native array (12 + count * 8): count = 3 -> 36 bytes
    PacketWriter wU64 = new PacketWriter().u32(4).u16(19).u16(14652).u32(3);
    for (int i = 0; i < 3; i++) {
      wU64.u64(900000L + i);
    }
    byte[] arrU64 = wU64.toByteArray();
    check(arrU64.length == 12 + 3 * 8, "u64 array length is 36B");
    DecodedBettingRequest dU64 = L007BettingWireDecoder.decode(arrU64);
    check(
        dU64 != null
            && dU64.optionId() == 4
            && dU64.stake() == 300L
            && dU64.elementCount() == 3
            && dU64.format() == WireFormat.ARRAY_U64_ELEMENTS,
        "12 + count*8 native array decoded without truncation");

    // Max valid u32 array: count = 1000 -> 4012B <= 4096B
    PacketWriter wMax = new PacketWriter().u32(1).u16(1).u16(14652).u32(1000);
    for (int i = 0; i < 1000; i++) {
      wMax.u32(i);
    }
    check(
        L007BettingWireDecoder.readBettingStake(wMax.toByteArray()) == 100_000L,
        "max count=1000 u32 array (4012B) accepted");

    // Boundary rejections
    check(L007BettingWireDecoder.readBettingStake(null) == 0L, "null payload rejected");
    check(L007BettingWireDecoder.readBettingStake(new byte[7]) == 0L, "<8B payload rejected");
    check(
        L007BettingWireDecoder.readBettingStake(
                new PacketWriter().u32(1).u16(1).u16(14652).u32(0).toByteArray())
            == 0L,
        "count == 0 rejected");
    check(
        L007BettingWireDecoder.readBettingStake(
                new PacketWriter().u32(1).u16(1).u16(14652).u32(1001).toByteArray())
            == 0L,
        "count > 1000 rejected");
    // Length > 4096 rejected (511 * 8 + 12 = 4100 > 4096)
    PacketWriter wTooLong = new PacketWriter().u32(1).u16(1).u16(14652).u32(511);
    for (int i = 0; i < 511; i++) {
      wTooLong.u64(i);
    }
    check(wTooLong.size() == 4100, "oversized payload is 4100B");
    check(
        L007BettingWireDecoder.readBettingStake(wTooLong.toByteArray()) == 0L,
        "payload > 4096B rejected");
    // Mismatched tail rejected (count=2, only 6 trailing bytes)
    byte[] badTail = new PacketWriter().u32(1).u16(1).u16(14652).u32(2).u32(1).u16(2).toByteArray();
    check(L007BettingWireDecoder.readBettingStake(badTail) == 0L, "mismatched array tail rejected");
    // Stake exceeding MAX_BET_STAKE rejected
    byte[] overStake =
        new PacketWriter().u32(1).u32((int) (L007BettingWireDecoder.MAX_BET_STAKE + 1L)).toByteArray();
    check(L007BettingWireDecoder.readBettingStake(overStake) == 0L, "stake > MAX_BET_STAKE rejected");
  }

  private static void verifyActivatedListAndDynamicOdds(
      Database db, P12WaveStateDao dao, L007BettingLifecycleEngine engine) {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");

    // Empty database -> empty 0x5C6E array decodes cleanly
    List<Packet> emptySink = new ArrayList<>();
    check(
        L007BettingProtocolHandler.tryHandle(
            dao, alice, new Packet(L007BettingProtocolHandler.OP_C2S_ACTIVATED_LIST, new byte[0]),
            emptySink::add),
        "0xC5DB handled when no rounds exist");
    check(emptySink.size() == 1, "0xC5DB emitted 1 reply");
    check(
        emptySink.get(0).opcode() == L007BettingProtocolHandler.OP_S2C_ACTIVATED_LIST_RESULT,
        "0xC5DB reply opcode is 0x5C6E");
    check(
        L007BettingProtocolHandler.decodeActivatedBettingList(emptySink.get(0).body()).isEmpty(),
        "empty 0x5C6E decodes to 0 entries");

    // Enforce closeAt > openAt
    boolean rejectedWindow = false;
    try {
      engine.openRound(500, 10_000L, 10_000L, 500);
    } catch (BusinessRejectionException expected) {
      rejectedWindow = true;
    }
    check(rejectedWindow, "openRound rejects closeAt <= openAt");

    // Open round 101 with 5% fee (500 bps) and idempotent re-open
    long openAt = System.currentTimeMillis();
    long closeAt = openAt + 60_000L;
    check(engine.openRound(101, openAt, closeAt, 500), "openRound 101 succeeds");
    check(!engine.openRound(101, openAt, closeAt, 500), "idempotent re-open returns false");

    // Alice bets 1000 on opt 1, Bob bets 3000 on opt 2 -> totalPool=4000, fee=5% -> distributable=3800
    // Expected odds: opt1 = 3800/1000 = 3.8, opt2 = 3800/3000 = 1.266666...
    check(
        ((Number)
                    dispatchP12(
                            db,
                            alice,
                            P12EconomyService.OP_BETTING_REQUEST,
                            new PacketWriter().u32(1).u32(1000).toByteArray())
                        .get("Result"))
                .intValue()
            == 0,
        "Alice places 1000 on opt 1");
    check(
        ((Number)
                    dispatchP12(
                            db,
                            bob,
                            P12EconomyService.OP_BETTING_REQUEST,
                            new PacketWriter().u32(2).u32(3000).toByteArray())
                        .get("Result"))
                .intValue()
            == 0,
        "Bob places 3000 on opt 2");

    Map<Integer, Double> dynamicOdds =
        L007BettingProtocolHandler.computeDynamicOdds(4000L, 500, Map.of(1, 1000L, 2, 3000L));
    checkClose(dynamicOdds.get(1), 3.8, "opt1 dynamic odds == 3.8");
    checkClose(dynamicOdds.get(2), 3800.0 / 3000.0, "opt2 dynamic odds == 1.266667");

    // Query 0xC5DB -> decode 0x5C6E round-trip
    List<Packet> activeSink = new ArrayList<>();
    check(
        L007BettingProtocolHandler.tryHandle(
            dao, alice, new Packet(L007BettingProtocolHandler.OP_C2S_ACTIVATED_LIST, new byte[0]),
            activeSink::add),
        "0xC5DB handled with active round");
    List<ActivatedBettingEntry> decoded =
        L007BettingProtocolHandler.decodeActivatedBettingList(activeSink.get(0).body());
    check(decoded.size() == 1, "0x5C6E contains 1 active round");
    ActivatedBettingEntry e = decoded.get(0);
    check(e.roundId() == 101, "roundId == 101");
    check(e.stateCode() == L007BettingProtocolHandler.STATE_CODE_OPEN, "stateCode == OPEN");
    check(e.totalPoolStake() == 4000L, "totalPoolStake == 4000");
    check(e.totalTickets() == 2, "totalTickets == 2");
    check(e.feeBps() == 500, "feeBps == 500");
    check(e.closeAtMillis() == closeAt, "closeAtMillis matches");
    check(e.optionCount() == 2, "optionCount == 2");
    checkClose(e.minEstimatedOdds(), 3800.0 / 3000.0, "minEstimatedOdds matches favorite");
    checkClose(e.maxEstimatedOdds(), 3.8, "maxEstimatedOdds matches underdog");

    // Millisecond-precision close: 1ms before closeAt keeps OPEN, at closeAt transitions to CLOSED
    check(engine.tick(closeAt - 1L).isEmpty(), "1ms before closeAt does not close round");
    List<Integer> closed = engine.tick(closeAt);
    check(closed.size() == 1 && closed.get(0) == 101, "at closeAt round 101 closes");
    check(engine.tick(closeAt + 500L).isEmpty(), "subsequent tick is idempotent");

    // CLOSED round still appears in 0x5C6E with STATE_CODE_CLOSED
    List<ActivatedBettingEntry> afterClose =
        L007BettingProtocolHandler.decodeActivatedBettingList(
            L007BettingProtocolHandler.handleActivatedBettingList(dao).body());
    check(
        afterClose.size() == 1
            && afterClose.get(0).stateCode() == L007BettingProtocolHandler.STATE_CODE_CLOSED,
        "CLOSED round appears in 0x5C6E with CLOSED state");
  }

  private static void verifySettlementAndRewardNoticeFlip(
      Database db,
      P12WaveStateDao dao,
      L007BettingLifecycleEngine engine,
      Map<Integer, List<Packet>> pushedByChar) {
    Session alice = makeSession(101, 1L, "Alice");
    pushedByChar.clear();

    // Settle round 101: opt 1 wins (Alice wins, Bob loses)
    SettlementOutcome outcome = engine.settleRound(101, 1, "AliceChamp", 1_070_000L);
    check(outcome.transitioned(), "round 101 settled");
    check(
        outcome.notifiedCharacters().equals(List.of(101)),
        "only winning character 101 notified on settlement");
    check(
        pushedByChar.getOrDefault(101, List.of()).size() == 1
            && decodeRewardNotice(pushedByChar.get(101).get(0)),
        "Alice received 0x00A7(IsAcquireable=true) on settlement");
    check(!pushedByChar.containsKey(102), "losing character Bob not pushed acquireable=true");

    // Settled round no longer appears in 0xC5DB active list
    check(
        L007BettingProtocolHandler.decodeActivatedBettingList(
                L007BettingProtocolHandler.handleActivatedBettingList(dao).body())
            .isEmpty(),
        "SETTLED round excluded from 0x5C6E active list");

    // Login push: Alice gets true, Bob gets false
    List<Packet> aliceLogin = new ArrayList<>();
    check(
        L007BettingProtocolHandler.pushRewardStatusOnLogin(dao, 101, aliceLogin::add),
        "Alice login has acquireable reward");
    check(decodeRewardNotice(aliceLogin.get(0)), "Alice login 0x00A7 IsAcquireable=true");

    List<Packet> bobLogin = new ArrayList<>();
    check(
        !L007BettingProtocolHandler.pushRewardStatusOnLogin(dao, 102, bobLogin::add),
        "Bob login has no acquireable reward");
    check(!decodeRewardNotice(bobLogin.get(0)), "Bob login 0x00A7 IsAcquireable=false");

    // Alice claims via P12 0xAB57, then post-claim push flips 0x00A7 to false
    Map<String, Object> claimReply =
        dispatchP12(db, alice, P12EconomyService.OP_BETTING_REWARD, new byte[0]);
    check(Boolean.TRUE.equals(claimReply.get("IsSucceeded")), "Alice claims settled reward");

    List<Packet> afterClaim = new ArrayList<>();
    check(
        !L007BettingProtocolHandler.pushRewardStatusAfterClaim(dao, 101, afterClaim::add),
        "Alice acquireable flips to false after claim");
    check(!decodeRewardNotice(afterClaim.get(0)), "post-claim 0x00A7 IsAcquireable=false");
  }

  private static void verifyExplicitVoidFullRefundAndIdempotency(
      Database db,
      P12WaveStateDao dao,
      L007BettingLifecycleEngine engine,
      Map<Integer, List<Packet>> pushedByChar)
      throws Exception {
    Session alice = makeSession(101, 1L, "Alice");
    Session bob = makeSession(102, 2L, "Bob");
    Session carol = makeSession(103, 3L, "Carol");

    long aliceBefore = goldOf(db, 101);
    long bobBefore = goldOf(db, 102);
    long carolBefore = goldOf(db, 103);

    long openAt = System.currentTimeMillis();
    long closeAt = openAt + 60_000L;
    check(engine.openRound(202, openAt, closeAt, 500), "openRound 202 succeeds");

    // Place multiple tickets across Alice, Bob, Carol (including 2 tickets for Alice)
    check(
        ((Number)
                    dispatchP12(
                            db,
                            alice,
                            P12EconomyService.OP_BETTING_REQUEST,
                            new PacketWriter().u32(1).u32(1200).toByteArray())
                        .get("Result"))
                .intValue()
            == 0,
        "Alice places 1200 on round 202");
    check(
        ((Number)
                    dispatchP12(
                            db,
                            alice,
                            P12EconomyService.OP_BETTING_REQUEST,
                            new PacketWriter().u32(2).u32(800).toByteArray())
                        .get("Result"))
                .intValue()
            == 0,
        "Alice places 800 on round 202");
    check(
        ((Number)
                    dispatchP12(
                            db,
                            bob,
                            P12EconomyService.OP_BETTING_REQUEST,
                            new PacketWriter().u32(2).u32(3500).toByteArray())
                        .get("Result"))
                .intValue()
            == 0,
        "Bob places 3500 on round 202");
    check(
        ((Number)
                    dispatchP12(
                            db,
                            carol,
                            P12EconomyService.OP_BETTING_REQUEST,
                            new PacketWriter().u32(1).u32(500).toByteArray())
                        .get("Result"))
                .intValue()
            == 0,
        "Carol places 500 on round 202");

    check(goldOf(db, 101) == aliceBefore - 2000L, "Alice deducted 2000");
    check(goldOf(db, 102) == bobBefore - 3500L, "Bob deducted 3500");
    check(goldOf(db, 103) == carolBefore - 500L, "Carol deducted 500");

    // Explicitly void round 202 while OPEN -> VOID_REFUNDING + 0x00A7(true) to all 3 bettors
    pushedByChar.clear();
    VoidOutcome voidOutcome = engine.voidRound(202, "MATCH_CANCELLED", 2_010_000L);
    check(voidOutcome.transitioned(), "voidRound 202 transitioned");
    check(
        L007BettingLifecycleEngine.STATE_VOID_REFUNDING.equals(voidOutcome.finalState()),
        "round 202 enters VOID_REFUNDING");
    check(voidOutcome.totalRefundPool() == 6000L, "void totalRefundPool == 6000");
    check(
        voidOutcome.notifiedCharacters().equals(List.of(101, 102, 103)),
        "all 3 bettors notified on void");
    for (int charId : List.of(101, 102, 103)) {
      List<Packet> pkts = pushedByChar.getOrDefault(charId, List.of());
      check(pkts.size() == 1 && decodeRewardNotice(pkts.get(0)),
          "char " + charId + " pushed 0x00A7(IsAcquireable=true) on void");
      check(
          L007BettingProtocolHandler.hasAcquireableReward(dao, charId),
          "char " + charId + " hasAcquireableReward == true in VOID_REFUNDING");
    }

    // Idempotent second void call is a no-op
    VoidOutcome repeatVoid = engine.voidRound(202, "MATCH_CANCELLED", 2_011_000L);
    check(!repeatVoid.transitioned(), "repeat voidRound is idempotent no-op");

    // Alice claims full original-route refund (2000 gold) -> 0x00A7 flips to false
    pushedByChar.clear();
    long aliceRefunded = engine.claimVoidRefund(202, 101, 2_015_000L);
    check(aliceRefunded == 2000L, "Alice received 100% original-route refund of 2000");
    check(goldOf(db, 101) == aliceBefore, "Alice gold restored to exact pre-bet balance");
    check(
        pushedByChar.getOrDefault(101, List.of()).size() == 1
            && !decodeRewardNotice(pushedByChar.get(101).get(0)),
        "Alice received 0x00A7(IsAcquireable=false) after void refund");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key = ?",
                L007BettingLifecycleEngine.voidRefundIdemKey(202, 101))
            == 1L,
        "independent idempotency key l007:bet:void:202:101 recorded in ledger");

    // Second claim by Alice rejected with 0 refund and no gold change
    long aliceRepeat = engine.claimVoidRefund(202, 101, 2_016_000L);
    check(aliceRepeat == 0L, "Alice second void refund claim rejected");
    check(goldOf(db, 101) == aliceBefore, "Alice gold unchanged on second claim attempt");

    // Sweep remaining bettors (Bob & Carol) -> round transitions to final VOID
    Map<Integer, Long> swept = engine.refundAllVoidTickets(202, 2_020_000L);
    check(swept.equals(Map.of(102, 3500L, 103, 500L)), "Bob and Carol refunded 3500 and 500");
    check(goldOf(db, 102) == bobBefore, "Bob gold 100% restored");
    check(goldOf(db, 103) == carolBefore, "Carol gold 100% restored");
    check(
        !decodeRewardNotice(pushedByChar.get(102).get(0)),
        "Bob received 0x00A7(IsAcquireable=false) after void refund");
    check(
        !decodeRewardNotice(pushedByChar.get(103).get(0)),
        "Carol received 0x00A7(IsAcquireable=false) after void refund");

    RoundStateSnapshot finalSnap = engine.loadRound(202);
    check(
        finalSnap != null && L007BettingLifecycleEngine.STATE_VOID.equals(finalSnap.state()),
        "round 202 finalized to VOID after all tickets refunded");
    check(
        queryLong(
                db,
                "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = 202 AND status != 'REFUNDED'")
            == 0L,
        "all tickets in round 202 marked REFUNDED");
    check(
        "VOID".equals(queryString(db, "SELECT state FROM p12_betting_round WHERE round_id = 202")),
        "DB state is VOID");

    // Verify pool balance in double-entry journal drained to exactly 0
    long poolRemaining =
        queryLong(
            db,
            "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
                + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
                + " FROM economy_double_entry_journal",
            "betting:round:202",
            "betting:round:202");
    check(poolRemaining == 0L, "betting:round:202 pool balance conserved at exactly 0");
  }

  private static void deleteTempDir(Path tempDir) {
    try {
      Files.walk(tempDir)
          .sorted((a, b) -> b.compareTo(a))
          .forEach(p -> {
            try {
              Files.deleteIfExists(p);
            } catch (Exception ignored) {
              // temp cleanup best-effort
            }
          });
    } catch (Exception ignored) {
      // temp cleanup best-effort
    }
  }

  private static void verifySingleCharacterIsolation() throws Exception {
    Path tempDir = Files.createTempDirectory("l007-isolation-");
    Database db = new Database(tempDir.resolve("isolation.db").toString());
    try {
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Map<Integer, List<Packet>> pushed = new LinkedHashMap<>();
      java.util.function.BiConsumer<Integer, Packet> failingSink =
          (charId, packet) -> {
            if (charId == 101) {
              throw new RuntimeException("session closed");
            }
            pushed.computeIfAbsent(charId, ignored -> new ArrayList<>()).add(packet);
          };

      int directPushed =
          L007BettingProtocolHandler.pushRewardStatusToCharacters(
              List.of(101, 102, 103), true, failingSink);
      check(directPushed == 2, "pushRewardStatusToCharacters returns count of successful pushes");
      pushed.clear();

      try (L007BettingLifecycleEngine engine = new L007BettingLifecycleEngine(dao, failingSink)) {
        long openAt = System.currentTimeMillis();
        check(engine.openRound(301, openAt, openAt + 60_000L, 500), "openRound 301 succeeds");

        Session alice = makeSession(101, 1L, "Alice");
        Session bob = makeSession(102, 2L, "Bob");
        Session carol = makeSession(103, 3L, "Carol");
        check(
            ((Number)
                        dispatchP12(
                                db,
                                alice,
                                P12EconomyService.OP_BETTING_REQUEST,
                                new PacketWriter().u32(1).u32(1000).toByteArray())
                            .get("Result"))
                    .intValue()
                == 0,
            "Alice bets 1000 on round 301");
        check(
            ((Number)
                        dispatchP12(
                                db,
                                bob,
                                P12EconomyService.OP_BETTING_REQUEST,
                                new PacketWriter().u32(2).u32(2000).toByteArray())
                            .get("Result"))
                    .intValue()
                == 0,
            "Bob bets 2000 on round 301");
        check(
            ((Number)
                        dispatchP12(
                                db,
                                carol,
                                P12EconomyService.OP_BETTING_REQUEST,
                                new PacketWriter().u32(1).u32(1500).toByteArray())
                            .get("Result"))
                    .intValue()
                == 0,
            "Carol bets 1500 on round 301");

        // Soft-delete Bob (102)
        exec(db, "UPDATE game_character SET delete_at = '2026-01-01 00:00:00' WHERE id = 102");

        // voidRound pushes 0x00A7(true): 101 throws, 102 & 103 still notified
        VoidOutcome voidOutcome = engine.voidRound(301, "ISOLATION_VOID", openAt + 1000L);
        check(voidOutcome.transitioned(), "round 301 voided");
        check(!pushed.containsKey(101), "char 101 push failed and was isolated");
        check(
            pushed.getOrDefault(102, List.of()).size() == 1
                && decodeRewardNotice(pushed.get(102).get(0)),
            "char 102 received 0x00A7(true) despite 101 throwing");
        check(
            pushed.getOrDefault(103, List.of()).size() == 1
                && decodeRewardNotice(pushed.get(103).get(0)),
            "char 103 received 0x00A7(true) despite 101 throwing");

        // refundAllVoidTickets: 101 commits despite push error, 102 skipped (soft-deleted), 103 refunded
        pushed.clear();
        Map<Integer, Long> refunded = engine.refundAllVoidTickets(301, openAt + 2000L);
        check(
            refunded.equals(Map.of(101, 1000L, 103, 1500L)),
            "refundAllVoidTickets refunded 101 and 103 while isolating 102");
        check(goldOf(db, 101) == 100_000L, "Alice gold 100% restored despite push exception");
        check(goldOf(db, 103) == 100_000L, "Carol gold 100% restored despite Bob soft-delete");
        check(goldOf(db, 102) == 98_000L, "soft-deleted Bob gold untouched");
        check(
            "PLACED"
                .equals(
                    queryString(
                        db,
                        "SELECT status FROM p12_betting_ticket WHERE round_id = 301 AND character_id = 102")),
            "soft-deleted Bob ticket remains PLACED");
        check(
            pushed.getOrDefault(103, List.of()).size() == 1
                && !decodeRewardNotice(pushed.get(103).get(0)),
            "Carol received 0x00A7(false) after void refund");
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteTempDir(tempDir);
    }
  }

  private static void verifyLegacySchemaMigrationAndIdleTickReadOnly() throws Exception {
    Path tempDir = Files.createTempDirectory("l007-legacy-schema-");
    Database db = new Database(tempDir.resolve("legacy.db").toString());
    try {
      seedSchema(db);
      long closeAt = 5_000_000L;
      // Manually create legacy p12_betting_round WITHOUT settled_total_pool / settled_win_pool
      exec(
          db,
          "CREATE TABLE p12_betting_round ("
              + "round_id INTEGER PRIMARY KEY, state TEXT NOT NULL,"
              + " winning_option INTEGER NOT NULL DEFAULT -1,"
              + " win_player_name TEXT NOT NULL DEFAULT '',"
              + " fee_bps INTEGER NOT NULL DEFAULT 0,"
              + " close_at INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
      exec(
          db,
          "INSERT INTO p12_betting_round(round_id,state,winning_option,win_player_name,fee_bps,close_at,updated_at)"
              + " VALUES(401, 'OPEN', -1, '', 500, " + closeAt + ", 4900000)");
      exec(
          db,
          "CREATE TABLE p12_betting_ticket ("
              + "ticket_id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " round_id INTEGER NOT NULL, option_id INTEGER NOT NULL,"
              + " stake INTEGER NOT NULL, status TEXT NOT NULL, updated_at INTEGER NOT NULL)");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      // First read-only entry point must auto-migrate without no such column error
      check(
          !L007BettingProtocolHandler.hasAcquireableReward(dao, 101),
          "hasAcquireableReward succeeds on legacy schema");

      try (L007BettingLifecycleEngine engine = new L007BettingLifecycleEngine(dao, null)) {
        RoundStateSnapshot snap = engine.loadRound(401);
        check(
            snap != null
                && L007BettingLifecycleEngine.STATE_OPEN.equals(snap.state())
                && snap.settledTotalPool() == -1L
                && snap.settledWinPool() == -1L,
            "loadRound succeeds on migrated legacy schema");

        boolean hasTotalPool = false;
        boolean hasWinPool = false;
        try (Connection conn = db.open();
            Statement st = conn.createStatement();
            ResultSet rs = st.executeQuery("PRAGMA table_info(p12_betting_round)")) {
          while (rs.next()) {
            String col = rs.getString("name");
            if ("settled_total_pool".equals(col)) {
              hasTotalPool = true;
            } else if ("settled_win_pool".equals(col)) {
              hasWinPool = true;
            }
          }
        }
        check(hasTotalPool && hasWinPool, "legacy table migrated with settled_total_pool and settled_win_pool");

        // Idle tick when no round is due must not acquire SQLite write lock:
        // Hold BEGIN IMMEDIATE on a separate raw connection; read-only tick must still succeed immediately.
        try (Connection writeLocker =
            java.sql.DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("legacy.db"))) {
          try (Statement st = writeLocker.createStatement()) {
            st.execute("BEGIN IMMEDIATE");
          }
          try {
            check(
                engine.tick(closeAt - 1000L).isEmpty(),
                "idle tick 1 returns empty without acquiring write lock");
            check(
                engine.tick(closeAt - 500L).isEmpty(),
                "idle tick 2 returns empty without acquiring write lock");
          } finally {
            try (Statement st = writeLocker.createStatement()) {
              st.execute("ROLLBACK");
            }
          }
        }

        // Settle migrated legacy round
        SettlementOutcome outcome = engine.settleRound(401, 1, "LegacyWinner", closeAt + 1000L);
        check(outcome.transitioned(), "settleRound succeeds on migrated legacy round");
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteTempDir(tempDir);
    }
  }

  private static void verifyLegacyFallbackVoidRefundAndSoftDelete() throws Exception {
    Path tempDir = Files.createTempDirectory("l007-legacy-fallback-");
    Database db = new Database(tempDir.resolve("fallback.db").toString());
    String prevFallback = System.getProperty("jfzr.ledger.legacyFallback");
    System.setProperty("jfzr.ledger.legacyFallback", "true");
    try {
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (L007BettingLifecycleEngine engine = new L007BettingLifecycleEngine(dao, null)) {
        long openAt = System.currentTimeMillis();
        check(engine.openRound(501, openAt, openAt + 60_000L, 500), "openRound 501 succeeds");

        // Simulate legacy-mode bets (no economy_double_entry_journal entries exist)
        exec(
            db,
            "CREATE TABLE IF NOT EXISTS p12_betting_ticket ("
                + "ticket_id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
                + " round_id INTEGER NOT NULL, option_id INTEGER NOT NULL,"
                + " stake INTEGER NOT NULL, status TEXT NOT NULL, updated_at INTEGER NOT NULL)");
        exec(db, "UPDATE game_character SET gold = gold - 1000 WHERE id = 101");
        exec(db, "UPDATE game_character SET gold = gold - 500 WHERE id = 102");
        exec(db, "UPDATE game_character SET gold = gold - 800 WHERE id = 103");
        exec(
            db,
            "INSERT INTO p12_betting_ticket(character_id, round_id, option_id, stake, status, updated_at)"
                + " VALUES(101, 501, 1, 1000, 'PLACED', " + openAt + "),"
                + " (102, 501, 2, 500, 'PLACED', " + openAt + "),"
                + " (103, 501, 1, 800, 'PLACED', " + openAt + ")");

        // Raise Bob wallet near Integer.MAX_VALUE to trigger overflow mail refund
        long nearCap = (long) Integer.MAX_VALUE - 100L;
        exec(db, "UPDATE game_character SET gold = " + nearCap + " WHERE id = 102");
        // Soft-delete Carol (103)
        exec(db, "UPDATE game_character SET delete_at = '2026-01-01 00:00:00' WHERE id = 103");

        VoidOutcome voided = engine.voidRound(501, "FALLBACK_VOID", openAt + 1000L);
        check(voided.transitioned(), "round 501 voided under legacyFallback");

        // Soft-deleted Carol directly rejected by readWalletInTx
        boolean carolRejected = false;
        try {
          engine.claimVoidRefund(501, 103, openAt + 1100L);
        } catch (BusinessRejectionException expected) {
          carolRejected = true;
        }
        check(carolRejected, "soft-deleted Carol rejected on claimVoidRefund");
        check(goldOf(db, 103) == 99_200L, "soft-deleted Carol gold unchanged");

        // Batch sweep refunds Alice directly and Bob via overflow mail, skipping Carol
        Map<Integer, Long> swept = engine.refundAllVoidTickets(501, openAt + 1200L);
        check(
            swept.equals(Map.of(101, 1000L, 102, 500L)),
            "legacyFallback refunded Alice (direct) and Bob (mail)");
        check(goldOf(db, 101) == 100_000L, "Alice gold restored directly under legacyFallback");
        check(goldOf(db, 102) == nearCap, "Bob wallet stayed at near-cap while overflow mailed");
        check(
            queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM track2_mail WHERE owner = 102")
                == 500L,
            "Bob received 500 gold overflow refund via track2_mail under legacyFallback");
        check(goldOf(db, 103) == 99_200L, "soft-deleted Carol gold still unchanged after sweep");
      }
    } finally {
      if (prevFallback == null) {
        System.clearProperty("jfzr.ledger.legacyFallback");
      } else {
        System.setProperty("jfzr.ledger.legacyFallback", prevFallback);
      }
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteTempDir(tempDir);
    }
  }

  private static void verifyNegativeWinningOptionAndZeroStakeGuard() throws Exception {
    Path tempDir = Files.createTempDirectory("l007-option-zero-stake-");
    Database db = new Database(tempDir.resolve("guard.db").toString());
    try {
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (L007BettingLifecycleEngine engine = new L007BettingLifecycleEngine(dao, null)) {
        long openAt = System.currentTimeMillis();
        // Round A (601): reject negative winningOption
        check(engine.openRound(601, openAt, openAt + 60_000L, 500), "openRound 601 succeeds");
        check(engine.closeRound(601, openAt + 1000L), "closeRound 601 succeeds");
        boolean negRejected = false;
        try {
          engine.settleRound(601, -1, "Bad", openAt + 2000L);
        } catch (BusinessRejectionException expected) {
          negRejected = true;
        }
        check(negRejected, "settleRound rejects winningOption < 0");
        RoundStateSnapshot snapA = engine.loadRound(601);
        check(
            snapA != null
                && L007BettingLifecycleEngine.STATE_CLOSED.equals(snapA.state())
                && snapA.winningOption() == -1,
            "round 601 remains CLOSED with winning_option == -1 after negative option rejection");

        // Round B (602): valid ticket + injected stake=0 dirty PLACED row must still converge to VOID
        exec(db, "DROP TABLE IF EXISTS p12_betting_ticket");
        exec(
            db,
            "CREATE TABLE p12_betting_ticket ("
                + "ticket_id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
                + " round_id INTEGER NOT NULL, option_id INTEGER NOT NULL,"
                + " stake INTEGER NOT NULL, status TEXT NOT NULL, updated_at INTEGER NOT NULL)");
        check(engine.openRound(602, openAt, openAt + 60_000L, 500), "openRound 602 succeeds");
        Session alice = makeSession(101, 1L, "Alice");
        check(
            ((Number)
                        dispatchP12(
                                db,
                                alice,
                                P12EconomyService.OP_BETTING_REQUEST,
                                new PacketWriter().u32(1).u32(1000).toByteArray())
                            .get("Result"))
                    .intValue()
                == 0,
            "Alice bets 1000 on round 602");
        exec(
            db,
            "INSERT INTO p12_betting_ticket(character_id, round_id, option_id, stake, status, updated_at)"
                + " VALUES(102, 602, 1, 0, 'PLACED', " + openAt + ")");

        VoidOutcome voidB = engine.voidRound(602, "ZERO_STAKE_TEST", openAt + 3000L);
        check(voidB.transitioned(), "round 602 voided");
        Map<Integer, Long> sweptB = engine.refundAllVoidTickets(602, openAt + 4000L);
        check(sweptB.equals(Map.of(101, 1000L)), "Alice refunded 1000 on round 602");
        check(goldOf(db, 101) == 100_000L, "Alice gold restored on round 602");
        RoundStateSnapshot snapB = engine.loadRound(602);
        check(
            snapB != null && L007BettingLifecycleEngine.STATE_VOID.equals(snapB.state()),
            "round 602 converged to VOID despite stake=0 dirty PLACED row");
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteTempDir(tempDir);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyWireDecoder();
    Path tempDir = Files.createTempDirectory("l007-betting-lifecycle-");
    Database db = new Database(tempDir.resolve("l007.db").toString());
    try {
      seedSchema(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Map<Integer, List<Packet>> pushedByChar = new LinkedHashMap<>();
      try (L007BettingLifecycleEngine engine =
          new L007BettingLifecycleEngine(
              dao,
              (charId, packet) ->
                  pushedByChar.computeIfAbsent(charId, ignored -> new ArrayList<>()).add(packet))) {
        verifyActivatedListAndDynamicOdds(db, dao, engine);
        verifySettlementAndRewardNoticeFlip(db, dao, engine, pushedByChar);
        verifyExplicitVoidFullRefundAndIdempotency(db, dao, engine, pushedByChar);
      }
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      deleteTempDir(tempDir);
    }
    verifySingleCharacterIsolation();
    verifyLegacySchemaMigrationAndIdleTickReadOnly();
    verifyLegacyFallbackVoidRefundAndSoftDelete();
    verifyNegativeWinningOptionAndZeroStakeGuard();
    System.out.println("L007_BETTING_LIFECYCLE_TEST PASS assertions=" + assertions);
  }
}
