// 【模块职责】200 并发满载动作副本压测套件，对照 L096 无锁防线接入前后分阶段耗时、堆分配率与物理零穿透。
// 【上游入口与下游输出】独立 Java 主入口压测；并发驱动 MonsterAiScheduler、ServerPhysicsWorld/CCD、BuffTickScheduler、ToughnessEngine 与防线胶囊。
// 【线程模型与不变量】200 个独立房间并发推进，每轮结束清理调度器、窗口与反馈索引，不泄漏线程。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整并发数或 Tick 预算后核对 p99<=16ms、p95<=10ms 与 NaN/穿透=0 断言。
package org.jfzr.loadlab;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.combat.ai.MonsterAiScheduler.AttackWindowSnapshot;
import org.jfzr.combat.ai.MonsterAiScheduler.TargetSnapshot;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L096_CombatLockFreeGuard;

/**
 * 200-room concurrent dungeon combat load harness comparing legacy global-lock hot paths against
 * {@link L096_CombatLockFreeGuard}.
 */
public final class BotSwarm200DungeonCombatLoadTest {
  private static final int ROOM_COUNT = 200;
  private static final int WARMUP_TICKS = 10;
  private static final int MEASURE_TICKS = 60;
  private static final int HITS_PER_TICK = 4;
  private static final double WALL_MIN_X = 10.0;
  private static final double WALL_MAX_X = 12.0;
  private static final double P99_REDLINE_MS = 16.0;
  private static final double P95_REDLINE_MS = 10.0;
  private static final String[] SKILL_POOL = {
    "BlackChop", "DoomDownSlash_EX", "BladeOfHellfire", "DiamondDust", "BasicSlash"
  };

  private static final WeakHashMap<StageCombatState, RoomComboState> LEGACY_FEEDBACK_STATES =
      new WeakHashMap<>();

  private enum Mode {
    LEGACY_BASELINE,
    L096_GUARD_ENABLED
  }

  private static final class RoomComboState {
    long entryGeneration;
    int comboCount;
    int maxCombo;
    long lastHitNanos;

    RoomComboState(long entryGeneration) {
      this.entryGeneration = entryGeneration;
    }

    void reset(long nextGen) {
      this.entryGeneration = nextGen;
      this.comboCount = 0;
      this.lastHitNanos = 0L;
    }
  }

  private static final class DungeonRoom {
    final int roomId;
    final int playerSerial;
    final int bossSerial;
    final StageCombatState combatState;
    final MonsterAiScheduler aiScheduler;
    final ServerPhysicsWorld physics;
    final BuffTickScheduler buffScheduler;
    final ToughnessEngine toughness;
    long aiClockMs = 2000L;
    long buffClockMs = 1000L;
    long castSeq = 1L;
    int waveCleared;

    DungeonRoom(int roomId, List<SweptColliderCCD.Box> obstacles) {
      this.roomId = roomId;
      this.playerSerial = 10_000 + roomId;
      this.bossSerial = 50_000 + roomId * 10 + 3;
      this.combatState = new StageCombatState();
      this.aiScheduler = createAiScheduler(roomId, playerSerial);
      this.physics = new ServerPhysicsWorld(true, obstacles, List.of(), false, ignored -> {});
      this.buffScheduler = createBuffScheduler(playerSerial, bossSerial);
      this.toughness = createToughnessFixture(bossSerial);
    }

    void close() {
      aiScheduler.clear();
      aiScheduler.close();
      buffScheduler.close();
      L096_CombatLockFreeGuard.clearRoom(List.of(playerSerial));
      L096_CombatLockFreeGuard.evictFeedbackState(combatState);
    }
  }

  private static final class SampleCollector {
    final long[] ai;
    final long[] phys;
    final long[] feedback;
    final long[] buff;
    final long[] total;
    final AtomicLong nanCount = new AtomicLong();
    final AtomicLong tunnelCount = new AtomicLong();
    final AtomicLong allocBytes = new AtomicLong();
    final AtomicLong wavesCleared = new AtomicLong();

