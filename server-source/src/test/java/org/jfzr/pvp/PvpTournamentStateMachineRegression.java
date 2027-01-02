// 【模块职责】验证锦标赛多阶段状态机、赛程对阵表、8 条查询真实载荷及领奖幂等全链路回归。
// 【上游入口与下游输出】独立使用 java.io.tmpdir 临时 SQLite 库，覆盖 PvpPacketHandler/PvpMatchService/PvpMatchViews/PvpMatchStore。
// 【线程模型与不变量】单 JVM 串行断言空库零假值、未报名拒入、状态单向迁移、线协议编码与领奖原子单次生效。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整锦标赛状态流转或查询载荷后必须运行本回归。
package org.jfzr.pvp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class PvpTournamentStateMachineRegression {
  private PvpTournamentStateMachineRegression() {}

  public static void main(String[] args) throws Exception {
    boolean skipSiege = args != null && args.length > 0 && "--tournament-only".equals(args[0]);
    Path dir = Files.createTempDirectory("pvp-tourn-test-");
    Path dbPath = dir.resolve("tourn.db");
    Path drawDbPath = dir.resolve("tourn_draw.db");
    Path legacyDbPath = dir.resolve("tourn_legacy.db");
    Path noSchedDbPath = dir.resolve("tourn_no_sched.db");
    Path prelim8DbPath = dir.resolve("tourn_prelim8.db");
    Path freezeDbPath = dir.resolve("tourn_freeze.db");
    Path inflightDbPath = dir.resolve("tourn_inflight.db");
    try {
      testSupportedOpcodesWireSchemaAlignment();
      try (Database drawDb = new Database(drawDbPath.toString())) {
        seedWalletCharacters(drawDb);
        testFinalsDrawRematch(new P12WaveStateDao(drawDb));
      }
      try (Database legacyDb = new Database(legacyDbPath.toString())) {
        testLegacyTableCompatibility(legacyDb);
      }
      try (Database noSchedDb = new Database(noSchedDbPath.toString())) {
        seedWalletCharactersRange(noSchedDb, 2001, 2006);
        testNoScheduleSixPlayerPrelimNotLocked(new P12WaveStateDao(noSchedDb));
      }
      try (Database prelim8Db = new Database(prelim8DbPath.toString())) {
        seedWalletCharactersRange(prelim8Db, 3001, 3008);
        testExplicitPrelimEightPlayerConcurrentAndSingleCrown(new P12WaveStateDao(prelim8Db));
      }
      try (Database freezeDb = new Database(freezeDbPath.toString())) {
        seedWalletCharactersRange(freezeDb, 4001, 4006);
        testTerminalFreezeAndAntiDoubleCrownReward(new P12WaveStateDao(freezeDb));
      }
      try (Database inflightDb = new Database(inflightDbPath.toString())) {
        seedWalletCharactersRange(inflightDb, 5001, 5008);
        testInFlightPrelimBlocksCrowningUnderRegistrationPhase(new P12WaveStateDao(inflightDb));
      }
      try (Database db = new Database(dbPath.toString())) {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        testEmptyDbReadOnlyQueries(dao);
        seedWalletCharacters(db);
        testUnregisteredAndWindowRejections(dao);
        testFullTournamentLifecycle(dao);
        if (!skipSiege) {
          testSystemRoomGenericJoinRejected(dao);
        }
      }
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(drawDbPath);
      Files.deleteIfExists(legacyDbPath);
      Files.deleteIfExists(noSchedDbPath);
      Files.deleteIfExists(prelim8DbPath);
      Files.deleteIfExists(freezeDbPath);
      Files.deleteIfExists(inflightDbPath);
      Files.deleteIfExists(dir);
    }
    System.out.println("PASS: PvpTournamentStateMachineRegression (all suites passed)");
  }

  private static void seedWalletCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character VALUES"
          + "(1001,0,0),(1002,0,0),(1003,0,0),(1004,0,0),(1005,0,0),(1099,0,0)");
    }
  }

  private static void seedWalletCharactersRange(Database db, int startId, int endId) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL, dia INTEGER NOT NULL)");
      try (PreparedStatement ps = conn.prepareStatement("INSERT INTO game_character VALUES(?,0,0)")) {
        for (int id = startId; id <= endId; id++) {
          ps.setInt(1, id);
          ps.executeUpdate();
        }
      }
    }
  }

  private static void testEmptyDbReadOnlyQueries(P12WaveStateDao dao) throws Exception {
    Map<String, Object> part = send(dao, 1099, "Ghost", PvpMatchService.OP_TOURN_PART_INFO);
    check(Long.valueOf(0L).equals(part.get("PreliminaryRank")), "empty prelim rank 0");
    check(Long.valueOf(0L).equals(part.get("FinalsRank")), "empty finals rank 0");
    check(Boolean.FALSE.equals(part.get("IsPreliminaryActive")), "empty prelim inactive");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_PART_INFO, part);

    Map<String, Object> rankInfo = send(dao, 1099, "Ghost", PvpMatchService.OP_TOURN_RANK_INFO);
    check(arraySize(rankInfo.get("TournamentTopRankList")) == 0, "empty top rank list");
    check(Long.valueOf(0L).equals(rankInfo.get("RankNumber")), "empty my rank 0");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_RANK_INFO, rankInfo);

    Map<String, Object> rankList = send(dao, 1099, "Ghost", PvpMatchService.OP_TOURN_RANK_LIST);
    check(mapSize(rankList.get("FinalPlayerList")) == 0, "empty final player map");
    check(arraySize(rankList.get("PrevRankList")) == 0, "empty prev rank list");
    check(Long.valueOf(0L).equals(rankList.get("TotalCount")), "empty rank list count 0");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_RANK_LIST, rankList);

    Map<String, Object> finalsInfo = send(dao, 1099, "Ghost", PvpMatchService.OP_TOURN_FINALS_INFO);
    check(arraySize(finalsInfo.get("PlayerInfos")) == 0, "empty finals player infos");
    check(Long.valueOf(0L).equals(finalsInfo.get("Round")), "empty finals round 0");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_FINALS_INFO, finalsInfo);

    Map<String, Object> matchList = send(dao, 1099, "Ghost", PvpMatchService.OP_TOURN_MATCH_LIST);
    check(mapSize(matchList.get("FinalsTournamentInfo")) == 0, "empty match map");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_MATCH_LIST, matchList);

    Map<String, Object> finalsRoom = send(dao, 1099, "Ghost", PvpMatchService.OP_TOURN_FINALS_ROOM);
    check(mapSize(finalsRoom.get("PlayerWinCountList")) == 0, "empty win count map");
    check(Long.valueOf(0L).equals(finalsRoom.get("RoomNumber")), "empty room number 0");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_FINALS_ROOM, finalsRoom);

    Map<String, Object> finalIds = send(dao, 1099, "Ghost", PvpMatchService.OP_TOURN_FINAL_IDS);
    check("".equals(finalIds.get("key")) && "".equals(finalIds.get("value")), "empty final ids");
    verifyS2cEncodes(34069, finalIds);

    Map<String, Object> winner = send(dao, 1099, "Ghost", PvpMatchService.OP_TOURN_WINNER);
    check("".equals(winner.get("WinnerPlayerId")), "no fake champion");
    verifyS2cEncodes(38744, winner);

    try (Connection conn = dao.database().open()) {
      check(!PvpMatchService.hasTable(conn, "pvp_tournament_entry"), "read-only created no entry table");
      check(!PvpMatchService.hasTable(conn, "pvp_tournament_schedule"), "read-only created no schedule table");
      check(!PvpMatchService.hasTable(conn, "pvp_tournament_match"), "read-only created no match table");
    }
  }

  private static void testUnregisteredAndWindowRejections(P12WaveStateDao dao) throws Exception {
    check(Integer.valueOf(1).equals(send(dao, 1099, "Ghost", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "unregistered prelim join rejected");
    Map<String, Object> finalsRej = send(dao, 1099, "Ghost", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(1).equals(finalsRej.get("Result")), "unregistered finals join rejected");
    check(Integer.valueOf(0).equals(finalsRej.get("RoomSerial")), "rejected finals join has room 0");
    Map<String, Object> decodedRej = verifyFinalsRoomReplyDecodes(finalsRej);
    check(((List<?>) decodedRej.get("PlayerList")).isEmpty(), "rejected finals decoded PlayerList empty");
    check(Integer.valueOf(1).equals(send(dao, 1099, "Ghost", PvpMatchService.OP_CANCEL_APPLY_TOURN).get("Result")),
        "unregistered cancel apply rejected");
    check(Integer.valueOf(1).equals(send(dao, 1099, "Ghost", PvpMatchService.OP_CANCEL_PRELIM).get("Result")),
        "unregistered cancel prelim rejected");
    check(Integer.valueOf(1).equals(send(dao, 1099, "Ghost", PvpMatchService.OP_TOURN_UPDATE_CANCEL).get("Result")),
        "unregistered update cancel rejected");
    check(Integer.valueOf(1).equals(send(dao, 1099, "Ghost", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "unregistered reward rejected");

    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, 1, "REGISTRATION", now + 60_000L, now + 120_000L, 2);
    check(Integer.valueOf(1).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "apply before reg window rejected");
    PvpMatchService.configureTournamentSchedule(dao, 1, "REGISTRATION", now - 120_000L, now - 60_000L, 2);
    check(Integer.valueOf(1).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "apply after reg window rejected");
    PvpMatchService.configureTournamentSchedule(dao, 1, "CANCELLED", 0L, 0L, 2);
    check(Integer.valueOf(1).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "apply on cancelled tournament rejected");
    Map<String, Object> cancelledInfo = send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_PART_INFO);
    check(Boolean.TRUE.equals(cancelledInfo.get("IsTournamentCancel")), "cancelled phase reported");
    PvpMatchService.configureTournamentSchedule(dao, 1, "REGISTRATION", now - 60_000L, now + 300_000L, 2);
  }

  private static void testFullTournamentLifecycle(P12WaveStateDao dao) throws Exception {
    // 1. 多角色报名、退赛、重报、重复校验
    check(Integer.valueOf(0).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Alpha apply");
    check(Integer.valueOf(1).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Alpha duplicate apply rejected");
    check(Integer.valueOf(0).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_CANCEL_APPLY_TOURN).get("Result")),
        "Alpha cancel apply");
    check(Integer.valueOf(1).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_CANCEL_APPLY_TOURN).get("Result")),
        "Alpha double cancel rejected");
    check(Integer.valueOf(0).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Alpha re-apply");
    check(Integer.valueOf(0).equals(send(dao, 1002, "Beta", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Beta apply");
    check(Integer.valueOf(0).equals(send(dao, 1003, "Gamma", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Gamma apply");
    check(Integer.valueOf(0).equals(send(dao, 1004, "Delta", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "Delta apply");
    check(Integer.valueOf(0).equals(send(dao, 1005, "IdleOnly", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "IdleOnly apply");
    check(Integer.valueOf(0).equals(send(dao, 1005, "IdleOnly", PvpMatchService.OP_TOURN_UPDATE_CANCEL).get("Result")),
        "IdleOnly update cancel");
    check(Integer.valueOf(0).equals(send(dao, 1005, "IdleOnly", PvpMatchService.OP_APPLY_TOURN).get("Result")),
        "IdleOnly re-apply");

    // 2. 预选匹配、取消预选、胜负累计与自动晋级
    check(Integer.valueOf(0).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "Alpha enter prelim");
    check(Integer.valueOf(1).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "Alpha duplicate prelim join rejected");
    check(Integer.valueOf(1).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_CANCEL_APPLY_TOURN).get("Result")),
        "cancel apply blocked during prelim matching");
    check(Integer.valueOf(0).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_CANCEL_PRELIM).get("Result")),
        "Alpha cancel prelim back to registered");
    check(Integer.valueOf(1).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_CANCEL_PRELIM).get("Result")),
        "double cancel prelim rejected");

    playPrelimPair(dao, 1001, "Alpha", 1002, "Beta");
    playPrelimPair(dao, 1001, "Alpha", 1002, "Beta");
    playPrelimPair(dao, 1003, "Gamma", 1004, "Delta");
    playPrelimPair(dao, 1003, "Gamma", 1004, "Delta");

    check("QUALIFIED_FINALS".equals(entryState(dao, 1001)), "Alpha qualified finals");
    check("QUALIFIED_FINALS".equals(entryState(dao, 1003)), "Gamma qualified finals");
    check("REGISTERED".equals(entryState(dao, 1002)), "Beta remains registered");

    // 3. 决赛准入与 RoomInfo 载荷
    check(Integer.valueOf(1).equals(send(dao, 1002, "Beta", PvpMatchService.OP_JOIN_FINALS_ROOM).get("Result")),
        "non-qualified Beta rejected from finals room");
    Map<String, Object> alphaJoin = send(dao, 1001, "Alpha", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(alphaJoin.get("Result")), "Alpha joins finals room");
    check(Boolean.TRUE.equals(alphaJoin.get("IsCreate")), "Alpha creates finals room");
    int finalsRoom = ((Number) alphaJoin.get("RoomSerial")).intValue();
    check(finalsRoom > 0, "finals room serial > 0");
    check(String.valueOf(alphaJoin.get("RoomName")).startsWith("TournamentFinals-R1-"), "finals room name");
    check(arraySize(alphaJoin.get("PlayerList")) == 1, "finals room has 1 member");
    Map<String, Object> decodedAlpha = verifyFinalsRoomReplyDecodes(alphaJoin);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> alphaPlayers = (List<Map<String, Object>>) decodedAlpha.get("PlayerList");
    check(alphaPlayers.size() == 1 && "Alpha".equals(alphaPlayers.get(0).get("PlayerName"))
            && Long.valueOf(1001L).equals(alphaPlayers.get(0).get("CharacterId"))
            && Boolean.TRUE.equals(alphaPlayers.get(0).get("IsHost")),
        "Alpha finals PlayerList Type16 round-trip");

    assertGenericJoinRejected(dao, finalsRoom, 1099, "Ghost", "waiting TOURNAMENT_FINALS");

    Map<String, Object> gammaJoin = send(dao, 1003, "Gamma", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(gammaJoin.get("Result")), "Gamma joins finals room");
    check(Boolean.FALSE.equals(gammaJoin.get("IsCreate")), "Gamma joins existing room");
    check(Integer.valueOf(finalsRoom).equals(gammaJoin.get("RoomSerial")), "same finals room serial");
    check(Boolean.TRUE.equals(gammaJoin.get("IsPlaying")), "finals room transitions to PLAYING");
    check(arraySize(gammaJoin.get("PlayerList")) == 2, "finals room has 2 members");
    Map<String, Object> decodedGamma = verifyFinalsRoomReplyDecodes(gammaJoin);
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> gammaPlayers = (List<Map<String, Object>>) decodedGamma.get("PlayerList");
    check(gammaPlayers.size() == 2 && "Alpha".equals(gammaPlayers.get(0).get("PlayerName"))
            && "Gamma".equals(gammaPlayers.get(1).get("PlayerName")),
        "Gamma finals PlayerList Type16 round-trip with 2 members");

    // 4. 结算决赛并加冕冠军
    PvpMatchService.settleMatch(dao, finalsRoom, 1001, 1003, false);
    check("WINNER".equals(entryState(dao, 1001)), "Alpha crowned WINNER");
    check("ELIMINATED".equals(entryState(dao, 1003)), "Gamma marked ELIMINATED");
    check(Integer.valueOf(1).equals(send(dao, 1003, "Gamma", PvpMatchService.OP_JOIN_FINALS_ROOM).get("Result")),
        "eliminated player blocked from finals room");

    // 4.1 锦标赛决赛房结算后禁止 OP_RETURN_ROOM 复活
    int historyBeforeFinalsReturn = countMatchHistory(dao, finalsRoom);
    check(Integer.valueOf(1).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_RETURN_ROOM).get("Result")),
        "finals winner return-room rejected");
    check(Integer.valueOf(1).equals(send(dao, 1003, "Gamma", PvpMatchService.OP_RETURN_ROOM).get("Result")),
        "finals loser return-room rejected");
    check("SETTLED".equals(roomState(dao, finalsRoom)), "finals room stays SETTLED after return-room");
    check("WINNER".equals(entryState(dao, 1001)) && "ELIMINATED".equals(entryState(dao, 1003)),
        "finals entry states unchanged after return-room rejection");
    check(countMatchHistory(dao, finalsRoom) == historyBeforeFinalsReturn,
        "finals match history unchanged after return-room rejection");

    // 5. 校验全部 6 条已注册在线查询 + 2 条 S2C 目录查询
    verifyPopulatedQueries(dao, finalsRoom);

    // 6. 参赛领奖幂等单次生效
    check(Integer.valueOf(1).equals(send(dao, 1005, "IdleOnly", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "zero-match registered player reward rejected");
    check(walletTotal(dao, 1005) == 0L, "IdleOnly wallet unchanged");

    check(Integer.valueOf(0).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "Alpha first reward claim succeeds");
    long alphaWallet = walletTotal(dao, 1001);
    check(alphaWallet == 20200L, "Alpha winner reward credited");
    check(Integer.valueOf(1).equals(send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "Alpha repeat reward claim rejected");
    check(walletTotal(dao, 1001) == alphaWallet, "Alpha wallet unchanged on repeat");

    check(Integer.valueOf(0).equals(send(dao, 1002, "Beta", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "Beta prelim participant reward succeeds");
    check(walletTotal(dao, 1002) == 5050L, "Beta prelim reward credited");
    check(Integer.valueOf(1).equals(send(dao, 1002, "Beta", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "Beta repeat reward rejected");
  }

  private static void verifyPopulatedQueries(P12WaveStateDao dao, int finalsRoom) {
    Map<String, Object> alphaPart = send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_PART_INFO);
    check(Long.valueOf(1L).equals(alphaPart.get("FinalsRank")), "Alpha finals rank 1");
    check(Boolean.FALSE.equals(alphaPart.get("IsEliminatedFinals")), "Alpha not eliminated");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_PART_INFO, alphaPart);

    Map<String, Object> gammaPart = send(dao, 1003, "Gamma", PvpMatchService.OP_TOURN_PART_INFO);
    check(Long.valueOf(2L).equals(gammaPart.get("FinalsRank")), "Gamma finals rank 2");
    check(Boolean.TRUE.equals(gammaPart.get("IsEliminatedFinals")), "Gamma eliminated");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_PART_INFO, gammaPart);

    Map<String, Object> rankInfo = send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_RANK_INFO);
    check(arraySize(rankInfo.get("TournamentTopRankList")) == 5, "5 ranked entries");
    check(Long.valueOf(1L).equals(rankInfo.get("RankNumber")), "Alpha prelim rank 1");
    check(Long.valueOf(2L).equals(rankInfo.get("WinCount")), "Alpha prelim wins 2");
    check(Long.valueOf(200L).equals(rankInfo.get("WinPoint")), "Alpha win point 200");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_RANK_INFO, rankInfo);

    Map<String, Object> rankList = send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_RANK_LIST);
    check(mapSize(rankList.get("FinalPlayerList")) == 2, "2 finalists in FinalPlayerList");
    check(arraySize(rankList.get("PrevRankList")) == 5, "5 entries in PrevRankList");
    check(Long.valueOf(5L).equals(rankList.get("TotalCount")), "TotalCount=5");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_RANK_LIST, rankList);

    Map<String, Object> finalsInfo = send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_FINALS_INFO);
    check(arraySize(finalsInfo.get("PlayerInfos")) == 2, "2 PlayerInfos");
    check(Long.valueOf(1L).equals(finalsInfo.get("Round")), "Round=1");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_FINALS_INFO, finalsInfo);

    Map<String, Object> matchList = send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_MATCH_LIST);
    check(mapSize(matchList.get("FinalsTournamentInfo")) == 1, "1 finals match");
    check(Boolean.TRUE.equals(matchList.get("IsPrevMatchList")), "ended tournament is prev match list");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_MATCH_LIST, matchList);

    Map<String, Object> roomInfo = send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_FINALS_ROOM);
    check(mapSize(roomInfo.get("PlayerWinCountList")) == 2, "2 players in win count map");
    check(Long.valueOf(finalsRoom).equals(roomInfo.get("RoomNumber")), "finals room number matches");
    check(Long.valueOf(1L).equals(roomInfo.get("Round")), "finals room round 1");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_FINALS_ROOM, roomInfo);

    Map<String, Object> finalIds = send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_FINAL_IDS);
    check("Alpha".equals(finalIds.get("key")) && "Gamma".equals(finalIds.get("value")), "finalist ids");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_FINAL_IDS, finalIds);
    verifyS2cEncodes(34069, finalIds);

    Map<String, Object> winner = send(dao, 1001, "Alpha", PvpMatchService.OP_TOURN_WINNER);
    check("Alpha".equals(winner.get("WinnerPlayerId")), "winner is Alpha");
    verifyReplyEncodes(PvpMatchService.OP_TOURN_WINNER, winner);
    verifyS2cEncodes(38744, winner);
  }

  private static void testFinalsDrawRematch(P12WaveStateDao dao) throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, 1, "REGISTRATION", now - 60_000L, now + 300_000L, 2);
    for (int[] p : new int[][] {{1001, 0}, {1002, 1}, {1003, 2}, {1004, 3}}) {
      String name = switch (p[0]) {
        case 1001 -> "Alpha";
        case 1002 -> "Beta";
        case 1003 -> "Gamma";
        default -> "Delta";
      };
      check(Integer.valueOf(0).equals(send(dao, p[0], name, PvpMatchService.OP_APPLY_TOURN).get("Result")),
          name + " draw-suite apply");
    }
    playPrelimPair(dao, 1001, "Alpha", 1002, "Beta");
    playPrelimPair(dao, 1001, "Alpha", 1002, "Beta");
    playPrelimPair(dao, 1003, "Gamma", 1004, "Delta");
    playPrelimPair(dao, 1003, "Gamma", 1004, "Delta");

    Map<String, Object> firstAlpha = send(dao, 1001, "Alpha", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(firstAlpha.get("Result")), "draw-suite Alpha enters finals room 1");
    int firstRoom = ((Number) firstAlpha.get("RoomSerial")).intValue();
    check(firstRoom > 0, "draw-suite first room serial > 0");
    verifyFinalsRoomReplyDecodes(firstAlpha);

    Map<String, Object> firstGamma = send(dao, 1003, "Gamma", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(firstGamma.get("Result")), "draw-suite Gamma joins finals room 1");
    check(Integer.valueOf(firstRoom).equals(firstGamma.get("RoomSerial")), "draw-suite same first room");
    verifyFinalsRoomReplyDecodes(firstGamma);

    // 决赛平局结算：必须解绑旧房间并将对阵重置为 PENDING
    PvpMatchService.settleMatch(dao, firstRoom, 1001, 1003, true);
    check("PENDING".equals(matchState(dao)), "finals draw resets match state to PENDING");
    check(matchRoomSerial(dao) == 0, "finals draw unbinds match room_serial to 0");
    check("QUALIFIED_FINALS".equals(entryState(dao, 1001)), "Alpha stays QUALIFIED_FINALS after draw");
    check("QUALIFIED_FINALS".equals(entryState(dao, 1003)), "Gamma stays QUALIFIED_FINALS after draw");
    check(entryRoomSerial(dao, 1001) == 0 && entryRoomSerial(dao, 1003) == 0,
        "finalists entry room_serial cleared after draw");

    // 双方重新进决赛房创建新房间重赛并决出冠军
    Map<String, Object> rematchAlpha = send(dao, 1001, "Alpha", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(rematchAlpha.get("Result")), "rematch Alpha creates new finals room");
    check(Boolean.TRUE.equals(rematchAlpha.get("IsCreate")), "rematch creates fresh finals room");
    int secondRoom = ((Number) rematchAlpha.get("RoomSerial")).intValue();
    check(secondRoom > 0 && secondRoom != firstRoom, "rematch allocates distinct room serial");
    verifyFinalsRoomReplyDecodes(rematchAlpha);

    Map<String, Object> rematchGamma = send(dao, 1003, "Gamma", PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(rematchGamma.get("Result")), "rematch Gamma joins new finals room");
    check(Boolean.FALSE.equals(rematchGamma.get("IsCreate")), "rematch Gamma joins existing room");
    check(Integer.valueOf(secondRoom).equals(rematchGamma.get("RoomSerial")), "rematch same second room");
    check(Boolean.TRUE.equals(rematchGamma.get("IsPlaying")), "rematch room transitions to PLAYING");
    verifyFinalsRoomReplyDecodes(rematchGamma);

    PvpMatchService.settleMatch(dao, secondRoom, 1003, 1001, false);
    check("SETTLED".equals(matchState(dao)), "rematch decisive win settles tournament match");
    check("WINNER".equals(entryState(dao, 1003)), "Gamma crowned WINNER on rematch");
    check("ELIMINATED".equals(entryState(dao, 1001)), "Alpha marked ELIMINATED on rematch");
  }

  private static void testSupportedOpcodesWireSchemaAlignment() {
    for (int opcode : PvpMatchService.SUPPORTED_OPCODES) {
      var route = P12BinaryWireCodec.route(opcode);
      check(route != null, "SUPPORTED_OPCODES missing in p12_wire_schemas.tsv: 0x" + Integer.toHexString(opcode));
      check("PvpSystem".equals(route.systemName()),
          "SUPPORTED_OPCODES wrong system for 0x" + Integer.toHexString(opcode) + ": " + route.systemName());
    }
  }

  private static void playPrelimPair(
      P12WaveStateDao dao, int winId, String winName, int loseId, String loseName) throws Exception {
    Map<String, Object> j1 = send(dao, winId, winName, PvpMatchService.OP_JOIN_PRELIM);
    check(Integer.valueOf(0).equals(j1.get("Result")), winName + " prelim join");
    Map<String, Object> j2 = send(dao, loseId, loseName, PvpMatchService.OP_JOIN_PRELIM);
    check(Integer.valueOf(0).equals(j2.get("Result")), loseName + " prelim join");
    int roomSerial = ((Number) j2.get("RoomSerial")).intValue();
    check(roomSerial > 0, "prelim room matched");
    assertGenericJoinRejected(dao, roomSerial, 1099, "Ghost", "playing TOURNAMENT_PRELIM");
    check(Integer.valueOf(1).equals(send(dao, winId, winName, PvpMatchService.OP_CANCEL_PRELIM).get("Result")),
        "cancel prelim blocked while in active prelim room");
    PvpMatchService.settleMatch(dao, roomSerial, winId, loseId, false);
    // 用例 B：预赛房结算后禁止 OP_RETURN_ROOM 复活
    int historyBefore = countMatchHistory(dao, roomSerial);
    check(Integer.valueOf(1).equals(send(dao, winId, winName, PvpMatchService.OP_RETURN_ROOM).get("Result")),
        "prelim winner return-room rejected");
    check(Integer.valueOf(1).equals(send(dao, loseId, loseName, PvpMatchService.OP_RETURN_ROOM).get("Result")),
        "prelim loser return-room rejected");
    check("SETTLED".equals(roomState(dao, roomSerial)), "prelim room stays SETTLED after return-room");
    check(countMatchHistory(dao, roomSerial) == historyBefore,
        "prelim match history unchanged after return-room rejection");
  }

  private static void testSystemRoomGenericJoinRejected(P12WaveStateDao dao) throws Exception {
    var q1 = PvpMatchService.enqueue(dao, 1101, "RankedA", "RANKED_1V1");
    var q2 = PvpMatchService.enqueue(dao, 1102, "RankedB", "RANKED_1V1");
    check(!q1.matched() && q2.matched() && q2.roomSerial() > 0, "ranked room matched");
    assertGenericJoinRejected(dao, q2.roomSerial(), 1199, "RankedIntruder", "playing ranked");

    byte[] siegeBody = new PacketWriter().u32(1).u64(9001L).u8(0).toByteArray();
    Map<String, Object> siegeJoin = sendBody(dao, 1201, "SiegeHost", PvpMatchService.OP_JOIN_SIEGE_ENTRY, siegeBody);
    int siegeRoom = ((Number) siegeJoin.get("RoomNumber")).intValue();
    check(Integer.valueOf(0).equals(siegeJoin.get("Result")) && siegeRoom > 0, "siege room created: " + siegeJoin);
    assertGenericJoinRejected(dao, siegeRoom, 1299, "SiegeIntruder", "GUILD_SIEGE");
  }

  private static void assertGenericJoinRejected(
      P12WaveStateDao dao, int roomSerial, int intruderId, String intruderName, String label) {
    for (boolean watch : new boolean[] {false, true}) {
      byte[] body = new PacketWriter().u32(roomSerial).u16(0).u8(watch ? 1 : 0).toByteArray();
      Map<String, Object> reply = sendBody(dao, intruderId, intruderName, PvpMatchService.OP_JOIN_ROOM, body);
      check("FAIL".equals(reply.get("Result")),
          label + " OP_JOIN_ROOM(watch=" + watch + ") must return FAIL: " + reply);
      try {
        check(memberCount(dao, roomSerial, intruderId) == 0,
            label + " intruder must not be inserted into pvp_room_member (watch=" + watch + ")");
      } catch (Exception e) {
        throw new AssertionError(e);
      }
    }
  }

  private static int memberCount(P12WaveStateDao dao, int roomSerial, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND character_id=?")) {
      ps.setInt(1, roomSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static void testLegacyTableCompatibility(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE pvp_tournament_entry ("
          + "season_id INTEGER NOT NULL, character_id INTEGER NOT NULL, player_name TEXT NOT NULL, "
          + "state TEXT NOT NULL, prelim_wins INTEGER NOT NULL DEFAULT 0, "
          + "prelim_losses INTEGER NOT NULL DEFAULT 0, reward_claimed INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY (season_id, character_id))");
      st.execute("INSERT INTO pvp_tournament_entry VALUES(1, 2001, 'LegacyOne', 'REGISTERED', 1, 0, 0, 1000)");
    }
    P12WaveStateDao dao = new P12WaveStateDao(db);
    Map<String, Object> rank = send(dao, 2001, "LegacyOne", PvpMatchService.OP_TOURN_RANK_INFO);
    check(arraySize(rank.get("TournamentTopRankList")) == 1, "legacy read-only query succeeds");
    Map<String, Object> apply = send(dao, 2002, "NewPlayer", PvpMatchService.OP_APPLY_TOURN);
    check(Integer.valueOf(0).equals(apply.get("Result")), "legacy table migrated on write");
  }

  private static void testNoScheduleSixPlayerPrelimNotLocked(P12WaveStateDao dao) throws Exception {
    for (int id = 2001; id <= 2006; id++) {
      check(Integer.valueOf(0).equals(send(dao, id, "P" + id, PvpMatchService.OP_APPLY_TOURN).get("Result")),
          "no-sched apply " + id);
    }
    playPrelimPairSimple(dao, 2001, "P2001", 2002, "P2002");
    playPrelimPairSimple(dao, 2001, "P2001", 2002, "P2002");
    playPrelimPairSimple(dao, 2003, "P2003", 2004, "P2004");
    playPrelimPairSimple(dao, 2003, "P2003", 2004, "P2004");

    check("QUALIFIED_FINALS".equals(entryState(dao, 2001)), "P2001 qualified");
    check("QUALIFIED_FINALS".equals(entryState(dao, 2003)), "P2003 qualified");
    String phase = schedulePhase(dao);
    check(!"FINALS".equals(phase) && "PRELIM".equals(phase),
        "no-sched first finals pair keeps phase PRELIM, got: " + phase);

    playPrelimPairSimple(dao, 2005, "P2005", 2006, "P2006");
    playPrelimPairSimple(dao, 2005, "P2005", 2006, "P2006");
    check("QUALIFIED_FINALS".equals(entryState(dao, 2005)), "P2005 qualified without PRELIM_CLOSED");
    check("REGISTERED".equals(entryState(dao, 2006)), "P2006 stays REGISTERED after prelim");
    check(countWinners(dao) == 0, "no premature winner in no-sched prelim");
  }

  private static void testExplicitPrelimEightPlayerConcurrentAndSingleCrown(P12WaveStateDao dao)
      throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, 1, "PRELIM", now - 60_000L, now + 300_000L, 2);
    for (int id = 3001; id <= 3008; id++) {
      check(Integer.valueOf(0).equals(send(dao, id, "Q" + id, PvpMatchService.OP_APPLY_TOURN).get("Result")),
          "prelim8 apply " + id);
    }
    playPrelimPairSimple(dao, 3001, "Q3001", 3005, "Q3005");
    playPrelimPairSimple(dao, 3001, "Q3001", 3005, "Q3005");
    playPrelimPairSimple(dao, 3002, "Q3002", 3006, "Q3006");
    playPrelimPairSimple(dao, 3002, "Q3002", 3006, "Q3006");

    playFinalsPair(dao, 3001, "Q3001", 3002, "Q3002");
    check("PRELIM".equals(schedulePhase(dao)), "phase stays PRELIM after R1 finals");
    check("QUALIFIED_FINALS".equals(entryState(dao, 3001)), "A stays QUALIFIED_FINALS in PRELIM");
    check(entryFinalsRound(dao, 3001) == 2, "A advances to finals_round=2");
    check(entryRoomSerial(dao, 3001) == 0, "A room_serial cleared after R1");
    check("ELIMINATED".equals(entryState(dao, 3002)), "B eliminated in R1");
    check(countWinners(dao) == 0 && scheduleWinnerId(dao) == 0, "no premature crown during PRELIM");

    playPrelimPairSimple(dao, 3003, "Q3003", 3007, "Q3007");
    playPrelimPairSimple(dao, 3003, "Q3003", 3007, "Q3007");
    playPrelimPairSimple(dao, 3004, "Q3004", 3008, "Q3008");
    playPrelimPairSimple(dao, 3004, "Q3004", 3008, "Q3008");

    playFinalsPair(dao, 3003, "Q3003", 3004, "Q3004");
    check("QUALIFIED_FINALS".equals(entryState(dao, 3003)), "C advances to R2");
    check(entryFinalsRound(dao, 3003) == 2, "C at finals_round=2");
    check(countWinners(dao) == 0, "still no crown while in PRELIM");

    PvpMatchService.configureTournamentSchedule(dao, 1, "FINALS", now - 60_000L, now + 300_000L, 2);
    playFinalsPair(dao, 3001, "Q3001", 3003, "Q3003");
    check("WINNER".equals(entryState(dao, 3001)), "A crowned WINNER in FINALS");
    check("ELIMINATED".equals(entryState(dao, 3003)), "C eliminated in R2");
    check("ENDED".equals(schedulePhase(dao)), "schedule transitions to ENDED");
    check(countWinners(dao) == 1 && scheduleWinnerId(dao) == 3001, "single unique champion 3001");
  }

  private static void testTerminalFreezeAndAntiDoubleCrownReward(P12WaveStateDao dao) throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, 1, "REGISTRATION", now - 60_000L, now + 300_000L, 2);
    for (int id = 4001; id <= 4006; id++) {
      check(Integer.valueOf(0).equals(send(dao, id, "F" + id, PvpMatchService.OP_APPLY_TOURN).get("Result")),
          "freeze apply " + id);
    }
    playPrelimPairSimple(dao, 4005, "F4005", 4006, "F4006");
    playPrelimPairSimple(dao, 4001, "F4001", 4002, "F4002");
    playPrelimPairSimple(dao, 4001, "F4001", 4002, "F4002");
    playPrelimPairSimple(dao, 4003, "F4003", 4004, "F4004");
    playPrelimPairSimple(dao, 4003, "F4003", 4004, "F4004");
    playFinalsPair(dao, 4001, "F4001", 4003, "F4003");

    check("ENDED".equals(schedulePhase(dao)), "season ended after finals");
    check(countWinners(dao) == 1 && scheduleWinnerId(dao) == 4001, "winner locked to 4001");
    int matchesBefore = countTournamentMatches(dao);

    // 模拟已结束赛季收到迟到的在途预选房结算，以及直接覆写冠军的保护
    int latePrelimRoom = dao.runAtomic(true, conn -> {
      long ts = System.currentTimeMillis();
      int room = PvpMatchStore.insertRoom(
          conn, "LatePrelim-4005-4006", 4005, PvpMatchService.MODE_TOURN_PRELIM,
          "1V1", "Arena01", 2, 3, false, true, ts);
      PvpMatchStore.upsertRoomMember(conn, room, 4005, "F4005", 1, 0, true);
      PvpMatchStore.upsertRoomMember(conn, room, 4006, "F4006", 2, 0, true);
      return room;
    });
    PvpMatchService.settleMatch(dao, latePrelimRoom, 4005, 4006, false);
    check("SETTLED".equals(roomState(dao, latePrelimRoom)), "late prelim room closed");
    check(!"QUALIFIED_FINALS".equals(entryState(dao, 4005)) && !"WINNER".equals(entryState(dao, 4005)),
        "late prelim winner not promoted after ENDED");
    check(countTournamentMatches(dao) == matchesBefore, "no new tournament match after ENDED");

    dao.runAtomic(true, conn -> {
      PvpMatchStore.recordScheduleRoundAndWinner(conn, 1, 9, 4005, "F4005", System.currentTimeMillis());
      return true;
    });
    check(scheduleWinnerId(dao) == 4001 && "ENDED".equals(schedulePhase(dao)),
        "schedule winner_character_id immutable after ENDED");
    check(countWinners(dao) == 1, "strictly 1 WINNER in season");

    check(Integer.valueOf(0).equals(send(dao, 4001, "F4001", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "champion reward claim succeeds");
    check(walletTotal(dao, 4001) == 20200L, "champion receives 20000 gold + 200 dia");
    check(Integer.valueOf(0).equals(send(dao, 4005, "F4005", PvpMatchService.OP_TOURN_PART_REWARD).get("Result")),
        "late prelim participant claims participation reward only");
    check(walletTotal(dao, 4005) == 5050L, "late prelim participant does not receive champion reward");
  }

  private static void testInFlightPrelimBlocksCrowningUnderRegistrationPhase(P12WaveStateDao dao)
      throws Exception {
    long now = System.currentTimeMillis();
    PvpMatchService.configureTournamentSchedule(dao, 1, "REGISTRATION", now - 60_000L, now + 300_000L, 2);
    for (int id = 5001; id <= 5008; id++) {
      check(Integer.valueOf(0).equals(send(dao, id, "R" + id, PvpMatchService.OP_APPLY_TOURN).get("Result")),
          "inflight apply " + id);
    }
    playPrelimPairSimple(dao, 5001, "R5001", 5002, "R5002");
    playPrelimPairSimple(dao, 5001, "R5001", 5002, "R5002");
    playPrelimPairSimple(dao, 5003, "R5003", 5004, "R5004");
    playPrelimPairSimple(dao, 5003, "R5003", 5004, "R5004");

    // 5005 与 5006 进入预选房（在途未结算），此时 5001 赢下首轮决赛不得提前加冕
    check(Integer.valueOf(0).equals(send(dao, 5005, "R5005", PvpMatchService.OP_JOIN_PRELIM).get("Result")),
        "5005 enter inflight prelim");
    Map<String, Object> match56 = send(dao, 5006, "R5006", PvpMatchService.OP_JOIN_PRELIM);
    check(Integer.valueOf(0).equals(match56.get("Result")), "5006 matched inflight prelim");
    int inflightRoom = ((Number) match56.get("RoomSerial")).intValue();
    check(inflightRoom > 0, "inflight prelim room created");

    playFinalsPair(dao, 5001, "R5001", 5003, "R5003");
    check("QUALIFIED_FINALS".equals(entryState(dao, 5001)),
        "5001 not crowned while prelim room is PLAYING");
    check(entryFinalsRound(dao, 5001) == 2, "5001 moved to round 2 waiting for inflight prelims");
    check(countWinners(dao) == 0 && !"ENDED".equals(schedulePhase(dao)),
        "season not ended while prelim room is PLAYING");

    PvpMatchService.settleMatch(dao, inflightRoom, 5005, 5006, false);
    playPrelimPairSimple(dao, 5005, "R5005", 5006, "R5006");
    playPrelimPairSimple(dao, 5007, "R5007", 5008, "R5008");
    playPrelimPairSimple(dao, 5007, "R5007", 5008, "R5008");
    playFinalsPair(dao, 5005, "R5005", 5007, "R5007");
    playFinalsPair(dao, 5001, "R5001", 5005, "R5005");
    check("WINNER".equals(entryState(dao, 5001)), "5001 crowned after all inflight prelims finish");
    check("ENDED".equals(schedulePhase(dao)) && countWinners(dao) == 1, "single champion crowned");
  }

  private static void playPrelimPairSimple(
      P12WaveStateDao dao, int winId, String winName, int loseId, String loseName) {
    Map<String, Object> j1 = send(dao, winId, winName, PvpMatchService.OP_JOIN_PRELIM);
    check(Integer.valueOf(0).equals(j1.get("Result")), winName + " prelim join");
    Map<String, Object> j2 = send(dao, loseId, loseName, PvpMatchService.OP_JOIN_PRELIM);
    check(Integer.valueOf(0).equals(j2.get("Result")), loseName + " prelim join");
    int roomSerial = ((Number) j2.get("RoomSerial")).intValue();
    check(roomSerial > 0, "prelim room matched for " + winName + " vs " + loseName);
    PvpMatchService.settleMatch(dao, roomSerial, winId, loseId, false);
  }

  private static void playFinalsPair(
      P12WaveStateDao dao, int winId, String winName, int loseId, String loseName) {
    Map<String, Object> j1 = send(dao, winId, winName, PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(j1.get("Result")), winName + " join finals room");
    int roomSerial = ((Number) j1.get("RoomSerial")).intValue();
    check(roomSerial > 0, "finals room created for " + winName);
    Map<String, Object> j2 = send(dao, loseId, loseName, PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(Integer.valueOf(0).equals(j2.get("Result")), loseName + " join finals room");
    check(Integer.valueOf(roomSerial).equals(j2.get("RoomSerial")), "same finals room");
    PvpMatchService.settleMatch(dao, roomSerial, winId, loseId, false);
  }

  private static Map<String, Object> send(P12WaveStateDao dao, int id, String name, int op) {
    return sendBody(dao, id, name, op, new byte[0]);
  }

  private static Map<String, Object> sendBody(
      P12WaveStateDao dao, int id, String name, int op, byte[] body) {
    Session session = new Session("tourn-" + id, null, null);
    session.characterId(id);
    session.account(name);
    Map<String, Object> out = new LinkedHashMap<>();
    PvpMatchService.handlePacket(dao, id, session, new Packet(op, body), out);
    return out;
  }

  private static void verifyReplyEncodes(int c2sOp, Map<String, Object> overrides) {
    var route = P12BinaryWireCodec.route(c2sOp);
    check(route != null && route.emitsReply(), "route exists for op " + c2sOp);
    Packet pkt = P12BinaryWireCodec.encodeReply(route, overrides);
    check(pkt != null && pkt.bodyLength() > 0, "encoded reply non-empty for op " + c2sOp);
  }

  private static Map<String, Object> verifyFinalsRoomReplyDecodes(Map<String, Object> overrides) {
    var route = P12BinaryWireCodec.route(PvpMatchService.OP_JOIN_FINALS_ROOM);
    check(route != null && route.emitsReply(), "route exists for OP_JOIN_FINALS_ROOM");
    Packet pkt = P12BinaryWireCodec.encodeReply(route, overrides);
    check(pkt != null && pkt.bodyLength() > 0, "encoded OP_JOIN_FINALS_ROOM reply non-empty");
    Map<String, Object> decoded = PvpMatchService.decodeRoomReply(route, pkt.body());
    check(decoded != null, "decodeRoomReply succeeded for OP_JOIN_FINALS_ROOM");
    return decoded;
  }

  private static void verifyS2cEncodes(int s2cOp, Map<String, Object> overrides) {
    Packet pkt = P12BinaryWireCodec.encodeS2c(s2cOp, overrides);
    check(pkt != null && pkt.bodyLength() > 0, "encoded s2c non-empty for op " + s2cOp);
  }

  private static int arraySize(Object value) {
    return value instanceof ContainerPayload payload ? payload.arrayItems().size() : -1;
  }

  private static int mapSize(Object value) {
    return value instanceof ContainerPayload payload ? payload.mapEntries().size() : -1;
  }

  private static String entryState(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM pvp_tournament_entry WHERE season_id=1 AND character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static String roomState(P12WaveStateDao dao, int roomSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM pvp_room WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static int countMatchHistory(P12WaveStateDao dao, int roomSerial) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?")) {
      ps.setInt(1, roomSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int entryRoomSerial(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT room_serial FROM pvp_tournament_entry WHERE season_id=1 AND character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static String matchState(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT state FROM pvp_tournament_match WHERE season_id=1 ORDER BY match_id DESC LIMIT 1");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static int matchRoomSerial(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT room_serial FROM pvp_tournament_match WHERE season_id=1 ORDER BY match_id DESC LIMIT 1");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static int entryFinalsRound(P12WaveStateDao dao, int characterId) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT finals_round FROM pvp_tournament_entry WHERE season_id=1 AND character_id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static String schedulePhase(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT phase FROM pvp_tournament_schedule WHERE season_id=1");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static int scheduleWinnerId(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT winner_character_id FROM pvp_tournament_schedule WHERE season_id=1");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static int countWinners(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM pvp_tournament_entry WHERE season_id=1 AND state='WINNER'");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static int countTournamentMatches(P12WaveStateDao dao) throws Exception {
    try (Connection conn = dao.database().open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT COUNT(*) FROM pvp_tournament_match WHERE season_id=1");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : -1;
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

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("Check failed: " + msg);
    }
  }
}
