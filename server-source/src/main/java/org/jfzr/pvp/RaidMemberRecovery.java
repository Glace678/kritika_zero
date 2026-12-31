// 【模块职责】移出超时离线成员，并允许合法延迟成员重新归队。
// 【上游与下游】超时移除或延迟归队指令进入；将事务结果交给事件与广播。
// 【线程与不变量】成员和队友通知来源于同一份事务结果，失败不播报成功。
// 【修改指南】动宽限时间或自动归队时，同时核对成员表与队友收到的状态。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.DEFAULT_DISCONNECT_GRACE_MS;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;

final class RaidMemberRecovery {
  private RaidMemberRecovery() {}

  private record RemovedMemberInfo(int characterId, String playerName, boolean wasLeader) {}

  private record TimeoutRemovalResult(
      int raidSerial, List<RemovedMemberInfo> removed, int newLeaderId,
      long newLeaderAccountId, String terminalState, RaidInstanceStore.RaidSnapshot snapshot) {}

  private record AutoJoinOutcome(int raidSerial, RaidInstanceStore.RaidSnapshot snapshot) {}

  static void handleRemoveTimeoutMembers(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    if (actorId <= 0) {
      rejectTimeoutRemoval(overrides);
      return;
    }
    long clientThresholdMs = DEFAULT_DISCONNECT_GRACE_MS;
    if (body != null && body.length >= 8) {
      clientThresholdMs = new PacketReader(body).u64();
    } else if (body != null && body.length >= 4) {
      clientThresholdMs = new PacketReader(body).u32();
    }
    long effectiveThresholdMs = Math.max(DEFAULT_DISCONNECT_GRACE_MS, clientThresholdMs);
    long now = System.currentTimeMillis();
    long cutoffMs = now - effectiveThresholdMs;
    TimeoutRemovalResult res = dao.runAtomic(true,
        conn -> removeTimeoutMembersAtomic(conn, actorId, cutoffMs, now));
    if (res == null) {
      rejectTimeoutRemoval(overrides);
      return;
    }
    if (!res.removed().isEmpty()) {
      broadcastTimeoutRemovals(res, actorId);
    }
    List<byte[]> encodedIds = new ArrayList<>(res.removed().size());
    for (RemovedMemberInfo info : res.removed()) {
      PacketWriter w = new PacketWriter();
      w.u64(info.characterId());
      encodedIds.add(w.toByteArray());
    }
    overrides.put("Result", 0);
    overrides.put("RaidSerial", res.raidSerial());
    overrides.put("TimeoutMembers", P12BinaryWireCodec.ContainerPayload.arrayOf(encodedIds, 0));
    overrides.put("RemovedCount", res.removed().size());
  }

  private static void rejectTimeoutRemoval(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("RaidSerial", 0);
    overrides.put("RemovedCount", 0);
  }

  private static TimeoutRemovalResult removeTimeoutMembersAtomic(
      Connection conn, int actorId, long cutoffMs, long now) throws SQLException {
    RaidInstanceStore.ensureSchema(conn);
    int active = RaidInstanceStore.findActiveRaid(conn, actorId);
    if (active <= 0) {
      return null;
    }
    RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
    RaidInstanceStore.MemberDetail actor = RaidInstanceStore.loadMemberDetail(conn, active, actorId);
    if (detail == null || actor == null) {
      return null;
    }
    if (!canRemoveTimeoutMembers(conn, detail, actor, cutoffMs)) {
      return null;
    }
    List<Integer> timedOut = RaidInstanceStore.loadTimedOutMemberIds(conn, active, cutoffMs);
    if (timedOut.isEmpty()) {
      return new TimeoutRemovalResult(active, List.of(), 0, 0L, null, null);
    }
    List<RemovedMemberInfo> removed = new ArrayList<>(timedOut.size());
    boolean leaderRemoved = false;
    for (int id : timedOut) {
      RaidInstanceStore.MemberProfile profile = RaidInstanceStore.loadMemberProfile(conn, active, id);
      String name = profile != null && profile.playerName() != null ? profile.playerName() : "";
      boolean wasLeader = id == detail.leaderId();
      RaidInstanceStore.removeMember(conn, active, id);
      removed.add(new RemovedMemberInfo(id, name, wasLeader));
      if (wasLeader) {
        leaderRemoved = true;
      }
    }
    return finalizeTimeoutRemoval(conn, active, detail, removed, leaderRemoved, now);
  }

  private static boolean canRemoveTimeoutMembers(
      Connection conn, RaidInstanceStore.RaidDetail detail,
      RaidInstanceStore.MemberDetail actor, long cutoffMs) throws SQLException {
    if (detail.leaderId() == actor.characterId()) {
      return true;
    }
    if (actor.isDelayed()) {
      return false;
    }
    RaidInstanceStore.MemberDetail leader =
        RaidInstanceStore.loadMemberDetail(conn, detail.raidSerial(), detail.leaderId());
    return leader != null && leader.isDelayed()
        && leader.logoutTimeMs() > 0L && leader.logoutTimeMs() <= cutoffMs;
  }

