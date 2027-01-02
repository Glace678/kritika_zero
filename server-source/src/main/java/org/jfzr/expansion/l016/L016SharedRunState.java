// 【模块职责】维护副本/队伍共享实例的 4 类彩蛋状态机，消除单 Session 隔离导致的并发翻倍风险。
// 【上游入口与下游输出】L016SecretRoomEngine 在运行期查询与原子推进门禁、雕像、乱入及宝箱状态；与 PartyDungeonSync 共享键对齐。
// 【线程模型与不变量】全部状态跃迁在 ConcurrentHashMap.compute 临界区内原子完成；单向状态机不可回退。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改状态跃迁规则后运行 L016SecretRoomEngineTest 与 L016RedTeamSecurityTest（4 线程并发用例）。

package org.jfzr.expansion.l016;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.session.Session;

/** Thread-safe shared dungeon/party run state machine for L016 easter eggs. */
public final class L016SharedRunState {
  public static final int DEFAULT_MAX_ACTIVE_RUNS = 4096;
  public static final long DEFAULT_RUN_TTL_NS = 30L * 60_000_000_000L;
  private static final long MAX_SWEEP_INTERVAL_NS = 60_000_000_000L;
  public enum DoorStatus {
    LOCKED,
    UNLOCKED
  }

  public enum StatueStatus {
    PENDING,
    SPAWNED,
    DESTROYED
  }

  public enum IntrusionStatus {
    PENDING,
    TRIGGERED,
    REWARDED
  }

  public enum ChestStatus {
    LOCKED,
    OPENED
  }

  private static final class RunInstance {
    final AtomicLong lastActivityAtNs;
    final ConcurrentHashMap<String, DoorStatus> plates = new ConcurrentHashMap<>();
    final Set<Integer> unlockedGates = ConcurrentHashMap.newKeySet();
    final Set<Integer> removedDoorBlockers = ConcurrentHashMap.newKeySet();
    final Set<String> unlockedSecretSectors = ConcurrentHashMap.newKeySet();
    final ConcurrentHashMap<Integer, StatueStatus> statues = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, IntrusionStatus> intrusions = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, ChestStatus> chests = new ConcurrentHashMap<>();

    RunInstance(long nowNs) {
      this.lastActivityAtNs = new AtomicLong(nowNs);
    }

    void touch(long nowNs) {
      lastActivityAtNs.accumulateAndGet(nowNs, Math::max);
    }
  }

  private final LongSupplier clockNs;
  private final int maxActiveRuns;
  private final long runTtlNs;
  private final long sweepIntervalNs;
  private final ConcurrentHashMap<String, RunInstance> runs = new ConcurrentHashMap<>();
  private final AtomicLong lastSweepNs = new AtomicLong(Long.MIN_VALUE);

  public L016SharedRunState() {
    this(System::nanoTime, DEFAULT_MAX_ACTIVE_RUNS, DEFAULT_RUN_TTL_NS);
  }

  public L016SharedRunState(LongSupplier clockNs, int maxActiveRuns, long runTtlNs) {
    if (maxActiveRuns <= 0) {
      throw new IllegalArgumentException("maxActiveRuns must be positive");
    }
    if (runTtlNs <= 0L) {
      throw new IllegalArgumentException("runTtlNs must be positive");
    }
    this.clockNs = clockNs == null ? System::nanoTime : clockNs;
    this.maxActiveRuns = maxActiveRuns;
    this.runTtlNs = runTtlNs;
    this.sweepIntervalNs = Math.min(MAX_SWEEP_INTERVAL_NS, Math.max(1L, runTtlNs / 2L));
  }

  public static String resolveRunKey(String partySharedRunId, Session session) {
    if (partySharedRunId != null && !partySharedRunId.isBlank()) {
      return partySharedRunId.trim();
    }
    if (session != null) {
      String dungeonRun = session.dungeonRunId();
      if (dungeonRun != null && !dungeonRun.isBlank()) {
        return dungeonRun.trim();
      }
      if (session.characterId() > 0) {
        return "SOLO:" + session.characterId();
      }
    }
    throw new IllegalArgumentException("Missing shared run key or active session");
  }

  private RunInstance instanceOf(String sharedRunId) {
    if (sharedRunId == null || sharedRunId.isBlank()) {
      throw new IllegalArgumentException("sharedRunId must not be blank");
    }
    long nowNs = clockNs.getAsLong();
    maybeSweepExpired(nowNs);
    if (!runs.containsKey(sharedRunId) && runs.size() >= maxActiveRuns) {
      sweepExpired(nowNs);
      evictUntilBelow(maxActiveRuns, sharedRunId);
    }
    RunInstance run = runs.computeIfAbsent(sharedRunId, ignored -> new RunInstance(nowNs));
    run.touch(nowNs);
    if (runs.size() > maxActiveRuns) {
      evictUntilBelow(maxActiveRuns + 1, sharedRunId);
    }
    return run;
  }

  private RunInstance existingRun(String sharedRunId) {
    if (sharedRunId == null) {
      return null;
    }
    RunInstance run = runs.get(sharedRunId);
    if (run != null) {
      run.touch(clockNs.getAsLong());
    }
    return run;
  }

  public boolean tryUnlockPlateDoor(
      String sharedRunId, String sectorId, String eventId, int warpGateId, int blockerBoxId) {
    RunInstance run = instanceOf(sharedRunId);
    String key = sectorId + ":" + eventId;
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.plates.compute(
        key,
        (k, prev) -> {
          if (prev == DoorStatus.UNLOCKED) {
            return DoorStatus.UNLOCKED;
          }
          transitioned.set(true);
          run.unlockedGates.add(warpGateId);
          run.removedDoorBlockers.add(blockerBoxId);
          return DoorStatus.UNLOCKED;
        });
    return transitioned.get();
  }

