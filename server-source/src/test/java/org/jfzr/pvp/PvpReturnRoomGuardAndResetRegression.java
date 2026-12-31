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
      verifySpectatorAndMemberConflictReturnBlocked(db, dao);
      System.out.println("PASS: PvpReturnRoomGuardAndResetRegression (ranked/tournament/spectator/conflict guards, idempotency, custom reset, MVP isolation)");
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
    check(((Number) retAlpha.get("Result")).intValue() == 1, "排位房主回房应返回 Result=1: " + retAlpha);
    check(((Number) retBeta.get("Result")).intValue() == 1, "排位房客回房应返回 Result=1: " + retBeta);
    dispatchRaw(db, alpha, PvpMatchService.OP_RETURN_ROOM, EMPTY);
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "排位房被拒回房后状态应保持 SETTLED");
    check(!PvpMatchService.startRoom(dao, 7101).started(), "排位房结算后禁止再次 startRoom");
    dispatchRaw(db, beta, PvpMatchService.OP_GIVE_UP, EMPTY);
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", room) == 1,
        "排位房历史战绩应保持 1 条");
    int ratingAfterReject = queryInt(db,
        "SELECT rating FROM pvp_player_rating WHERE character_id=? ORDER BY season_id DESC LIMIT 1",
        7101);
    check(ratingAfterReject == ratingAfter1, "排位房被拒后积分不得二次刷分");

    // 纵深幂等验证：手工改回 PLAYING 后再次调用 settleMatch，不得二次写入历史或变化 Glicko-2 评分
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE pvp_room SET state='PLAYING', is_playing=1 WHERE room_serial=?")) {
      ps.setInt(1, room);
      ps.executeUpdate();
    }
    var dupRanked = PvpMatchService.settleMatch(dao, room, 7101, 7102, false, now + 5_000L);
    check(dupRanked.matchId() == 0L, "已结算排位房纵深防重应返回 matchId=0");
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "纵深防重后排位房应恢复 SETTLED");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", room) == 1,
        "纵深防重后排位历史应保持 1 条");
    check(queryInt(db,
        "SELECT rating FROM pvp_player_rating WHERE character_id=? ORDER BY season_id DESC LIMIT 1",
        7101) == ratingAfter1, "纵深防重后排位积分不得二次累加");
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
    int prelimWinsBefore = queryInt(db,
        "SELECT prelim_wins FROM pvp_tournament_entry WHERE season_id=1 AND character_id=?", 7201);
    assertRoomReturnBlocked(db, dao, prelimRoom1, 7201, "TournA", "锦标赛预选房");
    check(queryInt(db,
        "SELECT prelim_wins FROM pvp_tournament_entry WHERE season_id=1 AND character_id=?", 7201)
        == prelimWinsBefore, "预选房回房被拒后 prelim_wins 不得增长");

    int prelimRoom2 = runPrelimMatch(dao, 7203, "TournC", 7204, "TournD", now + 1_000L);
    assertRoomReturnBlocked(db, dao, prelimRoom2, 7203, "TournC", "锦标赛预选房2");

    var join1 = PvpMatchService.joinTournamentFinalsRoom(dao, 1, 7201, "TournA");
    var join2 = PvpMatchService.joinTournamentFinalsRoom(dao, 1, 7203, "TournC");
    check(join1.success() && join2.success() && join2.room() != null, "锦标赛决赛房应创建并开战");
    int finalsRoom = join2.room().roomSerial();
    PvpMatchService.settleMatch(dao, finalsRoom, 7201, 7203, false, now + 2_000L);
    int finalsRedWins = queryInt(db,
        "SELECT red_wins FROM pvp_tournament_match WHERE room_serial=?", finalsRoom);
    int finalsBlueWins = queryInt(db,
        "SELECT blue_wins FROM pvp_tournament_match WHERE room_serial=?", finalsRoom);
    assertRoomReturnBlocked(db, dao, finalsRoom, 7201, "TournA", "锦标赛决赛房");
    check(queryInt(db, "SELECT red_wins FROM pvp_tournament_match WHERE room_serial=?", finalsRoom)
        == finalsRedWins
        && queryInt(db, "SELECT blue_wins FROM pvp_tournament_match WHERE room_serial=?", finalsRoom)
        == finalsBlueWins, "决赛房回房被拒后 red_wins/blue_wins 不得增长");

    // 纵深幂等验证 1：手工将决赛房改回 PLAYING 后再次 settleMatch，history 与 tournament_match 均不二次累加
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE pvp_room SET state='PLAYING', is_playing=1 WHERE room_serial=?")) {
      ps.setInt(1, finalsRoom);
      ps.executeUpdate();
    }
    var dupFinals = PvpMatchService.settleMatch(dao, finalsRoom, 7201, 7203, false, now + 3_000L);
    check(dupFinals.matchId() == 0L, "已结算决赛房纵深防重应返回 matchId=0");
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", finalsRoom)),
        "纵深防重后决赛房应恢复 SETTLED");
    check(queryInt(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", finalsRoom) == 1,
        "纵深防重后决赛历史应保持 1 条");
    check(queryInt(db, "SELECT red_wins FROM pvp_tournament_match WHERE room_serial=?", finalsRoom)
        == finalsRedWins
        && queryInt(db, "SELECT blue_wins FROM pvp_tournament_match WHERE room_serial=?", finalsRoom)
        == finalsBlueWins, "纵深防重后决赛 red_wins/blue_wins 不得二次累加");

    // 纵深幂等验证 2：即使脏数据缺失 history 行，applyFinalsSettlement 的 state<>'SETTLED' 守卫仍阻止二次累加
    try (Connection conn = db.open()) {
      try (PreparedStatement del = conn.prepareStatement(
          "DELETE FROM pvp_match_history WHERE room_serial=?")) {
        del.setInt(1, finalsRoom);
        del.executeUpdate();
      }
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE pvp_room SET state='PLAYING', is_playing=1 WHERE room_serial=?")) {
        up.setInt(1, finalsRoom);
        up.executeUpdate();
      }
    }
    PvpMatchService.settleMatch(dao, finalsRoom, 7201, 7203, false, now + 4_000L);
    check(queryInt(db, "SELECT red_wins FROM pvp_tournament_match WHERE room_serial=?", finalsRoom)
        == finalsRedWins
        && queryInt(db, "SELECT blue_wins FROM pvp_tournament_match WHERE room_serial=?", finalsRoom)
        == finalsBlueWins, "applyFinalsSettlement state<>'SETTLED' 守卫必须阻止重复累加胜场");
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
    check(((Number) reply.get("Result")).intValue() == 1, label + "调用 OP_RETURN_ROOM 必须返回 Result=1: " + reply);
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", roomSerial)),
        label + "回房被拒后必须保持 SETTLED");
    check(!PvpMatchService.startRoom(dao, actorId).started(), label + "结算后禁止再次 startRoom");
  }

  private static void verifySpectatorAndMemberConflictReturnBlocked(
      Database db, P12WaveStateDao dao) throws Exception {
    Session p1 = makeSession(7401, "ConfA");
    Session p2 = makeSession(7402, "ConfB");
    Session spec = makeSession(7403, "ConfSpec");
    int room = PvpMatchService.createRoom(dao, 7401, "ConfA", "SpecConflictRoom", "CUSTOM", "Arena01", 2, 1, false);
    check(room > 0, "自定义冲突测试房创建成功");
    check(PvpMatchService.joinRoom(dao, room, 7402, "ConfB", 2), "ConfB 加入自定义房");
    dispatchRaw(db, p2, PvpMatchService.OP_READY, EMPTY);
    Map<String, Object> start = dispatchDecoded(db, p1, PvpMatchService.OP_START_PVP);
    check(((Number) start.get("Result")).intValue() == 0, "自定义冲突测试房开战成功");
    try (Connection conn = db.open()) {
      PvpMatchStore.upsertRoomMember(conn, room, 7403, "ConfSpec", 0, 0, false, 1, System.currentTimeMillis());
    }
    PvpMatchService.settleMatch(dao, room, 7401, 7402, false);
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "自定义冲突测试房结算为 SETTLED");

    Map<String, Object> specRet = invokeReturnRoom(dao, spec);
    check(((Number) specRet.get("Result")).intValue() == 1, "观战者 OP_RETURN_ROOM 应返回 Result=1: " + specRet);
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "观战者被拒后房间保持 SETTLED");

    int otherRoom = PvpMatchService.createRoom(dao, 7402, "ConfB", "OtherActiveRoom", "CUSTOM", "Arena01", 2, 1, false);
    check(otherRoom > 0 && otherRoom != room, "ConfB 创建其他活跃房成功");
    Map<String, Object> activeConflict = invokeReturnRoom(dao, p1);
    check(((Number) activeConflict.get("Result")).intValue() == 1,
        "参战成员处于其他活跃房时 OP_RETURN_ROOM 应返回 Result=1: " + activeConflict);
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "活跃房冲突被拒后原房保持 SETTLED");

    PvpMatchService.onDisconnect(dao, 7402);
    var queued = PvpMatchService.enqueue(dao, 7402, "ConfB", "RANKED_1V1");
    check(!queued.matched() && "QUEUED".equals(queued.status()), "ConfB 进入排位队列成功");
    Map<String, Object> queueConflict = invokeReturnRoom(dao, p1);
    check(((Number) queueConflict.get("Result")).intValue() == 1,
        "参战成员处于排位队列时 OP_RETURN_ROOM 应返回 Result=1: " + queueConflict);
    check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
        "队列冲突被拒后原房保持 SETTLED");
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
