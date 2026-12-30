/* 【模块职责】验证正式 PvP 排位结算、持久化、老库视图读取与 OP_RANK_LIST u32 编码的非负积分钳制。
 * 【上游入口与下游输出】直接调用 PvpMatchService、PvpMatchViews 与 P12WaveRouter，使用临时 SQLite 库验证。
 * 【线程模型与不变量】单线程隔离临时库执行；败者积分收敛于 0 且不回绕为 u32 极大值，未参赛角色仍返回 grade=0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更排位下限或榜单回包逻辑后运行本回归与 LobbyCheck、RatingCheck。
 */
package org.jfzr.pvp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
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
import org.jfzr.session.Session;

public final class PvpRatingClampRegression {
  private static final byte[] EMPTY = new byte[0];

  private PvpRatingClampRegression() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static Session sessionFor(int id) {
    Session session = new Session("clamp-" + id, null, null);
    session.characterId(id);
    session.playerSerial(id + 60000);
    session.account("Clamp" + id);
    return session;
  }

  private static Map<String, Object> sendOp(Database db, Session session, int opcode) {
    var replies = new ArrayList<Packet>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, EMPTY), replies::add),
        "unhandled opcode: " + opcode);
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(opcode);
    check(replies.size() == 1, "expected single reply for opcode: " + opcode);
    if (opcode == PvpMatchService.OP_RANK_LIST) {
      return decodePvpRankList(route, replies.getFirst().body());
    }
    return P12BinaryWireCodec.decodeReply(route, replies.getFirst().body());
  }

  private static Map<String, Object> decodePvpRankList(
      P12BinaryWireCodec.RouteSchema route, byte[] body) {
    PacketReader reader = new PacketReader(body);
    Map<String, Object> decoded = new LinkedHashMap<>();
    for (var field : route.fields()) {
      Object val = switch (field.type()) {
        case "i32", "u32" -> reader.u32();
        case "struct_hdr" -> {
          check(reader.u16() == field.tag16() && reader.u16() == field.type16(), "struct hdr");
          yield field.tag16() + ":" + field.type16();
        }
        case "date_time" -> {
          check(reader.u16() == field.tag16()
              && reader.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG, "date_time hdr");
          yield reader.u64();
        }
        case "array" -> readPvpRankArray(reader, field);
        case "map" -> readPvpRecordMap(reader, field);
        default -> throw new IllegalArgumentException("Unexpected field: " + field.type());
      };
      decoded.put(field.name(), val);
    }
    check(reader.remaining() == 0, "unread bytes in 0x180A: " + reader.remaining());
    return decoded;
  }

  private static int readPvpRankArray(PacketReader reader, P12BinaryWireCodec.FieldSpec field) {
    check(reader.u16() == field.tag16()
        && reader.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "array hdr");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      check(reader.u16() == P12BinaryWireCodec.itemTag16(i), "item tag");
      check(reader.u16() == RankingWireEncoder.PVP_RANK_TYPE16, "item type16");
      reader.u32();
      reader.u64();
      int units = reader.u16();
      reader.bytes(units * 2);
      reader.u32();
      reader.u32();
      reader.u32();
      reader.u32();
      reader.u32();
      reader.u32();
    }
    return count;
  }

  private static int readPvpRecordMap(PacketReader reader, P12BinaryWireCodec.FieldSpec field) {
    check(reader.u16() == field.tag16()
        && reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "map hdr");
    int count = (int) reader.u32();
    for (int i = 0; i < count; i++) {
      reader.u32();
      check(reader.u16() == P12BinaryWireCodec.mapValueTag16(i), "val tag");
      check(reader.u16() == RankingWireEncoder.PVP_RECORD_VALUE_TYPE16, "val type16");
      reader.u32();
      reader.u32();
    }
    return count;
  }

  private static int readDbRating(Database db, int characterId) throws SQLException {
    String sql = "SELECT rating FROM pvp_player_rating WHERE character_id=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "missing pvp_player_rating row for " + characterId);
        return rs.getInt(1);
      }
    }
  }

  private static String readDbTier(Database db, int characterId) throws SQLException {
    String sql = "SELECT tier FROM pvp_player_rating WHERE character_id=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "missing tier row for " + characterId);
        return rs.getString(1);
      }
    }
  }

  private static void seedRating(Database db, int characterId, int rating, double deviation)
      throws SQLException {
    String sql = "UPDATE pvp_player_rating SET rating=?, deviation=?, tier=? WHERE character_id=?";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, rating);
      ps.setDouble(2, deviation);
      ps.setString(3, PvpMatchService.tierForRating(rating));
      ps.setInt(4, characterId);
      check(ps.executeUpdate() == 1, "failed to seed rating for " + characterId);
    }
  }

  private static int matchAndStart(P12WaveStateDao dao, int p1, int p2) {
    var q1 = PvpMatchService.enqueue(dao, p1, "P" + p1, "RANKED_1V1");
    check(!q1.matched(), "first enqueue should wait");
    var q2 = PvpMatchService.enqueue(dao, p2, "P" + p2, "RANKED_1V1");
    check(q2.matched() && q2.roomSerial() > 0, "second enqueue should match");
    return q2.roomSerial();
  }

  private static void verifyConsecutiveLossesAndWireClamp(Path dir) throws Exception {
    Path dbPath = dir.resolve("clamp_live.sqlite");
    Database db = new Database(dbPath.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int winner = 3001;
      int loser = 3002;
      int firstRoom = matchAndStart(dao, winner, loser);
      PvpMatchService.settleMatch(dao, firstRoom, winner, loser, false);
      // 模拟低分段高不确定度连败（同分/下克上对手），确保 Glicko-2 原始分跌破 0
      seedRating(db, winner, 50, 60.0);
      seedRating(db, loser, 50, 350.0);
      var rawCheck = new org.jfzr.pvp.arena.PracticeRating(50.0, 350.0, 0.06)
          .period(List.of(new org.jfzr.pvp.arena.PracticeRating.Game(
              new org.jfzr.pvp.arena.PracticeRating(50.0, 60.0, 0.06),
              org.jfzr.pvp.arena.PracticeRating.Result.LOSS)));
      check(rawCheck.points() < 0.0, "Glicko-2 raw points should drop below 0: " + rawCheck.points());
      PvpMatchService.MatchSettlement last = null;
      for (int i = 0; i < 6; i++) {
        int room = matchAndStart(dao, winner, loser);
        last = PvpMatchService.settleMatch(dao, room, winner, loser, false);
        check(last.loserAfter() >= 0, "loserAfter became negative: " + last.loserAfter());
      }
      check(last != null && last.loserAfter() == 0, "loser should clamp at 0, got " + last);
      check("IRON".equals(last.loserTier()), "tier at 0 should be IRON, got " + last.loserTier());
      check(PvpMatchService.gradeForRating(0) == 1, "gradeForRating(0) must be 1");
      check(readDbRating(db, loser) == 0, "db rating must stay 0");
      check("IRON".equals(readDbTier(db, loser)), "db tier must be IRON");
      verifyForfeitDisconnectAndRecovery(db, dao, winner, loser);
      verifySchemaCheckConstraint(db, loser);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  private static void verifyForfeitDisconnectAndRecovery(
      Database db, P12WaveStateDao dao, int winner, int loser) throws Exception {
    // 认输与断线判负均不能跌破 0
    int forfeitRoom = matchAndStart(dao, winner, loser);
    check(forfeitRoom > 0, "forfeit room created");
    sendOp(db, sessionFor(loser), PvpMatchService.OP_GIVE_UP);
    check(readDbRating(db, loser) == 0, "forfeit must keep rating clamped at 0");

    int dcRoom = matchAndStart(dao, winner, loser);
    check(dcRoom > 0, "disconnect room created");
    PvpMatchService.onDisconnect(dao, loser);
    check(readDbRating(db, loser) == 0, "disconnect forfeit must keep rating clamped at 0");

    // 真实 OP_RANK_LIST 走 P12ValueFields 编码，验证 u32 不回绕
    Map<String, Object> decoded = sendOp(db, sessionFor(loser), PvpMatchService.OP_RANK_LIST);
    check(((Number) decoded.get("BattlePoint")).longValue() == 0L,
        "BattlePoint must be 0L, got " + decoded.get("BattlePoint"));
    check(((Number) decoded.get("BattlePointOnline")).longValue() == 0L,
        "BattlePointOnline must be 0L, got " + decoded.get("BattlePointOnline"));
    check(((Number) decoded.get("PvpGradeNumber")).longValue() == 1L,
        "PvpGradeNumber at 0 rating must be 1, got " + decoded.get("PvpGradeNumber"));

    // 归零后获胜应能正常脱离 0 分
    int winRoom = matchAndStart(dao, loser, winner);
    var recovery = PvpMatchService.settleMatch(dao, winRoom, loser, winner, false);
    check(recovery.winnerAfter() > 0, "winning from 0 must increase rating: " + recovery);
  }

  private static void verifySchemaCheckConstraint(Database db, int characterId) throws SQLException {
    boolean rejected = false;
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(
        "UPDATE pvp_player_rating SET rating=-1 WHERE character_id=?")) {
      ps.setInt(1, characterId);
      ps.executeUpdate();
    } catch (SQLException expected) {
      rejected = expected.getMessage() != null;
    }
    check(rejected, "CHECK (rating >= 0) constraint must reject negative rating updates");
  }

  private static void verifyLegacyNegativeDbFallback(Path dir) throws Exception {
    Path dbPath = dir.resolve("clamp_legacy.sqlite");
    Database db = new Database(dbPath.toString());
    try {
      // 模拟老库无 CHECK 约束并已存有负分记录
      String legacyDdl = "CREATE TABLE pvp_player_rating ("
          + "character_id INTEGER PRIMARY KEY, player_name TEXT NOT NULL DEFAULT '', "
          + "rating INTEGER NOT NULL DEFAULT 1500, deviation REAL NOT NULL DEFAULT 350.0, "
          + "volatility REAL NOT NULL DEFAULT 0.06, wins INTEGER NOT NULL DEFAULT 0, "
          + "losses INTEGER NOT NULL DEFAULT 0, draws INTEGER NOT NULL DEFAULT 0, "
          + "streak INTEGER NOT NULL DEFAULT 0, max_streak INTEGER NOT NULL DEFAULT 0, "
          + "season_id INTEGER NOT NULL DEFAULT 1, tier TEXT NOT NULL DEFAULT 'SILVER', "
          + "season_reward_claimed INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)";
      int legacyPlayer = 4001;
      int unrankedPlayer = 4002;
      try (Connection conn = db.open(); Statement stmt = conn.createStatement()) {
        stmt.execute(legacyDdl);
        stmt.execute("INSERT INTO pvp_player_rating("
            + "character_id,player_name,rating,losses,tier,updated_at) "
            + "VALUES(4001,'LegacyNeg',-120,15,'IRON',1)");
        PvpMatchService.ensureSchema(conn);
      }

      P12WaveStateDao dao = new P12WaveStateDao(db);
      PvpMatchViews.Summary negSummary = PvpMatchViews.summary(dao, legacyPlayer);
      check(negSummary.rating() == 0 && negSummary.grade() == 1,
          "legacy negative summary should clamp to rating=0, grade=1: " + negSummary);

      PvpMatchViews.Summary unrankedSummary = PvpMatchViews.summary(dao, unrankedPlayer);
      check(unrankedSummary.rating() == 0 && unrankedSummary.grade() == 0,
          "unranked player must remain rating=0, grade=0: " + unrankedSummary);

      List<PvpMatchService.PvpRankRow> board = PvpMatchViews.leaderboard(dao, 10);
      check(board.size() == 1 && board.getFirst().rating() == 0 && board.getFirst().gradeNumber() == 1,
          "leaderboard must clamp legacy negative rating to 0: " + board);

      Map<String, Object> negReply = sendOp(db, sessionFor(legacyPlayer), PvpMatchService.OP_RANK_LIST);
      check(((Number) negReply.get("BattlePoint")).longValue() == 0L,
          "legacy OP_RANK_LIST BattlePoint must be 0L, got " + negReply.get("BattlePoint"));
      check(((Number) negReply.get("BattlePointOnline")).longValue() == 0L,
          "legacy OP_RANK_LIST BattlePointOnline must be 0L, got " + negReply.get("BattlePointOnline"));
      check(((Number) negReply.get("PvpGradeNumber")).longValue() == 1L,
          "legacy OP_RANK_LIST PvpGradeNumber must be 1L, got " + negReply.get("PvpGradeNumber"));

      Map<String, Object> unrankedReply = sendOp(db, sessionFor(unrankedPlayer), PvpMatchService.OP_RANK_LIST);
      check(((Number) unrankedReply.get("BattlePoint")).longValue() == 0L
              && ((Number) unrankedReply.get("BattlePointOnline")).longValue() == 0L
              && ((Number) unrankedReply.get("PvpGradeNumber")).longValue() == 0L,
          "unranked OP_RANK_LIST must remain 0/0/0: " + unrankedReply);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-rating-clamp-");
    verifyConsecutiveLossesAndWireClamp(dir);
    verifyLegacyNegativeDbFallback(dir);
    System.out.println("PASS: PvpRatingClampRegression (clamp, wire u32, check constraint, legacy fallback)");
  }
}
