/* 【模块职责】持有普通幸运活动的持久状态、原有抽取公式与榜单。
 * 【上下游】ContractAndLuckyService 的现有公开入口；使用同一 SQLite WriteTxn 并返回真实回执。
 * 【不变量】状态初建、计数、分数、时间与回执一起提交；抽取原数值和榜单顺序不变。
 * 【修改指南】验证忽略/重写写入、中断重试及普通确定性序列；仅自有虚构游戏夹具。
 */
package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import static org.jfzr.feature.ContractAndLuckyService.ActionResult;
import static org.jfzr.feature.ContractAndLuckyService.LuckyRankRow;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_RANK_INFO;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_LANTERN_RANK;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_DRAW;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_FIX_AFFIX;
import static org.jfzr.feature.ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX;
import static org.jfzr.feature.ContractAndLuckyService.ensureSchema;
import static org.jfzr.feature.ContractAndLuckyService.exec;
import static org.jfzr.feature.ContractAndLuckyService.requireWrite;
import static org.jfzr.feature.ContractAndLuckyService.tableExists;

final class LuckyStateStore {
  private LuckyStateStore() {}

  private record State(int number, int score, int drawCount, int lanternScore, int lanternDraws,
      int affixFixed, int affixSeed, int eventActive, long updatedAt) {
    State withNumber(int next, long now) {
      return new State(next, score, drawCount, lanternScore, lanternDraws,
          affixFixed, affixSeed, eventActive, now);
    }

    State withDraw(boolean lantern, int gain, long now) {
      if (lantern) {
        return new State(number, score, drawCount, lanternScore + gain, lanternDraws + 1,
            affixFixed, affixSeed, eventActive, now);
      }
      return new State(number, score + gain, drawCount + 1, lanternScore, lanternDraws,
          affixFixed, affixSeed, eventActive, now);
    }

    State withAffix(int fixed, int seed, long now) {
      return new State(number, score, drawCount, lanternScore, lanternDraws, fixed, seed, eventActive, now);
    }

    State withEventEnded(long now) {
      return new State(number, score, drawCount, lanternScore, lanternDraws, affixFixed, affixSeed, 0, now);
    }
  }

  static ActionResult apply(Database db, long characterId, int opcode, int argument, long now)
      throws SQLException {
    if (opcode == OP_LUCKY_RANK_INFO || opcode == OP_LUCKY_LANTERN_RANK) {
      var board = leaderboard(db, opcode == OP_LUCKY_LANTERN_RANK, 20);
      return new ActionResult(true, "rank", Map.of("Rows", board, "Count", board.size()));
    }
    try (var connection = db.open();
        var tx = new WriteTxn(connection)) {
      ensureSchema(connection);
      exec(connection, "INSERT OR IGNORE INTO e2_lucky_state(character_id,updated_at) VALUES(?,?)",
          characterId, now);
      var before = readState(connection, characterId);
      var fields = applyChange(connection, characterId, before, opcode, argument, now);
      tx.commit();
      return new ActionResult(true, "ok", fields);
    }
  }

