// 【职责】在独立、无账号 JVM 中测量匿名池的分配、虚拟线程和真正的 JFR GC 顶层暂停。
// 【上下游】只处理匿名数字；小型负载不当作正式团本。
// 【不变量】不登录、不请求管理权限、不连接网络，不打开真实存档。
// 【修改指南】样本不足时如实报告；开销测量范围仅为已热身的 borrow/fill/release。
package org.jfzr.runtime.p18;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.concurrent.*;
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

  public static void main(String[] a) throws Exception {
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
    recycle(p, 3000);
    bean.getThreadAllocatedBytes(id);
    long before = bean.getThreadAllocatedBytes(id);
    long sum = recycle(p, 1000);
    long bytes = bean.getThreadAllocatedBytes(id) - before;
    if (sum != 499500) {
      throw new AssertionError("changed sample");
    }
    if (!RuntimeTelemetry.startIfRequested()) {
      throw new AssertionError("opt-in phase recorder not started");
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
    metrics.put("sum", sum);
    metrics.put("confirmed_virtual_io_thread", true);
    metrics.put(
        "actual_collector",
        ManagementFactory.getGarbageCollectorMXBeans().stream().map(c -> c.getName()).toList());
    System.out.println(AdminSupport.json(metrics));
    RuntimeTelemetry.stop();
  }
}
