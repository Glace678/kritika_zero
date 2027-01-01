// 【模块职责】提供组队副本增强生命周期防御胶囊：统一弃本中止判定、静默删局补发、每队代际串行排空、防ABA回城校验与主城重连掉落门禁。
// 【上游入口与下游输出】供 PartyDungeonSync、PartyRuntimeService 与 PartyState 维护窗口单行委托调用，输出决策或锁外有序回调。
// 【线程模型与不变量】所有监听器回调均在释放业务锁与 PartyChannel 锁后串行排空执行；同队 gen=N 终结必先于 gen=N+1 开始，同 runId 仅终结一次。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后须构建 server.jar 并运行 L085_PartyDungeonLifecycleOrderRaceTest 与 WorldBossRaidRewardRaceTest。

package org.jfzr.redteam.guards;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.session.Session;

/**
 * Independent V2 defense capsule for normal party dungeon lifecycle ordering, abort classification,
 * ABA-safe village return validation, and town-reconnect loot eligibility gating.
 */
public final class L085_PartyDungeonLifecycleV2Guard {
  public static final String REASON_ALL_MEMBERS_LEFT = "ALL_MEMBERS_LEFT";
  public static final String REASON_ENTER_WAITING_EMPTY = "ENTER_WAITING_EMPTY";
  public static final String REASON_EMPTY_PARTY_SNAPSHOT = "EMPTY_PARTY_SNAPSHOT";
  public static final String REASON_ALL_MEMBERS_DISCONNECTED = "ALL_MEMBERS_DISCONNECTED";
  public static final String REASON_STALE_IDLE_TIMEOUT = "STALE_IDLE_TIMEOUT";
  public static final String REASON_STALE_RUN_IGNORED = "STALE_RUN_IGNORED";
  public static final String REASON_NO_ACTIVE_RUN = "NO_ACTIVE_RUN";

  public enum EventKind {
    STARTED,
    COMPLETED,
    ABORTED
  }

  public enum VillageReturnOutcome {
    APPLIED_STILL_ACTIVE,
    ABORTED_LAST_MEMBER,
    STALE_RUN_IGNORED,
    NO_ACTIVE_RUN
  }

  public record GuardedTermination(
      PartyDungeonSync.RunSnapshot run, boolean aborted, String reason) {}

  public record VillageReturnResult(
      VillageReturnOutcome outcome, PartyDungeonSync.RunSnapshot snapshot, String reason) {}

  private static final class PartyChannel {
    final AtomicLong generationAllocator = new AtomicLong(0L);
    long nextExpectedGen = 1L;
    boolean startedDelivered;
    boolean draining;
    final Set<Long> requiresStartGens = new HashSet<>();
    final Map<Long, Runnable> pendingStarts = new HashMap<>();
    final Map<Long, Runnable> pendingTerminations = new HashMap<>();
  }

  private final ConcurrentHashMap<Integer, PartyChannel> channels = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Boolean> terminatedRuns = new ConcurrentHashMap<>();

  public GuardedTermination classifyExitTermination(
      PartyDungeonSync.RunSnapshot snap,
      int inDungeonCount,
      boolean explicitlyCompleted,
      String abortReason) {
    if (snap == null) {
      return null;
    }
    if (explicitlyCompleted) {
      return new GuardedTermination(snap, false, "");
    }
    if (inDungeonCount <= 0 || snap.completed() || snap.memberVitals().isEmpty()) {
      String reason = normalizeReason(abortReason, REASON_ALL_MEMBERS_LEFT);
      return new GuardedTermination(snap, true, reason);
    }
    return null;
  }

  public PartyDungeonSync.RunSnapshot abortSilentCleanupGuarded(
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
    String normalized = normalizeReason(reason, "ABORTED");
    long gen = resolveActiveOrStandaloneGeneration(partySerial);
    GuardedTermination termination = new GuardedTermination(snap, true, normalized);
    dispatchOrdered(
        partySerial, gen, EventKind.ABORTED, () -> invokeTermination(termination, listener));
    return snap;
  }

  public boolean deliverTermination(
      GuardedTermination termination, PartyDungeonSync.DungeonEventListener listener) {
    if (termination == null || termination.run() == null) {
      return false;
    }
    int partySerial = termination.run().partySerial();
    long gen = resolveActiveOrStandaloneGeneration(partySerial);
    return deliverTermination(gen, termination, listener);
  }

  public boolean deliverTermination(
      long gen, GuardedTermination termination, PartyDungeonSync.DungeonEventListener listener) {
    if (termination == null || termination.run() == null || gen <= 0L) {
      return false;
    }
    PartyDungeonSync.RunSnapshot run = termination.run();
    if (!claimRunTermination(run.runId())) {
      return false;
    }
    EventKind kind = termination.aborted() ? EventKind.ABORTED : EventKind.COMPLETED;
    return dispatchOrdered(
        run.partySerial(), gen, kind, () -> invokeTermination(termination, listener));
  }

