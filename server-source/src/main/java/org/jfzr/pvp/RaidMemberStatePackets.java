// 【模块职责】更新队员资料、进出等待区、离队与准备状态。
// 【上游与下游】从队伍成员指令进入；经事务更新成员，把结果发给当前队友。
// 【线程与不变量】队伍和成员必须真实存在，队友通知沿用事务后快照。
// 【修改指南】改离队/准备时比对成员表、等待区标志与队友回包。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.OP_AUTO_JOIN_DELAY;
import static org.jfzr.pvp.RaidInstanceService.OP_CHANGE_READY;
import static org.jfzr.pvp.RaidInstanceService.OP_JOIN_WAITING;
import static org.jfzr.pvp.RaidInstanceService.OP_LEAVE_RAID;
import static org.jfzr.pvp.RaidInstanceService.OP_LEAVE_WAITING;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RaidTables;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;

final class RaidMemberStatePackets {
  private RaidMemberStatePackets() {}

  private static final int MAX_MEMBER_LEVEL = 200;
  private static final long MAX_VILLAGE_DPS = 1_000_000_000_000L;
  private static final int MAX_OVER_POWER = 100_000_000;

  private record LeaveOpOutcome(
      boolean ok, boolean delayed, long newLeaderAccountId, long logoutTicks,
      RaidInstanceStore.RaidSnapshot snapshot) {}

