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
    expectThrows(IllegalArgumentException.class, () -> p.release(null));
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