  public VillageReturnResult markMemberReturnedToVillageGuarded(
      PartyDungeonSync sync,
      int partySerial,
      String expectedRunId,
      int characterId,
      PartyDungeonSync.DungeonEventListener listener) {
    if (sync == null) {
      return new VillageReturnResult(VillageReturnOutcome.NO_ACTIVE_RUN, null, REASON_NO_ACTIVE_RUN);
    }
    PartyDungeonSync.RunSnapshot active = sync.snapshot(partySerial);
    if (isBlank(expectedRunId) || !isMatchingActiveRun(active, expectedRunId)) {
      return new VillageReturnResult(
          VillageReturnOutcome.STALE_RUN_IGNORED, active, REASON_STALE_RUN_IGNORED);
    }
    PartyDungeonSync.RunSnapshot after = sync.markMemberReturnedToVillage(partySerial, characterId);
    if (after == null) {
      return new VillageReturnResult(VillageReturnOutcome.NO_ACTIVE_RUN, null, REASON_NO_ACTIVE_RUN);
    }
    if (after.completed()) {
      GuardedTermination termination =
          classifyExitTermination(after, 0, false, REASON_ALL_MEMBERS_LEFT);
      deliverTermination(termination, listener);
      return new VillageReturnResult(
          VillageReturnOutcome.ABORTED_LAST_MEMBER, after, REASON_ALL_MEMBERS_LEFT);
    }
    return new VillageReturnResult(VillageReturnOutcome.APPLIED_STILL_ACTIVE, after, "");
  }

  public boolean shouldRestoreDungeonReconnect(
      Session activeSession, PartyDungeonSync.RunSnapshot activeRun) {
    if (activeSession == null || activeRun == null || activeRun.completed()) {
      return false;
    }
    if (isBlank(activeSession.dungeonRunId())) {
      return false;
    }
    String runStage = activeRun.stageId();
    return !isBlank(runStage) && runStage.equals(activeSession.currentStage());
  }

  public boolean shouldEvictReconnectedVillageMember(
      Session activeSession, PartyDungeonSync.RunSnapshot activeRun) {
    if (activeSession == null || activeRun == null || activeRun.completed()) {
      return false;
    }
    return !shouldRestoreDungeonReconnect(activeSession, activeRun);
  }

  public long allocateRunGeneration(int partySerial) {
    PartyChannel channel = channelOf(partySerial);
    synchronized (channel) {
      long gen = channel.generationAllocator.incrementAndGet();
      channel.requiresStartGens.add(gen);
      return gen;
    }
  }

  public long currentRunGeneration(int partySerial) {
    PartyChannel channel = channels.get(partySerial);
    return channel == null ? 0L : channel.generationAllocator.get();
  }

  public boolean dispatchOrdered(
      int partySerial, long gen, EventKind kind, Runnable delivery) {
    if (gen <= 0L || kind == null || delivery == null) {
      return false;
    }
    PartyChannel channel = channelOf(partySerial);
    boolean becomeDrainer;
    synchronized (channel) {
      if (!enqueueLocked(channel, gen, kind, delivery)) {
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
      channel.requiresStartGens.add(gen);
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
        channel.requiresStartGens.remove(expected);
        return startTask;
      }
      if (!channel.requiresStartGens.contains(expected)) {
        return pollTerminationLocked(channel, expected);
      }
      return null;
    }
    return pollTerminationLocked(channel, expected);
  }

  private Runnable pollTerminationLocked(PartyChannel channel, long expected) {
    Runnable termTask = channel.pendingTerminations.remove(expected);
    if (termTask == null) {
      return null;
    }
    channel.nextExpectedGen = expected + 1L;
    channel.startedDelivered = false;
    channel.requiresStartGens.remove(expected);
    return termTask;
  }

  private long resolveActiveOrStandaloneGeneration(int partySerial) {
    PartyChannel channel = channelOf(partySerial);
    synchronized (channel) {
      long current = channel.generationAllocator.get();
      if (current >= channel.nextExpectedGen) {
        return current;
      }
      return channel.generationAllocator.incrementAndGet();
    }
  }

  private boolean claimRunTermination(String runId) {
    if (isBlank(runId)) {
      return true;
    }
    return terminatedRuns.putIfAbsent(runId, Boolean.TRUE) == null;
  }

  private void invokeTermination(
      GuardedTermination termination, PartyDungeonSync.DungeonEventListener listener) {
    if (listener == null) {
      return;
    }
    if (termination.aborted()) {
      listener.onRunAborted(termination.run(), termination.reason());
    } else {
      listener.onRunCompleted(termination.run());
    }
  }

  private PartyChannel channelOf(int partySerial) {
    return channels.computeIfAbsent(partySerial, k -> new PartyChannel());
  }

  private static boolean isMatchingActiveRun(
      PartyDungeonSync.RunSnapshot active, String expectedRunId) {
    return active != null && !active.completed() && expectedRunId.equals(active.runId());
  }

  private static String normalizeReason(String reason, String fallback) {
    return isBlank(reason) ? fallback : reason;
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
