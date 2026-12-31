// 【模块职责】记录伤害、推进副本阶段，并处理失败与重试。
// 【上游与下游】战斗回调和阶段控制调用；输出真实的阶段快照与事件。
// 【线程与不变量】只认可持久化的阶段状态，通知不改变事务内的原阶段顺序。
// 【修改指南】改推进逻辑时重放对局、结算与失败重试并比对阶段表。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.pvp.RaidInstanceService.RaidClearOutcome;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;
import org.jfzr.pvp.RaidInstanceService.StageEntry;
import org.jfzr.pvp.RaidInstanceService.StageStateSnapshot;

final class RaidCombatProgress {
  private RaidCombatProgress() {}

  private record AdvanceResult(
      int nextPhase, int maxPhases, int progressPoint, long updatedAtMs,
      List<Integer> memberIds, List<RaidInstanceStore.StageStateRecord> stageStates) {}

  static boolean retryFailedRaid(P12WaveStateDao dao, int raidSerial, int leaderId) {
    if (dao == null || raidSerial <= 0 || leaderId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.retryFailedRaid(
          conn, raidSerial, leaderId, System.currentTimeMillis());
    });
  }

  static boolean recordMemberDamage(
      P12WaveStateDao dao, int raidSerial, int characterId, long damage) {
    if (dao == null || raidSerial <= 0 || characterId <= 0 || damage <= 0L) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.addMemberDamage(conn, raidSerial, characterId, damage);
    });
  }

  static int advancePhaseInternal(
      P12WaveStateDao dao, int raidSerial, int expectedPhase, int progressDelta, String stageId) {
    if (dao == null || raidSerial <= 0) {
      return -1;
    }
    AdvanceResult result = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int current = 0;
      int max = 0;
      String state = "";
      int progress = 0;
      try (PreparedStatement ps = conn.prepareStatement(
          "SELECT current_phase, max_phases, state, progress_point FROM raid_instance WHERE raid_serial=?")) {
        ps.setInt(1, raidSerial);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return new AdvanceResult(-1, 0, 0, 0L, List.of(), List.of());
          }
          current = rs.getInt(1);
          max = rs.getInt(2);
          state = rs.getString(3);
          progress = rs.getInt(4);
        }
      }
      if (!"IN_PROGRESS".equals(state) || current >= max) {
        return new AdvanceResult(-1, 0, 0, 0L, List.of(), List.of());
      }
      if (expectedPhase > 0 && current != expectedPhase) {
        return new AdvanceResult(-1, 0, 0, 0L, List.of(), List.of());
      }
      int delta = Math.max(0, progressDelta);
      int next = current + 1;
      int nextProgress = progress + delta;
      long now = System.currentTimeMillis();
      try (PreparedStatement up = conn.prepareStatement(
          "UPDATE raid_instance SET current_phase=?, progress_point=progress_point+?, "
              + "updated_at=? WHERE raid_serial=? AND state='IN_PROGRESS' "
              + "AND current_phase=? AND current_phase < max_phases")) {
        up.setInt(1, next);
        up.setInt(2, delta);
        up.setLong(3, now);
        up.setInt(4, raidSerial);
        up.setInt(5, current);
        if (up.executeUpdate() != 1) {
          return new AdvanceResult(-1, 0, 0, 0L, List.of(), List.of());
        }
      }
      int completedPhase = Math.max(1, current);
      RaidInstanceStore.upsertStageState(conn, raidSerial, completedPhase, stageId, 2, nextProgress, now);
      if (next > completedPhase) {
        RaidInstanceStore.upsertStageState(conn, raidSerial, next, "", 1, nextProgress, now);
      }
      return new AdvanceResult(
          next, max, nextProgress, now,
          RaidInstanceStore.loadMemberIds(conn, raidSerial),
          List.copyOf(RaidInstanceStore.loadStageStates(conn, raidSerial)));
    });
    if (result.nextPhase() >= 0 && !result.memberIds().isEmpty()) {
      ContainerPayload stageList = RaidPackets.encodeStageStates(
          raidSerial, result.nextPhase(), result.maxPhases(), result.progressPoint(),
          "IN_PROGRESS", result.stageStates());
      RaidSessionDelivery.broadcastToMembers(
          result.memberIds(), 0,
          RaidNotifications.encodeUpdateAllRaidStageState(RaidInstanceService.toDotNetTicks(result.updatedAtMs()), stageList));
    }
    if (result.nextPhase() > 0) {
      RaidInstanceService.emitEvent(RaidEventType.STAGE_ADVANCED, raidSerial, 0, result.nextPhase(), stageId);
    }
    return result.nextPhase();
  }

  static boolean recordCombatDamage(
      P12WaveStateDao dao, int raidSerial, int characterId, long damage) {
    return recordMemberDamage(dao, raidSerial, characterId, damage);
  }

  static StageStateSnapshot completeCurrentStage(
      P12WaveStateDao dao, int raidSerial, String stageId, int progressDelta) {
    int next = advancePhaseInternal(dao, raidSerial, 0, Math.max(1, progressDelta), stageId);
    if (next < 0) {
      return null;
    }
    return syncStageStates(dao, raidSerial);
  }

  // 边界外集成点说明：生产战斗主链路调用 settleCombatClear 属于战斗关卡模块接线，需由战斗主链路归属方在最终关卡结算处接入。
  static RaidClearOutcome settleCombatClear(
      P12WaveStateDao dao, int raidSerial, String weekKey,
      long goldPool, long diaPool, String bossItemId) {
    RaidClearOutcome outcome = RaidLootSettlement.completeRaidClear(dao, raidSerial, weekKey, goldPool, diaPool, bossItemId);
    RaidInstanceService.emitEvent(RaidEventType.CLEARED, raidSerial, 0, 0, outcome.regionId());
    return outcome;
  }

  static StageStateSnapshot syncStageStates(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return null;
    }
    try (Connection conn = dao.database().open()) {
      if (!RaidDirectory.hasRaidTable(conn)) {
        return null;
      }
      return readStageStateSnapshot(conn, raidSerial);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to sync raid stage states", failure);
    }
  }

  static StageStateSnapshot readStageStateSnapshot(Connection conn, int raidSerial)
      throws SQLException {
    RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, raidSerial);
    if (detail == null) {
      return null;
    }
    List<RaidInstanceStore.StageStateRecord> rows = RaidInstanceStore.loadStageStates(conn, raidSerial);
    List<StageEntry> entries = new ArrayList<>(rows.size());
    long latestTs = detail.updatedAt();
    for (var row : rows) {
      entries.add(new StageEntry(
          row.phaseNumber(), row.stageId(), row.stageState(), row.progressPoint(), row.updatedAt()));
      if (row.updatedAt() > latestTs) {
        latestTs = row.updatedAt();
      }
    }
    return new StageStateSnapshot(
        detail.raidSerial(), detail.currentPhase(), detail.maxPhases(),
        detail.progressPoint(), detail.state(), latestTs, List.copyOf(entries));
  }

  static boolean failRaid(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return false;
    }
    List<Integer> members = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      if (!RaidInstanceStore.failRaid(conn, raidSerial, System.currentTimeMillis())) {
        return null;
      }
      return RaidInstanceStore.loadMemberIds(conn, raidSerial);
    });
    if (members == null) {
      return false;
    }
    RaidSessionDelivery.broadcastToMembers(members, 0, RaidNotifications.encodeRaidFail());
    RaidInstanceService.emitEvent(RaidEventType.FAILED, raidSerial, 0, 0, "");
    return true;
  }

  static boolean failRaid(P12WaveStateDao dao, int raidSerial, int actorId) {
    if (dao == null || raidSerial <= 0 || actorId <= 0) {
      return false;
    }
    List<Integer> members = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      if (!RaidInstanceStore.failRaidByLeader(conn, raidSerial, actorId, System.currentTimeMillis())) {
        return null;
      }
      return RaidInstanceStore.loadMemberIds(conn, raidSerial);
    });
    if (members == null) {
      return false;
    }
    RaidSessionDelivery.broadcastToMembers(members, actorId, RaidNotifications.encodeRaidFail());
    RaidInstanceService.emitEvent(RaidEventType.FAILED, raidSerial, actorId, 0, "");
    return true;
  }

  static boolean markMemberDelayed(
      P12WaveStateDao dao, int raidSerial, int characterId, long logoutTimeMs) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return false;
    }
    long ts = logoutTimeMs > 0L ? logoutTimeMs : System.currentTimeMillis();
    return dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      return RaidInstanceStore.markMemberDelayed(conn, raidSerial, characterId, ts);
    });
  }
}
