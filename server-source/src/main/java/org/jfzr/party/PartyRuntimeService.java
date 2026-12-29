// 【模块职责】提供 17 条 PartySystem 生命周期门面，协调 PartyState、PartyWireDispatcher 与组队副本同步。
// 【上游入口与下游输出】游戏路由调用 handle(session, packet)；输出原生 S2C 帧并桥接 RoomInviteLobbyService。
// 【线程模型与不变量】所有状态转移在 synchronized(state) 内原子完成；离开移交队长，空队销毁并清理副本实例。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在持锁时执行外部监听回调；17 op 映射须同步 docs/CHAT_PARTY_AOI_ROUTING.md。

package org.jfzr.party;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyModels.ActionResult;
import org.jfzr.party.PartyModels.InviteRecord;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyState.MutableMember;
import org.jfzr.party.PartyState.MutableParty;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** Live 17-op PartySystem runtime bridged to RoomInviteLobbyService and PartyDungeonSync. */
public final class PartyRuntimeService {
  private final PartyState state;

  public PartyRuntimeService(GameContext ctx) {
    this(
        ctx.sessions(),
        ctx.roomInvites(),
        stage -> !ctx.stageInfos().sectors(stage).isEmpty(),
        ctx::sendPacket);
  }

  public PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink) {
    this(sessions, roomInvites, knownStage, sink, System::nanoTime);
  }

  PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      LongSupplier clockNs) {
    this.state =
        new PartyState(
            Objects.requireNonNull(sessions),
            roomInvites == null ? new RoomInviteLobbyService() : roomInvites,
            knownStage == null ? s -> true : knownStage,
            Objects.requireNonNull(sink),
            clockNs);
  }

  public PartyDungeonSync dungeonSync() {
    return state.dungeonSync;
  }

  public Set<Integer> memberIdsOf(int characterId) {
    synchronized (state) {
      MutableParty p = state.byMember.get(characterId);
      return p == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(p.members.keySet()));
    }
  }

  public boolean handle(Session sender, Packet packet) {
    if (sender == null || packet == null || !PartyModels.PARTY_C2S_OPCODES.contains(packet.opcode())) {
      return false;
    }
    if (sender.characterId() <= 0 || sender.stage() != Stage.GAME || !sender.channel().isActive()) {
      return true;
    }
    PartyWireDispatcher.dispatch(this, sender, packet.opcode(), new PacketReader(packet.body()),
        state.sink);
    return true;
  }

  public ActionResult createParty(
      Session leader, String title, String region, int stageHash, String stageId,
      int difficulty, int maxMembers, String password, boolean autoAccept) {
    PartySnapshot snap;
    synchronized (state) {
      var existing = state.byMember.get(leader.characterId());
      if (existing != null) {
        state.emitBlock(leader, PartyModels.OP_S2C_CREATE_PARTY_RESULT, 1, "ALREADY_IN_PARTY");
        return new ActionResult(Status.ALREADY_IN_PARTY, 1, "ALREADY_IN_PARTY", existing.snapshot());
      }
      int serial = state.nextPartySerial++;
      MutableMember lm = state.memberFromSession(leader);
      MutableParty p = new MutableParty(serial, title, region, stageHash, stageId,
          difficulty, maxMembers, password, autoAccept, lm);
      state.bridgeCreateRoom(p, leader.characterId());
      state.parties.put(serial, p);
      state.byMember.put(leader.characterId(), p);
      state.clearPendingInvitesForChar(leader.characterId());
      state.clearPendingJoinsForChar(leader.characterId());
      snap = p.snapshot();
    }
    state.emitBlock(leader, PartyModels.OP_S2C_CREATE_PARTY_RESULT, 0, "");
    state.sink.accept(leader, PartyModels.encodePartyInfoResult(snap, true));
    return new ActionResult(Status.OK, 0, "CREATED", snap);
  }

  public ActionResult invite(Session inviter, String inviteeName) {
    Session target;
    String targetName;
    PartySnapshot snap;
    MemberSnapshot inviterSnap;
    synchronized (state) {
      target = state.findSessionByName(inviteeName);
      if (target == null) {
        return new ActionResult(Status.TARGET_OFFLINE, 2, "TARGET_OFFLINE", null);
      }
      MutableParty p = state.byMember.get(inviter.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      if (p.leaderCharId != inviter.characterId()) {
        return new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
      }
      if (p.members.size() >= p.maxMemberCount) {
        return new ActionResult(Status.PARTY_FULL, 4, "PARTY_FULL", p.snapshot());
      }
      if (state.byMember.containsKey(target.characterId())) {
        return new ActionResult(Status.ALREADY_IN_PARTY, 5, "TARGET_IN_PARTY", p.snapshot());
      }
      String targetKey = PartyState.inviteKey(target);
      long nowNs = state.nowNs();
      InviteRecord existing = state.pendingInvites.get(targetKey);
      if (existing != null) {
        if (state.isInviteActiveLocked(existing, nowNs) && existing.partySerial() != p.serial) {
          return new ActionResult(Status.INVALID_STATE, 9, "INVITE_PENDING", p.snapshot());
        }
        state.pendingInvites.remove(targetKey);
      }
      inviterSnap = p.members.get(inviter.characterId()).snapshot();
      targetName = PartyState.displayName(target);
      state.pendingInvites.put(targetKey,
          new InviteRecord(p.serial, inviter.characterId(), inviterSnap.name(), targetName, nowNs));
      snap = p.snapshot();
    }
    Packet pkt = PartyModels.encodeInvite(snap, inviterSnap, targetName, 0);
    state.sink.accept(inviter, pkt);
    state.sink.accept(target, pkt);
    return new ActionResult(Status.OK, 0, "INVITED", snap);
  }

  public ActionResult respondInvite(Session invitee, int result) {
    String key = PartyState.inviteKey(invitee);
    InviteRecord inv;
    PartySnapshot snap = null;
    MemberSnapshot added = null;
    ActionResult failure = null;
    synchronized (state) {
      inv = state.pendingInvites.remove(key);
      if (inv == null) {
        return new ActionResult(Status.NO_PENDING_INVITE, 1, "NO_PENDING_INVITE", null);
      }
      if (result != 0) {
        MutableParty p = state.parties.get(inv.partySerial());
        snap = p == null ? null : p.snapshot();
      } else {
        failure = state.validateInviteAcceptLocked(inv, invitee.characterId(), state.nowNs());
        if (failure == null) {
          MutableParty p = state.parties.get(inv.partySerial());
          MutableMember m = state.memberFromSession(invitee);
          p.members.put(m.charId, m);
          state.byMember.put(m.charId, p);
          state.clearPendingJoinsForChar(m.charId);
          state.bridgeJoinRoom(p, m.charId);
          added = m.snapshot();
          snap = p.snapshot();
        }
      }
    }
    return finishInviteResponse(invitee, inv, result, snap, added, failure);
  }

  private ActionResult finishInviteResponse(
      Session invitee, InviteRecord inv, int result,
      PartySnapshot snap, MemberSnapshot added, ActionResult failure) {
    Session inviter = state.findSessionByCharId(inv.inviterCharId());
    if (result != 0) {
      Packet rejectPkt = PartyModels.encodeAccept(result, inv.inviterName(), inv.inviteeName());
      state.sink.accept(invitee, rejectPkt);
      if (inviter != null) {
        state.sink.accept(inviter, rejectPkt);
        state.sink.accept(inviter, PartyModels.encodeCancel(inv.inviteeName()));
      }
      return new ActionResult(Status.OK, result, "REJECTED", snap);
    }
    if (failure != null) {
      state.sink.accept(
          invitee, PartyModels.encodeAccept(failure.code(), inv.inviterName(), inv.inviteeName()));
      return failure;
    }
    Packet acceptPkt = PartyModels.encodeAccept(0, inv.inviterName(), inv.inviteeName());
    state.sink.accept(invitee, acceptPkt);
    if (inviter != null) {
      state.sink.accept(inviter, acceptPkt);
    }
    state.broadcast(snap, PartyModels.encodeAdd(added), -1);
    state.sink.accept(invitee, PartyModels.encodePartyInfoResult(snap, true));
    return new ActionResult(Status.OK, 0, "ACCEPTED", snap);
  }

  public ActionResult kick(Session leader, String targetName) {
    PartySnapshot before;
    PartySnapshot after;
    PartySnapshot completed;
    MutableMember removed;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      if (p.leaderCharId != leader.characterId()) {
        return new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
      }
      removed = PartyState.findMemberByName(p, targetName);
      if (removed == null || removed.charId == leader.characterId()) {
        return new ActionResult(Status.INVALID_TARGET, 6, "INVALID_TARGET", p.snapshot());
      }
      before = p.snapshot();
      p.members.remove(removed.charId);
      state.byMember.remove(removed.charId, p);
      state.clearPendingForMemberInParty(p.serial, removed.charId);
      state.bridgeLeaveRoom(removed.charId);
      completed = tryCompleteEnterWaitingLocked(p);
      after = completed != null ? completed : p.snapshot();
    }
    state.broadcast(before,
        PartyModels.encodeLeave(removed.name, removed.actorSerial, after.leaderName(), true), -1);
    finishEnterWaiting(completed);
    return new ActionResult(Status.OK, 0, "KICKED", after);
  }

  public ActionResult leave(Session member) {
    PartySnapshot before;
    PartySnapshot after = null;
    PartySnapshot completed = null;
    MutableMember removed;
    String nextLeader = "";
    boolean leaderChanged = false;
    synchronized (state) {
      MutableParty p = state.byMember.remove(member.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      before = p.snapshot();
      removed = p.members.remove(member.characterId());
      state.bridgeLeaveRoom(member.characterId());
      if (p.members.isEmpty()) {
        state.parties.remove(p.serial);
        state.clearPendingForParty(p.serial);
        state.dungeonSync.endRun(p.serial);
      } else {
        if (p.leaderCharId == member.characterId()) {
          int oldLeaderCharId = p.leaderCharId;
          p.leaderCharId = p.members.keySet().iterator().next();
          leaderChanged = true;
          state.clearPendingInvitesByInviter(p.serial, oldLeaderCharId);
        }
        completed = tryCompleteEnterWaitingLocked(p);
        after = completed != null ? completed : p.snapshot();
        nextLeader = after.leaderName();
      }
    }
    state.broadcast(before, PartyModels.encodeLeave(removed.name, removed.actorSerial, nextLeader,
        false), -1);
    if (leaderChanged && after != null) {
      state.broadcast(after, PartyModels.encodeSetLeader(nextLeader), -1);
    }
    finishEnterWaiting(completed);
    return new ActionResult(Status.OK, 0, "LEFT", after);
  }

  public ActionResult transferLeader(Session leader, String newLeaderName) {
    PartySnapshot snap;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      if (p.leaderCharId != leader.characterId()) {
        return new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
      }
      MutableMember next = PartyState.findMemberByName(p, newLeaderName);
      if (next == null) {
        return new ActionResult(Status.INVALID_TARGET, 6, "INVALID_TARGET", p.snapshot());
      }
      int oldLeaderCharId = p.leaderCharId;
      p.leaderCharId = next.charId;
      if (oldLeaderCharId != next.charId) {
        state.clearPendingInvitesByInviter(p.serial, oldLeaderCharId);
      }
      snap = p.snapshot();
    }
    state.broadcast(snap, PartyModels.encodeSetLeader(snap.leaderName()), -1);
    return new ActionResult(Status.OK, 0, "LEADER_CHANGED", snap);
  }

  public ActionResult setReady(Session member, boolean ready) {
    PartySnapshot snap;
    PartySnapshot completed;
    synchronized (state) {
      MutableParty p = state.byMember.get(member.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      MutableMember m = p.members.get(member.characterId());
      m.ready = ready;
      state.bridgeReadyRoom(m.charId, ready);
      completed = ready ? tryCompleteEnterWaitingLocked(p) : null;
      snap = completed != null ? completed : p.snapshot();
    }
    state.broadcast(snap, PartyModels.encodeReadyState(member.playerSerial(), ready), -1);
    finishEnterWaiting(completed);
    return new ActionResult(Status.OK, 0, "READY_UPDATED", snap);
  }

  public ActionResult startEnterWaiting(Session leader, int parallelMazeStep) {
    PartySnapshot snap;
    List<MemberSnapshot> pruned;
    PartySnapshot completed;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      if (p.leaderCharId != leader.characterId()) {
        return new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
      }
      PartyDungeonSync.RunSnapshot activeRun = state.dungeonSync.snapshot(p.serial);
      if (activeRun != null && !activeRun.completed()) {
        return new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
      }
      pruned = state.pruneInactiveMembers(p, leader.characterId());
      p.enterWaiting = true;
      p.parallelMazeStep = parallelMazeStep;
      state.bridgeLaunchRoom(leader.characterId());
      completed = tryCompleteEnterWaitingLocked(p);
      snap = completed != null ? completed : p.snapshot();
    }
    for (MemberSnapshot removed : pruned) {
      state.broadcast(snap, PartyModels.encodeLeave(removed.name(), removed.actorSerial(),
          snap.leaderName(), false), -1);
    }
    state.broadcast(snap, PartyModels.encodeStepU32(PartyModels.OP_S2C_START_ENTER_WAITING,
        parallelMazeStep), -1);
    if (completed != null) {
      finishEnterWaiting(completed);
      return new ActionResult(Status.OK, 0, "STARTED", completed);
    }
    return new ActionResult(Status.NOT_READY, 7, "WAITING", snap);
  }

  private PartySnapshot tryCompleteEnterWaitingLocked(MutableParty p) {
    if (!p.enterWaiting || p.members.isEmpty()
        || !p.members.values().stream().allMatch(m -> m.ready)) {
      return null;
    }
    p.enterWaiting = false;
    for (MutableMember m : p.members.values()) {
      m.ready = false;
      state.bridgeReadyRoom(m.charId, false);
    }
    return p.snapshot();
  }

  private void finishEnterWaiting(PartySnapshot completed) {
    if (completed == null) {
      return;
    }
    state.dungeonSync.beginRun(
        completed, completed.stageId(), "S1", completed.difficulty(), completed.parallelMazeStep());
    state.broadcast(completed,
        PartyModels.encodeStepU32(
            PartyModels.OP_S2C_COMPLETE_ENTER_WAITING, completed.parallelMazeStep()), -1);
  }

  public ActionResult cancelEnterWaiting(Session actor) {
    PartySnapshot snap;
    synchronized (state) {
      MutableParty p = state.byMember.get(actor.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      if (p.leaderCharId != actor.characterId()) {
        return new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
      }
      if (!p.enterWaiting) {
        return new ActionResult(Status.INVALID_STATE, 9, "NOT_WAITING", p.snapshot());
      }
      p.enterWaiting = false;
      for (MutableMember m : p.members.values()) {
        m.ready = false;
        state.bridgeReadyRoom(m.charId, false);
      }
      snap = p.snapshot();
    }
    state.broadcast(snap, PartyModels.encodeCancelWaiting(), -1);
    return new ActionResult(Status.OK, 0, "CANCELLED", snap);
  }

  public ActionResult stepInWarpGate(Session member, boolean stepIn, String warpGateId) {
    PartySnapshot snap;
    String name;
    synchronized (state) {
      MutableParty p = state.byMember.get(member.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      MutableMember m = p.members.get(member.characterId());
      m.inWarpGate = stepIn;
      m.warpGateId = warpGateId == null ? "" : warpGateId;
      name = m.name;
      snap = p.snapshot();
    }
    state.broadcast(snap, PartyModels.encodeStepInWarpGate(name, stepIn, warpGateId), -1);
    return new ActionResult(Status.OK, 0, "WARP_UPDATED", snap);
  }

  public ActionResult changePartyInfo(
      Session leader, int partySerial, String title, String region,
      int stageHash, int difficulty, int maxMembers, String password, boolean autoAccept) {
    PartySnapshot snap;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null || (partySerial > 0 && p.serial != partySerial)) {
        state.emitBlock(leader, PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 1, "PARTY_NOT_FOUND");
        return new ActionResult(Status.PARTY_NOT_FOUND, 1, "PARTY_NOT_FOUND", null);
      }
      if (p.leaderCharId != leader.characterId()) {
        state.emitBlock(leader, PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 3, "LEADER_ONLY");
        return new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
      }
      p.title = title == null ? "" : title;
      p.region = region == null ? "" : region;
      p.stageHash = stageHash;
      p.difficulty = difficulty;
      p.maxMemberCount = Math.max(Math.max(2, p.members.size()), Math.min(PartyModels.MAX_PARTY_SIZE,
          maxMembers));
      p.password = password == null ? "" : password;
      p.autoAccept = autoAccept;
      snap = p.snapshot();
    }
    state.emitBlock(leader, PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 0, "");
    state.broadcast(snap, PartyModels.encodePartyInfoResult(snap, true), -1);
    return new ActionResult(Status.OK, 0, "UPDATED", snap);
  }

  public ActionResult requestJoinParty(Session requester, String targetLeaderName, String password) {
    return PartyDirectoryOps.requestJoin(state, requester, targetLeaderName, password);
  }

  public ActionResult acceptJoinParty(Session leader, String requesterName, boolean accepted) {
    return PartyDirectoryOps.acceptJoin(state, leader, requesterName, accepted);
  }

  public List<PartySnapshot> listParties(String region, int stageHash, int pageIdx, int perPage) {
    return PartyDirectoryOps.listParties(state, region, stageHash, pageIdx, perPage);
  }

  int countParties(String region, int stageHash) {
    return PartyDirectoryOps.countParties(state, region, stageHash);
  }

  public List<MemberSnapshot> listPlayersForInvite(int requesterCharId) {
    return PartyDirectoryOps.listPlayersForInvite(state, requesterCharId);
  }

  public PartySnapshot getPartyInfo(int partySerial) {
    synchronized (state) {
      MutableParty p = state.parties.get(partySerial);
      return p == null ? null : p.snapshot();
    }
  }

  public PartySnapshot getMyPartyInfo(int charId) {
    synchronized (state) {
      MutableParty p = state.byMember.get(charId);
      return p == null ? null : p.snapshot();
    }
  }

  public ActionResult setLootRule(Session leader, LootRule rule) {
    return PartyDirectoryOps.setLootRule(state, leader, rule);
  }

  public ActionResult disbandParty(Session leader) {
    PartySnapshot before;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      if (p.leaderCharId != leader.characterId()) {
        return new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
      }
      before = p.snapshot();
      for (MutableMember m : p.members.values()) {
        state.byMember.remove(m.charId, p);
        state.bridgeLeaveRoom(m.charId);
      }
      state.parties.remove(p.serial);
      state.clearPendingForParty(p.serial);
      state.dungeonSync.endRun(p.serial);
    }
    for (MemberSnapshot m : before.members()) {
      state.broadcast(before, PartyModels.encodeLeave(m.name(), m.actorSerial(), "", false), -1);
    }
    return new ActionResult(Status.OK, 0, "DISBANDED", before);
  }

  public PartySnapshot syncMemberInfo(
      Session member, long hp, long maxHp, int mp, int maxMp, int level, int classType) {
    return PartyDirectoryOps.syncMemberInfo(state, member, hp, maxHp, mp, maxMp, level, classType);
  }

  public void onCharacterUnbind(Session session) {
    if (session != null && session.characterId() > 0) {
      synchronized (state) {
        state.clearPendingInvitesForChar(session.characterId());
        state.clearPendingJoinsForChar(session.characterId());
      }
      leave(session);
    }
  }

  public void onDisconnect(Session session) {
    onCharacterUnbind(session);
  }
}
