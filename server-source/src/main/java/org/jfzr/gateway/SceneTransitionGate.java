// 【模块职责】维护每会话单调递增的场景纪元与切图跃迁闸门，拦截过渡期走私包与旧纪元在途包。
// 【上游入口与下游输出】网关分派器与路由切图点调用本闸门；仅读取 Session 只读状态，返回结构化裁决。
// 【线程模型与不变量】弱键映射按会话隔离并自动回收，单会话槽加锁保证纪元严格单调且对空/撤销会话 Fail-Closed。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整读条白名单或指纹字段后，重跑 L047SceneEpochTransitionTest 与 ZenithDispatchRegression。
package org.jfzr.gateway;

import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.session.Session;

public final class SceneTransitionGate {
  public static final SceneTransitionGate DEFAULT = new SceneTransitionGate();

  private static final int OP_STAGE_LOAD_REQUEST = 65175;
  private static final int OP_STAGE_LOAD_REPORT = 36188;
  private static final int OP_ACTORS_LOADED = 36915;
  private static final int OP_SYNC_PROGRESS = 2828;
  private static final int OP_STAGE_ENTER_MID = 53775;
  private static final int OP_RETURN_VILLAGE = 37951;
  private static final int OP_REQUEST_SERVER_TIME = 43611;
  private static final int OP_LOGOFF = 0x7B9C;

  public enum ScenePhase {
    LOGIN,
    CHARACTER_SELECT,
    VILLAGE,
    DUNGEON,
    SETTLEMENT,
    RETURN_VILLAGE,
    LOADING
  }

  public enum DenyReason {
    NONE,
    NULL_SESSION,
    SESSION_REVOKED,
    UNAUTHENTICATED,
    STALE_SCENE_EPOCH,
    TRANSITION_IN_PROGRESS,
    CHARACTER_REQUIRED,
    PHASE_MISMATCH,
    OWNERSHIP_MISMATCH
  }

  public record SceneFingerprint(
      String account,
      int characterId,
      boolean villageEntry,
      String currentStage,
      String dungeonRunId,
      int loadRound,
      int playerSerial,
      boolean gateOpen) {
    public static final SceneFingerprint EMPTY =
        new SceneFingerprint("", -1, false, "", "", 0, 0, false);

    public SceneFingerprint {
      account = account == null ? "" : account;
      currentStage = currentStage == null ? "" : currentStage;
      dungeonRunId = dungeonRunId == null ? "" : dungeonRunId;
    }

    public static SceneFingerprint capture(Session session) {
      if (session == null) {
        return EMPTY;
      }
      LoadingGate gate = session.gate();
      boolean gateOpen = gate != null && gate.isOpen();
      return new SceneFingerprint(
          session.account(),
          session.characterId(),
          session.villageEntry(),
          session.currentStage(),
          session.dungeonRunId(),
          session.loadRound(),
          session.playerSerial(),
          gateOpen);
    }
  }

  public record SceneEpochToken(
      long epoch, ScenePhase phase, boolean transitioning, SceneFingerprint fingerprint) {
    public static final SceneEpochToken INVALID =
        new SceneEpochToken(0L, ScenePhase.LOGIN, false, SceneFingerprint.EMPTY);

    public boolean isValid() {
      return epoch > 0L;
    }
  }

  public record ScenePolicy(
      int opcode, boolean requiresCharacter, boolean allowDuringLoading, ScenePhase requiredPhase) {
    public static final ScenePolicy STRICT_DEFAULT = new ScenePolicy(-1, true, false, null);

    public static ScenePolicy of(int opcode, boolean requiresCharacter, boolean allowDuringLoading) {
      return new ScenePolicy(opcode, requiresCharacter, allowDuringLoading, null);
    }

    public static ScenePolicy of(
        int opcode, boolean requiresCharacter, boolean allowDuringLoading, ScenePhase requiredPhase) {
      return new ScenePolicy(opcode, requiresCharacter, allowDuringLoading, requiredPhase);
    }

    public static ScenePolicy forOpcode(int opcode, boolean requiresCharacter) {
      return new ScenePolicy(opcode, requiresCharacter, isLoadingAllowedOpcode(opcode), null);
    }

    public static ScenePolicy forOpcode(int opcode, boolean requiresCharacter, ScenePhase requiredPhase) {
      return new ScenePolicy(
          opcode, requiresCharacter, isLoadingAllowedOpcode(opcode), requiredPhase);
    }
  }