  public DoorStatus plateStatus(String sharedRunId, String sectorId, String eventId) {
    RunInstance run = existingRun(sharedRunId);
    if (run == null) {
      return DoorStatus.LOCKED;
    }
    return run.plates.getOrDefault(sectorId + ":" + eventId, DoorStatus.LOCKED);
  }

  public boolean isDoorBlockerRemoved(String sharedRunId, int blockerBoxId) {
    RunInstance run = existingRun(sharedRunId);
    return run != null && run.removedDoorBlockers.contains(blockerBoxId);
  }

  public boolean tryMarkStatueSpawned(String sharedRunId, int statueSerial) {
    RunInstance run = instanceOf(sharedRunId);
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.statues.compute(
        statueSerial,
        (k, prev) -> {
          if (prev != null && prev != StatueStatus.PENDING) {
            return prev;
          }
          transitioned.set(true);
          return StatueStatus.SPAWNED;
        });
    return transitioned.get();
  }

  public boolean tryDestroyStatue(
      String sharedRunId, int statueSerial, int hiddenWarpGateId, String targetSecretSectorId) {
    RunInstance run = instanceOf(sharedRunId);
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.statues.compute(
        statueSerial,
        (k, prev) -> {
          if (prev != StatueStatus.SPAWNED) {
            return prev;
          }
          transitioned.set(true);
          run.unlockedGates.add(hiddenWarpGateId);
          if (targetSecretSectorId != null && !targetSecretSectorId.isBlank()) {
            run.unlockedSecretSectors.add(targetSecretSectorId);
          }
          return StatueStatus.DESTROYED;
        });
    return transitioned.get();
  }

  public boolean isGateUnlocked(String sharedRunId, int warpGateId) {
    RunInstance run = existingRun(sharedRunId);
    return run != null && run.unlockedGates.contains(warpGateId);
  }

  public boolean isSecretSectorUnlocked(String sharedRunId, String secretSectorId) {
    RunInstance run = existingRun(sharedRunId);
    return run != null && run.unlockedSecretSectors.contains(secretSectorId);
  }

  public boolean tryTriggerIntrusion(String sharedRunId, String intrusionId) {
    RunInstance run = instanceOf(sharedRunId);
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.intrusions.compute(
        intrusionId,
        (k, prev) -> {
          if (prev != null && prev != IntrusionStatus.PENDING) {
            return prev;
          }
          transitioned.set(true);
          return IntrusionStatus.TRIGGERED;
        });
    return transitioned.get();
  }

  public boolean tryRewardIntrusion(String sharedRunId, String intrusionId) {
    RunInstance run = instanceOf(sharedRunId);
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.intrusions.compute(
        intrusionId,
        (k, prev) -> {
          if (prev != IntrusionStatus.TRIGGERED) {
            return prev;
          }
          transitioned.set(true);
          return IntrusionStatus.REWARDED;
        });
    return transitioned.get();
  }

  public IntrusionStatus intrusionStatus(String sharedRunId, String intrusionId) {
    RunInstance run = existingRun(sharedRunId);
    if (run == null) {
      return IntrusionStatus.PENDING;
    }
    return run.intrusions.getOrDefault(intrusionId, IntrusionStatus.PENDING);
  }

  public boolean tryClaimChest(String sharedRunId, String sectorId, String chestId) {
    RunInstance run = instanceOf(sharedRunId);
    String key = sectorId + ":" + chestId;
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.chests.compute(
        key,
        (k, prev) -> {
          if (prev == ChestStatus.OPENED) {
            return ChestStatus.OPENED;
          }
          transitioned.set(true);
          return ChestStatus.OPENED;
        });
    return transitioned.get();
  }

  public void rollbackChestClaim(String sharedRunId, String sectorId, String chestId) {
    RunInstance run = existingRun(sharedRunId);
    if (run != null) {
      run.chests.remove(sectorId + ":" + chestId, ChestStatus.OPENED);
    }
  }

  public int activeRunCount() {
    return runs.size();
  }

  public void clearRun(String sharedRunId) {
    if (sharedRunId != null) {
      runs.remove(sharedRunId);
    }
  }

  public void clearAll() {
    runs.clear();
  }

  private void maybeSweepExpired(long nowNs) {
    long previous = lastSweepNs.get();
    if (previous == Long.MIN_VALUE) {
      lastSweepNs.compareAndSet(Long.MIN_VALUE, nowNs);
      return;
    }
    if (nowNs - previous < sweepIntervalNs) {
      return;
    }
    if (lastSweepNs.compareAndSet(previous, nowNs)) {
      sweepExpired(nowNs);
    }
  }

  private void sweepExpired(long nowNs) {
    for (Map.Entry<String, RunInstance> entry : runs.entrySet()) {
      String key = entry.getKey();
      runs.computeIfPresent(
          key, (k, run) -> nowNs - run.lastActivityAtNs.get() >= runTtlNs ? null : run);
    }
  }

  private void evictUntilBelow(int targetExclusive, String protectedRunId) {
    L016BoundedMapSupport.evictOldestUntilBelow(
        runs, maxActiveRuns, targetExclusive, protectedRunId, r -> r.lastActivityAtNs.get());
  }
}
