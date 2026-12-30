// 【模块职责】提供 17 条 PartySystem 生命周期门面，协调 PartyState、PartyWireDispatcher 与组队副本同步。
// 【上游入口与下游输出】游戏路由调用 handle(session, packet)；输出原生 S2C 帧并桥接 RoomInviteLobbyService。
// 【线程模型与不变量】所有状态转移在 synchronized(state) 内原子完成；离开移交队长，空队销毁并清理副本实例。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在持锁时执行外部监听回调；17 op 映射须同步 docs/CHAT_PARTY_AOI_ROUTING.md。

package org.jfzr.party;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.party.PartyModels.ActionResult;
import org.jfzr.party.PartyModels.InviteRecord;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyState.LeaderReconcile;
import org.jfzr.party.PartyState.MutableMember;
import org.jfzr.party.PartyState.MutableParty;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Live 17-op PartySystem runtime bridged to RoomInviteLobbyService and PartyDungeonSync. */
public final class PartyRuntimeService {
  private static final Logger log = LoggerFactory.getLogger(PartyRuntimeService.class);
  public static final long DEFAULT_DISCONNECT_GRACE_MS = 120_000L;

  public record MemberMazeEligibility(long combatPower, int maxUnlockedStep) {
    public static final int UNLIMITED_STEP = Integer.MAX_VALUE;
  }

  public record RejoinResult(
      Status status,
      String message,
      PartySnapshot party,
      PartyDungeonSync.RunSnapshot run,
      PartyDungeonSync.MazeRunSnapshot maze) {
    public boolean rejoined() {
      return status == Status.OK;
    }
  }

  private record EnterCompletion(PartySnapshot party, PartyDungeonSync.RunSnapshot run) {}

  private final PartyState state;
  private final BiPredicate<Session, String> warpGateValidator;
  private final Function<Session, MemberMazeEligibility> memberEligibility;

  public PartyRuntimeService(GameContext ctx) {
    this(
        ctx.sessions(),
        ctx.roomInvites(),
        stage -> !ctx.stageInfos().sectors(stage).isEmpty(),
        ctx::sendPacket,
        null,
        buildStageHashToId(ctx),
        extractMaze(ctx),
        buildStageGraphLookup(ctx),
        buildDefaultEligibility(ctx),
        DEFAULT_DISCONNECT_GRACE_MS,
        System::nanoTime,
        System::currentTimeMillis);
  }

