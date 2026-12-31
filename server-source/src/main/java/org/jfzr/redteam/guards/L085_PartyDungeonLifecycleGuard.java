// 【模块职责】提供组队活跃副本禁踢/延迟踢出决策、离队清空异常中止判定、全员断线/入场等待中止补发与按代际串行生命周期派发。
// 【上游入口与下游输出】供 PartyRuntimeService 踢人/断线/入场清理与 PartyDungeonSync 终局回调单行委托调用，输出决策或有序监听器投递。
// 【线程模型与不变量】所有回调均在释放 PartyState/PartyDungeonSync 锁后经每队非阻塞排空循环串行投递；同队 gen=N 结束必先于 gen=N+1 开始。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后须构建 server.jar 并执行 WorldBossRaidRewardRaceTest 验证禁踢、中止语义与 32 线程保序。

package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;
import org.jfzr.party.PartyDungeonSync;

/** Independent defense capsule guarding active party dungeon kicks and lifecycle ordering. */
public final class L085_PartyDungeonLifecycleGuard {
  public static final String REASON_NO_ACTIVE_RUN = "NO_ACTIVE_RUN";
  public static final String REASON_KICK_FORBIDDEN = "ACTIVE_DUNGEON_KICK_FORBIDDEN";
  public static final String REASON_KICK_DEFERRED = "ACTIVE_DUNGEON_KICK_DEFERRED";
  public static final String REASON_ALL_MEMBERS_LEFT = "ALL_MEMBERS_LEFT";
  public static final String REASON_ALL_MEMBERS_DISCONNECTED = "ALL_MEMBERS_DISCONNECTED";
  public static final String REASON_ENTER_WAITING_EMPTY = "ENTER_WAITING_EMPTY";
  public static final String REASON_STALE_IDLE_TIMEOUT = "STALE_IDLE_TIMEOUT";

  public enum KickPolicy {
    FORBID_DURING_ACTIVE_RUN,
    DEFER_UNTIL_RUN_END
  }

  public enum EventKind {
    STARTED,
    COMPLETED,
    ABORTED
  }

  public record KickDecision(
      boolean allowed, boolean deferred, String reason, int partySerial, int targetCharId) {}

  public record GuardedTermination(
      PartyDungeonSync.RunSnapshot run, boolean aborted, String reason) {}

  private static final class PartyChannel {
    final AtomicLong generationAllocator = new AtomicLong(0L);
    long nextExpectedGen = 1L;
    boolean startedDelivered;
    boolean everSawStart;
    boolean draining;
    final Map<Long, Runnable> pendingStarts = new HashMap<>();
    final Map<Long, Runnable> pendingTerminations = new HashMap<>();
  }

  private final ConcurrentHashMap<Integer, Set<Integer>> pendingKicks = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, PartyChannel> channels = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Boolean> terminatedRuns = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Long> lastActivityByRunId = new ConcurrentHashMap<>();
  private volatile BiConsumer<Integer, Integer> deferredKickHandler;

  public void setDeferredKickHandler(BiConsumer<Integer, Integer> handler) {
    this.deferredKickHandler = handler;
  }

  public KickDecision evaluateKickDuringActiveRun(
      PartyDungeonSync dungeonSync, int partySerial, int targetCharId) {
    return evaluateKickDuringActiveRun(
        dungeonSync, partySerial, targetCharId, KickPolicy.FORBID_DURING_ACTIVE_RUN);
  }

  public KickDecision evaluateKickDuringActiveRun(
      PartyDungeonSync dungeonSync, int partySerial, int targetCharId, KickPolicy policy) {
    KickPolicy effectivePolicy =
        policy == null ? KickPolicy.FORBID_DURING_ACTIVE_RUN : policy;
    if (dungeonSync == null || !dungeonSync.hasActiveRun(partySerial)) {
      return new KickDecision(true, false, REASON_NO_ACTIVE_RUN, partySerial, targetCharId);
    }
    if (effectivePolicy == KickPolicy.DEFER_UNTIL_RUN_END) {
      enqueuePendingKick(partySerial, targetCharId);
      return new KickDecision(false, true, REASON_KICK_DEFERRED, partySerial, targetCharId);
    }
    return new KickDecision(false, false, REASON_KICK_FORBIDDEN, partySerial, targetCharId);
  }

