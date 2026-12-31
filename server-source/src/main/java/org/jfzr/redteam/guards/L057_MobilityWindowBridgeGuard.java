// 【模块职责】桥接原版技能位移/疾跑/闪避/击飞与 FairPlayReportBridge 机动窗口，消除 3 连闪避误杀并阻断无限续期。
// 【上游入口与下游输出】供 CombatActionRouter、受击击飞与 P12CombatReports 接入；驱动 FairPlayReportBridge 授予/回收窗口并评估移动信号。
// 【线程模型与不变量】按会话键同步隔离窗口状态，显式绑定 981.0 场景重力，强制单窗口上限、冷却与连续链上限，到期/切图/死亡立即回收。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整机动档位、冷却或链上限后，须复跑 server-source/build.py 与 L057_MobilityWindowFalsePositiveTest。

package org.jfzr.redteam.guards;

import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;

/**
 * L057 original mobility window bridge guard capsule.
 *
 * <p>Bridges authorized vanilla mobility impulses ({@code DASH}, {@code BLINK}, {@code SPRINT},
 * {@code KNOCKBACK}) into {@link FairPlayReportBridge#grantMobilityWindow} with explicit {@code
 * 981.0} scene gravity, bounded window duration, anti-spam cooldown/chain caps, automatic expiry
 * reclamation, and immediate stage/death revocation.
 */
public final class L057_MobilityWindowBridgeGuard {
  public static final double SCENE_GRAVITY = 981.0;
  public static final long MAX_SINGLE_WINDOW_MS = 3_000L;
  public static final long MAX_BURST_CHAIN_MS = 4_500L;
  public static final long CHAIN_RESET_IDLE_MS = 1_500L;
  private static final int MAX_TRACKED_WINDOWS = 16_384;

  public enum ActionType {
    DASH(
        Transition.NONE,
        new Authority(600.0, 1.5, 1.2, 2400.0, 600.0, 1000L, SCENE_GRAVITY),
        800L,
        1_200L,
        250L,
        false),
    BLINK(
        Transition.BLINK,
        new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, SCENE_GRAVITY),
        400L,
        600L,
        800L,
        true),
    SPRINT(
        Transition.NONE,
        new Authority(600.0, 1.5, 1.6, 400.0, 600.0, 1000L, SCENE_GRAVITY),
        2_000L,
        3_000L,
        1_000L,
        false),
    KNOCKBACK(
        Transition.NONE,
        new Authority(600.0, 1.5, 1.2, 2400.0, 1800.0, 3000L, SCENE_GRAVITY),
        1_500L,
        2_500L,
        250L,
        false);

    private final Transition transition;
    private final Authority authority;
    private final long defaultDurationMs;
    private final long maxDurationMs;
    private final long cooldownMs;
    private final boolean singleUse;

    ActionType(
        Transition transition,
        Authority authority,
        long defaultDurationMs,
        long maxDurationMs,
        long cooldownMs,
        boolean singleUse) {
      this.transition = transition;
      this.authority = authority;
      this.defaultDurationMs = defaultDurationMs;
      this.maxDurationMs = maxDurationMs;
      this.cooldownMs = cooldownMs;
      this.singleUse = singleUse;
    }

    public Transition transition() {
      return transition;
    }

    public Authority authority() {
      return authority;
    }

    public long defaultDurationMs() {
      return defaultDurationMs;
    }

    public long maxDurationMs() {
      return maxDurationMs;
    }

    public long cooldownMs() {
      return cooldownMs;
    }

