// 【模块职责】无尽裂隙断线锁泄漏与未通关种子表膨胀的实弹复现与防御胶囊回归测试。
// 【上游入口与下游输出】独立 main() 入口；驱动 EndlessRiftSessionService 与 L100_EndlessRiftLockLeakGuard 验证基线泄漏与防御态归零/有界指标。
// 【线程模型与不变量】覆盖单线程 100,000 次断线、10,000 次未通关退场及多线程并发重连竞态，断言无死锁、无误删新会话锁且终态锁表严格归零。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L100_EndlessRiftLockLeakGuard 后须使用 javac -Xlint:all -Werror 编译并运行本类。

package org.jfzr.loadlab;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L100_EndlessRiftLockLeakGuard;

/**
 * 实弹复现与回归验证：
 * 1) 100,000 次非裂隙玩家断线：基线泄漏 100,000 个锁对象，胶囊路径 characterLocks=0；
 * 2) 活跃裂隙玩家断线清理与幂等性；
 * 3) 并发重连与断线竞态保护（验证 characterLocks.remove(key, lock) 不误删新会话锁）；
 * 4) 10,000 次未通关退场：基线滞留 10,000 条种子，胶囊路径严格受控于配置上限；
 * 5) TTL 过期驱逐与短时间重进防 SL 语义保留。
 */
public final class L100_EndlessRiftLockLeakTest {
  private static final int NON_RIFT_DISCONNECT_ROUNDS = 100_000;
  private static final int UNCLEARED_EXIT_ROUNDS = 10_000;
  private static final int MAX_UNCLEARED_CAP = 1024;
  private static final long TTL_30_MIN_MS = 30L * 60L * 1000L;
  private static final long FIXED_WEEK_ID = 2900L;

  private L100_EndlessRiftLockLeakTest() {}

  public static void main(String[] args) throws Exception {
    long startedAt = System.currentTimeMillis();
    int baselineLocks = verifyBaselineVsGuardedDisconnects();
    verifyActiveSessionDisconnectAndIdempotency();
    verifyConcurrentReconnectRace();
    int baselineSeeds = verifyBaselineVsGuardedUnclearedSeeds();
    verifyTtlEvictionAndAntiSlPreservation();
    verifyGenericIntegerMapEviction();
    long elapsedMs = System.currentTimeMillis() - startedAt;
    System.out.printf(
        "PASS L100_EndlessRiftLockLeakTest baselineLocks=%d guardedLocks=0"
            + " baselineSeeds=%d guardedSeedCap=%d elapsedMs=%d%n",
        baselineLocks, baselineSeeds, MAX_UNCLEARED_CAP, elapsedMs);
  }

  private static int verifyBaselineVsGuardedDisconnects() {
    EndlessRiftSessionService baseline = new EndlessRiftSessionService();
    for (int charId = 1; charId <= NON_RIFT_DISCONNECT_ROUNDS; charId++) {
      baseline.disconnectSession(charId);
    }
    int baselineLocks = L100_EndlessRiftLockLeakGuard.snapshotCharacterLockCount(baseline);
    int baselineSessions = L100_EndlessRiftLockLeakGuard.snapshotSessionCount(baseline);
    requireEquals(NON_RIFT_DISCONNECT_ROUNDS, baselineLocks, "基线 100k 非裂隙断线应泄漏 100,000 个锁");
    requireEquals(0, baselineSessions, "基线非裂隙断线 sessions 应为 0");

    EndlessRiftSessionService guarded = new EndlessRiftSessionService();
    for (int charId = 1; charId <= NON_RIFT_DISCONNECT_ROUNDS; charId++) {
      boolean removed = L100_EndlessRiftLockLeakGuard.safeDisconnectSession(guarded, charId);
      requireFalse(removed, "非裂隙玩家 safeDisconnectSession 应返回 false");
    }
    requireFalse(L100_EndlessRiftLockLeakGuard.safeDisconnectSession(null, 1), "null service 应安全跳过");
    requireFalse(L100_EndlessRiftLockLeakGuard.safeDisconnectSession(guarded, 0), "无效 charId=0 应安全跳过");
    requireFalse(L100_EndlessRiftLockLeakGuard.safeDisconnectSession(guarded, -5), "负 charId 应安全跳过");

    int guardedLocks = L100_EndlessRiftLockLeakGuard.snapshotCharacterLockCount(guarded);
    int guardedSessions = L100_EndlessRiftLockLeakGuard.snapshotSessionCount(guarded);
    requireEquals(0, guardedLocks, "接入胶囊后 100k 非裂隙断线 characterLocks 必须为 0");
    requireEquals(0, guardedSessions, "接入胶囊后 sessions 必须为 0");
    return baselineLocks;
  }

