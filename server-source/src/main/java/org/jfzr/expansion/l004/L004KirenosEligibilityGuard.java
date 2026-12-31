// 【模块职责】只读校验奇雷诺斯领奖角色活跃未封禁状态与 KIRENOS 专属归档赛季参战名次。
// 【上游入口与下游输出】供 L004KirenosRewardService 调用，只读访问 game_character、account、rank_dps_record。
// 【线程模型与不变量】严格只读且零建表；强制 stage_group_id='KIRENOS' AND dps>0，彻底阻断 GLOBAL 跨榜泄露。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更封禁守卫或排位 SQL 后运行 L004KirenosRewardSecurityTest 核验。

package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jfzr.economy.TradeModels;

/** 奇雷诺斯领奖资格只读守卫：封禁/删角拦截 + KIRENOS 专属归档赛季参战名次计算。 */
public final class L004KirenosEligibilityGuard {
  public static final String STAGE_GROUP_KIRENOS = "KIRENOS";
  public static final String CURRENT_SEASON_KEY = "CURRENT";
  private static final int MAX_SEASON_KEY_LEN = 64;
  private static final Pattern SEASON_KEY_PATTERN = Pattern.compile("[A-Za-z0-9_.:-]+");

  public record ActiveCharacter(
      int characterId, long accountId, int classType, int level, String name) {}

  public record ArchivedKirenosRank(
      String seasonKey, int characterId, int rank, long dps, int snapshotClassType) {}

  private L004KirenosEligibilityGuard() {}

  public static boolean isValidArchivedSeasonKey(String seasonKey) {
    if (seasonKey == null || seasonKey.isBlank() || seasonKey.length() > MAX_SEASON_KEY_LEN) {
      return false;
    }
    if (CURRENT_SEASON_KEY.equalsIgnoreCase(seasonKey)) {
      return false;
    }
    return SEASON_KEY_PATTERN.matcher(seasonKey).matches();
  }

  /** 只读验证角色存在、未软删除(delete_at IS NULL)且所属账号未封禁(banned = 0)。 */
  public static Optional<ActiveCharacter> findActiveCharacter(Connection conn, int characterId)
      throws SQLException {
    if (characterId <= 0) {
      return Optional.empty();
    }
    if (!TradeModels.tableExists(conn, "game_character")
        || !TradeModels.tableExists(conn, "account")) {
      return Optional.empty();
    }
    String classExpr = resolveClassColumn(conn);
    String sql = "SELECT c.account_id, " + classExpr + ", c.level, COALESCE(c.name, '') "
        + "FROM game_character c "
        + "JOIN account a ON a.id = c.account_id "
        + "WHERE c.id = ? AND c.delete_at IS NULL AND a.banned = 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        long accountId = rs.getLong(1);
        if (accountId <= 0L) {
          return Optional.empty();
        }
        return Optional.of(new ActiveCharacter(
            characterId, accountId, rs.getInt(2), rs.getInt(3), rs.getString(4)));
      }
    }
  }

  /**
   * 查询角色在指定归档赛季的奇雷诺斯专属名次。
   * 仅匹配 stage_group_id='KIRENOS' 且 dps > 0 的记录，严禁回退或命中 GLOBAL 榜。
   */
  public static Optional<ArchivedKirenosRank> queryArchivedRank(
      Connection conn, String seasonKey, int characterId) throws SQLException {
    if (characterId <= 0 || !isValidArchivedSeasonKey(seasonKey)) {
      return Optional.empty();
    }
    if (!TradeModels.tableExists(conn, "rank_dps_record")) {
      return Optional.empty();
    }
    String sql = "SELECT 1 + (SELECT COUNT(*) FROM rank_dps_record o "
        + "WHERE o.season_key = r.season_key AND o.stage_group_id = 'KIRENOS' AND o.dps > 0 "
        + "AND (o.dps > r.dps "
        + "OR (o.dps = r.dps AND (CASE WHEN o.clear_time_ms > 0 THEN o.clear_time_ms ELSE 999999999 END) "
        + "< (CASE WHEN r.clear_time_ms > 0 THEN r.clear_time_ms ELSE 999999999 END)) "
        + "OR (o.dps = r.dps AND (CASE WHEN o.clear_time_ms > 0 THEN o.clear_time_ms ELSE 999999999 END) "
        + "= (CASE WHEN r.clear_time_ms > 0 THEN r.clear_time_ms ELSE 999999999 END) "
        + "AND o.character_id < r.character_id))), r.dps, r.class_type "
        + "FROM rank_dps_record r "
        + "WHERE r.season_key = ? AND r.stage_group_id = 'KIRENOS' "
        + "AND r.character_id = ? AND r.dps > 0 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, seasonKey);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        return Optional.of(new ArchivedKirenosRank(
            seasonKey, characterId, rs.getInt(1), rs.getLong(2), rs.getInt(3)));
      }
    }
  }

  /**
   * 按时间正序列出角色在 KIRENOS 榜存在正数积分的全部已归档赛季，供跨赛季未领追溯使用。
   */
  public static List<String> listEligibleArchivedSeasons(Connection conn, int characterId)
      throws SQLException {
    if (characterId <= 0 || !TradeModels.tableExists(conn, "rank_dps_record")) {
      return List.of();
    }
    String sql = "SELECT season_key FROM rank_dps_record "
        + "WHERE character_id = ? AND stage_group_id = 'KIRENOS' "
        + "AND season_key <> 'CURRENT' AND season_key <> '' AND dps > 0 "
        + "GROUP BY season_key ORDER BY MIN(updated_at) ASC, season_key ASC";
    List<String> seasons = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String key = rs.getString(1);
          if (isValidArchivedSeasonKey(key)) {
            seasons.add(key);
          }
        }
      }
    }
    return List.copyOf(seasons);
  }

  private static String resolveClassColumn(Connection conn) throws SQLException {
    if (TradeModels.columnExists(conn, "game_character", "class_type")) {
      return "COALESCE(c.class_type, 0)";
    }
    if (TradeModels.columnExists(conn, "game_character", "class_id")) {
      return "COALESCE(c.class_id, 0)";
    }
    return "0";
  }
}
