// 【模块职责】只读加载团本完整快照、成员与阶段状态，并按原生协议格式编码容器字段。
// 【上游入口与下游输出】供 L008RaidS2cBroadcaster 与 L008KickWireAdapter 读取 raid_instance/raid_member/raid_stage_state。
// 【线程模型与不变量】无状态辅助类；仅通过只读查询或调用方连接读取，空库绝不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更成员或阶段编码字段时，同步核对 L008KickOpcodeAndBroadcastTest 与 p12_s2c_catalog.tsv。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.SoloRaidDirector;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.pvp.RaidInstanceService;

final class L008RaidStateReader {
  static final long DOTNET_EPOCH_OFFSET_MS = 62_135_596_800_000L;

  record MemberView(
      int characterId,
      long accountId,
      String playerName,
      int classType,
      int level,
      int partyIndex,
      boolean ready,
      boolean inWaitingVillage,
      int memberState,
      boolean isDelayed,
      long logoutTimeMs,
      long villageDps,
      int overPower) {
    int wireMemberState() {
      if (isDelayed || memberState <= 0) {
        return 0;
      }
      return ready ? 2 : 1;
    }
  }

  record StageView(int phaseNumber, String stageId, int stageState, int progressPoint) {}

  record RaidFullSnapshot(
      int raidSerial,
      long leaderAccountId,
      String title,
      String state,
      String regionId,
      boolean isRecruit,
      int currentPhase,
      int maxPhases,
      int progressPoint,
      long createdAtMs,
      List<MemberView> members,
      List<StageView> stages) {
    List<Integer> memberIds() {
      List<Integer> ids = new ArrayList<>(members.size());
      for (MemberView member : members) {
        ids.add(member.characterId());
      }
      return ids;
    }
  }

  private L008RaidStateReader() {}

  static long toDotNetTicks(long epochMs) {
    return epochMs <= 0L ? 0L : (epochMs + DOTNET_EPOCH_OFFSET_MS) * 10_000L;
  }

  static String resolveWaitingVillageId(String regionId) {
    SoloRaidDirector.RegionSpec spec = SoloRaidDirector.resolveRegionSpec(regionId);
    return safeString(spec.waitingVillageId());
  }

  static long computeClearLimitTicks(RaidFullSnapshot snap) {
    if (snap == null || snap.createdAtMs() <= 0L) {
      return 0L;
    }
    SoloRaidDirector.RegionSpec spec = SoloRaidDirector.resolveRegionSpec(snap.regionId());
    SoloRaidDirector.RegionMetadata xmlMeta =
        SoloRaidDirector.resolveRegionMetadata(spec.regionId());
    int clearLimitSeconds =
        !xmlMeta.stageIds().isEmpty() ? xmlMeta.clearLimitSeconds() : spec.clearLimitSeconds();
    return toDotNetTicks(snap.createdAtMs() + clearLimitSeconds * 1000L);
  }

