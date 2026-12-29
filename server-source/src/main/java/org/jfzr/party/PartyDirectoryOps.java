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

  static ActionResult requestJoin(
      PartyState state, Session requester, String targetLeaderName, String password) {
    Session target = state.findSessionByName(targetLeaderName);
    if (target == null) {
      return rejectJoin(state, requester, Status.TARGET_OFFLINE, 2, "TARGET_OFFLINE");
    }
    PartySnapshot snap = null;
    Session leader = null;
    MemberSnapshot joinerSnap = null;
    boolean autoJoined = false;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    ActionResult rejected = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(target.characterId());
      if (p == null || state.byMember.containsKey(requester.characterId())) {
        int code = p == null ? 1 : 5;
        var reason = p == null ? Status.PARTY_NOT_FOUND : Status.ALREADY_IN_PARTY;
        rejected = new ActionResult(reason, code, "REJECTED", null);
      } else {
        reconcile = PartyRuntimeService.reconcileLeaderIfOfflineLocked(state, p);
        leader = p.members.isEmpty() ? null : state.findSessionByCharId(p.leaderCharId);
        if (leader == null) {
          rejected = new ActionResult(Status.TARGET_OFFLINE, 2, "TARGET_OFFLINE", null);
        } else if (!p.password.isEmpty() && !p.password.equals(password == null ? "" : password)) {
          rejected = new ActionResult(Status.WRONG_PASSWORD, 8, "WRONG_PASSWORD", null);
        } else if (p.members.size() >= p.maxMemberCount) {
          rejected = new ActionResult(Status.PARTY_FULL, 4, "PARTY_FULL", null);
        } else {
          MutableMember m = state.memberFromSession(requester);
          joinerSnap = m.snapshot();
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
          snap = p.snapshot();
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    if (rejected != null) {
      return rejectJoin(state, requester, rejected.status(), rejected.code(), rejected.message());
    }
    state.sink.accept(requester, PartyModels.encodeIntResult(PartyModels.OP_S2C_JOIN_PARTY_RESULT, 0));
    state.sink.accept(leader, PartyModels.encodeOnJoinParty(joinerSnap));
    if (autoJoined) {
      state.broadcast(snap, PartyModels.encodeAdd(joinerSnap), -1);
      state.sink.accept(requester, PartyModels.encodePartyInfoResult(snap, true));
    }
    return new ActionResult(Status.OK, 0, autoJoined ? "AUTO_JOINED" : "REQUESTED", snap);
  }

  private static ActionResult rejectJoin(
      PartyState state, Session requester, Status status, int code, String message) {
    state.sink.accept(
        requester, PartyModels.encodeIntResult(PartyModels.OP_S2C_JOIN_PARTY_RESULT, code));
    return new ActionResult(status, code, message, null);
  }

  static ActionResult acceptJoin(
      PartyState state, Session leader, String requesterName, boolean accepted) {
    PartySnapshot snap;
    JoinRequestRecord req;
    MemberSnapshot added = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null || p.leaderCharId != leader.characterId()) {
        state.sink.accept(leader,
            PartyModels.encodeIntResult(PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT, 3));
        return new ActionResult(p == null ? Status.NOT_IN_PARTY : Status.LEADER_ONLY, 3, "DENIED", null);
      }
      req = state.pendingJoins.remove(p.serial + "#" + requesterName);
      if (req == null
          || PartyState.isExpired(req.createdAtNs(), state.nowNs(), PartyModels.JOIN_REQUEST_TTL_NS)) {
        state.sink.accept(leader,
            PartyModels.encodeIntResult(PartyModels.OP_S2C_ACCEPT_JOIN_PARTY_RESULT, 1));
        return new ActionResult(Status.NO_PENDING_JOIN, 1, "NO_PENDING_JOIN", p.snapshot());
      }
      Session joiner = state.findSessionByCharId(req.requesterCharId());
      if (accepted && joiner != null && p.members.size() < p.maxMemberCount
          && !state.byMember.containsKey(req.requesterCharId())) {
        MutableMember m = state.memberFromSession(joiner);
        p.members.put(m.charId, m);
        state.byMember.put(m.charId, p);
        state.clearPendingInvitesForChar(m.charId);
        state.clearPendingJoinsForChar(m.charId);
        state.bridgeJoinRoom(p, m.charId);
        added = m.snapshot();
      }
      snap = p.snapshot();
    }
    return finishAcceptJoin(state, leader, req, snap, added);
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
    int limit = Math.max(1, perPage);
    long skip = (long) Math.max(0, pageIndex) * limit;
    var page = new ArrayList<PartySnapshot>();
    synchronized (state) {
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
