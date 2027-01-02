// 【模块职责】只读回应团本列表查询：有 SQLite 团本表时返回真实列表，无表时保留不可用回执。
// 【上游入口与下游输出】P12WaveRouter 调用；零写入、不建表、不合成假成员或假等级。
// 【线程模型与不变量】无可变状态；调用前不启动写批引擎，避免只读查询产生事务副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改列表回包后同时回归 RaidListReadOnlyRegression 与 PhaseEPvpRaidRegression。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.util.SafePagination;

public final class P12RaidQueries {
  private static final int RAID_LIST = 0xA177;

  public record JoinRequesterEntry(
      int raidSerial, int characterId, long accountId, String playerName,
      String regionId, int level, int classType, long requestedAt) {}

  public record PagedRequesters(
      boolean tablePresent, List<JoinRequesterEntry> items,
      int currentPage, int totalPages, int totalCount) {}

  private P12RaidQueries() {}

  public static boolean supports(int opcode) {
    return opcode == RAID_LIST;
  }

  public static boolean supportsAny(int opcode) {
    return RaidInstanceService.supports(opcode);
  }

  public static void respond(P12BinaryWireCodec.RouteSchema schema, Consumer<Packet> sink) {
    if (sink != null) {
      // Keep the existing IsSuccess=false envelope byte-for-byte when no authoritative DB table is wired.
      sink.accept(P12BinaryWireCodec.encodeReply(schema, Map.of("IsSuccess", false)));
    }
  }

  /**
   * 3 参向后兼容重载（不携带请求体，分页与 regionId 筛选为空）。
   * 边界外协作接线点：P12WaveRouter.java:L430 需将 {@code P12RaidQueries.respond(dao, schema, replySink)}
   * 改为透传 {@code packet} 的 4 参调用 {@code respond(dao, schema, packet, replySink)}，
   * 才能在实网主路由生效 RequestRaidList (0xA177) 的分页与 regionId 筛选。
   */
  public static void respond(
      P12WaveStateDao stateDao, P12BinaryWireCodec.RouteSchema schema, Consumer<Packet> sink) {
    respond(stateDao, schema, null, sink);
  }

  /**
   * 4 参权威入口：透传 RequestRaidList (0xA177) 请求体以解析 regionId 筛选与分页参数。
   */
  public static void respond(
      P12WaveStateDao stateDao, P12BinaryWireCodec.RouteSchema schema, Packet request,
      Consumer<Packet> sink) {
    if (sink == null || schema == null) {
      return;
    }
    if (stateDao == null || !hasAuthoritativeRaidTable(stateDao)) {
      respond(schema, sink);
      return;
    }
    byte[] body = request == null ? null : request.body();
    Map<String, Object> overrides = RaidInstanceService.queryRaidListOverridesReadOnly(stateDao, body);
    sink.accept(P12BinaryWireCodec.encodeReply(schema, overrides));
  }

  public static boolean hasJoinRequesterTable(P12WaveStateDao stateDao) {
    if (stateDao == null) {
      return false;
    }
    try (Connection conn = stateDao.database().open()) {
      return PvpMatchService.hasTable(conn, "raid_join_requester");
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect raid_join_requester table", failure);
    }
  }

  public static PagedRequesters listJoinRequestersReadOnly(
      P12WaveStateDao stateDao, int raidSerial, String regionId, int page, int pageSize) {
    int safePage = Math.max(1, page);
    int safeSize = SafePagination.clampPageSize(pageSize, 1, 50);
    if (stateDao == null) {
      return new PagedRequesters(false, List.of(), safePage, 0, 0);
    }
    String cleanRegion = regionId == null ? "" : regionId.trim();
    try (Connection conn = stateDao.database().open()) {
      if (!PvpMatchService.hasTable(conn, "raid_join_requester")) {
        return new PagedRequesters(false, List.of(), safePage, 0, 0);
      }
      int total = countRequesters(conn, raidSerial, cleanRegion);
      int totalPages = SafePagination.totalPages(total, safeSize);
      OptionalLong safeOffset = SafePagination.offsetOneBased(safePage, safeSize, total);
      if (safeOffset.isEmpty()) {
        return new PagedRequesters(true, List.of(), safePage, totalPages, total);
      }
      List<JoinRequesterEntry> items =
          queryRequesters(conn, raidSerial, cleanRegion, safeSize, safeOffset.getAsLong());
      return new PagedRequesters(true, List.copyOf(items), safePage, totalPages, total);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list raid join requesters", failure);
    }
  }

  private static int countRequesters(Connection conn, int raidSerial, String regionId)
      throws SQLException {
    boolean bySerial = raidSerial > 0;
    boolean byRegion = !bySerial && !regionId.isEmpty();
    String sql;
    if (bySerial) {
      sql = "SELECT COUNT(*) FROM raid_join_requester WHERE raid_serial=?";
    } else if (byRegion) {
      sql = "SELECT COUNT(*) FROM raid_join_requester WHERE raid_serial=0 AND region_id=?";
    } else {
      sql = "SELECT COUNT(*) FROM raid_join_requester WHERE raid_serial=0";
    }
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (bySerial) {
        ps.setInt(1, raidSerial);
      } else if (byRegion) {
        ps.setString(1, regionId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<JoinRequesterEntry> queryRequesters(
      Connection conn, int raidSerial, String regionId, int limit, long offset) throws SQLException {
    boolean bySerial = raidSerial > 0;
    boolean byRegion = !bySerial && !regionId.isEmpty();
    String where;
    if (bySerial) {
      where = "WHERE raid_serial=? ";
    } else if (byRegion) {
      where = "WHERE raid_serial=0 AND region_id=? ";
    } else {
      where = "WHERE raid_serial=0 ";
    }
    String sql = "SELECT raid_serial,character_id,account_id,player_name,region_id,level,"
        + "class_type,requested_at FROM raid_join_requester " + where
        + "ORDER BY requested_at ASC, character_id ASC LIMIT ? OFFSET ?";
    List<JoinRequesterEntry> items = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      int idx = 1;
      if (bySerial) {
        ps.setInt(idx++, raidSerial);
      } else if (byRegion) {
        ps.setString(idx++, regionId);
      }
      ps.setInt(idx++, limit);
      ps.setLong(idx, offset);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          items.add(new JoinRequesterEntry(
              rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getString(4),
              rs.getString(5), rs.getInt(6), rs.getInt(7), rs.getLong(8)));
        }
      }
    }
    return items;
  }

  private static boolean hasAuthoritativeRaidTable(P12WaveStateDao stateDao) {
    try (Connection conn = stateDao.database().open()) {
      return RaidInstanceService.hasRaidTable(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect raid table availability", failure);
    }
  }
}
