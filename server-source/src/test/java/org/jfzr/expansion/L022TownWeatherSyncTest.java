/* 【模块职责】验证 L022 主城天象快照缓存、防风暴限流、跨频道确定性与定时跃迁广播的端到端行为。
 * 【上游入口与下游输出】独立 main 入口执行全部断言，退出码 0 表示全部测试通过。
 * 【线程模型与不变量】纯内存隔离测试，含多线程并发压测，不触碰数据库或线上配置。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L022 缓存、限流或广播逻辑后须运行本测试套件回归。
 */

package org.jfzr.expansion;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.expansion.l022.L022StormGuard;
import org.jfzr.expansion.l022.L022TownWeatherSyncHub;
import org.jfzr.expansion.l022.L022TownWeatherSyncHub.BroadcastReport;
import org.jfzr.expansion.l022.L022TownWeatherSyncHub.SuppressReason;
import org.jfzr.expansion.l022.L022TownWeatherSyncHub.SyncDispatchResult;
import org.jfzr.expansion.l022.L022TownWeatherSyncHub.TownRecipient;
import org.jfzr.expansion.l022.L022WeatherSnapshotCache;
import org.jfzr.expansion.l022.L022WeatherSnapshotCache.CachedWindowSnapshot;
import org.jfzr.expansion.l022.L022WeatherSnapshotCache.PreviewOverride;
import org.jfzr.feature.zenith.TownWeatherClockService;
import org.jfzr.feature.zenith.TownWeatherClockService.Weather;

