// 【模块职责】验证锦标赛权威排期切换、决赛入场门控、单冠军原子 CAS 与平局重赛保留。
// 【上游入口与下游输出】独立使用临时 SQLite 库，通过 PvpPacketHandler/PvpMatchService/PvpMatchStore 驱动全链路。
// 【线程模型与不变量】单 JVM 串行断言预选不锁服、未开决赛禁入、单赛季至多一名 WINNER 且不可覆盖。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整锦标赛排期切换、决赛结算或单冠军逻辑后必须运行本回归。
package org.jfzr.pvp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class PvpTournamentPhaseGateAndSingleWinnerRegression {
  private PvpTournamentPhaseGateAndSingleWinnerRegression() {}

  public static void main(String[] args) throws Exception {
    runSuite("no-schedule", PvpTournamentPhaseGateAndSingleWinnerRegression::testNoScheduleAntiLockout);
    runSuite("registration", dao -> testPhaseAntiLockout(dao, "REGISTRATION"));
    runSuite("prelim", dao -> testPhaseAntiLockout(dao, "PRELIM"));
    runSuite("window-and-active-room", PvpTournamentPhaseGateAndSingleWinnerRegression::testWindowAndActiveRoomGate);
    runSuite("four-finalist-cas", PvpTournamentPhaseGateAndSingleWinnerRegression::testFourFinalistsSingleWinnerCas);
    runSuite("finals-draw-rematch", PvpTournamentPhaseGateAndSingleWinnerRegression::testFinalsDrawRematchPreserved);
    System.out.println("PASS: PvpTournamentPhaseGateAndSingleWinnerRegression (all 6 suites passed)");
  }

  private interface SuiteAction {
    void run(P12WaveStateDao dao) throws Exception;
  }

  private static void runSuite(String name, SuiteAction action) throws Exception {
    Path dir = Files.createTempDirectory("pvp-tourn-gate-" + name + "-");
    Path dbPath = dir.resolve("tourn.db");
    try (Database db = new Database(dbPath.toString())) {
      seedCharacters(db);
      action.run(new P12WaveStateDao(db));
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void seedCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
          + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_character(id, account_id, gold, dia) VALUES "
          + "(2001,20010,0,0),(2002,20020,0,0),(2003,20030,0,0),(2004,20040,0,0),"
          + "(2005,20050,0,0),(2006,20060,0,0),(2007,20070,0,0),(2008,20080,0,0),(2009,20090,0,0)");
    }
  }

  // 场景 1A：无排期行时前 2 人达 2 胜（含 OP_GIVE_UP）绝不生成决赛对阵、不写 FINALS、不锁服
  private static void testNoScheduleAntiLockout(P12WaveStateDao dao) throws Exception {
    applyPlayers(dao, 2001, 2004);
    playPrelimWithGiveUp(dao, 2001, "P1", 2002, "P2");
    playPrelimWithGiveUp(dao, 2001, "P1", 2002, "P2");
    playPrelimWithGiveUp(dao, 2003, "P3", 2004, "P4");
    playPrelimWithGiveUp(dao, 2003, "P3", 2004, "P4");

    check(countMatches(dao, 1) == 0, "no-schedule: prelim must not create finals matches");
    check(schedulePhase(dao, 1) == null, "no-schedule: schedule row must not be created as FINALS");
    check(Integer.valueOf(0).equals(send(dao, 2005, "P5", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "no-schedule: 5th player apply must still succeed");
    check(Integer.valueOf(0).equals(send(dao, 2002, "P2", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "no-schedule: P2 prelim join must still succeed");
    check(Integer.valueOf(0).equals(send(dao, 2004, "P4", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "no-schedule: P4 prelim join must still succeed");
    check(Integer.valueOf(1).equals(send(dao, 2001, "P1", PvpMatchService.OP_JOIN_FINALS_ROOM).get("Result")),
        "no-schedule: qualified P1 rejected from finals room");
    check(Integer.valueOf(1).equals(send(dao, 2003, "P3", PvpMatchService.OP_JOIN_FINALS_ROOM).get("Result")),
        "no-schedule: qualified P3 rejected from finals room");
  }

  // 场景 1B：REGISTRATION 与 PRELIM 阶段均防过早配对与防锁服
  private static void testPhaseAntiLockout(P12WaveStateDao dao, String phase) throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, 1, phase, now - 60_000L, now + 300_000L, 2);
    applyPlayers(dao, 2001, 2004);
    playPrelimWithGiveUp(dao, 2001, "P2001", 2002, "P2002");
    playPrelimWithGiveUp(dao, 2001, "P2001", 2002, "P2002");
    playPrelimWithGiveUp(dao, 2003, "P2003", 2004, "P2004");
    playPrelimWithGiveUp(dao, 2003, "P2003", 2004, "P2004");

    check(countMatches(dao, 1) == 0, phase + ": no finals match created during prelim");
    check(phase.equals(schedulePhase(dao, 1)), phase + ": schedule phase unchanged");
    check(Integer.valueOf(0).equals(send(dao, 2005, "P2005", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        phase + ": 5th player apply still open");
    check(Integer.valueOf(0).equals(send(dao, 2002, "P2002", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        phase + ": P2002 prelim join still open");
    check(Integer.valueOf(0).equals(send(dao, 2004, "P2004", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        phase + ": P2004 prelim join still open");
    check(Integer.valueOf(1).equals(send(dao, 2001, "P2001", PvpMatchService.OP_JOIN_FINALS_ROOM).get("Result")),
        phase + ": P2001 finals join rejected");
    check(Integer.valueOf(1).equals(send(dao, 2003, "P2003", PvpMatchService.OP_JOIN_FINALS_ROOM).get("Result")),
        phase + ": P2003 finals join rejected");
  }

  // 场景 2：在赛预选房与时间窗阻断 openTournamentFinals，满足后原子切入 FINALS 并清理匹配队列
  private static void testWindowAndActiveRoomGate(P12WaveStateDao dao) throws Exception {
    long now = System.currentTimeMillis();
    long prelimEnd = now + 120_000L;
    long finalsStart = now + 180_000L;
    PvpMatchService.configureTournamentScheduleWindows(
        dao, 1, "PRELIM", now - 60_000L, now + 60_000L,
        now - 60_000L, prelimEnd, finalsStart, now + 600_000L, 2);
    applyPlayers(dao, 2001, 2007);

    // 仅 1 名晋级者时人数不足
    playPrelimWithGiveUp(dao, 2001, "P1", 2002, "P2");
    playPrelimWithGiveUp(dao, 2001, "P1", 2002, "P2");
    var insuff = PvpMatchService.openTournamentFinals(dao, 1, finalsStart + 1_000L);
    check(!insuff.success() && "INSUFFICIENT_FINALISTS".equals(insuff.detail()),
        "open finals rejected when <2 qualified: " + insuff);

    // 第 2 名晋级
    playPrelimWithGiveUp(dao, 2003, "P3", 2004, "P4");
    playPrelimWithGiveUp(dao, 2003, "P3", 2004, "P4");

    // 时间窗未到：早于 prelim_end_at 与早于 finals_start_at 均拒绝
    var earlyPrelim = PvpMatchService.openTournamentFinals(dao, 1, prelimEnd - 1_000L);
    check(!earlyPrelim.success() && "PRELIM_WINDOW_ACTIVE".equals(earlyPrelim.detail()),
        "blocked before prelim_end_at: " + earlyPrelim);
    var earlyFinals = PvpMatchService.openTournamentFinals(dao, 1, finalsStart - 1_000L);
    check(!earlyFinals.success() && "FINALS_NOT_STARTED".equals(earlyFinals.detail()),
        "blocked before finals_start_at: " + earlyFinals);
    check("PRELIM".equals(schedulePhase(dao, 1)), "phase remains PRELIM after window rejections");

    // 开启一个在赛预选房（P5 vs P6）+ 1 个未成局队列选手（P7）
    check(PvpMatchService.joinTournamentPrelim(dao, 1, 2005, "P5").success(), "P5 join prelim");
    var matched56 = PvpMatchService.joinTournamentPrelim(dao, 1, 2006, "P6");
    check(matched56.success() && matched56.roomSerial() > 0, "P5/P6 matched into active prelim room");
    var queued7 = PvpMatchService.joinTournamentPrelim(dao, 1, 2007, "P7");
    check(queued7.success() && queued7.roomSerial() == 0, "P7 queued in PRELIM_MATCHING");

    // 存在在赛预选房时拒绝切换
    var activeRoomRej = PvpMatchService.openTournamentFinals(dao, 1, finalsStart + 1_000L);
    check(!activeRoomRej.success() && "PRELIM_IN_PROGRESS".equals(activeRoomRej.detail()),
        "blocked while prelim room active: " + activeRoomRej);
    check("PRELIM".equals(schedulePhase(dao, 1)), "phase remains PRELIM while room active");

    // 结算在赛预选房，满足时间窗后开启决赛
    PvpMatchService.settleMatch(dao, matched56.roomSerial(), 2005, 2006, false);
    var opened = PvpMatchService.openTournamentFinals(dao, 1, finalsStart + 1_000L);
    check(opened.success() && "FINALS".equals(schedulePhase(dao, 1)), "openTournamentFinals succeeds");
    check("REGISTERED".equals(entryState(dao, 1, 2007)), "queued P7 reverted to REGISTERED");
    check(countMatches(dao, 1) == 1, "round 1 matches generated once");

    // 幂等重复调用不重复生成对阵
    var repeat = PvpMatchService.openTournamentFinals(dao, 1, finalsStart + 2_000L);
    check(repeat.success() && "ALREADY_FINALS".equals(repeat.detail()), "idempotent repeat open");
    check(countMatches(dao, 1) == 1, "repeat open must not duplicate matches");

    // finals_start_at 仍在未来时，即使 phase=FINALS，joinTournamentFinalsRoom 也须拒绝
    check(!PvpMatchService.joinTournamentFinalsRoom(dao, 1, 2001, "P1").success(),
        "finals room join blocked while now < finals_start_at");
    check(Integer.valueOf(1).equals(send(dao, 2008, "P8", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "apply closed in FINALS");
    check(Integer.valueOf(1).equals(send(dao, 2007, "P7", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "prelim join closed in FINALS");
  }

  // 场景 3：4 名晋级者两轮淘汰、单冠军 CAS、重放/覆盖防御及奖励档位隔离
  private static void testFourFinalistsSingleWinnerCas(P12WaveStateDao dao) throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, 1, "PRELIM", now - 60_000L, now + 300_000L, 2);
    applyPlayers(dao, 2001, 2008);
    for (int i = 0; i < 4; i++) {
      int w = 2001 + i * 2;
      int l = w + 1;
      playPrelimWithGiveUp(dao, w, "P" + w, l, "P" + l);
      playPrelimWithGiveUp(dao, w, "P" + w, l, "P" + l);
    }
    check(PvpMatchService.openTournamentFinals(dao, 1).success(), "open 4-finalist finals");
    check(countMatches(dao, 1) == 2, "4 finalists generate 2 round-1 matches");

    // 第 1 轮首场（2001 vs 2003）结算：绝不提前加冕
    int r1m1 = enterFinalsRoom(dao, 2001, 2003);
    PvpMatchService.settleMatch(dao, r1m1, 2001, 2003, false);
    check(countWinners(dao, 1) == 0, "no premature winner after R1M1");
    check("FINALS".equals(schedulePhase(dao, 1)), "phase stays FINALS after R1M1");
    check(scheduleWinnerId(dao, 1) == 0, "winner_character_id stays 0 after R1M1");

    // 第 1 轮次场（2005 vs 2007）结算：自动生成第 2 轮（2001 vs 2005）
    int r1m2 = enterFinalsRoom(dao, 2005, 2007);
    PvpMatchService.settleMatch(dao, r1m2, 2005, 2007, false);
    check(countWinners(dao, 1) == 0 && "FINALS".equals(schedulePhase(dao, 1)), "still FINALS after R1M2");
    check(countMatches(dao, 1) == 3, "round 2 final match generated");

    // 第 2 轮决赛（2001 vs 2005）结算：唯一冠军 2001
    int r2 = enterFinalsRoom(dao, 2001, 2005);
    PvpMatchService.settleMatch(dao, r2, 2001, 2005, false);
    check("WINNER".equals(entryState(dao, 1, 2001)), "2001 crowned WINNER");
    check("ELIMINATED".equals(entryState(dao, 1, 2005)), "2005 eliminated");
    check("ENDED".equals(schedulePhase(dao, 1)), "phase transitions to ENDED");
    check(scheduleWinnerId(dao, 1) == 2001, "schedule winner_character_id is 2001");
    check(countWinners(dao, 1) == 1, "exactly 1 WINNER in season");

    // 赛后重放/伪造加冕与 recordScheduleRoundAndWinner 均不可覆盖唯一冠军
    boolean replayCas = dao.runAtomic(true, conn ->
        PvpMatchStore.tryCrownScheduleWinner(conn, 1, 2, 2005, "P2005", System.currentTimeMillis()));
    check(!replayCas, "tryCrownScheduleWinner CAS must fail after winner crowned");
    dao.runAtomic(true, conn -> {
      PvpMatchStore.recordScheduleRoundAndWinner(conn, 1, 3, 2005, "P2005", System.currentTimeMillis());
      return true;
    });
    check(scheduleWinnerId(dao, 1) == 2001 && "ENDED".equals(schedulePhase(dao, 1)),
        "winner_character_id and ENDED immutable after replay");
    check(countWinners(dao, 1) == 1, "WINNER count remains 1");
    check(!PvpMatchService.openTournamentFinals(dao, 1).success(), "cannot reopen ENDED tournament");

    // 奖励档位隔离：唯一冠军 20000+200，淘汰选手 10000+100，预选选手 5000+50
    check(Integer.valueOf(0).equals(send(dao, 2001, "P2001", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "winner reward claim succeeds");
    check(walletTotal(dao, 2001) == 20200L, "winner gets 20000 gold + 200 dia");
    check(Integer.valueOf(0).equals(send(dao, 2005, "P2005", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "runner-up reward claim succeeds");
    check(walletTotal(dao, 2005) == 10100L, "runner-up does NOT get champion tier");
    check(Integer.valueOf(0).equals(send(dao, 2002, "P2002", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "prelim participant reward succeeds");
    check(walletTotal(dao, 2002) == 5050L, "prelim participant gets 5000 gold + 50 dia");
  }

  // 场景 4：FINALS 阶段决赛平局重赛保留，直至决出唯一冠军
  private static void testFinalsDrawRematchPreserved(P12WaveStateDao dao) throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, 1, "REGISTRATION", now - 60_000L, now + 300_000L, 2);
    applyPlayers(dao, 2001, 2004);
    playPrelimWithGiveUp(dao, 2001, "P1", 2002, "P2");
    playPrelimWithGiveUp(dao, 2001, "P1", 2002, "P2");
    playPrelimWithGiveUp(dao, 2003, "P3", 2004, "P4");
    playPrelimWithGiveUp(dao, 2003, "P3", 2004, "P4");
    check(PvpMatchService.openTournamentFinals(dao, 1).success(), "draw suite open finals");

    int room1 = enterFinalsRoom(dao, 2001, 2003);
    PvpMatchService.settleMatch(dao, room1, 2001, 2003, true);
    check("PENDING".equals(queryStr(dao, "SELECT state FROM pvp_tournament_match WHERE season_id=1 LIMIT 1")),
        "finals draw resets match to PENDING");
    check("FINALS".equals(schedulePhase(dao, 1)) && scheduleWinnerId(dao, 1) == 0,
        "phase stays FINALS with no winner after draw");

    int room2 = enterFinalsRoom(dao, 2001, 2003);
    check(room2 > 0 && room2 != room1, "rematch creates distinct room");
    PvpMatchService.settleMatch(dao, room2, 2003, 2001, false);
    check("WINNER".equals(entryState(dao, 1, 2003)) && "ENDED".equals(schedulePhase(dao, 1)),
        "rematch crowns unique winner and ends season");
    check(scheduleWinnerId(dao, 1) == 2003 && countWinners(dao, 1) == 1, "unique winner is 2003");
  }

  private static void applyPlayers(P12WaveStateDao dao, int fromId, int toId) {
    for (int id = fromId; id <= toId; id++) {
      check(Integer.valueOf(0).equals(send(dao, id, "P" + id, PvpMatchService.OP_APPLY_TOURN).get("Result")),
          "apply " + id);
    }
  }

  private static void playPrelimWithGiveUp(
      P12WaveStateDao dao, int winId, String winName, int loseId, String loseName) {
    check(Integer.valueOf(0).equals(send(dao, winId, winName, PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        winName + " join prelim");
    Map<String, Object> join2 = send(dao, loseId, loseName, PvpMatchService.OP_JOIN_PRELIM);
    check(Integer.valueOf(0).equals(join2.get("Result")) && ((Number) join2.get("RoomSerial")).intValue() > 0,
        loseName + " matched prelim");
    Map<String, Object> giveUp = send(dao, loseId, loseName, PvpMatchService.OP_GIVE_UP);
    check(Integer.valueOf(0).equals(giveUp.get("Result")), loseName + " give up settles prelim");
  }

  private static int enterFinalsRoom(P12WaveStateDao dao, int p1, int p2) {
    Map<String, Object> j1 = send(dao, p1, "P" + p1, PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(j1.get("Result")), p1 + " join finals");
    int room = ((Number) j1.get("RoomSerial")).intValue();
    Map<String, Object> j2 = send(dao, p2, "P" + p2, PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(j2.get("Result")) && Integer.valueOf(room).equals(j2.get("RoomSerial")),
        p2 + " join same finals room");
    return room;
  }

  private static Map<String, Object> send(P12WaveStateDao dao, int charId, String name, int opcode) {
    Session session = new Session("phase-gate-" + charId, null, null);
    session.characterId(charId);
    session.account(name);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, charId, session, new Packet(opcode, new byte[0]), out);
    return out;
  }

  private static String schedulePhase(P12WaveStateDao dao, int seasonId) throws Exception {
    return queryStr(dao, "SELECT phase FROM pvp_tournament_schedule WHERE season_id=" + seasonId);
  }

  private static int scheduleWinnerId(P12WaveStateDao dao, int seasonId) throws Exception {
    return queryInt(dao, "SELECT winner_character_id FROM pvp_tournament_schedule WHERE season_id=" + seasonId);
  }

  private static int countMatches(P12WaveStateDao dao, int seasonId) throws Exception {
    return queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=" + seasonId);
  }

  private static int countWinners(P12WaveStateDao dao, int seasonId) throws Exception {
    return queryInt(dao,
        "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=" + seasonId + " AND state='WINNER'");
  }

  private static String entryState(P12WaveStateDao dao, int seasonId, int charId) throws Exception {
    return queryStr(dao,
        "SELECT state FROM pvp_tournament_entry WHERE season_id=" + seasonId + " AND character_id=" + charId);
  }

  private static long walletTotal(P12WaveStateDao dao, int charId) throws Exception {
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement("SELECT gold + dia FROM game_character WHERE id=?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String queryStr(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement(sql);
         ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
         PreparedStatement ps = conn.prepareStatement(sql);
         ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void check(boolean condition, String msg) {
    if (!condition) {
      throw new AssertionError("Check failed: " + msg);
    }
  }
}
