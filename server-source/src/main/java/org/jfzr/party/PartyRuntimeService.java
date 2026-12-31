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
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageCombatPowerCalculator;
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
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Live 17-op PartySystem runtime bridged to RoomInviteLobbyService and PartyDungeonSync. */
public final class PartyRuntimeService implements AutoCloseable {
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

  private record MazeAdvanceTask(int partySerial, String nextSector, long nowMs) {}

  private record MazeSettleTask(int partySerial, boolean cleared, long nowMs) {}

  private final PartyState state;
  private final BiPredicate<Session, String> warpGateValidator;
  private final Function<Session, MemberMazeEligibility> memberEligibility;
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
        buildStageHashToId(ctx),
        extractMaze(ctx),
        buildStageGraphLookup(ctx),
        buildDefaultEligibility(ctx, progressStore),
        DEFAULT_DISCONNECT_GRACE_MS,
        System::nanoTime,
        System::currentTimeMillis,
        createContextProfileResolver(ctx),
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
    this.mazeProgressStore = mazeProgressStore;
    if (this.mazeProgressStore != null && this.state.maze != null) {
      this.state.dungeonSync.addListener(createMazeProgressListener());
    }
    this.lifecycleObserver = startObserver ? new PartyRunLifecycleObserver(this) : null;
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

  private static Function<Session, MemberMazeEligibility> buildDefaultEligibility(
      GameContext ctx, PartyMazeProgressStore progressStore) {
    if (ctx == null) {
      return null;
    }
    return buildMazeEligibility(
        extractMaze(ctx), progressStore, session -> resolveSessionCombatPower(ctx, session));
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

  private static Function<Session, MemberProfile> createContextProfileResolver(GameContext ctx) {
    CharacterDao characters = ctx.characters();
    return session -> resolveContextProfile(characters, session);
  }

  private static MemberProfile resolveContextProfile(CharacterDao characters, Session session) {
    if (session == null) {
      return null;
    }
    CharacterDao.Character ch = findCharacterSafely(characters, session.characterId());
    String name = PartyState.fallbackDisplayName(session);
    int classType = 1;
    int level = 1;
    if (ch != null) {
      if (ch.name() != null && !ch.name().isBlank()) {
        name = ch.name();
      }
      if (ch.classId() > 0) {
        classType = ch.classId();
      }
      if (ch.level() > 0) {
        level = ch.level();
      }
    }
    Map<String, Double> stats = session.actorStatusValues();
    long maxHp = positiveLong(stats.get("MaxHp"), 1000L);
    long hp = resolveCurrentVital(session.combatPlayerHp(), maxHp);
    int maxMp = positiveInt(stats.get("MaxMp"), 500);
    int mp = (int) resolveCurrentVital(session.combatPlayerMp(), maxMp);
    long dps = nonNegativeLong(stats.get("VillageDps"), nonNegativeLong(stats.get("Dps"), 0L));
    int tierAttackPower = nonNegativeInt(stats.get("TierAttackPower"), 0);
    int overPower = nonNegativeInt(stats.get("OverPower"), 0);
    int fatigue = nonNegativeInt(stats.get("Fatigue"), 0);
    int benefitType = nonNegativeInt(stats.get("BenefitType"), 0);
    boolean isOvercome = stats.getOrDefault("IsOvercome", 0.0) > 0.0;
    return new MemberProfile(
        name, classType, level, hp, maxHp, mp, maxMp, dps,
        tierAttackPower, overPower, fatigue, benefitType, isOvercome);
  }

  private static CharacterDao.Character findCharacterSafely(CharacterDao characters, int charId) {
    if (characters == null || charId <= 0) {
      return null;
    }
    try {
      return characters.findById(charId);
    } catch (RuntimeException ex) {
      log.warn("Failed to resolve character profile for charId={}", charId, ex);
      return null;
    }
  }

  private static long resolveCurrentVital(double current, long max) {
    if (!Double.isFinite(current) || current < 0.0) {
      return max;
    }
    return Math.max(0L, Math.min(max, Math.round(current)));
  }

  private static long positiveLong(Double value, long fallback) {
    if (value == null || !Double.isFinite(value) || value <= 0.0) {
      return fallback;
    }
    return Math.max(1L, Math.round(value));
  }

  private static int positiveInt(Double value, int fallback) {
    long parsed = positiveLong(value, fallback);
    return parsed > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) parsed;
  }

  private static long nonNegativeLong(Double value, long fallback) {
    if (value == null || !Double.isFinite(value) || value < 0.0) {
      return fallback;
    }
    return Math.round(value);
  }

