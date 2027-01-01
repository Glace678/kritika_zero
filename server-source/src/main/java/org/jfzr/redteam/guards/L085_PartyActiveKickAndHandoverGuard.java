// 【模块职责】提供组队活跃副本禁踢/延迟踢出决策门禁与受活跃副本及最小宽限阈值约束的队长移交防抢权门禁。
// 【上游入口与下游输出】供 PartyRuntimeService.kick 与 reconcileGraceLeaderLocked 维护窗口单行委托调用，输出不可变判定结果与锁外延迟踢人排空。
// 【线程模型与不变量】移交判定纯无状态可并发调用；每队延迟踢人队列单锁入队、原子摘除后严格在锁外执行回调，零跨锁嵌套。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后须运行 python3 server-source/build.py 并执行 L085_PartyActiveKickAndHandoverRaceTest 验证。

package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyRuntimeService;

/**
 * Independent defense capsule blocking active-dungeon contributor kicks and 0ms offline leader
 * handovers during disconnect grace windows.
 */
public final class L085_PartyActiveKickAndHandoverGuard {
  public static final long DEFAULT_DISCONNECT_GRACE_MS =
      PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS;
  public static final long DEFAULT_IDLE_HANDOVER_CAP_MS = 30_000L;

  public static final String REASON_NO_ACTIVE_RUN = "NO_ACTIVE_RUN";
  public static final String REASON_ACTIVE_DUNGEON_KICK_FORBIDDEN = "ACTIVE_DUNGEON_KICK_FORBIDDEN";
  public static final String REASON_ACTIVE_DUNGEON_KICK_DEFERRED = "ACTIVE_DUNGEON_KICK_DEFERRED";
  public static final String REASON_INVALID_TARGET = "INVALID_TARGET";
  public static final String REASON_ACTIVE_RUN_KICK_HANDOVER_BLOCKED =
      "ACTIVE_RUN_KICK_HANDOVER_BLOCKED";
  public static final String REASON_GRACE_WINDOW_PROTECTED = "GRACE_WINDOW_PROTECTED";
  public static final String REASON_HANDOVER_THRESHOLD_SATISFIED = "HANDOVER_THRESHOLD_SATISFIED";
  public static final String REASON_INVALID_DISCONNECT_TIMESTAMP = "INVALID_DISCONNECT_TIMESTAMP";

  public enum KickPolicy {
    FORBID_DURING_ACTIVE_RUN,
    DEFER_UNTIL_RUN_END
  }

  public record KickGateDecision(
      boolean allowed,
      boolean deferred,
      String reason,
      int partySerial,
      int actorCharId,
      int targetCharId) {}

  public record DeferredKickRequest(
      int partySerial, int actorCharId, int targetCharId, long requestedAtMs) {}

  public record HandoverDecision(
      boolean handoverAllowed,
      String reason,
      long elapsedMs,
      long effectiveThresholdMs,
      boolean hasActiveRun,
      boolean inKickPath) {}

  private final ConcurrentHashMap<Integer, Map<Integer, DeferredKickRequest>> deferredKicks =
      new ConcurrentHashMap<>();

  public KickGateDecision evaluateKickGate(
      PartyDungeonSync dungeonSync, int partySerial, int actorCharId, int targetCharId) {
    return evaluateKickGate(
        dungeonSync, partySerial, actorCharId, targetCharId, KickPolicy.FORBID_DURING_ACTIVE_RUN);
  }

  public KickGateDecision evaluateKickGate(
      PartyDungeonSync dungeonSync,
      int partySerial,
      int actorCharId,
      int targetCharId,
      KickPolicy policy) {
    if (targetCharId <= 0 || targetCharId == actorCharId) {
      return new KickGateDecision(
          false, false, REASON_INVALID_TARGET, partySerial, actorCharId, targetCharId);
    }
    if (dungeonSync == null || !dungeonSync.hasActiveRun(partySerial)) {
      return new KickGateDecision(
          true, false, REASON_NO_ACTIVE_RUN, partySerial, actorCharId, targetCharId);
    }
    KickPolicy effectivePolicy =
        policy == null ? KickPolicy.FORBID_DURING_ACTIVE_RUN : policy;
    if (effectivePolicy == KickPolicy.DEFER_UNTIL_RUN_END) {
      enqueueDeferredKick(partySerial, actorCharId, targetCharId);
      return new KickGateDecision(
          false, true, REASON_ACTIVE_DUNGEON_KICK_DEFERRED, partySerial, actorCharId, targetCharId);
    }
    return new KickGateDecision(
        false, false, REASON_ACTIVE_DUNGEON_KICK_FORBIDDEN, partySerial, actorCharId, targetCharId);
  }