  public record TransitionDecision(
      boolean allowed,
      DenyReason reason,
      long currentEpoch,
      long packetEpoch,
      ScenePhase phase,
      boolean transitioning) {
    public static TransitionDecision allow(
        long currentEpoch, long packetEpoch, ScenePhase phase, boolean transitioning) {
      return new TransitionDecision(
          true, DenyReason.NONE, currentEpoch, packetEpoch, phase, transitioning);
    }

    public static TransitionDecision deny(
        DenyReason reason,
        long currentEpoch,
        long packetEpoch,
        ScenePhase phase,
        boolean transitioning) {
      return new TransitionDecision(
          false, reason, currentEpoch, packetEpoch, phase, transitioning);
    }
  }

  private static final class SessionState {
    long epoch;
    ScenePhase phase;
    ScenePhase targetPhase;
    boolean transitioning;
    boolean evicted;
    SceneFingerprint lastFingerprint;

    SessionState(long initialEpoch, ScenePhase initialPhase, SceneFingerprint initialFingerprint) {
      this.epoch = initialEpoch;
      this.phase = initialPhase;
      this.lastFingerprint = initialFingerprint;
    }
  }

  private final AtomicLong epochSequence = new AtomicLong(0L);
  private final WeakHashMap<Session, SessionState> states = new WeakHashMap<>();

  public SceneTransitionGate() {}

  public static boolean isLoadingAllowedOpcode(int opcode) {
    return switch (opcode) {
      case OP_STAGE_LOAD_REQUEST,
          OP_STAGE_LOAD_REPORT,
          OP_ACTORS_LOADED,
          OP_SYNC_PROGRESS,
          OP_STAGE_ENTER_MID,
          OP_RETURN_VILLAGE,
          OP_REQUEST_SERVER_TIME,
          OP_LOGOFF -> true;
      default -> false;
    };
  }

  public SceneEpochToken snapshotToken(Session session) {
    if (session == null) {
      return SceneEpochToken.INVALID;
    }
    while (true) {
      if (session.isRevoked()) {
        evict(session);
        return SceneEpochToken.INVALID;
      }
      SessionState state = stateFor(session);
      synchronized (state) {
        if (state.evicted) {
          continue;
        }
        syncFingerprintLocked(state, session);
        boolean inTransition = state.transitioning || state.lastFingerprint.gateOpen();
        return new SceneEpochToken(state.epoch, state.phase, inTransition, state.lastFingerprint);
      }
    }
  }

  public SceneEpochToken beginTransition(Session session, ScenePhase target) {
    if (session == null) {
      return SceneEpochToken.INVALID;
    }
    while (true) {
      if (session.isRevoked()) {
        evict(session);
        return SceneEpochToken.INVALID;
      }
      SessionState state = stateFor(session);
      synchronized (state) {
        if (state.evicted) {
          continue;
        }
        SceneFingerprint current = SceneFingerprint.capture(session);
        state.epoch = nextEpoch();
        state.transitioning = true;
        state.targetPhase = target != null ? target : ScenePhase.LOADING;
        state.phase = ScenePhase.LOADING;
        state.lastFingerprint = current;
        return new SceneEpochToken(state.epoch, state.phase, true, current);
      }
    }
  }

  public SceneEpochToken commitTransition(Session session) {
    return commitTransition(session, null);
  }

  public SceneEpochToken commitTransition(Session session, ScenePhase committedPhase) {
    if (session == null) {
      return SceneEpochToken.INVALID;
    }
    while (true) {
      if (session.isRevoked()) {
        evict(session);
        return SceneEpochToken.INVALID;
      }
      SessionState state = stateFor(session);
      synchronized (state) {
        if (state.evicted) {
          continue;
        }
        SceneFingerprint current = SceneFingerprint.capture(session);
        state.epoch = nextEpoch();
        state.transitioning = false;
        state.phase = resolveCommittedPhase(committedPhase, state.targetPhase, current);
        state.targetPhase = null;
        state.lastFingerprint = current;
        boolean gateStillOpen = current.gateOpen();
        return new SceneEpochToken(state.epoch, state.phase, gateStillOpen, current);
      }
    }
  }

  public TransitionDecision validateInFlight(
      Session session, long packetEpoch, ScenePolicy policy) {
    if (session == null) {
      return TransitionDecision.deny(
          DenyReason.NULL_SESSION, 0L, packetEpoch, ScenePhase.LOGIN, false);
    }
    if (session.isRevoked()) {
      evict(session);
      return TransitionDecision.deny(
          DenyReason.SESSION_REVOKED, 0L, packetEpoch, ScenePhase.LOGIN, false);
    }
    ScenePolicy effective = policy != null ? policy : ScenePolicy.STRICT_DEFAULT;
    SessionState state = stateFor(session);
    synchronized (state) {
      if (state.evicted) {
        return TransitionDecision.deny(
            DenyReason.STALE_SCENE_EPOCH,
            state.epoch,
            packetEpoch,
            state.phase,
            state.transitioning || state.lastFingerprint.gateOpen());
      }
      return evaluateLocked(state, session, packetEpoch, effective);
    }
  }