  private void enqueuePendingKick(int partySerial, int targetCharId) {
    if (targetCharId <= 0) {
      return;
    }
    Set<Integer> queue =
        pendingKicks.computeIfAbsent(partySerial, k -> new LinkedHashSet<>());
    synchronized (queue) {
      queue.add(targetCharId);
    }
  }

  public List<Integer> peekPendingKicks(int partySerial) {
    Set<Integer> queue = pendingKicks.get(partySerial);
    if (queue == null) {
      return List.of();
    }
    synchronized (queue) {
      return List.copyOf(queue);
    }
  }

  public List<Integer> drainPendingKicks(int partySerial) {
    Set<Integer> queue = pendingKicks.remove(partySerial);
    if (queue == null) {
      return List.of();
    }
    synchronized (queue) {
      List<Integer> drained = new ArrayList<>(queue);
      queue.clear();
      return List.copyOf(drained);
    }
  }

  public int flushPendingKicks(int partySerial, IntConsumer kickExecutor) {
    List<Integer> targets = drainPendingKicks(partySerial);
    if (kickExecutor == null || targets.isEmpty()) {
      return 0;
    }
    for (int targetCharId : targets) {
      kickExecutor.accept(targetCharId);
    }
    return targets.size();
  }

  public void recordRunActivity(String runId, long nowNs) {
    if (runId != null && !runId.isBlank() && nowNs > 0L) {
      lastActivityByRunId.put(runId, nowNs);
    }
  }

  public GuardedTermination reconcileStaleRunGuarded(
      PartyDungeonSync.RunSnapshot snap, boolean explicitlyCompleted, long nowNs, long maxIdleNs) {
    if (snap == null) {
      return null;
    }
    if (explicitlyCompleted) {
      return new GuardedTermination(snap, false, "");
    }
    if (snap.completed() || snap.memberVitals().isEmpty()) {
      return new GuardedTermination(snap, true, REASON_ALL_MEMBERS_LEFT);
    }
    return evaluateIdleTimeout(snap, nowNs, maxIdleNs);
  }

  public GuardedTermination reconcileStaleRunGuarded(
      PartyDungeonSync.RunSnapshot snap,
      int inDungeonCount,
      boolean explicitlyCompleted,
      long lastActivityAtNs,
      long nowNs,
      long maxIdleNs) {
    if (snap == null) {
      return null;
    }
    if (explicitlyCompleted) {
      return new GuardedTermination(snap, false, "");
    }
    if (inDungeonCount <= 0 || snap.completed() || snap.memberVitals().isEmpty()) {
      return new GuardedTermination(snap, true, REASON_ALL_MEMBERS_LEFT);
    }
    if (maxIdleNs > 0L && lastActivityAtNs > 0L && nowNs - lastActivityAtNs >= maxIdleNs) {
      return new GuardedTermination(snap, true, REASON_STALE_IDLE_TIMEOUT);
    }
    return null;
  }

  private GuardedTermination evaluateIdleTimeout(
      PartyDungeonSync.RunSnapshot snap, long nowNs, long maxIdleNs) {
    if (maxIdleNs <= 0L) {
      return null;
    }
    Long lastNs = lastActivityByRunId.get(snap.runId());
    if (lastNs != null && nowNs - lastNs >= maxIdleNs) {
      return new GuardedTermination(snap, true, REASON_STALE_IDLE_TIMEOUT);
    }
    return null;
  }

  public boolean deliverTermination(
      GuardedTermination termination, PartyDungeonSync.DungeonEventListener listener) {
    if (termination == null || termination.run() == null) {
      return false;
    }
    PartyDungeonSync.RunSnapshot run = termination.run();
    if (!claimRunTermination(run.runId())) {
      return false;
    }
    int partySerial = run.partySerial();
    long gen = resolveActiveOrNextGeneration(partySerial);
    EventKind kind = termination.aborted() ? EventKind.ABORTED : EventKind.COMPLETED;
    return dispatchLifecycleEvent(
        partySerial,
        gen,
        kind,
        () -> invokeTerminationAndFlush(termination, listener));
  }

