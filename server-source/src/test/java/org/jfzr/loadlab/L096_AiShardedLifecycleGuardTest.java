// 【模块职责】L096 共享分片 AI 驱动与零残留退役防线胶囊实弹测试，覆盖 200 并发副本全生命周期。
// 【上游入口与下游输出】可独立 main 执行或由 BotSwarm200DungeonCombatLoadTest 调用；校验线程上限与零残留。
// 【线程模型与不变量】所有测试均在独立隔离的守护分片池内执行，退出前关闭分片池且不泄漏任何工作线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L096_AiShardedLifecycleGuard 或 MonsterAiScheduler 后须重跑本测试。
package org.jfzr.loadlab;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.redteam.guards.L096_AiShardedLifecycleGuard;

/**
 * Live 200-room dungeon combat load and lifecycle verification for
 * {@link L096_AiShardedLifecycleGuard}.
 */
public final class L096_AiShardedLifecycleGuardTest {
  private static final int ROOM_COUNT = 200;
  private static final int MONSTERS_PER_ROOM = 10;
  private static final long TEST_TICK_DELAY_MS = 15L;
  private static final long WAIT_TIMEOUT_MS = 6_000L;

  public record LoadProbeReport(
      int roomsTested,
      int shardCount,
      int peakShardThreads,
      int legacyAiThreadsCreated,
      int activeSchedulersAfterWipe,
      int deadBrainsAfterWipe,
      int immediateAfterClearRooms,
      int activeSchedulersAfterRetireNow,
      long prunedDeadBrains) {}

  public static void main(String[] args) throws Exception {
    LoadProbeReport report = run200DungeonCombatGuardSuite();
    System.out.println(
        "PASS L096_AiShardedLifecycleGuardTest rooms=" + report.roomsTested()
            + " shards=" + report.shardCount()
            + " peakShardThreads=" + report.peakShardThreads()
            + " legacyAiThreads=" + report.legacyAiThreadsCreated()
            + " wipeActiveSchedulers=" + report.activeSchedulersAfterWipe()
            + " wipeDeadBrains=" + report.deadBrainsAfterWipe()
            + " immediateAfterClear=" + report.immediateAfterClearRooms()
            + " retireNowActiveSchedulers=" + report.activeSchedulersAfterRetireNow()
            + " prunedDeadBrains=" + report.prunedDeadBrains());
  }

  /**
   * Reusable entry point for {@code BotSwarm200DungeonCombatLoadTest} integration.
   */
  public static LoadProbeReport run200DungeonCombatGuardSuite() throws Exception {
    LoadProbeReport report = verify200RoomsBoundedThreadsAndZeroResidue();
    verifyPartialDeathPruningAndFixedDelaySpacing();
    return report;
  }

  private record WipePhaseResult(
      int peakShardThreads, int legacyDelta, int activeSchedulersAfterWipe, int deadBrainsAfterWipe) {}

  private record RetireNowPhaseResult(int immediateAfterClear, int activeSchedulersAfterRetireNow) {}

  private static LoadProbeReport verify200RoomsBoundedThreadsAndZeroResidue() throws Exception {
    int baselineShardThreads = countThreadsByPrefix(L096_AiShardedLifecycleGuard.SHARD_THREAD_PREFIX);
    int baselineLegacyThreads = countThreadsByPrefix("jfzr-monster-ai-");
    int configuredShards = L096_AiShardedLifecycleGuard.defaultShardCount();
    WipePhaseResult wipe;
    RetireNowPhaseResult retireNow;
    long prunedCount;

    try (L096_AiShardedLifecycleGuard guard =
        new L096_AiShardedLifecycleGuard(configuredShards, TEST_TICK_DELAY_MS)) {
      wipe = runWipeAutoRetirePhase(guard, configuredShards, baselineShardThreads, baselineLegacyThreads);
      retireNow = runImmediateRetireNowPhase(guard);
      prunedCount = guard.prunedDeadBrainCount();
    }

    waitUntilCondition(
        () -> countThreadsByPrefix(L096_AiShardedLifecycleGuard.SHARD_THREAD_PREFIX)
            <= baselineShardThreads,
        WAIT_TIMEOUT_MS,
        "Shard threads must terminate cleanly after guard.close()");

    return new LoadProbeReport(
        ROOM_COUNT,
        configuredShards,
        wipe.peakShardThreads(),
        wipe.legacyDelta(),
        wipe.activeSchedulersAfterWipe(),
        wipe.deadBrainsAfterWipe(),
        retireNow.immediateAfterClear(),
        retireNow.activeSchedulersAfterRetireNow(),
        prunedCount);
  }

