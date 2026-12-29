// 【模块职责】按会话生命周期桥接移动与战斗一致性验证器，并统一执行灰度观察或拦截门控。
// 【上游入口与下游输出】P12CombatReports 与 CombatActionRouter 调用本桥接器；复用 FairPlayRiskRegistry、FairPlayEnforcementEngine 与 FairPlayBanStore 输出信号与封禁记录。
// 【线程模型与不变量】按会话标识同步隔离瞬态检测器状态，账号级风控分由 FairPlayRiskRegistry 按库隔离并跨切角/重连保留；所有检查捕获非致命异常，不中断网络事件循环。
// 【安全修改指南（供人类与轻量 AI 阅读）】默认 jfzr.p9.enforceReports=false 仅观察计分；修改后复跑 P12CombatReportRegression、LiveGmAndBanRegression 与 FairPlayValidatorRegression。

package org.jfzr.fairplay;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.admin.ServerTuning;
import org.jfzr.data.Database;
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

  private static final double GROUND_CONTACT_EPSILON = 0.3;
  private static final double MAX_SLOPE_STEP_Y = 2.0;

  private static final class SessionState {
    MovementConsistencyValidator movement;
    ServerPhysicsWorld physicsWorld;
    CombatConsistencyValidator combat = new CombatConsistencyValidator(INITIAL_CAST_ENERGY);
    long lastServerMs;
    long lastClientMs;
    long lastDecisionMs;
    double lastGroundedY = Double.NaN;
    volatile Signal lastSignal = Signal.OK;
  }

  private FairPlayReportBridge() {}

  public static boolean enforceReportsEnabled() {
    return Boolean.getBoolean(ENFORCE_REPORTS_PROP);
  }

  public static void clear(Session session) {
    STATES.remove(sessionKey(session));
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
    try {
      double distance = 1.0;
      float[] current = session.scenePosition();
      if (validPosition(current) && validPosition(pos)) {
        distance =
            Math.hypot(
                (double) pos[0] - current[0],
                Math.hypot((double) pos[1] - current[1], (double) pos[2] - current[2]));
      }
      Signal bad = Signal.issue(Signal.Kind.DISCONTINUITY, 85, Math.max(1.0, distance), 0);
      SessionState state = stateOf(session);
      state.lastSignal = bad;
      recordSignal(db, session, state, bad);
      return bad;
    } catch (Exception ex) {
      log.warn("[fairplay] unauthorized rebirth record failed: {}", ex.getMessage());
      return Signal.OK;
    }
  }

  public static Signal recordGeometryViolation(Database db, Session session) {
    if (session == null) {
      return Signal.OK;
    }
    try {
      Signal bad = Signal.issue(Signal.Kind.GEOMETRY, 85, 1, 0);
      SessionState state = stateOf(session);
      state.lastSignal = bad;
      recordSignal(db, session, state, bad);
      return bad;
    } catch (Exception ex) {
      log.warn("[fairplay] geometry violation record failed: {}", ex.getMessage());
      return Signal.OK;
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
    try {
      if (!validPosition(pos)) {
        return recordGeometryViolation(db, session);
      }
      SessionState state = stateOf(session);
      Signal signal;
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
        }
        state.lastSignal = signal;
      }
      if (!signal.allowedEvent()) {
        recordSignal(db, session, state, signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] position check failed: {}", ex.getMessage());
      return Signal.OK;
    }
  }

  public static Signal checkHeal(
      Database db, Session session, long serial, long deltaHp, boolean dead) {
    if (session == null || serial != (session.playerSerial() & 0xFFFFFFFFL)) {
      return Signal.OK;
    }
    try {
      Signal signal = evaluateHeal(session, deltaHp, dead);
      SessionState state = stateOf(session);
      state.lastSignal = signal;
      if (!signal.allowedEvent()) {
        recordSignal(db, session, state, signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] heal check failed: {}", ex.getMessage());
      return Signal.OK;
    }
  }

  public static Signal checkMpDelta(Database db, Session session, int serial, int deltaMp) {
    if (session == null || serial != session.playerSerial() || deltaMp <= 0) {
      return Signal.OK;
    }
    try {
      Signal signal = evaluateMp(session, deltaMp);
      SessionState state = stateOf(session);
      state.lastSignal = signal;
      if (!signal.allowedEvent()) {
        recordSignal(db, session, state, signal);
      }
      return signal;
    } catch (Exception ex) {
      log.warn("[fairplay] mp check failed: {}", ex.getMessage());
      return Signal.OK;
    }
  }

  public static Signal checkSkillCast(
      Database db, Session session, int skillHash, long cooldownMs, long cost) {
    if (session == null) {
      return Signal.OK;
    }
    try {
      SessionState state = stateOf(session);
      Signal signal;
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
      return Signal.OK;
    }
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
    try {
      long banId =
          FairPlayBanStore.enforceDecision(
              db, null, decision, session.account(), remoteIp, enforceBan);
      if (banId > 0) {
        session.revoke();
        if (session.channel() != null) {
          session.channel().close();
        }
      }
    } catch (Exception failure) {
      log.warn("[fairplay] report enforcement fallback to observation: {}", failure.getMessage());
      SessionObservations.add(db, decision);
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

  private static FairPlayEnforcementEngine.Policy policyFor(Database db) {
    return new FairPlayEnforcementEngine.Policy(
        ServerTuning.factor(db, "observe"),
        ServerTuning.factor(db, "correct"),
        ServerTuning.factor(db, "quarantine"),
        ServerTuning.factor(db, "suspend"),
        30000);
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
    return STATES.computeIfAbsent(sessionKey(session), ignored -> new SessionState());
  }

  private static String sessionKey(Session session) {
    return session == null ? "anonymous" : session.id();
  }
}
