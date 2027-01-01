// 【模块职责】提供组队活跃副本禁踢/延迟踢出决策门禁与受活跃副本和最小宽限阈值约束的断线队长移交门禁。
// 【上游入口与下游输出】供 PartyRuntimeService.kick 与 reconcileGraceLeaderLocked 单行委派调用，输出无副作用决策或锁外排空延迟踢出队列。
// 【线程模型与不变量】无跨锁嵌套；延迟踢出队列按 partySerial 分桶并在释放内部锁后执行回调；活跃副本期间严禁 0ms 瞬时夺权。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后须运行 python3 server-source/build.py 并执行 L085_PartyActiveKickAndHandoverRaceTest 与 WorldBossRaidRewardRaceTest。

package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;
import org.jfzr.party.PartyDungeonSync;

/** Independent defense capsule guarding active-run kicks and grace-period leader handover. */
public final class L085_PartyActiveKickAndHandoverGuard {
  public static final long DEFAULT_MIN_ACTIVE_GRACE_MS = 120_000L;
  public static final long DEFAULT_IDLE_HANDOVER_FALLBACK_MS = 30_000L;

  public static final String REASON_NO_ACTIVE_RUN = "NO_ACTIVE_RUN";
  public static final String REASON_KICK_FORBIDDEN = "ACTIVE_DUNGEON_KICK_FORBIDDEN";
  public static final String REASON_KICK_DEFERRED = "ACTIVE_DUNGEON_KICK_DEFERRED";
  public static final String REASON_ACTIVE_RUN_KICK_HANDOVER_BLOCKED =
      "ACTIVE_RUN_KICK_HANDOVER_BLOCKED";
  public static final String REASON_GRACE_PERIOD_ACTIVE = "LEADER_DISCONNECT_GRACE_ACTIVE";
  public static final String REASON_HANDOVER_ALLOWED = "HANDOVER_ALLOWED";
  public static final String REASON_INVALID_DISCONNECT_TIMESTAMP =
      "INVALID_DISCONNECT_TIMESTAMP";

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

  public record HandoverDecision(
      boolean handoverAllowed,
      long elapsedMs,
      long effectiveThresholdMs,
      String reason) {}

  private final ConcurrentHashMap<Integer, Set<Integer>> deferredKicks = new ConcurrentHashMap<>();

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
    KickPolicy effectivePolicy =
        policy == null ? KickPolicy.FORBID_DURING_ACTIVE_RUN : policy;
    if (dungeonSync == null || !dungeonSync.hasActiveRun(partySerial)) {
      return new KickGateDecision(
          true, false, REASON_NO_ACTIVE_RUN, partySerial, actorCharId, targetCharId);
    }
    if (effectivePolicy == KickPolicy.DEFER_UNTIL_RUN_END && targetCharId > 0) {
      enqueueDeferredKick(partySerial, targetCharId);
      return new KickGateDecision(
          false, true, REASON_KICK_DEFERRED, partySerial, actorCharId, targetCharId);
    }
    return new KickGateDecision(
        false, false, REASON_KICK_FORBIDDEN, partySerial, actorCharId, targetCharId);
  }

  private void enqueueDeferredKick(int partySerial, int targetCharId) {
    Set<Integer> queue = deferredKicks.computeIfAbsent(partySerial, k -> new LinkedHashSet<>());
    synchronized (queue) {
      queue.add(targetCharId);
    }
  }

  public List<Integer> peekDeferredKicks(int partySerial) {
    Set<Integer> queue = deferredKicks.get(partySerial);
    if (queue == null) {
      return List.of();
    }
    synchronized (queue) {
      return List.copyOf(queue);
    }
  }

  public List<Integer> drainDeferredKicks(int partySerial) {
    Set<Integer> queue = deferredKicks.remove(partySerial);
    if (queue == null) {
      return List.of();
    }
    synchronized (queue) {
      List<Integer> drained = new ArrayList<>(queue);
      queue.clear();
      return List.copyOf(drained);
    }
  }

  public int flushDeferredKicks(int partySerial, IntConsumer kickExecutor) {
    List<Integer> targets = drainDeferredKicks(partySerial);
    if (kickExecutor == null || targets.isEmpty()) {
      return 0;
    }
    for (int targetCharId : targets) {
      kickExecutor.accept(targetCharId);
    }
    return targets.size();
  }

  public void clearDeferredKicks(int partySerial) {
    deferredKicks.remove(partySerial);
  }

  public static long resolveEffectiveHandoverThresholdMs(
      long configuredHandoverMs, long disconnectGraceMs, boolean hasActiveRun) {
    long safeGraceMs =
        disconnectGraceMs > 0L ? disconnectGraceMs : DEFAULT_MIN_ACTIVE_GRACE_MS;
    if (hasActiveRun) {
      return Math.max(safeGraceMs, DEFAULT_MIN_ACTIVE_GRACE_MS);
    }
    if (configuredHandoverMs <= 0L) {
      return Math.min(DEFAULT_IDLE_HANDOVER_FALLBACK_MS, safeGraceMs);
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
    long thresholdMs =
        resolveEffectiveHandoverThresholdMs(configuredHandoverMs, disconnectGraceMs, hasActiveRun);
    long elapsedMs =
        disconnectedAtMs > 0L && nowMs >= disconnectedAtMs ? nowMs - disconnectedAtMs : 0L;
    if (inKickPath && hasActiveRun) {
      return new HandoverDecision(
          false, elapsedMs, thresholdMs, REASON_ACTIVE_RUN_KICK_HANDOVER_BLOCKED);
    }
    if (disconnectedAtMs <= 0L || nowMs < disconnectedAtMs) {
      return new HandoverDecision(
          false, 0L, thresholdMs, REASON_INVALID_DISCONNECT_TIMESTAMP);
    }
    if (elapsedMs < thresholdMs) {
      return new HandoverDecision(false, elapsedMs, thresholdMs, REASON_GRACE_PERIOD_ACTIVE);
    }
    return new HandoverDecision(true, elapsedMs, thresholdMs, REASON_HANDOVER_ALLOWED);
  }
}
