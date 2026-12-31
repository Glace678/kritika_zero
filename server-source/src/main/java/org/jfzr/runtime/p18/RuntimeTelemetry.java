// 【职责】提供自有服务端 JVM 运行时快照及可选 JFR 实测的顶层 GC 暂停。
// 【上下游】仅供已有授权管理只读视图；只含进程堆和无身份汇总，不读玩家/全局系统。
// 【不变量】没有样本就显示 unavailable；JVM 已用堆绝不换算成客户机显存或最大空闲地址。
// 【修改指南】默认不启动采样。环最多 256 项；输出 P99 是观测样本，不保证任何线上时限。
package org.jfzr.runtime.p18;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import jdk.jfr.consumer.RecordingStream;

public final class RuntimeTelemetry {
  private RuntimeTelemetry() {}

  private static final long ALREADY_STARTED = -1L;
  private static final long NOT_REQUESTED = -2L;
  private static final long[] nanos = new long[256];
  private static final AtomicBoolean hookRegistered = new AtomicBoolean();
  private static long samples;
  private static long generation;
  private static boolean starting;
  private static RecordingStream stream;

  public static boolean startIfRequested() {
    return startIfRequested(RecordingStream::startAsync);
  }

  static boolean startIfRequested(Consumer<RecordingStream> starter) {
    long startGen = claimStartSlot();
    if (startGen < 0) {
      return startGen == ALREADY_STARTED;
    }
    RecordingStream r = null;
    boolean slotHeld = true;
    try {
      registerShutdownHookOnce();
      r = new RecordingStream();
      configureStream(r);
      starter.accept(r);
      boolean published = finishStart(r, startGen);
      slotHeld = false;
      if (!published) {
        r.close();
      }
      return published;
    } catch (RuntimeException | Error t) {
      if (r != null && slotHeld) {
        closeQuietly(r, t);
      }
      throw t;
    } finally {
      if (slotHeld) {
        clearStarting();
      }
    }
  }

  private static long claimStartSlot() {
    synchronized (RuntimeTelemetry.class) {
      while (starting) {
        try {
          RuntimeTelemetry.class.wait();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return stream != null ? ALREADY_STARTED : NOT_REQUESTED;
        }
      }
      if (stream != null) {
        return ALREADY_STARTED;
      }
      if (!Boolean.getBoolean("p18.telemetry.gcPhases")) {
        return NOT_REQUESTED;
      }
      starting = true;
      return generation;
    }
  }

  private static void configureStream(RecordingStream r) {
    r.enable("jdk.GCPhasePause").withThreshold(Duration.ZERO);
    r.onEvent("jdk.GCPhasePause", e -> record(e.getDuration().toNanos()));
    r.setMaxAge(Duration.ofSeconds(70));
    r.setMaxSize(8L * 1024 * 1024);
  }

  private static boolean finishStart(RecordingStream r, long startGen) {
    synchronized (RuntimeTelemetry.class) {
      starting = false;
      RuntimeTelemetry.class.notifyAll();
      if (generation != startGen) {
        return false;
      }
      stream = r;
      return true;
    }
  }

  private static void clearStarting() {
    synchronized (RuntimeTelemetry.class) {
      starting = false;
      RuntimeTelemetry.class.notifyAll();
    }
  }

  private static void registerShutdownHookOnce() {
    if (!hookRegistered.compareAndSet(false, true)) {
      return;
    }
    try {
      Runtime.getRuntime()
          .addShutdownHook(new Thread(RuntimeTelemetry::stop, "p18-runtime-telemetry-shutdown"));
    } catch (RuntimeException | Error t) {
      hookRegistered.set(false);
      throw t;
    }
  }

  private static void closeQuietly(RecordingStream r, Throwable primary) {
    try {
      r.close();
    } catch (RuntimeException | Error suppressed) {
      primary.addSuppressed(suppressed);
    }
  }

  static boolean isShutdownHookRegistered() {
    return hookRegistered.get();
  }

  private static synchronized void record(long n) {
    if (n >= 0) {
      nanos[(int) (samples & 255)] = n;
      ++samples;
    }
  }

  public static void stop() {
    RecordingStream old;
    synchronized (RuntimeTelemetry.class) {
      ++generation;
      old = stream;
      stream = null;
    }
    if (old != null) {
      old.close();
    }
  }

  public static synchronized Map<String, Object> snapshot() {
    var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
    var d = new LinkedHashMap<String, Object>();
    d.put("source", "current_server_JVM");
    d.put("heap_used_bytes", heap.getUsed());
    d.put("heap_committed_bytes", heap.getCommitted());
    d.put("gc_phase_samples_total", samples);
    int n = (int) Math.min(256, samples);
    d.put("gc_phase_window", n);
    d.put("gc_stream_started", stream != null);
    if (n > 0) {
      long[] v = Arrays.copyOf(nanos, n);
      Arrays.sort(v);
      d.put("gc_pause_p99_ms", v[(99 * n + 99) / 100 - 1] / 1_000_000.0);
    } else {
      d.put("gc_pause_p99_ms", "unavailable");
    }
    d.put("anonymous_pool_borrows", ArenaPacketPool.borrows());
    d.put("anonymous_pool_misses", ArenaPacketPool.misses());
    d.put("pool_active_borrowed", ArenaPacketPool.activeBorrowed());
    d.put("pool_double_release_rejected", ArenaPacketPool.doubleReleaseRejected());
    d.put("pool_lease_timeouts", ArenaPacketPool.leaseTimeouts());
    d.put("client_largest_virtual_gap", "unavailable: separate client address space");
    return d;
  }
}
