// 【模块职责】提供无状态、线程安全的场景迁移空窗防御胶囊，封堵选角未入场、城镇传送重置与副本再战重置三条未开闸跨态走私空窗。
// 【上游入口与下游输出】供 TownTravelSync、StageLobbyStateStore 重置后开闸调用及 GameHandler.dispatchTarget 未入场态前置门禁调用。
// 【线程模型与不变量】不持有任何 Session 引用，仅读取 Session 公开状态并同步检查 LoadingGate 终态；已 overflowed/expired 门禁绝不重开。
// 【安全修改指南（供人类与轻量 AI 阅读）】任何白名单或终态门禁调整后运行 python3 server-source/build.py 与 L056_TransitionWindowSmuggleTest。
package org.jfzr.redteam.guards;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.session.Session;

/**
 * Zero-conflict transition-window guard capsule (L056).
 *
 * <p>Covers three un-gated transition windows without modifying existing classes:
 *
 * <ul>
 *   <li>{@code UNENTERED_POST_SELECT}: character selected ({@code characterId > 0}), {@code
 *       !gateOpen}, and {@code currentStage == null} prior to first {@code 0x67EE StageEnter}.
 *   <li>{@code VILLAGE_TRAVEL_PENDING}: after {@code TownTravelSync.resetVillageTravelState}
 *       discards the prior gate without reopening it.
 *   <li>{@code RECHALLENGE_PENDING}: after {@code
 *       StageLobbyStateStore.resetSessionCombatRoomForRechallenge} discards the prior gate without
 *       reopening it.
 * </ul>
 */
public final class L056_TransitionWindowGuard {
  public static final String ENABLED_PROPERTY = "jfzr.guard.l056.transitionWindow";

  public static final int OP_STAGE_ENTER = 0x67EE;
  public static final int OP_REQUEST_SERVER_TIME = 0xAA5B;
  public static final int OP_LOGOFF = 0x7B9C;
  public static final int OP_SELECT_PLAYER = 0x8CAF;
  public static final int OP_LIST_PLAYERS = 0xE3BC;

  public static final String REASON_GUARD_DISABLED = "GUARD_DISABLED";
  public static final String REASON_PRE_CHARACTER = "PRE_CHARACTER";
  public static final String REASON_LOADING_GATE_ACTIVE = "LOADING_GATE_ACTIVE";
  public static final String REASON_STAGE_ENTERED = "STAGE_ENTERED";
  public static final String REASON_UNENTERED_ALLOW = "UNENTERED_ALLOWLIST_CONTROL_FRAME";
  public static final String REASON_UNENTERED_BLOCKED = "UNENTERED_STAGE_BLOCKED";

  private static final Set<Integer> UNENTERED_STAGE_ALLOWLIST =
      Set.of(
          OP_STAGE_ENTER,
          OP_REQUEST_SERVER_TIME,
          OP_LOGOFF,
          OP_SELECT_PLAYER,
          OP_LIST_PLAYERS);

  private static final AtomicLong BLOCKED_COUNT = new AtomicLong();
  private static final AtomicLong UNENTERED_BLOCKED_COUNT = new AtomicLong();
  private static final AtomicLong VILLAGE_TRAVEL_REOPENED_COUNT = new AtomicLong();
  private static final AtomicLong RECHALLENGE_REOPENED_COUNT = new AtomicLong();
  private static final AtomicLong TERMINAL_GATE_SKIPPED_COUNT = new AtomicLong();

  private L056_TransitionWindowGuard() {}

  public enum WindowKind {
    NONE,
    UNENTERED_POST_SELECT,
    VILLAGE_TRAVEL_PENDING,
    RECHALLENGE_PENDING
  }

  public enum GateOpenOutcome {
    OPENED,
    ALREADY_OPEN,
    SKIPPED_TERMINAL_OVERFLOWED,
    SKIPPED_TERMINAL_EXPIRED,
    SKIPPED_NULL_OR_NO_GATE,
    SKIPPED_DISABLED,
    SKIPPED_GATE_OFF
  }

  public record GateOpenResult(
      GateOpenOutcome outcome, WindowKind windowKind, boolean gateOpen, String reason) {
    public boolean isTerminalBlocked() {
      return outcome == GateOpenOutcome.SKIPPED_TERMINAL_OVERFLOWED
          || outcome == GateOpenOutcome.SKIPPED_TERMINAL_EXPIRED;
    }
  }

  public record EvaluationDecision(
      boolean allowed, WindowKind windowKind, int opcode, String reasonCode) {
    public String opcodeHex() {
      return String.format("0x%04X", opcode & 0xFFFF);
    }
  }

  public record DiagnosticsSnapshot(
      long totalBlocked,
      long unenteredBlocked,
      long villageTravelReopened,
      long rechallengeReopened,
      long terminalGateSkipped) {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  }

  public static Set<Integer> unenteredAllowlist() {
    return UNENTERED_STAGE_ALLOWLIST;
  }