    SampleCollector(int sampleCount) {
      this.ai = new long[sampleCount];
      this.phys = new long[sampleCount];
      this.feedback = new long[sampleCount];
      this.buff = new long[sampleCount];
      this.total = new long[sampleCount];
    }
  }

  private record StageStats(double p50Ms, double p95Ms, double p99Ms, double maxMs) {}

  private record RunReport(
      Mode mode,
      StageStats aiAndSnapshot,
      StageStats physicsCcd,
      StageStats feedbackAndToughness,
      StageStats buffAndSettle,
      StageStats totalTick,
      double allocRateMbPerSec,
      long physicsNanCount,
      long physicsTunnelingCount,
      long totalWavesCleared) {}

  private BotSwarm200DungeonCombatLoadTest() {}

  public static void main(String[] args) throws Exception {
    RunReport baseline = runScenario(Mode.LEGACY_BASELINE);
    printReport(baseline);
    RunReport guarded = runScenario(Mode.L096_GUARD_ENABLED);
    printReport(guarded);
    assertRedlines(baseline, guarded);
    System.out.println("PASS: BotSwarm200DungeonCombatLoadTest (200-room 60Hz redline met)");
  }

  private static RunReport runScenario(Mode mode) throws Exception {
    resetGlobalState();
    List<SweptColliderCCD.Box> obstacles = buildRoomObstacles();
    List<DungeonRoom> rooms = new ArrayList<>(ROOM_COUNT);
    for (int i = 0; i < ROOM_COUNT; i++) {
      DungeonRoom room = new DungeonRoom(i, obstacles);
      warmRoomAiHitWindow(room, mode);
      rooms.add(room);
    }

    SampleCollector collector = new SampleCollector(ROOM_COUNT * MEASURE_TICKS);
    int workers = Math.min(ROOM_COUNT, Math.max(8, Runtime.getRuntime().availableProcessors() * 2));
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    long wallStart = System.nanoTime();
    try {
      executeTicks(mode, rooms, pool, collector);
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
      for (DungeonRoom room : rooms) {
        room.close();
      }
      resetGlobalState();
    }
    double elapsedSec = Math.max(1e-6, (System.nanoTime() - wallStart) / 1_000_000_000.0);
    double allocMbPerSec = (collector.allocBytes.get() / (1024.0 * 1024.0)) / elapsedSec;
    return new RunReport(
        mode,
        summarize(collector.ai),
        summarize(collector.phys),
        summarize(collector.feedback),
        summarize(collector.buff),
        summarize(collector.total),
        allocMbPerSec,
        collector.nanCount.get(),
        collector.tunnelCount.get(),
        collector.wavesCleared.get());
  }

  private static void executeTicks(
      Mode mode, List<DungeonRoom> rooms, ExecutorService pool, SampleCollector collector)
      throws Exception {
    int totalTicks = WARMUP_TICKS + MEASURE_TICKS;
    for (int tick = 0; tick < totalTicks; tick++) {
      int tickIdx = tick;
      CountDownLatch start = new CountDownLatch(1);
      List<Future<?>> futures = new ArrayList<>(ROOM_COUNT);
      for (int r = 0; r < ROOM_COUNT; r++) {
        DungeonRoom room = rooms.get(r);
        int sampleOffset = (tickIdx - WARMUP_TICKS) * ROOM_COUNT + r;
        futures.add(
            pool.submit(() -> runRoomTick(mode, room, tickIdx, sampleOffset, start, collector)));
      }
      start.countDown();
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    }
  }

  private static void runRoomTick(
      Mode mode,
      DungeonRoom room,
      int tickIdx,
      int sampleOffset,
      CountDownLatch start,
      SampleCollector collector) {
    try {
      start.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Load worker interrupted", interrupted);
    }
    long allocBefore = currentThreadAllocatedBytes();
    long t0 = System.nanoTime();
    driveAiAndSnapshot(mode, room);
    long t1 = System.nanoTime();
    drivePhysicsCcd(room, tickIdx, collector.nanCount, collector.tunnelCount);
    long t2 = System.nanoTime();
    driveFeedbackAndToughness(mode, room, tickIdx);
    long t3 = System.nanoTime();
    driveBuffAndWaveSettlement(room, tickIdx, collector.wavesCleared);
    long t4 = System.nanoTime();

    if (tickIdx >= WARMUP_TICKS) {
      collector.ai[sampleOffset] = t1 - t0;
      collector.phys[sampleOffset] = t2 - t1;
      collector.feedback[sampleOffset] = t3 - t2;
      collector.buff[sampleOffset] = t4 - t3;
      collector.total[sampleOffset] = t4 - t0;
      long deltaAlloc = currentThreadAllocatedBytes() - allocBefore;
      if (deltaAlloc > 0L) {
        collector.allocBytes.addAndGet(deltaAlloc);
      }
    }
  }

