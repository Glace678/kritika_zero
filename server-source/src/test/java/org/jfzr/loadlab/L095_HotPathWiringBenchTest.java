package org.jfzr.loadlab;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L095_AoiFanoutBudgetGuard;
import org.jfzr.redteam.guards.L095_LiveBanNonBlockingGuard;
import org.jfzr.redteam.guards.L095_LiveBanNonBlockingGuard.BanEntry;
import org.jfzr.redteam.guards.L095_LiveBanNonBlockingGuard.TargetType;
import org.jfzr.redteam.guards.L095_MoveDecodeAndCommitGuard;

/**
 * Unit tests and microbenchmarks for {@link L095_LiveBanNonBlockingGuard} and the combined 6-capsule
 * L095 hot-path wiring plan. Compiles and runs with only {@code server-source/build/server.jar},
 * and additionally exercises the SLF4J/Netty-backed capsules when {@code app/lib/*} is present.
 */
public final class L095_HotPathWiringBenchTest {
  private static final int SESSION_COUNT = 500;
  private static final int HZ_TICKS = 20;

  private L095_HotPathWiringBenchTest() {}

  public static void main(String[] args) throws Exception {
    testImmediateBanHitAndLatency();
    testTemporaryBanExpiryAndPermanentBan();
    testUnbanSnapshotEviction();
    testRefreshFailureRetainsPreviousSnapshot();
    testSingleFlightCoalescing();
    test500Sessions10HzZeroDbLookups();
    testCombinedHotPathMicrobench();
    System.out.println("L095_HotPathWiringBenchTest: ALL PASSED");
  }

  private static void testImmediateBanHitAndLatency() throws Exception {
    CopyOnWriteArrayList<BanEntry> store = new CopyOnWriteArrayList<>();
    try (L095_LiveBanNonBlockingGuard guard =
        new L095_LiveBanNonBlockingGuard(
            () -> List.copyOf(store), 30_000L, System::currentTimeMillis)) {
      assertNull(guard.check("cheater_01", 1001L, "10.0.0.9"), "clean user should pass");

      store.add(new BanEntry(101L, TargetType.ACCOUNT, "Cheater_01", 0L, "speedhack", "gm"));
      store.add(new BanEntry(102L, TargetType.CHARACTER, "2002", 0L, "dupe", "anticheat"));
      store.add(new BanEntry(103L, TargetType.IP, "::ffff:10.0.0.99", 0L, "botnet", "gm"));

      long startNs = System.nanoTime();
      guard.onBanMutated(1L);
      waitUntil(() -> guard.appliedEpoch() >= 1L, 1_000L);
      double effectiveMs = (System.nanoTime() - startNs) / 1_000_000.0;

      BanEntry acctHit = guard.check("CHEATER_01", 9999L, "10.0.0.1");
      assertNotNull(acctHit, "account ban must hit case-insensitively");
      assertEquals(101L, acctHit.banId(), "account ban id");
      Map<String, Object> compat = guard.checkAsFairPlayMap("cheater_01", 9999L, null);
      assertNotNull(compat, "compat map must be non-null");
      assertEquals("speedhack", compat.get("reason"), "compat reason");

      BanEntry charHit = guard.check("clean_acct", 2002L, "10.0.0.1");
      assertNotNull(charHit, "character ban must hit");
      assertEquals(102L, charHit.banId(), "character ban id");

      BanEntry ipHit = guard.check("clean_acct", 3003L, "10.0.0.99");
      assertNotNull(ipHit, "IPv4-mapped IPv6 ban must match IPv4");
      assertEquals(103L, ipHit.banId(), "ip ban id");

      assertTrue(effectiveMs < 100.0, "ban effective latency must be < 100ms, got " + effectiveMs);
      assertEquals(0L, guard.eventLoopDbLookups(), "eventLoopDbLookups must be 0");
      assertTrue(guard.hits() >= 4L, "hits counter must increment");
      System.out.printf(
          "[PASS] testImmediateBanHitAndLatency: effective=%.3fms eventLoopDbLookups=%d%n",
          effectiveMs, guard.eventLoopDbLookups());
    }
  }

