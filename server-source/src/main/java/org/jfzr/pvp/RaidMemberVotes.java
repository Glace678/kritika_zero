// 【模块职责】处理队长移交、队伍位置与投票踢人。
// 【上游与下游】管理指令进来；经 RaidInstanceStore 修改成员，成功后广播。
// 【线程与不变量】谁有权操作及投票顺序由原事务决定；不要提前广播。
// 【修改指南】调队、移交或票数变更后，用原有成员和领队场景复测。
package org.jfzr.pvp;

import static org.jfzr.pvp.RaidInstanceService.KICK_VOTE_TTL_MS;
import static org.jfzr.pvp.RaidInstanceService.MAX_PARTY_INDEX;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.pvp.RaidInstanceService.RaidEventType;

final class RaidMemberVotes {
  private RaidMemberVotes() {}

  private static List<Integer> withTargetRecipient(List<Integer> memberIds, int targetId) {
    List<Integer> recipients = new ArrayList<>(memberIds == null ? List.of() : memberIds);
    if (targetId > 0 && !recipients.contains(targetId)) {
      recipients.add(targetId);
    }
    return recipients;
  }

  static void handleChangeLeader(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    int targetId = readTargetId(body);
    if (actorId <= 0 || targetId <= 0 || targetId == actorId) {
      overrides.put("Result", 1);
      overrides.put("RaidSerial", 0);
      overrides.put("ChangeLeaderOidAccount", 0L);
      return;
    }
    long[] out = {0L, -1L};
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() != actorId
          || (!"RECRUITING".equals(detail.state()) && !"IN_PROGRESS".equals(detail.state()))) {
        return null;
      }
      RaidInstanceStore.MemberDetail target = RaidInstanceStore.loadMemberDetail(conn, active, targetId);
      if (target == null || target.isDelayed()) {
        return null;
      }
      RaidInstanceStore.transferLeader(
          conn, active, new RaidInstanceStore.NextLeader(target.characterId(), target.accountId()),
          System.currentTimeMillis());
      out[0] = active;
      out[1] = target.accountId();
      return null;
    });
    boolean ok = out[0] > 0L;
    if (ok) {
      RaidInstanceService.emitEvent(RaidEventType.LEADER_CHANGED, (int) out[0], actorId, targetId, "");
    }
    overrides.put("Result", ok ? 0 : 1);
    overrides.put("RaidSerial", (int) out[0]);
    overrides.put("ChangeLeaderOidAccount", ok ? out[1] : 0L);
  }

  static void handleSetRaidParty(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    int[] parsed = readTargetAndFlag(body);
    int targetId = parsed[0];
    int partyIndex = parsed[1];
    if (actorId <= 0 || targetId <= 0 || partyIndex < 0 || partyIndex > MAX_PARTY_INDEX) {
      overrides.put("Result", 1);
      overrides.put("NewPartyType", 0L);
      overrides.put("OidPlayer", 0L);
      return;
    }
    int updatedRaid = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return 0;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() != actorId || !"RECRUITING".equals(detail.state())) {
        return 0;
      }
      return RaidInstanceStore.setMemberParty(conn, active, targetId, partyIndex) ? active : 0;
    });
    if (updatedRaid > 0) {
      RaidInstanceService.emitEvent(RaidEventType.PARTY_CHANGED, updatedRaid, actorId, targetId, String.valueOf(partyIndex));
    }
    overrides.put("Result", updatedRaid > 0 ? 0 : 1);
    overrides.put("NewPartyType", updatedRaid > 0 ? (long) partyIndex : 0L);
    overrides.put("OidPlayer", updatedRaid > 0 ? (long) targetId : 0L);
  }

  static void handleKickMember(
      P12WaveStateDao dao, int actorId, byte[] body, Map<String, Object> overrides) {
    int targetId = readTargetId(body);
    if (actorId <= 0 || targetId <= 0 || targetId == actorId) {
      overrides.put("Result", 1);
      overrides.put("OidPlayer", 0L);
      return;
    }
    int[] outcome = {0, 0}; // [raidSerial, kickedDirectly(1)/voteStarted(2)]
    String[] targetAccountOut = {""};
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      if (detail == null || detail.leaderId() == targetId
          || !RaidInstanceStore.isMember(conn, active, targetId)) {
        return null;
      }
      if ("RECRUITING".equals(detail.state())) {
        if (detail.leaderId() != actorId) {
          return null;
        }
        RaidInstanceStore.MemberProfile targetProfile =
            RaidInstanceStore.loadMemberProfile(conn, active, targetId);
        targetAccountOut[0] = targetProfile != null && targetProfile.playerName() != null
            ? targetProfile.playerName() : "";
        RaidInstanceStore.removeMember(conn, active, targetId);
        snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
        outcome[0] = active;
        outcome[1] = 1;
        return null;
      }
      if (!"IN_PROGRESS".equals(detail.state())) {
        return null;
      }
      long now = System.currentTimeMillis();
      RaidInstanceStore.KickVoteRecord existing = RaidInstanceStore.loadKickVote(conn, active);
      if (existing != null && existing.expiresAt() > now) {
        return null;
      }
      if (existing != null) {
        RaidInstanceStore.deleteKickVote(conn, active);
      }
      if (RaidInstanceStore.countMembers(conn, active) < 3) {
        return null;
      }
      RaidInstanceStore.upsertKickVote(
          conn, active, actorId, targetId, String.valueOf(actorId), "", now, now + KICK_VOTE_TTL_MS);
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      outcome[0] = active;
      outcome[1] = 2;
      return null;
    });
    if (outcome[1] == 1 && snapOut[0] != null) {
      RaidInstanceService.emitEvent(RaidEventType.KICKED, outcome[0], actorId, targetId, "direct");
      Packet leavePkt = RaidNotifications.encodeLeaveRaid(outcome[0], targetId, targetAccountOut[0], 0L, false, 0L);
      RaidSessionDelivery.broadcastToMembers(
          withTargetRecipient(snapOut[0].memberIds(), targetId),
          actorId, leavePkt, RaidNotifications.encodeSetRaidInfo(snapOut[0]));
    } else if (outcome[1] == 2 && snapOut[0] != null) {
      RaidSessionDelivery.broadcastToMembers(
          snapOut[0].memberIds(), actorId, RaidNotifications.encodeKickMember(targetId), RaidNotifications.encodeSetRaidInfo(snapOut[0]));
    }
    overrides.put("Result", outcome[0] > 0 ? 0 : 1);
    overrides.put("OidPlayer", outcome[0] > 0 ? (long) targetId : 0L);
  }

  static void handleAnswerKick(
      P12WaveStateDao dao, int voterId, byte[] body, Map<String, Object> overrides) {
    if (voterId <= 0 || body.length < 1) {
      overrides.put("Result", 1);
      overrides.put("VoteResult", 0);
      overrides.put("OidPlayer", 0L);
      return;
    }
    boolean approve = body[0] != 0;
    int[] res = {0, 0, 0}; // [ok, voteResult(0=pending,1=passed,2=rejected), targetId]
    int[] raidHolder = {0};
    String[] targetAccountOut = {""};
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, voterId);
      if (active <= 0) {
        return null;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      RaidInstanceStore.KickVoteRecord vote = RaidInstanceStore.loadKickVote(conn, active);
      long now = System.currentTimeMillis();
      if (vote == null) {
        return null;
      }
      if (vote.expiresAt() <= now
          || detail == null || !"IN_PROGRESS".equals(detail.state())
          || !RaidInstanceStore.isMember(conn, active, vote.targetId())) {
        RaidInstanceStore.deleteKickVote(conn, active);
        return null;
      }
      if (voterId == vote.targetId()) {
        return null;
      }
      Set<Integer> eligibleSet = new LinkedHashSet<>(RaidInstanceStore.loadMemberIds(conn, active));
      eligibleSet.remove(vote.targetId());
      if (!eligibleSet.contains(voterId)) {
        return null;
      }
      Set<Integer> yes = parseVoterIds(vote.yesVoters());
      Set<Integer> no = parseVoterIds(vote.noVoters());
      yes.retainAll(eligibleSet);
      no.retainAll(eligibleSet);
      if (yes.contains(voterId) || no.contains(voterId)) {
        return null;
      }
      if (approve) {
        yes.add(voterId);
      } else {
        no.add(voterId);
      }
      int eligible = Math.max(1, eligibleSet.size());
      raidHolder[0] = active;
      res[0] = 1;
      res[2] = vote.targetId();
      if (yes.size() * 2 > eligible) {
        RaidInstanceStore.MemberProfile targetProfile =
            RaidInstanceStore.loadMemberProfile(conn, active, vote.targetId());
        targetAccountOut[0] = targetProfile != null && targetProfile.playerName() != null
            ? targetProfile.playerName() : "";
        RaidInstanceStore.removeMember(conn, active, vote.targetId());
        RaidInstanceStore.deleteKickVote(conn, active);
        res[1] = 1;
      } else if (no.size() * 2 >= eligible) {
        RaidInstanceStore.deleteKickVote(conn, active);
        res[1] = 2;
      } else {
        RaidInstanceStore.upsertKickVote(
            conn, active, vote.initiatorId(), vote.targetId(),
            joinVoterIds(yes), joinVoterIds(no), vote.startedAt(), vote.expiresAt());
        res[1] = 0;
      }
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      return null;
    });
    if (res[0] == 1 && snapOut[0] != null) {
      if (res[1] == 1) {
        RaidInstanceService.emitEvent(RaidEventType.KICKED, raidHolder[0], voterId, res[2], "vote");
        Packet leavePkt = RaidNotifications.encodeLeaveRaid(raidHolder[0], res[2], targetAccountOut[0], 0L, false, 0L);
        RaidSessionDelivery.broadcastToMembers(
            withTargetRecipient(snapOut[0].memberIds(), res[2]),
            voterId, RaidNotifications.encodeAnswerKick(1, res[2]), leavePkt, RaidNotifications.encodeSetRaidInfo(snapOut[0]));
      } else {
        RaidSessionDelivery.broadcastToMembers(snapOut[0].memberIds(), voterId, RaidNotifications.encodeAnswerKick(res[1], res[2]));
      }
    }
    overrides.put("Result", res[0] == 1 ? 0 : 1);
    overrides.put("VoteResult", res[1]);
    overrides.put("OidPlayer", (long) res[2]);
  }

  static void handleCancelKick(
      P12WaveStateDao dao, int actorId, Map<String, Object> overrides) {
    if (actorId <= 0) {
      overrides.put("Result", 1);
      overrides.put("OidPlayer", 0L);
      return;
    }
    RaidInstanceStore.RaidSnapshot[] snapOut = new RaidInstanceStore.RaidSnapshot[1];
    int targetId = dao.runAtomic(true, conn -> {
      RaidInstanceStore.ensureSchema(conn);
      int active = RaidInstanceStore.findActiveRaid(conn, actorId);
      if (active <= 0) {
        return 0;
      }
      RaidInstanceStore.RaidDetail detail = RaidInstanceStore.loadRaidDetail(conn, active);
      RaidInstanceStore.KickVoteRecord vote = RaidInstanceStore.loadKickVote(conn, active);
      if (detail == null || vote == null) {
        return 0;
      }
      long now = System.currentTimeMillis();
      if (vote.expiresAt() <= now) {
        RaidInstanceStore.deleteKickVote(conn, active);
        return 0;
      }
      if (vote.initiatorId() != actorId && detail.leaderId() != actorId) {
        return 0;
      }
      RaidInstanceStore.deleteKickVote(conn, active);
      snapOut[0] = RaidInstanceStore.loadRaidSnapshot(conn, active);
      return vote.targetId();
    });
    if (targetId > 0 && snapOut[0] != null) {
      RaidSessionDelivery.broadcastToMembers(snapOut[0].memberIds(), actorId, RaidNotifications.encodeCancelKick(targetId));
    }
    overrides.put("Result", targetId > 0 ? 0 : 1);
    overrides.put("OidPlayer", (long) targetId);
  }

  private static int readTargetId(byte[] body) {
    if (body == null || body.length < 4) {
      return 0;
    }
    PacketReader r = new PacketReader(body);
    return body.length >= 8 ? (int) r.u64() : (int) r.u32();
  }

  private static int[] readTargetAndFlag(byte[] body) {
    if (body == null || body.length < 8) {
      return new int[] {0, -1};
    }
    PacketReader r = new PacketReader(body);
    int target = body.length >= 12 ? (int) r.u64() : (int) r.u32();
    int flag = (int) r.u32();
    return new int[] {target, flag};
  }

  private static Set<Integer> parseVoterIds(String raw) {
    Set<Integer> ids = new LinkedHashSet<>();
    if (raw == null || raw.isBlank()) {
      return ids;
    }
    for (String part : raw.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        ids.add(Integer.parseInt(trimmed));
      }
    }
    return ids;
  }

  private static String joinVoterIds(Set<Integer> ids) {
    return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
  }
}