  private static void driveAiAndSnapshot(Mode mode, DungeonRoom room) {
    room.aiClockMs += 100L;
    room.aiScheduler.tickOnce(room.aiClockMs);
    for (int h = 0; h < HITS_PER_TICK; h++) {
      AttackWindowSnapshot snap;
      if (mode == Mode.LEGACY_BASELINE) {
        snap = MonsterAiScheduler.latestAttackWindowSnapshot(room.playerSerial);
      } else {
        L096_CombatLockFreeGuard.recordWindow(room.playerSerial, room.aiClockMs);
        snap = L096_CombatLockFreeGuard.latestSnapshot(room.playerSerial);
      }
      if (snap.hitWindowCount() < 0L) {
        throw new AssertionError("Invalid hitWindowCount");
      }
    }
  }

  private static void drivePhysicsCcd(
      DungeonRoom room, int tickIdx, AtomicLong nanCount, AtomicLong tunnelCount) {
    double startX = 6.0 + (tickIdx % 3);
    double targetX = 14.0;
    Vec origin = new Vec(startX, 1.0, (room.roomId % 5) - 2.0);
    Vec target = new Vec(targetX, 1.0, (room.roomId % 5) - 2.0);
    long now = System.nanoTime();
    room.physics.observe(room.playerSerial, "DungeonMap", origin, now);
    ServerPhysicsWorld.Response resp =
        room.physics.observe(room.playerSerial, "DungeonMap", target, now + 16_000_000L);
    Vec pos = resp.position();
    if (!Double.isFinite(pos.x()) || !Double.isFinite(pos.y()) || !Double.isFinite(pos.z())) {
      nanCount.incrementAndGet();
    }
    if (pos.x() > WALL_MIN_X) {
      tunnelCount.incrementAndGet();
    }
    SweptColliderCCD.Hit ccdHit =
        SweptColliderCCD.first(
            origin,
            target.minus(origin),
            new Vec(0.2, 0.35, 0.2),
            List.of(new SweptColliderCCD.Box(1, new Vec(WALL_MIN_X, 0.0, -5.0), new Vec(WALL_MAX_X, 4.0, 5.0))));
    if (ccdHit == null || !Double.isFinite(ccdHit.t()) || ccdHit.t() < 0.0 || ccdHit.t() > 1.0) {
      tunnelCount.incrementAndGet();
    }
  }

  private static void driveFeedbackAndToughness(Mode mode, DungeonRoom room, int tickIdx) {
    long nowNanos = System.nanoTime();
    for (int h = 0; h < HITS_PER_TICK; h++) {
      String skill = SKILL_POOL[(tickIdx + h + room.roomId) % SKILL_POOL.length];
      RoomComboState combo = resolveComboState(mode, room.combatState);
      synchronized (combo) {
        combo.comboCount++;
        if (combo.comboCount > combo.maxCombo) {
          combo.maxCombo = combo.comboCount;
        }
        combo.lastHitNanos = nowNanos;
      }
      ToughnessEngine.HitType type = resolveHitType(mode, skill);
      ToughnessEngine.Hit hit =
          new ToughnessEngine.Hit(room.castSeq++, h + 1, 1.2, 120.0, "", "SLASH", type, false);
      room.toughness.hit(room.bossSerial, hit, nowNanos);
    }
  }