  private static void testTemporaryBanExpiryAndPermanentBan() throws Exception {
    AtomicLong clockMs = new AtomicLong(1_700_000_000_000L);
    long tempExpireAt = clockMs.get() + 5_000L;
    List<BanEntry> store =
        List.of(
            new BanEntry(201L, TargetType.ACCOUNT, "temp_user", tempExpireAt, "mute_esc", "gm"),
            new BanEntry(202L, TargetType.CHARACTER, "8888", 0L, "perm_ban", "gm"));

    try (L095_LiveBanNonBlockingGuard guard =
        new L095_LiveBanNonBlockingGuard(() -> store, 0L, clockMs::get)) {
      guard.onBanMutated(1L);
      waitUntil(() -> guard.appliedEpoch() >= 1L, 1_000L);

      clockMs.set(tempExpireAt - 1L);
      assertNotNull(guard.check("temp_user", 0L), "temp ban active 1ms before expiry");
      assertNotNull(guard.check("other", 8888L), "permanent ban active");

      clockMs.set(tempExpireAt);
      assertNull(guard.check("temp_user", 0L), "temp ban must auto-release at expiresAtMs");
      assertNotNull(guard.check("other", 8888L), "permanent ban must remain active");
      assertEquals(0L, guard.eventLoopDbLookups(), "zero DB lookups during expiry check");
      System.out.println("[PASS] testTemporaryBanExpiryAndPermanentBan");
    }
  }

  private static void testUnbanSnapshotEviction() throws Exception {
    CopyOnWriteArrayList<BanEntry> store = new CopyOnWriteArrayList<>();
    store.add(new BanEntry(301L, TargetType.ACCOUNT, "redeemed", 0L, "false_pos", "gm"));
    try (L095_LiveBanNonBlockingGuard guard =
        new L095_LiveBanNonBlockingGuard(
            () -> List.copyOf(store), 0L, System::currentTimeMillis)) {
      guard.onBanMutated(1L);
      waitUntil(() -> guard.appliedEpoch() >= 1L, 1_000L);
      assertNotNull(guard.check("redeemed", 0L), "banned before unban");

      store.clear();
      guard.onBanMutated(2L);
      waitUntil(() -> guard.appliedEpoch() >= 2L, 1_000L);
      assertNull(guard.check("redeemed", 0L), "unbanned user must be evicted from snapshot");
      assertEquals(0, guard.currentSnapshot().size(), "snapshot size after unban");
      assertEquals(0L, guard.eventLoopDbLookups(), "zero DB lookups on unban check");
      System.out.println("[PASS] testUnbanSnapshotEviction");
    }
  }

  private static void testRefreshFailureRetainsPreviousSnapshot() throws Exception {
    AtomicBoolean failLoader = new AtomicBoolean(false);
    List<BanEntry> active = List.of(new BanEntry(401L, TargetType.ACCOUNT, "stay_banned", 0L, "r", "gm"));
    try (L095_LiveBanNonBlockingGuard guard =
        new L095_LiveBanNonBlockingGuard(
            () -> {
              if (failLoader.get()) {
                throw new IllegalStateException("simulated_sqlite_busy");
              }
              return active;
            },
            0L,
            System::currentTimeMillis)) {
      guard.onBanMutated(1L);
      waitUntil(() -> guard.appliedEpoch() >= 1L, 1_000L);
      assertNotNull(guard.check("stay_banned", 0L), "initial ban present");

      failLoader.set(true);
      guard.onBanMutated(2L);
      waitUntil(() -> guard.refreshFailures() >= 1L, 1_000L);
      assertNotNull(guard.check("stay_banned", 0L), "previous snapshot must be retained on error");
      assertEquals(1L, guard.currentSnapshot().epoch(), "snapshot epoch remains last good epoch");
      assertEquals(0L, guard.eventLoopDbLookups(), "zero DB lookups on failure fallback");
      System.out.println("[PASS] testRefreshFailureRetainsPreviousSnapshot");
    }
  }

  private static void testSingleFlightCoalescing() throws Exception {
    AtomicInteger loadCalls = new AtomicInteger(0);
    try (L095_LiveBanNonBlockingGuard guard =
        new L095_LiveBanNonBlockingGuard(
            () -> {
              loadCalls.incrementAndGet();
              try {
                Thread.sleep(15L);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
              }
              return List.of();
            },
            0L,
            System::currentTimeMillis)) {
      for (int epoch = 1; epoch <= 50; epoch++) {
        guard.onBanMutated(epoch);
      }
      waitUntil(() -> guard.appliedEpoch() >= 50L, 2_000L);
      assertTrue(loadCalls.get() <= 5, "single-flight must coalesce 50 bursts, got " + loadCalls.get());
      System.out.printf(
          "[PASS] testSingleFlightCoalescing: 50 mutations coalesced into %d IO loads%n",
          loadCalls.get());
    }
  }

