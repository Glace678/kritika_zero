// 【模块职责】在分级奖励同事务内执行角色经验累加与经验曲线升级判定。
// 【上游入口与下游输出】StageGradedRewardStore 委派；完整库复用 CharacterProgressionDao，最小库按 character_exp_curve 更新 game_character。
// 【线程模型与不变量】沿用外层 SQLite 写事务连接，不自行提交；返回供在线会话 ProgressionSync 推送的 Change。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改经验升级判定后运行 StageGradedRewardAtomicityRegression 与 LoopG12StageRankingEventRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.economy.TradeModels;

final class StageGradedRewardExp {
  private static final String GRADED_REWARD_SOURCE = "GRADED_REWARD";

  private StageGradedRewardExp() {}

  static CharacterProgressionDao.Change applyInTx(
      Connection conn, int characterId, String stageId, int tier, long expDelta)
      throws SQLException {
    String eventKey = "graded_reward:" + stageId + ":" + tier;
    return applyInTx(conn, characterId, eventKey, GRADED_REWARD_SOURCE, expDelta);
  }

  static CharacterProgressionDao.Change applyInTx(
      Connection conn, int characterId, String eventKey, String source, long expDelta)
      throws SQLException {
    if (expDelta <= 0L || !TradeModels.columnExists(conn, "game_character", "exp")) {
      return null;
    }
    if (hasFullProgressionSchema(conn)) {
      try {
        return CharacterProgressionDao.grant(conn, characterId, eventKey, expDelta, source);
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (Exception failure) {
        throw new SQLException("Failed to grant reward exp for " + source, failure);
      }
    }
    return applyMinimalInTx(conn, characterId, expDelta);
  }

  private static boolean hasFullProgressionSchema(Connection conn) throws SQLException {
    return TradeModels.columnExists(conn, "game_character", "level")
        && TradeModels.columnExists(conn, "game_character", "class_id")
        && TradeModels.columnExists(conn, "game_character", "updated_at")
        && TradeModels.tableExists(conn, "character_progression")
        && TradeModels.tableExists(conn, "character_exp_event")
        && TradeModels.tableExists(conn, "character_exp_curve")
        && TradeModels.tableExists(conn, "gameplay_setting")
        && TradeModels.tableExists(conn, "SkillPointPerLevelInfo")
        && TradeModels.tableExists(conn, "SkillPointInfo")
        && TradeModels.tableExists(conn, "ClassInfo");
  }

  private static CharacterProgressionDao.Change applyMinimalInTx(
      Connection conn, int characterId, long expDelta) throws SQLException {
    boolean hasLevel = TradeModels.columnExists(conn, "game_character", "level");
    String selectSql =
        hasLevel
            ? "SELECT level, exp FROM game_character WHERE id = ? LIMIT 1"
            : "SELECT 1, exp FROM game_character WHERE id = ? LIMIT 1";
    int beforeLevel;
    long beforeExp;
    try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        beforeLevel = Math.max(1, rs.getInt(1));
        beforeExp = Math.max(0L, rs.getLong(2));
      }
    }
    int afterLevel = beforeLevel;
    long appliedDelta =
        beforeExp >= Long.MAX_VALUE - expDelta ? Long.MAX_VALUE - beforeExp : expDelta;
    long afterExp = beforeExp + appliedDelta;
    if (hasLevel && TradeModels.tableExists(conn, "character_exp_curve")) {
      long[] leveled = advanceMinimalCurve(conn, beforeLevel, afterExp);
      afterLevel = (int) leveled[0];
      afterExp = leveled[1];
    }
    boolean changed = appliedDelta > 0L || afterLevel != beforeLevel || afterExp != beforeExp;
    if (changed) {
      persistMinimalCharacterExp(conn, characterId, hasLevel, afterLevel, afterExp);
    }
    CharacterProgressionDao.State before = new CharacterProgressionDao.State(beforeLevel, beforeExp, 0);
    CharacterProgressionDao.State after = new CharacterProgressionDao.State(afterLevel, afterExp, 0);
    return new CharacterProgressionDao.Change(changed, before, after, appliedDelta);
  }

  private static long[] advanceMinimalCurve(Connection conn, int startLevel, long totalExp)
      throws SQLException {
    int maxLevel = readMaxLevel(conn);
    int level = startLevel;
    long exp = totalExp;
    long cost = readRequiredExp(conn, level);
    while (level < maxLevel && cost > 0L && exp >= cost) {
      exp -= cost;
      level++;
      cost = readRequiredExp(conn, level);
    }
    if (level >= maxLevel && cost > 0L) {
      exp = Math.min(exp, cost);
    }
    return new long[] {level, exp};
  }

  private static void persistMinimalCharacterExp(
      Connection conn, int characterId, boolean hasLevel, int level, long exp)
      throws SQLException {
    String sql =
        hasLevel
            ? "UPDATE game_character SET level = ?, exp = ? WHERE id = ?"
            : "UPDATE game_character SET exp = ? WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (hasLevel) {
        ps.setInt(1, level);
        ps.setLong(2, exp);
        ps.setInt(3, characterId);
      } else {
        ps.setLong(1, exp);
        ps.setInt(2, characterId);
      }
      ps.executeUpdate();
    }
  }

  private static int readMaxLevel(Connection conn) throws SQLException {
    if (TradeModels.tableExists(conn, "gameplay_setting")) {
      String sql = "SELECT value FROM gameplay_setting WHERE key = 'progression.max_level' LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql);
          ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return Integer.parseInt(rs.getString(1).trim());
        }
      }
    }
    String maxSql = "SELECT COALESCE(MAX(level), 1) FROM character_exp_curve";
    try (PreparedStatement ps = conn.prepareStatement(maxSql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? Math.max(1, rs.getInt(1)) : 1;
    }
  }

  private static long readRequiredExp(Connection conn, int level) throws SQLException {
    String column =
        TradeModels.columnExists(conn, "character_exp_curve", "required_exp")
            ? "required_exp"
            : "exp_required";
    if (!TradeModels.columnExists(conn, "character_exp_curve", column)) {
      return 0L;
    }
    String sql = "SELECT " + column + " FROM character_exp_curve WHERE level = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, level);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0L, rs.getLong(1)) : 0L;
      }
    }
  }
}