  private static State readState(Connection db, long characterId) throws SQLException {
    try (var query = db.prepareStatement("""
        SELECT lucky_number,score,draw_count,lantern_score,lantern_draws,affix_fixed,
               affix_seed,event_active,updated_at
        FROM e2_lucky_state WHERE character_id=?
        """)) {
      query.setLong(1, characterId);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Lucky activity state not saved");
        }
        return new State(rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getInt(4),
            rows.getInt(5), rows.getInt(6), rows.getInt(7), rows.getInt(8), rows.getLong(9));
      }
    }
  }

  private static void verify(Connection db, long characterId, State expected) throws SQLException {
    if (!expected.equals(readState(db, characterId))) {
      throw new SQLException("Lucky activity state was not saved exactly");
    }
  }

  private static Map<String, Object> applyChange(Connection db, long characterId, State before,
      int opcode, int argument, long now) throws SQLException {
    return switch (opcode) {
      case OP_LUCKY_CHANGE_NUMBER -> changeNumber(db, characterId, before, argument, now);
      case OP_LUCKY_DRAW, OP_LUCKY_DRAW_LANTERN -> draw(db, characterId, before, opcode, now);
      case OP_LUCKY_FIX_AFFIX, OP_LUCKY_REROLL_AFFIX -> affix(db, characterId, before, opcode, argument, now);
      default -> endEvent(db, characterId, before, now);
    };
  }

  private static Map<String, Object> changeNumber(Connection db, long characterId, State before,
      int argument, long now) throws SQLException {
    int number = Math.clamp(argument, 1, 99);
    requireWrite(db, "persist lucky number",
        "UPDATE e2_lucky_state SET lucky_number=?,updated_at=? WHERE character_id=?", number, now, characterId);
    verify(db, characterId, before.withNumber(number, now));
    var result = new LinkedHashMap<String, Object>();
    result.put("Number", number);
    return result;
  }

  private static Map<String, Object> draw(Connection db, long characterId, State before,
      int opcode, long now) throws SQLException {
    boolean lantern = opcode == OP_LUCKY_DRAW_LANTERN;
    int seed = before.drawCount() + before.lanternDraws();
    int gain = 10 + deterministicRoll(characterId, seed, opcode) % 90;
    String sql = lantern
        ? "UPDATE e2_lucky_state SET lantern_draws=lantern_draws+1,lantern_score=lantern_score+?,"
            + "updated_at=? WHERE character_id=?"
        : "UPDATE e2_lucky_state SET draw_count=draw_count+1,score=score+?,updated_at=? WHERE character_id=?";
    requireWrite(db, "persist lucky draw", sql, gain, now, characterId);
    var expected = before.withDraw(lantern, gain, now);
    verify(db, characterId, expected);
    var result = new LinkedHashMap<String, Object>();
    result.put("Gain", gain);
    result.put("Score", lantern ? expected.lanternScore() : expected.score());
    return result;
  }

  private static Map<String, Object> affix(Connection db, long characterId, State before, int opcode,
      int argument, long now) throws SQLException {
    int fixed = opcode == OP_LUCKY_FIX_AFFIX ? 1 : 0;
    int seed = opcode == OP_LUCKY_REROLL_AFFIX ? deterministicRoll(characterId, argument, opcode) : argument;
    requireWrite(db, "persist lucky affix",
        "UPDATE e2_lucky_state SET affix_fixed=?,affix_seed=?,updated_at=? WHERE character_id=?",
        fixed, seed, now, characterId);
    verify(db, characterId, before.withAffix(fixed, seed, now));
    var result = new LinkedHashMap<String, Object>();
    result.put("IsFixed", fixed == 1);
    result.put("AffixSeed", seed);
    return result;
  }

  private static Map<String, Object> endEvent(Connection db, long characterId, State before, long now)
      throws SQLException {
    requireWrite(db, "persist lucky event close",
        "UPDATE e2_lucky_state SET event_active=0,updated_at=? WHERE character_id=?", now, characterId);
    verify(db, characterId, before.withEventEnded(now));
    var result = new LinkedHashMap<String, Object>();
    result.put("EventActive", false);
    return result;
  }

  static List<LuckyRankRow> leaderboard(Database db, boolean lantern, int limit) throws SQLException {
    try (var connection = db.open()) {
      if (limit <= 0 || !tableExists(connection, "e2_lucky_state")) {
        return List.of();
      }
      String scoreColumn = lantern ? "lantern_score" : "score";
      String drawColumn = lantern ? "lantern_draws" : "draw_count";
      String sql = "SELECT character_id," + scoreColumn + "," + drawColumn + ",lucky_number FROM e2_lucky_state"
          + " WHERE " + drawColumn + ">0 ORDER BY " + scoreColumn
          + " DESC, updated_at ASC, character_id ASC LIMIT ?";
      try (var query = connection.prepareStatement(sql)) {
        query.setInt(1, limit);
        return rankedRows(query);
      }
    }
  }

  private static List<LuckyRankRow> rankedRows(PreparedStatement query) throws SQLException {
    var result = new ArrayList<LuckyRankRow>();
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        result.add(new LuckyRankRow(result.size() + 1, rows.getLong(1),
            rows.getInt(2), rows.getInt(3), rows.getInt(4)));
      }
    }
    return List.copyOf(result);
  }

  private static int deterministicRoll(long characterId, int seed, int opcode) {
    try {
      byte[] input = (characterId + ":" + seed + ":" + opcode).getBytes(StandardCharsets.UTF_8);
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(input);
      return ((digest[0] & 0x7F) << 24) | ((digest[1] & 0xFF) << 16) |
          ((digest[2] & 0xFF) << 8) | (digest[3] & 0xFF);
    } catch (NoSuchAlgorithmException unreachable) {
      throw new IllegalStateException("SHA-256 unavailable", unreachable);
    }
  }
}