  private static void test500Sessions10HzZeroDbLookups() throws Exception {
    AtomicReference<Thread> eventLoopThread = new AtomicReference<>();
    AtomicInteger dbCallsOnEventLoop = new AtomicInteger(0);
    CopyOnWriteArrayList<BanEntry> store = new CopyOnWriteArrayList<>();
    for (int i = 0; i < 10; i++) {
      store.add(new BanEntry(500L + i, TargetType.ACCOUNT, "bot_" + (i * 50), 0L, "bot", "gm"));
    }

    try (L095_LiveBanNonBlockingGuard guard =
        new L095_LiveBanNonBlockingGuard(
            () -> {
              if (Thread.currentThread() == eventLoopThread.get()) {
                dbCallsOnEventLoop.incrementAndGet();
              }
              return List.copyOf(store);
            },
            30_000L,
            System::currentTimeMillis)) {
      guard.onBanMutated(1L);
      waitUntil(() -> guard.appliedEpoch() >= 1L, 1_000L);

      String[] accounts = new String[SESSION_COUNT];
      long[] charIds = new long[SESSION_COUNT];
      for (int i = 0; i < SESSION_COUNT; i++) {
        accounts[i] = "bot_" + i;
        charIds[i] = 10_000L + i;
      }

      // Warm up JIT before measuring single-lookup latency.
      for (int w = 0; w < 2_000; w++) {
        guard.check(accounts[w % SESSION_COUNT], charIds[w % SESSION_COUNT], "127.0.0.1");
      }

      int totalChecks = SESSION_COUNT * HZ_TICKS;
      long[] samplesNs = new long[totalChecks];
      ExecutorService eventLoop = Executors.newSingleThreadExecutor(r -> new Thread(r, "sim-eventloop"));
      try {
        CountDownLatch done = new CountDownLatch(1);
        eventLoop.execute(
            () -> {
              eventLoopThread.set(Thread.currentThread());
              int idx = 0;
              for (int tick = 0; tick < HZ_TICKS; tick++) {
                if (tick == 10) {
                  guard.checkWithObservedEpoch(accounts[0], charIds[0], "127.0.0.1", 2L);
                }
                for (int s = 0; s < SESSION_COUNT; s++) {
                  long t0 = System.nanoTime();
                  guard.check(accounts[s], charIds[s], "127.0.0.1");
                  samplesNs[idx++] = System.nanoTime() - t0;
                }
              }
              done.countDown();
            });
        assertTrue(done.await(5L, TimeUnit.SECONDS), "eventLoop benchmark timed out");
      } finally {
        eventLoop.shutdownNow();
      }

      Arrays.sort(samplesNs);
      double p50Ms = samplesNs[samplesNs.length / 2] / 1_000_000.0;
      double p95Ms = samplesNs[(int) (samplesNs.length * 0.95)] / 1_000_000.0;
      double p99Ms = samplesNs[(int) (samplesNs.length * 0.99)] / 1_000_000.0;
      assertEquals(0L, guard.eventLoopDbLookups(), "eventLoopDbLookups must stay 0");
      assertEquals(0, dbCallsOnEventLoop.get(), "loader must never execute on EventLoop thread");
      assertTrue(p99Ms < 0.05, "500-session lookup P99 must be < 0.05ms, got " + p99Ms);
      System.out.printf(
          "[PASS] test500Sessions10HzZeroDbLookups: checks=%d dbOnLoop=%d p50=%.5fms p95=%.5fms p99=%.5fms%n",
          totalChecks, dbCallsOnEventLoop.get(), p50Ms, p95Ms, p99Ms);
    }
  }

