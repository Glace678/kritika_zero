// 【模块职责】验证 OP_RETURN_ROOM 拦截排位/锦标赛房重开，以及普通房回房原子清空临时统计与 MVP 隔离。
// 【上游入口与下游输出】经 P12WaveRouter 与 PvpMatchService 生产入口写入隔离 SQLite 并校验回包与落库状态。
// 【线程模型与不变量】单 JVM 隔离临时库；排位/锦标赛房严禁回房重开，普通房重开清空临时表且保留 pvp_match_history。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更回房逻辑、积分板或 MVP 查询后运行本回归与全量 PVP 回归。
package org.jfzr.pvp;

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
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.arena.PvpScoreBoardQueries.ScoreBoardEntry;
import org.jfzr.pvp.arena.PvpWirePayloads;
import org.jfzr.session.Session;

public final class PvpReturnRoomGuardAndResetRegression {
  private static final byte[] EMPTY = new byte[0];

  private PvpReturnRoomGuardAndResetRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-return-guard-");
    Path dbPath = dir.resolve("pvp_return_guard.db");
    Database db = new Database(dbPath.toString());
    try {
      seedCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyRankedRoomReturnBlocked(db, dao);
      verifyTournamentRoomsReturnBlocked(db, dao);
      verifyCustomRoomAtomicResetAndMvpIsolation(db, dao);
      verifySpectatorReturnBlockedAndHistoricalSpectatorPruned(db, dao);
      System.out.println("PASS: PvpReturnRoomGuardAndResetRegression (ranked/tournament guards, custom reset, MVP isolation, spectator guard)");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
          + "class_type INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0, "
          + "dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, account_id, class_type) VALUES "
          + "(7101, 71010, 1), (7102, 71020, 2), "
          + "(7201, 72010, 3), (7202, 72020, 4), (7203, 72030, 5), (7204, 72040, 6), "
          + "(7301, 73010, 7), (7302, 73020, 8), "
          + "(7401, 74010, 1), (7402, 74020, 2), (7403, 74030, 3)");
    }
  }

  private static void verifyRankedRoomReturnBlocked(Database db, P12WaveStateDao dao)
      throws Exception {
    Session alpha = makeSession(7101, "RankAlpha");
    Session beta = makeSession(7102, "RankBeta");
    var q1 = PvpMatchService.enqueue(dao, 7101, "RankAlpha", "RANKED_1V1");
    var q2 = PvpMatchService.enqueue(dao, 7102, "RankBeta", "RANKED_1V1");
    check(!q1.matched() && q2.matched() && q2.roomSerial() > 0, "排位匹配应创建排位房");
    int room = q2.roomSerial();
    long now = System.currentTimeMillis();
    for (int i = 0; i < 3; i++) {
      var res = PvpMatchService.recordCombatKill(dao, room, 7101, 7102, List.of(), now + i * 10L);
      check(res.accepted(), "排位击杀应被接受: " + i);
    }
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "排位房结算后应为 SETTLED");
    int ratingAfter1 = queryInt(db,
        "SELECT rating FROM pvp_player_rating WHERE character_id=? ORDER BY season_id DESC LIMIT 1",
        7101);
    check(ratingAfter1 > 1500, "排位胜者积分应增长: " + ratingAfter1);

    Map<String, Object> retAlpha = invokeReturnRoom(dao, alpha);
    Map<String, Object> retBeta = invokeReturnRoom(dao, beta);
    check(((Number) retAlpha.get("Result")).intValue() != 0, "排位房主回房应返回非零错误码: " + retAlpha);
    check(((Number) retBeta.get("Result")).intValue() != 0, "排位房客回房应返回非零错误码: " + retBeta);
    dispatchRaw(db, alpha, PvpMatchService.OP_RETURN_ROOM, EMPTY);
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "排位房被拒回房后状态应保持 SETTLED");
    check(!PvpMatchService.startRoom(dao, 7101).started(), "排位房结算后禁止再次 startRoom");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", room) == 1,
        "排位房历史战绩应保持 1 条");
    int ratingAfterReject = queryInt(db,
        "SELECT rating FROM pvp_player_rating WHERE character_id=? ORDER BY season_id DESC LIMIT 1",
        7101);
    check(ratingAfterReject == ratingAfter1, "排位房被拒后积分不得二次刷分");
  }

  private static void verifyTournamentRoomsReturnBlocked(Database db, P12WaveStateDao dao)
      throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, 1, "PRELIM", now - 60_000L, now + 300_000L, 1);
    check(PvpMatchService.applyTournament(dao, 1, 7201, "TournA").success(), "TournA 报名锦标赛");
    check(PvpMatchService.applyTournament(dao, 1, 7202, "TournB").success(), "TournB 报名锦标赛");
    check(PvpMatchService.applyTournament(dao, 1, 7203, "TournC").success(), "TournC 报名锦标赛");
    check(PvpMatchService.applyTournament(dao, 1, 7204, "TournD").success(), "TournD 报名锦标赛");

    int prelimRoom1 = runPrelimMatch(dao, 7201, "TournA", 7202, "TournB", now);
    assertRoomReturnBlocked(db, dao, prelimRoom1, 7201, "TournA", "锦标赛预选房");

    int prelimRoom2 = runPrelimMatch(dao, 7203, "TournC", 7204, "TournD", now + 1_000L);
    assertRoomReturnBlocked(db, dao, prelimRoom2, 7203, "TournC", "锦标赛预选房2");

    var join1 = PvpMatchService.joinTournamentFinalsRoom(dao, 1, 7201, "TournA");
    var join2 = PvpMatchService.joinTournamentFinalsRoom(dao, 1, 7203, "TournC");
    check(join1.success() && join2.success() && join2.room() != null, "锦标赛决赛房应创建并开战");
    int finalsRoom = join2.room().roomSerial();
    PvpMatchService.settleMatch(dao, finalsRoom, 7201, 7203, false, now + 2_000L);
    assertRoomReturnBlocked(db, dao, finalsRoom, 7201, "TournA", "锦标赛决赛房");
  }

  private static int runPrelimMatch(
      P12WaveStateDao dao, int winnerId, String winnerName, int loserId, String loserName, long now) {
    var p1 = PvpMatchService.joinTournamentPrelim(dao, 1, winnerId, winnerName);
    var p2 = PvpMatchService.joinTournamentPrelim(dao, 1, loserId, loserName);
    check(p1.success() && p2.success() && p2.roomSerial() > 0, "锦标赛预选匹配成功");
    PvpMatchService.settleMatch(dao, p2.roomSerial(), winnerId, loserId, false, now);
    return p2.roomSerial();
  }

  private static void assertRoomReturnBlocked(
      Database db, P12WaveStateDao dao, int roomSerial, int actorId, String actorName, String label)
      throws Exception {
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
        label + "结算后应为 SETTLED");
    Map<String, Object> reply = invokeReturnRoom(dao, makeSession(actorId, actorName));
    check(((Number) reply.get("Result")).intValue() != 0, label + "调用 OP_RETURN_ROOM 必须返回错误码: " + reply);
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
        label + "回房被拒后必须保持 SETTLED");
    check(!PvpMatchService.startRoom(dao, actorId).started(), label + "结算后禁止再次 startRoom");
  }

  private static void verifyCustomRoomAtomicResetAndMvpIsolation(Database db, P12WaveStateDao dao)
      throws Exception {
    Session red = makeSession(7301, "CustomRed");
    Session blue = makeSession(7302, "CustomBlue");
    int room = PvpMatchService.createRoom(dao, 7301, "CustomRed", "FreeRoom", "CUSTOM", "Arena01", 2, 2, false);
    check(room > 0, "普通自定义房创建成功");
    check(PvpMatchService.joinRoom(dao, room, 7302, "CustomBlue", 2), "CustomBlue 入房成功");

    startMatchWithCountdown(db, dao, room, red, blue);
    long now = System.currentTimeMillis();
    check(PvpMatchService.recordCombatDamage(dao, room, 7301, 7302, 18000L, now - 8000L).accepted(),
        "第一局伤害应记录");
    check(PvpMatchService.recordCombatKill(dao, room, 7301, 7302, List.of(), now - 7000L).accepted(),
        "第一局击杀 1 应记录");
    var finish1 = PvpMatchService.recordCombatKill(dao, room, 7301, 7302, List.of(), now - 6000L);
    check(finish1.accepted() && finish1.settled(), "第一局达胜场分应自动结算");

    Map<String, Object> mvp1 = dispatchDecoded(db, red, PvpMatchService.OP_MVP);
    check("CustomRed".equals(mvp1.get("MvpId")), "第一局结算 MVP 应为 CustomRed: " + mvp1);

    Map<String, Object> retReply = invokeReturnRoom(dao, red);
    check(((Number) retReply.get("Result")).intValue() == 0, "普通房回房应成功: " + retReply);
    Map<String, Object> retBlue = invokeReturnRoom(dao, blue);
    check(((Number) retBlue.get("Result")).intValue() == 0, "普通房队友同步回房应成功: " + retBlue);
    assertRoomTransientTablesCleared(db, room, 1);

    startMatchWithCountdownPending(db, dao, room, red, blue);
    assertZeroScoreBoard(queryScoreBoard(db, red));
    Map<String, Object> reviveUnkilled = dispatchDecoded(db, blue, PvpMatchService.OP_REVIVE);
    check(((Number) reviveUnkilled.get("Result")).intValue() != 0,
        "第二局开局未阵亡玩家调用 OP_REVIVE 必须被拒绝: " + reviveUnkilled);
    check(!PvpMatchService.isCountdownCompleted(dao, room), "第二局开局倒计时必须为未完成");

    verifyMatch2MvpNotOverwrittenByMatch1(db, dao, room, red, blue, now);
  }

  private static void startMatchWithCountdown(
      Database db, P12WaveStateDao dao, int room, Session host, Session guest) {
    dispatchRaw(db, guest, PvpMatchService.OP_READY, EMPTY);
    Map<String, Object> start = dispatchDecoded(db, host, PvpMatchService.OP_START_PVP);
    check(((Number) start.get("Result")).intValue() == 0, "第一局开战应成功");
    dispatchRaw(db, host, PvpMatchService.OP_COUNTDOWN_END, EMPTY);
    dispatchRaw(db, guest, PvpMatchService.OP_COUNTDOWN_END, EMPTY);
    check(PvpMatchService.isCountdownCompleted(dao, room), "第一局双方倒计时完成");
  }

  private static void startMatchWithCountdownPending(
      Database db, P12WaveStateDao dao, int room, Session host, Session guest) {
    dispatchRaw(db, guest, PvpMatchService.OP_READY, EMPTY);
    Map<String, Object> start = dispatchDecoded(db, host, PvpMatchService.OP_START_PVP);
    check(((Number) start.get("Result")).intValue() == 0, "第二局开战应成功");
    check("PLAYING".equals(queryStrUnchecked(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "第二局开战后房间应为 PLAYING");
  }

  private static void assertRoomTransientTablesCleared(Database db, int room, int expectedHistory)
      throws Exception {
    check("WAITING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "回房后状态应为 WAITING");
    check(queryInt(db, "SELECT red_score + blue_score FROM pvp_room WHERE room_serial=?", room) == 0,
        "回房后红蓝比分应归零");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_member_stats WHERE room_serial=?", room) == 0,
        "回房后 pvp_match_member_stats 必须清空");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_round_state WHERE room_serial=?", room) == 0,
        "回房后 pvp_room_round_state 必须清空");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_countdown WHERE room_serial=?", room) == 0,
        "回房后 pvp_room_countdown 必须清空");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", room) == expectedHistory,
        "pvp_match_history 永久历史战绩不得被删除");
  }

  private static void assertZeroScoreBoard(List<ScoreBoardEntry> entries) {
    check(entries.size() == 2, "第二局开局积分板应包含 2 名真实成员");
    for (ScoreBoardEntry e : entries) {
      boolean allZero = e.kills() == 0 && e.deaths() == 0 && e.assists() == 0
          && e.currentStreak() == 0 && e.maxStreak() == 0 && e.damageDealt() == 0L
          && e.roundWins() == 0 && e.score() == 0 && e.reviveCount() == 0 && !e.dead();
      check(allZero, "第二局开局积分板全字段必须为 0: " + e);
    }
  }

  private static void verifyMatch2MvpNotOverwrittenByMatch1(
      Database db, P12WaveStateDao dao, int room, Session red, Session blue, long now)
      throws Exception {
    check(PvpMatchService.recordCombatDamage(dao, room, 7302, 7301, 25000L, now + 100L).accepted(),
        "第二局蓝方伤害应记录");
    check(PvpMatchService.recordCombatKill(dao, room, 7302, 7301, List.of(), now + 200L).accepted(),
        "第二局蓝方击杀 1 应记录");
    Map<String, Object> liveMvp2 = dispatchDecoded(db, red, PvpMatchService.OP_MVP);
    check("CustomBlue".equals(liveMvp2.get("MvpId")),
        "第二局进行中 OP_MVP 必须反映实时领先的 CustomBlue 而非第一局 CustomRed: " + liveMvp2);

    var finish2 = PvpMatchService.recordCombatKill(dao, room, 7302, 7301, List.of(), now + 300L);
    check(finish2.accepted() && finish2.settled(), "第二局蓝方达胜场分应自动结算");
    Map<String, Object> settledMvp2 = dispatchDecoded(db, red, PvpMatchService.OP_MVP);
    check("CustomBlue".equals(settledMvp2.get("MvpId")),
        "第二局结算后 OP_MVP 必须为 CustomBlue: " + settledMvp2);
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", room) == 2,
        "两局结算后 pvp_match_history 应保留 2 条历史记录");
  }

  private static void verifySpectatorReturnBlockedAndHistoricalSpectatorPruned(
      Database db, P12WaveStateDao dao) throws Exception {
    int hostId = 7401;
    int opponentId = 7402;
    int spectatorId = 7403;
    Session host = makeSession(hostId, "SpecGuardHost");
    Session opponent = makeSession(opponentId, "SpecGuardOpp");
    Session spectator = makeSession(spectatorId, "SpecGuardWatch");

    int room = PvpMatchService.createRoom(
        dao, hostId, "SpecGuardHost", "SpecGuardRoom", "CUSTOM", "Arena01", 2, 2, false);
    check(room > 0, "观战隔离回归自定义房创建成功");
    check(PvpMatchService.joinRoom(dao, room, opponentId, "SpecGuardOpp", 2), "对手乙入房成功");

    byte[] watchJoin = new PacketWriter()
        .u32(room).bytes(RoleListBuilder.wstr("")).u8(1).toByteArray();
    Map<String, Object> watchReply = invokePacket(dao, spectator, PvpMatchService.OP_JOIN_ROOM, watchJoin);
    check("OK".equals(watchReply.get("Result")), "观战者丙入房应成功: " + watchReply);
    check(queryInt(db, "SELECT list_type FROM pvp_room_member WHERE room_serial=? AND character_id=?",
        room, spectatorId) == 1, "观战者丙 list_type 应为 1");

    startMatchWithCountdown(db, dao, room, host, opponent);
    PvpMatchService.settleMatch(dao, room, hostId, opponentId, false, System.currentTimeMillis());
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "观战隔离房间结算后应为 SETTLED");
    check(!PvpMatchService.enqueue(dao, hostId, "SpecGuardHost", "RANKED_1V1").matched(),
        "原房主甲加入排位队列应处于排队态");

    Map<String, Object> specReturn = invokeReturnRoom(dao, spectator);
    check(((Number) specReturn.get("Result")).intValue() != 0,
        "观战者丙调用 OP_RETURN_ROOM 必须返回非零错误码: " + specReturn);
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "观战者丙被拒回房后房间必须维持 SETTLED");
    check(queryInt(db, "SELECT host_id FROM pvp_room WHERE room_serial=?", room) == hostId,
        "观战者丙被拒回房后 host_id 必须仍为原房主甲");

    assertOpponentReturnPromotesAndPrunesSpectator(db, dao, room, hostId, opponent, spectatorId);
  }

  private static void assertOpponentReturnPromotesAndPrunesSpectator(
      Database db, P12WaveStateDao dao, int room, int hostId, Session opponent, int spectatorId)
      throws Exception {
    int opponentId = opponent.characterId();
    Map<String, Object> oppReturn = invokeReturnRoom(dao, opponent);
    check(((Number) oppReturn.get("Result")).intValue() == 0,
        "闲置参战对手乙调用 OP_RETURN_ROOM 应成功: " + oppReturn);
    check("WAITING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "对手乙回房后房间应重置为 WAITING");
    check(queryInt(db, "SELECT host_id FROM pvp_room WHERE room_serial=?", room) == opponentId,
        "原房主甲忙碌离场后新房主应继任为参战对手乙");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND character_id=?",
        room, hostId) == 0, "忙碌的原房主甲应从 pvp_room_member 移除");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND character_id=?",
        room, spectatorId) == 0, "历史观战者丙应从 pvp_room_member 移除");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND character_id=?",
        room, opponentId) == 1, "参战对手乙应保留在重开的房间内");

    try (Connection conn = db.open()) {
      check(PvpMatchStore.findActiveRoom(conn, spectatorId) == 0,
          "被清理的历史观战者丙 findActiveRoom 应返回 0");
    }
    int newRoom = PvpMatchService.createRoom(
        dao, spectatorId, "SpecGuardWatch", "SpectatorFreeRoom", "CUSTOM", "Arena01", 2, 2, false);
    check(newRoom > 0 && newRoom != room, "历史观战者丙被清理后应能自由创建新房间");
  }

  private static Map<String, Object> invokePacket(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    PvpMatchService.handlePacket(
        dao, session.characterId(), session, new Packet(opcode, body), overrides);
    return overrides;
  }

  private static Session makeSession(int charId, String name) {
    Session s = new Session("pvp-ret-" + charId, null, null);
    s.characterId(charId);
    s.playerSerial(charId + 60000);
    s.account(name);
    return s;
  }

  private static Map<String, Object> invokeReturnRoom(P12WaveStateDao dao, Session session) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    PvpMatchService.handlePacket(
        dao, session.characterId(), session, new Packet(PvpMatchService.OP_RETURN_ROOM, EMPTY),
        overrides);
    check(overrides.containsKey("Result"), "OP_RETURN_ROOM 必须写入 Result 字段");
    return overrides;
  }

  private static Packet dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    var replies = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "路由应处理 opcode 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(opcode);
    if (!route.emitsReply()) {
      return null;
    }
    check(replies.size() == 1, "应收到唯一回包: 0x" + Integer.toHexString(opcode));
    return replies.getFirst();
  }

  private static Map<String, Object> dispatchDecoded(Database db, Session session, int opcode) {
    Packet reply = dispatchRaw(db, session, opcode, EMPTY);
    check(reply != null, "需要回包: 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static List<ScoreBoardEntry> queryScoreBoard(Database db, Session session) {
    Packet reply = dispatchRaw(db, session, PvpMatchService.OP_SCORE_BOARD, EMPTY);
    check(reply != null, "需要积分板回包");
    return PvpWirePayloads.decodeScoreBoardReply(reply.body());
  }

  private static int queryInt(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static String queryStr(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static String queryStrUnchecked(Database db, String sql, Object... args) {
    try {
      return queryStr(db, sql, args);
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("PvpReturnRoomGuardAndResetRegression FAILED: " + message);
    }
  }
}
