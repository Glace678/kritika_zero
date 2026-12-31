// 【模块职责】桥接原版机动动作（闪避/瞬移/疾跑/击飞）与 FairPlay 限时机动窗口，防误杀且防高频续期滥用。
// 【上游入口与下游输出】供技能施放、受击击飞与位置同步链路接入；下游调用 FairPlayReportBridge 授予/清理窗口与位置校验。
// 【线程模型与不变量】按 session.id() 隔离窗口状态并按状态锁同步；所有档位显式绑定 981.0 重力标度，超期或切图/死亡必清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整档位速率、窗口上限或冷却后，须复跑 server-source/build.py 与 L057_MobilityWindowFalsePositiveTest。

package org.jfzr.redteam.guards;

import java.lang.ref.WeakReference;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.MovementConsistencyValidator.Authority;
import org.jfzr.fairplay.MovementConsistencyValidator.Transition;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;

/**
 * L057 原版机动窗口授权桥接守卫胶囊。
 *
 * <p>封装 {@code DASH}/{@code BLINK}/{@code SPRINT}/{@code KNOCKBACK} 四类原版机动档位，
 * 显式绑定 {@code 981.0} 场景重力标度与单次/连续窗口硬上限，阻止高频发包无限续期，并在到期或切图/死亡时自动回收。
 */
public final class L057_MobilityWindowBridgeGuard {
  public static final double GRAVITY_SCENE = 981.0;
  public static final long MAX_WINDOW_DURATION_MS = FairPlayReportBridge.MAX_MOBILITY_WINDOW_MS;
  public static final long MAX_CONTINUOUS_CHAIN_MS = MAX_WINDOW_DURATION_MS;
  public static final long CHAIN_RESET_GAP_MS = 1_000L;
  private static final int MAX_TRACKED_SESSIONS = 16_384;

  public enum ActionType {
    DASH(
        Transition.NONE,
        new Authority(600.0, 1.5, 1.2, 2400.0, 600.0, 1000L, GRAVITY_SCENE),
        1_500L,
        2_000L,
        300L,
        false),
    BLINK(
        Transition.BLINK,
        new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, GRAVITY_SCENE),
        600L,
        1_000L,
        800L,
        true),
    SPRINT(
        Transition.NONE,
        new Authority(600.0, 1.5, 1.6, 600.0, 600.0, 1000L, GRAVITY_SCENE),
        3_000L,
        MAX_WINDOW_DURATION_MS,
        500L,
        false),
    KNOCKBACK(
        Transition.NONE,
        new Authority(600.0, 1.5, 1.2, 2400.0, 1800.0, 3000L, GRAVITY_SCENE),
        2_000L,
        3_500L,
        200L,
        false);

    private final Transition transition;
    private final Authority authority;
    private final long defaultDurationMs;
    private final long maxDurationMs;
    private final long cooldownMs;
    private final boolean singleStepConsume;

    ActionType(
        Transition transition,
        Authority authority,
        long defaultDurationMs,
        long maxDurationMs,
        long cooldownMs,
        boolean singleStepConsume) {
      this.transition = transition;
      this.authority = authority;
      this.defaultDurationMs = defaultDurationMs;
      this.maxDurationMs = maxDurationMs;
      this.cooldownMs = cooldownMs;
      this.singleStepConsume = singleStepConsume;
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

    public boolean singleStepConsume() {
      return singleStepConsume;
    }
  }

  public enum GrantStatus {
    GRANTED,
    INVALID_INPUT,
    COOLDOWN_REJECTED,
    CHAIN_CAP_REACHED
  }

  public record GrantResult(
      GrantStatus status, ActionType actionType, long grantedDurationMs, long expiresAtMs) {
    public boolean granted() {
      return status == GrantStatus.GRANTED;
    }
  }

  public record WindowDecision(
      Signal signal, boolean accepted, boolean windowActive, ActionType activeAction) {}

  private static final class WindowState {
    WeakReference<Session> sessionRef;
    ActionType activeAction;
    long expiresAtMs;
    long lastGrantedAtMs = -1L;
    ActionType lastGrantedAction;
    long chainStartMs = -1L;
    long chainEndMs = -1L;

    WindowState(Session session) {
      touch(session);
    }

    void touch(Session session) {
      if (session != null && (sessionRef == null || sessionRef.get() != session)) {
        sessionRef = new WeakReference<>(session);
      }
    }