  private void enqueueDeferredKick(int partySerial, int actorCharId, int targetCharId) {
    Map<Integer, DeferredKickRequest> queue =
        deferredKicks.computeIfAbsent(partySerial, k -> new LinkedHashMap<>());
    DeferredKickRequest req =
        new DeferredKickRequest(partySerial, actorCharId, targetCharId, System.currentTimeMillis());
    synchronized (queue) {
      queue.putIfAbsent(targetCharId, req);
    }
  }

  public List<DeferredKickRequest> peekDeferredKicks(int partySerial) {
    Map<Integer, DeferredKickRequest> queue = deferredKicks.get(partySerial);
    if (queue == null) {
      return List.of();
    }
    synchronized (queue) {
      return List.copyOf(queue.values());
    }
  }

  public void clearDeferredKicks(int partySerial) {
    Map<Integer, DeferredKickRequest> queue = deferredKicks.remove(partySerial);
    if (queue == null) {
      return;
    }
    synchronized (queue) {
      queue.clear();
    }
  }

  public int flushDeferredKicks(
      int partySerial, Consumer<DeferredKickRequest> kickExecutor) {
    return flushDeferredKicks(null, partySerial, kickExecutor);
  }

  public int flushDeferredKicks(
      PartyDungeonSync dungeonSync, int partySerial, Consumer<DeferredKickRequest> kickExecutor) {
    if (dungeonSync != null && dungeonSync.hasActiveRun(partySerial)) {
      return 0;
    }
    List<DeferredKickRequest> drained = drainDeferredKicks(partySerial);
    if (kickExecutor == null || drained.isEmpty()) {
      return 0;
    }
    for (DeferredKickRequest request : drained) {
      kickExecutor.accept(request);
    }
    return drained.size();
  }

  private List<DeferredKickRequest> drainDeferredKicks(int partySerial) {
    Map<Integer, DeferredKickRequest> queue = deferredKicks.remove(partySerial);
    if (queue == null) {
      return List.of();
    }
    synchronized (queue) {
      List<DeferredKickRequest> drained = new ArrayList<>(queue.values());
      queue.clear();
      return List.copyOf(drained);
    }
  }

  public static long resolveEffectiveHandoverThresholdMs(
      long configuredHandoverMs, long disconnectGraceMs, boolean hasActiveRun) {
    long safeGraceMs =
        disconnectGraceMs > 0L ? disconnectGraceMs : DEFAULT_DISCONNECT_GRACE_MS;
    if (hasActiveRun) {
      return Math.max(safeGraceMs, DEFAULT_DISCONNECT_GRACE_MS);
    }
    if (configuredHandoverMs <= 0L) {
      return Math.min(DEFAULT_IDLE_HANDOVER_CAP_MS, safeGraceMs);
    }
    return Math.min(configuredHandoverMs, safeGraceMs);
  }

  public static HandoverDecision evaluateGraceLeaderHandover(
      long disconnectedAtMs,
      long nowMs,
      long configuredHandoverMs,
      long disconnectGraceMs,
      boolean hasActiveRun,
      boolean inKickPath) {
    long effectiveThresholdMs =
        resolveEffectiveHandoverThresholdMs(configuredHandoverMs, disconnectGraceMs, hasActiveRun);
    long elapsedMs = disconnectedAtMs <= 0L ? 0L : Math.max(0L, nowMs - disconnectedAtMs);
    if (inKickPath && hasActiveRun) {
      return new HandoverDecision(
          false,
          REASON_ACTIVE_RUN_KICK_HANDOVER_BLOCKED,
          elapsedMs,
          effectiveThresholdMs,
          true,
          true);
    }
    if (disconnectedAtMs <= 0L || nowMs < disconnectedAtMs) {
      return new HandoverDecision(
          false,
          REASON_INVALID_DISCONNECT_TIMESTAMP,
          0L,
          effectiveThresholdMs,
          hasActiveRun,
          inKickPath);
    }
    if (elapsedMs < effectiveThresholdMs) {
      return new HandoverDecision(
          false,
          REASON_GRACE_WINDOW_PROTECTED,
          elapsedMs,
          effectiveThresholdMs,
          hasActiveRun,
          inKickPath);
    }
    return new HandoverDecision(
        true,
        REASON_HANDOVER_THRESHOLD_SATISFIED,
        elapsedMs,
        effectiveThresholdMs,
        hasActiveRun,
        inKickPath);
  }
}
