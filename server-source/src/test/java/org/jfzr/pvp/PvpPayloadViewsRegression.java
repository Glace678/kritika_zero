/* 【模块职责】验证 OP_RANK_LIST、OP_SCORE_BOARD、OP_MVP 与 OP_REVIVE 的真实线协议载荷与只读不变量。
 * 【上游入口与下游输出】经 P12WaveRouter 派发真实 C2S 包并逐字节解码 S2C 回包，隔离临时 SQLite 库执行。
 * 【线程模型与不变量】冷库查询不建表不建行；非 PLAYING 禁止复活；OP_ADD_SCORE/OP_WIN_SUBSTAGE 保持防伪造拦截。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 PvpMatchViews 或 PvpPacketHandler 载荷布局后运行本回归。
 */
package org.jfzr.pvp;

import java.nio.charset.StandardCharsets;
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
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class PvpPayloadViewsRegression {
  private static final byte[] EMPTY = new byte[0];

  private record DecodedRankItem(
      long rank, long oid, String name, long grade, long rating,
      long wins, long losses, long draws, long streak) {}

  private record DecodedRankList(
      long result, List<DecodedRankItem> topRankList, List<DecodedRankItem> myRankList,
      long listCount, Map<Long, long[]> recordInfos, long gradeNumber,
      long battlePoint, long battlePointOnline, long updatedAt) {}

  private record DecodedScorePlayer(
      long oid, String name, long team, long slot, long kills, long deaths, long score, long damage) {}

  private PvpPayloadViewsRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-payload-views-");
    try {
      testColdDbReadOnlyPayloads(dir.resolve("cold.db"));
      testScoreBoardReviveAndMvpLifecycle(dir.resolve("lifecycle.db"));
      testRankListPaginationAndMyRank(dir.resolve("ranklist.db"));
      System.out.println("PASS: PvpPayloadViewsRegression (all 3 suites passed)");
    } finally {
      Files.deleteIfExists(dir.resolve("cold.db"));
      Files.deleteIfExists(dir.resolve("lifecycle.db"));
      Files.deleteIfExists(dir.resolve("ranklist.db"));
      Files.deleteIfExists(dir);
    }
  }

  private static void testColdDbReadOnlyPayloads(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      Session cold = session(6001, "ColdUser");
      DecodedRankList rank = decodeRankList(dispatchReply(db, cold, PvpMatchService.OP_RANK_LIST, EMPTY));
      check(rank.result() == 0L, "cold OP_RANK_LIST Result=0");
      check(rank.topRankList().isEmpty() && rank.myRankList().isEmpty(), "cold rank lists empty");
      check(rank.listCount() == 0L && rank.recordInfos().isEmpty(), "cold listCount and records empty");
      check(rank.gradeNumber() == 0L && rank.battlePoint() == 0L && rank.updatedAt() == 0L,
          "cold rank scalars zero");

      List<DecodedScorePlayer> players =
          decodeScoreBoard(dispatchReply(db, cold, PvpMatchService.OP_SCORE_BOARD, EMPTY));
      check(players.isEmpty(), "cold ScoreBoard Players empty");

      Map<String, Object> mvp = dispatchAndDecodeScalar(db, cold, PvpMatchService.OP_MVP, EMPTY);
      check(asLong(mvp, "Result") == 1L && "".equals(mvp.get("MvpId"))
          && asLong(mvp, "DeltaPoint") == 0L && Boolean.FALSE.equals(mvp.get("IsRankedGame")),
          "cold OP_MVP rejected with empty payload: " + mvp);

      Map<String, Object> revive = dispatchAndDecodeScalar(db, cold, PvpMatchService.OP_REVIVE, EMPTY);
      check(asLong(revive, "Result") == 1L && "".equals(revive.get("RevivePlayerId"))
          && asLong(revive, "RevivePositionIndex") == 0L,
          "cold OP_REVIVE rejected: " + revive);

      check(countTables(db, "pvp_%") == 0, "cold read-only queries must not create pvp tables");
    } finally {
      close(db);
    }
  }

  private static void testScoreBoardReviveAndMvpLifecycle(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, class_id INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character(id, class_id) VALUES(7001, 14), (7002, 22), (7003, 9)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session p1 = session(7001, "AlphaHero");
      Session p2 = session(7002, "BetaRival");
      Session outsider = session(7003, "Outsider");

      // 1) WAITING custom room: ScoreBoard shows members, Revive rejected, MVP rejected
      int customRoom = PvpMatchService.createRoom(
          dao, 7001, "AlphaHero", "Spar", "1V1", "Arena01", 2, 3, false);
      check(customRoom > 0 && PvpMatchService.joinRoom(dao, customRoom, 7002, "BetaRival", 2),
          "custom room members joined");

      List<DecodedScorePlayer> waitBoard =
          decodeScoreBoard(dispatchReply(db, p1, PvpMatchService.OP_SCORE_BOARD, EMPTY));
      check(waitBoard.size() == 2, "waiting room ScoreBoard has 2 players");
      check(waitBoard.get(0).oid() == 7001L && "AlphaHero".equals(waitBoard.get(0).name())
          && waitBoard.get(0).team() == 1L && waitBoard.get(0).slot() == 0L,
          "slot 0 matches AlphaHero: " + waitBoard.get(0));
      check(waitBoard.get(1).oid() == 7002L && "BetaRival".equals(waitBoard.get(1).name())
          && waitBoard.get(1).team() == 2L && waitBoard.get(1).slot() == 1L,
          "slot 1 matches BetaRival: " + waitBoard.get(1));

      Map<String, Object> waitRevive = dispatchAndDecodeScalar(db, p1, PvpMatchService.OP_REVIVE, EMPTY);
      check(asLong(waitRevive, "Result") == 1L, "WAITING room must reject OP_REVIVE");

      // 2) PLAYING custom room: Revive allowed with real name & slot_index; forgery still blocked
      dispatchNoReply(db, p2, PvpMatchService.OP_READY, EMPTY);
      Map<String, Object> startRes = dispatchAndDecodeScalar(db, p1, PvpMatchService.OP_START_PVP, EMPTY);
      check(asLong(startRes, "Result") == 0L, "custom room started");

      Map<String, Object> p2Revive = dispatchAndDecodeScalar(db, p2, PvpMatchService.OP_REVIVE, EMPTY);
      check(asLong(p2Revive, "Result") == 0L
          && "BetaRival".equals(p2Revive.get("RevivePlayerId"))
          && asLong(p2Revive, "RevivePositionIndex") == 1L,
          "PLAYING room OP_REVIVE returns real player & slot: " + p2Revive);

      Map<String, Object> outsiderRevive =
          dispatchAndDecodeScalar(db, outsider, PvpMatchService.OP_REVIVE, EMPTY);
      check(asLong(outsiderRevive, "Result") == 1L, "outsider OP_REVIVE rejected");

      Map<String, Object> addScore = new LinkedHashMap<>();
      PvpMatchService.handlePacket(dao, 7001, p1, new Packet(PvpMatchService.OP_ADD_SCORE, EMPTY), addScore);
      Map<String, Object> winSub = new LinkedHashMap<>();
      PvpMatchService.handlePacket(dao, 7001, p1, new Packet(PvpMatchService.OP_WIN_SUBSTAGE, EMPTY), winSub);
      check(Integer.valueOf(1).equals(addScore.get("Result"))
          && Integer.valueOf(1).equals(winSub.get("Result")),
          "OP_ADD_SCORE and OP_WIN_SUBSTAGE stay blocked");

      // 3) Settle custom room -> OP_MVP shows unranked winner with DeltaPoint=0, OP_REVIVE blocked again
      PvpMatchService.settleMatch(dao, customRoom, 7001, 7002, false);
      Map<String, Object> settledRevive = dispatchAndDecodeScalar(db, p1, PvpMatchService.OP_REVIVE, EMPTY);
      check(asLong(settledRevive, "Result") == 1L, "SETTLED room must reject OP_REVIVE");

      Map<String, Object> unrankedMvp = dispatchAndDecodeScalar(db, p2, PvpMatchService.OP_MVP, EMPTY);
      check(asLong(unrankedMvp, "Result") == 0L
          && "AlphaHero".equals(unrankedMvp.get("MvpId"))
          && asLong(unrankedMvp, "ClassId") == 14L
          && asLong(unrankedMvp, "DeltaPoint") == 0L
          && Boolean.FALSE.equals(unrankedMvp.get("IsRankedGame")),
          "unranked OP_MVP mismatch: " + unrankedMvp);

      // 4) Ranked match -> OP_MVP shows real DeltaPoint, WinCount, WinningStreak, IsRankedGame=true
      var q1 = PvpMatchService.enqueue(dao, 7001, "AlphaHero", "RANKED_1V1");
      var q2 = PvpMatchService.enqueue(dao, 7002, "BetaRival", "RANKED_1V1");
      check(!q1.matched() && q2.matched(), "ranked pair matched");
      var settled = PvpMatchService.settleMatch(dao, q2.roomSerial(), 7001, 7002, false);
      int expectedDelta = settled.winnerAfter() - settled.winnerBefore();
      check(expectedDelta > 0, "ranked settlement increased winner rating");

      Map<String, Object> rankedMvp = dispatchAndDecodeScalar(db, p2, PvpMatchService.OP_MVP, EMPTY);
      check(asLong(rankedMvp, "Result") == 0L
          && "AlphaHero".equals(rankedMvp.get("MvpId"))
          && asLong(rankedMvp, "ClassId") == 14L
          && asLong(rankedMvp, "WinningStreak") == 1L
          && asLong(rankedMvp, "WinCount") == 1L
          && asLong(rankedMvp, "DeltaPoint") == (long) expectedDelta
          && Boolean.TRUE.equals(rankedMvp.get("IsRankedGame")),
          "ranked OP_MVP mismatch: " + rankedMvp);

      // 5) Draw match must never produce negative u32 DeltaPoint
      var q3 = PvpMatchService.enqueue(dao, 7001, "AlphaHero", "RANKED_1V1");
      var q4 = PvpMatchService.enqueue(dao, 7002, "BetaRival", "RANKED_1V1");
      check(!q3.matched() && q4.matched(), "draw pair matched");
      PvpMatchService.settleMatch(dao, q4.roomSerial(), 7001, 7002, true);
      Map<String, Object> drawMvp = dispatchAndDecodeScalar(db, p1, PvpMatchService.OP_MVP, EMPTY);
      check(asLong(drawMvp, "Result") == 0L && asLong(drawMvp, "DeltaPoint") <= 1000L,
          "draw OP_MVP DeltaPoint must not wrap u32: " + drawMvp);
    } finally {
      close(db);
    }
  }

  private static void testRankListPaginationAndMyRank(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      try (Connection conn = db.open()) {
        PvpMatchService.ensureSchema(conn);
        String sql = "INSERT INTO pvp_player_rating("
            + "character_id,player_name,rating,wins,losses,draws,streak,tier,updated_at) "
            + "VALUES(?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
          seedRow(ps, 8001, "MasterOne", 2250, 20, 2, 1, 5, "MASTER", 1700000100L);
          seedRow(ps, 8002, "DiamondTwo", 2050, 15, 5, 0, 2, "DIAMOND", 1700000200L);
          seedRow(ps, 8003, "GoldThree", 1750, 10, 6, 1, 1, "GOLD", 1700000300L);
          seedRow(ps, 8004, "SilverFour", 1520, 4, 4, 0, 0, "SILVER", 1700000400L);
          seedRow(ps, 8005, "BronzeFive", 1310, 2, 8, 0, 0, "BRONZE", 1700000500L);
        }
      }

      Session bronze = session(8005, "BronzeFive");
      byte[] page1Body = new PacketWriter().u32(1).u32(2).toByteArray();
      DecodedRankList page1 = decodeRankList(dispatchReply(db, bronze, PvpMatchService.OP_RANK_LIST, page1Body));
      check(page1.result() == 0L && page1.listCount() == 2L && page1.topRankList().size() == 2,
          "page 1 has 2 top entries: " + page1);
      check(page1.topRankList().get(0).rank() == 1L && "MasterOne".equals(page1.topRankList().get(0).name())
          && page1.topRankList().get(1).rank() == 2L && "DiamondTwo".equals(page1.topRankList().get(1).name()),
          "page 1 ordering mismatch: " + page1.topRankList());
      check(page1.myRankList().size() == 1 && page1.myRankList().get(0).rank() == 5L
          && page1.myRankList().get(0).rating() == 1310L,
          "MyRankList reports global rank 5 even on page 1: " + page1.myRankList());
      check(page1.recordInfos().containsKey(0L)
          && page1.recordInfos().get(0L)[0] == 2L && page1.recordInfos().get(0L)[1] == 8L,
          "PvpRecordInfos reports 2W/8L");
      check(page1.battlePoint() == 1310L && page1.battlePointOnline() == 1310L
          && page1.gradeNumber() == 2L && page1.updatedAt() == 1700000500L,
          "scalars and PvpRankUpdataTime match DB");

      byte[] page2Body = new PacketWriter().u32(2).u32(2).toByteArray();
      DecodedRankList page2 = decodeRankList(dispatchReply(db, bronze, PvpMatchService.OP_RANK_LIST, page2Body));
      check(page2.topRankList().size() == 2
          && page2.topRankList().get(0).rank() == 3L && "GoldThree".equals(page2.topRankList().get(0).name())
          && page2.topRankList().get(1).rank() == 4L && "SilverFour".equals(page2.topRankList().get(1).name()),
          "page 2 offset and rank mismatch: " + page2.topRankList());

      // Unranked player query remains strictly read-only
      Session unranked = session(8999, "UnrankedGuest");
      DecodedRankList guestView = decodeRankList(dispatchReply(db, unranked, PvpMatchService.OP_RANK_LIST, EMPTY));
      check(guestView.topRankList().size() == 5 && guestView.myRankList().isEmpty()
          && guestView.recordInfos().isEmpty() && guestView.battlePoint() == 0L && guestView.gradeNumber() == 0L,
          "unranked guest gets full top list and empty personal stats");
      check(countRatingRow(db, 8999) == 0, "OP_RANK_LIST must never create a row for unranked player");
    } finally {
      close(db);
    }
  }

  private static void seedRow(
      PreparedStatement ps, int id, String name, int rating, int wins, int losses,
      int draws, int streak, String tier, long updatedAt) throws Exception {
    ps.setInt(1, id);
    ps.setString(2, name);
    ps.setInt(3, rating);
    ps.setInt(4, wins);
    ps.setInt(5, losses);
    ps.setInt(6, draws);
    ps.setInt(7, streak);
    ps.setString(8, tier);
    ps.setLong(9, updatedAt);
    ps.executeUpdate();
  }

  private static Session session(int id, String account) {
    Session s = new Session("payload-" + id, null, null);
    s.characterId(id);
    s.playerSerial(id + 50000);
    s.account(account);
    return s;
  }

  private static Packet dispatchReply(Database db, Session session, int opcode, byte[] body) {
    var replies = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "unhandled opcode 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    check(replies.size() == 1, "expected 1 reply for 0x" + Integer.toHexString(opcode));
    return replies.getFirst();
  }

  private static void dispatchNoReply(Database db, Session session, int opcode, byte[] body) {
    var replies = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "unhandled opcode 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
  }

  private static Map<String, Object> dispatchAndDecodeScalar(
      Database db, Session session, int opcode, byte[] body) {
    Packet reply = dispatchReply(db, session, opcode, body);
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), reply.body());
  }

  private static DecodedRankList decodeRankList(Packet reply) {
    check(reply.opcode() == 0x180A, "expected PvpRankListResult 0x180A");
    PacketReader reader = new PacketReader(reply.body());
    long result = reader.u32();
    List<DecodedRankItem> top = readRankArray(reader, 21731);
    List<DecodedRankItem> my = readRankArray(reader, 15353);
    long listCount = reader.u32();
    Map<Long, long[]> records = readRecordMap(reader, 53545);
    check(reader.u16() == 22172 && reader.u16() == 21432, "PvpGradeInfo struct header");
    long grade = reader.u32();
    long bp = reader.u32();
    long bpOnline = reader.u32();
    check(reader.u16() == 18285 && reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "PvpRankUpdataTime header");
    long updatedAt = reader.u64();
    check(reader.remaining() == 0, "unread bytes in PvpRankListResult: " + reader.remaining());
    return new DecodedRankList(result, top, my, listCount, records, grade, bp, bpOnline, updatedAt);
  }

  private static List<DecodedRankItem> readRankArray(PacketReader reader, int expectedTag) {
    check(reader.u16() == expectedTag && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "rank array header mismatch");
    int count = (int) reader.u32();
    List<DecodedRankItem> items = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i)
          && reader.u16() == PvpMatchService.PVP_RANK_INFO_TYPE16, "rank item header " + i);
      items.add(new DecodedRankItem(
          reader.u32(), reader.u64(), readWideString(reader),
          reader.u32(), reader.u32(), reader.u32(), reader.u32(), reader.u32(), reader.u32()));
    }
    return items;
  }

  private static Map<Long, long[]> readRecordMap(PacketReader reader, int expectedTag) {
    check(reader.u16() == expectedTag && reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG,
        "record map header mismatch");
    int count = (int) reader.u32();
    Map<Long, long[]> map = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      long key = reader.u32();
      check(reader.u16() == P12BinaryWireCodec.mapValueTag16(i)
          && reader.u16() == PvpMatchService.PVP_RECORD_INFO_TYPE16, "record value header " + i);
      map.put(key, new long[] {reader.u32(), reader.u32()});
    }
    return map;
  }

  private static List<DecodedScorePlayer> decodeScoreBoard(Packet reply) {
    check(reply.opcode() == 0xA2F9, "expected ScoreBoard 0xA2F9");
    PacketReader reader = new PacketReader(reply.body());
    check(reader.u16() == 5364 && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG,
        "ScoreBoard Players array header mismatch");
    int count = (int) reader.u32();
    List<DecodedScorePlayer> players = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i)
          && reader.u16() == PvpMatchService.SCORE_BOARD_PLAYER_TYPE16, "player item header " + i);
      players.add(new DecodedScorePlayer(
          reader.u64(), readWideString(reader),
          reader.u32(), reader.u32(), reader.u32(), reader.u32(), reader.u32(), reader.u64()));
    }
    check(reader.remaining() == 0, "unread bytes in ScoreBoard: " + reader.remaining());
    return players;
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    check(codeUnits >= 1 && codeUnits * 2 <= reader.remaining(), "invalid wide string length");
    byte[] raw = reader.bytes(codeUnits * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "unterminated wide string");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static int countTables(Database db, String pattern) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name LIKE ?")) {
      ps.setString(1, pattern);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static int countRatingRow(Database db, int id) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM pvp_player_rating WHERE character_id=?")) {
      ps.setInt(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : -1;
      }
    }
  }

  private static long asLong(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static void close(Database db) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    db.close();
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
