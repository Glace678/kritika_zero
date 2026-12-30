// 【模块职责】处理组队申请/审批、列表筛选分页及可邀请玩家查询。
// 【上游入口与下游输出】PartyRuntimeService 委托本类操作共享 PartyState 并发送相应 S2C 响应帧。
// 【线程模型与不变量】所有状态读写必须在 synchronized(state) 内执行，不在持锁时做外部回调。
// 【安全修改指南（供人类与轻量 AI 阅读）】入队密码、人数上限和队长审批必须在锁内一次校验完成。

package org.jfzr.party;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.party.PartyModels.ActionResult;
import org.jfzr.party.PartyModels.JoinRequestRecord;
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
      MemberSnapshot joinerSnap, boolean autoJoined, LeaderReconcile reconcile) {}

  private record AcceptAttempt(
      ActionResult rejected, PartySnapshot snap, JoinRequestRecord req,
      MemberSnapshot added, ActionResult joinFailure, LeaderReconcile reconcile) {}

  static ActionResult requestJoin(
      PartyState state, Session requester, String targetLeaderName, String password) {
    Session target = state.findSessionByName(targetLeaderName);
    if (target == null) {
      return rejectJoin(state, requester, Status.TARGET_OFFLINE, 2, "TARGET_OFFLINE");
    }
    JoinAttempt attempt;
    synchronized (state) {
      attempt = requestJoinLocked(state, requester, target, password);
    }
    state.broadcastLeaderReconcile(attempt.reconcile());
    if (attempt.rejected() != null) {
      state.sink.accept(
          requester,
          PartyModels.encodeIntResult(PartyModels.OP_S2C_JOIN_PARTY_RESULT, attempt.rejected().code()));
      return attempt.rejected();
    }
    state.sink.accept(requester, PartyModels.encodeIntResult(PartyModels.OP_S2C_JOIN_PARTY_RESULT, 0));
    if (attempt.autoJoined()) {
      state.broadcast(attempt.snap(), PartyModels.encodeAdd(attempt.joinerSnap()), -1);
      state.sink.accept(requester, PartyModels.encodePartyInfoResult(attempt.snap(), true));
    } else {
      state.sink.accept(attempt.leader(), PartyModels.encodeOnJoinParty(attempt.joinerSnap()));
    }
    return new ActionResult(
        Status.OK, 0, attempt.autoJoined() ? "AUTO_JOINED" : "REQUESTED", attempt.snap());
  }

  private static JoinAttempt requestJoinLocked(
      PartyState state, Session requester, Session target, String password) {
    MutableParty p = state.byMember.get(target.characterId());
    if (p == null || state.byMember.containsKey(requester.characterId())) {
      int code = p == null ? 1 : 5;
      var reason = p == null ? Status.PARTY_NOT_FOUND : Status.ALREADY_IN_PARTY;
      return new JoinAttempt(
          new ActionResult(reason, code, "REJECTED", null), null, null, null, false, LeaderReconcile.NONE);
    }
    LeaderReconcile reconcile = PartyRuntimeService.reconcileLeaderIfOfflineLocked(state, p);
    if (p.members.isEmpty() || p.leaderCharId != target.characterId()) {
      var rej = new ActionResult(Status.INVALID_TARGET, 6, "TARGET_NOT_LEADER", null);
      return new JoinAttempt(rej, null, null, null, false, reconcile);
    }
    Session leader = state.findSessionByCharId(p.leaderCharId);
    if (leader == null) {
      var rej = new ActionResult(Status.TARGET_OFFLINE, 2, "TARGET_OFFLINE", null);
      return new JoinAttempt(rej, null, null, null, false, reconcile);
    }
    if (state.dungeonSync.hasActiveRun(p.serial)) {
      var rej = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
      return new JoinAttempt(rej, null, null, null, false, reconcile);
    }
    if (p.enterWaiting) {
      var rej = new ActionResult(Status.INVALID_STATE, 9, "ENTER_WAITING", p.snapshot());
      return new JoinAttempt(rej, null, null, null, false, reconcile);
    }
    if (!p.password.isEmpty() && !p.password.equals(password == null ? "" : password)) {
      var rej = new ActionResult(Status.WRONG_PASSWORD, 8, "WRONG_PASSWORD", null);
      return new JoinAttempt(rej, null, null, null, false, reconcile);
    }
    if (p.members.size() >= p.maxMemberCount) {
      var rej = new ActionResult(Status.PARTY_FULL, 4, "PARTY_FULL", null);
      return new JoinAttempt(rej, null, null, null, false, reconcile);
    }
    MutableMember m = state.memberFromSession(requester);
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
      var request = new JoinRequestRecord(p.serial, m.charId, m.name, state.nowNs());
      state.pendingJoins.put(p.serial + "#" + m.name, request);
    }
    return new JoinAttempt(null, p.snapshot(), leader, joinerSnap, autoJoined, reconcile);
  }

  private static ActionResult rejectJoin(
      PartyState state, Session requester, Status status, int code, String message) {
    state.sink.accept(
        requester, PartyModels.encodeIntResult(PartyModels.OP_S2C_JOIN_PARTY_RESULT, code));
    return new ActionResult(status, code, message, null);
  }

  static ActionResult acceptJoin(
      PartyState state, Session leader, String requesterName, boolean accepted) {
    AcceptAttempt attempt;
    synchronized (state) {
      attempt = acceptJoinLocked(state, leader, requesterName, accepted);
    }
    state.broadcastLeaderReconcile(attempt.reconcile());
    if (attempt.rejected() != null) {
      state.sink.accept(
          leader,
          PartyModels.encodeIntResult(
              PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT, attempt.rejected().code()));
      return attempt.rejected();
    }
    return finishAcceptJoin(
        state, leader, attempt.req(), attempt.snap(), attempt.added(), attempt.joinFailure());
  }

  private static AcceptAttempt acceptJoinLocked(
      PartyState state, Session leader, String requesterName, boolean accepted) {
    MutableParty p = state.byMember.get(leader.characterId());
    if (p == null) {
      var rej = new ActionResult(Status.NOT_IN_PARTY, 3, "DENIED", null);
      return new AcceptAttempt(rej, null, null, null, null, LeaderReconcile.NONE);
    }
    LeaderReconcile reconcile = PartyRuntimeService.reconcileLeaderIfOfflineLocked(state, p);
    if (!p.members.containsKey(leader.characterId()) || p.leaderCharId != leader.characterId()) {
      Status st = p.members.containsKey(leader.characterId()) ? Status.LEADER_ONLY : Status.NOT_IN_PARTY;
      var rej = new ActionResult(st, 3, "DENIED", null);
      return new AcceptAttempt(rej, null, null, null, null, reconcile);
    }
    JoinRequestRecord req = state.pendingJoins.remove(p.serial + "#" + requesterName);
    if (req == null
        || PartyState.isExpired(req.createdAtNs(), state.nowNs(), PartyModels.JOIN_REQUEST_TTL_NS)) {
      var rej = new ActionResult(Status.NO_PENDING_JOIN, 1, "NO_PENDING_JOIN", p.snapshot());
      return new AcceptAttempt(rej, null, null, null, null, reconcile);
    }
    if (accepted && state.dungeonSync.hasActiveRun(p.serial)) {
      var rej = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
      return new AcceptAttempt(rej, null, null, null, null, reconcile);
    }
    if (accepted && p.enterWaiting) {
      var rej = new ActionResult(Status.INVALID_STATE, 9, "ENTER_WAITING", p.snapshot());
      return new AcceptAttempt(rej, null, null, null, null, reconcile);
    }
    if (!accepted) {
      return new AcceptAttempt(null, p.snapshot(), req, null, null, reconcile);
    }
    return tryAcceptJoinMemberLocked(state, p, req, reconcile);
  }

  private static AcceptAttempt tryAcceptJoinMemberLocked(
      PartyState state, MutableParty p, JoinRequestRecord req, LeaderReconcile reconcile) {
    Session joiner = state.findSessionByCharId(req.requesterCharId());
    if (joiner == null) {
      var fail = new ActionResult(Status.TARGET_OFFLINE, 2, "OFFLINE", p.snapshot());
      return new AcceptAttempt(null, p.snapshot(), req, null, fail, reconcile);
    }
    if (state.byMember.containsKey(req.requesterCharId())) {
      var fail = new ActionResult(Status.ALREADY_IN_PARTY, 5, "ALREADY_IN_PARTY", p.snapshot());
      return new AcceptAttempt(null, p.snapshot(), req, null, fail, reconcile);
    }
    if (p.members.size() >= p.maxMemberCount) {
      var fail = new ActionResult(Status.PARTY_FULL, 4, "FULL", p.snapshot());
      return new AcceptAttempt(null, p.snapshot(), req, null, fail, reconcile);
    }
    MutableMember m = state.memberFromSession(joiner);
    p.members.put(m.charId, m);
    state.byMember.put(m.charId, p);
    state.clearPendingInvitesForChar(m.charId);
    state.clearPendingJoinsForChar(m.charId);
    state.bridgeJoinRoom(p, m.charId);
    return new AcceptAttempt(null, p.snapshot(), req, m.snapshot(), null, reconcile);
  }

  private static ActionResult finishAcceptJoin(
      PartyState state, Session leader, JoinRequestRecord req,
      PartySnapshot snap, MemberSnapshot added, ActionResult joinFailure) {
    Session joiner = state.findSessionByCharId(req.requesterCharId());
    if (joinFailure != null) {
      state.sink.accept(leader,
          PartyModels.encodeIntResult(PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT, joinFailure.code()));
      if (joiner != null) {
        state.sink.accept(joiner, PartyModels.encodeOnAcceptJoinParty(snap.title(), joinFailure.code()));
      }
      return joinFailure;
    }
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
    return listParties(state, region, stageHash, false, "", 0, pageIndex, perPage);
  }

  static List<PartySnapshot> listParties(
      PartyState state, String region, int stageHash, boolean onlyUnlocked,
      String keyword, int difficulty, int pageIndex, int perPage) {
    int limit = Math.max(1, perPage);
    long skip = (long) Math.max(0, pageIndex) * limit;
    var page = new ArrayList<PartySnapshot>();
    synchronized (state) {
      for (MutableParty party : state.parties.values()) {
        if (!matches(state, party, region, stageHash, onlyUnlocked, keyword, difficulty)) {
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
    return countParties(state, region, stageHash, false, "", 0);
  }

  static int countParties(
      PartyState state, String region, int stageHash, boolean onlyUnlocked,
      String keyword, int difficulty) {
    int count = 0;
    synchronized (state) {
      for (MutableParty p : state.parties.values()) {
        if (matches(state, p, region, stageHash, onlyUnlocked, keyword, difficulty)) {
          count++;
        }
      }
    }
    return count;
  }

  private static boolean matches(
      PartyState state, MutableParty p, String region, int stageHash,
      boolean onlyUnlocked, String keyword, int difficulty) {
    if (p.members.size() >= p.maxMemberCount || state.dungeonSync.hasActiveRun(p.serial)) {
      return false;
    }
    if (onlyUnlocked && !p.password.isEmpty()) {
      return false;
    }
    if (difficulty > 0 && p.difficulty != difficulty) {
      return false;
    }
    if (region != null && !region.isBlank() && !region.equals(p.region)) {
      return false;
    }
    if (stageHash != 0 && p.stageHash != stageHash) {
      return false;
    }
    if (keyword != null && !keyword.isBlank()) {
      String needle = keyword.toLowerCase(java.util.Locale.ROOT);
      MutableMember leader = p.members.get(p.leaderCharId);
      String leaderName = leader == null ? "" : leader.name;
      boolean titleMatch = p.title.toLowerCase(java.util.Locale.ROOT).contains(needle);
      boolean leaderMatch = leaderName.toLowerCase(java.util.Locale.ROOT).contains(needle);
      return titleMatch || leaderMatch;
    }
    return true;
  }

  static List<MemberSnapshot> listPlayersForInvite(PartyState state, int requesterCharId) {
    List<MemberSnapshot> out = new ArrayList<>();
    synchronized (state) {
      for (Session candidate : state.sessions.byStage(Stage.GAME)) {
        if (!PartyState.isActiveGameSession(candidate) || candidate.characterId() == requesterCharId) {
          continue;
        }
        if (!state.byMember.containsKey(candidate.characterId())) {
          out.add(state.memberFromSession(candidate).snapshot());
        }
      }
    }
    return List.copyOf(out);
  }

  static ActionResult setLootRule(PartyState state, Session leader, PartyModels.LootRule rule) {
    if (rule == null) {
      return new ActionResult(Status.INVALID_STATE, 1, "INVALID_RULE", null);
    }
    PartySnapshot snap = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    ActionResult error = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      reconcile = PartyRuntimeService.reconcileLeaderIfOfflineLocked(state, p);
      if (!p.members.containsKey(leader.characterId())) {
        error = new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      } else if (p.leaderCharId != leader.characterId()) {
        error = new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
      } else {
        p.lootRule = rule;
        snap = p.snapshot();
        state.dungeonSync.syncPartyState(p.serial, snap);
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    if (error != null) {
      return error;
    }
    state.broadcast(snap, PartyModels.encodePartyInfoResult(snap, true), -1);
    return new ActionResult(Status.OK, 0, "LOOT_RULE_UPDATED", snap);
  }

  static PartySnapshot syncMemberInfo(
      PartyState state, Session member, long hp, long maxHp, int mp, int maxMp, int level, int classType) {
    PartySnapshot snap;
    synchronized (state) {
      MutableParty p = state.byMember.get(member.characterId());
      if (p == null) {
        return null;
      }
      MutableMember m = p.members.get(member.characterId());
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