    boolean isClosedOrCollected() {
      if (sessionRef == null) {
        return true;
      }
      Session s = sessionRef.get();
      if (s == null) {
        return true;
      }
      return s.channel() != null && !s.channel().isOpen();
    }
  }

  private static final ConcurrentHashMap<String, WindowState> WINDOWS = new ConcurrentHashMap<>();

  private L057_MobilityWindowBridgeGuard() {}

  /**
   * 在技能施放或受击击飞触发时授予限时机动窗口，并桥接写入 {@link FairPlayReportBridge}。
   */
  public static GrantResult onSkillOrImpulseActivated(
      Session session, ActionType actionType, long nowMs) {
    if (actionType == null) {
      return new GrantResult(GrantStatus.INVALID_INPUT, null, 0L, 0L);
    }
    return onSkillOrImpulseActivated(session, actionType, actionType.defaultDurationMs(), nowMs);
  }

  /**
   * 带自定义期望时长的机动窗口授予入口；实际时长受单次档位上限与连续续期链硬上限双重裁剪。
   */
  public static GrantResult onSkillOrImpulseActivated(
      Session session, ActionType actionType, long requestedDurationMs, long nowMs) {
    if (session == null || actionType == null || requestedDurationMs <= 0L || nowMs < 0L) {
      return new GrantResult(GrantStatus.INVALID_INPUT, actionType, 0L, 0L);
    }
    WindowState state = stateOf(session);
    synchronized (state) {
      reclaimIfExpiredLocked(session, state, nowMs);
      if (isCooldownBlockedLocked(state, actionType, nowMs)) {
        return new GrantResult(
            GrantStatus.COOLDOWN_REJECTED, actionType, 0L, state.expiresAtMs);
      }
      long remainingChainMs = computeRemainingChainBudgetLocked(state, nowMs);
      if (remainingChainMs <= 0L) {
        return new GrantResult(
            GrantStatus.CHAIN_CAP_REACHED, actionType, 0L, state.expiresAtMs);
      }
      long singleCapMs = Math.min(actionType.maxDurationMs(), MAX_WINDOW_DURATION_MS);
      long effectiveDurationMs =
          Math.min(Math.min(requestedDurationMs, singleCapMs), remainingChainMs);
      long expiresAtMs = nowMs + effectiveDurationMs;
      state.activeAction = actionType;
      state.expiresAtMs = expiresAtMs;
      state.lastGrantedAtMs = nowMs;
      state.lastGrantedAction = actionType;
      state.chainEndMs = Math.max(state.chainEndMs, expiresAtMs);
      FairPlayReportBridge.grantMobilityWindow(
          session, actionType.transition(), actionType.authority(), effectiveDurationMs);
      return new GrantResult(GrantStatus.GRANTED, actionType, effectiveDurationMs, expiresAtMs);
    }
  }

  /**
   * 桥接校验位置同步：先按 {@code nowMs} 自动回收过期窗口，再调用 {@link FairPlayReportBridge#checkPosition}。
   */
  public static WindowDecision evaluateWithWindow(
      Database db, Session session, float[] pos, long clientTsMs, long nowMs) {
    return evaluateWithWindow(
        db, session, pos, clientTsMs, nowMs, FairPlayReportBridge.enforceReportsEnabled());
  }

  /**
   * 带显式 {@code enforce} 开关的窗口位置评估入口，便于灰度控制与确定性回归测试。
   */
  public static WindowDecision evaluateWithWindow(
      Database db, Session session, float[] pos, long clientTsMs, long nowMs, boolean enforce) {
    if (session == null || nowMs < 0L) {
      return new WindowDecision(Signal.OK, false, false, null);
    }
    if (!FairPlayReportBridge.isWithinBounds(pos)) {
      Signal geo = FairPlayReportBridge.recordGeometryViolation(db, session);
      return new WindowDecision(geo, false, false, null);
    }
    ActionType activeBefore = resolveActiveAction(session, nowMs);
    boolean windowActive = activeBefore != null;
    Signal signal = FairPlayReportBridge.checkPosition(db, session, pos, clientTsMs);
    if (windowActive && activeBefore.singleStepConsume() && signal.allowedEvent()) {
      reclaimActiveOnly(session);
    }
    boolean accepted = signal.allowedEvent() || !enforce;
    return new WindowDecision(signal, accepted, windowActive, activeBefore);
  }