  public PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink) {
    this(sessions, roomInvites, knownStage, sink, null, System::nanoTime);
  }

  public PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      BiPredicate<Session, String> warpGateValidator) {
    this(sessions, roomInvites, knownStage, sink, warpGateValidator, System::nanoTime);
  }

  PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      LongSupplier clockNs) {
    this(sessions, roomInvites, knownStage, sink, null, clockNs);
  }

  PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      BiPredicate<Session, String> warpGateValidator,
      LongSupplier clockNs) {
    this(
        sessions,
        roomInvites,
        knownStage,
        sink,
        warpGateValidator,
        Map.of(),
        null,
        null,
        null,
        DEFAULT_DISCONNECT_GRACE_MS,
        clockNs,
        null);
  }

  public PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      BiPredicate<Session, String> warpGateValidator,
      Map<Integer, String> stageHashToId,
      StageReferences.Maze maze,
      Function<String, StageGraph> stageGraphLookup,
      Function<Session, MemberMazeEligibility> memberEligibility,
      long disconnectGraceMs,
      LongSupplier clockNs,
      LongSupplier clockMs) {
    this.state =
        new PartyState(
            Objects.requireNonNull(sessions),
            roomInvites == null ? new RoomInviteLobbyService() : roomInvites,
            knownStage == null ? s -> true : knownStage,
            Objects.requireNonNull(sink),
            clockNs,
            clockMs,
            disconnectGraceMs,
            stageHashToId,
            maze,
            stageGraphLookup);
    this.warpGateValidator =
        warpGateValidator != null
            ? warpGateValidator
            : (session, gateId) ->
                this.state.knownStage.test(session.currentStage())
                    && PartyModels.isValidWarpGateId(gateId);
    this.memberEligibility = memberEligibility;
  }

  private static Map<Integer, String> buildStageHashToId(GameContext ctx) {
    StageReferences refs = extractReferences(ctx);
    if (refs == null || refs.binary().isEmpty()) {
      return Map.of();
    }
    Map<Integer, String> map = new LinkedHashMap<>();
    for (StageReferences.Identity identity : refs.binary().values()) {
      if (identity != null && identity.hash() != 0 && identity.id() != null && !identity.id().isBlank()) {
        map.putIfAbsent(identity.hash(), identity.id());
      }
    }
    return Map.copyOf(map);
  }

  private static StageReferences.Maze extractMaze(GameContext ctx) {
    StageReferences refs = extractReferences(ctx);
    return refs == null ? null : refs.maze();
  }

  private static StageReferences extractReferences(GameContext ctx) {
    if (ctx == null || ctx.stageInfos() == null || ctx.stageInfos().catalog() == null) {
      return null;
    }
    return ctx.stageInfos().catalog().references();
  }

  private static Function<String, StageGraph> buildStageGraphLookup(GameContext ctx) {
    if (ctx == null || ctx.stageInfos() == null || ctx.stageInfos().catalog() == null) {
      return null;
    }
    UniversalStageCatalog catalog = ctx.stageInfos().catalog();
    return catalog::stage;
  }

  private static Function<Session, MemberMazeEligibility> buildDefaultEligibility(GameContext ctx) {
    if (ctx == null) {
      return null;
    }
    return session -> {
      long power = resolveSessionCombatPower(ctx, session);
      return new MemberMazeEligibility(power, MemberMazeEligibility.UNLIMITED_STEP);
    };
  }

  private static long resolveSessionCombatPower(GameContext ctx, Session session) {
    if (session == null || session.characterId() <= 0) {
      return 0L;
    }
    try {
      CharacterDao.Character character = ctx.characters().findById(session.characterId());
      if (character == null) {
        return 0L;
      }
      Map<String, Double> stats = session.actorStatusValues();
      String classCode = ctx.classCodeOf(character.classId());
      if (stats == null || stats.isEmpty()) {
        var snapshot = ctx.equipment().snapshot(character.id());
        stats = ctx.playerStatuses().calculate(classCode, character.level(), snapshot).values();
      }
      float power = new StageCombatPowerCalculator(ctx.database())
          .calculate(classCode, character.level(), stats);
      return Float.isFinite(power) && power >= 0.0F ? (long) power : 0L;
    } catch (RuntimeException failure) {
      log.warn("[party-maze] combat power lookup failed char={}: {}",
          session.characterId(), failure.getMessage());
      return 0L;
    }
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
    if (!PartyState.isActiveGameSession(sender)) {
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
      String effectiveStageId = resolveCreateStageId(stageHash, stageId);
      MutableParty p = new MutableParty(serial, title, region, stageHash, effectiveStageId,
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
    Session target = null;
    String targetName = null;
    PartySnapshot snap = null;
    MemberSnapshot inviterSnap = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    ActionResult error = null;
    synchronized (state) {
      target = state.findSessionByName(inviteeName);
      if (target == null) {
        return new ActionResult(Status.TARGET_OFFLINE, 2, "TARGET_OFFLINE", null);
      }
      MutableParty p = state.byMember.get(inviter.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      reconcile = reconcileLeaderIfOfflineLocked(p);
      error = requireLeaderLocked(p, inviter.characterId());
      if (error == null && state.dungeonSync.hasActiveRun(p.serial)) {
        error = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
      } else if (error == null && p.members.size() >= p.maxMemberCount) {
        error = new ActionResult(Status.PARTY_FULL, 4, "PARTY_FULL", p.snapshot());
      } else if (error == null && state.byMember.containsKey(target.characterId())) {
        error = new ActionResult(Status.ALREADY_IN_PARTY, 5, "TARGET_IN_PARTY", p.snapshot());
      } else if (error == null) {
        String targetKey = PartyState.inviteKey(target);
        long nowNs = state.nowNs();
        InviteRecord existing = state.pendingInvites.get(targetKey);
        if (existing != null) {
          if (state.isInviteActiveLocked(existing, nowNs) && existing.partySerial() != p.serial) {
            error = new ActionResult(Status.INVALID_STATE, 9, "INVITE_PENDING", p.snapshot());
          } else {
            state.pendingInvites.remove(targetKey);
          }
        }
        if (error == null) {
          inviterSnap = p.members.get(inviter.characterId()).snapshot();
          targetName = PartyState.displayName(target);
          state.pendingInvites.put(
              targetKey,
              new InviteRecord(p.serial, inviter.characterId(), inviterSnap.name(), targetName, nowNs));
          snap = p.snapshot();
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    if (error != null) {
      return error;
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
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    synchronized (state) {
      inv = state.pendingInvites.remove(key);
      if (inv == null) {
        return new ActionResult(Status.NO_PENDING_INVITE, 1, "NO_PENDING_INVITE", null);
      }
      MutableParty invParty = state.parties.get(inv.partySerial());
      reconcile = state.purgeExpiredDisconnectedLocked(invParty, state.nowMs());
      if (result != 0) {
        MutableParty p = state.parties.get(inv.partySerial());
        snap = p == null ? null : p.snapshot();
      } else {
        failure = state.validateInviteAcceptLocked(inv, invitee.characterId(), state.nowNs());
        if (failure == null) {
          MutableParty p = state.parties.get(inv.partySerial());
          if (state.dungeonSync.hasActiveRun(p.serial)) {
            failure = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
          }
        }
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
    state.broadcastLeaderReconcile(reconcile);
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
    PartySnapshot before = null;
    PartySnapshot after = null;
    EnterCompletion completed = null;
    MutableMember removed = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    ActionResult error = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      reconcile = reconcileLeaderIfOfflineLocked(p);
      error = requireLeaderLocked(p, leader.characterId());
      if (error == null) {
        removed = PartyState.findMemberByName(p, targetName);
        if (removed == null || removed.charId == leader.characterId()) {
          error = new ActionResult(Status.INVALID_TARGET, 6, "INVALID_TARGET", p.snapshot());
        } else {
          before = p.snapshot();
          p.members.remove(removed.charId);
          p.disconnectedMembers.remove(removed.charId);
          state.byMember.remove(removed.charId, p);
          state.clearPendingForMemberInParty(p.serial, removed.charId);
          state.bridgeLeaveRoom(removed.charId);
          state.dungeonSync.removeDisconnectedMember(p.serial, removed.charId);
          completed = tryCompleteEnterWaitingLocked(p);
          after = completed != null ? completed.party() : p.snapshot();
          if (completed == null) {
            state.dungeonSync.syncPartyState(p.serial, after);
          }
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    if (error != null) {
      return error;
    }
    state.broadcast(before,
        PartyModels.encodeLeave(removed.name, removed.actorSerial, after.leaderName(), true), -1);
    finishEnterWaiting(completed);
    return new ActionResult(Status.OK, 0, "KICKED", after);
  }

  public ActionResult leave(Session member) {
    return leaveInternal(member, false);
  }

  private ActionResult leaveInternal(Session member, boolean disconnectGuard) {
    PartySnapshot before;
    PartySnapshot after = null;
    PartySnapshot graceSnap = null;
    EnterCompletion completed = null;
    MutableMember removed = null;
    List<MemberSnapshot> pruned = List.of();
    LeaderReconcile expired = LeaderReconcile.NONE;
    String nextLeader = "";
    boolean leaderChanged = false;
    int charId = member.characterId();
    synchronized (state) {
      if (disconnectGuard) {
        if (state.hasOtherActiveSessionForChar(member, charId)) {
          return new ActionResult(Status.OK, 0, "RECONNECTED", null);
        }
        state.clearPendingInvitesForChar(charId);
        state.clearPendingJoinsForChar(charId);
      }
      MutableParty p = state.byMember.get(charId);
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      expired = state.purgeExpiredDisconnectedLocked(p, state.nowMs());
      if (!p.members.containsKey(charId)) {
        before = null;
      } else if (disconnectGuard && state.dungeonSync.hasActiveRun(p.serial)) {
        before = null;
        graceSnap = handleActiveRunDisconnectLocked(p, charId);
      } else {
        state.byMember.remove(charId, p);
        p.disconnectedMembers.remove(charId);
        state.dungeonSync.removeDisconnectedMember(p.serial, charId);
        before = p.snapshot();
        removed = p.members.remove(charId);
        state.bridgeLeaveRoom(charId);
        if (p.leaderCharId == charId || state.findSessionByCharId(p.leaderCharId) == null) {
          pruned = state.pruneInactiveMembers(p, -1);
        }
        if (p.members.isEmpty()) {
          state.parties.remove(p.serial);
          state.clearPendingForParty(p.serial);
          state.dungeonSync.endRun(p.serial);
        } else {
          if (p.leaderCharId == charId || !p.members.containsKey(p.leaderCharId)) {
            int oldLeaderCharId = p.leaderCharId;
            p.leaderCharId = state.pickNextLeaderLocked(p);
            leaderChanged = true;
            state.clearPendingInvitesByInviter(p.serial, oldLeaderCharId);
          }
          completed = tryCompleteEnterWaitingLocked(p);
          after = completed != null ? completed.party() : p.snapshot();
          nextLeader = after.leaderName();
          if (completed == null) {
            state.dungeonSync.syncPartyState(p.serial, after);
          }
        }
      }
    }
    state.broadcastLeaderReconcile(expired);
    if (graceSnap != null) {
      state.broadcast(graceSnap, PartyModels.encodePartyInfoResult(graceSnap, true), charId);
      return new ActionResult(Status.OK, 0, "DISCONNECTED_GRACE", graceSnap);
    }
    if (before == null) {
      return new ActionResult(Status.OK, 0, "LEFT", null);
    }
    state.broadcast(before, PartyModels.encodeLeave(removed.name, removed.actorSerial, nextLeader,
        false), -1);
    if (after != null) {
      for (MemberSnapshot ghost : pruned) {
        state.broadcast(after,
            PartyModels.encodeLeave(ghost.name(), ghost.actorSerial(), nextLeader, false), -1);
      }
      if (leaderChanged) {
        state.broadcast(after, PartyModels.encodeSetLeader(nextLeader), -1);
      }
    }
    finishEnterWaiting(completed);
    return new ActionResult(Status.OK, 0, "LEFT", after);
  }

  private PartySnapshot handleActiveRunDisconnectLocked(MutableParty p, int charId) {
    long deadlineMs = state.nowMs() + state.disconnectGraceMs;
    p.disconnectedMembers.put(charId, deadlineMs);
    state.dungeonSync.markMemberDisconnected(p.serial, charId, deadlineMs);
    boolean allDisconnected = p.members.keySet().stream().allMatch(p.disconnectedMembers::containsKey);
    if (allDisconnected) {
      for (MutableMember m : p.members.values()) {
        state.byMember.remove(m.charId, p);
        state.bridgeLeaveRoom(m.charId);
      }
      p.members.clear();
      p.disconnectedMembers.clear();
      state.parties.remove(p.serial);
      state.clearPendingForParty(p.serial);
      state.dungeonSync.endRun(p.serial);
      return null;
    }
    return p.snapshot();
  }

  public RejoinResult tryRejoinActiveRun(Session session) {
    if (!PartyState.isActiveGameSession(session)) {
      return new RejoinResult(Status.INVALID_STATE, "INACTIVE_SESSION", null, null, null);
    }
    int charId = session.characterId();
    LeaderReconcile expired;
    PartySnapshot partySnap = null;
    PartyDungeonSync.RunSnapshot runSnap = null;
    PartyDungeonSync.MazeRunSnapshot mazeSnap = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(charId);
      if (p == null) {
        return new RejoinResult(Status.PARTY_NOT_FOUND, "NO_ACTIVE_RUN_SLOT", null, null, null);
      }
      expired = state.purgeExpiredDisconnectedLocked(p, state.nowMs());
      if (!state.parties.containsKey(p.serial)
          || !p.members.containsKey(charId)
          || !p.disconnectedMembers.containsKey(charId)
          || !state.dungeonSync.hasActiveRun(p.serial)) {
        partySnap = null;
      } else {
        p.disconnectedMembers.remove(charId);
        MutableMember m = p.members.get(charId);
        if (session.currentStage() != null && !session.currentStage().isBlank()) {
          m.villageId = session.currentStage();
        }
        state.dungeonSync.markMemberReconnected(p.serial, charId);
        partySnap = p.snapshot();
        runSnap = state.dungeonSync.snapshot(p.serial);
        mazeSnap = state.dungeonSync.getMazeRunSnapshot(p.serial);
      }
    }
    state.broadcastLeaderReconcile(expired);
    if (partySnap == null) {
      return new RejoinResult(
          Status.INVALID_STATE, "REJOIN_EXPIRED_OR_UNAVAILABLE", null, null, null);
    }
    state.sink.accept(session, PartyModels.encodePartyInfoResult(partySnap, true));
    state.broadcast(partySnap, PartyModels.encodePartyInfoResult(partySnap, true), charId);
    return new RejoinResult(Status.OK, "REJOINED", partySnap, runSnap, mazeSnap);
  }

  public ActionResult transferLeader(Session leader, String newLeaderName) {
    PartySnapshot snap = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    ActionResult error = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      reconcile = reconcileLeaderIfOfflineLocked(p);
      error = requireLeaderLocked(p, leader.characterId());
      if (error == null) {
        MutableMember next = PartyState.findMemberByName(p, newLeaderName);
        if (next == null) {
          error = new ActionResult(Status.INVALID_TARGET, 6, "INVALID_TARGET", p.snapshot());
        } else if (state.findSessionByCharId(next.charId) == null) {
          error = new ActionResult(Status.TARGET_OFFLINE, 2, "TARGET_OFFLINE", p.snapshot());
        } else {
          int oldLeaderCharId = p.leaderCharId;
          p.leaderCharId = next.charId;
          if (oldLeaderCharId != next.charId) {
            state.clearPendingInvitesByInviter(p.serial, oldLeaderCharId);
          }
          snap = p.snapshot();
          state.dungeonSync.syncPartyState(p.serial, snap);
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    if (error != null) {
      return error;
    }
    state.broadcast(snap, PartyModels.encodeSetLeader(snap.leaderName()), -1);
    return new ActionResult(Status.OK, 0, "LEADER_CHANGED", snap);
  }

  public ActionResult setReady(Session member, boolean ready) {
    PartySnapshot snap;
    EnterCompletion completed;
    synchronized (state) {
      MutableParty p = state.byMember.get(member.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      MutableMember m = p.members.get(member.characterId());
      m.ready = ready;
      state.bridgeReadyRoom(m.charId, ready);
      completed = ready ? tryCompleteEnterWaitingLocked(p) : null;
      snap = completed != null ? completed.party() : p.snapshot();
    }
    state.broadcast(snap, PartyModels.encodeReadyState(member.playerSerial(), ready), -1);
    finishEnterWaiting(completed);
    return new ActionResult(Status.OK, 0, "READY_UPDATED", snap);
  }

  public ActionResult startEnterWaiting(Session leader, int parallelMazeStep) {
    PartySnapshot snap = null;
    List<MemberSnapshot> pruned = List.of();
    EnterCompletion completed = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    ActionResult error = null;
    boolean emitMazeRejection = false;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      reconcile = reconcileLeaderIfOfflineLocked(p);
      error = requireLeaderLocked(p, leader.characterId());
      if (error == null) {
        if (state.dungeonSync.hasActiveRun(p.serial)) {
          error = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
        } else {
          error = validateMazeEntryLocked(p, parallelMazeStep);
          if (error != null) {
            emitMazeRejection = true;
          } else {
            pruned = state.pruneInactiveMembers(p, leader.characterId());
            p.enterWaiting = true;
            p.parallelMazeStep = parallelMazeStep;
            state.bridgeLaunchRoom(leader.characterId());
            completed = tryCompleteEnterWaitingLocked(p);
            snap = completed != null ? completed.party() : p.snapshot();
          }
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    if (error != null) {
      if (emitMazeRejection) {
        state.emitBlock(leader, PartyModels.OP_S2C_START_ENTER_WAITING, error.code(), error.message());
      }
      return error;
    }
    for (MemberSnapshot removed : pruned) {
      state.broadcast(snap, PartyModels.encodeLeave(removed.name(), removed.actorSerial(),
          snap.leaderName(), false), -1);
    }
    state.broadcast(snap, PartyModels.encodeStepU32(PartyModels.OP_S2C_START_ENTER_WAITING,
        parallelMazeStep), -1);
    if (completed != null) {
      finishEnterWaiting(completed);
      return new ActionResult(Status.OK, 0, "STARTED", completed.party());
    }
    return new ActionResult(Status.NOT_READY, 7, "WAITING", snap);
  }

  private ActionResult validateMazeEntryLocked(MutableParty p, int parallelMazeStep) {
    if (parallelMazeStep < 0) {
      return new ActionResult(Status.INVALID_STATE, 9, "MAZE_ENTRY_DENIED:negative_step", p.snapshot());
    }
    StageReferences.Maze maze = state.maze;
    if (maze == null) {
      return null;
    }
    boolean isMazeStage = maze.id().equals(p.stageId);
    if (!isMazeStage) {
      ParallelMazeRules.EntryCheck check =
          ParallelMazeRules.verifyEntry(maze, p.stageId, parallelMazeStep, 0, false, 0L);
      if (!check.allowed()) {
        return new ActionResult(
            Status.INVALID_STATE, 9, "MAZE_ENTRY_DENIED:" + check.reason(), p.snapshot());
      }
      return null;
    }
    for (MutableMember m : p.members.values()) {
      Session memberSession = state.findSessionByCharId(m.charId);
      if (memberSession == null) {
        continue;
      }
      MemberMazeEligibility elig = resolveMemberEligibility(memberSession, m);
      ParallelMazeRules.EntryCheck check =
          ParallelMazeRules.verifyEntry(maze, p.stageId, parallelMazeStep, 0, false, elig.combatPower());
      if (!check.allowed()) {
        return new ActionResult(
            Status.INVALID_STATE, 9,
            "MAZE_ENTRY_DENIED:" + m.name + ":" + check.reason(), p.snapshot());
      }
      if (elig.maxUnlockedStep() < parallelMazeStep) {
        return new ActionResult(
            Status.INVALID_STATE, 9,
            "MAZE_STEP_LOCKED:" + m.name + ":max=" + elig.maxUnlockedStep(), p.snapshot());
      }
    }
    return null;
  }

  private MemberMazeEligibility resolveMemberEligibility(Session session, MutableMember member) {
    if (memberEligibility != null) {
      MemberMazeEligibility provided = memberEligibility.apply(session);
      if (provided != null) {
        return provided;
      }
    }
    return new MemberMazeEligibility(member.dps, MemberMazeEligibility.UNLIMITED_STEP);
  }

  private String resolveCreateStageId(int stageHash, String fallbackStageId) {
    if (stageHash != 0 && !state.stageHashToId.isEmpty()) {
      String resolved = state.resolveStageId(stageHash);
      if (resolved != null && !resolved.isBlank()) {
        return resolved;
      }
      log.warn("[party] createParty unknown stageHash={} fallbackStageId={}", stageHash, fallbackStageId);
    }
    return fallbackStageId == null ? "" : fallbackStageId;
  }

  private ActionResult requireLeaderLocked(MutableParty p, int actorCharId) {
    if (!p.members.containsKey(actorCharId)) {
      return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
    }
    if (p.leaderCharId != actorCharId) {
      return new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
    }
    return null;
  }

  private LeaderReconcile reconcileLeaderIfOfflineLocked(MutableParty p) {
    return reconcileLeaderIfOfflineLocked(state, p);
  }

  static LeaderReconcile reconcileLeaderIfOfflineLocked(PartyState state, MutableParty p) {
    if (p == null) {
      return LeaderReconcile.NONE;
    }
    LeaderReconcile expired = state.purgeExpiredDisconnectedLocked(p, state.nowMs());
    if (p.members.isEmpty() || state.findSessionByCharId(p.leaderCharId) != null) {
      return expired;
    }
    if (state.dungeonSync.hasActiveRun(p.serial) && p.disconnectedMembers.containsKey(p.leaderCharId)) {
      return expired;
    }
    List<MemberSnapshot> pruned = state.pruneInactiveMembers(p, -1);
    if (p.members.isEmpty()) {
      state.parties.remove(p.serial);
      state.clearPendingForParty(p.serial);
      state.dungeonSync.endRun(p.serial);
      return PartyState.mergeReconcile(expired, new LeaderReconcile(null, pruned, false));
    }
    int oldLeaderId = p.leaderCharId;
    int nextLeaderId = state.pickNextLeaderLocked(p);
    boolean leaderChanged = nextLeaderId != oldLeaderId;
    p.leaderCharId = nextLeaderId;
    if (leaderChanged) {
      state.clearPendingInvitesByInviter(p.serial, oldLeaderId);
    }
    PartySnapshot reconciledSnap = p.snapshot();
    state.dungeonSync.syncPartyState(p.serial, reconciledSnap);
    return PartyState.mergeReconcile(expired, new LeaderReconcile(reconciledSnap, pruned, leaderChanged));
  }

  private EnterCompletion tryCompleteEnterWaitingLocked(MutableParty p) {
    if (!p.enterWaiting || p.members.isEmpty()
        || !p.members.values().stream().allMatch(m -> m.ready)) {
      return null;
    }
    PartySnapshot launchSnap = p.snapshot();
    PartyDungeonSync.RunSnapshot runSnap = state.dungeonSync.registerRunIfAbsent(
        launchSnap, launchSnap.stageId(), "S1", launchSnap.difficulty(), launchSnap.parallelMazeStep());
    if (runSnap == null) {
      return null;
    }
    p.enterWaiting = false;
    for (MutableMember m : p.members.values()) {
      m.ready = false;
      state.bridgeReadyRoom(m.charId, false);
    }
    return new EnterCompletion(p.snapshot(), runSnap);
  }

  private void finishEnterWaiting(EnterCompletion completed) {
    if (completed == null) {
      return;
    }
    state.dungeonSync.notifyRunStarted(completed.run());
    state.broadcast(completed.party(),
        PartyModels.encodeStepU32(
            PartyModels.OP_S2C_COMPLETE_ENTER_WAITING, completed.party().parallelMazeStep()), -1);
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
    String gate = warpGateId == null ? "" : warpGateId;
    PartySnapshot snap;
    String name;
    synchronized (state) {
      MutableParty p = state.byMember.get(member.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      ActionResult rejected = validateWarpGateLocked(p, member, stepIn, gate);
      if (rejected != null) {
        return rejected;
      }
      MutableMember m = p.members.get(member.characterId());
      m.villageId = member.currentStage();
      if (!stepIn && !m.inWarpGate) {
        return new ActionResult(Status.OK, 0, "WARP_UPDATED", p.snapshot());
      }
      if (!stepIn && !gate.isEmpty() && !gate.equals(m.warpGateId)) {
        return new ActionResult(Status.INVALID_STATE, 9, "INVALID_WARP_GATE", p.snapshot());
      }
      m.inWarpGate = stepIn;
      m.warpGateId = stepIn ? gate : "";
      name = m.name;
      snap = p.snapshot();
    }
    state.broadcast(snap, PartyModels.encodeStepInWarpGate(name, stepIn, gate), -1);
    return new ActionResult(Status.OK, 0, "WARP_UPDATED", snap);
  }

  private ActionResult validateWarpGateLocked(
      MutableParty p, Session member, boolean stepIn, String gate) {
    if (stepIn && !PartyModels.isValidWarpGateId(gate)) {
      return new ActionResult(Status.INVALID_STATE, 9, "INVALID_WARP_GATE", p.snapshot());
    }
    if (!stepIn && !gate.isEmpty() && !PartyModels.isValidWarpGateId(gate)) {
      return new ActionResult(Status.INVALID_STATE, 9, "INVALID_WARP_GATE", p.snapshot());
    }
    String memberStage = member.currentStage();
    if (memberStage == null || memberStage.isBlank()) {
      return new ActionResult(Status.INVALID_STATE, 9, "STAGE_MISMATCH", p.snapshot());
    }
    String expectedStage = resolveExpectedWarpStageLocked(p);
    if (!expectedStage.isEmpty() && !memberStage.equals(expectedStage)) {
      return new ActionResult(Status.INVALID_STATE, 9, "STAGE_MISMATCH", p.snapshot());
    }
    if (stepIn && !warpGateValidator.test(member, gate)) {
      return new ActionResult(Status.INVALID_STATE, 9, "INVALID_WARP_GATE", p.snapshot());
    }
    return null;
  }

  private String resolveExpectedWarpStageLocked(MutableParty p) {
    Session leaderSession = state.findSessionByCharId(p.leaderCharId);
    if (leaderSession != null && leaderSession.currentStage() != null
        && !leaderSession.currentStage().isBlank()) {
      return leaderSession.currentStage();
    }
    if (!p.stageId.isBlank()) {
      return p.stageId;
    }
    MutableMember leaderMember = p.members.get(p.leaderCharId);
    if (leaderMember != null && !leaderMember.villageId.isBlank()) {
      return leaderMember.villageId;
    }
    return "";
  }

  public ActionResult changePartyInfo(
      Session leader, int partySerial, String title, String region,
      int stageHash, int difficulty, int maxMembers, String password, boolean autoAccept) {
    PartySnapshot snap = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    ActionResult error = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null || (partySerial > 0 && p.serial != partySerial)) {
        error = new ActionResult(Status.PARTY_NOT_FOUND, 1, "PARTY_NOT_FOUND", null);
      } else {
        reconcile = reconcileLeaderIfOfflineLocked(p);
        if (!p.members.containsKey(leader.characterId())) {
          error = new ActionResult(Status.PARTY_NOT_FOUND, 1, "PARTY_NOT_FOUND", null);
        } else if (p.leaderCharId != leader.characterId()) {
          error = new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
        } else if (state.dungeonSync.hasActiveRun(p.serial)) {
          error = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
        } else {
          String resolvedStageId = null;
          if (stageHash != 0 && !state.stageHashToId.isEmpty()) {
            resolvedStageId = state.resolveStageId(stageHash);
            if (resolvedStageId == null || resolvedStageId.isBlank()) {
              log.warn("[party] changePartyInfo rejected unknown stageHash={} partySerial={} leader={}",
                  stageHash, p.serial, leader.characterId());
              error = new ActionResult(Status.INVALID_STATE, 9, "UNKNOWN_STAGE_HASH", p.snapshot());
            }
          }
          if (error == null) {
            p.title = title == null ? "" : title;
            p.region = region == null ? "" : region;
            p.stageHash = stageHash;
            if (resolvedStageId != null) {
              p.stageId = resolvedStageId;
            }
            p.difficulty = difficulty;
            p.maxMemberCount = Math.max(Math.max(2, p.members.size()), Math.min(PartyModels.MAX_PARTY_SIZE,
                maxMembers));
            p.password = password == null ? "" : password;
            p.autoAccept = autoAccept;
            snap = p.snapshot();
          }
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    if (error != null) {
      state.emitBlock(leader, PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, error.code(), error.message());
      return error;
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
    PartySnapshot snap = null;
    LeaderReconcile expired = LeaderReconcile.NONE;
    synchronized (state) {
      MutableParty p = state.parties.get(partySerial);
      if (p != null) {
        expired = state.purgeExpiredDisconnectedLocked(p, state.nowMs());
        MutableParty after = state.parties.get(partySerial);
        snap = after == null ? null : after.snapshot();
      }
    }
    state.broadcastLeaderReconcile(expired);
    return snap;
  }

  public PartySnapshot getMyPartyInfo(int charId) {
    PartySnapshot snap = null;
    LeaderReconcile expired = LeaderReconcile.NONE;
    synchronized (state) {
      MutableParty p = state.byMember.get(charId);
      if (p != null) {
        expired = state.purgeExpiredDisconnectedLocked(p, state.nowMs());
        MutableParty after = state.byMember.get(charId);
        snap = after == null ? null : after.snapshot();
      }
    }
    state.broadcastLeaderReconcile(expired);
    return snap;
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
      leaveInternal(session, true);
    }
  }

  public void onDisconnect(Session session) {
    onCharacterUnbind(session);
  }
}