  private static void verifyActiveSessionDisconnectAndIdempotency() {
    EndlessRiftSessionService service = new EndlessRiftSessionService();
    Packet entered = service.handleEnter(null, 7001L, 0x12345678L, FIXED_WEEK_ID);
    requireEquals(EndlessRiftSessionService.S2C_RIFT_ENTER, entered.opcode(), "应成功进入无尽裂隙");
    requireEquals(1, L100_EndlessRiftLockLeakGuard.snapshotSessionCount(service), "进入后 sessions=1");
    requireEquals(1, L100_EndlessRiftLockLeakGuard.snapshotCharacterLockCount(service), "进入后 locks=1");

    boolean first = L100_EndlessRiftLockLeakGuard.safeDisconnectSession(service, 7001);
    requireTrue(first, "活跃会话首次 safeDisconnectSession 应返回 true");
    requireEquals(0, L100_EndlessRiftLockLeakGuard.snapshotSessionCount(service), "断线后 sessions 应归零");
    requireEquals(0, L100_EndlessRiftLockLeakGuard.snapshotCharacterLockCount(service), "断线后 locks 应归零");

    boolean second = L100_EndlessRiftLockLeakGuard.safeDisconnectSession(service, 7001);
    requireFalse(second, "重复断线调用应幂等返回 false");
    requireEquals(0, L100_EndlessRiftLockLeakGuard.snapshotCharacterLockCount(service), "重复断线后 locks 仍为 0");
  }