  public TransitionDecision verifyEpoch(Session session, long packetEpoch, ScenePolicy policy) {
    return validateInFlight(session, packetEpoch, policy);
  }

  public TransitionDecision verify(Session session, long packetEpoch, ScenePolicy policy) {
    return validateInFlight(session, packetEpoch, policy);
  }

  public void evict(Session session) {
    if (session == null) {
      return;
    }
    synchronized (states) {
      SessionState removed = states.remove(session);
      if (removed != null) {
        synchronized (removed) {
          removed.evicted = true;
        }
      }
    }
  }

  public void clearSession(Session session) {
    evict(session);
  }

  public int trackedSessionCount() {
    synchronized (states) {
      return states.size();
    }
  }

  private TransitionDecision evaluateLocked(
      SessionState state, Session session, long packetEpoch, ScenePolicy policy) {
    syncFingerprintLocked(state, session);
    boolean inTransition = state.transitioning || state.lastFingerprint.gateOpen();
    if (packetEpoch <= 0L || packetEpoch != state.epoch) {
      return TransitionDecision.deny(
          DenyReason.STALE_SCENE_EPOCH, state.epoch, packetEpoch, state.phase, inTransition);
    }
    if (inTransition && !policy.allowDuringLoading()) {
      return TransitionDecision.deny(
          DenyReason.TRANSITION_IN_PROGRESS, state.epoch, packetEpoch, state.phase, true);
    }
    String account = session.account();
    if (account == null || account.isBlank()) {
      return TransitionDecision.deny(
          DenyReason.UNAUTHENTICATED, state.epoch, packetEpoch, state.phase, inTransition);
    }
    if (policy.requiresCharacter() && session.characterId() <= 0) {
      return TransitionDecision.deny(
          DenyReason.CHARACTER_REQUIRED, state.epoch, packetEpoch, state.phase, inTransition);
    }
    if (policy.requiredPhase() != null && state.phase != policy.requiredPhase()) {
      return TransitionDecision.deny(
          DenyReason.PHASE_MISMATCH, state.epoch, packetEpoch, state.phase, inTransition);
    }
    return TransitionDecision.allow(state.epoch, packetEpoch, state.phase, inTransition);
  }

  private SessionState stateFor(Session session) {
    synchronized (states) {
      SessionState existing = states.get(session);
      if (existing != null) {
        return existing;
      }
      SceneFingerprint initial = SceneFingerprint.capture(session);
      SessionState created = new SessionState(nextEpoch(), inferPhase(initial), initial);
      states.put(session, created);
      return created;
    }
  }

  private void syncFingerprintLocked(SessionState state, Session session) {
    SceneFingerprint current = SceneFingerprint.capture(session);
    if (!current.equals(state.lastFingerprint)) {
      state.epoch = nextEpoch();
      state.lastFingerprint = current;
      if (state.transitioning || current.gateOpen()) {
        state.phase = ScenePhase.LOADING;
      } else {
        state.phase = inferPhase(current);
      }
    }
  }

  private long nextEpoch() {
    return epochSequence.incrementAndGet();
  }

  private static ScenePhase resolveCommittedPhase(
      ScenePhase explicit, ScenePhase target, SceneFingerprint current) {
    if (explicit != null) {
      return explicit;
    }
    if (target != null && target != ScenePhase.LOADING) {
      return target;
    }
    return inferPhase(current);
  }

  private static ScenePhase inferPhase(SceneFingerprint fp) {
    if (fp.account().isBlank()) {
      return ScenePhase.LOGIN;
    }
    if (fp.gateOpen()) {
      return ScenePhase.LOADING;
    }
    if (fp.characterId() <= 0) {
      return ScenePhase.CHARACTER_SELECT;
    }
    if (!fp.dungeonRunId().isBlank()) {
      return ScenePhase.DUNGEON;
    }
    if (fp.villageEntry()) {
      return ScenePhase.VILLAGE;
    }
    if (!fp.currentStage().isBlank()) {
      return ScenePhase.DUNGEON;
    }
    return ScenePhase.CHARACTER_SELECT;
  }
}