  static void handleUpdateMemberInfo(
      P12WaveStateDao dao, int characterId, byte[] body, Map<String, Object> overrides) {
    if (characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("MemberCount", 0);
      return;
    }
    int level = -1;
    long villageDps = -1L;
    int overPower = -1;
    if (body.length >= 16) {
      PacketReader r = new PacketReader(body);
      long rawLevel = r.u32();
      long rawDps = r.u64();
      long rawOverPower = r.u32();
      level = rawLevel <= 0L ? -1 : (int) Math.min(rawLevel, MAX_MEMBER_LEVEL);
      villageDps = rawDps < 0L ? 0L : Math.min(rawDps, MAX_VILLAGE_DPS);
      overPower = rawOverPower < 0L ? 0 : (int) Math.min(rawOverPower, MAX_OVER_POWER);
    }
    final int fLevel = level;
    final long fDps = villageDps;
    final int fOverPower = overPower;
    final boolean hasUpdate = body.length >= 16;
    int[] raidHolder = {0};
    List<RaidInstanceStore.MemberRow> members = dao.runAtomic(hasUpdate, conn -> {
      if (!hasUpdate && !RaidDirectory.hasRaidTable(conn)) {
        return List.of();
      }
      if (hasUpdate) {
        RaidTables.install(conn);
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return hasUpdate ? null : List.of();
      }
      raidHolder[0] = active;
      if (hasUpdate) {
        int resolvedLevel = fLevel > 0 ? fLevel : RaidInstanceStore.loadMemberLevel(conn, characterId);
        // 禁止经 UpdateRaidMemberInfo 绕过 ChangeRaidReadyState / JoinWaitingVillage 直接改写准备态与等待区标志
        RaidInstanceStore.updateMemberProfile(
            conn, active, characterId, resolvedLevel, fDps, fOverPower, null, null);
      }
      return RaidInstanceStore.loadMembers(conn, active);
    });
    if (members == null) {
      overrides.put("Result", 1);
      overrides.put("MemberCount", 0);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("RaidSerial", raidHolder[0]);
    overrides.put("UpdateMemberInfos", RaidPackets.encodeMembers(members));
    overrides.put("MemberCount", members.size());
  }

  static void handleMemberStateOpcode(
      P12WaveStateDao dao, int characterId, String account, int op, byte[] body,
      Map<String, Object> overrides) {
    long oidPlayer = Math.max(0L, characterId);
    if (op == OP_LEAVE_RAID) {
      handleLeaveRaidOpcode(dao, characterId, oidPlayer, account, body, overrides);
      return;
    }
    if (op == OP_CHANGE_READY) {
      handleChangeReadyOpcode(dao, characterId, oidPlayer, body, overrides);
      return;
    }
    if (op == OP_AUTO_JOIN_DELAY) {
      RaidMemberRecovery.handleAutoJoinDelay(dao, characterId, body, overrides);
      return;
    }
    RaidPackets.SerialReq req = RaidPackets.decodeOptionalSerial(body);
    if (!req.valid()) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", 0);
      overrides.put("OidPlayer", oidPlayer);
      return;
    }
    int[] serialOut = {0};
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    boolean ok = dao.runAtomic(true, conn -> {
      if (!RaidDirectory.hasRaidTable(conn)) {
        return false;
      }
      int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0 || !RaidInstanceStore.isMember(conn, active, characterId)) {
        return false;
      }
      RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, active);
      if (info == null || !"RECRUITING".equals(info.state())) {
        return false;
      }
      serialOut[0] = active;
      if (op == OP_AUTO_JOIN_DELAY) {
        if (!RaidInstanceStore.setMemberActive(conn, active, characterId)) {
          return false;
        }
        snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
        return true;
      }
      RaidInstanceStore.updateMemberFlag(conn, "in_waiting_village", active, characterId, op == OP_JOIN_WAITING);
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      return true;
    });
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("RaidSerial", serialOut[0]);
    overrides.put("OidPlayer", oidPlayer);
    if (ok && snapOut[0] != null && (op == OP_JOIN_WAITING || op == OP_LEAVE_WAITING)) {
      RaidSessionDelivery.broadcastToMembers(snapOut[0].memberIds(), characterId, RaidNotifications.encodeSetRaidInfo(snapOut[0]));
    }
  }

  private static void handleLeaveRaidOpcode(
      P12WaveStateDao dao, int characterId, long oidPlayer, String account, byte[] body,
      Map<String, Object> overrides) {
    RaidPackets.LeaveReq req = RaidPackets.decodeLeave(body);
    if (!req.valid()) {
      putLeaveRaidOverrides(overrides, 1, 0, oidPlayer, account, 0L, false, 0L);
      return;
    }
    int[] serialOut = {0};
    long now = System.currentTimeMillis();
    LeaveOpOutcome outcome = dao.runAtomic(true,
        conn -> leaveRaidOpcodeAtomic(conn, req, characterId, now, serialOut));
    boolean actualDelay = outcome.ok() && outcome.delayed();
    long logoutTicks = actualDelay ? outcome.logoutTicks() : 0L;
    putLeaveRaidOverrides(
        overrides, outcome.ok() ? 0 : 1, serialOut[0], oidPlayer, account,
        outcome.newLeaderAccountId(), actualDelay, logoutTicks);
    if (outcome.ok() && outcome.snapshot() != null) {
      RaidInstanceService.emitEvent(RaidEventType.LEFT, serialOut[0], characterId, characterId, actualDelay ? "DELAY" : "");
      Packet leavePkt = RaidNotifications.encodeLeaveRaid(
          serialOut[0], characterId, account, outcome.newLeaderAccountId(), actualDelay, logoutTicks);
      String state = outcome.snapshot().state();
      if (!"DISBANDED".equals(state) && !"FAILED".equals(state)) {
        RaidSessionDelivery.broadcastToMembers(outcome.snapshot().memberIds(), characterId, leavePkt, RaidNotifications.encodeSetRaidInfo(outcome.snapshot()));
      } else {
        RaidSessionDelivery.broadcastToMembers(outcome.snapshot().memberIds(), characterId, leavePkt);
      }
    }
  }

  private static LeaveOpOutcome leaveRaidOpcodeAtomic(
      Connection conn, RaidPackets.LeaveReq req, int characterId, long now, int[] serialOut)
      throws SQLException {
    if (!RaidDirectory.hasRaidTable(conn)) {
      return new LeaveOpOutcome(false, false, 0L, 0L, null);
    }
    int active = req.raidSerial() > 0 ? req.raidSerial() : RaidInstanceStore.findActiveRaid(conn, characterId);
    if (active <= 0) {
      return new LeaveOpOutcome(false, false, 0L, 0L, null);
    }
    serialOut[0] = active;
    RaidInstanceStore.RaidStateInfo stateInfo = RaidInstanceStore.loadRaidStateInfo(conn, active);
    if (stateInfo == null) {
      return new LeaveOpOutcome(false, false, 0L, 0L, null);
    }
    if (req.isDelay() && "IN_PROGRESS".equals(stateInfo.state())) {
      if (!RaidInstanceStore.markMemberDelayed(conn, active, characterId, now)) {
        return new LeaveOpOutcome(false, false, 0L, 0L, null);
      }
      return new LeaveOpOutcome(
          true, true, 0L, RaidInstanceService.toDotNetTicks(now), RaidInstanceStore.loadRaidSnapshot(conn, active));
    }
    RaidInstanceStore.LeaveOutcome res =
        RaidInstanceStore.leaveRaidWithOutcome(conn, active, characterId, now);
    RaidInstanceStore.RaidSnapshot snap =
        res.removed() ? RaidInstanceStore.loadRaidSnapshot(conn, active) : null;
    return new LeaveOpOutcome(res.removed(), false, res.newLeaderAccountId(), 0L, snap);
  }

  private static void putLeaveRaidOverrides(
      Map<String, Object> overrides, int result, int raidSerial, long oidPlayer, String account,
      long newLeaderAccountId, boolean isDelay, long logoutTime) {
    overrides.put("Result", result);
    overrides.put("RaidSerial", raidSerial);
    overrides.put("OidPlayer", oidPlayer);
    overrides.put("AccountId", account);
    overrides.put("ChangeLeaderOidAccount", newLeaderAccountId);
    overrides.put("IsDelay", isDelay);
    overrides.put("LogoutTime", logoutTime);
  }

  private static void handleChangeReadyOpcode(
      P12WaveStateDao dao, int characterId, long oidPlayer, byte[] body, Map<String, Object> overrides) {
    RaidPackets.ReadyStateReq req = RaidPackets.decodeReadyState(body);
    if (!req.valid()) {
      overrides.put("Result", 1);
      overrides.put("MemberState", 0);
      overrides.put("OidPlayer", oidPlayer);
      return;
    }
    int[] memberStateOut = {0};
    boolean[] nextReadyOut = {false};
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    boolean ok = dao.runAtomic(true, conn -> {
      if (!RaidDirectory.hasRaidTable(conn)) {
        return false;
      }
      int active = RaidInstanceStore.findActiveRaid(conn, characterId);
      if (active <= 0) {
        return false;
      }
      RaidInstanceStore.RaidStateInfo info = RaidInstanceStore.loadRaidStateInfo(conn, active);
      if (info == null || !"RECRUITING".equals(info.state())) {
        return false;
      }
      RaidInstanceStore.MemberRow row = RaidInstanceStore.loadMember(conn, active, characterId);
      if (row == null) {
        return false;
      }
      boolean nextReady = req.explicit() ? req.ready() : !row.isReady();
      RaidInstanceStore.updateMemberFlag(conn, "is_ready", active, characterId, nextReady);
      memberStateOut[0] = nextReady ? 2 : 1;
      nextReadyOut[0] = nextReady;
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      return true;
    });
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("MemberState", memberStateOut[0]);
    overrides.put("OidPlayer", oidPlayer);
    if (ok && snapOut[0] != null) {
      RaidSessionDelivery.broadcastToMembers(
          snapOut[0].memberIds(), characterId, RaidNotifications.encodeChangeRaidReadyState(characterId, nextReadyOut[0]));
    }
  }
}