  private static void verifyConcurrentReconnectRace() throws Exception {
    EndlessRiftSessionService service = new EndlessRiftSessionService();
    int targetCharId = 9001;
    int iterations = 2000;
    CountDownLatch startGate = new CountDownLatch(1);
    AtomicReference<Throwable> failure = new AtomicReference<>();
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      pool.submit(() -> runRaceTask(startGate, failure, () -> {
        for (int i = 0; i < iterations; i++) {
          service.handleEnter(null, targetCharId, 10_000L + i, FIXED_WEEK_ID);
        }
      }));
      pool.submit(() -> runRaceTask(startGate, failure, () -> {
        for (int i = 0; i < iterations; i++) {
          L100_EndlessRiftLockLeakGuard.safeDisconnectSession(service, targetCharId);
        }
      }));
      startGate.countDown();
      pool.shutdown();
      requireTrue(pool.awaitTermination(15, TimeUnit.SECONDS), "并发重连压测不得死锁或超时");
    } finally {
      pool.shutdownNow();
    }
    if (failure.get() != null) {
      throw new AssertionError("并发重连压测抛出异常", failure.get());
    }
    L100_EndlessRiftLockLeakGuard.safeDisconnectSession(service, targetCharId);
    requireEquals(0, L100_EndlessRiftLockLeakGuard.snapshotSessionCount(service), "并发终态 sessions=0");
    requireEquals(0, L100_EndlessRiftLockLeakGuard.snapshotCharacterLockCount(service), "并发终态 locks=0");
  }

  private static void runRaceTask(
      CountDownLatch startGate, AtomicReference<Throwable> failure, Runnable action) {
    try {
      startGate.await();
      action.run();
    } catch (Throwable ex) {
      failure.compareAndSet(null, ex);
    }
  }

  private static int verifyBaselineVsGuardedUnclearedSeeds() {
    EndlessRiftSessionService baseline = new EndlessRiftSessionService();
    for (int charId = 1; charId <= UNCLEARED_EXIT_ROUNDS; charId++) {
      baseline.handleEnter(null, charId, 50_000L + charId, FIXED_WEEK_ID);
      baseline.handleExit(null, charId);
    }
    int baselineSeeds = L100_EndlessRiftLockLeakGuard.snapshotUnclearedSeedCount(baseline);
    int baselineLocks = L100_EndlessRiftLockLeakGuard.snapshotCharacterLockCount(baseline);
    requireEquals(UNCLEARED_EXIT_ROUNDS, baselineSeeds, "基线 10k 未通关退场应滞留 10,000 条种子");
    requireEquals(0, baselineLocks, "handleExit 自身应释放 characterLocks");

    long baseNow = 1_700_000_000_000L;
    int evicted = L100_EndlessRiftLockLeakGuard.evictUnclearedSeeds(
        baseline, MAX_UNCLEARED_CAP, TTL_30_MIN_MS, baseNow);
    int remaining = L100_EndlessRiftLockLeakGuard.snapshotUnclearedSeedCount(baseline);
    requireEquals(UNCLEARED_EXIT_ROUNDS - MAX_UNCLEARED_CAP, evicted, "应一次性淘汰超出上限的旧种子");
    requireEquals(MAX_UNCLEARED_CAP, remaining, "驱逐后 unclearedExitedSeeds 必须严格等于上限");

    EndlessRiftSessionService streaming = new EndlessRiftSessionService();
    for (int charId = 1; charId <= UNCLEARED_EXIT_ROUNDS; charId++) {
      long now = baseNow + charId * 10L;
      streaming.handleEnter(null, charId, 80_000L + charId, FIXED_WEEK_ID);
      streaming.handleExit(null, charId);
      L100_EndlessRiftLockLeakGuard.recordUnclearedSeedTimestamp(streaming, charId, now);
      L100_EndlessRiftLockLeakGuard.evictUnclearedSeeds(
          streaming, MAX_UNCLEARED_CAP, TTL_30_MIN_MS, now);
    }
    int streamingRemaining = L100_EndlessRiftLockLeakGuard.snapshotUnclearedSeedCount(streaming);
    requireTrue(
        streamingRemaining <= MAX_UNCLEARED_CAP,
        "流式退场驱逐后 unclearedExitedSeeds 应 <= 上限，实际=" + streamingRemaining);
    return baselineSeeds;
  }

  private static void verifyTtlEvictionAndAntiSlPreservation() {
    EndlessRiftSessionService service = new EndlessRiftSessionService();
    long t0 = 1_700_100_000_000L;
    long charA = 20001L;
    long charB = 20002L;
    long seedA = 0xAA0001L;
    long seedB = 0xBB0002L;

    service.handleEnter(null, charA, seedA, FIXED_WEEK_ID);
    service.handleExit(null, charA);
    L100_EndlessRiftLockLeakGuard.recordUnclearedSeedTimestamp(service, charA, t0);

    long t20Min = t0 + 20L * 60L * 1000L;
    service.handleEnter(null, charB, seedB, FIXED_WEEK_ID);
    service.handleExit(null, charB);
    L100_EndlessRiftLockLeakGuard.recordUnclearedSeedTimestamp(service, charB, t20Min);

    long t35Min = t0 + 35L * 60L * 1000L;
    int evicted = L100_EndlessRiftLockLeakGuard.evictUnclearedSeeds(
        service, MAX_UNCLEARED_CAP, TTL_30_MIN_MS, t35Min);
    requireEquals(1, evicted, "t+35m 仅应驱逐已超 30m TTL 的角色 A");
    requireEquals(1, L100_EndlessRiftLockLeakGuard.snapshotUnclearedSeedCount(service), "角色 B 应保留");

    // 角色 B 在 TTL 内重进必须仍命中原锁定种子 seedB（防 SL 语义保留）
    service.handleEnter(null, charB, 0x999999L, FIXED_WEEK_ID);
    long actualSeedB = service.resumeRun(null, charB).orElseThrow().seed();
    requireEquals(seedB, actualSeedB, "TTL 窗口内重进必须沿用原锁定种子防止 SL");

    // 角色 A 超时驱逐后重进允许获得新种子
    long freshSeedA = 0x777777L;
    service.handleEnter(null, charA, freshSeedA, FIXED_WEEK_ID);
    long actualSeedA = service.resumeRun(null, charA).orElseThrow().seed();
    requireEquals(freshSeedA, actualSeedA, "超 TTL 驱逐后重进应使用新种子");
  }

  private static void verifyGenericIntegerMapEviction() {
    Map<Integer, String> map = new LinkedHashMap<>();
    long t0 = 1_700_200_000_000L;
    map.put(1, "seed-1");
    L100_EndlessRiftLockLeakGuard.evictUnclearedSeeds(map, 2, 1000L, t0);
    map.put(2, "seed-2");
    L100_EndlessRiftLockLeakGuard.evictUnclearedSeeds(map, 2, 1000L, t0 + 100L);
    map.put(3, "seed-3");
    int evictedByCap = L100_EndlessRiftLockLeakGuard.evictUnclearedSeeds(map, 2, 1000L, t0 + 200L);
    requireEquals(1, evictedByCap, "容量上限为 2 时应淘汰最老的条目 1");
    requireFalse(map.containsKey(1), "最老条目 1 应被淘汰");
    requireTrue(map.containsKey(2) && map.containsKey(3), "较新条目 2、3 应保留");

    int evictedByTtl = L100_EndlessRiftLockLeakGuard.evictUnclearedSeeds(map, 2, 1000L, t0 + 1150L);
    requireEquals(1, evictedByTtl, "条目 2 已超时 1050ms 应被淘汰，条目 3 仅 950ms 应保留");
    requireFalse(map.containsKey(2), "过期条目 2 应被驱逐");
    requireTrue(map.containsKey(3), "未过期条目 3 应保留");
  }

  private static void requireEquals(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void requireTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void requireFalse(boolean condition, String message) {
    if (condition) {
      throw new AssertionError(message);
    }
  }
}
