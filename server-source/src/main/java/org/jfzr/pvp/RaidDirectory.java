// 【模块职责】读队伍列表、详情、周锁和入团门槛，并处理队伍资料编辑。
// 【上游与下游】列表查询和基础资料管理进入；读 SQLite 并返回原协议字段。
// 【线程与不变量】空库列表查询不创建表；编辑仍在原有事务内检查当前领队。
// 【修改指南】改检索先验证无表、空表与已有队伍的结果，不伪造列表。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.MAX_TITLE_LENGTH;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.pvp.RaidInstanceService.RaidEntryRequirement;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.pvp.RaidInstanceService.RaidSummary;
import org.jfzr.pvp.RaidInstanceService.RaidWire;

final class RaidDirectory {
  private RaidDirectory() {}

  static void configureEntryRequirement(
      P12WaveStateDao dao, String regionId, int minLevel, long minOverPower) {
    if (dao == null || regionId == null || regionId.isBlank()) {
      return;
    }
    String safeRegion = regionId.trim();
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      RaidInstanceStore.upsertEntryRequirement(conn, safeRegion, minLevel, minOverPower);
      return null;
    });
  }

  static RaidEntryRequirement entryRequirement(P12WaveStateDao dao, String regionId) {
    if (dao == null || regionId == null || regionId.isBlank()) {
      return new RaidEntryRequirement(
          RaidInstanceStore.DEFAULT_MIN_LEVEL, RaidInstanceStore.DEFAULT_MIN_OVERPOWER);
    }
    try (Connection conn = dao.database().open()) {
      return RaidInstanceStore.loadEntryRequirement(conn, regionId.trim());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load raid entry requirement", failure);
    }
  }

  static boolean hasRaidTable(Connection conn) throws SQLException {
    return PvpMatchService.hasTable(conn, "raid_instance");
  }

  static List<RaidSummary> listRaidsReadOnly(P12WaveStateDao dao, int limit) {
    if (dao == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        return List.of();
      }
      return readSummaries(conn, limit);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list raids", failure);
    }
  }

  private static List<RaidSummary> readSummaries(Connection conn, int limit) throws SQLException {
    String sql = "SELECT r.raid_serial, r.title, r.region_id, r.leader_id, r.state, "
        + "r.current_phase, r.max_phases, (SELECT COUNT(*) FROM raid_member m WHERE m.raid_serial=r.raid_serial) "
        + "FROM raid_instance r WHERE r.state NOT IN ('DISBANDED') ORDER BY r.raid_serial DESC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, Math.min(100, limit));
      return OrderedResults.read(ps, (row, ordinal) -> new RaidSummary(
          row.getInt(1), row.getString(2), row.getString(3), row.getInt(4),
          row.getString(5), row.getInt(6), row.getInt(7), row.getInt(8)));
    }
  }

  static boolean isLockedOut(
      P12WaveStateDao dao, int characterId, String regionId, String weekKey) {
    String normalizedRegion = SoloRaidDirector.normalizeRegionId(regionId);
    String normalizedWeek = SoloRaidDirector.normalizeWeekKey(weekKey);
    if (dao == null || characterId <= 0 || normalizedRegion == null || normalizedWeek == null) {
      return false;
    }
    try (Connection conn = dao.database().open()) {
      return RaidInstanceStore.isLockedOut(conn, characterId, normalizedRegion, normalizedWeek);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query raid lockout", failure);
    }
  }

  static Map<String, Object> queryRaidListOverridesReadOnly(
      P12WaveStateDao dao, byte[] requestBody) {
    if (dao == null) {
      return Map.of("IsSuccess", false);
    }
    RaidPackets.ListQueryReq req = RaidPackets.decodeRaidListQuery(requestBody);
    if (!req.valid()) {
      return Map.of("IsSuccess", false);
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        return Map.of("IsSuccess", false);
      }
      int total = RaidInstanceStore.countRaidsReadOnly(conn, req.regionId());
      int totalPages = total == 0 ? 0 : (total + RaidWire.DEFAULT_PAGE_SIZE - 1) / RaidWire.DEFAULT_PAGE_SIZE;
      int page = Math.max(1, req.page());
      int offset = (page - 1) * RaidWire.DEFAULT_PAGE_SIZE;
      List<RaidInstanceStore.RaidDetail> raids = total == 0
          ? List.of()
          : RaidInstanceStore.listRaidDetailsReadOnly(conn, req.regionId(), offset, RaidWire.DEFAULT_PAGE_SIZE);
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("IsSuccess", true);
      out.put("RaidListInfo", RaidPackets.encodeRaidListInfo(raids));
      out.put("CurrentPage", (long) page);
      out.put("TotalPage", totalPages);
      return out;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query raid list", failure);
    }
  }

  static void handleEditRaidOpcode(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    RaidPackets.EditRaidReq req = RaidPackets.decodeEditRaid(body);
    boolean ok = dao.runAtomic(true, conn -> {
      if (!hasRaidTable(conn)) {
        return false;
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return false;
      }
      RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, active);
      if (info != null && "FAILED".equals(info.state()) && (body == null || body.length == 0)) {
        return RaidInstanceStore.retryFailedRaid(conn, active, characterId, System.currentTimeMillis());
      }
      return req.valid() && req.title().length() <= MAX_TITLE_LENGTH && RaidInstanceStore.updateRaidMeta(
          conn, active, characterId, req.title(), req.isRecruit(), System.currentTimeMillis());
    });
    if (ok && req.valid()) {
      RaidInstanceService.emitEvent(RaidEventType.EDITED, findActiveRaidReadOnly(dao, characterId), characterId, 0, req.title());
    }
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("Title", ok && req.valid() ? req.title() : "");
    overrides.put("IsRecruit", ok && req.valid() && req.isRecruit());
    overrides.put("BlockExpiration", 0L);
  }

  static void handleSimpleInfoOpcode(
      P12WaveStateDao dao, byte[] body, Map<String, Object> overrides) {
    RaidPackets.SerialReq req = RaidPackets.decodeRequiredSerial(body);
    if (!req.valid()) {
      overrides.put("Result", 1);
      overrides.put("Serial", 0);
      overrides.put("Title", "");
      overrides.put("Members", RaidPackets.encodeMembers(List.of()));
      overrides.put("MemberCount", 0);
      return;
    }
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn)) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("Title", "");
        overrides.put("Members", RaidPackets.encodeMembers(List.of()));
        overrides.put("MemberCount", 0);
        return;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, req.raidSerial());
      if (detail == null) {
        overrides.put("Result", 1);
        overrides.put("Serial", 0);
        overrides.put("Title", "");
        overrides.put("Members", RaidPackets.encodeMembers(List.of()));
        overrides.put("MemberCount", 0);
        return;
      }
      List<RaidInstanceStore.MemberRow> members = RaidInstanceStore.loadMembers(conn, req.raidSerial());
      overrides.put("Result", 0);
      overrides.put("Serial", detail.raidSerial());
      overrides.put("Title", detail.title());
      overrides.put("Members", RaidPackets.encodeMembers(members));
      overrides.put("MemberCount", members.size());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load raid simple info", failure);
    }
  }

  private static int findActiveRaidReadOnly(P12WaveStateDao dao, int characterId) {
    try (Connection conn = dao.database().open()) {
      if (!hasRaidTable(conn) || !PvpMatchService.hasTable(conn, "raid_member")) {
        return 0;
      }
      return RaidInstanceStore.findActiveRaid(conn, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect active raid", failure);
    }
  }
}
