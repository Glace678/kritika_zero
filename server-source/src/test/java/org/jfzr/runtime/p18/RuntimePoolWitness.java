// 【职责】在独立、无账号 JVM 中测量匿名池的分配、虚拟线程和真正的 JFR GC 顶层暂停。
// 【上下游】只处理匿名数字；小型负载不当作正式团本。
// 【不变量】不登录、不请求管理权限、不连接网络，不打开真实存档。
// 【修改指南】样本不足时如实报告；开销测量范围仅为已热身的 borrow/fill/release。
package org.jfzr.runtime.p18;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.admin.AdminSupport;

public final class RuntimePoolWitness {
  private static volatile byte[] retained;

  static long recycle(ArenaPacketPool p, int frames) {
    long sum = 0;
    for (int i = 0; i < frames; i++) {
      var b = p.tryBorrow();
      if (b == null) {
        throw new AssertionError("pool empty");
      }
      b[0][5] = i;
      sum += b[0][5];
      p.release(b);
    }
    return sum;
  }

  private static void verifyPoolOwnershipAndDoubleRelease() throws Exception {
    var p = new ArenaPacketPool(4, 2, 11);
    var b1 = p.tryBorrow();
    var b2 = p.tryBorrow();
    if (b1 == null || b2 == null || b1 == b2) {
      throw new AssertionError("distinct slots expected");
    }
    expectThrows(IllegalArgumentException.class, () -> p.release((int[][]) null));
    expectThrows(IllegalArgumentException.class, () -> p.release(new int[1][1]));
    expectThrows(IllegalArgumentException.class, () -> p.release(new int[2][11]));

    p.release(b1);
    expectThrows(IllegalStateException.class, () -> p.release(b1));

    var seen = new IdentityHashMap<int[][], Boolean>();
    seen.put(b2, Boolean.TRUE);
    for (int i = 0; i < 3; i++) {
      var next = p.tryBorrow();
      if (next == null || seen.put(next, Boolean.TRUE) != null) {
        throw new AssertionError("aliased array borrowed");
      }
    }
    if (p.tryBorrow() != null) {
      throw new AssertionError("pool should be exhausted");
    }
    seen.keySet().forEach(p::release);
    verifyConcurrentDoubleRelease(p);
  }

