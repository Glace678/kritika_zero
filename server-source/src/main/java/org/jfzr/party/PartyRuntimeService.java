// 【模块职责】提供 17 条 PartySystem 生命周期门面，协调 PartyState、PartyWireDispatcher 与组队副本同步。
// 【上游入口与下游输出】游戏路由调用 handle(session, packet)；输出原生 S2C 帧并桥接 RoomInviteLobbyService。
// 【线程模型与不变量】所有状态转移在 synchronized(state) 内原子完成；离开移交队长，空队销毁并清理副本实例。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在持锁时执行外部监听回调；17 op 映射须同步 docs/CHAT_PARTY_AOI_ROUTING.md。

package org.jfzr.party;

import java.util.ArrayList;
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
import java.util.function.ToLongFunction;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.game.GameContext;
import org.jfzr.party.PartyModels.ActionResult;
import org.jfzr.party.PartyModels.InviteRecord;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberProfile;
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
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Live 17-op PartySystem runtime bridged to RoomInviteLobbyService and PartyDungeonSync. */
public final class PartyRuntimeService implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(PartyRuntimeService.class);
  public static final long DEFAULT_DISCONNECT_GRACE_MS = 120_000L;
  public static final long DEFAULT_OFFLINE_LEADER_HANDOVER_MS = 0L;

  public record MemberMazeEligibility(long combatPower, int maxUnlockedStep) {
    public static final int UNLIMITED_STEP = Integer.MAX_VALUE;
  }

  public record EntryPrereqResult(boolean allowed, String reason) {
    public static final EntryPrereqResult OK = new EntryPrereqResult(true, "");

    public static EntryPrereqResult deny(String reason) {
      String safe = (reason == null || reason.isBlank()) ? "ENTRY_PREREQ_FAILED" : reason;
      return new EntryPrereqResult(false, safe);
    }
  }

  @FunctionalInterface
  public interface MemberEntryValidator {
    EntryPrereqResult validate(
        Session memberSession, String stageId, int stageHash, int difficulty, int parallelMazeStep);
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

  private record EnterCompletion(
      PartySnapshot party,
      PartyDungeonSync.RunSnapshot run,
      List<MemberSnapshot> pruned,
      boolean leaderChanged,
      boolean waitingCancelled) {
    boolean launched() {
      return run != null;
    }
  }

  private record ActiveRunDisconnectOutcome(
      PartySnapshot graceSnap, PartyDungeonSync.RunTermination runTermination) {}

  private record MazeAdvanceTask(int partySerial, String nextSector, long nowMs) {}

  private record MazeSettleTask(int partySerial, boolean cleared, long nowMs) {}

  private final PartyState state;
  private final BiPredicate<Session, String> warpGateValidator;
  private final Function<Session, MemberMazeEligibility> memberEligibility;
  private final MemberEntryValidator memberEntryValidator;
  private final PartyMazeProgressStore mazeProgressStore;
  private final PartyRunLifecycleObserver lifecycleObserver;

  public PartyRuntimeService(GameContext ctx) {
    this(ctx, new PartyMazeProgressStore(ctx == null ? null : ctx.database()));
  }

  private PartyRuntimeService(GameContext ctx, PartyMazeProgressStore progressStore) {
    this(
        ctx.sessions(),
        ctx.roomInvites(),
        stage -> !ctx.stageInfos().sectors(stage).isEmpty(),
        ctx::sendPacket,
        null,
        PartyStageEntry.stageIds(ctx),
        PartyStageEntry.maze(ctx),
        PartyStageEntry.graphs(ctx),
        PartyStageEntry.eligibility(ctx, progressStore),
        PartyStageEntry.memberEntry(ctx),
        DEFAULT_DISCONNECT_GRACE_MS,
        System::nanoTime,
        System::currentTimeMillis,
        PartyMemberProfiles.resolver(ctx),
        progressStore,
        PartyRunLifecycleObserver.isEnabledByProperty());
  }

  public PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink) {
    this(sessions, roomInvites, knownStage, sink, null, System::nanoTime, null);
  }

  public PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      Function<Session, MemberProfile> profileResolver) {
    this(sessions, roomInvites, knownStage, sink, null, System::nanoTime, profileResolver);
  }

  public PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      BiPredicate<Session, String> warpGateValidator) {
    this(sessions, roomInvites, knownStage, sink, warpGateValidator, System::nanoTime, null);
  }

  PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      LongSupplier clockNs) {
    this(sessions, roomInvites, knownStage, sink, null, clockNs, null);
  }

  PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      BiPredicate<Session, String> warpGateValidator,
      LongSupplier clockNs) {
    this(sessions, roomInvites, knownStage, sink, warpGateValidator, clockNs, null);
  }

  PartyRuntimeService(
      SessionManager sessions,
      RoomInviteLobbyService roomInvites,
      Predicate<String> knownStage,
      BiConsumer<Session, Packet> sink,
      BiPredicate<Session, String> warpGateValidator,
      LongSupplier clockNs,
      Function<Session, MemberProfile> profileResolver) {
    this(sessions, roomInvites, knownStage, sink, warpGateValidator,
        Map.of(), null, null, null, DEFAULT_DISCONNECT_GRACE_MS, clockNs, null, profileResolver);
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
    this(sessions, roomInvites, knownStage, sink, warpGateValidator,
        stageHashToId, maze, stageGraphLookup, memberEligibility,
        disconnectGraceMs, clockNs, clockMs, null);
  }

  PartyRuntimeService(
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
      LongSupplier clockMs,
      Function<Session, MemberProfile> profileResolver) {
    this(
        sessions,
        roomInvites,
        knownStage,
        sink,
        warpGateValidator,
        stageHashToId,
        maze,
        stageGraphLookup,
        memberEligibility,
        null,
        disconnectGraceMs,
        clockNs,
        clockMs,
        profileResolver,
        null,
        false);
  }

  PartyRuntimeService(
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
      LongSupplier clockMs,
      Function<Session, MemberProfile> profileResolver,
      PartyMazeProgressStore mazeProgressStore,
      boolean startObserver) {
    this(
        sessions,
        roomInvites,
        knownStage,
        sink,
        warpGateValidator,
        stageHashToId,
        maze,
        stageGraphLookup,
        memberEligibility,
        null,
        disconnectGraceMs,
        clockNs,
        clockMs,
        profileResolver,
        mazeProgressStore,
        startObserver);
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
      MemberEntryValidator memberEntryValidator,
      long disconnectGraceMs,
      LongSupplier clockNs,
      LongSupplier clockMs,
      Function<Session, MemberProfile> profileResolver,
      PartyMazeProgressStore mazeProgressStore,
      boolean startObserver) {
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
            stageGraphLookup,
            profileResolver);
    this.warpGateValidator =
        warpGateValidator != null
            ? warpGateValidator
            : (session, gateId) ->
                this.state.knownStage.test(session.currentStage())
                    && PartyModels.isValidWarpGateId(gateId);
    this.memberEligibility = memberEligibility;
    this.memberEntryValidator = memberEntryValidator;
    this.mazeProgressStore = mazeProgressStore;
    if (this.mazeProgressStore != null && this.state.maze != null) {
      this.state.dungeonSync.addListener(createMazeProgressListener());
    }
    this.lifecycleObserver = startObserver ? new PartyRunLifecycleObserver(this) : null;
  }

  public void setOfflineLeaderHandoverMs(long handoverMs) {
    synchronized (state) {
      state.offlineLeaderHandoverMs = Math.max(0L, Math.min(handoverMs, state.disconnectGraceMs));
    }
  }

  public long offlineLeaderHandoverMs() {
    synchronized (state) {
      return state.offlineLeaderHandoverMs;
    }
  }

  private PartyDungeonSync.DungeonEventListener createMazeProgressListener() {
    return new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        if (run == null || mazeProgressStore == null || state.maze == null) {
          return;
        }
        PartyDungeonSync.MazeRunSnapshot mazeSnap =
            state.dungeonSync.getMazeRunSnapshot(run.partySerial());
        if (mazeSnap == null || !mazeSnap.cleared()) {
          return;
        }
        boolean withinTimeLimit = mazeSnap.rewardRate() >= 1.0;
        long nowMs = state.nowMs();
        for (int charId : run.memberVitals().keySet()) {
          mazeProgressStore.recordClear(
              charId, state.maze, mazeSnap.parallelMazeStep(), withinTimeLimit, nowMs);
        }
      }
    };
  }

  static Function<Session, MemberMazeEligibility> buildMazeEligibility(
      StageReferences.Maze maze,
      PartyMazeProgressStore progressStore,
      ToLongFunction<Session> combatPowerResolver) {
    return session -> {
      long power = combatPowerResolver == null ? 0L : combatPowerResolver.applyAsLong(session);
      int charId = session == null ? 0 : session.characterId();
      int unlockedStep =
          progressStore != null
              ? progressStore.maxUnlockedStep(charId, maze)
              : ParallelMazeRules.initialUnlockedStep(maze);
      return new MemberMazeEligibility(power, unlockedStep);
    };
  }

  public PartyDungeonSync dungeonSync() {
    return state.dungeonSync;
  }

  public void setDungeonEventListener(PartyDungeonSync.DungeonEventListener listener) {
    state.dungeonSync.setListener(listener);
  }

  public void addDungeonEventListener(PartyDungeonSync.DungeonEventListener listener) {
    state.dungeonSync.addListener(listener);
  }

  public void removeDungeonEventListener(PartyDungeonSync.DungeonEventListener listener) {
    state.dungeonSync.removeListener(listener);
  }

  boolean hasWorkForObserver() {
    if (state.dungeonSync.hasAnyActiveRun()) {
      return true;
    }
    synchronized (state) {
      for (MutableParty p : state.parties.values()) {
        if (p.enterWaiting) {
          return true;
        }
      }
      return false;
    }
  }

  boolean isLifecycleObserverRunning() {
    return lifecycleObserver != null && lifecycleObserver.isRunning();
  }

  @Override
  public void close() {
    if (lifecycleObserver != null) {
      lifecycleObserver.close();
    }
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
    if (packet.opcode() != PartyModels.OP_C2S_LEAVE && needsActiveRunRejoin(sender.characterId())) {
      tryRejoinActiveRun(sender);
    }
    PartyWireDispatcher.dispatch(this, sender, packet.opcode(), new PacketReader(packet.body()),
        state.sink);
    return true;
  }

  private boolean needsActiveRunRejoin(int charId) {
    synchronized (state) {
      MutableParty p = state.byMember.get(charId);
      return p != null
          && p.disconnectedMembers.containsKey(charId)
          && state.dungeonSync.hasActiveRun(p.serial);
    }
  }

  public ActionResult createParty(
      Session leader, String title, String region, int stageHash, String stageId,
      int difficulty, int maxMembers, String password, boolean autoAccept) {
    if (!PartyModels.isValidPartyInfo(title, region, password, difficulty)) {
      state.emitBlock(leader, PartyModels.OP_S2C_CREATE_PARTY_RESULT, 9, "INVALID_PARTY_INFO");
      return new ActionResult(Status.INVALID_STATE, 9, "INVALID_PARTY_INFO", null);
    }
    MemberProfile leaderProfile = state.resolveProfile(leader);
    PartySnapshot snap = null;
    PartySnapshot existingSnap = null;
    synchronized (state) {
      var existing = state.byMember.get(leader.characterId());
      if (existing != null) {
        existingSnap = existing.snapshot();
      } else {
        int serial = state.nextPartySerial++;
        MutableMember lm = state.memberFromProfile(leader, leaderProfile);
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
    }
    if (existingSnap != null) {
      state.emitBlock(leader, PartyModels.OP_S2C_CREATE_PARTY_RESULT, 1, "ALREADY_IN_PARTY");
      return new ActionResult(Status.ALREADY_IN_PARTY, 1, "ALREADY_IN_PARTY", existingSnap);
    }
    state.emitBlock(leader, PartyModels.OP_S2C_CREATE_PARTY_RESULT, 0, "");
    state.sink.accept(leader, PartyModels.encodePartyInfoResult(snap, true));
    return new ActionResult(Status.OK, 0, "CREATED", snap);
  }

  public ActionResult invite(Session inviter, String inviteeName) {
    MemberProfile inviterProfile = state.hasProfileResolver() ? state.resolveProfile(inviter) : null;
    Session target = state.findSessionByName(inviteeName);
    String targetName = PartyState.isActiveGameSession(target) ? state.displayName(target) : "";
    PartySnapshot snap = null;
    MemberSnapshot inviterSnap = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    PartySnapshot timedOutWaiting = null;
    PartyDungeonSync.RunTermination staleRun = null;
    ActionResult error = null;
    synchronized (state) {
      if (!PartyState.isActiveGameSession(target)) {
        error = new ActionResult(Status.TARGET_OFFLINE, 2, "TARGET_OFFLINE", null);
      } else {
        MutableParty p = state.byMember.get(inviter.characterId());
        if (p == null) {
          error = new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
        } else {
          reconcile = reconcileLeaderIfOfflineLocked(p);
          error = requireLeaderLocked(p, inviter.characterId());
          long nowNs = state.nowNs();
          if (error == null) {
            timedOutWaiting = reconcileEnterWaitingTimeoutLocked(state, p, nowNs);
            staleRun = reconcileActiveRunLocked(p, nowNs);
            error = validateInviteTargetLocked(p, target, nowNs);
          }
          if (error == null) {
            MutableMember inviterMember = p.members.get(inviter.characterId());
            if (inviterProfile != null) {
              inviterMember.applyProfile(inviterProfile, inviter.currentStage());
            }
            inviterSnap = inviterMember.snapshot();
            state.pendingInvites.put(
                PartyState.inviteKey(target),
                new InviteRecord(p.serial, inviter.characterId(), inviterSnap.name(), targetName, nowNs));
            snap = p.snapshot();
          } else {
            snap = p.snapshot();
            MutableMember im = p.members.get(inviter.characterId());
            inviterSnap = im == null ? null : im.snapshot();
          }
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    state.dungeonSync.notifyRunTermination(staleRun);
    broadcastWaitingTimeout(timedOutWaiting);
    if (error != null) {
      emitInviteFailure(inviter, inviteeName, snap, inviterSnap, error.code());
      return error;
    }
    Packet pkt = PartyModels.encodeInvite(snap, inviterSnap, targetName, 0);
    state.sink.accept(inviter, pkt);
    state.sink.accept(target, pkt);
    return new ActionResult(Status.OK, 0, "INVITED", snap);
  }

  private ActionResult validateInviteTargetLocked(MutableParty p, Session target, long nowNs) {
    if (state.dungeonSync.hasActiveRun(p.serial)) {
      return new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
    }
    if (p.members.size() >= p.maxMemberCount) {
      return new ActionResult(Status.PARTY_FULL, 4, "PARTY_FULL", p.snapshot());
    }
    if (state.byMember.containsKey(target.characterId())) {
      return new ActionResult(Status.ALREADY_IN_PARTY, 5, "TARGET_IN_PARTY", p.snapshot());
    }
    String targetKey = PartyState.inviteKey(target);
    state.pruneExpiredPendingLocked(nowNs);
    InviteRecord existing = state.pendingInvites.get(targetKey);
    if (existing != null) {
      if (state.isInviteActiveLocked(existing, nowNs)) {
        return new ActionResult(Status.INVALID_STATE, 9, "INVITE_PENDING", p.snapshot());
      }
      state.pendingInvites.remove(targetKey);
    }
    return null;
  }

  private void emitInviteFailure(
      Session inviter, String inviteeName, PartySnapshot snap, MemberSnapshot inviterSnap, int code) {
    MemberSnapshot senderSnap =
        inviterSnap != null ? inviterSnap : state.memberFromSession(inviter).snapshot();
    PartySnapshot partySnap = snap != null ? snap : new PartySnapshot(
        0, "", "", "", 0, "", 0, PartyModels.MAX_PARTY_SIZE, false, false,
        LootRule.FREE_FOR_ALL, senderSnap.characterId(), senderSnap.name(), false, 0, List.of());
    String safeInvitee = inviteeName == null ? "" : inviteeName;
    state.sink.accept(inviter, PartyModels.encodeInvite(partySnap, senderSnap, safeInvitee, code));
  }

  public ActionResult respondInvite(Session invitee, int result) {
    String key = PartyState.inviteKey(invitee);
    MemberProfile inviteeProfile = result == 0 ? state.resolveProfile(invitee) : null;
    InviteRecord inv;
    PartySnapshot snap = null;
    MemberSnapshot added = null;
    ActionResult failure = null;
    PartySnapshot timedOutWaiting = null;
    PartyDungeonSync.RunTermination staleRun = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    synchronized (state) {
      inv = state.pendingInvites.remove(key);
      if (inv != null) {
        long nowNs = state.nowNs();
        if (result != 0) {
          MutableParty p = state.parties.get(inv.partySerial());
          reconcile = state.purgeExpiredDisconnectedLocked(p, state.nowMs());
          MutableParty after = state.parties.get(inv.partySerial());
          snap = after == null ? null : after.snapshot();
        } else if (PartyState.isExpired(inv.createdAtNs(), nowNs, PartyModels.INVITE_TTL_NS)) {
          failure = new ActionResult(Status.NO_PENDING_INVITE, 1, "INVITE_EXPIRED", null);
        } else {
          MutableParty p = state.parties.get(inv.partySerial());
          reconcile = reconcileLeaderIfOfflineLocked(p);
          failure = state.validateInviteAcceptLocked(inv, invitee.characterId(), nowNs);
          if (failure == null) {
            p = state.parties.get(inv.partySerial());
            timedOutWaiting = reconcileEnterWaitingTimeoutLocked(state, p, nowNs);
            staleRun = reconcileActiveRunLocked(p, nowNs);
            if (state.dungeonSync.hasActiveRun(p.serial)) {
              failure = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
            } else if (p.enterWaiting) {
              failure = new ActionResult(Status.INVALID_STATE, 9, "ENTER_WAITING", p.snapshot());
            }
          }
          if (failure == null) {
            p = state.parties.get(inv.partySerial());
            MutableMember m = state.memberFromProfile(invitee, inviteeProfile);
            p.members.put(m.charId, m);
            state.byMember.put(m.charId, p);
            state.clearPendingJoinsForChar(m.charId);
            state.bridgeJoinRoom(p, m.charId);
            added = m.snapshot();
            snap = p.snapshot();
          }
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    state.dungeonSync.notifyRunTermination(staleRun);
    broadcastWaitingTimeout(timedOutWaiting);
    if (inv == null) {
      state.sink.accept(
          invitee, PartyModels.encodeAccept(1, "", state.displayName(invitee)));
      return new ActionResult(Status.NO_PENDING_INVITE, 1, "NO_PENDING_INVITE", null);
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
    PartySnapshot before = null;
    PartySnapshot after = null;
    EnterCompletion completed = null;
    MutableMember removed = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    PartySnapshot timedOutWaiting = null;
    PartyDungeonSync.RunTermination runTermination = null;
    ActionResult error = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      reconcile = reconcileLeaderIfOfflineLocked(p);
      error = requireLeaderLocked(p, leader.characterId());
      if (error == null) {
        timedOutWaiting = reconcileEnterWaitingTimeoutLocked(state, p, state.nowNs());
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
          completed = tryCompleteEnterWaitingLocked(p, Map.of());
          after = completed != null && completed.party() != null ? completed.party() : p.snapshot();
          if (completed == null || !completed.launched()) {
            state.dungeonSync.syncPartyState(p.serial, after);
            runTermination = state.dungeonSync.reconcileRunIfStaleLocked(p.serial, state.nowNs(), 0L);
          }
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    state.dungeonSync.notifyRunTermination(runTermination);
    broadcastWaitingTimeout(timedOutWaiting);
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
    PartySnapshot before = null;
    PartySnapshot after = null;
    PartySnapshot graceSnap = null;
    EnterCompletion completed = null;
    MutableMember removed = null;
    List<MemberSnapshot> pruned = List.of();
    LeaderReconcile expired = LeaderReconcile.NONE;
    PartySnapshot timedOutWaiting = null;
    String nextLeader = "";
    boolean leaderChanged = false;
    boolean reconnected = false;
    PartyDungeonSync.RunTermination runTermination = null;
    int charId = member.characterId();
    synchronized (state) {
      if (disconnectGuard) {
        Session replacement = state.findOtherActiveSessionForChar(member, charId);
        if (replacement != null) {
          runTermination = refreshReconnectedMemberLocked(charId, replacement);
          reconnected = true;
        } else {
          state.clearPendingInvitesForChar(charId);
          state.clearPendingJoinsForChar(charId);
        }
      }
      if (!reconnected) {
        MutableParty p = state.byMember.get(charId);
        if (p == null) {
          return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
        }
        expired = state.purgeExpiredDisconnectedLocked(p, state.nowMs());
        if (!p.members.containsKey(charId)) {
          before = null;
        } else if (disconnectGuard && state.dungeonSync.hasActiveRun(p.serial)) {
          before = null;
          ActiveRunDisconnectOutcome outcome = handleActiveRunDisconnectLocked(p, charId);
          graceSnap = outcome.graceSnap();
          runTermination = outcome.runTermination();
        } else {
          timedOutWaiting = reconcileEnterWaitingTimeoutLocked(state, p, state.nowNs());
          state.byMember.remove(charId, p);
          p.disconnectedMembers.remove(charId);
          state.dungeonSync.removeDisconnectedMember(p.serial, charId);
          before = p.snapshot();
          removed = p.members.remove(charId);
          state.bridgeLeaveRoom(charId);
          if (p.leaderCharId == charId || state.findSessionByCharId(p.leaderCharId) == null) {
            pruned = state.pruneInactiveMembers(p, -1);
          }
          boolean allDisconnected = !p.members.isEmpty()
              && p.members.keySet().stream().allMatch(p.disconnectedMembers::containsKey);
          if (p.members.isEmpty() || allDisconnected) {
            for (MutableMember rem : p.members.values()) {
              state.byMember.remove(rem.charId, p);
              state.bridgeLeaveRoom(rem.charId);
            }
            p.members.clear();
            p.disconnectedMembers.clear();
            state.parties.remove(p.serial);
            state.clearPendingForParty(p.serial);
            runTermination = state.dungeonSync.abortRunLocked(
                p.serial, allDisconnected ? "ALL_MEMBERS_DISCONNECTED" : "PARTY_EMPTY");
          } else {
            if (p.leaderCharId == charId || !p.members.containsKey(p.leaderCharId)) {
              int oldLeaderCharId = p.leaderCharId;
              p.leaderCharId = state.pickNextLeaderLocked(p);
              leaderChanged = true;
              state.clearPendingInvitesByInviter(p.serial, oldLeaderCharId);
            }
            completed = tryCompleteEnterWaitingLocked(p, Map.of());
            after = completed != null && completed.party() != null ? completed.party() : p.snapshot();
            nextLeader = after.leaderName();
            if (completed == null || !completed.launched()) {
              state.dungeonSync.syncPartyState(p.serial, after);
              runTermination = state.dungeonSync.reconcileRunIfStaleLocked(p.serial, state.nowNs(), 0L);
            }
          }
        }
      }
    }
    state.broadcastLeaderReconcile(expired);
    state.dungeonSync.notifyRunTermination(runTermination);
    broadcastWaitingTimeout(timedOutWaiting);
    if (reconnected) {
      return new ActionResult(Status.OK, 0, "RECONNECTED", null);
    }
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

  private ActiveRunDisconnectOutcome handleActiveRunDisconnectLocked(MutableParty p, int charId) {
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
      PartyDungeonSync.RunTermination aborted =
          state.dungeonSync.abortRunLocked(p.serial, "ALL_MEMBERS_DISCONNECTED");
      return new ActiveRunDisconnectOutcome(null, aborted);
    }
    return new ActiveRunDisconnectOutcome(p.snapshot(), null);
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
    PartyDungeonSync.RunTermination runTermination = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(charId);
      if (p == null) {
        return new RejoinResult(Status.PARTY_NOT_FOUND, "NO_ACTIVE_RUN_SLOT", null, null, null);
      }
      long nowMs = state.nowMs();
      expired = state.purgeExpiredDisconnectedLocked(p, nowMs, charId);
      Long deadline = p.disconnectedMembers.get(charId);
      boolean runActive = state.dungeonSync.hasActiveRun(p.serial);
      if (!state.parties.containsKey(p.serial)
          || !p.members.containsKey(charId)
          || deadline == null
          || !runActive
          || nowMs >= deadline) {
        if (deadline != null && (!runActive || nowMs >= deadline)) {
          p.disconnectedMembers.remove(charId);
          state.dungeonSync.removeDisconnectedMember(p.serial, charId);
        }
        partySnap = null;
      } else {
        runTermination = convergeReconnectedMemberLocked(p, charId, session, false);
        partySnap = p.snapshot();
        runSnap = state.dungeonSync.snapshot(p.serial);
        mazeSnap = state.dungeonSync.getMazeRunSnapshot(p.serial);
      }
    }
    state.broadcastLeaderReconcile(expired);
    state.dungeonSync.notifyRunTermination(runTermination);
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
    PartySnapshot timedOutWaiting;
    EnterCompletion completed;
    synchronized (state) {
      MutableParty p = state.byMember.get(member.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      timedOutWaiting = reconcileEnterWaitingTimeoutLocked(state, p, state.nowNs());
      MutableMember m = p.members.get(member.characterId());
      m.syncFromSession(member);
      if (ready && p.enterWaiting && !isMemberStageEligibleLocked(p, member)) {
        return new ActionResult(Status.INVALID_STATE, 9, "STAGE_MISMATCH", p.snapshot());
      }
      m.ready = ready;
      state.bridgeReadyRoom(m.charId, ready);
      completed = ready ? tryCompleteEnterWaitingLocked(p, Map.of()) : null;
      snap = completed != null && completed.party() != null ? completed.party() : p.snapshot();
    }
    broadcastWaitingTimeout(timedOutWaiting);
    state.broadcast(snap, PartyModels.encodeReadyState(member.playerSerial(), ready), -1);
    finishEnterWaiting(completed);
    return new ActionResult(Status.OK, 0, "READY_UPDATED", snap);
  }

  private record MazeSample(int partySerial, String stageId, List<Session> memberSessions) {}

  private record StartEnterOutcome(
      PartySnapshot snap,
      List<MemberSnapshot> pruned,
      EnterCompletion completed,
      ActionResult error,
      boolean mazeRejected,
      int partySerial) {}

  public ActionResult startEnterWaiting(Session leader, int parallelMazeStep) {
    MazeSample mazeSample = null;
    StartEnterOutcome outcome = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    PartySnapshot timedOutWaiting = null;
    PartyDungeonSync.RunTermination staleRun = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      reconcile = reconcileLeaderIfOfflineLocked(p);
      ActionResult leaderError = requireLeaderLocked(p, leader.characterId());
      if (leaderError != null) {
        outcome = new StartEnterOutcome(null, List.of(), null, leaderError, false, p.serial);
      } else {
        long nowNs = state.nowNs();
        timedOutWaiting = reconcileEnterWaitingTimeoutLocked(state, p, nowNs);
        staleRun = reconcileActiveRunLocked(p, nowNs);
        if (state.dungeonSync.hasActiveRun(p.serial)) {
          ActionResult runErr = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
          outcome = new StartEnterOutcome(null, List.of(), null, runErr, false, p.serial);
        } else if (requiresLockFreeMazeEligibility(p, parallelMazeStep)) {
          mazeSample = new MazeSample(p.serial, p.stageId, collectMemberSessionsLocked(p));
        } else {
          outcome = commitStartEnterWaitingLocked(p, leader, parallelMazeStep, nowNs, Map.of());
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    state.dungeonSync.notifyRunTermination(staleRun);
    broadcastWaitingTimeout(timedOutWaiting);
    if (mazeSample != null) {
      outcome = completeMazeStartEnterWaiting(leader, parallelMazeStep, mazeSample);
    }
    return finishStartEnterWaiting(leader, parallelMazeStep, outcome);
  }

  private boolean requiresLockFreeMazeEligibility(MutableParty p, int parallelMazeStep) {
    return parallelMazeStep >= 0
        && memberEligibility != null
        && state.maze != null
        && state.maze.id().equals(p.stageId);
  }

  private StartEnterOutcome completeMazeStartEnterWaiting(
      Session leader, int parallelMazeStep, MazeSample initialSample) {
    Map<Integer, MemberMazeEligibility> precomputed = new LinkedHashMap<>();
    Set<Integer> evaluatedCharIds = new LinkedHashSet<>();
    evaluateEligibilityUnlocked(initialSample.memberSessions(), precomputed, evaluatedCharIds);

    for (int attempt = 0; attempt < 2; attempt++) {
      LeaderReconcile reconcile = LeaderReconcile.NONE;
      PartySnapshot timedOutWaiting = null;
      PartyDungeonSync.RunTermination staleRun = null;
      List<Session> missingSessions = List.of();
      StartEnterOutcome outcome = null;
      synchronized (state) {
        MutableParty p = state.byMember.get(leader.characterId());
        if (p == null) {
          outcome = new StartEnterOutcome(
              null, List.of(), null, new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null), false, 0);
        } else {
          reconcile = reconcileLeaderIfOfflineLocked(p);
          ActionResult leaderError = requireLeaderLocked(p, leader.characterId());
          if (leaderError != null) {
            outcome = new StartEnterOutcome(null, List.of(), null, leaderError, false, p.serial);
          } else {
            long nowNs = state.nowNs();
            timedOutWaiting = reconcileEnterWaitingTimeoutLocked(state, p, nowNs);
            staleRun = reconcileActiveRunLocked(p, nowNs);
            if (p.serial != initialSample.partySerial()
                || !Objects.equals(p.stageId, initialSample.stageId())) {
              ActionResult changed =
                  new ActionResult(Status.INVALID_STATE, 9, "PARTY_STATE_CHANGED", p.snapshot());
              outcome = new StartEnterOutcome(null, List.of(), null, changed, false, p.serial);
            } else if (state.dungeonSync.hasActiveRun(p.serial)) {
              ActionResult runErr =
                  new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
              outcome = new StartEnterOutcome(null, List.of(), null, runErr, false, p.serial);
            } else {
              missingSessions = collectMissingOnlineSessionsLocked(p, evaluatedCharIds);
              if (missingSessions.isEmpty()) {
                outcome = commitStartEnterWaitingLocked(p, leader, parallelMazeStep, nowNs, precomputed);
              } else if (attempt > 0) {
                ActionResult changed =
                    new ActionResult(Status.INVALID_STATE, 9, "PARTY_STATE_CHANGED", p.snapshot());
                outcome = new StartEnterOutcome(null, List.of(), null, changed, false, p.serial);
              }
            }
          }
        }
      }
      state.broadcastLeaderReconcile(reconcile);
      state.dungeonSync.notifyRunTermination(staleRun);
      broadcastWaitingTimeout(timedOutWaiting);
      if (outcome != null) {
        return outcome;
      }
      evaluateEligibilityUnlocked(missingSessions, precomputed, evaluatedCharIds);
    }
    return new StartEnterOutcome(
        null, List.of(), null, new ActionResult(Status.INVALID_STATE, 9, "PARTY_STATE_CHANGED", null), false,
        initialSample.partySerial());
  }

  private void evaluateEligibilityUnlocked(
      List<Session> sessions,
      Map<Integer, MemberMazeEligibility> precomputed,
      Set<Integer> evaluatedCharIds) {
    if (sessions == null || sessions.isEmpty() || memberEligibility == null) {
      return;
    }
    for (Session session : sessions) {
      if (session == null || !evaluatedCharIds.add(session.characterId())) {
        continue;
      }
      MemberMazeEligibility elig = memberEligibility.apply(session);
      if (elig != null) {
        precomputed.put(session.characterId(), elig);
      }
    }
  }

  private List<Session> collectMissingOnlineSessionsLocked(
      MutableParty p, Set<Integer> evaluatedCharIds) {
    List<Session> missing = new ArrayList<>();
    for (int memberCharId : p.members.keySet()) {
      if (evaluatedCharIds.contains(memberCharId)) {
        continue;
      }
      Session s = state.findSessionByCharId(memberCharId);
      if (s != null) {
        missing.add(s);
      }
    }
    return missing;
  }

  private StartEnterOutcome commitStartEnterWaitingLocked(
      MutableParty p,
      Session leader,
      int parallelMazeStep,
      long nowNs,
      Map<Integer, MemberMazeEligibility> precomputed) {
    ActionResult mazeError = validateMazeEntryLocked(p, parallelMazeStep, precomputed);
    if (mazeError == null) {
      mazeError = validateAllMembersEntryPrereqsLocked(p, parallelMazeStep);
    }
    if (mazeError != null) {
      return new StartEnterOutcome(null, List.of(), null, mazeError, true, p.serial);
    }
    List<MemberSnapshot> pruned = state.pruneInactiveMembers(p, leader.characterId());
    if (!validateAllMembersForEnterLocked(p)) {
      ActionResult stageErr = new ActionResult(Status.INVALID_STATE, 9, "STAGE_MISMATCH", p.snapshot());
      return new StartEnterOutcome(null, List.of(), null, stageErr, false, p.serial);
    }
    p.enterWaiting = true;
    p.enterWaitingStartedAtNs = nowNs;
    p.parallelMazeStep = parallelMazeStep;
    // The immediate launch is in the same lock transaction as the authoritative eligibility check.
    EnterCompletion completed = tryCompleteEnterWaitingLocked(p, precomputed);
    PartySnapshot snap = completed != null && completed.party() != null ? completed.party() : p.snapshot();
    return new StartEnterOutcome(snap, pruned, completed, null, false, p.serial);
  }

  private ActionResult finishStartEnterWaiting(
      Session leader, int parallelMazeStep, StartEnterOutcome outcome) {
    if (outcome.error() != null) {
      if (outcome.mazeRejected()) {
        log.info(
            "[party-maze] entry denied partySerial={} leaderCharId={} step={} reason={}",
            outcome.partySerial(),
            leader.characterId(),
            parallelMazeStep,
            outcome.error().message());
        state.sink.accept(leader, PartyModels.encodeCancelWaiting());
      }
      return outcome.error();
    }
    PartySnapshot snap = outcome.snap();
    for (MemberSnapshot removed : outcome.pruned()) {
      state.broadcast(snap, PartyModels.encodeLeave(removed.name(), removed.actorSerial(),
          snap.leaderName(), false), -1);
    }
    state.broadcast(snap, PartyModels.encodeStepU32(PartyModels.OP_S2C_START_ENTER_WAITING,
        parallelMazeStep), -1);
    EnterCompletion completed = outcome.completed();
    if (completed != null) {
      finishEnterWaiting(completed);
      if (completed.launched()) {
        return new ActionResult(Status.OK, 0, "STARTED", completed.party());
      }
    }
    return new ActionResult(Status.NOT_READY, 7, "WAITING", snap);
  }

  private ActionResult validateMazeEntryLocked(
      MutableParty p, int parallelMazeStep, Map<Integer, MemberMazeEligibility> precomputed) {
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
        return new ActionResult(
            Status.INVALID_STATE, 9, "MAZE_MEMBER_OFFLINE:" + m.name, p.snapshot());
      }
      MemberMazeEligibility elig = resolveMemberEligibility(m, precomputed);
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

  private ActionResult validateAllMembersEntryPrereqsLocked(MutableParty p, int parallelMazeStep) {
    if (memberEntryValidator == null) {
      return null;
    }
    for (MutableMember m : p.members.values()) {
      Session memberSession = state.findSessionByCharId(m.charId);
      if (memberSession == null) {
        return new ActionResult(
            Status.INVALID_STATE, 9, "ENTRY_PREREQ_DENIED:" + m.name + ":MEMBER_OFFLINE", p.snapshot());
      }
      EntryPrereqResult check =
          memberEntryValidator.validate(memberSession, p.stageId, p.stageHash, p.difficulty, parallelMazeStep);
      if (check == null || !check.allowed()) {
        String reason = check == null ? "ENTRY_PREREQ_FAILED" : check.reason();
        return new ActionResult(
            Status.INVALID_STATE, 9, "ENTRY_PREREQ_DENIED:" + m.name + ":" + reason, p.snapshot());
      }
    }
    return null;
  }

  private MemberMazeEligibility resolveMemberEligibility(
      MutableMember member, Map<Integer, MemberMazeEligibility> precomputed) {
    MemberMazeEligibility provided = precomputed == null ? null : precomputed.get(member.charId);
    if (provided != null) {
      return provided;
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

  private PartyDungeonSync.RunTermination reconcileActiveRunLocked(MutableParty p, long nowNs) {
    return reconcileActiveRunLocked(state, p, nowNs);
  }

  static PartyDungeonSync.SessionActivityDigest captureActivityDigest(Session session) {
    Set<String> cleared = session.clearedSectors();
    int clearedCount = cleared == null ? 0 : cleared.size();
    return new PartyDungeonSync.SessionActivityDigest(
        session.receivedFrames(), session.combatHits(), session.combatSector(), clearedCount);
  }

  static PartyDungeonSync.RunTermination reconcileActiveRunLocked(
      PartyState state, MutableParty p, long nowNs) {
    if (p == null || !state.dungeonSync.hasActiveRun(p.serial)) {
      return null;
    }
    String launchVillage = state.dungeonSync.launchVillage(p.serial);
    int onlineCount = 0;
    int offlineGraceCount = 0;
    boolean anyInDungeon = false;
    boolean anyHasRunId = false;
    boolean anyActivityProgressed = false;
    for (MutableMember m : p.members.values()) {
      Session session = state.findSessionByCharId(m.charId);
      if (session == null) {
        if (p.disconnectedMembers.containsKey(m.charId)) {
          offlineGraceCount++;
        }
        continue;
      }
      onlineCount++;
      boolean inDungeon = isMemberSessionInDungeon(session, launchVillage);
      if (hasActiveDungeonRun(session)) {
        anyHasRunId = true;
      }
      if (inDungeon) {
        anyInDungeon = true;
        if (state.dungeonSync.observeMemberActivity(
            p.serial, m.charId, captureActivityDigest(session), nowNs)) {
          anyActivityProgressed = true;
        }
      }
    }
    int activeMembers = onlineCount + offlineGraceCount;
    return state.dungeonSync.reconcileActiveRun(
        p.serial,
        activeMembers,
        anyInDungeon,
        anyHasRunId,
        anyActivityProgressed,
        nowNs,
        PartyModels.RUN_MAX_IDLE_TTL_NS);
  }

  private static boolean isMemberSessionInDungeon(Session session, String launchVillage) {
    if (hasActiveDungeonRun(session)) {
      return true;
    }
    return !session.villageEntry() && leftOriginVillage(session.currentStage(), launchVillage);
  }

  private static boolean leftOriginVillage(String currentStage, String launchVillage) {
    return currentStage != null
        && !currentStage.isBlank()
        && (launchVillage.isEmpty() || !currentStage.equals(launchVillage));
  }

  static ActionResult requireLeaderLocked(MutableParty p, int actorCharId) {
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
    long nowMs = state.nowMs();
    LeaderReconcile expired = state.purgeExpiredDisconnectedLocked(p, nowMs);
    if (p.members.isEmpty() || state.findSessionByCharId(p.leaderCharId) != null) {
      return expired;
    }
    if (state.dungeonSync.hasActiveRun(p.serial) && p.disconnectedMembers.containsKey(p.leaderCharId)) {
      return reconcileGraceLeaderLocked(state, p, nowMs, expired);
    }
    List<MemberSnapshot> pruned = state.pruneInactiveMembers(p, -1);
    boolean allDisconnected = !p.members.isEmpty()
        && p.members.keySet().stream().allMatch(p.disconnectedMembers::containsKey);
    if (p.members.isEmpty() || allDisconnected) {
      for (MutableMember rem : p.members.values()) {
        state.byMember.remove(rem.charId, p);
        state.bridgeLeaveRoom(rem.charId);
      }
      p.members.clear();
      p.disconnectedMembers.clear();
      state.parties.remove(p.serial);
      state.clearPendingForParty(p.serial);
      var aborted = state.dungeonSync.abortRunLocked(
          p.serial, allDisconnected ? "ALL_MEMBERS_DISCONNECTED" : "PARTY_EMPTY");
      return PartyState.mergeReconcile(expired, new LeaderReconcile(null, pruned, false, aborted));
    }
    int oldLeaderId = p.leaderCharId;
    int nextLeaderId = state.pickNextLeaderLocked(p);
    boolean leaderChanged = nextLeaderId != oldLeaderId;
    if (pruned.isEmpty() && !leaderChanged) {
      return expired;
    }
    p.leaderCharId = nextLeaderId;
    if (leaderChanged) {
      state.clearPendingInvitesByInviter(p.serial, oldLeaderId);
    }
    PartySnapshot reconciledSnap = p.snapshot();
    state.dungeonSync.syncPartyState(p.serial, reconciledSnap);
    return PartyState.mergeReconcile(
        expired, new LeaderReconcile(reconciledSnap, pruned, leaderChanged, null));
  }

  private static LeaderReconcile reconcileGraceLeaderLocked(
      PartyState state, MutableParty p, long nowMs, LeaderReconcile expired) {
    long deadlineMs = p.disconnectedMembers.get(p.leaderCharId);
    long disconnectedAtMs = deadlineMs - state.disconnectGraceMs;
    long effectiveThresholdMs = Math.min(state.offlineLeaderHandoverMs, state.disconnectGraceMs);
    if (nowMs - disconnectedAtMs < effectiveThresholdMs) {
      return expired;
    }
    int nextLeaderId = state.pickNextLeaderLocked(p);
    if (nextLeaderId == p.leaderCharId || state.findSessionByCharId(nextLeaderId) == null) {
      return expired;
    }
    int oldLeaderId = p.leaderCharId;
    p.leaderCharId = nextLeaderId;
    state.clearPendingInvitesByInviter(p.serial, oldLeaderId);
    PartySnapshot reconciledSnap = p.snapshot();
    state.dungeonSync.syncPartyState(p.serial, reconciledSnap);
    return PartyState.mergeReconcile(
        expired, new LeaderReconcile(reconciledSnap, List.of(), true, null));
  }

  static PartySnapshot reconcileEnterWaitingTimeoutLocked(
      PartyState state, MutableParty p, long nowNs) {
    if (p == null || !p.enterWaiting) {
      return null;
    }
    if (!PartyState.isExpired(p.enterWaitingStartedAtNs, nowNs, PartyModels.ENTER_WAITING_TTL_NS)) {
      return null;
    }
    p.enterWaiting = false;
    p.enterWaitingStartedAtNs = 0L;
    for (MutableMember m : p.members.values()) {
      m.ready = false;
      state.bridgeReadyRoom(m.charId, false);
    }
    return p.snapshot();
  }

  private void broadcastWaitingTimeout(PartySnapshot timedOut) {
    if (timedOut != null) {
      state.broadcast(timedOut, PartyModels.encodeCancelWaiting(), -1);
    }
  }

  public int tickMaintenance() {
    List<PartySnapshot> timedOutParties = new ArrayList<>();
    List<LeaderReconcile> reconciles = new ArrayList<>();
    List<PartyDungeonSync.RunTermination> terminatedRuns = new ArrayList<>();
    List<MazeAdvanceTask> mazeAdvances = new ArrayList<>();
    List<MazeSettleTask> mazeSettlements = new ArrayList<>();
    long nowNs;
    synchronized (state) {
      nowNs = state.nowNs();
      long nowMs = state.nowMs();
      for (MutableParty p : new ArrayList<>(state.parties.values())) {
        LeaderReconcile expired = state.purgeExpiredDisconnectedLocked(p, nowMs);
        LeaderReconcile leaderRec = LeaderReconcile.NONE;
        if (state.parties.get(p.serial) == p && !p.members.isEmpty()) {
          leaderRec = reconcileLeaderIfOfflineLocked(state, p);
        }
        LeaderReconcile merged = PartyState.mergeReconcile(expired, leaderRec);
        if (merged.hasChanges()) {
          reconciles.add(merged);
        }
        if (state.parties.get(p.serial) == p && !p.members.isEmpty()) {
          PartySnapshot timedOut = reconcileEnterWaitingTimeoutLocked(state, p, nowNs);
          if (timedOut != null) {
            timedOutParties.add(timedOut);
          }
        }
        collectActiveRunMaintenanceLocked(
            p, nowNs, nowMs, terminatedRuns, mazeAdvances, mazeSettlements);
      }
    }
    for (LeaderReconcile reconcile : reconciles) {
      state.broadcastLeaderReconcile(reconcile);
    }
    for (PartySnapshot snap : timedOutParties) {
      state.broadcast(snap, PartyModels.encodeCancelWaiting(), -1);
    }
    for (MazeAdvanceTask adv : mazeAdvances) {
      state.dungeonSync.advanceMazeStage(adv.partySerial(), adv.nextSector(), 0, adv.nowMs());
    }
    int settledCount = 0;
    for (MazeSettleTask settle : mazeSettlements) {
      if (state.dungeonSync.settleMazeRun(settle.partySerial(), settle.cleared(), settle.nowMs())
          != null) {
        settledCount++;
      }
    }
    for (PartyDungeonSync.RunTermination termination : terminatedRuns) {
      state.dungeonSync.notifyRunTermination(termination);
    }
    List<PartyDungeonSync.RunSnapshot> closedRuns =
        state.dungeonSync.reconcileStaleRuns(nowNs, PartyModels.RUN_MAX_IDLE_TTL_NS);
    return reconciles.size() + timedOutParties.size() + terminatedRuns.size() + settledCount + closedRuns.size();
  }

  private void collectActiveRunMaintenanceLocked(
      MutableParty p,
      long nowNs,
      long nowMs,
      List<PartyDungeonSync.RunTermination> terminatedRuns,
      List<MazeAdvanceTask> mazeAdvances,
      List<MazeSettleTask> mazeSettlements) {
    if (!state.dungeonSync.hasActiveRun(p.serial)) {
      return;
    }
    if (state.dungeonSync.isActiveMazeRun(p.serial)) {
      if (observeMazeRunLocked(p, nowMs, mazeAdvances, mazeSettlements)) {
        return;
      }
    }
    PartyDungeonSync.RunTermination termination = reconcileActiveRunLocked(state, p, nowNs);
    if (termination != null) {
      terminatedRuns.add(termination);
    }
  }

  private boolean observeMazeRunLocked(
      MutableParty p,
      long nowMs,
      List<MazeAdvanceTask> mazeAdvances,
      List<MazeSettleTask> mazeSettlements) {
    String launchVillage = state.dungeonSync.launchVillage(p.serial);
    String bossSectorId = state.dungeonSync.mazeBossSectorId(p.serial);
    PartyDungeonSync.MazeRunSnapshot mazeSnap = state.dungeonSync.getMazeRunSnapshot(p.serial);
    boolean anyInDungeon = false;
    boolean bossCleared = state.dungeonSync.isMazeBossClearedObserved(p.serial);
    String observedSector = null;
    for (MutableMember m : p.members.values()) {
      Session session = state.findSessionByCharId(m.charId);
      if (session == null) {
        continue;
      }
      Set<String> cleared = session.clearedSectors();
      if (bossSectorId != null && cleared != null && cleared.contains(bossSectorId)) {
        state.dungeonSync.markMazeBossClearedObserved(p.serial);
        bossCleared = true;
      }
      if (isMemberSessionInDungeon(session, launchVillage)) {
        anyInDungeon = true;
        String sector = session.combatSector();
        if (observedSector == null
            && sector != null
            && !sector.isBlank()
            && (mazeSnap == null || !sector.equals(mazeSnap.currentSectorId()))) {
          observedSector = sector;
        }
      }
    }
    if (anyInDungeon) {
      if (observedSector != null) {
        mazeAdvances.add(new MazeAdvanceTask(p.serial, observedSector, nowMs));
      }
      return false;
    }
    if (state.dungeonSync.isObservedInDungeon(p.serial)) {
      mazeSettlements.add(new MazeSettleTask(p.serial, bossCleared, nowMs));
      return true;
    }
    return false;
  }

  private PartyDungeonSync.RunTermination refreshReconnectedMemberLocked(
      int charId, Session replacement) {
    MutableParty p = state.byMember.get(charId);
    if (p == null) {
      return null;
    }
    return convergeReconnectedMemberLocked(p, charId, replacement, true);
  }

  private PartyDungeonSync.RunTermination convergeReconnectedMemberLocked(
      MutableParty p, int charId, Session session, boolean removeIfNotInActiveRun) {
    MutableMember m = p.members.get(charId);
    if (m != null) {
      m.syncFromSession(session);
      if (removeIfNotInActiveRun) {
        m.ready = false;
        m.inWarpGate = false;
        m.warpGateId = "";
        state.bridgeReadyRoom(charId, false);
      }
    }
    p.disconnectedMembers.remove(charId);
    state.dungeonSync.markMemberReconnected(p.serial, charId);
    if (!removeIfNotInActiveRun) {
      return null;
    }
    PartyDungeonSync.RunSnapshot activeRun = state.dungeonSync.snapshot(p.serial);
    if (activeRun != null && !activeRun.completed()
        && !isSessionInActiveRun(session, activeRun)) {
      return state.dungeonSync.removeMemberFromActiveRun(p.serial, charId);
    }
    return null;
  }

  private static boolean hasActiveDungeonRun(Session session) {
    String runId = session.dungeonRunId();
    return runId != null && !runId.isBlank();
  }

  private static boolean isSessionInActiveRun(Session session, PartyDungeonSync.RunSnapshot run) {
    if (session == null || run == null || !hasActiveDungeonRun(session)) {
      return false;
    }
    String stage = session.currentStage();
    return stage != null && !stage.isBlank() && stage.equals(run.stageId());
  }

  private boolean isMemberStageEligibleLocked(MutableParty p, Session member) {
    if (member == null || hasActiveDungeonRun(member)) {
      return false;
    }
    String memberStage = member.currentStage();
    if (memberStage == null || memberStage.isBlank()) {
      return false;
    }
    String expectedStage = resolveExpectedWarpStageLocked(p);
    return !expectedStage.isEmpty() && memberStage.equals(expectedStage);
  }

  private boolean validateAllMembersForEnterLocked(MutableParty p) {
    if (p.members.isEmpty()) {
      return false;
    }
    Session leaderSession = state.findSessionByCharId(p.leaderCharId);
    if (leaderSession == null || hasActiveDungeonRun(leaderSession)) {
      return false;
    }
    String expectedStage = leaderSession.currentStage();
    if (expectedStage == null || expectedStage.isBlank()) {
      return false;
    }
    for (MutableMember m : p.members.values()) {
      Session s = state.findSessionByCharId(m.charId);
      if (s == null || hasActiveDungeonRun(s)) {
        return false;
      }
      String stage = s.currentStage();
      if (stage == null || stage.isBlank() || !stage.equals(expectedStage)) {
        return false;
      }
      m.syncFromSession(s);
    }
    return true;
  }

  private void resetEnterWaitingLocked(MutableParty p) {
    p.enterWaiting = false;
    p.enterWaitingStartedAtNs = 0L;
    for (MutableMember m : p.members.values()) {
      m.ready = false;
      state.bridgeReadyRoom(m.charId, false);
    }
  }

  private EnterCompletion tryCompleteEnterWaitingLocked(
      MutableParty p, Map<Integer, MemberMazeEligibility> eligibility) {
    if (!p.enterWaiting || p.members.isEmpty()) {
      return null;
    }
    PartySnapshot timedOut = reconcileEnterWaitingTimeoutLocked(state, p, state.nowNs());
    if (timedOut != null) {
      return new EnterCompletion(timedOut, null, List.of(), false, true);
    }
    List<MemberSnapshot> pruned = state.pruneInactiveMembers(p, -1);
    if (p.members.isEmpty()) {
      state.parties.remove(p.serial);
      state.clearPendingForParty(p.serial);
      state.dungeonSync.endRun(p.serial);
      return null;
    }
    boolean leaderChanged = false;
    if (!p.members.containsKey(p.leaderCharId)) {
      int oldLeaderCharId = p.leaderCharId;
      p.leaderCharId = state.pickNextLeaderLocked(p);
      leaderChanged = true;
      state.clearPendingInvitesByInviter(p.serial, oldLeaderCharId);
    }
    if (!p.members.values().stream().allMatch(m -> m.ready)) {
      if (pruned.isEmpty() && !leaderChanged) {
        return null;
      }
      return new EnterCompletion(p.snapshot(), null, pruned, leaderChanged, false);
    }
    if (!validateAllMembersForEnterLocked(p)
        || validateMazeEntryLocked(p, p.parallelMazeStep, eligibility) != null
        || validateAllMembersEntryPrereqsLocked(p, p.parallelMazeStep) != null) {
      resetEnterWaitingLocked(p);
      return new EnterCompletion(p.snapshot(), null, pruned, leaderChanged, true);
    }
    PartySnapshot launchSnap = p.snapshot();
    PartyDungeonSync.RunSnapshot runSnap = state.dungeonSync.registerRunIfAbsent(
        launchSnap, launchSnap.stageId(), "S1", launchSnap.difficulty(), launchSnap.parallelMazeStep());
    if (runSnap == null) {
      if (pruned.isEmpty() && !leaderChanged) {
        return null;
      }
      return new EnterCompletion(p.snapshot(), null, pruned, leaderChanged, false);
    }
    for (MutableMember m : p.members.values()) {
      Session memberSession = state.findSessionByCharId(m.charId);
      if (memberSession != null) {
        state.dungeonSync.seedMemberActivity(
            p.serial, m.charId, captureActivityDigest(memberSession));
      }
    }
    state.bridgeLaunchRoom(p.leaderCharId);
    resetEnterWaitingLocked(p);
    return new EnterCompletion(p.snapshot(), runSnap, pruned, leaderChanged, false);
  }

  private void finishEnterWaiting(EnterCompletion completed) {
    if (completed == null) {
      return;
    }
    PartySnapshot snap = completed.party();
    if (snap != null) {
      for (MemberSnapshot removed : completed.pruned()) {
        state.broadcast(snap,
            PartyModels.encodeLeave(removed.name(), removed.actorSerial(), snap.leaderName(), false), -1);
      }
      if (completed.leaderChanged()) {
        state.broadcast(snap, PartyModels.encodeSetLeader(snap.leaderName()), -1);
      }
      if (completed.waitingCancelled()) {
        state.broadcast(snap, PartyModels.encodeCancelWaiting(), -1);
      }
    }
    if (completed.launched()) {
      state.dungeonSync.notifyRunStarted(completed.run());
      state.broadcast(snap,
          PartyModels.encodeStepU32(
              PartyModels.OP_S2C_COMPLETE_ENTER_WAITING, snap.parallelMazeStep()), -1);
    }
  }

  public ActionResult cancelEnterWaiting(Session actor) {
    PartySnapshot snap = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    ActionResult error = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(actor.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      reconcile = reconcileLeaderIfOfflineLocked(p);
      error = requireLeaderLocked(p, actor.characterId());
      if (error == null) {
        PartySnapshot timedOut = reconcileEnterWaitingTimeoutLocked(state, p, state.nowNs());
        if (timedOut != null) {
          snap = timedOut;
        } else if (!p.enterWaiting) {
          error = new ActionResult(Status.INVALID_STATE, 9, "NOT_WAITING", p.snapshot());
        } else {
          p.enterWaiting = false;
          p.enterWaitingStartedAtNs = 0L;
          for (MutableMember m : p.members.values()) {
            m.ready = false;
            state.bridgeReadyRoom(m.charId, false);
          }
          snap = p.snapshot();
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    if (error != null) {
      return error;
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
    if (!PartyModels.isValidPartyInfo(title, region, password, difficulty)) {
      state.emitBlock(leader, PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT, 9, "INVALID_PARTY_INFO");
      return new ActionResult(Status.INVALID_STATE, 9, "INVALID_PARTY_INFO", null);
    }
    PartySnapshot snap = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    PartySnapshot timedOutWaiting = null;
    PartyDungeonSync.RunTermination staleRun = null;
    ActionResult error = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null || partySerial <= 0 || p.serial != partySerial) {
        error = new ActionResult(Status.PARTY_NOT_FOUND, 1, "PARTY_NOT_FOUND", null);
      } else {
        reconcile = reconcileLeaderIfOfflineLocked(p);
        if (!p.members.containsKey(leader.characterId())) {
          error = new ActionResult(Status.PARTY_NOT_FOUND, 1, "PARTY_NOT_FOUND", null);
        } else if (p.leaderCharId != leader.characterId()) {
          error = new ActionResult(Status.LEADER_ONLY, 3, "LEADER_ONLY", p.snapshot());
        } else {
          long nowNs = state.nowNs();
          timedOutWaiting = reconcileEnterWaitingTimeoutLocked(state, p, nowNs);
          staleRun = reconcileActiveRunLocked(p, nowNs);
          String resolvedStageId = null;
          if (state.dungeonSync.hasActiveRun(p.serial)) {
            error = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
          } else if (p.enterWaiting) {
            error = new ActionResult(Status.INVALID_STATE, 9, "ENTER_WAITING", p.snapshot());
          } else if (stageHash != 0 && !state.stageHashToId.isEmpty()) {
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
    state.dungeonSync.notifyRunTermination(staleRun);
    broadcastWaitingTimeout(timedOutWaiting);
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

  public List<PartySnapshot> listParties(
      String region, int stageHash, boolean onlyUnlocked, String keyword, int difficulty,
      int pageIdx, int perPage) {
    return PartyDirectoryOps.listParties(
        state, region, stageHash, onlyUnlocked, keyword, difficulty, pageIdx, perPage);
  }

  int countParties(String region, int stageHash) {
    return PartyDirectoryOps.countParties(state, region, stageHash);
  }

  int countParties(
      String region, int stageHash, boolean onlyUnlocked, String keyword, int difficulty) {
    return PartyDirectoryOps.countParties(
        state, region, stageHash, onlyUnlocked, keyword, difficulty);
  }

  public List<MemberSnapshot> listPlayersForInvite(int requesterCharId) {
    return PartyDirectoryOps.listPlayersForInvite(state, requesterCharId);
  }

  public PartySnapshot getPartyInfo(int partySerial) {
    Map<Integer, MemberProfile> refreshed = null;
    if (state.hasProfileResolver()) {
      List<Session> memberSessions = collectMemberSessionsForParty(partySerial);
      if (memberSessions == null) {
        return null;
      }
      refreshed = resolveMemberProfiles(memberSessions);
    }
    PartySnapshot snap = null;
    LeaderReconcile expired = LeaderReconcile.NONE;
    synchronized (state) {
      MutableParty p = state.parties.get(partySerial);
      if (p != null) {
        expired = state.purgeExpiredDisconnectedLocked(p, state.nowMs());
        MutableParty after = state.parties.get(partySerial);
        if (after != null) {
          if (refreshed != null) {
            applyRefreshedProfilesLocked(after, refreshed);
          }
          snap = after.snapshot();
        }
      }
    }
    state.broadcastLeaderReconcile(expired);
    return snap;
  }

  public PartySnapshot getMyPartyInfo(int charId) {
    Map<Integer, MemberProfile> refreshed = null;
    if (state.hasProfileResolver()) {
      List<Session> memberSessions = collectMemberSessionsForChar(charId);
      if (memberSessions == null) {
        return null;
      }
      refreshed = resolveMemberProfiles(memberSessions);
    }
    PartySnapshot snap = null;
    LeaderReconcile expired = LeaderReconcile.NONE;
    synchronized (state) {
      MutableParty p = state.byMember.get(charId);
      if (p != null) {
        expired = state.purgeExpiredDisconnectedLocked(p, state.nowMs());
        MutableParty after = state.byMember.get(charId);
        if (after != null) {
          if (refreshed != null) {
            applyRefreshedProfilesLocked(after, refreshed);
          }
          snap = after.snapshot();
        }
      }
    }
    state.broadcastLeaderReconcile(expired);
    return snap;
  }

  private List<Session> collectMemberSessionsForParty(int partySerial) {
    synchronized (state) {
      return collectMemberSessionsLocked(state.parties.get(partySerial));
    }
  }

  private List<Session> collectMemberSessionsForChar(int charId) {
    synchronized (state) {
      return collectMemberSessionsLocked(state.byMember.get(charId));
    }
  }

  private List<Session> collectMemberSessionsLocked(MutableParty p) {
    if (p == null) {
      return null;
    }
    List<Session> list = new ArrayList<>(p.members.size());
    for (int memberCharId : p.members.keySet()) {
      Session s = state.findSessionByCharId(memberCharId);
      if (s != null) {
        list.add(s);
      }
    }
    return list;
  }

  private Map<Integer, MemberProfile> resolveMemberProfiles(List<Session> memberSessions) {
    Map<Integer, MemberProfile> map = new LinkedHashMap<>(memberSessions.size());
    for (Session s : memberSessions) {
      MemberProfile profile = state.resolveProfile(s);
      if (profile != null) {
        map.put(s.characterId(), profile);
      }
    }
    return map;
  }

  private void applyRefreshedProfilesLocked(MutableParty p, Map<Integer, MemberProfile> refreshed) {
    for (Map.Entry<Integer, MemberProfile> entry : refreshed.entrySet()) {
      MutableMember m = p.members.get(entry.getKey());
      if (m != null) {
        Session s = state.findSessionByCharId(entry.getKey());
        String village = s == null ? null : s.currentStage();
        m.applyProfile(entry.getValue(), village);
      }
    }
  }

  public ActionResult setLootRule(Session leader, LootRule rule) {
    if (leader == null) {
      return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
    }
    return PartyDirectoryOps.setLootRule(state, leader, rule);
  }

  public ActionResult updateLootRule(Session leader, LootRule rule) {
    return setLootRule(leader, rule);
  }

  public ActionResult disbandParty(Session leader) {
    PartySnapshot before = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    ActionResult error = null;
    PartyDungeonSync.RunTermination abortedRun = null;
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null) {
        return new ActionResult(Status.NOT_IN_PARTY, 1, "NOT_IN_PARTY", null);
      }
      reconcile = reconcileLeaderIfOfflineLocked(p);
      error = requireLeaderLocked(p, leader.characterId());
      if (error == null) {
        before = p.snapshot();
        for (MutableMember m : p.members.values()) {
          state.byMember.remove(m.charId, p);
          state.bridgeLeaveRoom(m.charId);
        }
        state.parties.remove(p.serial);
        state.clearPendingForParty(p.serial);
        abortedRun = state.dungeonSync.abortRunLocked(p.serial, "PARTY_DISBANDED");
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    state.dungeonSync.notifyRunTermination(abortedRun);
    if (error != null) {
      return error;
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

  public PartySnapshot syncMemberState(
      Session member, long hp, long maxHp, int mp, int maxMp, int level, int classType) {
    return syncMemberInfo(member, hp, maxHp, mp, maxMp, level, classType);
  }

  public int broadcastMemberMove(Session mover, float x, float y, float z) {
    if (mover == null) {
      return 0;
    }
    PartySnapshot snap;
    synchronized (state) {
      MutableParty p = state.byMember.get(mover.characterId());
      snap = p == null ? null : p.snapshot();
    }
    if (snap == null) {
      return 0;
    }
    return state.dungeonSync.broadcastMemberPosition(
        state.sessions, snap, mover, x, y, z, state.sink);
  }

  public int broadcastMemberVillageChange(Session mover, String villageId) {
    if (mover == null) {
      return 0;
    }
    String safeVillage = villageId == null ? "" : villageId;
    PartySnapshot snap;
    synchronized (state) {
      MutableParty p = state.byMember.get(mover.characterId());
      if (p == null) {
        return 0;
      }
      MutableMember m = p.members.get(mover.characterId());
      if (m != null) {
        m.villageId = safeVillage;
      }
      snap = p.snapshot();
    }
    return state.dungeonSync.broadcastMemberVillage(
        state.sessions, snap, mover, safeVillage, state.sink);
  }

  public PartyDungeonSync.RunSnapshot completePartyRun(int partySerial) {
    return state.dungeonSync.completeRun(partySerial);
  }

  public PartyDungeonSync.RunSnapshot completePartyRunByChar(int characterId) {
    int partySerial;
    synchronized (state) {
      MutableParty p = state.byMember.get(characterId);
      partySerial = p == null ? -1 : p.serial;
    }
    return partySerial > 0 ? state.dungeonSync.completeRun(partySerial) : null;
  }

  public PartyDungeonSync.RunSnapshot notifyMemberStageChanged(
      Session member, String newStageId, boolean isVillage) {
    if (member == null || member.characterId() <= 0) {
      return null;
    }
    String safeStage = newStageId == null ? "" : newStageId;
    int partySerial;
    PartySnapshot snap;
    synchronized (state) {
      MutableParty p = state.byMember.get(member.characterId());
      if (p == null) {
        return null;
      }
      MutableMember m = p.members.get(member.characterId());
      if (m != null) {
        m.villageId = safeStage;
      }
      partySerial = p.serial;
      snap = p.snapshot();
    }
    if (isVillage) {
      if (!safeStage.isEmpty()) {
        state.dungeonSync.broadcastMemberVillage(
            state.sessions, snap, member, safeStage, state.sink);
      }
      return state.dungeonSync.markMemberReturnedToVillage(partySerial, member.characterId());
    }
    return state.dungeonSync.touchMemberInDungeon(partySerial, member.characterId());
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
