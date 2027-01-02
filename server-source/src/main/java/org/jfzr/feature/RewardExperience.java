// 【模块职责】在奖励事务内累加经验，统一分级奖励、狩猎与混沌首通的等级曲线。
// 【上游入口与下游输出】分级奖励、城镇补给、狩猎与混沌首通传入各自事件键和来源；完整库写经验账本，老库更新角色等级和经验。
// 【线程模型与不变量】沿用外层 SQLite 写事务连接，不自行提交；返回供在线会话 ProgressionSync 推送的 Change。
// 【安全修改指南（供人类与轻量 AI 阅读）】不得混用事件键或改等级上限处的余量。改动后运行 StageGradedRewardAtomicityRegression 和 L025ChaosFirstClearLedgerTest。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.economy.TradeModels;

public final class RewardExperience {
  private static final String GRADED_REWARD_SOURCE = "GRADED_REWARD";

  private RewardExperience() {}

  static CharacterProgressionDao.Change grantGraded(
      Connection conn, int characterId, String stageId, int tier, long expDelta)
      throws SQLException {
    String eventKey = "graded_reward:" + stageId + ":" + tier;
    return grant(conn, characterId, eventKey, GRADED_REWARD_SOURCE, expDelta);
  }

  public static CharacterProgressionDao.Change grant(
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
    long afterExp = Math.addExact(beforeExp, expDelta);
    if (hasLevel && TradeModels.tableExists(conn, "character_exp_curve")) {
      long[] leveled = advanceMinimalCurve(conn, beforeLevel, afterExp);
      afterLevel = (int) leveled[0];
      afterExp = leveled[1];
    }
    persistMinimalCharacterExp(conn, characterId, hasLevel, afterLevel, afterExp);
    CharacterProgressionDao.State before = new CharacterProgressionDao.State(beforeLevel, beforeExp, 0);
    CharacterProgressionDao.State after = new CharacterProgressionDao.State(afterLevel, afterExp, 0);
    return new CharacterProgressionDao.Change(true, before, after, expDelta);
  }

  private static long[] advanceMinimalCurve(Connection conn, int startLevel, long totalExp)
      throws SQLException {
    int maxLevel = readMaxLevel(conn);
    int level = startLevel;
    long exp = totalExp;
    String column = requiredExperienceColumn(conn);
    if (column == null) {
      return new long[] {level, exp};
    }
    String sql = "SELECT " + column + " FROM character_exp_curve WHERE level = ? LIMIT 1";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      long cost = levelCost(query, level);
      while (level < maxLevel && cost > 0 && exp >= cost) {
        exp -= cost;
        level++;
        cost = levelCost(query, level);
      }
      if (level >= maxLevel && cost > 0) {
        exp = Math.min(exp, cost);
      }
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

  private static String requiredExperienceColumn(Connection conn) throws SQLException {
    if (TradeModels.columnExists(conn, "character_exp_curve", "required_exp")) {
      return "required_exp";
    }
    return TradeModels.columnExists(conn, "character_exp_curve", "exp_required") ? "exp_required" : null;
  }

  private static long levelCost(PreparedStatement query, int level) throws SQLException {
    query.setInt(1, level);
    try (ResultSet row = query.executeQuery()) {
      return row.next() ? Math.max(0L, row.getLong(1)) : 0L;
    }
  }
}
