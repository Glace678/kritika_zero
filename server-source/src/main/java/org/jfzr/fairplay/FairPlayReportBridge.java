// 【模块职责】按会话生命周期桥接移动与战斗一致性验证器，并统一执行灰度观察或拦截门控。
// 【上游入口与下游输出】P12CombatReports 与 CombatActionRouter 调用本桥接器；复用 FairPlayRiskRegistry、FairPlayEnforcementEngine 与 FairPlayBanStore 输出信号与封禁记录。
// 【线程模型与不变量】按会话标识同步隔离瞬态检测器状态，账号级风控分由 FairPlayRiskRegistry 按库隔离并跨切角/重连保留；所有检查捕获非致命异常，不中断网络事件循环。
// 【安全修改指南（供人类与轻量 AI 阅读）】默认 jfzr.p9.enforceReports=false 仅观察计分；修改后复跑 P12CombatReportRegression、LiveGmAndBanRegression 与 FairPlayValidatorRegression。

package org.jfzr.fairplay;

import java.lang.ref.WeakReference;
import java.net.InetSocketAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import org.jfzr.admin.ServerTuning;
import org.jfzr.data.Database;
import org.jfzr.fairplay.telemetry.MotionFilter;
import org.jfzr.fairplay.telemetry.ObservationStream;
import org.jfzr.fairplay.telemetry.ReviewFamily;
import org.jfzr.fairplay.telemetry.SequentialMonitor;
import org.jfzr.fairplay.telemetry.SplitCalibration;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.Vec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-session bridge connecting high-risk combat/movement uplinks to the existing FairPlay
 * validators and scoring/observation pipeline with an independent rollout gate.
 */
