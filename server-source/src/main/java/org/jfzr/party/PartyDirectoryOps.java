// 【模块职责】处理组队申请/审批、列表筛选分页及可邀请玩家查询。
// 【上游入口与下游输出】PartyRuntimeService 委托本类操作共享 PartyState 并发送相应 S2C 响应帧。
// 【线程模型与不变量】所有状态读写必须在 synchronized(state) 内执行，不在持锁时做外部回调。
// 【安全修改指南（供人类与轻量 AI 阅读）】入队密码、人数上限和队长审批必须在锁内一次校验完成。

package org.jfzr.party;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.party.PartyModels.ActionResult;
import org.jfzr.party.PartyModels.JoinRequestRecord;
import org.jfzr.party.PartyModels.MemberProfile;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyState.LeaderReconcile;
import org.jfzr.party.PartyState.MutableMember;
import org.jfzr.party.PartyState.MutableParty;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

final class PartyDirectoryOps {
  private PartyDirectoryOps() {}

  private record JoinAttempt(
      ActionResult rejected, PartySnapshot snap, Session leader,
      MemberSnapshot joinerSnap, boolean autoJoined, LeaderReconcile reconcile,
      PartySnapshot timedOutWaiting, PartyDungeonSync.RunTermination staleRun) {}

  private record AcceptAttempt(
      ActionResult rejected, PartySnapshot snap, JoinRequestRecord req, MemberSnapshot added,
      PartySnapshot timedOutWaiting, PartyDungeonSync.RunTermination staleRun,
      LeaderReconcile reconcile) {}

  static ActionResult requestJoin(
      PartyState state, Session requester, String targetLeaderName, String password) {
    Session target = state.findSessionByName(targetLeaderName);
    if (target == null) {
      return rejectJoin(state, requester, Status.TARGET_OFFLINE, 2, "TARGET_OFFLINE");
    }
    MemberProfile requesterProfile = state.resolveProfile(requester);
    JoinAttempt attempt;
    synchronized (state) {
      attempt = requestJoinLocked(state, requester, requesterProfile, target, password);
    }
    state.broadcastLeaderReconcile(attempt.reconcile());
    state.dungeonSync.notifyRunTermination(attempt.staleRun());
    if (attempt.timedOutWaiting() != null) {
      state.broadcast(attempt.timedOutWaiting(), PartyModels.encodeCancelWaiting(), -1);
    }
    if (attempt.rejected() != null) {
      state.sink.accept(
          requester,
          PartyModels.encodeIntResult(PartyModels.OP_S2C_JOIN_PARTY_RESULT, attempt.rejected().code()));
      return attempt.rejected();
    }
    state.sink.accept(requester, PartyModels.encodeIntResult(PartyModels.OP_S2C_JOIN_PARTY_RESULT, 0));
    state.sink.accept(attempt.leader(), PartyModels.encodeOnJoinParty(attempt.joinerSnap()));
    if (attempt.autoJoined()) {
      state.broadcast(attempt.snap(), PartyModels.encodeAdd(attempt.joinerSnap()), -1);
      state.sink.accept(requester, PartyModels.encodePartyInfoResult(attempt.snap(), true));
    }
    return new ActionResult(
        Status.OK, 0, attempt.autoJoined() ? "AUTO_JOINED" : "REQUESTED", attempt.snap());
  }

  private static JoinAttempt requestJoinLocked(
      PartyState state,
      Session requester,
      MemberProfile requesterProfile,
      Session target,
      String password) {
    MutableParty p = state.byMember.get(target.characterId());
    if (p == null || state.byMember.containsKey(requester.characterId())) {
      int code = p == null ? 1 : 5;
      var reason = p == null ? Status.PARTY_NOT_FOUND : Status.ALREADY_IN_PARTY;
      return new JoinAttempt(
          new ActionResult(reason, code, "REJECTED", null),
          null, null, null, false, LeaderReconcile.NONE, null, null);
    }
    LeaderReconcile reconcile = PartyRuntimeService.reconcileLeaderIfOfflineLocked(state, p);
    Session leader = p.members.isEmpty() ? null : state.findSessionByCharId(p.leaderCharId);
    if (leader == null) {
      var rej = new ActionResult(Status.TARGET_OFFLINE, 2, "TARGET_OFFLINE", null);
      return new JoinAttempt(rej, null, null, null, false, reconcile, null, null);
    }
    long nowNs = state.nowNs();
    PartySnapshot timedOut = PartyRuntimeService.reconcileEnterWaitingTimeoutLocked(state, p, nowNs);
    PartyDungeonSync.RunTermination staleRun =
        state.dungeonSync.reconcileRunIfStaleLocked(p.serial, nowNs, PartyModels.RUN_MAX_IDLE_TTL_NS);
    if (state.dungeonSync.hasActiveRun(p.serial)) {
      var rej = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
      return new JoinAttempt(rej, null, null, null, false, reconcile, timedOut, staleRun);
    }
    if (!p.password.isEmpty() && !p.password.equals(password == null ? "" : password)) {
      var rej = new ActionResult(Status.WRONG_PASSWORD, 8, "WRONG_PASSWORD", null);
      return new JoinAttempt(rej, null, null, null, false, reconcile, timedOut, staleRun);
    }
    if (p.members.size() >= p.maxMemberCount) {
      var rej = new ActionResult(Status.PARTY_FULL, 4, "PARTY_FULL", null);
      return new JoinAttempt(rej, null, null, null, false, reconcile, timedOut, staleRun);
    }
    MutableMember m = state.memberFromProfile(requester, requesterProfile);
    MemberSnapshot joinerSnap = m.snapshot();
    boolean autoJoined = false;
    if (p.autoAccept) {
      p.members.put(m.charId, m);
      state.byMember.put(m.charId, p);
      state.clearPendingInvitesForChar(m.charId);
      state.clearPendingJoinsForChar(m.charId);
      state.bridgeJoinRoom(p, m.charId);
      autoJoined = true;
    } else {
      var request = new JoinRequestRecord(p.serial, m.charId, m.name, nowNs);
      state.pendingJoins.put(p.serial + "#" + m.name, request);
    }
    return new JoinAttempt(
        null, p.snapshot(), leader, joinerSnap, autoJoined, reconcile, timedOut, staleRun);
  }