  private static WipePhaseResult runWipeAutoRetirePhase(
      L096_AiShardedLifecycleGuard guard,
      int configuredShards,
      int baselineShardThreads,
      int baselineLegacyThreads)
      throws Exception {
    List<RoomHandle> wave1 = spawn200Rooms(guard, "dungeon-wipe-", 10_000);
    waitUntilAllRoomsTicked(wave1, WAIT_TIMEOUT_MS);
    triggerAttackWindowsOnAllRooms(wave1);

    int activeBeforeWipe = countTrackedActiveSchedulers(wave1);
    require(activeBeforeWipe == ROOM_COUNT,
        "Expected all 200 rooms in ACTIVE_SCHEDULERS before wipe, got " + activeBeforeWipe);

    int peakShardThreads = Math.max(0,
        countThreadsByPrefix(L096_AiShardedLifecycleGuard.SHARD_THREAD_PREFIX) - baselineShardThreads);
    int legacyDelta = Math.max(0, countThreadsByPrefix("jfzr-monster-ai-") - baselineLegacyThreads);
    require(peakShardThreads >= 1 && peakShardThreads <= configuredShards,
        "Shard threads must be bounded by shardCount=" + configuredShards + ", got " + peakShardThreads);
    require(peakShardThreads < ROOM_COUNT,
        "Shard threads must be far below 200, got " + peakShardThreads);
    require(legacyDelta == 0,
        "Guard-driven rooms must not spawn legacy jfzr-monster-ai threads, got " + legacyDelta);

    wipeAllMonstersWithoutExplicitClose(wave1);
    waitUntilCondition(() -> guard.activeRoomCount() == 0, WAIT_TIMEOUT_MS,
        "All 200 wiped rooms must auto-retire");

    int wipeActiveSchedulers = countTrackedActiveSchedulers(wave1);
    int wipeDeadBrains = countTotalBrains(wave1);
    require(wipeActiveSchedulers == 0,
        "ACTIVE_SCHEDULERS residue after wipe must be 0, got " + wipeActiveSchedulers);
    require(wipeDeadBrains == 0,
        "Dead brain residue after wipe must be 0, got " + wipeDeadBrains);
    return new WipePhaseResult(peakShardThreads, legacyDelta, wipeActiveSchedulers, wipeDeadBrains);
  }

  private static RetireNowPhaseResult runImmediateRetireNowPhase(L096_AiShardedLifecycleGuard guard)
      throws Exception {
    List<RoomHandle> wave2 = spawn200Rooms(guard, "dungeon-retire-", 30_000);
    waitUntilAllRoomsTicked(wave2, WAIT_TIMEOUT_MS);
    triggerAttackWindowsOnAllRooms(wave2);

    retire200RoomsConcurrently(guard, wave2);
    int immediateAfterClear = guard.activeRoomCount();
    int retireNowActiveSchedulers = countTrackedActiveSchedulers(wave2);
    int retireNowDeadBrains = countTotalBrains(wave2);
    require(immediateAfterClear == 0,
        "immediateAfterClear active room count must be 0, got " + immediateAfterClear);
    require(retireNowActiveSchedulers == 0,
        "ACTIVE_SCHEDULERS residue after retireRoomNow must be 0, got " + retireNowActiveSchedulers);
    require(retireNowDeadBrains == 0,
        "Brain residue after retireRoomNow must be 0, got " + retireNowDeadBrains);
    return new RetireNowPhaseResult(immediateAfterClear, retireNowActiveSchedulers);
  }

  private static void verifyPartialDeathPruningAndFixedDelaySpacing() throws Exception {
    AtomicBoolean injectSlowTick = new AtomicBoolean(false);
    AtomicInteger tickCount = new AtomicInteger(0);
    List<Long> tickTimestampsMs = new ArrayList<>();
    Object tsLock = new Object();

    try (L096_AiShardedLifecycleGuard guard = new L096_AiShardedLifecycleGuard(2, 40L)) {
      MonsterAiScheduler scheduler = new MonsterAiScheduler(
          () -> {
            long now = System.nanoTime() / 1_000_000L;
            synchronized (tsLock) {
              tickTimestampsMs.add(now);
            }
            tickCount.incrementAndGet();
            if (injectSlowTick.compareAndSet(true, false)) {
              sleepQuietly(90L);
            }
            return new MonsterAiScheduler.TargetSnapshot(99, 60.0, 0.0, true);
          },
          null,
          null);
      scheduler.register(new MonsterAiBrain(1, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 500.0, 0L));
      scheduler.register(new MonsterAiBrain(2, MonsterAiBrain.Tier.NORMAL, 10.0, 0.0, 500.0, 0L));
      guard.registerRoom("partial-and-delay-room", scheduler);

      waitUntilCondition(() -> tickCount.get() >= 2, WAIT_TIMEOUT_MS, "Initial ticks did not run");
      scheduler.applyDamage(1, 9999.0, System.currentTimeMillis());
      waitUntilCondition(() -> scheduler.brain(1) == null, WAIT_TIMEOUT_MS,
          "Dead brain 1 was not pruned while brain 2 remained alive");
      require(scheduler.brain(2) != null && !scheduler.brain(2).isDead(),
          "Living brain 2 should remain registered after pruning dead brain 1");
      require(guard.isRoomActive("partial-and-delay-room"),
          "Room with living brain 2 must stay active");

      int beforeSlow = tickCount.get();
      injectSlowTick.set(true);
      waitUntilCondition(() -> tickCount.get() >= beforeSlow + 3, WAIT_TIMEOUT_MS,
          "Post-stall fixed-delay ticks did not complete");

      synchronized (tsLock) {
        int size = tickTimestampsMs.size();
        long postStallGapMs = tickTimestampsMs.get(size - 1) - tickTimestampsMs.get(size - 2);
        require(postStallGapMs >= 25L,
            "scheduleWithFixedDelay must not burst catch-up ticks after stall, gapMs=" + postStallGapMs);
      }

      require(guard.retireRoomNow("partial-and-delay-room"), "retireRoomNow should return true");
      require(!guard.isRoomActive("partial-and-delay-room") && guard.activeRoomCount() == 0,
          "Room must be inactive immediately after retireRoomNow");
    }
  }