public final class FairPlayReportBridge {
  private static final Logger log = LoggerFactory.getLogger(FairPlayReportBridge.class);
  public static final String ENFORCE_REPORTS_PROP = "jfzr.p9.enforceReports";
  public static final String TELEMETRY_SAMPLING_PROP = "jfzr.p9.telemetrySampling";
  public static final String COOLDOWN_JITTER_PROP = "jfzr.p9.cooldownJitterMs";
  private static final long DEFAULT_COOLDOWN_JITTER_MS = 80L;
  public static final String TELEMETRY_SAMPLING_ALIAS_PROP = "jfzr.fairplay.telemetrySampling";
  public static final long MAX_MOBILITY_WINDOW_MS = 5_000L;
  private static final double TELEMETRY_POSITION_SCALE = 0.01;
  private static final MotionFilter.Dynamics TELEMETRY_DYNAMICS =
      new MotionFilter.Dynamics(32.0, 0.0, 10.0);
  private static final double DEFAULT_MOTION_UPPER_BOUND = 200_000.0;
  private static final double DEFAULT_INTERVAL_MIN_SEC = 0.004;
  private static final double DEFAULT_INTERVAL_MAX_SEC = 2.0;
  private static volatile SplitCalibration defaultTelemetryCalibration;
  private static final double MAX_SINGLE_HEAL_RATIO = 0.50;
  private static final double MAX_SINGLE_MP_RATIO = 0.50;
  private static final long RECOVERY_BURST_WINDOW_MS = 1_000L;
  private static final long RECOVERY_LONG_WINDOW_MS = 5_000L;
  private static final double MAX_BURST_RECOVERY_RATIO = 0.60;
  private static final double MAX_LONG_RECOVERY_RATIO = 1.00;
  private static final int MAX_RECOVERY_SAMPLES = 64;
  private static final long INITIAL_CAST_ENERGY = 1_000_000_000L;
  private static final MovementConsistencyValidator.Bounds SAFE_BOUNDS =
      new MovementConsistencyValidator.Bounds(
          new Vec(-100_000.0, -10_000.0, -100_000.0), new Vec(100_000.0, 10_000.0, 100_000.0));
  private static final MovementConsistencyValidator.Authority DEFAULT_AUTHORITY =
      new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);
  private static final MovementConsistencyValidator.Authority DASH_AUTHORITY =
      new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 2400.0, 600.0, 1000L);
  private static final MovementConsistencyValidator.Authority KNOCKBACK_AUTHORITY =
      new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 2400.0, 1800.0, 3000L);

  public enum MobilityKind {
    DASH,
    BLINK,
    KNOCKBACK
  }
  private static final ServerPhysicsWorld FALLBACK_WORLD =
      new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {});
  public static final int MAX_STATES = 10_000;
  public static final long STATE_IDLE_TTL_MS = 30L * 60L * 1000L;
  private static final ConcurrentHashMap<String, SessionState> STATES = new ConcurrentHashMap<>();
  private static final long TELEMETRY_RETENTION_TTL_MS = 30L * 60L * 1000L;
  private static final int TELEMETRY_RETENTION_MAX_ENTRIES = SequentialMonitor.MAX_PLAYERS;
  private static final LinkedHashMap<String, RetainedStream> ACCOUNT_TELEMETRY =
      new LinkedHashMap<>(64, 0.75f, true);
  private static final LinkedHashMap<SequentialMonitor, ArchivedMonitor> ARCHIVED_REVIEW_MONITORS =
      new LinkedHashMap<>(64, 0.75f, false);
  private static final int RISK_RETENTION_MAX_ENTRIES = MAX_STATES;
  private static final long HIGH_RISK_RETENTION_TTL_MS = STATE_IDLE_TTL_MS;
  private static final long MOVEMENT_VIOLATION_RETENTION_TTL_MS = 5L * 60L * 1000L;
  private static final long CHARACTER_RETENTION_MAX_TTL_MS = STATE_IDLE_TTL_MS;
  private static final LinkedHashMap<String, RetainedAccountRisk> RETAINED_ACCOUNT_RISK =
      new LinkedHashMap<>(64, 0.75f, true);
  private static final LinkedHashMap<Long, RetainedCharacterState> RETAINED_CHARACTER_STATES =
      new LinkedHashMap<>(64, 0.75f, true);
  private static final Object STATE_EVICT_LOCK = new Object();

  private record RetainedStream(ObservationStream stream, long updatedAtMs) {}

  private record ArchivedMonitor(SequentialMonitor monitor, long expiresAtMs) {}

  private record RetainedAccountRisk(
      long highRiskUntilMs, long lastMovementViolationMs, long expiresAtMs) {}

  private record RetainedCharacterState(
      CombatConsistencyValidator combat,
      long combatExpiresAtMs,
      RecoveryWindow healWindow,
      RecoveryWindow mpWindow,
      long expiresAtMs) {}
  private static final Object CHAR_ECONOMY_LOCK = new Object();
  private static final Map<Database, ConcurrentHashMap<Long, CharacterEconomyState>>
      CHARACTER_ECONOMY_STATES = new WeakHashMap<>();
  private static final ConcurrentHashMap<Database, Consumer<Session>> CAPTCHA_ISSUERS =
      new ConcurrentHashMap<>();
  private static final Map<Database, FairPlayEnforcementEngine.Policy> LAST_VALID_POLICIES =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final int POLICY_READ_MAX_ATTEMPTS = 3;
  static final int STATE_MAX_ENTRIES = 16_384;
  private static final long STATE_CLEANUP_INTERVAL_MS = 60L * 1000L;
  private static final AtomicLong LAST_STATE_CLEANUP_MS = new AtomicLong();
  private static final AtomicLong SIGNAL_RECORD_FAILURES = new AtomicLong();

  private static final double GROUND_CONTACT_EPSILON = 0.3;
  private static final double GROUND_CONFIRM_DY_EPSILON = 0.05;
  private static final double MAX_SLOPE_STEP_Y = 2.0;
  private static final double MAX_CONTINUOUS_SLOPE_GAIN_Y = 6.0;
  private static final double MAX_UNSUPPORTED_AIR_HEIGHT = 50.0;

  private record ResourceSample(long atMs, long amount) {}

  private record RecoverySample(long atMs, long amount) {}

  private static final class RecoveryWindow {
    private final ArrayDeque<RecoverySample> samples = new ArrayDeque<>();
    private long longTotal;

    void prune(long nowMs) {
      while (!samples.isEmpty() && nowMs - samples.peekFirst().atMs() > RECOVERY_LONG_WINDOW_MS) {
        longTotal -= samples.removeFirst().amount();
      }
    }

    long burstSum(long nowMs) {
      long sum = 0L;
      for (RecoverySample sample : samples) {
        if (nowMs - sample.atMs() <= RECOVERY_BURST_WINDOW_MS) {
          sum = saturatingAdd(sum, sample.amount());
        }
      }
      return sum;
    }

    long longSum() {
      return longTotal;
    }

    void clear() {
      samples.clear();
      longTotal = 0L;
    }

    void record(long nowMs, long amount) {
      if (samples.size() >= MAX_RECOVERY_SAMPLES) {
        longTotal -= samples.removeFirst().amount();
      }
      samples.addLast(new RecoverySample(nowMs, amount));
      longTotal = saturatingAdd(longTotal, amount);
    }

    long expiresAtMs() {
      RecoverySample last = samples.peekLast();
      return last == null ? 0L : saturatingAdd(last.atMs(), RECOVERY_LONG_WINDOW_MS);
    }
  }

  private static final class CharacterEconomyState {
    final EconomyAndProtocolValidator economy = new EconomyAndProtocolValidator();
    long lastServerMs;
    volatile Signal lastSignal = Signal.OK;
  }

  private static final class SessionState {
    MovementConsistencyValidator movement;
    ServerPhysicsWorld physicsWorld;
    CombatConsistencyValidator combat =
        CombatConsistencyValidator.withJitterBudget(INITIAL_CAST_ENERGY);
    final EconomyAndProtocolValidator economy = new EconomyAndProtocolValidator();
    final EconomyAndProtocolValidator protocolPhaseRate = new EconomyAndProtocolValidator();
    final FairPlayEnforcementEngine scorer =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    RecoveryWindow healWindow = new RecoveryWindow();
    RecoveryWindow mpWindow = new RecoveryWindow();
    ObservationStream telemetry;
    long telemetrySeq;
    long telemetryLastEventNanos;
    long telemetryLastReceiptNanos;
    long telemetryAnomalyCount;
    long telemetryExtremeJumps;
    long protocolMessageSeq;
    long lastServerMs;
    long lastClientMs;
    long lastDecisionMs;
    volatile long lastAccessMs;
    volatile long lastTouchMs;
    volatile WeakReference<Session> sessionRef;
    MovementConsistencyValidator.Transition mobilityTransition =
        MovementConsistencyValidator.Transition.NONE;
    MovementConsistencyValidator.Authority mobilityAuthority;
    long mobilityExpiresAtMs;
    volatile boolean highRisk;
    volatile long highRiskUntilMs;
    long combatExpiresAtMs;
    volatile String boundAccountKey;
    volatile long boundCharacterId;
    double lastGroundedY = Double.NaN;
    double continuousSlopeGainY;
    volatile Signal lastSignal = Signal.OK;
    volatile Signal lastMovementSignal = Signal.OK;
    volatile long lastMovementViolationMs = 0L;

    SessionState(long nowMs) {
      this.lastAccessMs = nowMs;
      this.lastTouchMs = nowMs;
    }

    SessionState(Session session, long nowMs) {
      touch(session, nowMs);
    }

    void touch(Session session, long nowMs) {
      this.lastAccessMs = nowMs;
      this.lastTouchMs = nowMs;
      if (session != null) {
        WeakReference<Session> ref = this.sessionRef;
        if (ref == null || ref.get() != session) {
          this.sessionRef = new WeakReference<>(session);
        }
      }
    }

    boolean isClosedOrCollected() {
      WeakReference<Session> ref = this.sessionRef;
      if (ref == null) {
        return false;
      }
      Session session = ref.get();
      if (session == null) {
        return true;
      }
      return session.channel() != null && !session.channel().isOpen();
    }
  }

  private record MonitorCandidate(
      SequentialMonitor monitor, boolean review, double minP, int maxStat, boolean highRisk) {}

  private record StateEvictCandidate(
      String key, SessionState state, boolean highRisk, long lastAccessMs) {}

  private FairPlayReportBridge() {}

  public static int activeStateCount() {
    return STATES.size();
  }

  public static boolean enforceReportsEnabled() {
    return Boolean.getBoolean(ENFORCE_REPORTS_PROP);
  }

  public static boolean telemetrySamplingEnabled() {
    return Boolean.getBoolean(TELEMETRY_SAMPLING_PROP)
        || Boolean.getBoolean(TELEMETRY_SAMPLING_ALIAS_PROP);
  }

  public static void grantMobilityWindow(Session session, MobilityKind kind, long durationMs) {
    if (session == null || kind == null || durationMs <= 0L) {
      return;
    }
    switch (kind) {
      case DASH ->
          grantMobilityWindow(
              session, MovementConsistencyValidator.Transition.NONE, DASH_AUTHORITY, durationMs);
      case BLINK ->
          grantMobilityWindow(
              session,
              MovementConsistencyValidator.Transition.BLINK,
              DEFAULT_AUTHORITY,
              durationMs);
      case KNOCKBACK ->
          grantMobilityWindow(
              session,
              MovementConsistencyValidator.Transition.NONE,
              KNOCKBACK_AUTHORITY,
              durationMs);
    }
  }

  public static void grantMobilityWindow(
      Session session,
      MovementConsistencyValidator.Transition transition,
      MovementConsistencyValidator.Authority authority,
      long durationMs) {
    if (session == null || durationMs <= 0L) {
      return;
    }
    long boundedMs = Math.min(durationMs, MAX_MOBILITY_WINDOW_MS);
    SessionState state = stateOf(session);
    synchronized (state) {
      long nowMs = nextServerMs(state);
      state.mobilityTransition =
          transition == null ? MovementConsistencyValidator.Transition.NONE : transition;
      state.mobilityAuthority = authority == null ? DEFAULT_AUTHORITY : authority;
      state.mobilityExpiresAtMs = nowMs + boundedMs;
    }
  }

  public static void clearMobilityWindow(Session session) {
    if (session == null) {
      return;
    }
    SessionState state = STATES.get(sessionKey(session));
    if (state == null) {
      return;
    }
    synchronized (state) {
      clearMobilityState(state);
    }
  }

  private static void clearMobilityState(SessionState state) {
    state.mobilityTransition = MovementConsistencyValidator.Transition.NONE;
    state.mobilityAuthority = null;
    state.mobilityExpiresAtMs = 0L;
  }

  public static void clear(Session session) {
    SessionState removed = STATES.remove(sessionKey(session));
    if (removed == null) {
      return;
    }
    long nowMs = Math.max(0L, System.currentTimeMillis());
    ObservationStream stream;
    int observations = 0;
    boolean reviewed = false;
    String accKey;
    long highRiskUntilMs;
    long lastMovementViolationMs;
    long charId;
    RetainedCharacterState retainedChar = null;
    synchronized (removed) {
      accKey = accountRetentionKey(session);
      if (accKey == null) {
        accKey = removed.boundAccountKey;
      }
      highRiskUntilMs = resolveRetainedHighRiskUntilMs(removed, nowMs);
      lastMovementViolationMs = removed.lastMovementViolationMs;
      charId = resolveCharacterId(session, removed);
      if (charId > 0L) {
        retainedChar = captureRetainedCharacterStateLocked(removed, nowMs);
      }
      stream = removed.telemetry;
      removed.telemetry = null;
      if (stream != null) {
        observations = stream.monitor().observations();
        reviewed = stream.monitor().review();
      }
    }
    if (accKey != null) {
      retainAccountRisk(accKey, highRiskUntilMs, lastMovementViolationMs, nowMs);
    }
    if (retainedChar != null) {
      retainCharacterState(charId, retainedChar, nowMs);
    }
    if (stream == null || observations <= 0) {
      return;
    }
    if (reviewed) {
      archiveReviewedMonitor(stream.monitor().snapshot(), nowMs);
    }
    if (observations < SequentialMonitor.HORIZON) {
      retainAccountTelemetry(telemetryAccountKey(session), stream, nowMs);
    }
  }

  public static void clearArchivedTelemetry() {
    synchronized (ARCHIVED_REVIEW_MONITORS) {
      ARCHIVED_REVIEW_MONITORS.clear();
    }
  }

  public static void bindCaptchaIssuer(Database db, Consumer<Session> issuer) {
    if (db == null) {
      return;
    }
    if (issuer == null) {
      CAPTCHA_ISSUERS.remove(db);
      return;
    }
    CAPTCHA_ISSUERS.put(db, issuer);
  }

  public static boolean isHighRisk(Session session) {
    if (session == null) {
      return false;
    }
    long nowMs = Math.max(0L, System.currentTimeMillis());
    SessionState state = STATES.get(sessionKey(session));
    if (state != null) {
      if (!state.highRisk) {
        return false;
      }
      long untilMs = state.highRiskUntilMs;
      if (untilMs <= 0L || nowMs < untilMs) {
        return true;
      }
      synchronized (state) {
        if (state.highRisk && state.highRiskUntilMs > 0L && nowMs >= state.highRiskUntilMs) {
          state.highRisk = false;
          state.highRiskUntilMs = 0L;
        }
      }
      return false;
    }
    String accKey = accountRetentionKey(session);
    if (accKey == null) {
      return false;
    }
    RetainedAccountRisk retained = peekRetainedAccountRisk(accKey, nowMs);
    return retained != null && retained.highRiskUntilMs() > nowMs;
  }

  public static void clearHighRisk(Session session) {
    if (session == null) {
      return;
    }
    SessionState state = STATES.get(sessionKey(session));
    if (state != null) {
      synchronized (state) {
        state.highRisk = false;
        state.highRiskUntilMs = 0L;
      }
    }
    String accKey = accountRetentionKey(session);
    if (accKey != null) {
      clearRetainedHighRiskOnly(accKey);
    }
  }

  static void clearAccountHighRisk(String accountKey) {
    if (accountKey == null || accountKey.isBlank()) {
      return;
    }
    String normalized = accountKey.trim().toLowerCase(Locale.ROOT);
    clearRetainedHighRiskOnly(normalized);
    for (SessionState state : STATES.values()) {
      boolean match = normalized.equals(state.boundAccountKey);
      if (!match) {
        WeakReference<Session> ref = state.sessionRef;
        Session live = ref == null ? null : ref.get();
        match = normalized.equals(accountRetentionKey(live));
      }
      if (match) {
        synchronized (state) {
          state.highRisk = false;
          state.highRiskUntilMs = 0L;
        }
      }
    }
  }

  public static Signal lastSignal(Session session) {
    SessionState state = STATES.get(sessionKey(session));
    return state == null ? Signal.OK : state.lastSignal;
  }

  public static Signal lastMovementSignal(Session session) {
    SessionState state = STATES.get(sessionKey(session));
    return state == null ? Signal.OK : state.lastMovementSignal;
  }

  public static boolean hasActiveMovementViolation(Session session, long nowMs, long cooldownMs) {
    if (session == null) {
      return false;
    }
    SessionState state = STATES.get(sessionKey(session));
    if (state != null) {
      if (isMovementViolationSignal(state.lastMovementSignal)) {
        return true;
      }
      long violatedMs = state.lastMovementViolationMs;
      return cooldownMs > 0L && violatedMs > 0L && (nowMs - violatedMs) < cooldownMs;
    }
    if (cooldownMs <= 0L) {
      return false;
    }
    String accKey = accountRetentionKey(session);
    if (accKey == null) {
      return false;
    }
    long clockMs = Math.max(0L, System.currentTimeMillis());
    RetainedAccountRisk retained = peekRetainedAccountRisk(accKey, clockMs);
    if (retained == null || retained.lastMovementViolationMs() <= 0L) {
      return false;
    }
    return (nowMs - retained.lastMovementViolationMs()) < cooldownMs;
  }

  private static boolean isMovementViolationSignal(Signal signal) {
    if (signal == null || signal.allowedEvent()) {
      return false;
    }
    Signal.Kind kind = signal.kind();
    return kind == Signal.Kind.DISCONTINUITY
        || kind == Signal.Kind.SPEED
        || kind == Signal.Kind.GEOMETRY
        || kind == Signal.Kind.FLIGHT
        || kind == Signal.Kind.CLOCK;
  }

  public static int telemetryObservations(Session session) {
    if (session == null) {
      return 0;
    }
    SessionState state = STATES.get(sessionKey(session));
    if (state == null) {
      return 0;
    }
    synchronized (state) {
      return state.telemetry == null ? 0 : state.telemetry.monitor().observations();
    }
  }

  public static long telemetryAnomalyCount(Session session) {
    if (session == null) {
      return 0L;
    }
    SessionState state = STATES.get(sessionKey(session));
    if (state == null) {
      return 0L;
    }
    synchronized (state) {
      return state.telemetryAnomalyCount;
    }
  }

  public static Signal lastCharacterCurrencySignal(Database db, long characterId) {
    if (characterId <= 0L) {
      return Signal.OK;
    }
    Session online = FairPlayBanStore.findOnlineSession(db, characterId);
    if (online != null) {
      return lastSignal(online);
    }
    if (db == null) {
      return Signal.OK;
    }
    synchronized (CHAR_ECONOMY_LOCK) {
      ConcurrentHashMap<Long, CharacterEconomyState> byChar = CHARACTER_ECONOMY_STATES.get(db);
      CharacterEconomyState state = byChar == null ? null : byChar.get(characterId);
      return state == null ? Signal.OK : state.lastSignal;
    }
  }

  public static boolean isWithinBounds(float[] pos) {
    if (!validPosition(pos)) {
      return false;
    }
    return SAFE_BOUNDS.includes(new Vec(pos[0], pos[1], pos[2]));
  }

  public static Signal recordUnauthorizedRebirth(Database db, Session session, float[] pos) {
    if (session == null) {
      return Signal.OK;
    }
    Signal bad = null;
    try {
      double distance = 1.0;
      float[] current = session.scenePosition();
      if (validPosition(current) && validPosition(pos)) {
        distance =
            Math.hypot(
                (double) pos[0] - current[0],
                Math.hypot((double) pos[1] - current[1], (double) pos[2] - current[2]));
      }
      bad = Signal.issue(Signal.Kind.DISCONTINUITY, 85, Math.max(1.0, distance), 0);
      SessionState state = stateOf(session);
      synchronized (state) {
        state.lastSignal = bad;
        state.lastMovementSignal = bad;
        state.lastMovementViolationMs = nextServerMs(state);
      }
      recordSignal(db, session, state, bad);
      return bad;
    } catch (Exception ex) {
      log.warn("[fairplay] unauthorized rebirth record failed: {}", ex.getMessage());
      return bad != null ? bad : Signal.OK;
    }
  }

  public static Signal recordGeometryViolation(Database db, Session session) {
    if (session == null) {
      return Signal.OK;
    }
    Signal bad = Signal.issue(Signal.Kind.GEOMETRY, 85, 1, 0);
    try {
      SessionState state = stateOf(session);
      synchronized (state) {
        state.lastSignal = bad;
        state.lastMovementSignal = bad;
        state.lastMovementViolationMs = nextServerMs(state);
      }
      recordSignal(db, session, state, bad);
      return bad;
    } catch (Exception ex) {
      log.warn("[fairplay] geometry violation record failed: {}", ex.getMessage());
      return bad;
    }
  }

  public static void recordWarp(Session session, float[] pos) {
    if (session == null || !validPosition(pos)) {
      return;
    }
    try {
      SessionState state = stateOf(session);
      synchronized (state) {
        MovementConsistencyValidator validator = movementOf(state, session);
        long nowMs = nextServerMs(state);
        Vec vec = new Vec(pos[0], pos[1], pos[2]);
        state.lastGroundedY = vec.y();
        state.continuousSlopeGainY = 0.0;
        validator.observe(
            nowMs,
            state.lastClientMs,
            vec,
            vec.y(),
            DEFAULT_AUTHORITY,
            MovementConsistencyValidator.Transition.WARP);
        if (state.telemetry != null) {
          resyncTelemetryState(
              state, vec.scale(TELEMETRY_POSITION_SCALE), Math.max(1L, nowMs) * 1_000_000L);
        }
        state.lastMovementSignal = Signal.OK;
      }
    } catch (Exception ex) {
      log.warn("[fairplay] warp baseline sync failed: {}", ex.getMessage());
    }
  }

  public static Signal checkPosition(Database db, Session session, float[] pos, long clientTsMs) {
    if (session == null) {
      return Signal.OK;
    }
    Signal signal = null;
    try {
      if (!validPosition(pos)) {
        return recordGeometryViolation(db, session);
      }
      SessionState state = stateOf(session);
      synchronized (state) {
        MovementConsistencyValidator validator = movementOf(state, session);
        long nowMs = nextServerMs(state);
        long clientMs = clientTsMs < 0L ? state.lastClientMs : clientTsMs;
        Vec vec = new Vec(pos[0], pos[1], pos[2]);
        Vec prevAccepted = validator.lastAccepted();
        double ground = Double.isNaN(state.lastGroundedY) ? vec.y() : state.lastGroundedY;
        MovementConsistencyValidator.Authority authority = resolveAuthority(state, nowMs);
        MovementConsistencyValidator.Transition transition = resolveTransition(state, nowMs);
        signal = validator.observe(nowMs, clientMs, vec, ground, authority, transition);
        if (signal.allowedEvent()
            && state.continuousSlopeGainY >= MAX_CONTINUOUS_SLOPE_GAIN_Y
            && vec.y() - ground > MAX_UNSUPPORTED_AIR_HEIGHT) {
          signal =
              Signal.issue(
                  Signal.Kind.FLIGHT, 60, vec.y(), ground + MAX_UNSUPPORTED_AIR_HEIGHT);
        }
        if (signal.allowedEvent()) {
          if (clientMs >= state.lastClientMs
              || MovementConsistencyValidator.isU32Wrap(state.lastClientMs, clientMs)) {
            state.lastClientMs = clientMs;
          }
          if (transition == MovementConsistencyValidator.Transition.BLINK) {
            state.lastGroundedY = vec.y();
          } else {
            updateGroundedY(state, prevAccepted, vec, ground);
          }
        } else {
          markHighRisk(state, nowMs);
        }
        if (telemetrySamplingEnabled() || state.highRisk) {
          Signal telemetrySignal = samplePositionTelemetry(session, state, vec, nowMs);
          if (!telemetrySignal.allowedEvent() && signal.allowedEvent()) {
            signal = telemetrySignal;
            markHighRisk(state, nowMs);
          }
        }
        state.lastSignal = signal;
        state.lastMovementSignal = signal;
        if (isMovementViolationSignal(signal)) {
          state.lastMovementViolationMs = nowMs;
        }
      }
      if (!signal.allowedEvent()) {
        recordSignal(db, session, state, signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] position check failed: {}", ex.getMessage());
      return signal != null ? signal : Signal.OK;
    }
  }

  public static Signal checkHeal(
      Database db, Session session, long serial, long deltaHp, boolean dead) {
    if (session == null || serial != (session.playerSerial() & 0xFFFFFFFFL)) {
      return Signal.OK;
    }
    Signal signal = null;
    try {
      SessionState state = stateOf(session);
      synchronized (state) {
        long nowMs = nextServerMs(state);
        signal = evaluateHeal(session, state, nowMs, deltaHp, dead);
        state.lastSignal = signal;
      }
      if (!signal.allowedEvent()) {
        recordSignal(db, session, state, signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] heal check failed: {}", ex.getMessage());
      return signal != null ? signal : Signal.OK;
    }
  }

  public static Signal checkMpDelta(Database db, Session session, int serial, int deltaMp) {
    if (session == null || serial != session.playerSerial() || deltaMp <= 0) {
      return Signal.OK;
    }
    Signal signal = null;
    try {
      SessionState state = stateOf(session);
      synchronized (state) {
        long nowMs = nextServerMs(state);
        signal = evaluateMp(session, state, nowMs, deltaMp);
        state.lastSignal = signal;
      }
      if (!signal.allowedEvent()) {
        recordSignal(db, session, state, signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] mp check failed: {}", ex.getMessage());
      return signal != null ? signal : Signal.OK;
    }
  }

  public static Signal checkSkillCast(
      Database db, Session session, int skillHash, long cooldownMs, long cost) {
    if (session == null) {
      return Signal.OK;
    }
    Signal signal = null;
    try {
      SessionState state = stateOf(session);
      synchronized (state) {
        long nowMs = nextServerMs(state);
        long safeCooldown = Math.max(0L, cooldownMs);
        long safeCost = Math.max(0L, cost);
        if (safeCost > state.combat.energy()) {
          state.combat.replenishEnergy(INITIAL_CAST_ENERGY);
        }
        long jitterMs = resolveCooldownJitterMs(safeCooldown);
        signal = state.combat.cast(skillHash, nowMs, safeCooldown, safeCost, jitterMs);
        if (signal.allowedEvent() && safeCooldown > 0L) {
          long readyUntil = saturatingAdd(nowMs, saturatingAdd(safeCooldown, jitterMs));
          state.combatExpiresAtMs = Math.max(state.combatExpiresAtMs, readyUntil);
        }
        state.lastSignal = signal;
      }
      if (!signal.allowedEvent()) {
        recordSignal(db, session, state, signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] skill cast check failed: {}", ex.getMessage());
      return signal != null ? signal : Signal.OK;
    }
  }

  private static long resolveCooldownJitterMs(long cooldownMs) {
    if (cooldownMs <= 0L) {
      return 0L;
    }
    long configured = DEFAULT_COOLDOWN_JITTER_MS;
    String raw = System.getProperty(COOLDOWN_JITTER_PROP);
    if (raw != null && !raw.isBlank()) {
      try {
        configured = Long.parseLong(raw.trim());
      } catch (NumberFormatException ignored) {
        configured = DEFAULT_COOLDOWN_JITTER_MS;
      }
    }
    return Math.min(Math.max(0L, configured), cooldownMs / 4L);
  }

  /**
   * Read-only protocol PHASE/RATE observation hook backed by
   * {@link EconomyAndProtocolValidator#message} using a server-incremented monotonic sequence.
   * Because the sequence is server-assigned, this overload validates scene/payload bounds
   * ({@code PHASE}) and frequency ({@code RATE}) only; call the 8-argument overload with a
   * client-supplied sequence number whenever replay/out-of-order {@code SEQUENCE} checks are
   * required.
   */
  public static Signal checkProtocolMessage(
      Database db,
      Session session,
      EconomyAndProtocolValidator.Scene actual,
      EconomyAndProtocolValidator.Scene required,
      long value,
      long maximum) {
    if (session == null) {
      return Signal.OK;
    }
    try {
      SessionState state = stateOf(session);
      Signal signal;
      synchronized (state) {
        long atMs = nextServerMs(state);
        long serial = ++state.protocolMessageSeq;
        signal = state.protocolPhaseRate.message(atMs, serial, actual, required, value, maximum);
        state.lastSignal = signal;
        if (!signal.allowedEvent()) {
          markHighRisk(state, atMs);
        }
      }
      if (!signal.allowedEvent()) {
        recordReadOnlyRiskSignal(db, session, state, ownerOf(session), accountOf(session), signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] protocol phase/rate check failed: {}", ex.getMessage());
      return Signal.OK;
    }
  }

  /**
   * Read-only protocol PHASE/SEQUENCE/RATE observation hook using a caller/client-supplied
   * monotonic {@code serial}. Non-OK signals are routed to {@link FairPlayRiskRegistry} without
   * blocking or mutating business state.
   */
  public static Signal checkProtocolMessage(
      Database db,
      Session session,
      long atMs,
      long serial,
      EconomyAndProtocolValidator.Scene actual,
      EconomyAndProtocolValidator.Scene required,
      long value,
      long maximum) {
    if (session == null) {
      return Signal.OK;
    }
    Signal signal = null;
    try {
      SessionState state = stateOf(session);
      synchronized (state) {
        signal = state.economy.message(atMs, serial, actual, required, value, maximum);
        state.lastSignal = signal;
        if (!signal.allowedEvent()) {
          markHighRisk(state, Math.max(0L, System.currentTimeMillis()));
        }
      }
      if (!signal.allowedEvent()) {
        recordReadOnlyRiskSignal(db, session, state, ownerOf(session), accountOf(session), signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] protocol message check failed: {}", ex.getMessage());
      return signal != null ? signal : Signal.OK;
    }
  }

  /**
   * Read-only currency consistency observation hook backed by
   * {@link EconomyAndProtocolValidator#currency}. Never modifies currency balances or transactions.
   */
  public static Signal auditCurrencyDelta(
      Database db,
      Session session,
      EconomyAndProtocolValidator.Source source,
      long before,
      long delta,
      long after) {
    if (session == null) {
      return Signal.OK;
    }
    SessionState state = stateOf(session);
    long atMs;
    synchronized (state) {
      atMs = nextServerMs(state);
    }
    return auditCurrencyDelta(db, session, atMs, source, before, delta, after);
  }

  public static Signal auditCurrencyDelta(
      Database db,
      Session session,
      long atMs,
      EconomyAndProtocolValidator.Source source,
      long before,
      long delta,
      long after) {
    if (session == null) {
      return Signal.OK;
    }
    Signal signal = null;
    try {
      SessionState state = stateOf(session);
      synchronized (state) {
        signal = state.economy.currency(atMs, source, before, delta, after);
        state.lastSignal = signal;
        if (!signal.allowedEvent()) {
          markHighRisk(state, Math.max(0L, System.currentTimeMillis()));
        }
      }
      if (!signal.allowedEvent()) {
        recordReadOnlyRiskSignal(db, session, state, ownerOf(session), accountOf(session), signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] currency audit failed: {}", ex.getMessage());
      return signal != null ? signal : Signal.OK;
    }
  }

  /**
   * Post-commit, read-only currency consistency observation hook keyed by {@code characterId}.
   * Reuses the active online {@link Session} validator when bound in {@link FairPlayBanStore},
   * or falls back to a lightweight per-character validator for offline settlements.
   */
  public static Signal auditCurrencyDelta(
      Database db,
      long characterId,
      EconomyAndProtocolValidator.Source source,
      long before,
      long delta,
      long after) {
    if (characterId <= 0L) {
      return Signal.OK;
    }
    Session online = FairPlayBanStore.findOnlineSession(db, characterId);
    if (online != null) {
      return auditCurrencyDelta(db, online, source, before, delta, after);
    }
    try {
      CharacterEconomyState charState = characterEconomyState(db, characterId);
      Signal signal;
      synchronized (charState) {
        long now = Math.max(0L, System.currentTimeMillis());
        charState.lastServerMs = Math.max(charState.lastServerMs, now);
        signal = charState.economy.currency(charState.lastServerMs, source, before, delta, after);
        charState.lastSignal = signal;
      }
      if (!signal.allowedEvent()) {
        recordReadOnlyRiskSignal(db, null, null, characterId, "", signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] offline currency audit failed charId={}: {}", characterId, ex.getMessage());
      return Signal.OK;
    }
  }

  private static CharacterEconomyState characterEconomyState(Database db, long characterId) {
    ConcurrentHashMap<Long, CharacterEconomyState> byChar;
    synchronized (CHAR_ECONOMY_LOCK) {
      byChar = CHARACTER_ECONOMY_STATES.computeIfAbsent(db, unused -> new ConcurrentHashMap<>());
    }
    return byChar.computeIfAbsent(characterId, unused -> new CharacterEconomyState());
  }

  /**
   * Read-only inventory OID collision audit backed by {@link EconomyAndProtocolValidator#inventory}.
   * Queries {@code character_inventory} plus held {@code MAIL} and {@code ESCROW} containers when
   * {@code other} is empty, without mutating any rows.
   */
  public static List<EconomyAndProtocolValidator.Collision> auditInventorySnapshot(Database db) {
    return auditInventorySnapshot(db, null, List.of());
  }

  public static List<EconomyAndProtocolValidator.Collision> auditInventorySnapshot(
      Database db, Session session) {
    return auditInventorySnapshot(db, session, List.of());
  }

  public static List<EconomyAndProtocolValidator.Collision> auditInventorySnapshot(
      Database db, Session session, Collection<EconomyAndProtocolValidator.Entry> other) {
    if (db == null) {
      return List.of();
    }
    if (session != null && session.characterId() <= 0) {
      log.warn(
          "[fairplay] inventory snapshot audit skipped for session {} without bound characterId={}",
          sessionKey(session),
          session.characterId());
      return List.of();
    }
    try (Connection conn = db.open()) {
      Collection<EconomyAndProtocolValidator.Entry> extra =
          (other == null || other.isEmpty()) ? loadHeldContainerEntries(conn) : other;
      if (session != null) {
        return auditCharacterInventory(db, conn, session, extra);
      }
      return auditGlobalInventory(db, conn, extra);
    } catch (Exception ex) {
      String scope = session == null ? "global" : "characterId=" + session.characterId();
      log.warn("[fairplay] inventory snapshot audit failed (scope={}): {}", scope, ex.getMessage());
      return List.of();
    }
  }

  private static List<EconomyAndProtocolValidator.Collision> auditCharacterInventory(
      Database db,
      Connection conn,
      Session session,
      Collection<EconomyAndProtocolValidator.Entry> extra)
      throws Exception {
    long targetCharId = session.characterId();
    List<EconomyAndProtocolValidator.Collision> collisions =
        EconomyAndProtocolValidator.inventoryForCharacter(conn, targetCharId, extra);
    if (collisions.isEmpty()) {
      return List.of();
    }
    SessionState state = stateOf(session);
    String account = accountOf(session);
    List<EconomyAndProtocolValidator.Collision> matched = new ArrayList<>(collisions.size());
    for (EconomyAndProtocolValidator.Collision collision : collisions) {
      if (collision.first().owner() != targetCharId && collision.second().owner() != targetCharId) {
        continue;
      }
      Signal signal = collision.signal();
      synchronized (state) {
        state.lastSignal = signal;
        markHighRisk(state, Math.max(0L, System.currentTimeMillis()));
      }
      recordReadOnlyRiskSignal(db, session, state, targetCharId, account, signal);
      matched.add(collision);
    }
    return List.copyOf(matched);
  }

  private static List<EconomyAndProtocolValidator.Collision> auditGlobalInventory(
      Database db, Connection conn, Collection<EconomyAndProtocolValidator.Entry> extra)
      throws Exception {
    List<EconomyAndProtocolValidator.Collision> collisions =
        EconomyAndProtocolValidator.inventory(conn, extra);
    if (collisions.isEmpty()) {
      return List.of();
    }
    for (EconomyAndProtocolValidator.Collision collision : collisions) {
      Signal signal = collision.signal();
      long firstOwner = collision.first().owner();
      long secondOwner = collision.second().owner();
      recordReadOnlyRiskSignal(db, null, null, firstOwner, "", signal);
      if (secondOwner != firstOwner) {
        recordReadOnlyRiskSignal(db, null, null, secondOwner, "", signal);
      }
    }
    return collisions;
  }

  public record TelemetryAuditSnapshot(
      ReviewFamily.Report report,
      int totalActiveStreams,
      int truncatedStreams,
      int truncatedPriorityStreams,
      long totalDroppedFrames,
      long totalExtremeJumpRejections) {}

  private static List<EconomyAndProtocolValidator.Entry> loadHeldContainerEntries(Connection conn)
      throws SQLException {
    List<EconomyAndProtocolValidator.Entry> entries = new ArrayList<>();
    if (tableExists(conn, "mail_attachments") && tableExists(conn, "track2_mail")) {
      try (PreparedStatement stmt =
              conn.prepareStatement(
                  "SELECT a.attach_id, m.owner, a.item_uid "
                      + "FROM mail_attachments a JOIN track2_mail m ON m.id = a.mail_id "
                      + "WHERE a.state='HELD' AND a.item_uid <> 0");
          ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          long rowId = rs.getLong(1);
          long owner = rs.getLong(2);
          long itemUid = rs.getLong(3);
          if (owner > 0L && itemUid != 0L) {
            entries.add(
                new EconomyAndProtocolValidator.Entry(
                    itemUid,
                    new EconomyAndProtocolValidator.Position(
                        owner, EconomyAndProtocolValidator.Container.MAIL, rowId)));
          }
        }
      }
    }
    if (tableExists(conn, "trade_escrow_items")) {
      try (PreparedStatement stmt =
              conn.prepareStatement(
                  "SELECT escrow_id, owner_id, item_uid "
                      + "FROM trade_escrow_items WHERE state='HELD' AND item_uid <> 0");
          ResultSet rs = stmt.executeQuery()) {
        while (rs.next()) {
          long rowId = rs.getLong(1);
          long owner = rs.getLong(2);
          long itemUid = rs.getLong(3);
          if (owner > 0L && itemUid != 0L) {
            entries.add(
                new EconomyAndProtocolValidator.Entry(
                    itemUid,
                    new EconomyAndProtocolValidator.Position(
                        owner, EconomyAndProtocolValidator.Container.ESCROW, rowId)));
          }
        }
      }
    }
    return entries;
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement stmt =
        conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      stmt.setString(1, tableName);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next();
      }
    }
  }

  /**
   * Submits one telemetry sample into the session's {@link ObservationStream}. Useful for
   * high-risk session sampling or offline replay review without altering gameplay decisions.
   */
  public static Optional<MotionFilter.Innovation> recordTelemetrySample(
      Session session, MotionFilter.Frame frame, ObservationStream.Window sample) {
    if (session == null || frame == null || sample == null) {
      return Optional.empty();
    }
    try {
      SessionState state = stateOf(session);
      Signal anomalySignal = null;
      Optional<MotionFilter.Innovation> result = Optional.empty();
      synchronized (state) {
        long nowMs = System.currentTimeMillis();
        long epochNanos = Math.max(0L, frame.eventNanos() - 16_666_667L);
        if (state.telemetry == null) {
          ObservationStream retained = takeAccountTelemetry(session, nowMs);
          if (retained != null) {
            retained.resyncFilter(frame.measured(), Vec.ZERO, epochNanos);
            state.telemetry = retained;
          } else {
            state.telemetry =
                new ObservationStream(
                    defaultCalibration(), TELEMETRY_DYNAMICS, frame.measured(), Vec.ZERO, epochNanos);
          }
        } else if (state.telemetry.monitor().observations() >= SequentialMonitor.HORIZON) {
          if (state.telemetry.monitor().review()) {
            markHighRisk(state, nowMs);
          }
          archiveReviewedMonitor(state.telemetry.monitor().snapshot(), nowMs);
          state.telemetry =
              new ObservationStream(
                  defaultCalibration(), TELEMETRY_DYNAMICS, frame.measured(), Vec.ZERO, epochNanos);
        }
        try {
          result = state.telemetry.add(frame, sample);
        } catch (ArithmeticException ex) {
          recordExtremeMotion(
              state, sample.interval(), sample.damageRate(), sample.goldRate(), ex);
          handleExtremeMotionException(state, frame.measured(), frame.eventNanos(), ex);
          anomalySignal = recordTelemetryArithmeticAnomaly(state, ex);
        }
      }
      if (anomalySignal != null) {
        recordSignal(null, session, state, anomalySignal);
      }
      return result;
    } catch (Exception ex) {
      log.debug("[fairplay] telemetry sample skipped: {}", ex.getMessage());
      return Optional.empty();
    }
  }

  /**
   * Identity-free aggregate telemetry review over currently active sampled session streams via
   * immutable {@link SequentialMonitor.Trace} snapshots captured under each session's lock via
   * {@link FairPlayEnforcementEngine#reviewTelemetryTraces(List)}.
   */
  public static ReviewFamily.Report reviewActiveTelemetry() {
    return reviewActiveTelemetryDetailed().report();
  }

  /**
   * Captures immutable per-session {@link SequentialMonitor.Trace} snapshots under each session
   * lock (including retained/archived streams), prioritizes high-risk/review-flagged streams when
   * exceeding {@link SequentialMonitor#MAX_PLAYERS}, and returns the BH/BY report with truncation
   * and drop metrics.
   */
  public static TelemetryAuditSnapshot reviewActiveTelemetryDetailed() {
    long nowMs = System.currentTimeMillis();
    Set<SequentialMonitor> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    List<List<SequentialMonitor.Trace>> priorityTraces = new ArrayList<>();
    List<List<SequentialMonitor.Trace>> regularTraces = new ArrayList<>();
    long totalDroppedFrames = 0L;
    long totalExtremeJumpRejections = 0L;
    for (SessionState state : STATES.values()) {
      synchronized (state) {
        totalExtremeJumpRejections += state.telemetryExtremeJumps;
        if (state.telemetry != null) {
          totalDroppedFrames += state.telemetry.droppedFrames();
          SequentialMonitor monitor = state.telemetry.monitor();
          if (monitor.observations() > 0 && seen.add(monitor)) {
            boolean priority = state.highRisk || monitor.review();
            (priority ? priorityTraces : regularTraces).add(monitor.snapshot().traces());
          }
        }
      }
    }
    collectRetainedMonitorSnapshots(nowMs, seen, priorityTraces, regularTraces);
    collectArchivedMonitorSnapshots(nowMs, seen, priorityTraces);
    int totalActiveStreams = priorityTraces.size() + regularTraces.size();
    if (totalActiveStreams == 0) {
      ReviewFamily.Report emptyReport = new ReviewFamily.Report(0, 0, 0, 0, 0, 0);
      logTelemetryAuditSummary(
          emptyReport, 0, 0, 0, 0, totalDroppedFrames, totalExtremeJumpRejections);
      return new TelemetryAuditSnapshot(
          emptyReport, 0, 0, 0, totalDroppedFrames, totalExtremeJumpRejections);
    }
    int priorityLimit = Math.min(priorityTraces.size(), SequentialMonitor.MAX_PLAYERS);
    int regularLimit =
        Math.min(regularTraces.size(), SequentialMonitor.MAX_PLAYERS - priorityLimit);
    List<List<SequentialMonitor.Trace>> selected = new ArrayList<>(priorityLimit + regularLimit);
    for (int i = 0; i < priorityLimit; i++) {
      selected.add(priorityTraces.get(i));
    }
    for (int i = 0; i < regularLimit; i++) {
      selected.add(regularTraces.get(i));
    }
    int truncatedStreams = totalActiveStreams - selected.size();
    int truncatedPriorityStreams = priorityTraces.size() - priorityLimit;
    ReviewFamily.Report report = FairPlayEnforcementEngine.reviewTelemetryTraces(selected);
    logTelemetryAuditSummary(
        report,
        totalActiveStreams,
        selected.size(),
        truncatedStreams,
        truncatedPriorityStreams,
        totalDroppedFrames,
        totalExtremeJumpRejections);
    return new TelemetryAuditSnapshot(
        report,
        totalActiveStreams,
        truncatedStreams,
        truncatedPriorityStreams,
        totalDroppedFrames,
        totalExtremeJumpRejections);
  }

  private static void logTelemetryAuditSummary(
      ReviewFamily.Report report,
      int totalActiveStreams,
      int sampledStreams,
      int truncatedStreams,
      int truncatedPriorityStreams,
      long totalDroppedFrames,
      long totalExtremeJumpRejections) {
    if (truncatedStreams > 0) {
      log.warn(
          "[fairplay] telemetry audit truncated active streams: totalActive={}, sampled={},"
              + " truncated={}, truncatedPriority={} (priority-biased sample, not full-population"
              + " denominator)",
          totalActiveStreams,
          sampledStreams,
          truncatedStreams,
          truncatedPriorityStreams);
    }
    if (totalExtremeJumpRejections > 0L) {
      log.warn(
          "[fairplay] telemetry audit summary: activeStreams={}, reviewStreams={},"
              + " droppedFrames={}, extremeJumpRejections={}",
          totalActiveStreams,
          report.reviewStreams(),
          totalDroppedFrames,
          totalExtremeJumpRejections);
    } else if (totalDroppedFrames > 0L) {
      log.info(
          "[fairplay] telemetry audit summary: activeStreams={}, reviewStreams={},"
              + " droppedFrames={}, extremeJumpRejections={}",
          totalActiveStreams,
          report.reviewStreams(),
          totalDroppedFrames,
          totalExtremeJumpRejections);
    }
  }

  private static MonitorCandidate snapshotMonitorCandidate(SessionState state) {
    synchronized (state) {
      if (state.telemetry == null) {
        return null;
      }
      SequentialMonitor monitor = state.telemetry.monitor();
      if (monitor.observations() <= 0) {
        return null;
      }
      double minP = 1.0;
      int maxStat = Integer.MIN_VALUE;
      for (SequentialMonitor.Trace trace : monitor.traces()) {
        minP = Math.min(minP, trace.p());
        maxStat = Math.max(maxStat, Math.max(trace.wald(), trace.page()));
      }
      return new MonitorCandidate(monitor, monitor.review(), minP, maxStat, state.highRisk);
    }
  }

  private static Signal evaluateHeal(
      Session session, SessionState state, long nowMs, long deltaHp, boolean dead) {
    if (dead || deltaHp <= 0L) {
      return CombatConsistencyValidator.health(0L, Math.max(1L, deltaHp), 0L, 0L, 0L, 0L, 0L);
    }
    double maxHp = session.actorStatusValues().getOrDefault("MaxHp", 0.0);
    double curHp = session.combatPlayerHp();
    if (!Double.isFinite(maxHp) || !Double.isFinite(curHp)) {
      return CombatConsistencyValidator.health(0L, deltaHp, 0L, 0L, 0L, 0L, 0L);
    }
    if (maxHp <= 0.0) {
      return Signal.OK;
    }
    if (curHp <= 0.0) {
      return CombatConsistencyValidator.health(0L, deltaHp, 0L, 0L, 0L, 0L, 0L);
    }
    long maxAllowed = Math.max(1L, Math.round(maxHp * MAX_SINGLE_HEAL_RATIO));
    if (deltaHp > maxAllowed) {
      long cur = Math.round(curHp);
      long expected = Math.min(Math.round(maxHp), cur + maxAllowed);
      return CombatConsistencyValidator.health(
          expected, expected + (deltaHp - maxAllowed), 0L, 0L, 0L, 0L, 0L);
    }
    return evaluateRecoveryWindow(state.healWindow, nowMs, deltaHp, maxHp, Signal.Kind.HP, 85);
  }

  private static Signal evaluateMp(Session session, SessionState state, long nowMs, int deltaMp) {
    double maxMp = session.actorStatusValues().getOrDefault("MaxMp", 0.0);
    double curMp = session.combatPlayerMp();
    if (!Double.isFinite(maxMp) || !Double.isFinite(curMp)) {
      return Signal.issue(Signal.Kind.RESOURCE, 65, deltaMp, 0);
    }
    if (maxMp <= 0.0) {
      return Signal.OK;
    }
    if (curMp < 0.0) {
      return Signal.issue(Signal.Kind.RESOURCE, 65, deltaMp, 0);
    }
    long maxAllowed = Math.max(1L, Math.round(maxMp * MAX_SINGLE_MP_RATIO));
    if (deltaMp > maxAllowed) {
      return Signal.issue(Signal.Kind.RESOURCE, 65, deltaMp, maxAllowed);
    }
    return evaluateRecoveryWindow(state.mpWindow, nowMs, deltaMp, maxMp, Signal.Kind.RESOURCE, 65);
  }

  private static Signal evaluateRecoveryWindow(
      RecoveryWindow window,
      long nowMs,
      long delta,
      double maxPool,
      Signal.Kind kind,
      int weight) {
    window.prune(nowMs);
    long burstCap = Math.max(1L, Math.round(maxPool * MAX_BURST_RECOVERY_RATIO));
    long projectedBurst = saturatingAdd(window.burstSum(nowMs), delta);
    if (projectedBurst > burstCap) {
      return Signal.issue(kind, weight, projectedBurst, burstCap);
    }
    long longCap = Math.max(1L, Math.round(maxPool * MAX_LONG_RECOVERY_RATIO));
    long projectedLong = saturatingAdd(window.longSum(), delta);
    if (projectedLong > longCap) {
      return Signal.issue(kind, weight, projectedLong, longCap);
    }
    window.record(nowMs, delta);
    return Signal.OK;
  }

  private static long saturatingAdd(long a, long b) {
    if (a > Long.MAX_VALUE - b) {
      return Long.MAX_VALUE;
    }
    return a + b;
  }

  private static void recordSignal(
      Database db, Session session, SessionState state, Signal signal) {
    if (signal == null || signal.allowedEvent()) {
      return;
    }
    try {
      long owner = ownerOf(session);
      long nowMs;
      synchronized (state) {
        nowMs = nextDecisionMs(state);
        markHighRisk(state, nowMs);
      }
      if (db == null) {
        var decision =
            new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard())
                .assessMonotonic(owner, nowMs, signal);
        SessionObservations.add(null, decision);
        return;
      }
      var engine = FairPlayRiskRegistry.engineFor(db, session.account(), owner, policyFor(db));
      FairPlayEnforcementEngine.Decision decision = engine.assessMonotonic(owner, nowMs, signal);
      FairPlayRiskRegistry.persist(db, session.account(), owner, engine);
      boolean enforceBan =
          Boolean.getBoolean("jfzr.p9.fairplayEnforce")
              && ServerTuning.factor(db, "enforce") >= 0.5;
      String remoteIp = extractRemoteIp(session);
      enforceOrFallback(db, session, owner, decision, remoteIp, enforceBan);
    } catch (Exception ex) {
      long count = SIGNAL_RECORD_FAILURES.incrementAndGet();
      log.warn(
          "[fairplay] signal recording error (count={}): {}", count, ex.getMessage());
    }
  }

  private static void enforceOrFallback(
      Database db,
      Session session,
      long owner,
      FairPlayEnforcementEngine.Decision decision,
      String remoteIp,
      boolean enforceBan) {
    try {
      long banId =
          FairPlayBanStore.enforceDecision(
              db, null, decision, session.account(), remoteIp, enforceBan);
      if (banId > 0) {
        kickSession(session);
      } else {
        maybeIssueCaptcha(db, session, decision);
      }
    } catch (Exception failure) {
      long count = SIGNAL_RECORD_FAILURES.incrementAndGet();
      if (enforceBan && isKickGrade(decision.grade())) {
        log.error(
            "[fairplay] ban store write failed during {} enforcement (account={}, owner={}, count={}); enforcing fail-closed disconnect: {}",
            decision.grade(),
            accountOf(session),
            owner,
            count,
            failure.getMessage(),
            failure);
        kickSession(session);
      } else {
        log.warn(
            "[fairplay] report enforcement fallback to observation (count={}): {}",
            count,
            failure.getMessage());
      }
      SessionObservations.add(db, decision);
    }
  }

  private static void revokeAndClose(Session session) {
    session.revoke();
    if (session.channel() != null) {
      session.channel().close();
    }
  }

  private static boolean isKickGrade(FairPlayEnforcementEngine.Grade grade) {
    return grade == FairPlayEnforcementEngine.Grade.QUARANTINE
        || grade == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND;
  }

  private static void kickSession(Session session) {
    session.revoke();
    if (session.channel() != null) {
      try {
        session.channel().close();
      } catch (Exception closeFailure) {
        log.warn("[fairplay] session channel close failed: {}", closeFailure.getMessage());
      }
    }
  }

  public static String extractRemoteIp(Session session) {
    if (session == null || session.channel() == null) {
      return "";
    }
    var addr = session.channel().remoteAddress();
    if (addr instanceof InetSocketAddress isa && isa.getAddress() != null) {
      return isa.getAddress().getHostAddress();
    }
    return "";
  }

  private static void recordReadOnlyRiskSignal(
      Database db,
      Session session,
      SessionState state,
      long owner,
      String account,
      Signal signal) {
    if (signal == null || signal.allowedEvent()) {
      return;
    }
    try {
      long safeOwner = owner > 0 ? owner : 1L;
      String safeAccount = account == null ? "" : account;
      FairPlayEnforcementEngine.Decision decision;
      if (db != null) {
        var engine =
            FairPlayRiskRegistry.engineFor(db, safeAccount, safeOwner, policyFor(db));
        decision = engine.assessMonotonic(safeOwner, System.currentTimeMillis(), signal);
        FairPlayRiskRegistry.persist(db, safeAccount, safeOwner, engine);
        try {
          FairPlayBanStore.enforceDecision(db, null, decision, safeAccount, "", false);
        } catch (Exception failure) {
          long count = SIGNAL_RECORD_FAILURES.incrementAndGet();
          log.warn(
              "[fairplay] read-only evidence fallback to observation (count={}): {}",
              count,
              failure.getMessage());
          SessionObservations.add(db, decision);
        }
        maybeIssueCaptcha(db, session, decision);
        return;
      }
      if (state != null) {
        synchronized (state) {
          decision = state.scorer.assessMonotonic(safeOwner, nextDecisionMs(state), signal);
        }
      } else {
        decision =
            new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard())
                .assessMonotonic(safeOwner, System.currentTimeMillis(), signal);
      }
      SessionObservations.add(null, decision);
    } catch (Exception ex) {
      long count = SIGNAL_RECORD_FAILURES.incrementAndGet();
      log.warn(
          "[fairplay] read-only signal recording error (count={}): {}", count, ex.getMessage());
    }
  }

  private static void maybeIssueCaptcha(
      Database db, Session session, FairPlayEnforcementEngine.Decision decision) {
    if (db == null || session == null || decision == null) {
      return;
    }
    if (decision.grade().ordinal() < FairPlayEnforcementEngine.Grade.CORRECT.ordinal()) {
      return;
    }
    Consumer<Session> issuer = CAPTCHA_ISSUERS.get(db);
    if (issuer == null) {
      return;
    }
    try {
      issuer.accept(session);
    } catch (RuntimeException failure) {
      log.warn("[fairplay] captcha challenge issuance failed: {}", failure.getMessage());
    }
  }

  private static Signal recordTelemetryArithmeticAnomaly(
      SessionState state, ArithmeticException ex) {
    state.telemetryAnomalyCount++;
    markHighRisk(state, Math.max(0L, System.currentTimeMillis()));
    Signal anomaly =
        Signal.issue(Signal.Kind.DISCONTINUITY, 85, state.telemetryAnomalyCount, 0);
    state.lastSignal = anomaly;
    log.warn(
        "[fairplay] position telemetry filter anomaly escalated to DISCONTINUITY (count={}): {}",
        state.telemetryAnomalyCount,
        ex.getMessage());
    return anomaly;
  }

  private static Signal samplePositionTelemetry(
      Session session, SessionState state, Vec pos, long serverMs) {
    long nowMs = Math.max(1L, serverMs);
    long nowNanos = nowMs * 1_000_000L;
    long eventNanos = nowNanos;
    long receiptNanos = nowNanos;
    try {
      Vec scaledPos = pos.scale(TELEMETRY_POSITION_SCALE);
      if (state.telemetry == null) {
        ObservationStream retained = takeAccountTelemetry(session, nowMs);
        if (retained != null) {
          state.telemetry = retained;
          resyncTelemetryState(state, scaledPos, nowNanos);
          return Signal.OK;
        }
        startNewTelemetryEpoch(state, scaledPos, nowNanos);
      } else if (state.telemetry.monitor().observations() >= SequentialMonitor.HORIZON) {
        if (state.telemetry.monitor().review()) {
          markHighRisk(state, nowMs);
        }
        archiveReviewedMonitor(state.telemetry.monitor(), nowMs);
        startNewTelemetryEpoch(state, scaledPos, nowNanos);
      } else if (state.telemetryLastEventNanos <= 0L
          || (nowNanos - state.telemetryLastEventNanos) > 1_900_000_000L) {
        resyncTelemetryState(state, scaledPos, nowNanos);
        return Signal.OK;
      }
      eventNanos = Math.max(state.telemetryLastEventNanos + 16_666_667L, nowNanos);
      receiptNanos = Math.max(state.telemetryLastReceiptNanos, eventNanos);
      long seq = ++state.telemetrySeq;
      MotionFilter.Frame frame =
          new MotionFilter.Frame(seq, eventNanos, receiptNanos, 20.0, scaledPos, Vec.ZERO);
      state.telemetry.observeMotionOnly(frame);
      state.telemetryLastEventNanos = eventNanos;
      state.telemetryLastReceiptNanos = receiptNanos;
      return Signal.OK;
    } catch (ArithmeticException ex) {
      double intervalSec = Math.max(0.016, (eventNanos - state.telemetryLastEventNanos) * 1e-9);
      state.telemetryLastEventNanos = Math.max(state.telemetryLastEventNanos, eventNanos);
      state.telemetryLastReceiptNanos = Math.max(state.telemetryLastReceiptNanos, receiptNanos);
      recordExtremeMotion(state, intervalSec, 0.0, 0.0, ex);
      return recordTelemetryArithmeticAnomaly(state, ex);
    } catch (IllegalArgumentException ex) {
      state.telemetryAnomalyCount++;
      state.telemetryLastEventNanos = Math.max(state.telemetryLastEventNanos, eventNanos);
      state.telemetryLastReceiptNanos = Math.max(state.telemetryLastReceiptNanos, receiptNanos);
      log.warn(
          "[fairplay] position telemetry anomaly (count={}): {}",
          state.telemetryAnomalyCount,
          ex.getMessage());
      return Signal.OK;
    } catch (RuntimeException ex) {
      state.telemetryAnomalyCount++;
      log.warn(
          "[fairplay] position telemetry sampling error (count={}): {}",
          state.telemetryAnomalyCount,
          ex.getMessage());
      return Signal.OK;
    }
  }

  private static void startNewTelemetryEpoch(SessionState state, Vec pos, long nowNanos) {
    long epochNanos = Math.max(0L, nowNanos - 16_666_667L);
    state.telemetry =
        new ObservationStream(
            defaultCalibration(), TELEMETRY_DYNAMICS, pos, Vec.ZERO, epochNanos);
    resetTelemetryCursor(state, epochNanos);
  }

  private static void resetTelemetryCursor(SessionState state, long epochNanos) {
    state.telemetrySeq = 0L;
    state.telemetryLastEventNanos = epochNanos;
    state.telemetryLastReceiptNanos = epochNanos;
  }

  private static void resyncTelemetryState(SessionState state, Vec pos, long nowNanos) {
    long epochNanos = Math.max(0L, nowNanos - 16_666_667L);
    state.telemetry.resetMotionEpoch(pos, Vec.ZERO, epochNanos);
    resetTelemetryCursor(state, epochNanos);
  }

  private static String telemetryAccountKey(Session session) {
    if (session == null) {
      return "session:anonymous";
    }
    String account = accountOf(session);
    long characterId = session.characterId();
    if (!account.isBlank() || characterId > 0L) {
      return FairPlayRiskRegistry.identityKey(account, characterId);
    }
    return "session:" + sessionKey(session);
  }

  private static ObservationStream takeAccountTelemetry(Session session, long nowMs) {
    String key = telemetryAccountKey(session);
    synchronized (ACCOUNT_TELEMETRY) {
      evictAccountTelemetryLocked(nowMs, false);
      RetainedStream retained = ACCOUNT_TELEMETRY.remove(key);
      if (retained == null || nowMs - retained.updatedAtMs > TELEMETRY_RETENTION_TTL_MS) {
        return null;
      }
      if (retained.stream.monitor().observations() >= SequentialMonitor.HORIZON) {
        return null;
      }
      return retained.stream;
    }
  }

  private static void retainAccountTelemetry(String key, ObservationStream stream, long nowMs) {
    synchronized (ACCOUNT_TELEMETRY) {
      evictAccountTelemetryLocked(nowMs, true);
      ACCOUNT_TELEMETRY.put(key, new RetainedStream(stream, nowMs));
    }
  }

  private static void evictAccountTelemetryLocked(long nowMs, boolean makeRoom) {
    var it = ACCOUNT_TELEMETRY.entrySet().iterator();
    while (it.hasNext()) {
      RetainedStream entry = it.next().getValue();
      boolean expired = nowMs - entry.updatedAtMs > TELEMETRY_RETENTION_TTL_MS;
      boolean overflow = makeRoom && ACCOUNT_TELEMETRY.size() >= TELEMETRY_RETENTION_MAX_ENTRIES;
      if (expired || overflow) {
        it.remove();
      } else {
        break;
      }
    }
  }

  private static void archiveReviewedMonitor(SequentialMonitor monitor, long nowMs) {
    if (monitor == null || !monitor.review()) {
      return;
    }
    long expiresAtMs = nowMs + TELEMETRY_RETENTION_TTL_MS;
    synchronized (ARCHIVED_REVIEW_MONITORS) {
      evictArchivedMonitorsLocked(nowMs, true);
      ARCHIVED_REVIEW_MONITORS.remove(monitor);
      ARCHIVED_REVIEW_MONITORS.put(monitor, new ArchivedMonitor(monitor, expiresAtMs));
    }
  }

  private static void evictArchivedMonitorsLocked(long nowMs, boolean makeRoom) {
    var it = ARCHIVED_REVIEW_MONITORS.entrySet().iterator();
    while (it.hasNext()) {
      ArchivedMonitor entry = it.next().getValue();
      boolean expired = entry.expiresAtMs <= nowMs;
      boolean overflow =
          makeRoom && ARCHIVED_REVIEW_MONITORS.size() >= TELEMETRY_RETENTION_MAX_ENTRIES;
      if (expired || overflow) {
        it.remove();
      } else {
        break;
      }
    }
  }

  private static void collectActiveMonitorSnapshots(
      Set<SequentialMonitor> seen,
      List<List<SequentialMonitor.Trace>> reviewed,
      List<List<SequentialMonitor.Trace>> normal) {
    for (SessionState state : STATES.values()) {
      synchronized (state) {
        if (state.telemetry == null) {
          continue;
        }
        SequentialMonitor monitor = state.telemetry.monitor();
        if (monitor.observations() > 0 && seen.add(monitor)) {
          (monitor.review() ? reviewed : normal).add(monitor.traces());
        }
      }
    }
  }

  private static void collectRetainedMonitorSnapshots(
      long nowMs,
      Set<SequentialMonitor> seen,
      List<List<SequentialMonitor.Trace>> reviewed,
      List<List<SequentialMonitor.Trace>> normal) {
    synchronized (ACCOUNT_TELEMETRY) {
      evictAccountTelemetryLocked(nowMs, false);
      for (RetainedStream retained : ACCOUNT_TELEMETRY.values()) {
        SequentialMonitor monitor = retained.stream.monitor();
        if (monitor.observations() > 0 && seen.add(monitor)) {
          (monitor.review() ? reviewed : normal).add(monitor.traces());
        }
      }
    }
  }

  private static void collectArchivedMonitorSnapshots(
      long nowMs,
      Set<SequentialMonitor> seen,
      List<List<SequentialMonitor.Trace>> reviewed) {
    synchronized (ARCHIVED_REVIEW_MONITORS) {
      evictArchivedMonitorsLocked(nowMs, false);
      for (ArchivedMonitor archived : ARCHIVED_REVIEW_MONITORS.values()) {
        SequentialMonitor monitor = archived.monitor;
        if (monitor.observations() > 0 && seen.add(monitor)) {
          reviewed.add(monitor.traces());
        }
      }
    }
  }

  private static MovementConsistencyValidator.Authority resolveAuthority(
      SessionState state, long nowMs) {
    if (state.mobilityExpiresAtMs <= 0L) {
      return DEFAULT_AUTHORITY;
    }
    if (nowMs > state.mobilityExpiresAtMs) {
      clearMobilityState(state);
      return DEFAULT_AUTHORITY;
    }
    return state.mobilityAuthority == null ? DEFAULT_AUTHORITY : state.mobilityAuthority;
  }

  private static MovementConsistencyValidator.Transition resolveTransition(
      SessionState state, long nowMs) {
    if (state.mobilityExpiresAtMs <= 0L) {
      return MovementConsistencyValidator.Transition.NONE;
    }
    if (nowMs > state.mobilityExpiresAtMs) {
      clearMobilityState(state);
      return MovementConsistencyValidator.Transition.NONE;
    }
    return state.mobilityTransition == null
        ? MovementConsistencyValidator.Transition.NONE
        : state.mobilityTransition;
  }

  private static void recordExtremeMotion(
      SessionState state,
      double intervalSec,
      double damageRate,
      double goldRate,
      ArithmeticException ex) {
    markHighRisk(state, Math.max(0L, System.currentTimeMillis()));
    long count = ++state.telemetryExtremeJumps;
    if (state.telemetry != null
        && state.telemetry.monitor().observations() < SequentialMonitor.HORIZON) {
      state.telemetry
          .monitor()
          .addExtremeMotion(defaultCalibration().profession(), intervalSec, damageRate, goldRate);
    }
    if (count == 1L || count == 10L || count % 50L == 0L) {
      log.warn(
          "[fairplay] extreme motion rejected by EKF (count={}): {}", count, ex.getMessage());
    }
  }

  private static void resetTelemetryClock(SessionState state, long epochNanos) {
    resetTelemetryCursor(state, epochNanos);
  }

  private static void archiveIfReviewed(SessionState state) {
    if (state == null || state.telemetry == null || !state.telemetry.monitor().review()) {
      return;
    }
    archiveReviewedMonitor(state.telemetry.monitor().snapshot(), System.currentTimeMillis());
  }

  private static void handleExtremeMotionException(
      SessionState state, Vec pos, long nowNanos, ArithmeticException ex) {
    log.debug("[fairplay] extreme motion telemetry anomaly recorded: {}", ex.getMessage());
    if (state.telemetry == null) {
      return;
    }
    long safeNowNanos = Math.max(0L, nowNanos);
    if (state.telemetry.monitor().observations() >= SequentialMonitor.HORIZON) {
      archiveIfReviewed(state);
      long epochNanos = Math.max(0L, safeNowNanos - 16_666_667L);
      state.telemetry =
          new ObservationStream(defaultCalibration(), TELEMETRY_DYNAMICS, pos, Vec.ZERO, epochNanos);
    }
    state.telemetry.recordExtremeMotionTail();
    state.telemetry.resetMotionEpoch(pos, Vec.ZERO, safeNowNanos);
    resetTelemetryClock(state, safeNowNanos);
  }

  private static SplitCalibration defaultCalibration() {
    SplitCalibration cached = defaultTelemetryCalibration;
    if (cached != null) {
      return cached;
    }
    synchronized (FairPlayReportBridge.class) {
      if (defaultTelemetryCalibration == null) {
        SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("default");
        int innerSpan = SplitCalibration.SIZE - 2 * SplitCalibration.TAIL_RANK + 1;
        for (int i = 0; i < SplitCalibration.SIZE; i++) {
          double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
          trainer.add(
              new SplitCalibration.Reading(
                  calibratedMotion(i), calibratedInterval(i), u * 5000.0, u * 1000.0));
        }
        defaultTelemetryCalibration = trainer.freeze();
      }
      return defaultTelemetryCalibration;
    }
  }

  private static double calibratedMotion(int index) {
    int lowIndex = SplitCalibration.TAIL_RANK - 1;
    int highIndex = SplitCalibration.SIZE - SplitCalibration.TAIL_RANK;
    if (index <= lowIndex) {
      return 0.0;
    }
    return ((index - lowIndex) / (double) (highIndex - lowIndex)) * 10.0;
  }

  private static double calibratedInterval(int index) {
    int lowIndex = SplitCalibration.TAIL_RANK - 1;
    int highIndex = SplitCalibration.SIZE - SplitCalibration.TAIL_RANK;
    if (index < lowIndex) {
      return 0.001 + (index / (double) lowIndex) * 0.015;
    }
    if (index <= highIndex) {
      return 0.016 + ((index - lowIndex) / (double) (highIndex - lowIndex)) * (2.0 - 0.016);
    }
    return 2.0 + ((index - highIndex) / (double) (SplitCalibration.SIZE - 1 - highIndex)) * 0.5;
  }

  private static String accountOf(Session session) {
    return session == null || session.account() == null ? "" : session.account();
  }

  public static FairPlayEnforcementEngine.Policy policyFor(Database db) {
    if (db == null) {
      return FairPlayEnforcementEngine.Policy.standard();
    }
    double observe = Double.NaN;
    double correct = Double.NaN;
    double quarantine = Double.NaN;
    double suspend = Double.NaN;
    for (int attempt = 0; attempt < POLICY_READ_MAX_ATTEMPTS; attempt++) {
      try {
        observe = ServerTuning.factor(db, "observe");
        correct = ServerTuning.factor(db, "correct");
        quarantine = ServerTuning.factor(db, "quarantine");
        suspend = ServerTuning.factor(db, "suspend");
      } catch (Exception ex) {
        log.warn("[fairplay] policy threshold read error on attempt {}: {}", attempt + 1, ex.getMessage());
        continue;
      }
      if (isValidPolicyThresholds(observe, correct, quarantine, suspend)) {
        FairPlayEnforcementEngine.Policy policy =
            new FairPlayEnforcementEngine.Policy(observe, correct, quarantine, suspend, 30000);
        LAST_VALID_POLICIES.put(db, policy);
        return policy;
      }
    }
    FairPlayEnforcementEngine.Policy cached = LAST_VALID_POLICIES.get(db);
    FairPlayEnforcementEngine.Policy fallback =
        cached != null ? cached : FairPlayEnforcementEngine.Policy.standard();
    log.warn(
        "[fairplay] non-monotonic policy thresholds after {} attempts (observe={}, correct={}, quarantine={}, suspend={}); falling back to {}",
        POLICY_READ_MAX_ATTEMPTS,
        observe,
        correct,
        quarantine,
        suspend,
        cached != null ? "cached-policy" : "standard-policy");
    return fallback;
  }

  public static FairPlayEnforcementEngine.Policy resolvePolicy(
      DoubleSupplier observeReader,
      DoubleSupplier correctReader,
      DoubleSupplier quarantineReader,
      DoubleSupplier suspendReader) {
    for (int attempt = 0; attempt < POLICY_READ_MAX_ATTEMPTS; attempt++) {
      try {
        double watch = observeReader.getAsDouble();
        double correct = correctReader.getAsDouble();
        double quarantine = quarantineReader.getAsDouble();
        double suspend = suspendReader.getAsDouble();
        if (isValidPolicyThresholds(watch, correct, quarantine, suspend)) {
          return new FairPlayEnforcementEngine.Policy(watch, correct, quarantine, suspend, 30000);
        }
      } catch (RuntimeException ex) {
        log.debug("[fairplay] policy threshold read attempt {} failed: {}", attempt + 1, ex.getMessage());
      }
    }
    log.warn("[fairplay] inconsistent policy thresholds after retries, falling back to Policy.standard()");
    return FairPlayEnforcementEngine.Policy.standard();
  }

  private static boolean isValidPolicyThresholds(
      double observe, double correct, double quarantine, double suspend) {
    return Double.isFinite(observe)
        && Double.isFinite(correct)
        && Double.isFinite(quarantine)
        && Double.isFinite(suspend)
        && observe > 0
        && observe < correct
        && correct < quarantine
        && quarantine < suspend
        && suspend <= 1000;
  }

  private static ServerPhysicsWorld resolvePhysicsWorld(Session session) {
    if (session != null && session.stageRoom() != null && session.stageRoom().combat() != null) {
      ServerPhysicsWorld world = session.stageRoom().combat().physics();
      if (world != null) {
        return world;
      }
    }
    return FALLBACK_WORLD;
  }

  private static void updateGroundedY(
      SessionState state, Vec prevAccepted, Vec current, double ground) {
    if (Double.isNaN(state.lastGroundedY) || prevAccepted == null) {
      state.lastGroundedY = current.y();
      state.continuousSlopeGainY = 0.0;
      return;
    }
    double stepDy = current.y() - prevAccepted.y();
    if (current.y() <= ground + GROUND_CONTACT_EPSILON && stepDy <= GROUND_CONFIRM_DY_EPSILON) {
      state.lastGroundedY = current.y();
      state.continuousSlopeGainY = 0.0;
      return;
    }
    double dy = current.y() - ground;
    double planar = current.minus(prevAccepted).planar();
    if (stepDy > 0.0
        && dy > 0.0
        && dy <= MAX_SLOPE_STEP_Y
        && planar >= dy * 2.0
        && state.continuousSlopeGainY + stepDy <= MAX_CONTINUOUS_SLOPE_GAIN_Y) {
      state.continuousSlopeGainY += stepDy;
      state.lastGroundedY = current.y();
    }
  }

  private static MovementConsistencyValidator movementOf(SessionState state, Session session) {
    ServerPhysicsWorld world = resolvePhysicsWorld(session);
    if (state.movement == null || state.physicsWorld != world) {
      boolean worldChanged = state.movement != null && state.physicsWorld != world;
      state.physicsWorld = world;
      state.movement = new MovementConsistencyValidator(world, SAFE_BOUNDS);
      if (worldChanged) {
        state.lastMovementSignal = Signal.OK;
        state.continuousSlopeGainY = 0.0;
        float[] authPos = session == null ? null : session.scenePosition();
        if (validPosition(authPos)) {
          Vec baseline = new Vec(authPos[0], authPos[1], authPos[2]);
          state.lastGroundedY = baseline.y();
          long nowMs = nextServerMs(state);
          state.movement.observe(
              nowMs,
              state.lastClientMs,
              baseline,
              baseline.y(),
              DEFAULT_AUTHORITY,
              MovementConsistencyValidator.Transition.STAGE_ENTRY);
          if (state.telemetry != null) {
            resyncTelemetryState(
                state, baseline.scale(TELEMETRY_POSITION_SCALE), Math.max(1L, nowMs) * 1_000_000L);
          }
        } else {
          state.lastGroundedY = Double.NaN;
          if (state.telemetry != null) {
            state.telemetryLastEventNanos = 0L;
          }
        }
      }
    }
    return state.movement;
  }

  private static boolean validPosition(float[] pos) {
    return pos != null
        && pos.length >= 3
        && Float.isFinite(pos[0])
        && Float.isFinite(pos[1])
        && Float.isFinite(pos[2]);
  }

  private static long nextServerMs(SessionState state) {
    long now = Math.max(0L, System.currentTimeMillis());
    state.lastServerMs = Math.max(state.lastServerMs, now);
    return state.lastServerMs;
  }

  private static long nextDecisionMs(SessionState state) {
    long now = Math.max(0L, System.currentTimeMillis());
    state.lastDecisionMs = Math.max(state.lastDecisionMs, now);
    return state.lastDecisionMs;
  }

  private static long ownerOf(Session session) {
    if (session != null && session.characterId() > 0) {
      return session.characterId();
    }
    long hash = Math.abs((long) sessionKey(session).hashCode());
    return hash == 0L ? 1L : hash;
  }

  private static SessionState stateOf(Session session) {
    long nowMs = Math.max(0L, System.currentTimeMillis());
    String key = sessionKey(session);
    SessionState existing = STATES.get(key);
    if (existing != null) {
      existing.touch(session, nowMs);
      restoreRetainedStateIfNeeded(existing, session, nowMs);
      if (STATES.size() > STATE_MAX_ENTRIES) {
        evictStaleStates(nowMs, STATE_IDLE_TTL_MS, STATE_MAX_ENTRIES);
      }
      return existing;
    }
    maybeCleanupStates(nowMs);
    SessionState created = STATES.computeIfAbsent(key, ignored -> new SessionState(session, nowMs));
    created.touch(session, nowMs);
    restoreRetainedStateIfNeeded(created, session, nowMs);
    if (STATES.size() > STATE_MAX_ENTRIES) {
      evictStaleStates(nowMs, STATE_IDLE_TTL_MS, STATE_MAX_ENTRIES);
    }
    return created;
  }

  private static void markHighRisk(SessionState state, long nowMs) {
    state.highRisk = true;
    state.highRiskUntilMs =
        Math.max(state.highRiskUntilMs, saturatingAdd(nowMs, HIGH_RISK_RETENTION_TTL_MS));
  }

  private static String accountRetentionKey(Session session) {
    if (session == null) {
      return null;
    }
    String account = accountOf(session);
    long characterId = session.characterId();
    if (!account.isBlank() || characterId > 0L) {
      return FairPlayRiskRegistry.identityKey(account, characterId);
    }
    return null;
  }

  private static long resolveCharacterId(Session session, SessionState state) {
    if (session != null && session.characterId() > 0) {
      return session.characterId();
    }
    return state.boundCharacterId > 0L ? state.boundCharacterId : 0L;
  }

  private static long resolveRetainedHighRiskUntilMs(SessionState state, long nowMs) {
    if (!state.highRisk) {
      return 0L;
    }
    long untilMs = state.highRiskUntilMs;
    if (untilMs <= 0L) {
      return saturatingAdd(nowMs, HIGH_RISK_RETENTION_TTL_MS);
    }
    return untilMs > nowMs ? untilMs : 0L;
  }

  private static RetainedCharacterState captureRetainedCharacterStateLocked(
      SessionState state, long nowMs) {
    state.healWindow.prune(nowMs);
    state.mpWindow.prune(nowMs);
    long combatUntil = state.combatExpiresAtMs > nowMs ? state.combatExpiresAtMs : 0L;
    long recoveryUntil = Math.max(state.healWindow.expiresAtMs(), state.mpWindow.expiresAtMs());
    long expiresAtMs = Math.max(combatUntil, recoveryUntil);
    if (expiresAtMs <= nowMs) {
      return null;
    }
    long boundedExpiresAtMs = Math.min(expiresAtMs, saturatingAdd(nowMs, CHARACTER_RETENTION_MAX_TTL_MS));
    return new RetainedCharacterState(
        state.combat, combatUntil, state.healWindow, state.mpWindow, boundedExpiresAtMs);
  }

  private static void restoreRetainedStateIfNeeded(
      SessionState state, Session session, long nowMs) {
    if (session == null) {
      return;
    }
    String accKey = accountRetentionKey(session);
    long charId = session.characterId() > 0 ? session.characterId() : 0L;
    boolean needAccount = accKey != null && !accKey.equals(state.boundAccountKey);
    boolean needChar = charId > 0L && charId != state.boundCharacterId;
    if (!needAccount && !needChar) {
      return;
    }
    long prevCharId = 0L;
    RetainedCharacterState prevCharToRetain = null;
    synchronized (state) {
      if (accKey != null && !accKey.equals(state.boundAccountKey)) {
        RetainedAccountRisk retainedAcc = peekRetainedAccountRisk(accKey, nowMs);
        if (retainedAcc != null) {
          if (retainedAcc.highRiskUntilMs() > nowMs) {
            state.highRisk = true;
            state.highRiskUntilMs = Math.max(state.highRiskUntilMs, retainedAcc.highRiskUntilMs());
          }
          if (retainedAcc.lastMovementViolationMs() > state.lastMovementViolationMs) {
            state.lastMovementViolationMs = retainedAcc.lastMovementViolationMs();
          }
        }
        state.boundAccountKey = accKey;
      }
      if (charId > 0L && charId != state.boundCharacterId) {
        if (state.boundCharacterId > 0L) {
          prevCharId = state.boundCharacterId;
          prevCharToRetain = captureRetainedCharacterStateLocked(state, nowMs);
        }
        RetainedCharacterState retainedChar = takeRetainedCharacterState(charId, nowMs);
        if (retainedChar != null) {
          state.combat = retainedChar.combat();
          state.combatExpiresAtMs = retainedChar.combatExpiresAtMs();
          state.healWindow = retainedChar.healWindow();
          state.mpWindow = retainedChar.mpWindow();
        } else if (state.boundCharacterId > 0L) {
          state.combat = CombatConsistencyValidator.withJitterBudget(INITIAL_CAST_ENERGY);
          state.combatExpiresAtMs = 0L;
          state.healWindow = new RecoveryWindow();
          state.mpWindow = new RecoveryWindow();
        }
        state.boundCharacterId = charId;
      }
    }
    if (prevCharId > 0L && prevCharToRetain != null) {
      retainCharacterState(prevCharId, prevCharToRetain, nowMs);
    }
  }

  private static void retainAccountRisk(
      String accKey, long highRiskUntilMs, long lastMovementViolationMs, long nowMs) {
    long boundedHighRiskUntil =
        highRiskUntilMs > nowMs
            ? Math.min(highRiskUntilMs, saturatingAdd(nowMs, HIGH_RISK_RETENTION_TTL_MS))
            : 0L;
    long movementExpiresAtMs =
        lastMovementViolationMs > 0L
            ? saturatingAdd(lastMovementViolationMs, MOVEMENT_VIOLATION_RETENTION_TTL_MS)
            : 0L;
    long retainedMovementMs = movementExpiresAtMs > nowMs ? lastMovementViolationMs : 0L;
    long expiresAtMs =
        Math.max(boundedHighRiskUntil, retainedMovementMs > 0L ? movementExpiresAtMs : 0L);
    synchronized (RETAINED_ACCOUNT_RISK) {
      evictRetainedAccountRiskLocked(nowMs, false);
      if (expiresAtMs <= nowMs) {
        RETAINED_ACCOUNT_RISK.remove(accKey);
        return;
      }
      if (!RETAINED_ACCOUNT_RISK.containsKey(accKey)) {
        evictRetainedAccountRiskLocked(nowMs, true);
      }
      RETAINED_ACCOUNT_RISK.put(
          accKey, new RetainedAccountRisk(boundedHighRiskUntil, retainedMovementMs, expiresAtMs));
    }
  }

  private static RetainedAccountRisk peekRetainedAccountRisk(String accKey, long nowMs) {
    synchronized (RETAINED_ACCOUNT_RISK) {
      evictRetainedAccountRiskLocked(nowMs, false);
      RetainedAccountRisk entry = RETAINED_ACCOUNT_RISK.get(accKey);
      if (entry == null) {
        return null;
      }
      if (entry.expiresAtMs() <= nowMs) {
        RETAINED_ACCOUNT_RISK.remove(accKey);
        return null;
      }
      return entry;
    }
  }

  private static void clearRetainedHighRiskOnly(String accKey) {
    long nowMs = Math.max(0L, System.currentTimeMillis());
    synchronized (RETAINED_ACCOUNT_RISK) {
      RetainedAccountRisk existing = RETAINED_ACCOUNT_RISK.get(accKey);
      if (existing == null) {
        return;
      }
      long movementMs = existing.lastMovementViolationMs();
      long movementExpiresAtMs =
          movementMs > 0L ? saturatingAdd(movementMs, MOVEMENT_VIOLATION_RETENTION_TTL_MS) : 0L;
      if (movementExpiresAtMs <= nowMs) {
        RETAINED_ACCOUNT_RISK.remove(accKey);
      } else {
        RETAINED_ACCOUNT_RISK.put(
            accKey, new RetainedAccountRisk(0L, movementMs, movementExpiresAtMs));
      }
    }
  }

  private static void evictRetainedAccountRiskLocked(long nowMs, boolean makeRoom) {
    var it = RETAINED_ACCOUNT_RISK.entrySet().iterator();
    while (it.hasNext()) {
      RetainedAccountRisk entry = it.next().getValue();
      boolean expired = entry.expiresAtMs() <= nowMs;
      boolean overflow = makeRoom && RETAINED_ACCOUNT_RISK.size() >= RISK_RETENTION_MAX_ENTRIES;
      if (expired || overflow) {
        it.remove();
      } else {
        break;
      }
    }
  }

  private static void retainCharacterState(
      long charId, RetainedCharacterState retained, long nowMs) {
    synchronized (RETAINED_CHARACTER_STATES) {
      evictRetainedCharacterStatesLocked(nowMs, false);
      if (retained.expiresAtMs() <= nowMs) {
        RETAINED_CHARACTER_STATES.remove(charId);
        return;
      }
      if (!RETAINED_CHARACTER_STATES.containsKey(charId)) {
        evictRetainedCharacterStatesLocked(nowMs, true);
      }
      RETAINED_CHARACTER_STATES.put(charId, retained);
    }
  }

  private static RetainedCharacterState takeRetainedCharacterState(long charId, long nowMs) {
    synchronized (RETAINED_CHARACTER_STATES) {
      evictRetainedCharacterStatesLocked(nowMs, false);
      RetainedCharacterState entry = RETAINED_CHARACTER_STATES.remove(charId);
      if (entry == null || entry.expiresAtMs() <= nowMs) {
        return null;
      }
      return entry;
    }
  }

  private static void evictRetainedCharacterStatesLocked(long nowMs, boolean makeRoom) {
    var it = RETAINED_CHARACTER_STATES.entrySet().iterator();
    while (it.hasNext()) {
      RetainedCharacterState entry = it.next().getValue();
      boolean expired = entry.expiresAtMs() <= nowMs;
      boolean overflow =
          makeRoom && RETAINED_CHARACTER_STATES.size() >= RISK_RETENTION_MAX_ENTRIES;
      if (expired || overflow) {
        it.remove();
      } else {
        break;
      }
    }
  }

  private static void maybeCleanupStates(long nowMs) {
    int size = STATES.size();
    long lastCleanup = LAST_STATE_CLEANUP_MS.get();
    boolean overCap = size >= STATE_MAX_ENTRIES;
    boolean intervalElapsed = nowMs - lastCleanup >= STATE_CLEANUP_INTERVAL_MS && size > 0;
    if (!overCap && !intervalElapsed) {
      return;
    }
    if (overCap || LAST_STATE_CLEANUP_MS.compareAndSet(lastCleanup, nowMs)) {
      LAST_STATE_CLEANUP_MS.set(nowMs);
      evictStaleStates(nowMs, STATE_IDLE_TTL_MS, STATE_MAX_ENTRIES);
    }
  }

  static void evictStaleStates(long nowMs, long idleTtlMs, int maxEntries) {
    synchronized (STATE_EVICT_LOCK) {
      for (var entry : STATES.entrySet()) {
        SessionState state = entry.getValue();
        if (nowMs - state.lastTouchMs > idleTtlMs || state.isClosedOrCollected()) {
          STATES.remove(entry.getKey(), state);
        }
      }
      if (STATES.size() <= maxEntries) {
        return;
      }
      List<Map.Entry<String, SessionState>> snapshot = new ArrayList<>(STATES.entrySet());
      snapshot.sort(
          Comparator.comparing((Map.Entry<String, SessionState> e) -> e.getValue().highRisk)
              .thenComparingLong(e -> e.getValue().lastTouchMs));
      for (int i = 0; i < snapshot.size() && STATES.size() > maxEntries; i++) {
        var victim = snapshot.get(i);
        STATES.remove(victim.getKey(), victim.getValue());
      }
    }
  }

  static int stateCount() {
    return STATES.size();
  }

  static void touchStateForTest(Session session, long touchMs) {
    SessionState state = STATES.get(sessionKey(session));
    if (state != null) {
      state.lastAccessMs = touchMs;
      state.lastTouchMs = touchMs;
    }
  }

  private static String sessionKey(Session session) {
    return session == null ? "anonymous" : session.id();
  }

  public static FairPlayEnforcementEngine.Policy policyFromSnapshot(Map<String, Double> snapshot) {
    return new FairPlayEnforcementEngine.Policy(
        snapshot.getOrDefault("observe", 30.0),
        snapshot.getOrDefault("correct", 60.0),
        snapshot.getOrDefault("quarantine", 85.0),
        snapshot.getOrDefault("suspend", 100.0),
        30000);
  }
}