  /**
   * 位置同步接受门控：结合限时机动窗口与 {@link FairPlayReportBridge#enforceReportsEnabled()} 决定是否接收位置。
   */
  public static boolean shouldAcceptWithWindow(
      Database db, Session session, float[] pos, long clientTsMs, long nowMs) {
    return evaluateWithWindow(db, session, pos, clientTsMs, nowMs).accepted();
  }

  /**
   * 显式强制开关版位置接受门控。
   */
  public static boolean shouldAcceptWithWindow(
      Database db, Session session, float[] pos, long clientTsMs, long nowMs, boolean enforce) {
    return evaluateWithWindow(db, session, pos, clientTsMs, nowMs, enforce).accepted();
  }

  /**
   * 切图、切区或角色死亡时立即清除残留机动窗口。
   */
  public static void onStageChangeOrDeath(Session session) {
    clearWindow(session);
  }

  /**
   * 主动清理指定会话的胶囊窗口状态与 {@link FairPlayReportBridge} 机动窗口。
   */
  public static void clearWindow(Session session) {
    if (session == null) {
      return;
    }
    WINDOWS.remove(sessionKey(session));
    FairPlayReportBridge.clearMobilityWindow(session);
  }

  public static boolean isWindowActive(Session session, long nowMs) {
    return resolveActiveAction(session, nowMs) != null;
  }

  public static ActionType activeAction(Session session, long nowMs) {
    return resolveActiveAction(session, nowMs);
  }

  public static int trackedSessionCount() {
    return WINDOWS.size();
  }

  private static ActionType resolveActiveAction(Session session, long nowMs) {
    if (session == null || nowMs < 0L) {
      return null;
    }
    WindowState state = WINDOWS.get(sessionKey(session));
    if (state == null) {
      return null;
    }
    synchronized (state) {
      reclaimIfExpiredLocked(session, state, nowMs);
      return state.activeAction;
    }
  }

  private static void reclaimActiveOnly(Session session) {
    WindowState state = WINDOWS.get(sessionKey(session));
    if (state != null) {
      synchronized (state) {
        state.activeAction = null;
        state.expiresAtMs = 0L;
      }
    }
    FairPlayReportBridge.clearMobilityWindow(session);
  }

  private static void reclaimIfExpiredLocked(Session session, WindowState state, long nowMs) {
    if (state.activeAction != null && nowMs > state.expiresAtMs) {
      state.activeAction = null;
      state.expiresAtMs = 0L;
      FairPlayReportBridge.clearMobilityWindow(session);
    }
  }

  private static boolean isCooldownBlockedLocked(
      WindowState state, ActionType requested, long nowMs) {
    if (state.lastGrantedAtMs < 0L) {
      return false;
    }
    boolean knockbackOverride =
        requested == ActionType.KNOCKBACK && state.lastGrantedAction != ActionType.KNOCKBACK;
    if (knockbackOverride) {
      return false;
    }
    long elapsedMs = nowMs - state.lastGrantedAtMs;
    return elapsedMs < requested.cooldownMs();
  }

  private static long computeRemainingChainBudgetLocked(WindowState state, long nowMs) {
    boolean startNewChain =
        state.chainStartMs < 0L
            || nowMs < state.chainStartMs
            || (state.activeAction == null
                && state.chainEndMs >= 0L
                && nowMs - state.chainEndMs >= CHAIN_RESET_GAP_MS);
    if (startNewChain) {
      state.chainStartMs = nowMs;
      state.chainEndMs = nowMs;
    }
    long chainDeadlineMs = state.chainStartMs + MAX_CONTINUOUS_CHAIN_MS;
    return chainDeadlineMs - nowMs;
  }

  private static WindowState stateOf(Session session) {
    String key = sessionKey(session);
    WindowState existing = WINDOWS.get(key);
    if (existing != null) {
      existing.touch(session);
      return existing;
    }
    if (WINDOWS.size() >= MAX_TRACKED_SESSIONS) {
      evictClosedSessions();
    }
    WindowState created = WINDOWS.computeIfAbsent(key, ignored -> new WindowState(session));
    created.touch(session);
    return created;
  }

  private static void evictClosedSessions() {
    for (var entry : WINDOWS.entrySet()) {
      if (entry.getValue().isClosedOrCollected()) {
        WINDOWS.remove(entry.getKey(), entry.getValue());
      }
    }
  }

  private static String sessionKey(Session session) {
    return session.id();
  }
}