  public static boolean isUnenteredPostSelect(Session session) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    LoadingGate gate = session.gate();
    if (gate != null && gate.isOpen()) {
      return false;
    }
    String stage = session.currentStage();
    return stage == null || stage.isBlank();
  }

  /**
   * Safely reopens {@link LoadingGate} after a transition reset discards the previous gate.
   *
   * <p>Never reopens a gate that has entered a terminal {@code overflowed} or {@code expired}
   * state. Intended for 1-line wiring in {@code TownTravelSync.resetVillageTravelState} and {@code
   * StageLobbyStateStore.resetSessionCombatRoomForRechallenge}.
   */
  public static GateOpenResult ensureGateOpenedAfterReset(Session session, String reason) {
    String effectiveReason = normalizeReason(reason);
    WindowKind kind = classifyResetWindow(effectiveReason);
    if (!isEnabled()) {
      return new GateOpenResult(
          GateOpenOutcome.SKIPPED_DISABLED, kind, false, REASON_GUARD_DISABLED);
    }
    if (session == null || session.gate() == null) {
      return new GateOpenResult(
          GateOpenOutcome.SKIPPED_NULL_OR_NO_GATE, kind, false, effectiveReason);
    }
    LoadingGate gate = session.gate();
    synchronized (gate) {
      return openGateLocked(gate, kind, effectiveReason);
    }
  }

  /**
   * Evaluates an inbound C2S opcode when a session has selected a character but has not yet entered
   * any stage ({@code characterId > 0 && !gateOpen && currentStage == null}).
   */
  public static EvaluationDecision evaluateUnenteredStage(Session session, int opcode) {
    if (!isEnabled()) {
      return new EvaluationDecision(true, WindowKind.NONE, opcode, REASON_GUARD_DISABLED);
    }
    if (session == null || session.characterId() <= 0) {
      return new EvaluationDecision(true, WindowKind.NONE, opcode, REASON_PRE_CHARACTER);
    }
    LoadingGate gate = session.gate();
    if (gate != null && gate.isOpen()) {
      return new EvaluationDecision(true, WindowKind.NONE, opcode, REASON_LOADING_GATE_ACTIVE);
    }
    String stage = session.currentStage();
    if (stage != null && !stage.isBlank()) {
      return new EvaluationDecision(true, WindowKind.NONE, opcode, REASON_STAGE_ENTERED);
    }
    if (UNENTERED_STAGE_ALLOWLIST.contains(opcode)) {
      return new EvaluationDecision(
          true, WindowKind.UNENTERED_POST_SELECT, opcode, REASON_UNENTERED_ALLOW);
    }
    BLOCKED_COUNT.incrementAndGet();
    UNENTERED_BLOCKED_COUNT.incrementAndGet();
    return new EvaluationDecision(
        false, WindowKind.UNENTERED_POST_SELECT, opcode, REASON_UNENTERED_BLOCKED);
  }

  /**
   * One-line wiring entrypoint for {@code GameHandler.dispatchTarget}.
   *
   * @return {@code true} if the packet must be rejected immediately without downstream dispatch.
   */
  public static boolean shouldBlockUnenteredStage(Session session, int opcode) {
    return !evaluateUnenteredStage(session, opcode).allowed();
  }

  public static long blockedCount() {
    return BLOCKED_COUNT.get();
  }

  public static DiagnosticsSnapshot snapshot() {
    return new DiagnosticsSnapshot(
        BLOCKED_COUNT.get(),
        UNENTERED_BLOCKED_COUNT.get(),
        VILLAGE_TRAVEL_REOPENED_COUNT.get(),
        RECHALLENGE_REOPENED_COUNT.get(),
        TERMINAL_GATE_SKIPPED_COUNT.get());
  }

  public static void resetDiagnosticsForTest() {
    BLOCKED_COUNT.set(0L);
    UNENTERED_BLOCKED_COUNT.set(0L);
    VILLAGE_TRAVEL_REOPENED_COUNT.set(0L);
    RECHALLENGE_REOPENED_COUNT.set(0L);
    TERMINAL_GATE_SKIPPED_COUNT.set(0L);
  }

  private static GateOpenResult openGateLocked(
      LoadingGate gate, WindowKind kind, String effectiveReason) {
    if (gate.overflowed()) {
      TERMINAL_GATE_SKIPPED_COUNT.incrementAndGet();
      return new GateOpenResult(
          GateOpenOutcome.SKIPPED_TERMINAL_OVERFLOWED, kind, false, effectiveReason);
    }
    if (gate.expired()) {
      TERMINAL_GATE_SKIPPED_COUNT.incrementAndGet();
      return new GateOpenResult(
          GateOpenOutcome.SKIPPED_TERMINAL_EXPIRED, kind, false, effectiveReason);
    }
    if (gate.isOpen()) {
      return new GateOpenResult(GateOpenOutcome.ALREADY_OPEN, kind, true, effectiveReason);
    }
    boolean opened = gate.open(effectiveReason);
    if (!opened) {
      return new GateOpenResult(
          GateOpenOutcome.SKIPPED_GATE_OFF, kind, gate.isOpen(), effectiveReason);
    }
    recordReopened(kind);
    return new GateOpenResult(GateOpenOutcome.OPENED, kind, true, effectiveReason);
  }

  private static void recordReopened(WindowKind kind) {
    if (kind == WindowKind.VILLAGE_TRAVEL_PENDING) {
      VILLAGE_TRAVEL_REOPENED_COUNT.incrementAndGet();
    } else if (kind == WindowKind.RECHALLENGE_PENDING) {
      RECHALLENGE_REOPENED_COUNT.incrementAndGet();
    }
  }

  private static WindowKind classifyResetWindow(String reason) {
    String lower = reason.toLowerCase(Locale.ROOT);
    if (lower.contains("rechallenge") || lower.contains("0xbdd4")) {
      return WindowKind.RECHALLENGE_PENDING;
    }
    if (lower.contains("village")
        || lower.contains("travel")
        || lower.contains("0xee28")
        || lower.contains("0xe760")) {
      return WindowKind.VILLAGE_TRAVEL_PENDING;
    }
    return WindowKind.NONE;
  }

  private static String normalizeReason(String reason) {
    if (reason == null || reason.isBlank()) {
      return "L056_TransitionWindowGuard.reset";
    }
    return reason.trim();
  }
}