  private static ActionResult rejectJoin(
      PartyState state, Session requester, Status status, int code, String message) {
    state.sink.accept(
        requester, PartyModels.encodeIntResult(PartyModels.OP_S2C_JOIN_PARTY_RESULT, code));
    return new ActionResult(status, code, message, null);
  }

  static ActionResult acceptJoin(
      PartyState state, Session leader, String requesterName, boolean accepted) {
    Session candidate = accepted ? state.findSessionByName(requesterName) : null;
    int candidateCharId = candidate == null ? -1 : candidate.characterId();
    MemberProfile candidateProfile = candidate == null ? null : state.resolveProfile(candidate);
    AcceptAttempt attempt;
    synchronized (state) {
      attempt =
          acceptJoinLocked(state, leader, requesterName, accepted, candidateCharId, candidateProfile);
    }
    state.dungeonSync.notifyRunTermination(attempt.staleRun());
    if (attempt.timedOutWaiting() != null) {
      state.broadcast(attempt.timedOutWaiting(), PartyModels.encodeCancelWaiting(), -1);
    }
    state.broadcastLeaderReconcile(attempt.reconcile());
    if (attempt.rejected() != null) {
      state.sink.accept(
          leader,
          PartyModels.encodeIntResult(
              PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT, attempt.rejected().code()));
      return attempt.rejected();
    }
    return finishAcceptJoin(state, leader, attempt.req(), attempt.snap(), attempt.added());
  }

  private static AcceptAttempt acceptJoinLocked(
      PartyState state,
      Session leader,
      String requesterName,
      boolean accepted,
      int candidateCharId,
      MemberProfile candidateProfile) {
    MutableParty p = state.byMember.get(leader.characterId());
    if (p == null) {
      var rej = new ActionResult(Status.NOT_IN_PARTY, 3, "DENIED", null);
      return new AcceptAttempt(rej, null, null, null, null, null, LeaderReconcile.NONE);
    }
    LeaderReconcile reconcile = state.purgeExpiredDisconnectedLocked(p, state.nowMs());
    if (!p.members.containsKey(leader.characterId()) || p.leaderCharId != leader.characterId()) {
      var rej = new ActionResult(
          !p.members.containsKey(leader.characterId()) ? Status.NOT_IN_PARTY : Status.LEADER_ONLY,
          3, "DENIED", null);
      return new AcceptAttempt(rej, null, null, null, null, null, reconcile);
    }
    long nowNs = state.nowNs();
    PartySnapshot timedOut = PartyRuntimeService.reconcileEnterWaitingTimeoutLocked(state, p, nowNs);
    PartyDungeonSync.RunTermination staleRun =
        state.dungeonSync.reconcileRunIfStaleLocked(p.serial, nowNs, PartyModels.RUN_MAX_IDLE_TTL_NS);
    JoinRequestRecord req = state.pendingJoins.remove(p.serial + "#" + requesterName);
    if (req == null
        || PartyState.isExpired(req.createdAtNs(), nowNs, PartyModels.JOIN_REQUEST_TTL_NS)) {
      var rej = new ActionResult(Status.NO_PENDING_JOIN, 1, "NO_PENDING_JOIN", p.snapshot());
      return new AcceptAttempt(rej, null, null, null, timedOut, staleRun, reconcile);
    }
    if (accepted && state.dungeonSync.hasActiveRun(p.serial)) {
      var rej = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
      return new AcceptAttempt(rej, null, null, null, timedOut, staleRun, reconcile);
    }
    MemberSnapshot added = null;
    Session joiner = state.findSessionByCharId(req.requesterCharId());
    if (accepted && joiner != null && p.members.size() < p.maxMemberCount
        && !state.byMember.containsKey(req.requesterCharId())) {
      MemberProfile profile =
          joiner.characterId() == candidateCharId ? candidateProfile : null;
      MutableMember m = state.memberFromProfile(joiner, profile);
      p.members.put(m.charId, m);
      state.byMember.put(m.charId, p);
      state.clearPendingInvitesForChar(m.charId);
      state.clearPendingJoinsForChar(m.charId);
      state.bridgeJoinRoom(p, m.charId);
      added = m.snapshot();
    }
    return new AcceptAttempt(null, p.snapshot(), req, added, timedOut, staleRun, reconcile);
  }