  private static TimeoutRemovalResult finalizeTimeoutRemoval(
      Connection conn, int active, RaidInstanceStore.RaidDetail detail,
      List<RemovedMemberInfo> removed, boolean leaderRemoved, long now) throws SQLException {
    int newLeaderId = 0;
    long newLeaderAccountId = 0L;
    String terminalState = null;
    RaidInstanceStore.NextLeader next = RaidInstanceStore.findNextOnlineMember(conn, active);
    if (next == null) {
      if ("IN_PROGRESS".equals(detail.state())) {
        RaidInstanceStore.failRaidInTx(conn, active, now);
        terminalState = "FAILED";
      } else {
        RaidInstanceStore.disbandRaid(conn, active, now);
        terminalState = "DISBANDED";
      }
    } else if (leaderRemoved) {
      RaidInstanceStore.transferLeader(conn, active, next, now);
      newLeaderId = next.characterId();
      newLeaderAccountId = next.accountId();
    }
    RaidInstanceStore.RaidSnapshot snap = RaidInstanceStore.loadRaidSnapshot(conn, active);
    return new TimeoutRemovalResult(
        active, List.copyOf(removed), newLeaderId, newLeaderAccountId, terminalState, snap);
  }

  private static void broadcastTimeoutRemovals(TimeoutRemovalResult res, int actorId) {
    for (RemovedMemberInfo info : res.removed()) {
      RaidInstanceService.emitEvent(RaidEventType.KICKED, res.raidSerial(), actorId, info.characterId(), "TIMEOUT");
    }
    if (res.newLeaderId() > 0) {
      RaidInstanceService.emitEvent(RaidEventType.LEADER_CHANGED, res.raidSerial(), actorId, res.newLeaderId(), "");
    }
    if ("FAILED".equals(res.terminalState())) {
      RaidInstanceService.emitEvent(RaidEventType.FAILED, res.raidSerial(), actorId, 0, "TIMEOUT");
    } else if ("DISBANDED".equals(res.terminalState())) {
      RaidInstanceService.emitEvent(RaidEventType.DISBANDED, res.raidSerial(), actorId, 0, "TIMEOUT");
    }
    RaidInstanceStore.RaidSnapshot snap = res.snapshot();
    if (snap == null || snap.memberIds().isEmpty()) {
      return;
    }
    List<Packet> packets = new ArrayList<>(res.removed().size() + 1);
    for (RemovedMemberInfo info : res.removed()) {
      long leaderAcct = info.wasLeader() ? res.newLeaderAccountId() : 0L;
      packets.add(RaidNotifications.encodeLeaveRaid(
          res.raidSerial(), info.characterId(), info.playerName(), leaderAcct, false, 0L));
    }
    if (!"DISBANDED".equals(snap.state()) && !"FAILED".equals(snap.state())) {
      packets.add(RaidNotifications.encodeSetRaidInfo(snap));
    }
    RaidSessionDelivery.broadcastToMembers(snap.memberIds(), 0, packets.toArray(Packet[]::new));
  }

  static void handleAutoJoinDelay(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", 0);
      overrides.put("OidPlayer", 0L);
      return;
    }
    int reqSerial = body != null && body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    long now = System.currentTimeMillis();
    AutoJoinOutcome outcome = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findDelayedActiveRaid(conn, characterId, reqSerial);
      if (active <= 0) {
        return new AutoJoinOutcome(0, null);
      }
      RaidInstanceStore.MemberDetail member = RaidInstanceStore.loadMemberDetail(conn, active, characterId);
      if (member == null || !member.isDelayed()) {
        return new AutoJoinOutcome(0, null);
      }
      if (member.logoutTimeMs() > 0L && (now - member.logoutTimeMs()) > DEFAULT_DISCONNECT_GRACE_MS) {
        return new AutoJoinOutcome(0, null);
      }
      if (!RaidInstanceStore.restoreDelayedMember(conn, active, characterId)) {
        return new AutoJoinOutcome(0, null);
      }
      return new AutoJoinOutcome(active, RaidInstanceStore.loadRaidSnapshot(conn, active));
    });
    int rejoinedSerial = outcome.raidSerial();
    if (rejoinedSerial > 0) {
      RaidInstanceService.emitEvent(RaidEventType.DELAY_REJOINED, rejoinedSerial, characterId, characterId, "");
      if (outcome.snapshot() != null) {
        RaidSessionDelivery.broadcastToMembers(outcome.snapshot().memberIds(), characterId, RaidNotifications.encodeSetRaidInfo(outcome.snapshot()));
      }
    }
    overrides.put("Result", rejoinedSerial > 0 ? 0 : 1);
    overrides.put("RaidSerial", rejoinedSerial);
    overrides.put("OidPlayer", rejoinedSerial > 0 ? (long) characterId : 0L);
  }
}
