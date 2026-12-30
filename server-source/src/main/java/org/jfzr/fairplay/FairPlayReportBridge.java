// 【模块职责】按会话生命周期桥接移动与战斗一致性验证器，并统一执行灰度观察或拦截门控。
// 【上游入口与下游输出】P12CombatReports 与 CombatActionRouter 调用本桥接器；复用 FairPlayRiskRegistry、FairPlayEnforcementEngine 与 FairPlayBanStore 输出信号与封禁记录。
// 【线程模型与不变量】按会话标识同步隔离瞬态检测器状态，账号级风控分由 FairPlayRiskRegistry 按库隔离并跨切角/重连保留；所有检查捕获非致命异常，不中断网络事件循环。
// 【安全修改指南（供人类与轻量 AI 阅读）】默认 jfzr.p9.enforceReports=false 仅观察计分；修改后复跑 P12CombatReportRegression、LiveGmAndBanRegression 与 FairPlayValidatorRegression。

package org.jfzr.fairplay;

import java.lang.ref.WeakReference;
import java.net.InetSocketAddress;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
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
  private static final MotionFilter.Dynamics TELEMETRY_DYNAMICS =
      new MotionFilter.Dynamics(32.0, 0.002, 1.0);
  private static volatile SplitCalibration defaultTelemetryCalibration;
  private static final double MAX_SINGLE_HEAL_RATIO = 0.50;
  private static final double MAX_SINGLE_MP_RATIO = 0.50;
  private static final long INITIAL_CAST_ENERGY = 1_000_000_000L;
  private static final MovementConsistencyValidator.Bounds SAFE_BOUNDS =
      new MovementConsistencyValidator.Bounds(
          new Vec(-100_000.0, -10_000.0, -100_000.0), new Vec(100_000.0, 10_000.0, 100_000.0));
  private static final MovementConsistencyValidator.Authority DEFAULT_AUTHORITY =
      new MovementConsistencyValidator.Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L);
  private static final ServerPhysicsWorld FALLBACK_WORLD =
      new ServerPhysicsWorld(false, List.of(), List.of(), false, ignored -> {});
  private static final ConcurrentHashMap<String, SessionState> STATES = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Database, Consumer<Session>> CAPTCHA_ISSUERS =
      new ConcurrentHashMap<>();
  private static final Map<Database, FairPlayEnforcementEngine.Policy> LAST_VALID_POLICIES =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final int POLICY_READ_MAX_ATTEMPTS = 3;
  static final long STATE_IDLE_TTL_MS = 30L * 60L * 1000L;
  static final int STATE_MAX_ENTRIES = 16_384;
  private static final long STATE_CLEANUP_INTERVAL_MS = 60L * 1000L;
  private static final AtomicLong LAST_STATE_CLEANUP_MS = new AtomicLong();
  private static final AtomicLong SIGNAL_RECORD_FAILURES = new AtomicLong();

  private static final double GROUND_CONTACT_EPSILON = 0.3;
  private static final double MAX_SLOPE_STEP_Y = 2.0;

  private static final class SessionState {
    MovementConsistencyValidator movement;
    ServerPhysicsWorld physicsWorld;
    CombatConsistencyValidator combat = new CombatConsistencyValidator(INITIAL_CAST_ENERGY);
    final EconomyAndProtocolValidator economy = new EconomyAndProtocolValidator();
    final FairPlayEnforcementEngine scorer =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    ObservationStream telemetry;
    long telemetrySeq;
    long telemetryLastEventNanos;
    long telemetryLastReceiptNanos;
    long protocolMessageSeq;
    long lastServerMs;
    long lastClientMs;
    long lastDecisionMs;
    volatile long lastTouchMs;
    volatile WeakReference<Session> sessionRef;
    volatile boolean highRisk;
    double lastGroundedY = Double.NaN;
    volatile Signal lastSignal = Signal.OK;

    SessionState(Session session, long nowMs) {
      touch(session, nowMs);
    }

    void touch(Session session, long nowMs) {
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

  private FairPlayReportBridge() {}

  public static boolean enforceReportsEnabled() {
    return Boolean.getBoolean(ENFORCE_REPORTS_PROP);
  }

  public static boolean telemetrySamplingEnabled() {
    return Boolean.getBoolean(TELEMETRY_SAMPLING_PROP);
  }

  public static void clear(Session session) {
    STATES.remove(sessionKey(session));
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
    SessionState state = STATES.get(sessionKey(session));
    return state != null && state.highRisk;
  }

  public static void clearHighRisk(Session session) {
    if (session == null) {
      return;
    }
    SessionState state = STATES.get(sessionKey(session));
    if (state != null) {
      state.highRisk = false;
    }
  }

  public static Signal lastSignal(Session session) {
    SessionState state = STATES.get(sessionKey(session));
    return state == null ? Signal.OK : state.lastSignal;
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
      state.lastSignal = bad;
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
      state.lastSignal = bad;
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
        validator.observe(
            nowMs,
            state.lastClientMs,
            vec,
            vec.y(),
            DEFAULT_AUTHORITY,
            MovementConsistencyValidator.Transition.WARP);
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
        signal =
            validator.observe(
                nowMs,
                clientMs,
                vec,
                ground,
                DEFAULT_AUTHORITY,
                MovementConsistencyValidator.Transition.NONE);
        if (signal.allowedEvent()) {
          if (clientMs >= state.lastClientMs
              || MovementConsistencyValidator.isU32Wrap(state.lastClientMs, clientMs)) {
            state.lastClientMs = clientMs;
          }
          updateGroundedY(state, prevAccepted, vec, ground);
        } else {
          state.highRisk = true;
        }
        if (telemetrySamplingEnabled() || state.highRisk) {
          samplePositionTelemetry(state, vec, nowMs);
        }
        state.lastSignal = signal;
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
      signal = evaluateHeal(session, deltaHp, dead);
      SessionState state = stateOf(session);
      state.lastSignal = signal;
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
      signal = evaluateMp(session, deltaMp);
      SessionState state = stateOf(session);
      state.lastSignal = signal;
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
        signal = state.combat.cast(skillHash, nowMs, safeCooldown, safeCost);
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

  /**
   * Read-only protocol frequency/sequence/phase observation hook backed by
   * {@link EconomyAndProtocolValidator#message}. Non-OK signals are routed to the account-level
   * {@link FairPlayRiskRegistry} and recorded without blocking or mutating business state.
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
    SessionState state = stateOf(session);
    long atMs;
    long serial;
    synchronized (state) {
      atMs = nextServerMs(state);
      serial = ++state.protocolMessageSeq;
    }
    return checkProtocolMessage(db, session, atMs, serial, actual, required, value, maximum);
  }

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
          state.highRisk = true;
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
          state.highRisk = true;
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
   * Read-only inventory OID collision audit backed by {@link EconomyAndProtocolValidator#inventory}.
   * Queries {@code character_inventory} without mutating any rows and logs any duplicate OID
   * signals to {@link FairPlayRiskRegistry} and read-only audit evidence.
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
    Collection<EconomyAndProtocolValidator.Entry> extra = other == null ? List.of() : other;
    try (Connection conn = db.open()) {
      List<EconomyAndProtocolValidator.Collision> collisions =
          EconomyAndProtocolValidator.inventory(conn, extra);
      if (collisions.isEmpty()) {
        return List.of();
      }
      SessionState state = session == null ? null : stateOf(session);
      for (EconomyAndProtocolValidator.Collision collision : collisions) {
        Signal signal = collision.signal();
        long owner =
            session != null && session.characterId() > 0
                ? session.characterId()
                : collision.first().owner();
        String account = session != null ? accountOf(session) : "";
        if (state != null) {
          state.lastSignal = signal;
          state.highRisk = true;
        }
        recordReadOnlyRiskSignal(db, session, state, owner, account, signal);
      }
      return collisions;
    } catch (Exception ex) {
      log.debug("[fairplay] inventory snapshot audit skipped: {}", ex.getMessage());
      return List.of();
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
      synchronized (state) {
        if (state.telemetry == null
            || state.telemetry.monitor().observations() >= SequentialMonitor.HORIZON) {
          long epochNanos = Math.max(0L, frame.eventNanos() - 16_666_667L);
          state.telemetry =
              new ObservationStream(
                  defaultCalibration(), TELEMETRY_DYNAMICS, frame.measured(), Vec.ZERO, epochNanos);
        }
        return state.telemetry.add(frame, sample);
      }
    } catch (Exception ex) {
      log.debug("[fairplay] telemetry sample skipped: {}", ex.getMessage());
      return Optional.empty();
    }
  }

  /**
   * Identity-free aggregate telemetry review over currently active sampled session streams via
   * {@link FairPlayEnforcementEngine#reviewTelemetry(List)}.
   */
  public static ReviewFamily.Report reviewActiveTelemetry() {
    List<SequentialMonitor> monitors = new ArrayList<>();
    for (SessionState state : STATES.values()) {
      synchronized (state) {
        if (state.telemetry != null && state.telemetry.monitor().observations() > 0) {
          monitors.add(state.telemetry.monitor());
          if (monitors.size() >= SequentialMonitor.MAX_PLAYERS) {
            break;
          }
        }
      }
    }
    if (monitors.isEmpty()) {
      return new ReviewFamily.Report(0, 0, 0, 0, 0, 0);
    }
    return FairPlayEnforcementEngine.reviewTelemetry(monitors);
  }

  private static Signal evaluateHeal(Session session, long deltaHp, boolean dead) {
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
    long cur = Math.round(curHp);
    long expected = Math.min(Math.round(maxHp), cur + Math.min(deltaHp, maxAllowed));
    long after = deltaHp > maxAllowed ? expected + (deltaHp - maxAllowed) : expected;
    return CombatConsistencyValidator.health(expected, after, 0L, 0L, 0L, 0L, 0L);
  }

  private static Signal evaluateMp(Session session, int deltaMp) {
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
    return Signal.OK;
  }

  private static void recordSignal(
      Database db, Session session, SessionState state, Signal signal) {
    if (signal == null || signal.allowedEvent()) {
      return;
    }
    try {
      state.highRisk = true;
      long owner = ownerOf(session);
      long nowMs;
      synchronized (state) {
        nowMs = nextDecisionMs(state);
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

  private static void samplePositionTelemetry(SessionState state, Vec pos, long serverMs) {
    try {
      long nowNanos = Math.max(1L, serverMs) * 1_000_000L;
      if (state.telemetry == null
          || state.telemetry.monitor().observations() >= SequentialMonitor.HORIZON
          || (state.telemetryLastEventNanos > 0
              && (nowNanos - state.telemetryLastEventNanos) > 1_900_000_000L)) {
        state.telemetry =
            new ObservationStream(
                defaultCalibration(), TELEMETRY_DYNAMICS, pos, Vec.ZERO, Math.max(0L, nowNanos - 16_666_667L));
        state.telemetrySeq = 0L;
        state.telemetryLastEventNanos = Math.max(0L, nowNanos - 16_666_667L);
        state.telemetryLastReceiptNanos = state.telemetryLastEventNanos;
      }
      long eventNanos = Math.max(state.telemetryLastEventNanos + 16_666_667L, nowNanos);
      long receiptNanos = Math.max(state.telemetryLastReceiptNanos, eventNanos);
      long seq = ++state.telemetrySeq;
      MotionFilter.Frame frame =
          new MotionFilter.Frame(seq, eventNanos, receiptNanos, 20.0, pos, Vec.ZERO);
      double intervalSec = Math.max(0.016, (eventNanos - state.telemetryLastEventNanos) * 1e-9);
      state.telemetry.add(frame, new ObservationStream.Window(intervalSec, 0.0, 0.0));
      state.telemetryLastEventNanos = eventNanos;
      state.telemetryLastReceiptNanos = receiptNanos;
    } catch (Exception ex) {
      log.debug("[fairplay] position telemetry sampling skipped: {}", ex.getMessage());
    }
  }

  private static SplitCalibration defaultCalibration() {
    SplitCalibration cached = defaultTelemetryCalibration;
    if (cached != null) {
      return cached;
    }
    synchronized (FairPlayReportBridge.class) {
      if (defaultTelemetryCalibration == null) {
        SplitCalibration.Trainer trainer = new SplitCalibration.Trainer("default");
        for (int i = 0; i < SplitCalibration.SIZE; i++) {
          double u = (i + 1.0) / (SplitCalibration.SIZE + 1.0);
          trainer.add(
              new SplitCalibration.Reading(u * 10.0, 0.016 + u * 2.0, u * 5000.0, u * 1000.0));
        }
        defaultTelemetryCalibration = trainer.freeze();
      }
      return defaultTelemetryCalibration;
    }
  }

  private static String accountOf(Session session) {
    return session == null || session.account() == null ? "" : session.account();
  }

  static FairPlayEnforcementEngine.Policy policyFor(Database db) {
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
    if (Double.isNaN(state.lastGroundedY) || current.y() <= ground + GROUND_CONTACT_EPSILON) {
      state.lastGroundedY = current.y();
      return;
    }
    if (prevAccepted != null) {
      double dy = current.y() - ground;
      double planar = current.minus(prevAccepted).planar();
      if (dy > 0.0 && dy <= MAX_SLOPE_STEP_Y && planar >= dy * 2.0) {
        state.lastGroundedY = current.y();
      }
    }
  }

  private static MovementConsistencyValidator movementOf(SessionState state, Session session) {
    ServerPhysicsWorld world = resolvePhysicsWorld(session);
    if (state.movement == null || state.physicsWorld != world) {
      boolean worldChanged = state.movement != null && state.physicsWorld != world;
      state.physicsWorld = world;
      state.movement = new MovementConsistencyValidator(world, SAFE_BOUNDS);
      if (worldChanged) {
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
        } else {
          state.lastGroundedY = Double.NaN;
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
      if (STATES.size() > STATE_MAX_ENTRIES) {
        evictStaleStates(nowMs, STATE_IDLE_TTL_MS, STATE_MAX_ENTRIES);
      }
      return existing;
    }
    maybeCleanupStates(nowMs);
    SessionState created = STATES.computeIfAbsent(key, ignored -> new SessionState(session, nowMs));
    created.touch(session, nowMs);
    return created;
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
    for (var entry : STATES.entrySet()) {
      SessionState state = entry.getValue();
      if (nowMs - state.lastTouchMs > idleTtlMs || state.isClosedOrCollected()) {
        STATES.remove(entry.getKey(), state);
      }
    }
    int excess = STATES.size() - maxEntries;
    if (excess <= 0) {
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

  static int stateCount() {
    return STATES.size();
  }

  static void touchStateForTest(Session session, long touchMs) {
    SessionState state = STATES.get(sessionKey(session));
    if (state != null) {
      state.lastTouchMs = touchMs;
    }
  }

  private static String sessionKey(Session session) {
    return session == null ? "anonymous" : session.id();
  }
}
