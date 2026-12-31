/* 【模块职责】只读校验奇雷诺斯领奖角色活跃/封禁状态与 KIRENOS 专属历史赛季参战资格。
 * 【上游入口与下游输出】供 L004KirenosRewardService_PR1001 调用；只读查询 game_character、account 与 rank_dps_record。
 * 【线程模型与不变量】无状态纯只读查询；强制 delete_at IS NULL、a.banned=0 与 stage_group_id='KIRENOS' AND dps>0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更资格 SQL 或跨榜过滤后跑 L004KirenosRewardSecurityTest_PR1001。
 */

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

/** Read-only eligibility guard preventing banned/deleted/GLOBAL-only/zero-DPS reward claims. */
public final class L004KirenosEligibilityGuard_PR1001 {
  public static final String STAGE_GROUP_KIRENOS = "KIRENOS";
  public static final String SEASON_CURRENT = "CURRENT";
  private static final int MAX_SEASON_KEY_LEN = 64;
  private static final Pattern SEASON_KEY_PATTERN = Pattern.compile("[A-Za-z0-9_.:-]+");

  private static final String KIRENOS_RANK_SQL =
      "SELECT r.season_key, r.dps, r.class_type, r.updated_at, "
          + "1 + (SELECT COUNT(*) FROM rank_dps_record o "
          + "WHERE o.season_key = r.season_key "
          + "AND o.stage_group_id = 'KIRENOS' "
          + "AND o.dps > 0 "
          + "AND (o.dps > r.dps "
          + "OR (o.dps = r.dps AND (CASE WHEN o.clear_time_ms > 0 THEN o.clear_time_ms ELSE 999999999 END) "
          + "< (CASE WHEN r.clear_time_ms > 0 THEN r.clear_time_ms ELSE 999999999 END)) "
          + "OR (o.dps = r.dps AND (CASE WHEN o.clear_time_ms > 0 THEN o.clear_time_ms ELSE 999999999 END) "
          + "= (CASE WHEN r.clear_time_ms > 0 THEN r.clear_time_ms ELSE 999999999 END) "
          + "AND o.character_id < r.character_id))) AS computed_rank "
          + "FROM rank_dps_record r "
          + "WHERE r.stage_group_id = 'KIRENOS' "
          + "AND r.dps > 0 "
          + "AND r.character_id = ? ";

  public record ActiveCharacter(long characterId, long accountId, int classType, String name) {}

  public record SeasonParticipation(
      String seasonKey, int rank, long dps, int snapshotClassType, long updatedAt) {}

  private L004KirenosEligibilityGuard_PR1001() {}

  public static boolean isValidArchivedSeasonKey(String seasonKey) {
    if (seasonKey == null || seasonKey.isBlank() || seasonKey.length() > MAX_SEASON_KEY_LEN) {
      return false;
    }
    if (SEASON_CURRENT.equalsIgnoreCase(seasonKey)) {
      return false;
    }
    return SEASON_KEY_PATTERN.matcher(seasonKey).matches();
  }

  /** Verifies character exists, is not deleted, and owning account is not banned. */
  public static Optional<ActiveCharacter> verifyActiveCharacter(Connection conn, long characterId)
      throws SQLException {
    if (characterId <= 0L) {
      return Optional.empty();
    }
    if (!TradeModels.tableExists(conn, "game_character")
        || !TradeModels.tableExists(conn, "account")) {
      return Optional.empty();
    }
    String classCol = resolveCharacterClassColumn(conn);
    String sql =
        "SELECT c.id, c.account_id, "
            + classCol
            + ", COALESCE(c.name, '') "
            + "FROM game_character c "
            + "JOIN account a ON a.id = c.account_id "
            + "WHERE c.id = ? AND c.delete_at IS NULL AND a.banned = 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        long accountId = rs.getLong(2);
        if (accountId <= 0L) {
          return Optional.empty();
        }
        return Optional.of(new ActiveCharacter(rs.getLong(1), accountId, rs.getInt(3), rs.getString(4)));
      }
    }
  }

  /** Queries exact archived KIRENOS rank for one season; ignores GLOBAL or dps <= 0 records. */
  public static Optional<SeasonParticipation> querySeasonParticipation(
      Connection conn, String seasonKey, long characterId) throws SQLException {
    if (characterId <= 0L || !isValidArchivedSeasonKey(seasonKey)) {
      return Optional.empty();
    }
    if (!TradeModels.tableExists(conn, "rank_dps_record")) {
      return Optional.empty();
    }
    String sql = KIRENOS_RANK_SQL + "AND r.season_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, seasonKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        return Optional.of(readParticipation(rs));
      }
    }
  }

  /** Lists all archived KIRENOS seasons (dps > 0) for character in chronological order (oldest first). */
  public static List<SeasonParticipation> listEligibleArchivedSeasons(
      Connection conn, long characterId) throws SQLException {
    if (characterId <= 0L || !TradeModels.tableExists(conn, "rank_dps_record")) {
      return List.of();
    }
    String sql =
        KIRENOS_RANK_SQL
            + "AND r.season_key <> 'CURRENT' AND r.season_key <> '' "
            + "ORDER BY r.updated_at ASC, r.season_key ASC";
    List<SeasonParticipation> results = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          SeasonParticipation item = readParticipation(rs);
          if (isValidArchivedSeasonKey(item.seasonKey())) {
            results.add(item);
          }
        }
      }
    }
    return List.copyOf(results);
  }

  private static SeasonParticipation readParticipation(ResultSet rs) throws SQLException {
    return new SeasonParticipation(
        rs.getString(1),
        rs.getInt(5),
        rs.getLong(2),
        rs.getInt(3),
        rs.getLong(4));
  }

  private static String resolveCharacterClassColumn(Connection conn) throws SQLException {
    if (TradeModels.columnExists(conn, "game_character", "class_id")) {
      return "COALESCE(c.class_id, 0)";
    }
    if (TradeModels.columnExists(conn, "game_character", "class_type")) {
      return "COALESCE(c.class_type, 0)";
    }
    return "0";
  }
}