  static RaidFullSnapshot loadSnapshotReadOnly(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return null;
    }
    return dao.runRead(conn -> loadSnapshot(conn, raidSerial));
  }

  static RaidFullSnapshot loadSnapshot(Connection conn, int raidSerial) throws SQLException {
    if (conn == null || raidSerial <= 0 || !RaidInstanceService.hasRaidTable(conn)) {
      return null;
    }
    String sql = "SELECT raid_serial, leader_account_id, title, state, region_id, "
        + "is_recruit, current_phase, max_phases, progress_point, created_at "
        + "FROM raid_instance WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        int serial = rs.getInt(1);
        long leaderAccountId = rs.getLong(2);
        String title = safeString(rs.getString(3));
        String state = safeString(rs.getString(4));
        String regionId = safeString(rs.getString(5));
        boolean isRecruit = rs.getInt(6) != 0;
        int currentPhase = rs.getInt(7);
        int maxPhases = rs.getInt(8);
        int progressPoint = rs.getInt(9);
        long createdAtMs = rs.getLong(10);
        List<MemberView> members = loadMembers(conn, serial);
        List<StageView> stages = loadStages(conn, serial);
        return new RaidFullSnapshot(
            serial, leaderAccountId, title, state, regionId, isRecruit,
            currentPhase, maxPhases, progressPoint, createdAtMs, members, stages);
      }
    }
  }

  private static List<MemberView> loadMembers(Connection conn, int raidSerial)
      throws SQLException {
    if (!PvpMatchService.hasTable(conn, "raid_member")) {
      return List.of();
    }
    String sql = "SELECT character_id, account_id, player_name, class_type, level, "
        + "party_index, is_ready, in_waiting_village, member_state, "
        + "is_delayed, logout_time_ms, village_dps, over_power "
        + "FROM raid_member WHERE raid_serial=? ORDER BY joined_at ASC, character_id ASC";
    List<MemberView> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new MemberView(
              rs.getInt(1), rs.getLong(2), safeString(rs.getString(3)),
              rs.getInt(4), rs.getInt(5), rs.getInt(6),
              rs.getInt(7) != 0, rs.getInt(8) != 0, rs.getInt(9),
              rs.getInt(10) != 0, rs.getLong(11), rs.getLong(12), rs.getInt(13)));
        }
      }
    }
    return rows;
  }

  private static List<StageView> loadStages(Connection conn, int raidSerial) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "raid_stage_state")) {
      return List.of();
    }
    String sql = "SELECT phase_number, stage_id, stage_state, progress_point "
        + "FROM raid_stage_state WHERE raid_serial=? ORDER BY phase_number ASC";
    List<StageView> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new StageView(
              rs.getInt(1), safeString(rs.getString(2)), rs.getInt(3), rs.getInt(4)));
        }
      }
    }
    return rows;
  }

  static ContainerPayload encodeMembers(List<MemberView> members) {
    List<byte[]> items = new ArrayList<>(members.size());
    for (MemberView m : members) {
      PacketWriter w = new PacketWriter();
      w.u64(m.accountId())
          .u64(m.characterId())
          .bytes(RoleListBuilder.wstr(m.playerName()))
          .u32(m.wireMemberState())
          .u16(RaidInstanceService.RaidWire.LOGOUT_TIME_TAG16)
          .u16(RaidInstanceService.RaidWire.DATETIME_TYPE_TAG16)
          .u64(toDotNetTicks(m.logoutTimeMs()))
          .u32(m.classType())
          .u32(m.level())
          .u64(Math.max(0L, m.villageDps()))
          .u8(m.inWaitingVillage() ? 1 : 0)
          .u8(0)
          .u32(m.partyIndex())
          .u32(Math.max(0, m.overPower()))
          .u8(0);
      items.add(w.toByteArray());
    }
    return ContainerPayload.arrayOf(items, RaidInstanceService.RaidWire.MEMBER_ELEM_TYPE16);
  }

  static ContainerPayload encodeStageInfos(RaidFullSnapshot snap) {
    Map<Integer, StageView> byPhase = new LinkedHashMap<>();
    for (StageView st : snap.stages()) {
      byPhase.put(st.phaseNumber(), st);
    }
    int phases = Math.max(snap.maxPhases(), byPhase.size());
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(Math.max(1, phases));
    for (int stage = 1; stage <= phases; stage++) {
      StageView recorded = byPhase.get(stage);
      int state = resolveStageState(recorded, stage, snap.currentPhase());
      int progress = recorded != null ? recorded.progressPoint() : snap.progressPoint();
      byte[] key = new PacketWriter().u32(stage).toByteArray();
      byte[] val = new PacketWriter().u32(state).u32(progress).toByteArray();
      entries.add(Map.entry(key, val));
    }
    return ContainerPayload.mapOf(entries, 0, RaidInstanceService.RaidWire.STAGE_INFO_VAL_TYPE16);
  }

  private static int resolveStageState(StageView recorded, int stage, int currentPhase) {
    if (recorded != null) {
      return recorded.stageState();
    }
    return stage <= currentPhase ? 2 : 0;
  }

  static int raidStateCode(String state) {
    if (state == null) {
      return 0;
    }
    return switch (state) {
      case "IN_PROGRESS" -> 1;
      case "CLEARED" -> 2;
      case "FAILED" -> 3;
      case "DISBANDED" -> 4;
      default -> 0;
    };
  }

  private static String safeString(String value) {
    return value == null ? "" : value;
  }
}