public final class L022TownWeatherSyncTest {
  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }

  public static void main(String[] args) throws Exception {
    testCrossChannelDeterminism();
    testZeroAllocationCacheAndStormGuard();
    testForcedReconnectSlidingWindowCap();
    testBoundedSessionEviction();
    testWindowBoundaryTransitionBroadcast();
    testThroughputCapAndExceptionIsolation();
    testGmPreviewVersionRefresh();
    testConcurrentCacheAndGuardSafety();
    testFullTransitionWindowBroadcastNotSuppressed();
    testBroadcastFailureRecoversOnNextTick();
    testEntrySendFailureAllowsBroadcastRecoveryWhilePreservingStormLimit();
    System.out.println("ALL L022 TOWN WEATHER SYNC TESTS PASSED (11/11)!");
  }

  private static void testCrossChannelDeterminism() {
    L022TownWeatherSyncHub ch1 = new L022TownWeatherSyncHub(new TownWeatherClockService());
    L022TownWeatherSyncHub ch2 = new L022TownWeatherSyncHub(new TownWeatherClockService());
    L022TownWeatherSyncHub ch3 = new L022TownWeatherSyncHub(new TownWeatherClockService());

    long[] timestamps = {
      Instant.parse("2024-02-29T00:00:00Z").toEpochMilli(),
      Instant.parse("2024-02-29T12:00:05Z").toEpochMilli(),
      Instant.parse("2024-02-29T23:59:59Z").toEpochMilli(),
      Instant.parse("2038-01-19T03:14:07Z").toEpochMilli(),
      Instant.parse("2038-01-19T03:14:08Z").toEpochMilli(),
      Instant.parse("2038-01-19T03:15:03Z").toEpochMilli()
    };

    for (long ts : timestamps) {
      CachedWindowSnapshot s1 = ch1.snapshotCache().getOrRefresh(ts);
      CachedWindowSnapshot s2 = ch2.snapshotCache().getOrRefresh(ts);
      CachedWindowSnapshot s3 = ch3.snapshotCache().getOrRefresh(ts);
      assertSnapshotsIdentical(s1, s2, ts);
      assertSnapshotsIdentical(s1, s3, ts);
    }
  }

  private static void assertSnapshotsIdentical(
      CachedWindowSnapshot a, CachedWindowSnapshot b, long ts) {
    check(a.snapshotVersion() == b.snapshotVersion(), "version mismatch at " + ts);
    check(a.windowIndex() == b.windowIndex(), "windowIndex mismatch at " + ts);
    check(a.cacheBucket() == b.cacheBucket(), "cacheBucket mismatch at " + ts);
    check(a.inTransition() == b.inTransition(), "inTransition mismatch at " + ts);
    check(a.atmosphere().equals(b.atmosphere()), "atmosphere mismatch at " + ts);
    check(a.previousWeather() == b.previousWeather(), "previousWeather mismatch at " + ts);
    check(a.dayPhase() == b.dayPhase(), "dayPhase mismatch at " + ts);
    check(Float.compare(a.transitionProgress(), b.transitionProgress()) == 0, "progress mismatch");
    check(Arrays.equals(a.payloadCopy(), b.payloadCopy()), "payload bytes mismatch at " + ts);
  }

  private static void testZeroAllocationCacheAndStormGuard() {
    L022TownWeatherSyncHub hub = new L022TownWeatherSyncHub(new TownWeatherClockService());
    long baseMs = 900_000L * 2_000L + 60_000L; // stable period inside window 2000
    AtomicInteger delivered = new AtomicInteger();
    TownRecipient attacker = new TownRecipient(70001L, "Village_01", true, bytes -> delivered.incrementAndGet());

    SyncDispatchResult first = hub.onTownEnter(attacker, baseMs);
    check(first.dispatched(), "First town enter must dispatch");
    CachedWindowSnapshot firstRef = first.snapshot();

    for (int i = 1; i < 500; i++) {
      long nowMs = baseMs + (i * 2L); // 500 events within 1,000 ms
      SyncDispatchResult result = (i % 2 == 0)
          ? hub.onTownEnter(attacker, nowMs)
          : hub.onVillageReturn(attacker, nowMs);
      check(result.snapshot() == firstRef, "Snapshot reference must be reused (==) within window");
    }

    check(delivered.get() <= 3, "Delivered frames must be <= 3, got " + delivered.get());
    check(delivered.get() == 1, "Same-version cooldown should allow only 1 frame, got " + delivered.get());
    check(hub.stormGuard().suppressedStormCount() == 499L, "Expected 499 suppressed storm events");
    check(hub.snapshotCache().cacheRefreshes() == 1L, "Expected single cache refresh in stable window");
  }

  private static void testForcedReconnectSlidingWindowCap() {
    L022TownWeatherSyncHub hub = new L022TownWeatherSyncHub(new TownWeatherClockService());
    long baseMs = 900_000L * 2_100L + 30_000L;
    AtomicInteger delivered = new AtomicInteger();
    TownRecipient reconnectSpammer =
        new TownRecipient(70002L, "Village_Harbor", true, bytes -> delivered.incrementAndGet());

    for (int i = 0; i < 100; i++) {
      hub.onChannelHandoff(reconnectSpammer, baseMs + i * 10L, true);
    }
    check(delivered.get() == 3, "Forced reconnects must cap at 3 per 10s, got " + delivered.get());
    check(hub.stormGuard().suppressedRateLimitCount() == 97L, "Expected 97 rate-limited attempts");

    SyncDispatchResult afterWindow =
        hub.onChannelHandoff(reconnectSpammer, baseMs + 10_500L, true);
    check(afterWindow.dispatched(), "Push must succeed again after 10s sliding window expires");
    check(delivered.get() == 4, "Expected 4th delivery after sliding window reset");
  }

  private static void testBoundedSessionEviction() {
    L022StormGuard guard = new L022StormGuard(3_000L, 10_000L, 3, 50, 5_000L);
    long now = 100_000L;
    for (long id = 1; id <= 120; id++) {
      guard.tryAcquirePush(id, 1L, now + id * 10L, false);
    }
    check(guard.trackedSessionCount() <= 50, "Tracked sessions must stay bounded <= 50");

    int evicted = guard.evictStale(now + 20_000L);
    check(evicted > 0 && guard.trackedSessionCount() == 0, "Stale sessions must be fully evicted");
  }

  private static void testWindowBoundaryTransitionBroadcast() {
    L022TownWeatherSyncHub hub = new L022TownWeatherSyncHub(new TownWeatherClockService());
    long window0Stable = 900_000L * 3_000L + 60_000L;
    AtomicInteger townA = new AtomicInteger();
    AtomicInteger townB = new AtomicInteger();
    AtomicInteger dungeonC = new AtomicInteger();
    AtomicReference<byte[]> lastTownABytes = new AtomicReference<>();
    AtomicReference<byte[]> lastTownBBytes = new AtomicReference<>();

    List<TownRecipient> recipients = List.of(
        new TownRecipient(101L, "Village_Citadel", true, b -> {
          townA.incrementAndGet();
          lastTownABytes.set(b);
        }),
        new TownRecipient(102L, "Village_Port", true, b -> {
          townB.incrementAndGet();
          lastTownBBytes.set(b);
        }),
        new TownRecipient(201L, "Dungeon_01", false, b -> dungeonC.incrementAndGet()));

    hub.onTownEnter(recipients.get(0), window0Stable);
    hub.onTownTravel(recipients.get(1), window0Stable);
    SyncDispatchResult dungeonEnter = hub.onTownEnter(recipients.get(2), window0Stable);
    check(!dungeonEnter.dispatched() && dungeonEnter.suppressReason() == SuppressReason.NOT_IN_TOWN,
        "Dungeon recipient must not receive town weather");

    BroadcastReport stableTick = hub.tickTransitionBroadcast(window0Stable + 5_000L, recipients);
    check(stableTick.sentCount() == 0, "Already up-to-date town sessions must not be re-pushed");
    check(stableTick.skippedNonTown() == 1 && stableTick.skippedUpToDate() == 2,
        "Expected 1 non-town and 2 up-to-date skips");

    long window1Transition = 900_000L * 3_001L + 2_000L;
    BroadcastReport transitionTick = hub.tickTransitionBroadcast(window1Transition, recipients);
    check(transitionTick.sentCount() == 2, "Only 2 town sessions should receive transition broadcast");
    check(transitionTick.skippedNonTown() == 1, "Dungeon session must be skipped on transition");
    check(dungeonC.get() == 0, "Dungeon session must receive 0 frames");
    check(townA.get() == 2 && townB.get() == 2, "Each town session should now have 2 total frames");
    check(lastTownABytes.get() == lastTownBBytes.get(),
        "Broadcast should share identical pre-encoded byte[] reference across recipients");
    check(transitionTick.snapshot().inTransition(), "Snapshot at +2s must be in transition");

    long window1Stable = 900_000L * 3_001L + 20_000L;
    BroadcastReport settledTick = hub.tickTransitionBroadcast(window1Stable, recipients);
    check(settledTick.sentCount() == 2 && !settledTick.snapshot().inTransition(),
        "Settled stable window must broadcast once to town sessions");
  }

  private static void testThroughputCapAndExceptionIsolation() {
    L022TownWeatherSyncHub hub = new L022TownWeatherSyncHub(
        Clock.fixed(Instant.ofEpochMilli(900_000L * 4_000L + 30_000L), ZoneOffset.UTC),
        new L022WeatherSnapshotCache(new TownWeatherClockService()),
        new L022StormGuard(),
        null,
        2,
        60_000L);

    AtomicInteger okCount = new AtomicInteger();
    List<TownRecipient> recipients = List.of(
        new TownRecipient(301L, "Village_01", true, b -> {
          throw new IllegalStateException("simulated broken pipe");
        }),
        new TownRecipient(302L, "Village_01", true, b -> okCount.incrementAndGet()),
        new TownRecipient(303L, "Village_01", true, b -> okCount.incrementAndGet()),
        new TownRecipient(304L, "Village_01", true, b -> okCount.incrementAndGet()));

    BroadcastReport report = hub.tickTransitionBroadcast(900_000L * 4_000L + 30_000L, recipients);
    check(report.failedCount() == 1, "Broken session must be isolated and counted");
    check(report.sentCount() == 2, "Throughput cap of 2 must allow 2 healthy deliveries");
    check(report.deferredByCap() == 1, "4th recipient must be deferred by cap");
    check(okCount.get() == 2, "Exactly 2 healthy recipients should receive the frame");
  }

  private static void testGmPreviewVersionRefresh() {
    AtomicReference<PreviewOverride> activeOverride = new AtomicReference<>();
    L022WeatherSnapshotCache cache = new L022WeatherSnapshotCache(
        new TownWeatherClockService(),
        L022WeatherSnapshotCache.DEFAULT_TRANSITION_DURATION_MS,
        nowMs -> activeOverride.get());
    L022TownWeatherSyncHub hub = new L022TownWeatherSyncHub(
        Clock.systemUTC(), cache, new L022StormGuard(), null, 100, 60_000L);

    long stableTs = 900_000L * 5_000L + 60_000L;
    CachedWindowSnapshot normal = cache.getOrRefresh(stableTs);
    check(normal.previewVersion() == L022WeatherSnapshotCache.NO_PREVIEW_VERSION,
        "Initial snapshot must have no GM preview");

    activeOverride.set(new PreviewOverride(42L, Weather.AURORA, stableTs + 120_000L));
    CachedWindowSnapshot preview = cache.getOrRefresh(stableTs + 1_000L);
    check(preview != normal, "GM preview version change must atomically refresh cache slot");
    check(preview.previewVersion() == 42L && preview.atmosphere().weather() == Weather.AURORA,
        "Preview snapshot must reflect overridden AURORA weather");
    check(preview.snapshotVersion() != normal.snapshotVersion(),
        "Preview snapshot must have a distinct snapshotVersion");

    AtomicInteger pushed = new AtomicInteger();
    TownRecipient player = new TownRecipient(501L, "Village_01", true, b -> pushed.incrementAndGet());
    BroadcastReport r1 = hub.tickTransitionBroadcast(stableTs + 1_000L, List.of(player));
    check(r1.sentCount() == 1 && pushed.get() == 1, "Player must receive GM preview broadcast");
  }

  private static void testConcurrentCacheAndGuardSafety() throws Exception {
    L022TownWeatherSyncHub hub = new L022TownWeatherSyncHub(new TownWeatherClockService());
    long stableTs = 900_000L * 6_000L + 40_000L;
    int threads = 8;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch startGate = new CountDownLatch(1);
    List<Future<CachedWindowSnapshot>> futures = new ArrayList<>();

    for (int t = 0; t < threads; t++) {
      long sessionId = 80_000L + t;
      futures.add(pool.submit(() -> {
        startGate.await();
        TownRecipient recipient = new TownRecipient(sessionId, "Village_01", true, b -> {});
        CachedWindowSnapshot first = hub.onTownEnter(recipient, stableTs).snapshot();
        for (int i = 0; i < 50; i++) {
          CachedWindowSnapshot next = hub.onTownEnter(recipient, stableTs + i).snapshot();
          check(next == first, "Concurrent calls in same window must share exact reference");
        }
        return first;
      }));
    }
    startGate.countDown();
    CachedWindowSnapshot reference = null;
    for (Future<CachedWindowSnapshot> future : futures) {
      CachedWindowSnapshot snap = future.get();
      if (reference == null) {
        reference = snap;
      } else {
        check(snap == reference, "All threads must converge on the same cached snapshot reference");
      }
    }
    pool.shutdownNow();
  }

  private static void testFullTransitionWindowBroadcastNotSuppressed() {
    L022TownWeatherSyncHub hub = new L022TownWeatherSyncHub(new TownWeatherClockService());
    long boundaryMs = 900_000L * 7_000L;
    AtomicInteger delivered = new AtomicInteger();
    TownRecipient player =
        new TownRecipient(90001L, "Village_Citadel", true, b -> delivered.incrementAndGet());
    List<TownRecipient> recipients = List.of(player);

    SyncDispatchResult preBoundary = hub.onTownEnter(player, boundaryMs - 5_000L);
    check(preBoundary.dispatched(), "Pre-boundary town enter must dispatch");
    delivered.set(0);

    for (int sec = 0; sec < 16; sec++) {
      long tickMs = boundaryMs + sec * 1_000L;
      BroadcastReport report = hub.tickTransitionBroadcast(tickMs, recipients);
      check(report.sentCount() == 1, "Expected frame delivery at +" + sec + "s, got " + report.sentCount());
      check(report.suppressedByGuard() == 0, "Transition broadcast must not be suppressed at +" + sec + "s");
      check(report.skippedUpToDate() == 0, "Distinct transition/settled frame must not be skipped at +" + sec + "s");
      if (sec < 15) {
        check(report.snapshot().inTransition(), "Expected transition snapshot at +" + sec + "s");
      } else {
        check(!report.snapshot().inTransition(), "Expected settled steady-state snapshot at +15s");
      }
    }

    check(delivered.get() == 16, "Expected 15 transition frames + 1 settled frame, got " + delivered.get());
    check(hub.stormGuard().suppressedStormCount() == 0L, "Transition broadcasts must not pollute suppressedStormCount");
    check(hub.stormGuard().suppressedRateLimitCount() == 0L, "Transition broadcasts must not pollute suppressedRateLimitCount");

    BroadcastReport settledRepeat = hub.tickTransitionBroadcast(boundaryMs + 16_000L, recipients);
    check(settledRepeat.sentCount() == 0 && settledRepeat.skippedUpToDate() == 1,
        "Settled steady-state version must be committed and skipped on subsequent ticks");
  }

  private static void testBroadcastFailureRecoversOnNextTick() {
    L022TownWeatherSyncHub hub = new L022TownWeatherSyncHub(new TownWeatherClockService());
    long stableMs = 900_000L * 8_000L + 30_000L;
    AtomicBoolean failNext = new AtomicBoolean(true);
    AtomicInteger delivered = new AtomicInteger();
    TownRecipient player = new TownRecipient(90002L, "Village_Port", true, b -> {
      if (failNext.get()) {
        throw new RuntimeException("transient channel write failure");
      }
      delivered.incrementAndGet();
    });
    List<TownRecipient> recipients = List.of(player);

    BroadcastReport failedTick = hub.tickTransitionBroadcast(stableMs, recipients);
    check(failedTick.failedCount() == 1 && failedTick.sentCount() == 0,
        "Failed broadcast tick must record failedCount=1 and sentCount=0");
    check(hub.stormGuard().lastDeliveredVersion(90002L) == L022StormGuard.NO_VERSION,
        "Failed broadcast must not commit snapshotVersion");

    failNext.set(false);
    BroadcastReport recoveredTick = hub.tickTransitionBroadcast(stableMs + 1_000L, recipients);
    check(recoveredTick.sentCount() == 1 && recoveredTick.skippedUpToDate() == 0 && recoveredTick.failedCount() == 0,
        "Next tick after channel recovery must deliver without skippedUpToDate");
    check(delivered.get() == 1, "Recovered broadcast must deliver exactly 1 frame");
    check(hub.stormGuard().lastDeliveredVersion(90002L) == recoveredTick.snapshot().snapshotVersion(),
        "Successful recovery broadcast must commit snapshotVersion");

    BroadcastReport afterRecovery = hub.tickTransitionBroadcast(stableMs + 2_000L, recipients);
    check(afterRecovery.sentCount() == 0 && afterRecovery.skippedUpToDate() == 1,
        "Subsequent tick after recovery must skip up-to-date session");
  }

  private static void testEntrySendFailureAllowsBroadcastRecoveryWhilePreservingStormLimit() {
    L022TownWeatherSyncHub hub = new L022TownWeatherSyncHub(new TownWeatherClockService());
    long stableMs = 900_000L * 9_000L + 30_000L;
    AtomicBoolean failSend = new AtomicBoolean(true);
    AtomicInteger delivered = new AtomicInteger();
    TownRecipient player = new TownRecipient(90003L, "Village_01", true, b -> {
      if (failSend.get()) {
        throw new RuntimeException("transient socket error");
      }
      delivered.incrementAndGet();
    });

    SyncDispatchResult failedEnter = hub.onTownEnter(player, stableMs);
    check(!failedEnter.dispatched() && failedEnter.suppressReason() == SuppressReason.SEND_FAILED,
        "Failed onTownEnter must return SEND_FAILED");
    check(hub.stormGuard().lastDeliveredVersion(90003L) == L022StormGuard.NO_VERSION,
        "Failed onTownEnter must not commit snapshotVersion");

    failSend.set(false);
    BroadcastReport recovered = hub.tickTransitionBroadcast(stableMs + 1_000L, List.of(player));
    check(recovered.sentCount() == 1 && recovered.skippedUpToDate() == 0,
        "Scheduled broadcast must recover session after failed onTownEnter");
    check(delivered.get() == 1, "Recovered session should receive 1 frame");

    TownRecipient failingSpammer = new TownRecipient(90004L, "Village_01", true, b -> {
      throw new RuntimeException("persistent write failure");
    });
    int sendFailed = 0;
    int rateLimited = 0;
    for (int i = 0; i < 10; i++) {
      SyncDispatchResult r = hub.onTownEnter(failingSpammer, stableMs + i * 100L);
      if (r.suppressReason() == SuppressReason.SEND_FAILED) {
        sendFailed++;
      } else if (r.suppressReason() == SuppressReason.RATE_LIMIT_SUPPRESSED) {
        rateLimited++;
      }
    }
    check(sendFailed == 3, "Failing player entries must still cap at 3 attempts per 10s, got " + sendFailed);
    check(rateLimited == 7, "Remaining 7 rapid attempts must be rate-limited, got " + rateLimited);
  }
}
