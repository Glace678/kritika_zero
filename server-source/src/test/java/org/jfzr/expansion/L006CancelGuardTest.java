// 【模块职责】验证 L006 取消守卫的预赛战绩拦截、无排期默认赛季报名态对齐与 0x6F63 统一收口。
// 【上游入口与下游输出】使用临时 SQLite 库驱动 L006PacketDispatcher、L006TournamentGuardService 与 L006WireCodec。
// 【线程模型与不变量】单 JVM 串行断言已打预赛角色不可借退赛洗白、无排期未开打角色可合法退赛、0x6F63 与 0x65F4 共享守卫且 0x65F4(false) 不被误拦。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L006TournamentStore/GuardService/Dispatcher 取消语义后必须运行本测试。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006Opcodes;
import org.jfzr.expansion.l006.L006PacketDispatcher;
import org.jfzr.expansion.l006.L006TournamentGuardService;
import org.jfzr.expansion.l006.L006TournamentGuardService.UpdateCancelResult;
import org.jfzr.expansion.l006.L006WireCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L006CancelGuardTest {
  private L006CancelGuardTest() {}

  public static void main(String[] args) throws Exception {
    runWithDb("l006-cg-prelim-", L006CancelGuardTest::testPrelimPlayedResetToRegisteredBlocked);
    runWithDb("l006-cg-nosched-", L006CancelGuardTest::testUnscheduledDefaultSeasonLegalCancel);
    runWithDb("l006-cg-locked-", L006CancelGuardTest::testCancelApplyBlockedInFinalsAndCrownLock);
    runWithDb("l006-cg-query-", L006CancelGuardTest::testUpdateCancelFalseQueryNotBlocked);
    runWithDb("l006-cg-legacy-", L006CancelGuardTest::testLegacyEntryTableWithoutPrelimColumns);
    testCancelApplyWireCodecByteExact();
    System.out.println("PASS: L006CancelGuardTest (all 6 suites passed)");
  }

  @FunctionalInterface
  private interface DbSuite {
    void run(P12WaveStateDao dao) throws Exception;
  }

  private static void runWithDb(String prefix, DbSuite suite) throws Exception {
    Path dir = Files.createTempDirectory(prefix);
    Path dbPath = dir.resolve("l006_cancel_guard.db");
    try (Database db = new Database(dbPath.toString())) {
      suite.run(new P12WaveStateDao(db));
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }

  private static void testPrelimPlayedResetToRegisteredBlocked(P12WaveStateDao dao) throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(
        dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 2);
    check(PvpMatchService.applyTournament(dao, season, 6001, "Winner1").success(), "Winner1 apply");
    check(PvpMatchService.applyTournament(dao, season, 6002, "Loser1").success(), "Loser1 apply");

    // Both play 1 prelim match with qualify threshold = 2:
    // Winner1 has prelim_wins=1, state=REGISTERED; Loser1 has prelim_losses=1, state=REGISTERED.
    check(PvpMatchService.joinTournamentPrelim(dao, season, 6001, "Winner1").success(), "Winner1 join prelim");
    var matched = PvpMatchService.joinTournamentPrelim(dao, season, 6002, "Loser1");
    check(matched.success() && matched.roomSerial() > 0, "prelim matched");
    PvpMatchService.settleMatch(dao, matched.roomSerial(), 6001, 6002, false);

    check("REGISTERED".equals(entryState(dao, season, 6001)), "Winner1 returned to REGISTERED");
    check("REGISTERED".equals(entryState(dao, season, 6002)), "Loser1 returned to REGISTERED");
    check(queryInt(dao, "SELECT prelim_wins FROM pvp_tournament_entry WHERE season_id=1 AND character_id=6001") == 1,
        "Winner1 has prelim_wins=1");
    check(queryInt(dao, "SELECT prelim_losses FROM pvp_tournament_entry WHERE season_id=1 AND character_id=6002") == 1,
        "Loser1 has prelim_losses=1");

    // Guard service direct check
    UpdateCancelResult loserGuard =
        L006TournamentGuardService.handleUpdateCancel(dao, season, 6002, now + 10);
    check(!loserGuard.cancelled() && loserGuard.resultCode() != 0, "loser direct cancel rejected");
    check("PRELIM_ALREADY_PLAYED".equals(loserGuard.reason()),
        "loser reject reason is PRELIM_ALREADY_PLAYED, got " + loserGuard.reason());

    UpdateCancelResult winnerGuard =
        L006TournamentGuardService.handleUpdateCancel(dao, season, 6001, now + 11);
    check(!winnerGuard.cancelled() && winnerGuard.resultCode() != 0, "1-win direct cancel rejected");
    check("PRELIM_ALREADY_PLAYED".equals(winnerGuard.reason()),
        "winner reject reason is PRELIM_ALREADY_PLAYED, got " + winnerGuard.reason());

    // Dispatcher 0x65F4(IsCancel=true) and 0x6F63 must both reject Loser1 and Winner1
    Session loserSession = newSession(6002, "Loser1");
    Session winnerSession = newSession(6001, "Winner1");

    Packet loser65f4 = dispatchOne(dao, loserSession, new Packet(L006Opcodes.C2S_UPDATE_PVP_TOURNAMENT_CANCEL, new byte[] {1}));
    check(loser65f4.opcode() == L006Opcodes.S2C_UPDATE_PVP_TOURNAMENT_CANCEL, "0x65F4 reply opcode");
    check(!L006WireCodec.decodeTournamentCancel(loser65f4.body()).isCancel(), "Loser1 0x65F4 rejected");

    Packet loser6f63 = dispatchOne(dao, loserSession, new Packet(L006Opcodes.OP_CANCEL_APPLY_TOURN, new byte[0]));
    check(loser6f63.opcode() == L006Opcodes.S2C_CANCEL_APPLY_PVP_TOURNAMENT, "0x6F63 reply opcode 0x371D");
    check(L006WireCodec.decodeCancelApplyTournament(loser6f63.body()).result() != 0, "Loser1 0x6F63 rejected");

    Packet winner6f63 = dispatchOne(dao, winnerSession, new Packet(L006Opcodes.OP_CANCEL_APPLY_TOURN, new byte[0]));
    check(L006WireCodec.decodeCancelApplyTournament(winner6f63.body()).result() != 0, "Winner1 0x6F63 rejected");

    check("REGISTERED".equals(entryState(dao, season, 6001)), "Winner1 stays REGISTERED");
    check("REGISTERED".equals(entryState(dao, season, 6002)), "Loser1 stays REGISTERED");
  }

  private static void testUnscheduledDefaultSeasonLegalCancel(P12WaveStateDao dao) throws Exception {
    int season = 1;
    // Do NOT configure pvp_tournament_schedule -> schedule phase is null (default open registration)
    check(PvpMatchService.applyTournament(dao, season, 6101, "UnschedA").success(), "UnschedA apply");
    check(PvpMatchService.applyTournament(dao, season, 6102, "UnschedB").success(), "UnschedB apply");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_schedule WHERE season_id=1") == 0,
        "no schedule row exists for season 1");

    // Unplayed player cancels legally via 0x65F4(IsCancel=true)
    Session sessA = newSession(6101, "UnschedA");
    Packet replyA = dispatchOne(dao, sessA, new Packet(L006Opcodes.C2S_UPDATE_PVP_TOURNAMENT_CANCEL, new byte[] {1}));
    check(L006WireCodec.decodeTournamentCancel(replyA.body()).isCancel(),
        "unscheduled season unplayed 0x65F4 cancel succeeds");
    check("CANCELLED".equals(entryState(dao, season, 6101)), "UnschedA becomes CANCELLED");

    // Unplayed player cancels legally via 0x6F63
    Session sessB = newSession(6102, "UnschedB");
    Packet replyB = dispatchOne(dao, sessB, new Packet(L006Opcodes.OP_CANCEL_APPLY_TOURN, new byte[0]));
    check(replyB.opcode() == L006Opcodes.S2C_CANCEL_APPLY_PVP_TOURNAMENT, "0x6F63 S2C opcode");
    check(L006WireCodec.decodeCancelApplyTournament(replyB.body()).result() == 0,
        "unscheduled season unplayed 0x6F63 cancel returns Result=0");
    check("CANCELLED".equals(entryState(dao, season, 6102)), "UnschedB becomes CANCELLED");

    // Even when schedule is null, a player with prelim_losses > 0 is still rejected!
    check(PvpMatchService.applyTournament(dao, season, 6103, "UnschedPlayed").success(), "UnschedPlayed apply");
    execSql(dao, "UPDATE pvp_tournament_entry SET prelim_losses=1 WHERE season_id=1 AND character_id=6103");
    Session sessC = newSession(6103, "UnschedPlayed");
    Packet replyC = dispatchOne(dao, sessC, new Packet(L006Opcodes.OP_CANCEL_APPLY_TOURN, new byte[0]));
    check(L006WireCodec.decodeCancelApplyTournament(replyC.body()).result() != 0,
        "unscheduled season played player 0x6F63 rejected");
    check("REGISTERED".equals(entryState(dao, season, 6103)), "UnschedPlayed stays REGISTERED");
  }

  private static void testCancelApplyBlockedInFinalsAndCrownLock(P12WaveStateDao dao) throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(
        dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 1);
    check(PvpMatchService.applyTournament(dao, season, 6201, "FinPlayer").success(), "FinPlayer apply");
    check(PvpMatchService.applyTournament(dao, season, 6202, "ChampPlayer").success(), "ChampPlayer apply");

    // Switch schedule to FINALS -> 0x6F63 must be rejected
    PvpMatchService.configureTournamentSchedule(
        dao, season, "FINALS", now - 60_000L, now + 600_000L, 1);
    Session finSess = newSession(6201, "FinPlayer");
    Packet finReply = dispatchOne(dao, finSess, new Packet(L006Opcodes.OP_CANCEL_APPLY_TOURN, new byte[0]));
    check(finReply.opcode() == L006Opcodes.S2C_CANCEL_APPLY_PVP_TOURNAMENT, "0x371D in FINALS");
    check(L006WireCodec.decodeCancelApplyTournament(finReply.body()).result() != 0,
        "0x6F63 rejected during FINALS phase");
    check("REGISTERED".equals(entryState(dao, season, 6201)), "FinPlayer remains REGISTERED");

    // Crown lock active (even if schedule row removed or REGISTRATION) -> 0x6F63 must be rejected
    execSql(dao, "DELETE FROM pvp_tournament_schedule WHERE season_id=1");
    execSql(dao, "UPDATE pvp_tournament_entry SET state='QUALIFIED_FINALS' WHERE season_id=1 AND character_id=6202");
    var crown = L006TournamentGuardService.crownWinnerAtomic(dao, season, 1, 6202, "ChampPlayer", now);
    check(crown.crowned(), "ChampPlayer crowned");

    Packet crownReply = dispatchOne(dao, finSess, new Packet(L006Opcodes.OP_CANCEL_APPLY_TOURN, new byte[0]));
    check(L006WireCodec.decodeCancelApplyTournament(crownReply.body()).result() != 0,
        "0x6F63 rejected under crown lock");
    check("REGISTERED".equals(entryState(dao, season, 6201)), "FinPlayer unchanged under crown lock");
  }

  private static void testUpdateCancelFalseQueryNotBlocked(P12WaveStateDao dao) throws Exception {
    int season = 1;
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(
        dao, season, "REGISTRATION", now - 60_000L, now + 600_000L, 2);
    check(PvpMatchService.applyTournament(dao, season, 6301, "QueryPlayer").success(), "QueryPlayer apply");
    execSql(dao, "UPDATE pvp_tournament_entry SET prelim_losses=1 WHERE season_id=1 AND character_id=6301");

    Session sess = newSession(6301, "QueryPlayer");
    // 0x65F4(IsCancel=false) while REGISTRATION -> returns IsCancel=false without error
    Packet q1 = dispatchOne(dao, sess, new Packet(L006Opcodes.C2S_UPDATE_PVP_TOURNAMENT_CANCEL, new byte[] {0}));
    check(q1.opcode() == L006Opcodes.S2C_UPDATE_PVP_TOURNAMENT_CANCEL, "0x2BB2 reply");
    check(!L006WireCodec.decodeTournamentCancel(q1.body()).isCancel(), "query false when REGISTRATION");

    // 0x65F4(IsCancel=false) when schedule phase is CANCELLED -> returns IsCancel=true (not blocked by prelim_losses)
    PvpMatchService.configureTournamentSchedule(
        dao, season, "CANCELLED", now - 60_000L, now + 600_000L, 2);
    Packet q2 = dispatchOne(dao, sess, new Packet(L006Opcodes.C2S_UPDATE_PVP_TOURNAMENT_CANCEL, new byte[] {0}));
    check(L006WireCodec.decodeTournamentCancel(q2.body()).isCancel(),
        "0x65F4(IsCancel=false) query returns true when schedule is CANCELLED");
    check("REGISTERED".equals(entryState(dao, season, 6301)), "read-only query did not mutate entry");
  }

  private static void testLegacyEntryTableWithoutPrelimColumns(P12WaveStateDao dao) throws Exception {
    long now = System.currentTimeMillis();
    execSql(dao, "CREATE TABLE pvp_tournament_entry ("
        + "season_id INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
        + "state TEXT NOT NULL, room_serial INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (season_id, character_id))");
    execSql(dao, "INSERT INTO pvp_tournament_entry VALUES(1, 6401, 'LegacyPlayer', 'REGISTERED', 0, " + now + ")");

    UpdateCancelResult res = L006TournamentGuardService.handleUpdateCancel(dao, 1, 6401, now + 1);
    check(res.cancelled() && res.resultCode() == 0, "legacy table cancel succeeds without SQL error");
    check("CANCELLED".equals(entryState(dao, 1, 6401)), "legacy entry updated to CANCELLED");
  }

  private static void testCancelApplyWireCodecByteExact() {
    for (int code : new int[] {0, 1}) {
      Packet encoded = L006WireCodec.encodeCancelApplyTournament(code);
      check(encoded.opcode() == 0x371D, "0x371D opcode");
      Packet p12 = P12BinaryWireCodec.encodeS2c(14109, Map.of("Result", code));
      check(Arrays.equals(encoded.body(), p12.body()),
          "0x371D byte-exact match P12BinaryWireCodec for Result=" + code);
      check(L006WireCodec.decodeCancelApplyTournament(encoded.body()).result() == code,
          "0x371D round-trip Result=" + code);
    }
  }

  private static Packet dispatchOne(P12WaveStateDao dao, Session session, Packet request) {
    List<Packet> replies = new ArrayList<>();
    boolean handled = L006PacketDispatcher.dispatch(dao, session, request, replies::add);
    check(handled, "dispatcher handled 0x" + Integer.toHexString(request.opcode()));
    check(replies.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(request.opcode()));
    return replies.get(0);
  }

  private static Session newSession(int characterId, String account) {
    Session session = new Session("l006-cg-" + characterId, null, Stage.GAME);
    session.account(account);
    session.characterId(characterId);
    return session;
  }

  private static String entryState(P12WaveStateDao dao, int season, int charId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM pvp_tournament_entry WHERE season_id=? AND character_id=?")) {
      ps.setInt(1, season);
      ps.setInt(2, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static void execSql(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
