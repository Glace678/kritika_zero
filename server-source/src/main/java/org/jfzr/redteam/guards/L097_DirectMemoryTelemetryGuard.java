// 【职责】零分配采集 Netty 池化堆外直接内存与 JVM BufferPoolMXBean 指标快照。
// 【上下游】供 RuntimeTelemetry.snapshot() 单行接线丰富遥测字段，供离线压测断言活跃租借块增量。
// 【不变量】仅只读查询 PooledByteBufAllocator.DEFAULT 与缓存的 direct MXBean，不加锁、不切换分配器。
// 【修改指南】修改字段名或采集逻辑后跑 L097_NettyByteBufLeakHuntTest 与 server-source/build.py。
package org.jfzr.redteam.guards;

import io.netty.buffer.ByteBufAllocatorMetric;
import io.netty.buffer.PoolArenaMetric;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocatorMetric;
import io.netty.util.ResourceLeakDetector;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class L097_DirectMemoryTelemetryGuard {
  public static final String KEY_NETTY_USED_DIRECT_BYTES = "netty_used_direct_bytes";
  public static final String KEY_NETTY_USED_HEAP_BYTES = "netty_used_heap_bytes";
  public static final String KEY_NETTY_ACTIVE_DIRECT_ALLOCATIONS =
      "netty_active_direct_allocations";
  public static final String KEY_NETTY_ACTIVE_DIRECT_BYTES = "netty_active_direct_bytes";
  public static final String KEY_JVM_DIRECT_BUFFER_COUNT = "jvm_direct_buffer_count";
  public static final String KEY_JVM_DIRECT_BUFFER_USED_BYTES = "jvm_direct_buffer_used_bytes";
  public static final String KEY_LEAK_DETECTOR_LEVEL = "leak_detector_level";

  private static final PooledByteBufAllocatorMetric POOLED_METRIC =
      PooledByteBufAllocator.DEFAULT.metric();
  private static final ByteBufAllocatorMetric ALLOCATOR_METRIC = POOLED_METRIC;
  private static final BufferPoolMXBean DIRECT_BUFFER_POOL = resolveDirectBufferPool();

  private L097_DirectMemoryTelemetryGuard() {}

  private static BufferPoolMXBean resolveDirectBufferPool() {
    List<BufferPoolMXBean> pools =
        ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class);
    for (int i = 0, n = pools.size(); i < n; i++) {
      BufferPoolMXBean pool = pools.get(i);
      if ("direct".equals(pool.getName())) {
        return pool;
      }
    }
    return null;
  }

  public static long activeDirectAllocations() {
    List<PoolArenaMetric> arenas = POOLED_METRIC.directArenas();
    long total = 0L;
    for (int i = 0, n = arenas.size(); i < n; i++) {
      total += arenas.get(i).numActiveAllocations();
    }
    return total;
  }

  public static long activeDirectBytes() {
    List<PoolArenaMetric> arenas = POOLED_METRIC.directArenas();
    long total = 0L;
    for (int i = 0, n = arenas.size(); i < n; i++) {
      total += arenas.get(i).numActiveBytes();
    }
    return total;
  }

  public static Map<String, Object> snapshot() {
    Map<String, Object> metrics = new LinkedHashMap<>(16);
    enrich(metrics);
    return metrics;
  }

  public static void enrich(Map<String, Object> target) {
    Objects.requireNonNull(target, "target");
    List<PoolArenaMetric> arenas = POOLED_METRIC.directArenas();
    long activeAllocs = 0L;
    long activeBytes = 0L;
    for (int i = 0, n = arenas.size(); i < n; i++) {
      PoolArenaMetric arena = arenas.get(i);
      activeAllocs += arena.numActiveAllocations();
      activeBytes += arena.numActiveBytes();
    }
    long jvmDirectCount = DIRECT_BUFFER_POOL == null ? -1L : DIRECT_BUFFER_POOL.getCount();
    long jvmDirectBytes = DIRECT_BUFFER_POOL == null ? -1L : DIRECT_BUFFER_POOL.getMemoryUsed();
    target.put(KEY_NETTY_USED_DIRECT_BYTES, ALLOCATOR_METRIC.usedDirectMemory());
    target.put(KEY_NETTY_USED_HEAP_BYTES, ALLOCATOR_METRIC.usedHeapMemory());
    target.put(KEY_NETTY_ACTIVE_DIRECT_ALLOCATIONS, activeAllocs);
    target.put(KEY_NETTY_ACTIVE_DIRECT_BYTES, activeBytes);
    target.put(KEY_JVM_DIRECT_BUFFER_COUNT, jvmDirectCount);
    target.put(KEY_JVM_DIRECT_BUFFER_USED_BYTES, jvmDirectBytes);
    target.put(KEY_LEAK_DETECTOR_LEVEL, ResourceLeakDetector.getLevel().name());
  }
}