  private static void driveBuffAndWaveSettlement(
      DungeonRoom room, int tickIdx, AtomicLong wavesCleared) {
    room.buffClockMs += 200L;
    room.buffScheduler.tickOnce(room.buffClockMs);
    if ((tickIdx + 1) % 20 == 0) {
      room.toughness.phase(room.bossSerial, System.nanoTime());
      room.waveCleared++;
      wavesCleared.incrementAndGet();
    }
  }

  private static RoomComboState resolveComboState(Mode mode, StageCombatState room) {
    if (mode == Mode.LEGACY_BASELINE) {
      RoomComboState state;
      synchronized (LEGACY_FEEDBACK_STATES) {
        state =
            LEGACY_FEEDBACK_STATES.computeIfAbsent(
                room, r -> new RoomComboState(r.sectorEntryGeneration()));
      }
      synchronized (state) {
        long gen = room.sectorEntryGeneration();
        if (state.entryGeneration != gen) {
          state.reset(gen);
        }
      }
      return state;
    }
    return L096_CombatLockFreeGuard.feedbackState(
        room, r -> new RoomComboState(r.sectorEntryGeneration()), RoomComboState::reset);
  }

  private static ToughnessEngine.HitType resolveHitType(Mode mode, String skill) {
    if (mode == Mode.LEGACY_BASELINE) {
      String raw = System.getProperty("jfzr.toughness.skillType." + skill, "SKILL");
      try {
        return ToughnessEngine.HitType.valueOf(raw);
      } catch (IllegalArgumentException invalid) {
        return ToughnessEngine.HitType.SKILL;
      }
    }
    return L096_CombatLockFreeGuard.resolveSkillType(skill);
  }

  private static MonsterAiScheduler createAiScheduler(int roomId, int playerSerial) {
    MonsterAiScheduler scheduler =
        new MonsterAiScheduler(
            100L, 1, () -> new TargetSnapshot(playerSerial, 0.0, 0.0, true), e -> {}, p -> {});
    int base = 50_000 + roomId * 10;
    scheduler.register(new MonsterAiBrain(base + 1, MonsterAiBrain.Tier.NORMAL, 40.0, 0.0, 5000.0, 0L));
    scheduler.register(new MonsterAiBrain(base + 2, MonsterAiBrain.Tier.ELITE, 60.0, 0.0, 12000.0, 0L));
    scheduler.register(new MonsterAiBrain(base + 3, MonsterAiBrain.Tier.BOSS, 80.0, 0.0, 40000.0, 0L));
    return scheduler;
  }

  private static void warmRoomAiHitWindow(DungeonRoom room, Mode mode) {
    room.aiScheduler.tickOnce(100L);
    room.aiScheduler.tickOnce(400L);
    room.aiScheduler.tickOnce(500L);
    room.aiScheduler.tickOnce(1800L);
    if (mode == Mode.L096_GUARD_ENABLED) {
      L096_CombatLockFreeGuard.recordWindow(room.playerSerial, 1800L);
    }
  }

  private static BuffTickScheduler createBuffScheduler(int playerSerial, int bossSerial) {
    BuffTickScheduler scheduler = new BuffTickScheduler(200L, p -> {}, e -> {});
    scheduler.setActorHp(playerSerial, 10000.0, 10000.0);
    scheduler.setActorHp(bossSerial, 40000.0, 40000.0);
    BuffTickScheduler.BuffSpec burn =
        new BuffTickScheduler.BuffSpec(
            "BurnDot", "DOT", 1, 5, 60_000L, 400L, 45.0, 0.0, Map.of("ATK", 12.0), true, false);
    scheduler.applyBuff(bossSerial, playerSerial, burn, 0L);
    return scheduler;
  }

  private static ToughnessEngine createToughnessFixture(int bossSerial) {
    ToughnessEngine.Policy policy =
        new ToughnessEngine.Policy(true, 1.25, 0.3, 0.5, 0.8, 4_000_000_000L, 1_000_000_000L);
    return ToughnessEngine.fixture(policy, bossSerial, 50_000.0, false, Map.of());
  }

  private static List<SweptColliderCCD.Box> buildRoomObstacles() {
    return List.of(
        new SweptColliderCCD.Box(1, new Vec(WALL_MIN_X, 0.0, -5.0), new Vec(WALL_MAX_X, 4.0, 5.0)),
        new SweptColliderCCD.Box(2, new Vec(-15.0, 0.0, -15.0), new Vec(-12.0, 4.0, 15.0)));
  }

