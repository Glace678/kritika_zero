// 【模块职责】锦标赛全链路回归测试：验证多阶段状态机、赛程对阵表、8条查询载荷与参赛领奖幂等。
// 【上游入口与下游输出】使用临时 SQLite 库测试 PvpMatchService / PvpPacketHandler / PvpMatchViews 与 P12 编码。
// 【线程模型与不变量】单 JVM 串行断言空库零假值、单向状态迁移、决赛准入与奖励单次发放。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展锦标赛阶段或查询载荷后同步补充此处断言。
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
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class PvpTournamentStateMachineRegression {
  private static final int SEASON = PvpMatchService.DEFAULT_SEASON_ID;

  private PvpTournamentStateMachineRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-tourn-test-");
    Path dbPath = dir.resolve("tourn.db");
    Path legacyDbPath = dir.resolve("tourn_legacy.db");
    try {
      try (Database db = new Database(dbPath.toString())) {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        seedWalletTable(db);
        testEmptyDbQueriesNoFakeData(dao);
        testUnregisteredRejections(dao);
        testScheduleWindowAndRegistrationLifecycle(dao);
        testPrelimMatchingBracketAndFinalsLifecycle(dao);
      }
      testLegacyEntryTableUpgrade(legacyDbPath);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(legacyDbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PvpTournamentStateMachineRegression (all 5 suites passed)");
  }

  private static void seedWalletTable(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character VALUES(101,0,0),(102,0,0),(103,0,0),(104,0,0),(105,0,0)");
    }
  }

  private static void testEmptyDbQueriesNoFakeData(P12WaveStateDao dao) {
    int[] registeredQueries = {
      PvpMatchService.OP_TOURN_PART_INFO,
      PvpMatchService.OP_TOURN_RANK_INFO,
      PvpMatchService.OP_TOURN_RANK_LIST,
      PvpMatchService.OP_TOURN_FINALS_INFO,
      PvpMatchService.OP_TOURN_MATCH_LIST,
      PvpMatchService.OP_TOURN_FINALS_ROOM
    };
    for (int op : registeredQueries) {
      Map<String, Object> ov = send(dao, 101, "Alpha", op);
      var schema = P12BinaryWireCodec.route(op);
      check(schema != null && schema.emitsReply(), "route registered for op=" + op);
      Packet encoded = P12BinaryWireCodec.encodeReply(schema, ov);
      Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(schema, encoded.body());
      check(decoded != null, "empty reply decodes cleanly for op=" + op);
    }
    Map<String, Object> part = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_PART_INFO);
    check(Long.valueOf(0L).equals(part.get("PreliminaryRank"))
        && Long.valueOf(0L).equals(part.get("FinalsRank"))
        && Boolean.FALSE.equals(part.get("IsPreliminaryActive")), "empty participation info");
    Map<String, Object> finalIds = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_FINAL_IDS);
    check("".equals(finalIds.get("key")) && "".equals(finalIds.get("value")), "no fake final ids");
    Packet idsPkt = P12BinaryWireCodec.encodeS2c(34069, finalIds);
    Map<String, Object> decodedIds = P12BinaryWireCodec.decodeS2c(34069, idsPkt.body());
    check("".equals(decodedIds.get("key")) && "".equals(decodedIds.get("value")), "s2c final ids empty");
    Map<String, Object> winner = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_WINNER);
    check("".equals(winner.get("WinnerPlayerId")), "no fake winner on empty db");
    Packet winPkt = P12BinaryWireCodec.encodeS2c(38744, winner);
    Map<String, Object> decodedWin = P12BinaryWireCodec.decodeS2c(38744, winPkt.body());
    check("".equals(decodedWin.get("WinnerPlayerId")), "s2c winner empty");
  }

  private static void testUnregisteredRejections(P12WaveStateDao dao) {
    check(Integer.valueOf(1).equals(send(dao, 101, "Alpha", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "unregistered join prelim rejected");
    check(Integer.valueOf(1).equals(send(dao, 101, "Alpha", PvpMatchService.OP_CANCEL_APPLY_TOURN).get("Result")),
        "unregistered cancel apply rejected");
    check(Integer.valueOf(1).equals(send(dao, 101, "Alpha", PvpMatchService.OP_CANCEL_PRELIM).get("Result")),
        "unregistered cancel prelim rejected");
    check(Integer.valueOf(1).equals(send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_UPDATE_CANCEL).get("Result")),
        "unregistered update cancel rejected");
    Map<String, Object> finalsJoin = send(dao, 101, "Alpha", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(1).equals(finalsJoin.get("Result"))
        && Integer.valueOf(0).equals(finalsJoin.get("RoomSerial")),
        "unregistered join finals room rejected");
    check(Integer.valueOf(1).equals(send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "unregistered part reward rejected");
  }

  private static void testScheduleWindowAndRegistrationLifecycle(P12WaveStateDao dao) {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(
        dao, SEASON, "OPEN", now + 60_000L, now + 120_000L, 0L, 0L, 0L, 0L, 2, false);
    check(Integer.valueOf(1).equals(send(dao, 101, "Alpha", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "apply before registration window rejected");
    PvpMatchService.configureTournamentSchedule(
        dao, SEASON, "OPEN", now - 60_000L, now + 600_000L, now - 60_000L, now + 600_000L, 0L, 0L, 2, false);
    check(Integer.valueOf(0).equals(send(dao, 101, "Alpha", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Alpha apply accepted");
    check(Integer.valueOf(1).equals(send(dao, 101, "Alpha", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Alpha duplicate apply rejected");
    check(Integer.valueOf(0).equals(send(dao, 101, "Alpha", PvpMatchService.OP_CANCEL_APPLY_TOURN).get("Result")),
        "Alpha cancel apply accepted");
    check(Integer.valueOf(1).equals(send(dao, 101, "Alpha", PvpMatchService.OP_CANCEL_APPLY_TOURN).get("Result")),
        "Alpha double cancel rejected");
    Map<String, Object> partCancelled = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_PART_INFO);
    check(Boolean.TRUE.equals(partCancelled.get("IsTournamentCancel")), "cancelled reflected in part info");
    check(Integer.valueOf(0).equals(send(dao, 101, "Alpha", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Alpha re-apply from CANCELLED accepted");
    check(Integer.valueOf(0).equals(send(dao, 102, "Beta", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Beta apply accepted");
    check(Integer.valueOf(0).equals(send(dao, 103, "Gamma", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Gamma apply accepted");
    check(Integer.valueOf(0).equals(send(dao, 104, "Delta", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Delta apply accepted");
    check(Integer.valueOf(0).equals(send(dao, 105, "Unplayed", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Unplayed apply accepted");
  }

  private static void testPrelimMatchingBracketAndFinalsLifecycle(P12WaveStateDao dao) throws Exception {
    check(Integer.valueOf(0).equals(send(dao, 101, "Alpha", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "Alpha join prelim");
    check(Integer.valueOf(1).equals(send(dao, 101, "Alpha", PvpMatchService.OP_CANCEL_APPLY_TOURN).get("Result")),
        "cannot cancel apply while PRELIM_MATCHING");
    check(Integer.valueOf(0).equals(send(dao, 101, "Alpha", PvpMatchService.OP_CANCEL_PRELIM).get("Result")),
        "Alpha cancel prelim back to REGISTERED");
    check(Integer.valueOf(0).equals(send(dao, 101, "Alpha", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "Alpha re-join prelim");
    check(Integer.valueOf(0).equals(send(dao, 102, "Beta", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "Beta join prelim");
    check(Integer.valueOf(0).equals(send(dao, 103, "Gamma", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "Gamma join prelim");
    check(Integer.valueOf(0).equals(send(dao, 104, "Delta", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "Delta join prelim");
    check(Integer.valueOf(0).equals(send(dao, 104, "Delta", PvpMatchService.OP_TOURN_UPDATE_CANCEL).get("Result")),
        "Delta OP_TOURN_UPDATE_CANCEL -> REGISTERED");
    check(Integer.valueOf(0).equals(send(dao, 104, "Delta", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "Delta re-join prelim");

    check(PvpMatchService.recordTournamentPrelimResult(dao, SEASON, 101, 103, 3, 1), "Alpha beats Gamma #1");
    check(PvpMatchService.recordTournamentPrelimResult(dao, SEASON, 101, 104, 3, 0), "Alpha beats Delta #2 -> QUALIFIED");
    check(PvpMatchService.recordTournamentPrelimResult(dao, SEASON, 102, 103, 3, 2), "Beta beats Gamma #1");
    check(PvpMatchService.recordTournamentPrelimResult(dao, SEASON, 102, 104, 3, 1), "Beta beats Delta #2 -> QUALIFIED");

    check(queryInt(dao, "SELECT prelim_wins FROM pvp_tournament_entry WHERE character_id=101") == 2, "Alpha prelim_wins=2");
    check(queryInt(dao, "SELECT prelim_losses FROM pvp_tournament_entry WHERE character_id=103") == 2, "Gamma prelim_losses=2");
    check(queryInt(dao, "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=" + SEASON) == 1,
        "auto-generated finals bracket match");

    check(Integer.valueOf(1).equals(send(dao, 103, "Gamma", PvpMatchService.OP_JOIN_FINALS_ROOM).get("Result")),
        "non-qualified Gamma rejected from finals room");

    Map<String, Object> alphaRoom = send(dao, 101, "Alpha", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(alphaRoom.get("Result")), "Alpha admitted to finals room");
    check(Boolean.TRUE.equals(alphaRoom.get("IsCreate")), "Alpha created finals room");
    int roomSerial = ((Number) alphaRoom.get("RoomSerial")).intValue();
    check(roomSerial > 0 && "TOURNAMENT".equals(alphaRoom.get("BattleType")), "valid finals RoomInfo");
    check(containerArraySize(alphaRoom.get("PlayerList")) == 1, "PlayerList has 1 member");

    Map<String, Object> betaRoom = send(dao, 102, "Beta", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(betaRoom.get("Result")), "Beta admitted to finals room");
    check(Boolean.FALSE.equals(betaRoom.get("IsCreate")), "Beta joined existing finals room");
    check(((Number) betaRoom.get("RoomSerial")).intValue() == roomSerial, "Beta joined same RoomSerial");
    check(containerArraySize(betaRoom.get("PlayerList")) == 2, "PlayerList has 2 members");
    Packet joinWire = P12BinaryWireCodec.encodeReply(
        P12BinaryWireCodec.route(PvpMatchService.OP_JOIN_FINALS_ROOM), betaRoom);
    check(joinWire.bodyLength() > 64, "JoinPvpTournamentFinalsRoom wire encoded");

    verifyPopulatedSixQueries(dao, roomSerial);

    // Ready + start + settle finals match -> Alpha wins, Beta eliminated
    send(dao, 102, "Beta", PvpMatchService.OP_READY);
    check(Integer.valueOf(0).equals(send(dao, 101, "Alpha", PvpMatchService.OP_START_PVP).get("Result")),
        "finals room started");
    PvpMatchService.settleMatch(dao, roomSerial, 101, 102, false);

    check(Integer.valueOf(1).equals(send(dao, 102, "Beta", PvpMatchService.OP_JOIN_FINALS_ROOM).get("Result")),
        "eliminated Beta rejected from finals room");
    Map<String, Object> betaPart = send(dao, 102, "Beta", PvpMatchService.OP_TOURN_PART_INFO);
    check(Boolean.TRUE.equals(betaPart.get("IsEliminatedFinals"))
        && Long.valueOf(2L).equals(betaPart.get("FinalsRank")), "Beta marked eliminated rank 2");
    Map<String, Object> winner = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_WINNER);
    check("Alpha".equals(winner.get("WinnerPlayerId")), "Alpha is real tournament winner");
    Map<String, Object> finalIds = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_FINAL_IDS);
    check("Alpha".equals(finalIds.get("key")) && "Beta".equals(finalIds.get("value")), "real final player ids");

    // Participation reward idempotency
    check(Integer.valueOf(1).equals(send(dao, 105, "Unplayed", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "zero-match registered player reward rejected");
    check(walletTotal(dao, 105) == 0L, "Unplayed wallet unchanged");
    check(Integer.valueOf(0).equals(send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "Alpha participation reward granted");
    long alphaWallet = walletTotal(dao, 101);
    check(alphaWallet > 0L, "Alpha wallet credited");
    check(Integer.valueOf(1).equals(send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "Alpha duplicate reward rejected");
    check(walletTotal(dao, 101) == alphaWallet, "Alpha wallet unchanged on duplicate claim");
    check(queryInt(dao, "SELECT reward_claimed FROM pvp_tournament_entry WHERE character_id=101") == 1,
        "reward_claimed persisted as 1");
  }

  private static void verifyPopulatedSixQueries(P12WaveStateDao dao, int roomSerial) {
    Map<String, Object> part = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_PART_INFO);
    check(Long.valueOf(1L).equals(part.get("PreliminaryRank")), "Alpha prelim rank=1");
    encodeRoute(PvpMatchService.OP_TOURN_PART_INFO, part);

    Map<String, Object> rankInfo = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_RANK_INFO);
    check(containerArraySize(rankInfo.get("TournamentTopRankList")) == 5, "5 active entries in top rank list");
    check("Alpha".equals(rankInfo.get("PlayerId")) && Long.valueOf(2L).equals(rankInfo.get("WinCount")),
        "my rank populated accurately");
    encodeRoute(PvpMatchService.OP_TOURN_RANK_INFO, rankInfo);

    Map<String, Object> rankList = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_RANK_LIST);
    check(containerMapSize(rankList.get("FinalPlayerList")) == 2, "2 finalists in FinalPlayerList");
    check(containerArraySize(rankList.get("PrevRankList")) == 5, "5 entries in PrevRankList");
    check(Long.valueOf(5L).equals(rankList.get("TotalCount")), "TotalCount=5");
    encodeRoute(PvpMatchService.OP_TOURN_RANK_LIST, rankList);

    Map<String, Object> finalsInfo = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_FINALS_INFO);
    check(containerArraySize(finalsInfo.get("PlayerInfos")) == 2
        && Long.valueOf(1L).equals(finalsInfo.get("Round")), "finals info has 2 players round 1");
    encodeRoute(PvpMatchService.OP_TOURN_FINALS_INFO, finalsInfo);

    Map<String, Object> matchList = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_MATCH_LIST);
    check(containerMapSize(matchList.get("FinalsTournamentInfo")) == 1, "match list has 1 finals match");
    encodeRoute(PvpMatchService.OP_TOURN_MATCH_LIST, matchList);

    Map<String, Object> roomInfo = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_FINALS_ROOM);
    check(containerMapSize(roomInfo.get("PlayerWinCountList")) == 2
        && Long.valueOf(roomSerial).equals(roomInfo.get("RoomNumber"))
        && Long.valueOf(1L).equals(roomInfo.get("Round")), "finals room info populated");
    encodeRoute(PvpMatchService.OP_TOURN_FINALS_ROOM, roomInfo);

    Map<String, Object> noWinnerYet = send(dao, 101, "Alpha", PvpMatchService.OP_TOURN_WINNER);
    check("".equals(noWinnerYet.get("WinnerPlayerId")), "no winner before finals settled");
  }

  private static void testLegacyEntryTableUpgrade(Path legacyDbPath) throws Exception {
    try (Database db = new Database(legacyDbPath.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE pvp_tournament_entry ("
            + "season_id INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
            + "state TEXT NOT NULL, prelim_wins INTEGER NOT NULL DEFAULT 0, "
            + "prelim_losses INTEGER NOT NULL DEFAULT 0, reward_claimed INTEGER NOT NULL DEFAULT 0, "
            + "updated_at INTEGER NOT NULL, PRIMARY KEY (season_id, character_id))");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      check(Integer.valueOf(0).equals(send(dao, 201, "LegacyHero", PvpMatchService.OP_APPLY_TOURN).get("Result")),
          "legacy table upgraded and apply succeeded");
      Map<String, Object> rankInfo = send(dao, 201, "LegacyHero", PvpMatchService.OP_TOURN_RANK_INFO);
      check("LegacyHero".equals(rankInfo.get("PlayerId")), "legacy table query succeeded");
    }
  }

  private static Map<String, Object> send(P12WaveStateDao dao, int id, String name, int op) {
    Session session = new Session("tourn-" + id, null, null);
    session.characterId(id);
    session.account(name);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, id, session, new Packet(op, new byte[0]), out);
    return out;
  }

  private static void encodeRoute(int op, Map<String, Object> overrides) {
    var schema = P12BinaryWireCodec.route(op);
    check(schema != null, "schema exists for op=" + op);
    Packet pkt = P12BinaryWireCodec.encodeReply(schema, overrides);
    check(pkt.bodyLength() > 0, "encoded non-empty reply for op=" + op);
  }

  private static int containerArraySize(Object val) {
    return val instanceof ContainerPayload cp ? cp.arrayItems().size() : -1;
  }

  private static int containerMapSize(Object val) {
    return val instanceof ContainerPayload cp ? cp.mapEntries().size() : -1;
  }

  private static int queryInt(P12WaveStateDao dao, String sql) throws Exception {
    try (Connection conn = dao.database().open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for: " + sql);
      return rs.getInt(1);
    }
  }

  private static long walletTotal(P12WaveStateDao dao, int id) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold + dia FROM game_character WHERE id=?")) {
      ps.setInt(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAILED: " + msg);
    }
  }
}