  private static int nonNegativeInt(Double value, int fallback) {
    long parsed = nonNegativeLong(value, fallback);
    return parsed > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) parsed;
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
    PartyWireDispatcher.dispatch(this, sender, packet.opcode(), new PacketReader(packet.body()),
        state.sink);
    return true;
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
    PartyDungeonSync.RunTermination staleRun = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    synchronized (state) {
      inv = state.pendingInvites.remove(key);
      if (inv != null) {
        MutableParty invParty = state.parties.get(inv.partySerial());
        reconcile = state.purgeExpiredDisconnectedLocked(invParty, state.nowMs());
        if (result != 0) {
          MutableParty p = state.parties.get(inv.partySerial());
          snap = p == null ? null : p.snapshot();
        } else {
          long nowNs = state.nowNs();
          failure = state.validateInviteAcceptLocked(inv, invitee.characterId(), nowNs);
          if (failure == null) {
            MutableParty p = state.parties.get(inv.partySerial());
            staleRun = reconcileActiveRunLocked(p, nowNs);
            if (state.dungeonSync.hasActiveRun(p.serial)) {
              failure = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
            } else if (p.enterWaiting) {
              failure = new ActionResult(Status.INVALID_STATE, 9, "ENTER_WAITING", p.snapshot());
            }
          }
          if (failure == null) {
            MutableParty p = state.parties.get(inv.partySerial());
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
    PartyDungeonSync.RunTermination runTermination = null;
    int charId = member.characterId();
    synchronized (state) {
      if (disconnectGuard) {
        Session replacement = state.findOtherActiveSessionForChar(member, charId);
        if (replacement != null) {
          refreshReconnectedMemberLocked(charId, replacement);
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
          runTermination = state.dungeonSync.abortRunLocked(p.serial, "PARTY_EMPTY");
        } else {
          if (p.leaderCharId == charId || !p.members.containsKey(p.leaderCharId)) {
            int oldLeaderCharId = p.leaderCharId;
            p.leaderCharId = state.pickNextLeaderLocked(p);
            leaderChanged = true;
            state.clearPendingInvitesByInviter(p.serial, oldLeaderCharId);
          }
          completed = tryCompleteEnterWaitingLocked(p);
          after = completed != null && completed.party() != null ? completed.party() : p.snapshot();
          nextLeader = after.leaderName();
          if (completed == null || !completed.launched()) {
            state.dungeonSync.syncPartyState(p.serial, after);
            runTermination = state.dungeonSync.reconcileRunIfStaleLocked(p.serial, state.nowNs(), 0L);
          }
        }
      }
    }
    state.broadcastLeaderReconcile(expired);
    state.dungeonSync.notifyRunTermination(runTermination);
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
      completed = ready ? tryCompleteEnterWaitingLocked(p) : null;
      snap = completed != null && completed.party() != null ? completed.party() : p.snapshot();
    }
    broadcastWaitingTimeout(timedOutWaiting);
    state.broadcast(snap, PartyModels.encodeReadyState(member.playerSerial(), ready), -1);
    finishEnterWaiting(completed);
    return new ActionResult(Status.OK, 0, "READY_UPDATED", snap);
  }

  public ActionResult startEnterWaiting(Session leader, int parallelMazeStep) {
    Map<Integer, MemberMazeEligibility> prefetchedEligibility =
        prefetchMazeEligibilityOutsideLock(leader);
    PartySnapshot snap = null;
    List<MemberSnapshot> pruned = List.of();
    EnterCompletion completed = null;
    LeaderReconcile reconcile = LeaderReconcile.NONE;
    PartySnapshot timedOutWaiting = null;
    PartyDungeonSync.RunTermination staleRun = null;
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
        long nowNs = state.nowNs();
        timedOutWaiting = reconcileEnterWaitingTimeoutLocked(state, p, nowNs);
        staleRun = reconcileActiveRunLocked(p, nowNs);
        if (state.dungeonSync.hasActiveRun(p.serial)) {
          error = new ActionResult(Status.INVALID_STATE, 9, "RUN_IN_PROGRESS", p.snapshot());
        } else {
          error = validateMazeEntryLocked(p, parallelMazeStep, prefetchedEligibility);
          if (error != null) {
            emitMazeRejection = true;
          } else {
            pruned = state.pruneInactiveMembers(p, leader.characterId());
            if (!validateAllMembersForEnterLocked(p)) {
              error = new ActionResult(Status.INVALID_STATE, 9, "STAGE_MISMATCH", p.snapshot());
            } else {
              p.enterWaiting = true;
              p.enterWaitingStartedAtNs = nowNs;
              p.parallelMazeStep = parallelMazeStep;
              completed = tryCompleteEnterWaitingLocked(p);
              snap = completed != null && completed.party() != null ? completed.party() : p.snapshot();
            }
          }
        }
      }
    }
    state.broadcastLeaderReconcile(reconcile);
    state.dungeonSync.notifyRunTermination(staleRun);
    broadcastWaitingTimeout(timedOutWaiting);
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
      if (completed.launched()) {
        return new ActionResult(Status.OK, 0, "STARTED", completed.party());
      }
    }
    return new ActionResult(Status.NOT_READY, 7, "WAITING", snap);
  }

  private Map<Integer, MemberMazeEligibility> prefetchMazeEligibilityOutsideLock(Session leader) {
    if (leader == null || state.maze == null || memberEligibility == null) {
      return Map.of();
    }
    List<Session> memberSessions = new ArrayList<>();
    synchronized (state) {
      MutableParty p = state.byMember.get(leader.characterId());
      if (p == null || !state.maze.id().equals(p.stageId)) {
        return Map.of();
      }
      for (MutableMember m : p.members.values()) {
        Session s = state.findSessionByCharId(m.charId);
        if (s != null) {
          memberSessions.add(s);
        }
      }
    }
    if (memberSessions.isEmpty()) {
      return Map.of();
    }
    Map<Integer, MemberMazeEligibility> resolved = new LinkedHashMap<>();
    for (Session s : memberSessions) {
      MemberMazeEligibility elig = memberEligibility.apply(s);
      if (elig != null) {
        resolved.put(s.characterId(), elig);
      }
    }
    return resolved;
  }

  private ActionResult validateMazeEntryLocked(
      MutableParty p,
      int parallelMazeStep,
      Map<Integer, MemberMazeEligibility> prefetchedEligibility) {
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
      MemberMazeEligibility elig =
          prefetchedEligibility != null && prefetchedEligibility.containsKey(m.charId)
              ? prefetchedEligibility.get(m.charId)
              : resolveMemberEligibility(memberSession, m);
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
    boolean anyInDungeon = false;
    boolean anyHasRunId = false;
    boolean anyActivityProgressed = false;
    for (MutableMember m : p.members.values()) {
      Session session = state.findSessionByCharId(m.charId);
      if (session == null) {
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
    int activeMembers = onlineCount + p.disconnectedMembers.size();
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
      var aborted = state.dungeonSync.abortRunLocked(p.serial, "PARTY_EMPTY");
      return PartyState.mergeReconcile(expired, new LeaderReconcile(null, pruned, false, aborted));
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
    return PartyState.mergeReconcile(
        expired, new LeaderReconcile(reconciledSnap, pruned, leaderChanged, null));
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
    List<PartyDungeonSync.RunTermination> terminatedRuns = new ArrayList<>();
    List<MazeAdvanceTask> mazeAdvances = new ArrayList<>();
    List<MazeSettleTask> mazeSettlements = new ArrayList<>();
    synchronized (state) {
      long nowNs = state.nowNs();
      long nowMs = state.nowMs();
      for (MutableParty p : state.parties.values()) {
        PartySnapshot timedOut = reconcileEnterWaitingTimeoutLocked(state, p, nowNs);
        if (timedOut != null) {
          timedOutParties.add(timedOut);
        }
        collectActiveRunMaintenanceLocked(
            p, nowNs, nowMs, terminatedRuns, mazeAdvances, mazeSettlements);
      }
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
    return timedOutParties.size() + terminatedRuns.size() + settledCount;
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

  private void refreshReconnectedMemberLocked(int charId, Session replacement) {
    MutableParty p = state.byMember.get(charId);
    if (p == null) {
      return;
    }
    MutableMember m = p.members.get(charId);
    if (m != null) {
      m.syncFromSession(replacement);
      m.ready = false;
      m.inWarpGate = false;
      m.warpGateId = "";
      state.bridgeReadyRoom(charId, false);
    }
    PartyDungeonSync.RunSnapshot activeRun = state.dungeonSync.snapshot(p.serial);
    if (activeRun != null && !activeRun.completed()
        && !isSessionInActiveRun(replacement, activeRun)) {
      state.dungeonSync.removeMemberFromActiveRun(p.serial, charId);
    }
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

  private EnterCompletion tryCompleteEnterWaitingLocked(MutableParty p) {
    if (!p.enterWaiting || p.members.isEmpty()) {
      return null;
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
      p.leaderCharId = p.members.keySet().iterator().next();
      leaderChanged = true;
      state.clearPendingInvitesByInviter(p.serial, oldLeaderCharId);
    }
    if (!p.members.values().stream().allMatch(m -> m.ready)) {
      if (pruned.isEmpty() && !leaderChanged) {
        return null;
      }
      return new EnterCompletion(p.snapshot(), null, pruned, leaderChanged, false);
    }
    if (!validateAllMembersForEnterLocked(p)) {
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
      if (p == null || (partySerial > 0 && p.serial != partySerial)) {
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