  private static void resetGlobalState() {
    L096_CombatLockFreeGuard.clearAllWindows();
    L096_CombatLockFreeGuard.clearFeedbackStates();
    L096_CombatLockFreeGuard.invalidate();
    synchronized (LEGACY_FEEDBACK_STATES) {
      LEGACY_FEEDBACK_STATES.clear();
    }
  }

  private static long currentThreadAllocatedBytes() {
    ThreadMXBean bean = ManagementFactory.getThreadMXBean();
    if (bean instanceof com.sun.management.ThreadMXBean sunBean) {
      return sunBean.getCurrentThreadAllocatedBytes();
    }
    return 0L;
  }

  private static StageStats summarize(long[] nanos) {
    long[] sorted = Arrays.copyOf(nanos, nanos.length);
    Arrays.sort(sorted);
    return new StageStats(
        percentileMs(sorted, 0.50),
        percentileMs(sorted, 0.95),
        percentileMs(sorted, 0.99),
        sorted[sorted.length - 1] / 1_000_000.0);
  }

  private static double percentileMs(long[] sorted, double p) {
    int idx = Math.min(sorted.length - 1, (int) Math.ceil(p * sorted.length) - 1);
    return sorted[Math.max(0, idx)] / 1_000_000.0;
  }

  private static void printReport(RunReport r) {
    System.out.printf("=== BotSwarm200 [%s] (rooms=%d, ticks=%d) ===%n", r.mode(), ROOM_COUNT, MEASURE_TICKS);
    printStage("AI_AND_SNAPSHOT_MS", r.aiAndSnapshot());
    printStage("PHYSICS_CCD_MS", r.physicsCcd());
    printStage("FEEDBACK_AND_TOUGHNESS_MS", r.feedbackAndToughness());
    printStage("BUFF_AND_SETTLE_MS", r.buffAndSettle());
    printStage("TOTAL_TICK_MS", r.totalTick());
    System.out.printf(
        "ALLOC_RATE=%.2f MB/s | PHYSICS_NAN=%d | PHYSICS_TUNNELING=%d | WAVES_CLEARED=%d%n",
        r.allocRateMbPerSec(), r.physicsNanCount(), r.physicsTunnelingCount(), r.totalWavesCleared());
  }

  private static void printStage(String name, StageStats s) {
    System.out.printf(
        "  %-26s p50=%.3fms  p95=%.3fms  p99=%.3fms  max=%.3fms%n",
        name, s.p50Ms(), s.p95Ms(), s.p99Ms(), s.maxMs());
  }

  private static void assertRedlines(RunReport baseline, RunReport guarded) {
    if (guarded.physicsNanCount() != 0L || guarded.physicsTunnelingCount() != 0L) {
      throw new AssertionError(
          "Physics integrity violated: nan="
              + guarded.physicsNanCount()
              + " tunneling="
              + guarded.physicsTunnelingCount());
    }
    if (guarded.totalTick().p99Ms() > P99_REDLINE_MS) {
      throw new AssertionError(
          String.format("TOTAL_TICK p99=%.3fms exceeded %.1fms redline", guarded.totalTick().p99Ms(), P99_REDLINE_MS));
    }
    if (guarded.totalTick().p95Ms() > P95_REDLINE_MS) {
      throw new AssertionError(
          String.format("TOTAL_TICK p95=%.3fms exceeded %.1fms redline", guarded.totalTick().p95Ms(), P95_REDLINE_MS));
    }
    if (guarded.aiAndSnapshot().p99Ms() > 1.0
        && guarded.aiAndSnapshot().p99Ms() >= baseline.aiAndSnapshot().p99Ms()) {
      throw new AssertionError(
          String.format(
              "Expected AI_AND_SNAPSHOT p99 improvement: guarded=%.3fms vs baseline=%.3fms",
              guarded.aiAndSnapshot().p99Ms(), baseline.aiAndSnapshot().p99Ms()));
    }
  }
}
