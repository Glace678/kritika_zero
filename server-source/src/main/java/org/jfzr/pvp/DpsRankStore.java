// 【模块职责】查询 DPS、战力、舞台及个人排名与总数。
// 【上游入口与下游输出】协议装配层取已排序的榜单行。
// 【线程模型与不变量】同分排序以及个人名次的规则保持不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对同分角色、空页和本人不在榜。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.pvp.RankingPersistenceService.CombatPowerEntry;
import org.jfzr.pvp.RankingPersistenceService.DpsRankEntry;

final class DpsRankStore {
  private DpsRankStore() {}

  record DpsRow(DpsRankEntry entry, long updatedAt) {}

  record DpsPage(
      long totalCount,
      int pageIndex,
      int pageCount,
      List<DpsRow> entries,
      DpsRow mine,
      long boardUpdatedAt) {}
  record DpsSelfRank(DpsRankEntry entry, long totalCount) {}

  static List<DpsRankEntry> dpsLeaderboard(
      P12WaveStateDao dao, String stageGroupId, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    String stage = stageGroupId == null || stageGroupId.isBlank() ? "GLOBAL" : stageGroupId;
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return List.of();
      }
      String sql = "SELECT character_id,player_name,class_type,level,stage_group_id,guild_name,"
          + "dps,clear_time_ms,is_overcome FROM rank_dps_record "
          + "WHERE stage_group_id=? AND season_key='CURRENT' "
          + "ORDER BY dps DESC, CASE WHEN clear_time_ms>0 THEN clear_time_ms ELSE 999999999 END ASC, "
          + "character_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, stage);
        ps.setInt(2, Math.min(100, limit));
        return OrderedResults.read(ps, (row, rank) -> new DpsRankEntry(rank,
            row.getInt(1), row.getString(2), row.getInt(3), row.getInt(4), row.getString(5),
            row.getString(6), row.getLong(7), row.getLong(8), row.getInt(9) != 0));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query DPS leaderboard", failure);
    }
  }

  static List<CombatPowerEntry> combatPowerLeaderboard(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_combat_power")) {
        return List.of();
      }
      String sql = "SELECT character_id,player_name,class_type,level,guild_name,combat_power "
          + "FROM rank_combat_power ORDER BY combat_power DESC, level DESC, character_id ASC LIMIT ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, Math.min(100, limit));
        return OrderedResults.read(ps, (row, rank) -> new CombatPowerEntry(rank,
            row.getInt(1), row.getString(2), row.getInt(3), row.getInt(4), row.getString(5), row.getLong(6)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query combat power leaderboard", failure);
    }
  }

  static DpsPage emptyDpsPage() {
    return new DpsPage(0L, 0, 0, List.of(), null, 0L);
  }

  static DpsPage queryDpsPage(
      P12WaveStateDao dao, String stageGroupId, String seasonKey, int classTypeFilter,
      int characterId, int requestedPage, int requestedSize, boolean centerOnSelfIfUnset) {
    if (dao == null || seasonKey == null || seasonKey.isBlank()) {
      return emptyDpsPage();
    }
    int pageSize = DpsRankResponses.clampPageSize(requestedSize);
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return emptyDpsPage();
      }
      long total = queryFilteredDpsTotal(conn, stageGroupId, seasonKey, classTypeFilter);
      if (total <= 0L) {
        return emptyDpsPage();
      }
      DpsRow mine = characterId > 0
          ? queryFilteredSelfDps(conn, stageGroupId, seasonKey, classTypeFilter, characterId)
          : null;
      int pageCount = (int) ((total + pageSize - 1L) / pageSize);
      int desiredPage = resolveDesiredPage(requestedPage, centerOnSelfIfUnset, mine, pageSize);
      int pageIndex = Math.clamp(desiredPage, 1, pageCount);
      int offset = (pageIndex - 1) * pageSize;
      List<DpsRow> entries = queryFilteredDpsRows(
          conn, stageGroupId, seasonKey, classTypeFilter, pageSize, offset);
      long boardUpdatedAt = resolveBoardUpdatedAt(entries, mine);
      return new DpsPage(total, pageIndex, pageCount, entries, mine, boardUpdatedAt);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query DPS leaderboard page", failure);
    }
  }

  private static int resolveDesiredPage(
      int requestedPage, boolean centerOnSelfIfUnset, DpsRow mine, int pageSize) {
    if (centerOnSelfIfUnset && mine != null) {
      return ((mine.entry().rank() - 1) / pageSize) + 1;
    }
    return requestedPage <= 0 ? 1 : requestedPage;
  }

  private static long resolveBoardUpdatedAt(List<DpsRow> entries, DpsRow mine) {
    long maxTs = mine == null ? 0L : mine.updatedAt();
    for (DpsRow row : entries) {
      if (row.updatedAt() > maxTs) {
        maxTs = row.updatedAt();
      }
    }
    return maxTs;
  }

  private static long queryFilteredDpsTotal(
      Connection conn, String stageGroupId, String seasonKey, int classTypeFilter)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM rank_dps_record WHERE stage_group_id=? AND season_key=?"
        + (classTypeFilter > 0 ? " AND class_type=?" : "");
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageGroupId);
      ps.setString(2, seasonKey);
      if (classTypeFilter > 0) {
        ps.setInt(3, classTypeFilter);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static List<DpsRow> queryFilteredDpsRows(
      Connection conn, String stageGroupId, String seasonKey, int classTypeFilter,
      int limit, int offset) throws SQLException {
    String sql = "SELECT character_id,player_name,class_type,level,stage_group_id,guild_name,"
        + "dps,clear_time_ms,is_overcome,updated_at FROM rank_dps_record "
        + "WHERE stage_group_id=? AND season_key=?"
        + (classTypeFilter > 0 ? " AND class_type=?" : "")
        + " ORDER BY dps DESC, CASE WHEN clear_time_ms>0 THEN clear_time_ms ELSE 999999999 END ASC, "
        + "character_id ASC LIMIT ? OFFSET ?";
    List<DpsRow> rows = new ArrayList<>(limit);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      ps.setString(idx++, stageGroupId);
      ps.setString(idx++, seasonKey);
      if (classTypeFilter > 0) {
        ps.setInt(idx++, classTypeFilter);
      }
      ps.setInt(idx++, limit);
      ps.setInt(idx, offset);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = offset;
        while (rs.next()) {
          rank++;
          DpsRankEntry entry = new DpsRankEntry(rank, rs.getInt(1), rs.getString(2), rs.getInt(3),
              rs.getInt(4), rs.getString(5), rs.getString(6), rs.getLong(7), rs.getLong(8),
              rs.getInt(9) != 0);
          rows.add(new DpsRow(entry, rs.getLong(10)));
        }
      }
    }
    return rows;
  }

  private static DpsRow queryFilteredSelfDps(
      Connection conn, String stageGroupId, String seasonKey, int classTypeFilter, int characterId)
      throws SQLException {
    String classSubFilter = classTypeFilter > 0 ? " AND o.class_type=r.class_type" : "";
    String classWhereFilter = classTypeFilter > 0 ? " AND r.class_type=?" : "";
    String sql = "SELECT r.player_name,r.class_type,r.level,r.stage_group_id,r.guild_name,"
        + "r.dps,r.clear_time_ms,r.is_overcome,r.updated_at,"
        + "1+(SELECT COUNT(*) FROM rank_dps_record o "
        + "WHERE o.stage_group_id=r.stage_group_id AND o.season_key=r.season_key" + classSubFilter
        + " AND (o.dps>r.dps "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "<(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END)) "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "=(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END) "
        + "AND o.character_id<r.character_id))) "
        + "FROM rank_dps_record r WHERE r.stage_group_id=? AND r.season_key=? AND r.character_id=?"
        + classWhereFilter;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageGroupId);
      ps.setString(2, seasonKey);
      ps.setInt(3, characterId);
      if (classTypeFilter > 0) {
        ps.setInt(4, classTypeFilter);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        DpsRankEntry entry = new DpsRankEntry(rs.getInt(10), characterId, rs.getString(1),
            rs.getInt(2), rs.getInt(3), rs.getString(4), rs.getString(5), rs.getLong(6),
            rs.getLong(7), rs.getInt(8) != 0);
        return new DpsRow(entry, rs.getLong(9));
      }
    }
  }

  static DpsSelfRank findDpsRankAndTotal(
      P12WaveStateDao dao, String stageGroupId, int characterId) {
    if (dao == null) {
      return new DpsSelfRank(null, 0L);
    }
    String stage = stageGroupId == null || stageGroupId.isBlank() ? "GLOBAL" : stageGroupId;
    try (Connection conn = dao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "rank_dps_record")) {
        return new DpsSelfRank(null, 0L);
      }
      long total = queryDpsTotal(conn, stage);
      if (total == 0L || characterId <= 0) {
        return new DpsSelfRank(null, total);
      }
      return new DpsSelfRank(querySelfDpsRank(conn, stage, characterId), total);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query DPS self rank", failure);
    }
  }

  private static long queryDpsTotal(Connection conn, String stage) throws SQLException {
    String sql = "SELECT COUNT(*) FROM rank_dps_record "
        + "WHERE stage_group_id=? AND season_key='CURRENT'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stage);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static DpsRankEntry querySelfDpsRank(
      Connection conn, String stage, int characterId) throws SQLException {
    String sql = "SELECT r.player_name,r.class_type,r.level,r.stage_group_id,r.guild_name,"
        + "r.dps,r.clear_time_ms,r.is_overcome,"
        + "1+(SELECT COUNT(*) FROM rank_dps_record o "
        + "WHERE o.stage_group_id=r.stage_group_id AND o.season_key='CURRENT' "
        + "AND (o.dps>r.dps "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "<(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END)) "
        + "OR (o.dps=r.dps AND (CASE WHEN o.clear_time_ms>0 THEN o.clear_time_ms ELSE 999999999 END)"
        + "=(CASE WHEN r.clear_time_ms>0 THEN r.clear_time_ms ELSE 999999999 END) "
        + "AND o.character_id<r.character_id))) "
        + "FROM rank_dps_record r WHERE r.stage_group_id=? AND r.season_key='CURRENT' AND r.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stage);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new DpsRankEntry(rs.getInt(9), characterId, rs.getString(1), rs.getInt(2),
            rs.getInt(3), rs.getString(4), rs.getString(5), rs.getLong(6), rs.getLong(7),
            rs.getInt(8) != 0);
      }
    }
  }
}