  private static void testCombinedHotPathMicrobench() throws Exception {
    // 1) Guard #1: L095_LiveBanNonBlockingGuard
    List<BanEntry> bans = List.of(new BanEntry(901L, TargetType.ACCOUNT, "banned_bot", 0L, "r", "gm"));
    // 2) Guard #4: L095_MoveDecodeAndCommitGuard (single decode + validate-before-commit)
    L095_MoveDecodeAndCommitGuard moveGuard = new L095_MoveDecodeAndCommitGuard();
    moveGuard.seedAnchor(new float[] {100.0f, 0.0f, 100.0f}, 1_000_000_000L);
    byte[] rawMoveBody = encodePositionSyncBody(7001, 105.0f, 0.0f, 102.0f, 100);
    // 3) Guard #5: L095_AoiFanoutBudgetGuard (capped 3872 + shared slices)
    L095_AoiFanoutBudgetGuard aoiGuard = new L095_AoiFanoutBudgetGuard();
    List<L095_AoiFanoutBudgetGuard.NeighborSnapshot> crowdedNeighbors = buildNeighbors(200);

    try (L095_LiveBanNonBlockingGuard banGuard =
        new L095_LiveBanNonBlockingGuard(() -> bans, 0L, System::currentTimeMillis)) {
      banGuard.onBanMutated(1L);
      waitUntil(() -> banGuard.appliedEpoch() >= 1L, 1_000L);

      int iterations = 200;
      long[] guardedNs = new long[iterations];
      long[] baselineNs = new long[iterations];
      int maxFrameBytes = 0;

      for (int i = 0; i < iterations; i++) {
        long tBase0 = System.nanoTime();
        // Simulated unwired baseline: 3x redundant little-endian decode of movement payload.
        decodePositionBodyRaw(rawMoveBody);
        decodePositionBodyRaw(rawMoveBody);
        decodePositionBodyRaw(rawMoveBody);
        baselineNs[i] = System.nanoTime() - tBase0;

        long tGuard0 = System.nanoTime();
        assertNull(banGuard.check("player_" + i, 7001L, "10.0.0.2"), "valid player allowed");
        long moveNowNs = 1_000_000_000L + (i + 1L) * 100_000_000L;
        var decoded =
            L095_MoveDecodeAndCommitGuard.DecodedMove.ofPosition(
                7001, 100.0f + i * 0.5f, 0.0f, 100.0f, 100 + i * 100);
        var commit = moveGuard.validateAndCommitDecoded(decoded, 7001, moveNowNs, m -> {}, m -> {});
        assertTrue(commit.accepted(), "valid step accepted");
        var frame = aoiGuard.selectAndEncode3872(crowdedNeighbors);
        maxFrameBytes = Math.max(maxFrameBytes, frame.payload3872().length);
        guardedNs[i] = System.nanoTime() - tGuard0;
      }

      assertTrue(
          maxFrameBytes <= L095_AoiFanoutBudgetGuard.DEFAULT_MAX_FRAME_BYTES,
          "3872 frame must obey MTU budget, got " + maxFrameBytes);
      assertEquals(0L, banGuard.eventLoopDbLookups(), "combined bench eventLoopDbLookups == 0");

      boolean fullClasspathVerified = verifyOptionalNettySlf4jCapsules();
      Arrays.sort(baselineNs);
      Arrays.sort(guardedNs);
      System.out.printf(
          "[PASS] testCombinedHotPathMicrobench: baseline3xDecodeP95=%.4fms guardedComboP95=%.4fms "
              + "3872max=%dB dbLookups=%d full6Capsules=%s%n",
          baselineNs[(int) (iterations * 0.95)] / 1_000_000.0,
          guardedNs[(int) (iterations * 0.95)] / 1_000_000.0,
          maxFrameBytes,
          banGuard.eventLoopDbLookups(),
          fullClasspathVerified);
    }
  }