  private static ActionResult finishAcceptJoin(
      PartyState state, Session leader, JoinRequestRecord req,
      PartySnapshot snap, MemberSnapshot added) {
    Session joiner = state.findSessionByCharId(req.requesterCharId());
    int code = added != null ? 0 : 1;
    state.sink.accept(leader, PartyModels.encodeIntResult(PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT,
        code));
    if (joiner != null) {
      state.sink.accept(joiner, PartyModels.encodeOnAcceptJoinParty(snap.title(), code));
    }
    if (added != null) {
      state.broadcast(snap, PartyModels.encodeAdd(added), -1);
      if (joiner != null) {
        state.sink.accept(joiner, PartyModels.encodePartyInfoResult(snap, true));
      }
    }
    return new ActionResult(Status.OK, code, code == 0 ? "JOINED" : "DECLINED", snap);
  }

  static List<PartySnapshot> listParties(
      PartyState state, String region, int stageHash, int pageIndex, int perPage) {
    int limit = PartyModels.clampListPerPage(perPage);
    int safePageIndex = Math.max(0, pageIndex);
    long skip = (long) safePageIndex * (long) limit;
    var page = new ArrayList<PartySnapshot>();
    synchronized (state) {
      if (skip >= state.parties.size()) {
        return List.of();
      }
      for (MutableParty party : state.parties.values()) {
        if (!matches(party, region, stageHash)) {
          continue;
        }
        if (skip > 0) {
          skip--;
          continue;
        }
        page.add(party.snapshot());
        if (page.size() == limit) {
          break;
        }
      }
    }
    return List.copyOf(page);
  }

  static int countParties(PartyState state, String region, int stageHash) {
    int count = 0;
    synchronized (state) {
      for (MutableParty p : state.parties.values()) {
        if (matches(p, region, stageHash)) {
          count++;
        }
      }
    }
    return count;
  }

  private static boolean matches(MutableParty p, String region, int stageHash) {
    if (region != null && !region.isBlank() && !region.equals(p.region)) {
      return false;
    }
    return stageHash == 0 || p.stageHash == stageHash;
  }

  static List<MemberSnapshot> listPlayersForInvite(PartyState state, int requesterCharId) {
    List<Session> candidates = new ArrayList<>();
    synchronized (state) {
      for (Session candidate : state.sessions.byStage(Stage.GAME)) {
        if (!PartyState.isActiveGameSession(candidate) || candidate.characterId() == requesterCharId) {
          continue;
        }
        if (!state.byMember.containsKey(candidate.characterId())) {
          candidates.add(candidate);
        }
      }
    }
    List<MemberSnapshot> out = new ArrayList<>(candidates.size());
    for (Session candidate : candidates) {
      MemberProfile profile = state.resolveProfile(candidate);
      out.add(state.memberFromProfile(candidate, profile).snapshot());
    }
    return List.copyOf(out);
  }

  static ActionResult setLootRule(PartyState state, Session leader, PartyModels.LootRule rule) {
    if (rule == null) {
      return new ActionResult(Status.INVALID_STATE, 1, "INVALID_RULE", null);
    }
    PartySnapshot snap;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      if (p.leaderCharId != leader.characterId()) {
        return new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
      }
      p.lootRule = rule;
      snap = p.snapshot();
      state.dungeonSync.syncPartyState(p.serial, snap);
    }
    state.broadcast(snap, PartyModels.encodePartyInfoResult(snap, true), -1);
    return new ActionResult(Status.OK, 0, "LOOT_RULE_UPDATED", snap);
  }

  static PartySnapshot syncMemberInfo(
      PartyState state, Session member, long hp, long maxHp, int mp, int maxMp, int level, int classType) {
    if (member == null) {
      return null;
    }
    MemberProfile profile = state.hasProfileResolver() ? state.resolveProfile(member) : null;
    PartySnapshot snap;
    synchronized (state) {
      MutableParty p = state.byMember.get(member.characterId());
      if (p == null) {
        return null;
      }
      MutableMember m = p.members.get(member.characterId());
      if (profile != null) {
        m.applyProfile(profile, member.currentStage());
      }
      m.maxHp = Math.max(1L, maxHp);
      m.hp = Math.max(0L, Math.min(hp, m.maxHp));
      m.maxMp = Math.max(0, maxMp);
      m.mp = Math.max(0, Math.min(mp, m.maxMp));
      m.level = Math.max(1, level);
      m.classType = classType;
      m.villageId = member.currentStage() == null ? "" : member.currentStage();
      snap = p.snapshot();
    }
    state.dungeonSync.syncMemberVitals(snap.partySerial(), member.characterId(), hp, maxHp, mp, maxMp);
    state.broadcast(snap, PartyModels.encodePartyInfoResult(snap, true), -1);
    return snap;
  }
}