  public PartyDungeonSync.RunSnapshot abortAndNotifyGuarded(
      PartyDungeonSync sync,
      int partySerial,
      String reason,
      PartyDungeonSync.DungeonEventListener listener) {
    if (sync == null) {
      return null;
    }
    PartyDungeonSync.RunSnapshot snap = sync.snapshot(partySerial);
    if (snap == null || snap.completed()) {
      return null;
    }
    sync.endRun(partySerial);
    if (!claimRunTermination(snap.runId())) {
      return null;
    }
    String normalizedReason =
        (reason == null || reason.isBlank()) ? "ABORTED" : reason;
    long gen = resolveActiveOrNextGeneration(partySerial);
    GuardedTermination termination = new GuardedTermination(snap, true, normalizedReason);
    dispatchLifecycleEvent(
        partySerial,
        gen,
        EventKind.ABORTED,
        () -> invokeTerminationAndFlush(termination, listener));
    return snap;
  }

  private void invokeTerminationAndFlush(
      GuardedTermination termination, PartyDungeonSync.DungeonEventListener listener) {
    PartyDungeonSync.RunSnapshot run = termination.run();
    lastActivityByRunId.remove(run.runId());
    if (listener != null) {
      if (termination.aborted()) {
        listener.onRunAborted(run, termination.reason());
      } else {
        listener.onRunCompleted(run);
      }
    }
    BiConsumer<Integer, Integer> handler = deferredKickHandler;
    if (handler != null) {
      flushPendingKicks(run.partySerial(), charId -> handler.accept(run.partySerial(), charId));
    }
  }

  private boolean claimRunTermination(String runId) {
    if (runId == null || runId.isBlank()) {
      return true;
    }
    return terminatedRuns.putIfAbsent(runId, Boolean.TRUE) == null;
  }

  public long nextRunGeneration(int partySerial) {
    return channelOf(partySerial).generationAllocator.incrementAndGet();
  }

  public long currentRunGeneration(int partySerial) {
    PartyChannel channel = channels.get(partySerial);
    return channel == null ? 0L : channel.generationAllocator.get();
  }

  private long resolveActiveOrNextGeneration(int partySerial) {
    PartyChannel channel = channelOf(partySerial);
    long current = channel.generationAllocator.get();
    return current > 0L ? current : channel.generationAllocator.incrementAndGet();
  }

  private PartyChannel channelOf(int partySerial) {
    return channels.computeIfAbsent(partySerial, k -> new PartyChannel());
  }

  public boolean dispatchLifecycleEvent(
      int partySerial, long runGeneration, EventKind kind, Runnable delivery) {
    if (runGeneration <= 0L || kind == null || delivery == null) {
      return false;
    }
    PartyChannel channel = channelOf(partySerial);
    boolean becomeDrainer;
    synchronized (channel) {
      if (!enqueueLocked(channel, runGeneration, kind, delivery)) {
        return false;
      }
      if (channel.draining) {
        return true;
      }
      channel.draining = true;
      becomeDrainer = true;
    }
    if (becomeDrainer) {
      drainChannel(channel);
    }
    return true;
  }

  private boolean enqueueLocked(
      PartyChannel channel, long gen, EventKind kind, Runnable delivery) {
    if (gen < channel.nextExpectedGen) {
      return false;
    }
    if (kind == EventKind.STARTED) {
      if (gen == channel.nextExpectedGen && channel.startedDelivered) {
        return false;
      }
      channel.everSawStart = true;
      return channel.pendingStarts.putIfAbsent(gen, delivery) == null;
    }
    return channel.pendingTerminations.putIfAbsent(gen, delivery) == null;
  }

  private void drainChannel(PartyChannel channel) {
    while (true) {
      Runnable task;
      synchronized (channel) {
        task = pollNextReadyLocked(channel);
        if (task == null) {
          channel.draining = false;
          return;
        }
      }
      try {
        task.run();
      } catch (RuntimeException ex) {
        synchronized (channel) {
          channel.draining = false;
        }
        throw ex;
      }
    }
  }

  private Runnable pollNextReadyLocked(PartyChannel channel) {
    long expected = channel.nextExpectedGen;
    if (!channel.startedDelivered) {
      Runnable startTask = channel.pendingStarts.remove(expected);
      if (startTask != null) {
        channel.startedDelivered = true;
        return startTask;
      }
      if (!channel.everSawStart) {
        return pollStandaloneTerminationLocked(channel, expected);
      }
      return null;
    }
    return pollStandaloneTerminationLocked(channel, expected);
  }

  private Runnable pollStandaloneTerminationLocked(PartyChannel channel, long expected) {
    Runnable termTask = channel.pendingTerminations.remove(expected);
    if (termTask == null) {
      return null;
    }
    channel.nextExpectedGen = expected + 1L;
    channel.startedDelivered = false;
    return termTask;
  }
}
