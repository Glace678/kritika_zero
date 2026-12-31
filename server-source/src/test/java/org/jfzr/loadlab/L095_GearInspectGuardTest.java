// 【模块职责】验证 L095_GearInspectGuard 的缓存命中/TTL/LRU、100 并发 Single-Flight、单连接频控、队列满背压、EventLoop 线程安全与优雅关闭。
// 【上游入口与下游输出】独立压测与回归入口，直接实例化 L095_GearInspectGuard、Netty EventLoop 与 SboxCryptor 进行断言。
// 【线程模型与不变量】所有测试均在 finally 中关闭执行器与 EventLoopGroup，确保零后台线程残留与确定性通过。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L095_GearInspectGuard 后必须运行本测试确认全部断言与性能门禁通过。

package org.jfzr.loadlab;

import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.redteam.guards.L095_GearInspectGuard;
import org.jfzr.redteam.guards.L095_GearInspectGuard.DispatchStatus;
import org.jfzr.redteam.guards.L095_GearInspectGuard.MetricsSnapshot;

public final class L095_GearInspectGuardTest {
  private static int assertions;

  private L095_GearInspectGuardTest() {}

  public static void main(String[] args) throws Exception {
    testCacheHitLatencyAndDefensiveCopy();
    testCacheTtlExpirationAndLruEviction();
    testInvalidateCharacterAndStaleInFlightProtection();
    testSingleFlight100ConcurrentThreads();
    testPerConnectionCooldownRateLimit();
    testQueueFullBackpressureProtection();
    testEventLoopCallbackThreadSafetyWithSboxCryptor();
    testGracefulShutdown();
    System.out.println("L095_GearInspectGuardTest PASS (" + assertions + " assertions)");
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L095_GearInspectGuardTest 失败: " + message);
    }
  }

  private static byte[] samplePayload(long characterId, String tag) {
    return ("0x2F5A:char=" + characterId + ":" + tag).getBytes(StandardCharsets.UTF_8);
  }

  private static void testCacheHitLatencyAndDefensiveCopy() throws Exception {
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    AtomicInteger loadCount = new AtomicInteger();
    byte[] expected = samplePayload(2002L, "v1");

    try (L095_GearInspectGuard guard =
        new L095_GearInspectGuard(2_048, 10_000L, 0L, 2, 64, 1_024, clock::get)) {
      byte[] first =
          awaitSingleLoad(
              guard,
              "conn-1",
              2002L,
              () -> {
                loadCount.incrementAndGet();
                return expected.clone();
              });
      check(Arrays.equals(expected, first), "首次返回报文应与源快照一致");
      // 模拟调用方原地修改返回字节（如 SboxCryptor.encodeInPlace），确认不污染缓存
      first[0] = (byte) 0xFF;

      int iterations = 200;
      double avgMs = measureCacheHits(guard, 2002L, expected, loadCount, iterations);
      check(avgMs < 0.05, "缓存命中平均耗时应 < 0.05ms，实际=" + avgMs + "ms");
      check(loadCount.get() == 1, "缓存命中期间底层加载次数必须保持为 1");

      MetricsSnapshot m = guard.metrics();
      check(m.cacheHits() == iterations, "cacheHits 计数应准确");
      check(m.cacheMisses() == 1L, "cacheMisses 计数应准确");
      check(m.hitRate() > 0.99, "缓存命中率应 > 99%");
    }
  }

  private static double measureCacheHits(
      L095_GearInspectGuard guard, long charId, byte[] expected, AtomicInteger loadCount, int count) {
    long startNanos = System.nanoTime();
    for (int i = 0; i < count; i++) {
      AtomicReference<byte[]> hitBytes = new AtomicReference<>();
      DispatchStatus status =
          guard.inspectAsync(
              "conn-" + i,
              charId,
              () -> {
                loadCount.incrementAndGet();
                return expected.clone();
              },
              Runnable::run,
              hitBytes::set,
              null);
      check(status == DispatchStatus.CACHE_HIT, "二次查询应命中缓存");
      check(Arrays.equals(expected, hitBytes.get()), "缓存命中返回应保持未污染的防御性副本");
      hitBytes.get()[0] = (byte) 0xEE;
    }
    return (System.nanoTime() - startNanos) / 1_000_000.0 / count;
  }

  private static void testCacheTtlExpirationAndLruEviction() throws Exception {
    AtomicLong clock = new AtomicLong(10_000_000_000L);
    AtomicInteger loadCount = new AtomicInteger();

    try (L095_GearInspectGuard guard =
        new L095_GearInspectGuard(2, 10_000L, 0L, 2, 64, 1_024, clock::get)) {
      awaitSingleLoad(guard, "c1", 101L, () -> samplePayload(101L, "n" + loadCount.incrementAndGet()));
      awaitSingleLoad(guard, "c2", 102L, () -> samplePayload(102L, "n" + loadCount.incrementAndGet()));
      check(loadCount.get() == 2, "前两个角色各查库 1 次");

      // 访问 101 刷新其 LRU 热度，再写入 103 触发淘汰最久未用的 102
      DispatchStatus hit101 =
          guard.inspectAsync("c3", 101L, () -> samplePayload(101L, "unused"), Runnable::run, b -> {}, null);
      check(hit101 == DispatchStatus.CACHE_HIT, "101 应命中缓存并刷新 LRU");

      awaitSingleLoad(guard, "c4", 103L, () -> samplePayload(103L, "n" + loadCount.incrementAndGet()));
      check(guard.metrics().cacheSize() == 2, "LRU 容量上限应严格保持为 2");

      // 102 已被淘汰，应重新查库
      awaitSingleLoad(guard, "c5", 102L, () -> samplePayload(102L, "n" + loadCount.incrementAndGet()));
      check(loadCount.get() == 4, "被 LRU 淘汰的 102 应触发重新查库");

      // 推进时钟 10 秒，验证 TTL 过期
      clock.addAndGet(TimeUnit.SECONDS.toNanos(10L));
      awaitSingleLoad(guard, "c6", 102L, () -> samplePayload(102L, "n" + loadCount.incrementAndGet()));
      check(loadCount.get() == 5, "TTL 到期后应重新查库");
      check(guard.metrics().cacheExpired() >= 1L, "cacheExpired 应记录过期淘汰");
    }
  }

  private static void testInvalidateCharacterAndStaleInFlightProtection() throws Exception {
    AtomicLong clock = new AtomicLong(50_000_000_000L);
    CountDownLatch loaderEntered = new CountDownLatch(1);
    CountDownLatch releaseStaleLoader = new CountDownLatch(1);

    try (L095_GearInspectGuard guard =
        new L095_GearInspectGuard(128, 10_000L, 0L, 2, 64, 1_024, clock::get)) {
      CountDownLatch firstDone = new CountDownLatch(1);
      guard.inspectAsync(
          "c-stale",
          5005L,
          () -> {
            loaderEntered.countDown();
            awaitQuietly(releaseStaleLoader);
            return samplePayload(5005L, "stale-gear");
          },
          Runnable::run,
          b -> firstDone.countDown(),
          null);
      check(loaderEntered.await(3L, TimeUnit.SECONDS), "首次在途查询应进入加载器");

      // 在途查询未完成时发生装备穿脱/强化，主动失效
      guard.invalidateCharacter(5005L);
      releaseStaleLoader.countDown();
      check(firstDone.await(3L, TimeUnit.SECONDS), "旧在途查询应正常结束不阻塞");

      // 再次查看 5005 不应命中旧快照，必须加载新装备
      byte[] fresh = awaitSingleLoad(guard, "c-fresh", 5005L, () -> samplePayload(5005L, "new-gear"));
      check(Arrays.equals(samplePayload(5005L, "new-gear"), fresh), "失效后在途旧快照不得回填污染缓存");

      // 已缓存条目被主动失效后应重新查库
      guard.invalidateCharacter(5005L);
      byte[] v3 = awaitSingleLoad(guard, "c-v3", 5005L, () -> samplePayload(5005L, "v3-gear"));
      check(Arrays.equals(samplePayload(5005L, "v3-gear"), v3), "主动失效缓存后应刷新到最新装备快照");
      check(guard.metrics().invalidations() == 2L, "invalidations 计数应为 2");
    }
  }

  private static void testSingleFlight100ConcurrentThreads() throws Exception {
    int concurrency = 100;
    AtomicInteger dbQueryCount = new AtomicInteger();
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch allSubmitted = new CountDownLatch(concurrency);
    CountDownLatch allCallbacksDone = new CountDownLatch(concurrency);
    List<byte[]> results = Collections.synchronizedList(new ArrayList<>(concurrency));
    List<Long> submitLatenciesNs = Collections.synchronizedList(new ArrayList<>(concurrency));
    byte[] expected = samplePayload(9001L, "hot-star");

    ExecutorService callers = Executors.newFixedThreadPool(concurrency);
    try (L095_GearInspectGuard guard =
        new L095_GearInspectGuard(2_048, 10_000L, 0L, 4, 256, 4_096, System::nanoTime)) {
      for (int i = 0; i < concurrency; i++) {
        String connId = "bot-" + i;
        callers.execute(
            () ->
                submitConcurrentInspect(
                    guard, connId, expected, dbQueryCount, startGate, allSubmitted,
                    allCallbacksDone, results, submitLatenciesNs));
      }
      startGate.countDown();
      check(allSubmitted.await(5L, TimeUnit.SECONDS), "100 个调用线程应立即返回不阻塞");
      long maxSubmitMs =
          submitLatenciesNs.stream().mapToLong(Long::longValue).max().orElse(0L) / 1_000_000L;
      check(maxSubmitMs < 30L, "调用线程不得阻塞等待 40ms 查库完成，实际最大提交耗时=" + maxSubmitMs + "ms");

      check(allCallbacksDone.await(5L, TimeUnit.SECONDS), "100 个异步回调应全部完成");
      check(dbQueryCount.get() == 1, "100 并发看装同一角色时底层查询必须仅执行 1 次，实际=" + dbQueryCount.get());
      check(results.size() == concurrency, "100 个调用方都应收到回包，实际=" + results.size());
      for (byte[] item : results) {
        check(Arrays.equals(expected, item), "合并后的回包内容必须完全一致");
      }
      check(guard.metrics().singleFlightCoalesced() >= 1L, "singleFlightCoalesced 计数应大于 0");
    } finally {
      callers.shutdownNow();
    }
  }

  private static void submitConcurrentInspect(
      L095_GearInspectGuard guard,
      String connId,
      byte[] expected,
      AtomicInteger dbQueryCount,
      CountDownLatch startGate,
      CountDownLatch allSubmitted,
      CountDownLatch allCallbacksDone,
      List<byte[]> results,
      List<Long> submitLatenciesNs) {
    awaitQuietly(startGate);
    long t0 = System.nanoTime();
    DispatchStatus status =
        guard.inspectAsync(
            connId,
            9001L,
            () -> {
              dbQueryCount.incrementAndGet();
              sleepQuietly(40L);
              return expected.clone();
            },
            Runnable::run,
            bytes -> {
              results.add(bytes);
              allCallbacksDone.countDown();
            },
            err -> allCallbacksDone.countDown());
    submitLatenciesNs.add(System.nanoTime() - t0);
    check(
        status == DispatchStatus.ASYNC_DISPATCHED
            || status == DispatchStatus.SINGLE_FLIGHT_JOINED
            || status == DispatchStatus.CACHE_HIT,
        "100 并发请求应全部被接纳，实际=" + status);
    allSubmitted.countDown();
  }

  private static void testPerConnectionCooldownRateLimit() throws Exception {
    AtomicLong clock = new AtomicLong(100_000_000_000L);
    try (L095_GearInspectGuard guard =
        new L095_GearInspectGuard(2_048, 10_000L, 300L, 2, 64, 1_024, clock::get)) {
      awaitSingleLoad(guard, "conn-A", 3001L, () -> samplePayload(3001L, "g1"));

      // 同一连接 100ms 内重复看装 -> 冷却拒绝
      clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(100L));
      DispatchStatus rejected =
          guard.inspectAsync("conn-A", 3001L, () -> samplePayload(3001L, "g1"), Runnable::run, b -> {}, null);
      check(rejected == DispatchStatus.REJECTED_COOLDOWN, "300ms 冷却期内同连接应被拒收");

      // 不同连接同时看装 -> 正常命中缓存
      DispatchStatus otherConn =
          guard.inspectAsync("conn-B", 3001L, () -> samplePayload(3001L, "g1"), Runnable::run, b -> {}, null);
      check(otherConn == DispatchStatus.CACHE_HIT, "其他连接不受 conn-A 冷却影响");

      // 冷却期满（再过 200ms，总计 300ms） -> 放行
      clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(200L));
      DispatchStatus allowed =
          guard.inspectAsync("conn-A", 3001L, () -> samplePayload(3001L, "g1"), Runnable::run, b -> {}, null);
      check(allowed == DispatchStatus.CACHE_HIT, "冷却期满后同连接应恢复放行");
      check(guard.metrics().cooldownRejected() == 1L, "cooldownRejected 计数应为 1");

      guard.clearConnection("conn-A");
    }
  }

  private static void testQueueFullBackpressureProtection() throws Exception {
    CountDownLatch blockWorker = new CountDownLatch(1);
    CountDownLatch workerStarted = new CountDownLatch(1);

    // 1 个工作线程 + 队列容量 1：最多容纳 2 个在途任务，第 3 个不同目标必须显式背压拒收
    try (L095_GearInspectGuard guard =
        new L095_GearInspectGuard(128, 10_000L, 0L, 1, 1, 1_024, System::nanoTime)) {
      DispatchStatus s1 =
          guard.inspectAsync(
              "c1",
              7001L,
              () -> {
                workerStarted.countDown();
                awaitQuietly(blockWorker);
                return samplePayload(7001L, "p1");
              },
              Runnable::run,
              b -> {},
              null);
      check(s1 == DispatchStatus.ASYNC_DISPATCHED, "第 1 个任务应进入工作线程");
      check(workerStarted.await(3L, TimeUnit.SECONDS), "工作线程应已开始执行");

      DispatchStatus s2 =
          guard.inspectAsync(
              "c2", 7002L, () -> samplePayload(7002L, "p2"), Runnable::run, b -> {}, null);
      check(s2 == DispatchStatus.ASYNC_DISPATCHED, "第 2 个任务应进入容量为 1 的队列");

      DispatchStatus s3 =
          guard.inspectAsync(
              "c3", 7003L, () -> samplePayload(7003L, "p3"), Runnable::run, b -> {}, null);
      check(s3 == DispatchStatus.REJECTED_OVERLOAD, "队列满时第 3 个任务必须显式背压拒收");
      check(guard.metrics().queueRejected() == 1L, "queueRejected 计数应为 1");
    } finally {
      blockWorker.countDown();
    }
  }

  private static void testEventLoopCallbackThreadSafetyWithSboxCryptor() throws Exception {
    EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    try (L095_GearInspectGuard guard =
        new L095_GearInspectGuard(2_048, 10_000L, 0L, 4, 128, 1_024, System::nanoTime)) {
      EventLoop targetLoop = group.next();
      SboxCryptor serverEncryptor = SboxCryptor.forServerDownlink(0);
      SboxCryptor clientDecryptor = SboxCryptor.forClientUplink(0);

      int requestCount = 24;
      CountDownLatch done = new CountDownLatch(requestCount);
      AtomicInteger offLoopCallbacks = new AtomicInteger();
      AtomicInteger cryptoMismatches = new AtomicInteger();

      for (int i = 0; i < requestCount; i++) {
        long targetCharId = 8000L + (i % 6);
        byte[] plain = samplePayload(targetCharId, "loop-safe");
        guard.inspectAsync(
            "conn-el-" + i,
            targetCharId,
            () -> {
              sleepQuietly(5L);
              return plain.clone();
            },
            targetLoop,
            payload -> {
              if (!targetLoop.inEventLoop()) {
                offLoopCallbacks.incrementAndGet();
              }
              byte[] wire = payload.clone();
              serverEncryptor.encodeInPlace(wire, 0, wire.length);
              byte[] decoded = clientDecryptor.decode(wire, 0, wire.length);
              if (!Arrays.equals(plain, decoded)) {
                cryptoMismatches.incrementAndGet();
              }
              done.countDown();
            },
            err -> {
              cryptoMismatches.incrementAndGet();
              done.countDown();
            });
      }

      check(done.await(5L, TimeUnit.SECONDS), "全部 EventLoop 回调应在超时前完成");
      check(offLoopCallbacks.get() == 0, "所有回调必须严格在目标 EventLoop 线程执行");
      check(cryptoMismatches.get() == 0, "单 EventLoop 串行执行 SboxCryptor 加解密必须 100% 一致");
    } finally {
      group.shutdownGracefully(0L, 1L, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testGracefulShutdown() {
    L095_GearInspectGuard guard = new L095_GearInspectGuard();
    check(!guard.isShutdown(), "新实例不应处于关闭状态");
    guard.shutdown();
    check(guard.isShutdown(), "shutdown 后应标记为已关闭");
    DispatchStatus afterClose =
        guard.inspectAsync("c-closed", 1L, () -> samplePayload(1L, "x"), Runnable::run, b -> {}, null);
    check(afterClose == DispatchStatus.REJECTED_SHUTDOWN, "关闭后新请求应返回 REJECTED_SHUTDOWN");
  }

  private static byte[] awaitSingleLoad(
      L095_GearInspectGuard guard, String connKey, long charId, java.util.function.Supplier<byte[]> loader)
      throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    AtomicReference<byte[]> ref = new AtomicReference<>();
    AtomicReference<Throwable> errRef = new AtomicReference<>();
    DispatchStatus status =
        guard.inspectAsync(
            connKey,
            charId,
            loader,
            Runnable::run,
            bytes -> {
              ref.set(bytes);
              latch.countDown();
            },
            err -> {
              errRef.set(err);
              latch.countDown();
            });
    check(
        status == DispatchStatus.ASYNC_DISPATCHED || status == DispatchStatus.CACHE_HIT,
        "预期正常受理，实际=" + status);
    check(latch.await(3L, TimeUnit.SECONDS), "等待看装回调超时");
    check(errRef.get() == null, "不应出现异常: " + errRef.get());
    return ref.get();
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(5L, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