    public boolean singleUse() {
      return singleUse;
    }
  }

  public enum GrantResult {
    GRANTED,
    REJECTED_INVALID,
    REJECTED_COOLDOWN,
    REJECTED_CHAIN_CAP
  }

  public record WindowDecision(
      boolean accepted, Signal signal, boolean windowActive, ActionType activeType) {}

  private static final class WindowState {
    ActionType activeType;
    long grantedAtMs;
    long expiresAtMs;
    long lastGrantAtMs = Long.MIN_VALUE;
    long chainStartMs = -1L;

    void clearActive() {
      this.activeType = null;
      this.grantedAtMs = 0L;
      this.expiresAtMs = 0L;
    }

    void resetAll() {
      clearActive();
      this.lastGrantAtMs = Long.MIN_VALUE;
      this.chainStartMs = -1L;
    }
  }

  private static final ConcurrentHashMap<String, WindowState> WINDOWS = new ConcurrentHashMap<>();

  private L057_MobilityWindowBridgeGuard() {}

  /**
   * Grants a bounded mobility window for an authorized skill or impulse activation using the
   * profile's default duration.
   */
  public static GrantResult onSkillOrImpulseActivated(
      Session session, ActionType actionType, long nowMs) {
    if (actionType == null) {
      return GrantResult.REJECTED_INVALID;
    }
    return onSkillOrImpulseActivated(session, actionType, actionType.defaultDurationMs(), nowMs);
  }

  /**
   * Grants a bounded mobility window for an authorized skill or impulse activation while enforcing
   * cooldown, hard per-window duration cap, and anti-renewal burst-chain cap.
   */
  public static GrantResult onSkillOrImpulseActivated(
      Session session, ActionType actionType, long durationMs, long nowMs) {
    if (session == null || actionType == null || durationMs <= 0L || nowMs < 0L) {
      return GrantResult.REJECTED_INVALID;
    }
    WindowState state = stateOf(session, nowMs);
    long grantedMs;
    synchronized (state) {
      reclaimIfExpiredLocked(session, state, nowMs);
      if (isInCooldownLocked(state, actionType, nowMs)) {
        return GrantResult.REJECTED_COOLDOWN;
      }
      long bounded = clampDuration(actionType, durationMs);
      grantedMs = applyChainCapLocked(state, bounded, nowMs);
      if (grantedMs <= 0L) {
        return GrantResult.REJECTED_CHAIN_CAP;
      }
      state.activeType = actionType;
      state.grantedAtMs = nowMs;
      state.lastGrantAtMs = nowMs;
      state.expiresAtMs = nowMs + grantedMs;
    }
    FairPlayReportBridge.grantMobilityWindow(
        session, actionType.transition(), actionType.authority(), grantedMs);
    return GrantResult.GRANTED;
  }

  /**
   * Reclaims expired windows, delegates position validation to {@link FairPlayReportBridge}, and
   * returns whether the position sync should be accepted.
   */
  public static boolean shouldAcceptWithWindow(
      Database db, Session session, float[] pos, long clientTsMs, long nowMs) {
    return evaluateWithWindow(db, session, pos, clientTsMs, nowMs).accepted();
  }

  /**
   * Evaluates a position sync against {@link FairPlayReportBridge} with automatic window
   * expiration, single-shot {@code BLINK} consumption, and {@code enforceReportsEnabled()} respect.
   */
  public static WindowDecision evaluateWithWindow(
      Database db, Session session, float[] pos, long clientTsMs, long nowMs) {
    if (session == null) {
      return new WindowDecision(true, Signal.OK, false, null);
    }
    if (!FairPlayReportBridge.isWithinBounds(pos)) {
      Signal geo = FairPlayReportBridge.recordGeometryViolation(db, session);
      return new WindowDecision(false, geo, false, null);
    }
    ActionType activeType = resolveActiveAndReclaim(session, nowMs);
    boolean windowActive = activeType != null;
    Signal signal = FairPlayReportBridge.checkPosition(db, session, pos, clientTsMs);
    if (windowActive && activeType.singleUse() && signal.allowedEvent()) {
      consumeSingleUseWindow(session);
    }
    boolean accepted = signal.allowedEvent() || !FairPlayReportBridge.enforceReportsEnabled();
    return new WindowDecision(accepted, signal, windowActive, activeType);
  }

  /** Immediately revokes any active mobility window on stage or sector transition. */
  public static void onStageTransition(Session session) {
    clearWindow(session);
  }

  /** Immediately revokes any active mobility window when the player dies. */
  public static void onPlayerDeath(Session session) {
    clearWindow(session);
  }

  /** Clears both guard state and {@link FairPlayReportBridge} mobility state for the session. */
  public static void clearWindow(Session session) {
    if (session == null) {
      return;
    }
    WindowState removed = WINDOWS.remove(sessionKey(session));
    if (removed != null) {
      synchronized (removed) {
        removed.resetAll();
      }
    }
    FairPlayReportBridge.clearMobilityWindow(session);
  }

  /** Returns true if the session currently has a non-expired mobility window at {@code nowMs}. */
  public static boolean hasActiveWindow(Session session, long nowMs) {
    return resolveActiveAndReclaim(session, nowMs) != null;
  }

  /** Clears all tracked guard states (for test isolation). */
  public static void clearAll() {
    WINDOWS.clear();
  }

  private static ActionType resolveActiveAndReclaim(Session session, long nowMs) {
    WindowState state = WINDOWS.get(sessionKey(session));
    if (state == null) {
      return null;
    }
    synchronized (state) {
      reclaimIfExpiredLocked(session, state, nowMs);
      return state.activeType;
    }
  }

  private static void consumeSingleUseWindow(Session session) {
    WindowState state = WINDOWS.get(sessionKey(session));
    if (state != null) {
      synchronized (state) {
        state.clearActive();
      }
    }
    FairPlayReportBridge.clearMobilityWindow(session);
  }

  private static void reclaimIfExpiredLocked(Session session, WindowState state, long nowMs) {
    if (state.expiresAtMs <= 0L) {
      return;
    }
    if (nowMs < 0L || nowMs > state.expiresAtMs) {
      state.clearActive();
      FairPlayReportBridge.clearMobilityWindow(session);
    }
  }

  private static boolean isInCooldownLocked(WindowState state, ActionType actionType, long nowMs) {
    if (state.lastGrantAtMs == Long.MIN_VALUE) {
      return false;
    }
    if (nowMs < state.lastGrantAtMs) {
      return true;
    }
    return (nowMs - state.lastGrantAtMs) < actionType.cooldownMs();
  }

  private static long clampDuration(ActionType actionType, long requestedMs) {
    long profileCap = Math.min(actionType.maxDurationMs(), MAX_SINGLE_WINDOW_MS);
    long bridgeCap = Math.min(profileCap, FairPlayReportBridge.MAX_MOBILITY_WINDOW_MS);
    return Math.min(requestedMs, bridgeCap);
  }

  private static long applyChainCapLocked(WindowState state, long boundedMs, long nowMs) {
    boolean chainExpired =
        state.chainStartMs < 0L
            || (state.expiresAtMs == 0L
                && state.lastGrantAtMs != Long.MIN_VALUE
                && (nowMs - state.lastGrantAtMs) > CHAIN_RESET_IDLE_MS);
    if (chainExpired) {
      state.chainStartMs = nowMs;
    }
    long elapsed = Math.max(0L, nowMs - state.chainStartMs);
    long remaining = MAX_BURST_CHAIN_MS - elapsed;
    if (remaining <= 0L) {
      return 0L;
    }
    return Math.min(boundedMs, remaining);
  }

  private static WindowState stateOf(Session session, long nowMs) {
    if (WINDOWS.size() > MAX_TRACKED_WINDOWS) {
      pruneExpiredWindows(nowMs);
    }
    return WINDOWS.computeIfAbsent(sessionKey(session), ignored -> new WindowState());
  }

  private static void pruneExpiredWindows(long nowMs) {
    WINDOWS.entrySet().removeIf(entry -> isIdleExpired(entry.getValue(), nowMs));
  }

  private static boolean isIdleExpired(WindowState state, long nowMs) {
    synchronized (state) {
      boolean noActive = state.expiresAtMs <= 0L || nowMs > state.expiresAtMs;
      boolean chainIdle =
          state.lastGrantAtMs == Long.MIN_VALUE
              || (nowMs - state.lastGrantAtMs) > CHAIN_RESET_IDLE_MS;
      return noActive && chainIdle;
    }
  }

  private static String sessionKey(Session session) {
    String id = session.id();
    if (id != null && !id.isBlank()) {
      return id;
    }
    return "session#" + System.identityHashCode(session);
  }
}