  private record RoomHandle(String roomId, MonsterAiScheduler scheduler, AtomicInteger ticks, int baseSerial) {}

  private static List<RoomHandle> spawn200Rooms(
      L096_AiShardedLifecycleGuard guard, String prefix, int serialBase) {
    List<RoomHandle> rooms = new ArrayList<>(ROOM_COUNT);
    for (int i = 0; i < ROOM_COUNT; i++) {
      String roomId = prefix + i;
      int targetSerial = serialBase + i;
      AtomicInteger ticks = new AtomicInteger(0);
      MonsterAiScheduler scheduler = new MonsterAiScheduler(
          () -> {
            ticks.incrementAndGet();
            return new MonsterAiScheduler.TargetSnapshot(targetSerial, 50.0, 0.0, true);
          },
          null,
          null);
      int roomSerialBase = serialBase + i * 100;
      for (int m = 0; m < MONSTERS_PER_ROOM; m++) {
        scheduler.register(
            new MonsterAiBrain(roomSerialBase + m, MonsterAiBrain.Tier.NORMAL, 0.0, 0.0, 300.0, 0L));
      }
      guard.registerRoom(roomId, scheduler);
      rooms.add(new RoomHandle(roomId, scheduler, ticks, roomSerialBase));
    }
    return rooms;
  }

  private static void waitUntilAllRoomsTicked(List<RoomHandle> rooms, long timeoutMs)
      throws InterruptedException {
    waitUntilCondition(() -> {
      for (RoomHandle room : rooms) {
        if (room.ticks().get() < 1) {
          return false;
        }
      }
      return true;
    }, timeoutMs, "Not all 200 rooms received at least one shard tick");
  }

  private static void triggerAttackWindowsOnAllRooms(List<RoomHandle> rooms) {
    long[] steps = {100L, 400L, 600L, 2000L};
    for (RoomHandle room : rooms) {
      for (long step : steps) {
        room.scheduler().tickOnce(step);
      }
    }
  }

  private static void wipeAllMonstersWithoutExplicitClose(List<RoomHandle> rooms) {
    long damageTimeMs = 5_000L;
    for (RoomHandle room : rooms) {
      for (int m = 0; m < MONSTERS_PER_ROOM; m++) {
        room.scheduler().applyDamage(room.baseSerial() + m, 9999.0, damageTimeMs);
      }
    }
  }

  private static void retire200RoomsConcurrently(
      L096_AiShardedLifecycleGuard guard, List<RoomHandle> rooms) throws Exception {
    ExecutorService callers = Executors.newFixedThreadPool(8);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(rooms.size());
    try {
      for (RoomHandle room : rooms) {
        callers.execute(() -> {
          try {
            start.await();
            guard.retireRoomNow(room.roomId());
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          } finally {
            done.countDown();
          }
        });
      }
      start.countDown();
      require(done.await(WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS),
          "Concurrent retireRoomNow did not finish within timeout");
    } finally {
      callers.shutdownNow();
      callers.awaitTermination(2L, TimeUnit.SECONDS);
    }
  }

  @SuppressWarnings("unchecked")
  private static int countTrackedActiveSchedulers(List<RoomHandle> rooms) throws Exception {
    Field activeField = MonsterAiScheduler.class.getDeclaredField("ACTIVE_SCHEDULERS");
    activeField.setAccessible(true);
    Field lockField = MonsterAiScheduler.class.getDeclaredField("ACTIVE_LOCK");
    lockField.setAccessible(true);
    Object lock = lockField.get(null);
    Set<MonsterAiScheduler> active = (Set<MonsterAiScheduler>) activeField.get(null);
    int count = 0;
    synchronized (lock) {
      for (RoomHandle room : rooms) {
        if (active.contains(room.scheduler())) {
          count++;
        }
      }
    }
    return count;
  }

  private static int countTotalBrains(List<RoomHandle> rooms) {
    int total = 0;
    for (RoomHandle room : rooms) {
      total += room.scheduler().allBrains().size();
    }
    return total;
  }

  private static int countThreadsByPrefix(String prefix) {
    int count = 0;
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      if (thread.isAlive() && thread.getName().startsWith(prefix)) {
        count++;
      }
    }
    return count;
  }

  private static void waitUntilCondition(
      java.util.function.BooleanSupplier condition, long timeoutMs, String failureMessage)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(10L);
    }
    require(condition.getAsBoolean(), failureMessage);
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("L096_AiShardedLifecycleGuardTest failed: " + message);
    }
  }
}