  private static void verifyConcurrentDoubleRelease(ArenaPacketPool p) throws Exception {
    var block = p.tryBorrow();
    var gate = new CountDownLatch(1);
    var succeeded = new AtomicInteger();
    var rejected = new AtomicInteger();
    try (var exec = Executors.newFixedThreadPool(2)) {
      Runnable task =
          () -> {
            try {
              gate.await();
              p.release(block);
              succeeded.incrementAndGet();
            } catch (IllegalStateException expected) {
              rejected.incrementAndGet();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          };
      Future<?> f1 = exec.submit(task);
      Future<?> f2 = exec.submit(task);
      gate.countDown();
      f1.get();
      f2.get();
    }
    if (succeeded.get() != 1 || rejected.get() != 1) {
      throw new AssertionError("concurrent double release must succeed exactly once");
    }
  }

  private static void verifyLeaseAbaAndOwnership() {
    var p = new ArenaPacketPool(1, 2, 11);
    var l1 = p.tryBorrowLease();
    if (l1 == null || l1.buffer() == null) {
      throw new AssertionError("initial lease expected");
    }
    l1.close();
    var l2 = p.tryBorrowLease();
    if (l2 == null || l2.buffer() != l1.buffer()) {
      throw new AssertionError("single slot should be reused after close");
    }
    l1.close();
    if (p.tryBorrowLease() != null) {
      throw new AssertionError("ABA alias observed after repeated l1.close()");
    }
    expectThrows(IllegalStateException.class, () -> p.release(l1));
    if (p.tryBorrowLease() != null) {
      throw new AssertionError("ABA alias observed after stale release(l1)");
    }
    l2.close();
    try (var l3 = p.tryBorrowLease()) {
      if (l3 == null) {
        throw new AssertionError("slot should be available after l2.close()");
      }
    }
    verifyLeaseStaleGenerationAndOwnership(p);
  }

  private static void verifyLeaseStaleGenerationAndOwnership(ArenaPacketPool p) {
    long instBefore = p.rejectedDoubleReleases();
    long globalBefore = ArenaPacketPool.doubleReleaseRejected();

    var l4 = p.tryBorrowLease();
    if (l4 == null) {
      throw new AssertionError("expected active lease l4");
    }
    l4.buffer()[0][0] = 0x1337;
    expectThrows(IllegalStateException.class, () -> p.release(l4.buffer()));
    if (p.rejectedDoubleReleases() != instBefore + 1L
        || ArenaPacketPool.doubleReleaseRejected() != globalBefore + 1L) {
      throw new AssertionError("cross-mode release on Lease slot must increment rejected counters");
    }
    if (l4.buffer()[0][0] != 0x1337 || p.activeLeases() != 1 || p.tryBorrowLease() != null) {
      throw new AssertionError("rejected raw release must keep active Lease data and ownership");
    }
    p.release(l4);

    long token = p.tryBorrowToken();
    if (token < 0L) {
      throw new AssertionError("expected active token after l4 release");
    }
    int[][] tokenBuf = p.bufferOf(token);
    tokenBuf[0][0] = 0x4242;
    expectThrows(IllegalStateException.class, () -> p.release(tokenBuf));
    if (p.rejectedDoubleReleases() != instBefore + 2L
        || ArenaPacketPool.doubleReleaseRejected() != globalBefore + 2L) {
      throw new AssertionError("cross-mode release on token slot must increment rejected counters");
    }
    if (p.bufferOf(token)[0][0] != 0x4242 || p.activeLeases() != 1 || p.tryBorrowToken() != -1L) {
      throw new AssertionError("rejected raw release must keep active token data and ownership");
    }
    if (!p.releaseToken(token)) {
      throw new AssertionError("active token must still release cleanly");
    }

    verifyLeaseOwnershipAndDoubleReleaseTelemetry(p);
  }

  private static void verifyLeaseOwnershipAndDoubleReleaseTelemetry(ArenaPacketPool p) {
    expectThrows(IllegalArgumentException.class, () -> p.release((ArenaPacketPool.Lease) null));
    var other = new ArenaPacketPool(1, 2, 11);
    var otherLease = other.tryBorrowLease();
    expectThrows(IllegalArgumentException.class, () -> p.release(otherLease));
    other.release(otherLease);
    long otherInstBefore = other.rejectedDoubleReleases();
    long globalBefore = ArenaPacketPool.doubleReleaseRejected();
    expectThrows(IllegalStateException.class, () -> other.release(otherLease));
    if (other.rejectedDoubleReleases() != otherInstBefore + 1L
        || ArenaPacketPool.doubleReleaseRejected() != globalBefore + 1L) {
      throw new AssertionError("repeated release(Lease) must increment instance and global counters");
    }
    otherLease.close();
    if (other.rejectedDoubleReleases() != otherInstBefore + 1L
        || ArenaPacketPool.doubleReleaseRejected() != globalBefore + 1L) {
      throw new AssertionError("idempotent Lease.close() must not increment rejected counters");
    }
  }

  private static void verifyConcurrentLeaseClose() throws Exception {
    var p = new ArenaPacketPool(1, 2, 11);
    var lease = p.tryBorrowLease();
    var gate = new CountDownLatch(1);
    try (var exec = Executors.newFixedThreadPool(2)) {
      Runnable closeTask =
          () -> {
            try {
              gate.await();
              lease.close();
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          };
      Future<?> f1 = exec.submit(closeTask);
      Future<?> f2 = exec.submit(closeTask);
      gate.countDown();
      f1.get();
      f2.get();
    }
    var reborrowed = p.tryBorrowLease();
    if (reborrowed == null || p.tryBorrowLease() != null) {
      throw new AssertionError("concurrent lease.close() must return slot exactly once");
    }
    reborrowed.close();
  }

  private static void runLeaseIteration(
      ArenaPacketPool p,
      ConcurrentHashMap<int[][], Boolean> active,
      AtomicInteger aliases,
      AtomicInteger errors,
      int workerId,
      int iter) {
    try (var lease = p.tryBorrowLease()) {
      if (lease == null) {
        Thread.onSpinWait();
        return;
      }
      int[][] buf = lease.buffer();
      if (active.putIfAbsent(buf, Boolean.TRUE) != null) {
        aliases.incrementAndGet();
        return;
      }
      try {
        int token = (workerId << 16) ^ iter;
        buf[0][0] = token;
        Thread.onSpinWait();
        if (buf[0][0] != token) {
          aliases.incrementAndGet();
        }
        if (iter % 3 == 0) {
          throw new IllegalStateException("simulated exception path");
        }
      } finally {
        active.remove(buf);
      }
      if (iter % 5 == 0) {
        lease.close();
      }
    } catch (IllegalStateException expected) {
      if (!"simulated exception path".equals(expected.getMessage())) {
        errors.incrementAndGet();
      }
    } catch (Throwable unexpected) {
      errors.incrementAndGet();
    }
  }

  private static void runLeaseWorker(
      ArenaPacketPool p,
      ConcurrentHashMap<int[][], Boolean> active,
      AtomicInteger aliases,
      AtomicInteger errors,
      int workerId,
      int iterations) {
    for (int i = 0; i < iterations; i++) {
      runLeaseIteration(p, active, aliases, errors, workerId, i);
    }
  }

  private static void verifyConcurrentLeaseStressAndExceptionClose() throws Exception {
    verifyConcurrentLeaseClose();
    int slots = 4;
    var p = new ArenaPacketPool(slots, 2, 11);
    var active = new ConcurrentHashMap<int[][], Boolean>();
    var aliases = new AtomicInteger();
    var errors = new AtomicInteger();
    int threads = 8;
    var futures = new ArrayList<Future<?>>();
    try (var exec = Executors.newFixedThreadPool(threads)) {
      for (int t = 0; t < threads; t++) {
        int workerId = t;
        futures.add(exec.submit(() -> runLeaseWorker(p, active, aliases, errors, workerId, 2000)));
      }
      for (var f : futures) {
        f.get();
      }
    }
    if (aliases.get() != 0 || errors.get() != 0) {
      throw new AssertionError(
          "concurrent lease stress failed: aliases=" + aliases.get() + " errors=" + errors.get());
    }
    var drained = new ArrayList<ArenaPacketPool.Lease>();
    var seen = new IdentityHashMap<int[][], Boolean>();
    for (int i = 0; i < slots; i++) {
      var lease = p.tryBorrowLease();
      if (lease == null || seen.put(lease.buffer(), Boolean.TRUE) != null) {
        throw new AssertionError("slot leak or alias detected after concurrent stress");
      }
      drained.add(lease);
    }
    if (p.tryBorrowLease() != null) {
      throw new AssertionError("pool capacity exceeded after concurrent stress");
    }
    drained.forEach(ArenaPacketPool.Lease::close);
  }

  private static void verifyTelemetryFailureClose() {
    var closed = new AtomicBoolean();
    var heldLockOnClose = new AtomicBoolean();
    expectThrows(
        IllegalStateException.class,
        () ->
            RuntimeTelemetry.startIfRequested(
                r -> {
                  if (Thread.holdsLock(RuntimeTelemetry.class)) {
                    throw new AssertionError("starter must not hold RuntimeTelemetry.class");
                  }
                  r.onClose(
                      () -> {
                        boolean held = Thread.holdsLock(RuntimeTelemetry.class);
                        heldLockOnClose.set(held);
                        closed.set(true);
                        if (held) {
                          throw new AssertionError("onClose must not hold RuntimeTelemetry.class");
                        }
                      });
                  throw new IllegalStateException("simulated jfr start failure");
                }));
    if (!closed.get()) {
      throw new AssertionError("failed RecordingStream was not closed");
    }
    if (heldLockOnClose.get()) {
      throw new AssertionError("closeQuietly held RuntimeTelemetry.class during onClose");
    }
    if (!RuntimeTelemetry.isShutdownHookRegistered()) {
      throw new AssertionError("shutdown hook should be registered before starting stream");
    }
    if (Boolean.TRUE.equals(RuntimeTelemetry.snapshot().get("gc_stream_started"))) {
      throw new AssertionError("stream should remain unstarted after failure");
    }
  }

  private static void verifyTelemetryFailureAfterStartAsync() {
    var closed = new AtomicBoolean();
    var heldLockOnClose = new AtomicBoolean();
    expectThrows(
        IllegalStateException.class,
        () ->
            RuntimeTelemetry.startIfRequested(
                r -> {
                  r.onClose(
                      () -> {
                        boolean held = Thread.holdsLock(RuntimeTelemetry.class);
                        heldLockOnClose.set(held);
                        closed.set(true);
                        if (held) {
                          throw new AssertionError("onClose must not hold RuntimeTelemetry.class");
                        }
                      });
                  r.startAsync();
                  throw new IllegalStateException("simulated failure after startAsync");
                }));
    if (!closed.get()) {
      throw new AssertionError("started RecordingStream was not closed on failure");
    }
    if (heldLockOnClose.get()) {
      throw new AssertionError("closeQuietly held RuntimeTelemetry.class after startAsync");
    }
    if (Boolean.TRUE.equals(RuntimeTelemetry.snapshot().get("gc_stream_started"))) {
      throw new AssertionError("gc_stream_started should remain false after startAsync failure");
    }
    if (!RuntimeTelemetry.startIfRequested()) {
      throw new AssertionError("stream should start cleanly after previous failure");
    }
    if (!Boolean.TRUE.equals(RuntimeTelemetry.snapshot().get("gc_stream_started"))) {
      throw new AssertionError("gc_stream_started should be true after restart");
    }
    RuntimeTelemetry.stop();
  }

  private static void verifyTelemetryConcurrentStopDuringStart() throws Exception {
    var enteredStarter = new CountDownLatch(1);
    var stopCompleted = new CountDownLatch(1);
    var closed = new AtomicBoolean();
    var heldLockOnClose = new AtomicBoolean();
    try (var exec = Executors.newSingleThreadExecutor()) {
      Future<Boolean> startFuture =
          exec.submit(
              () ->
                  RuntimeTelemetry.startIfRequested(
                      r -> {
                        r.onClose(
                            () -> {
                              boolean held = Thread.holdsLock(RuntimeTelemetry.class);
                              heldLockOnClose.set(held);
                              closed.set(true);
                            });
                        r.startAsync();
                        enteredStarter.countDown();
                        awaitLatch(stopCompleted);
                      }));
      if (!enteredStarter.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("starter did not run in time");
      }
      RuntimeTelemetry.stop();
      stopCompleted.countDown();
      if (startFuture.get(5, TimeUnit.SECONDS)) {
        throw new AssertionError("startIfRequested should return false when cancelled by stop()");
      }
    }
    if (!closed.get() || heldLockOnClose.get()) {
      throw new AssertionError("cancelled stream must close outside RuntimeTelemetry.class lock");
    }
    if (Boolean.TRUE.equals(RuntimeTelemetry.snapshot().get("gc_stream_started"))) {
      throw new AssertionError("gc_stream_started should be false after concurrent stop");
    }
  }

  private static void verifyTelemetryConcurrentStart() throws Exception {
    var gate = new CountDownLatch(1);
    var starterCalls = new AtomicInteger();
    try (var exec = Executors.newFixedThreadPool(2)) {
      Callable<Boolean> task =
          () -> {
            gate.await();
            return RuntimeTelemetry.startIfRequested(
                r -> {
                  starterCalls.incrementAndGet();
                  r.startAsync();
                });
          };
      Future<Boolean> f1 = exec.submit(task);
      Future<Boolean> f2 = exec.submit(task);
      gate.countDown();
      if (!f1.get(5, TimeUnit.SECONDS) || !f2.get(5, TimeUnit.SECONDS)) {
        throw new AssertionError("both concurrent startIfRequested calls should return true");
      }
    } finally {
      RuntimeTelemetry.stop();
    }
    if (starterCalls.get() != 1) {
      throw new AssertionError("expected exactly 1 stream start, got " + starterCalls.get());
    }
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("timed out waiting for latch");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted waiting for latch", e);
    }
  }

  private static void verifyTelemetryIdempotentStop() {
    RuntimeTelemetry.stop();
    if (Boolean.TRUE.equals(RuntimeTelemetry.snapshot().get("gc_stream_started"))) {
      throw new AssertionError("stream should be stopped");
    }
    RuntimeTelemetry.stop();
    if (!RuntimeTelemetry.startIfRequested()) {
      throw new AssertionError("stream should restart after stop");
    }
    if (!RuntimeTelemetry.isShutdownHookRegistered()) {
      throw new AssertionError("shutdown hook should be registered");
    }
    RuntimeTelemetry.stop();
    RuntimeTelemetry.stop();
  }

  private static void expectThrows(Class<? extends Throwable> type, Runnable action) {
    try {
      action.run();
    } catch (Throwable t) {
      if (type.isInstance(t)) {
        return;
      }
      throw new AssertionError("unexpected exception " + t, t);
    }
    throw new AssertionError("expected " + type.getSimpleName());
  }

  private static long measureZeroAllocRecycle() {
    var p = new ArenaPacketPool(8, 4, 11);
    var all = new ArrayList<int[][]>();
    for (int i = 0; i < 8; i++) {
      all.add(p.tryBorrow());
    }
    if (p.tryBorrow() != null) {
      throw new AssertionError("pool should exhaust");
    }
    all.forEach(p::release);
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    bean.setThreadAllocatedMemoryEnabled(true);
    long id = Thread.currentThread().threadId();
    recycle(p, 15000);
    bean.getThreadAllocatedBytes(id);
    long before = bean.getThreadAllocatedBytes(id);
    long sum = recycle(p, 1000);
    long bytes = bean.getThreadAllocatedBytes(id) - before;
    if (sum != 499500 || bytes != 0) {
      throw new AssertionError("changed sample or non-zero allocation: sum=" + sum + " bytes=" + bytes);
    }
    return bytes;
  }

  public static void main(String[] a) throws Exception {
    String prevGcPhases = System.getProperty("p18.telemetry.gcPhases");
    if (prevGcPhases == null) {
      System.setProperty("p18.telemetry.gcPhases", "true");
    }
    try {
      verifyPoolOwnershipAndDoubleRelease();
      verifyLeaseAbaAndOwnership();
      verifyConcurrentLeaseStressAndExceptionClose();
      long bytes = measureZeroAllocRecycle();
      verifyTelemetryFailureClose();
      if (!RuntimeTelemetry.startIfRequested()) {
        throw new AssertionError("opt-in phase recorder not started");
      }
      if (!RuntimeTelemetry.isShutdownHookRegistered()) {
        throw new AssertionError("shutdown hook not registered on start");
      }
      try (var e = Executors.newVirtualThreadPerTaskExecutor()) {
        Future<Boolean> f = e.submit(() -> Thread.currentThread().isVirtual());
        if (!f.get()) {
          throw new AssertionError("not virtual");
        }
      }
      for (int i = 0; i < 3; i++) {
        retained = new byte[3 * 1024 * 1024];
        System.gc();
      }
      long end = System.nanoTime() + 3_000_000_000L;
      var metrics = RuntimeTelemetry.snapshot();
      while (((Number) metrics.get("gc_phase_samples_total")).longValue() == 0
          && System.nanoTime() < end) {
        Thread.sleep(90);
        metrics = RuntimeTelemetry.snapshot();
      }
      metrics.put("threads_allocated_bytes_for_1000_pool_frames", bytes);
      metrics.put("sum", 499500L);
      metrics.put("confirmed_virtual_io_thread", true);
      metrics.put(
          "actual_collector",
          ManagementFactory.getGarbageCollectorMXBeans().stream().map(c -> c.getName()).toList());
      System.out.println(AdminSupport.json(metrics));
      verifyTelemetryLifecycle();
    } finally {
      RuntimeTelemetry.stop();
      if (prevGcPhases == null) {
        System.clearProperty("p18.telemetry.gcPhases");
      } else {
        System.setProperty("p18.telemetry.gcPhases", prevGcPhases);
      }
    }
  }

  private static void verifyTelemetryLifecycle() throws Exception {
    verifyTelemetryIdempotentStop();
    verifyTelemetryFailureAfterStartAsync();
    verifyTelemetryConcurrentStopDuringStart();
    verifyTelemetryConcurrentStart();
  }
}