  /**
   * When {@code app/lib/*} (SLF4J + Netty) is on the runtime classpath, also exercises the other 3
   * capsules ({@code L095_ChatBroadcastGuard}, {@code L095_GearInspectGuard},
   * {@code L095_SlowConsumerBatchGuard}) via reflection so this test compiles with only {@code
   * server.jar} while still validating all 6 capsules in full-classpath runs.
   */
  private static boolean verifyOptionalNettySlf4jCapsules() throws Exception {
    if (!isClassPresent("org.slf4j.LoggerFactory") || !isClassPresent("io.netty.channel.Channel")) {
      return false;
    }
    // 1) L095_SlowConsumerBatchGuard.classifyOpcode(3872) == DROPPABLE_POSITION
    Class<?> slowClass = Class.forName("org.jfzr.redteam.guards.L095_SlowConsumerBatchGuard");
    Object priority = slowClass.getMethod("classifyOpcode", int.class).invoke(null, 3872);
    assertEquals("DROPPABLE_POSITION", priority.toString(), "3872 must classify as droppable");

    // 2) L095_ChatBroadcastGuard.encodeOnceAndDispatch encodes once for 500 recipients
    Class<?> chatClass = Class.forName("org.jfzr.redteam.guards.L095_ChatBroadcastGuard");
    AtomicInteger encodeCount = new AtomicInteger(0);
    AtomicInteger deliveredCount = new AtomicInteger(0);
    List<Integer> recipients = new ArrayList<>(SESSION_COUNT);
    for (int i = 0; i < SESSION_COUNT; i++) {
      recipients.add(i);
    }
    java.util.function.Predicate<Object> acceptAll = peer -> true;
    java.util.function.Supplier<Packet> encoder =
        () -> {
          encodeCount.incrementAndGet();
          return new Packet(0x4E4A, new byte[] {1, 2, 3, 4});
        };
    java.util.function.BiConsumer<Object, Object> consumer = (peer, pkt) -> deliveredCount.incrementAndGet();
    chatClass
        .getMethod(
            "encodeOnceAndDispatch",
            Collection.class,
            java.util.function.Predicate.class,
            java.util.function.Supplier.class,
            java.util.function.BiConsumer.class)
        .invoke(null, recipients, acceptAll, encoder, consumer);
    assertEquals(1, encodeCount.get(), "chat broadcast must encode once for 500 recipients");
    assertEquals(SESSION_COUNT, deliveredCount.get(), "chat broadcast must fan out to 500 recipients");

    // 3) L095_GearInspectGuard single-flight & cache hit using direct Executor
    Class<?> gearClass = Class.forName("org.jfzr.redteam.guards.L095_GearInspectGuard");
    AutoCloseable gearGuard = (AutoCloseable) gearClass.getConstructor().newInstance();
    try {
      AtomicInteger gearDbLoads = new AtomicInteger(0);
      CountDownLatch gotPayload = new CountDownLatch(1);
      java.util.function.Supplier<byte[]> loader =
          () -> {
            gearDbLoads.incrementAndGet();
            return new byte[] {0x2F, 0x5A, 1, 2};
          };
      java.util.concurrent.Executor direct = Runnable::run;
      java.util.function.Consumer<byte[]> onPayload = bytes -> gotPayload.countDown();
      java.util.function.Consumer<Throwable> onErr = err -> {};
      var inspectMethod =
          gearClass.getMethod(
              "inspectAsync",
              String.class,
              long.class,
              java.util.function.Supplier.class,
              java.util.concurrent.Executor.class,
              java.util.function.Consumer.class,
              java.util.function.Consumer.class);
      inspectMethod.invoke(gearGuard, "conn-1", 42L, loader, direct, onPayload, onErr);
      assertTrue(gotPayload.await(2L, TimeUnit.SECONDS), "gear inspect callback timed out");
      java.util.function.Consumer<byte[]> noopPayload = bytes -> {};
      Object secondStatus =
          inspectMethod.invoke(gearGuard, "conn-2", 42L, loader, direct, noopPayload, onErr);
      assertEquals("CACHE_HIT", secondStatus.toString(), "second gear inspect must hit cache");
      assertEquals(1, gearDbLoads.get(), "gear inspect must only hit DB once");
    } finally {
      gearGuard.close();
    }
    return true;
  }

  private static boolean isClassPresent(String className) {
    try {
      Class.forName(className, false, L095_HotPathWiringBenchTest.class.getClassLoader());
      return true;
    } catch (ClassNotFoundException missing) {
      return false;
    }
  }

  private static byte[] encodePositionSyncBody(int serial, float x, float y, float z, int ts) {
    ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(serial);
    buf.putFloat(x);
    buf.putFloat(y);
    buf.putFloat(z);
    buf.putInt(ts);
    return buf.array();
  }

  private static L095_MoveDecodeAndCommitGuard.DecodedMove decodePositionBodyRaw(byte[] body) {
    ByteBuffer buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
    return L095_MoveDecodeAndCommitGuard.DecodedMove.ofPosition(
        buf.getInt(), buf.getFloat(), buf.getFloat(), buf.getFloat(), buf.getInt());
  }

  private static List<L095_AoiFanoutBudgetGuard.NeighborSnapshot> buildNeighbors(int count) {
    List<L095_AoiFanoutBudgetGuard.NeighborSnapshot> list = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      double dist = 2.0 + (i * 0.45);
      L095_AoiFanoutBudgetGuard.Tier tier = classifyTier(dist);
      list.add(
          new L095_AoiFanoutBudgetGuard.NeighborSnapshot(
              1000 + i, 1L, tier, dist, 100.0f + i, 0.0f, 100.0f, 1.0f, 0.0f));
    }
    return list;
  }

  private static L095_AoiFanoutBudgetGuard.Tier classifyTier(double dist) {
    if (dist <= 18.0) {
      return L095_AoiFanoutBudgetGuard.Tier.NEAR;
    }
    if (dist <= 45.0) {
      return L095_AoiFanoutBudgetGuard.Tier.MID;
    }
    return L095_AoiFanoutBudgetGuard.Tier.FAR;
  }

  private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() >= deadline) {
        throw new AssertionError("condition not met within " + timeoutMs + "ms");
      }
      Thread.sleep(1L);
    }
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertNull(Object actual, String message) {
    if (actual != null) {
      throw new AssertionError(message + ": expected null, got " + actual);
    }
  }

  private static void assertNotNull(Object actual, String message) {
    if (actual == null) {
      throw new AssertionError(message + ": expected non-null");
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(message + ": expected=" + expected + ", actual=" + actual);
    }
  }
}
