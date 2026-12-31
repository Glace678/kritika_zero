// 【模块职责】提供慢消费者出站分级丢帧准入、按 EventLoop 分桶批刷与 0x5EEB 进城双向分页同步防御胶囊。
// 【上游入口与下游输出】供 GameMessageDelivery 与 TownServiceRouter 零侵入接线，下游经 WriteBatchScope 合并写刷。
// 【线程模型与不变量】无锁原子计数，跨通道写刷严格按目标 EventLoop 分桶串行执行；CRITICAL 帧绝不静默丢弃。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改阈值或优先级映射后须运行 L095_SlowConsumerBatchGuardTest 全量校验。
package org.jfzr.redteam.guards;

import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.EventLoop;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jfzr.net.WriteBatchScope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Plug-and-play backpressure defense capsule for crowded town broadcasts.
 *
 * <p>Provides graded frame shedding for slow consumers, EventLoop-bucketed batch flushes via
 * {@link WriteBatchScope}, and bidirectional paged {@code 0x5EEB} appearance sync helpers.
 */
public final class L095_SlowConsumerBatchGuard {
  private static final Logger log = LoggerFactory.getLogger(L095_SlowConsumerBatchGuard.class);

  public static final int OP_VILLAGE_POSITIONS = 3872;
  public static final int OP_POSITION_SYNC = 0xA8B2;
  public static final int OP_ACTION_SYNC = 0x66DC;
  public static final int OP_DIRECTION_SYNC = 0x1379;
  public static final int OP_USE_MEGAPHONE = 0xFE79;
  public static final int OP_CHAT_BROADCAST = 0x4E4A;
  public static final int OP_OTHER_PLAYER_DETAIL = 0x2F5A;
  public static final int OP_CREATE_OTHER_PLAYER = 0x5EEB;

  public static final long DEFAULT_POSITION_DROP_BYTES = 128L * 1024L;
  public static final long DEFAULT_NORMAL_DROP_BYTES = 384L * 1024L;
  public static final int DEFAULT_SYNC_PAGE_SIZE = 16;

  private static final L095_SlowConsumerBatchGuard SHARED = new L095_SlowConsumerBatchGuard();

  private final boolean enabled;
  private final long positionDropThresholdBytes;
  private final long normalDropThresholdBytes;

  private final AtomicLong deliveredFrames = new AtomicLong();
  private final AtomicLong criticalDeliveredFrames = new AtomicLong();
  private final AtomicLong droppedPositionFrames = new AtomicLong();
  private final AtomicLong droppedNormalFrames = new AtomicLong();
  private final AtomicLong eventLoopBuckets = new AtomicLong();
  private final AtomicLong crossThreadSubmissions = new AtomicLong();
  private final AtomicLong batchChannelFlushes = new AtomicLong();

  public enum FramePriority {
    /** Login, trade, visibility enter/leave, 0x2F5A, 0x5EEB; never silently dropped. */
    CRITICAL,
    /** Chat and ordinary social notifications; shed only under severe queue saturation. */
    NORMAL,
    /** High-frequency overwriteable movement/position updates (3872, 0xA8B2, 0x66DC, 0x1379). */
    DROPPABLE_POSITION
  }

  public record DeliveryItem(Channel channel, byte[] payload, FramePriority priority) {}

  public record BatchDispatchReport(
      int eventLoopBuckets,
      int crossThreadSubmissions,
      int inlineBuckets,
      int queuedItems) {}

  public record BidirectionalSyncPlan<T>(
      List<List<T>> incomingPagesForNewcomer, List<List<T>> outgoingPagesToNeighbors) {}

  public record BidirectionalSyncResult(
      int newcomerPages, int neighborPages, int framesToNewcomer, int framesToNeighbors) {}

  public record StatsSnapshot(
      long deliveredFrames,
      long criticalDeliveredFrames,
      long droppedPositionFrames,
      long droppedNormalFrames,
      long eventLoopBuckets,
      long crossThreadSubmissions,
      long batchChannelFlushes) {}

  public L095_SlowConsumerBatchGuard() {
    this(
        Boolean.parseBoolean(System.getProperty("jfzr.l095.guard.enabled", "true")),
        Long.getLong("jfzr.l095.positionDropBytes", DEFAULT_POSITION_DROP_BYTES),
        Long.getLong("jfzr.l095.normalDropBytes", DEFAULT_NORMAL_DROP_BYTES));
  }

  public L095_SlowConsumerBatchGuard(
      boolean enabled, long positionDropThresholdBytes, long normalDropThresholdBytes) {
    if (positionDropThresholdBytes < 0L || normalDropThresholdBytes < positionDropThresholdBytes) {
      throw new IllegalArgumentException(
          "Thresholds must satisfy 0 <= positionDropThresholdBytes <= normalDropThresholdBytes");
    }
    this.enabled = enabled;
    this.positionDropThresholdBytes = positionDropThresholdBytes;
    this.normalDropThresholdBytes = normalDropThresholdBytes;
  }

  public static L095_SlowConsumerBatchGuard shared() {
    return SHARED;
  }

  public boolean isEnabled() {
    return this.enabled;
  }

  public static FramePriority classifyOpcode(int opcode) {
    return switch (opcode) {
      case OP_VILLAGE_POSITIONS, OP_POSITION_SYNC, OP_ACTION_SYNC, OP_DIRECTION_SYNC ->
          FramePriority.DROPPABLE_POSITION;
      case OP_USE_MEGAPHONE, OP_CHAT_BROADCAST -> FramePriority.NORMAL;
      default -> FramePriority.CRITICAL;
    };
  }

  public static long pendingOutboundBytes(Channel channel) {
    if (channel == null) {
      return 0L;
    }
    Channel.Unsafe unsafe = channel.unsafe();
    if (unsafe == null) {
      return 0L;
    }
    ChannelOutboundBuffer outbound = unsafe.outboundBuffer();
    return outbound == null ? 0L : outbound.totalPendingWriteBytes();
  }

  public boolean shouldDeliver(Channel channel, FramePriority priority) {
    return shouldDeliver(channel, priority, pendingOutboundBytes(channel));
  }

  /**
   * Admission gate for outbound frames.
   *
   * <p>CRITICAL frames are always admitted on active channels regardless of writability or queue
   * depth, preserving original protocol ordering and zero-loss guarantees.
   */
  public boolean shouldDeliver(Channel channel, FramePriority priority, long pendingBytes) {
    if (channel == null || !channel.isActive()) {
      return false;
    }
    FramePriority effective = priority == null ? FramePriority.CRITICAL : priority;
    if (!this.enabled || effective == FramePriority.CRITICAL) {
      this.deliveredFrames.incrementAndGet();
      if (effective == FramePriority.CRITICAL) {
        this.criticalDeliveredFrames.incrementAndGet();
      }
      return true;
    }
    boolean writable = channel.isWritable();
    long queued = Math.max(0L, pendingBytes);
    if (effective == FramePriority.DROPPABLE_POSITION) {
      if (!writable || queued >= this.positionDropThresholdBytes) {
        this.droppedPositionFrames.incrementAndGet();
        return false;
      }
      this.deliveredFrames.incrementAndGet();
      return true;
    }
    if (!writable && queued >= this.normalDropThresholdBytes) {
      this.droppedNormalFrames.incrementAndGet();
      return false;
    }
    this.deliveredFrames.incrementAndGet();
    return true;
  }

  /** Broadcasts a shared pre-encoded frame to targets grouped by EventLoop. */
  public BatchDispatchReport broadcast(
      Collection<Channel> targets, byte[] payload, FramePriority priority) {
    if (targets == null || targets.isEmpty() || payload == null) {
      return new BatchDispatchReport(0, 0, 0, 0);
    }
    List<DeliveryItem> items = new ArrayList<>(targets.size());
    for (Channel target : targets) {
      if (target != null && target.isActive()) {
        items.add(new DeliveryItem(target, payload, priority));
      }
    }
    return dispatchBatch(items);
  }

  /**
   * Buckets delivery items by owning {@link EventLoop}, submits at most one task per EventLoop,
   * and coalesces writes per channel via {@link WriteBatchScope} to at most one flush per batch.
   */
  public BatchDispatchReport dispatchBatch(List<DeliveryItem> items) {
    if (items == null || items.isEmpty()) {
      return new BatchDispatchReport(0, 0, 0, 0);
    }
    Map<EventLoop, List<DeliveryItem>> buckets = groupByEventLoop(items);
    int crossThread = 0;
    int inline = 0;
    int queued = 0;
    for (Map.Entry<EventLoop, List<DeliveryItem>> entry : buckets.entrySet()) {
      EventLoop loop = entry.getKey();
      List<DeliveryItem> bucket = entry.getValue();
      queued += bucket.size();
      this.eventLoopBuckets.incrementAndGet();
      if (loop.inEventLoop()) {
        inline++;
        flushBucketOnLoop(bucket);
      } else {
        crossThread += submitBucketOffLoop(loop, bucket);
      }
    }
    return new BatchDispatchReport(buckets.size(), crossThread, inline, queued);
  }

  private Map<EventLoop, List<DeliveryItem>> groupByEventLoop(List<DeliveryItem> items) {
    Map<EventLoop, List<DeliveryItem>> buckets = new IdentityHashMap<>();
    for (DeliveryItem item : items) {
      if (item == null || item.channel() == null || item.payload() == null) {
        continue;
      }
      if (!item.channel().isActive()) {
        continue;
      }
      EventLoop loop = item.channel().eventLoop();
      buckets.computeIfAbsent(loop, ignored -> new ArrayList<>()).add(item);
    }
    return buckets;
  }

  private int submitBucketOffLoop(EventLoop loop, List<DeliveryItem> bucket) {
    try {
      this.crossThreadSubmissions.incrementAndGet();
      loop.execute(() -> flushBucketOnLoop(bucket));
      return 1;
    } catch (RejectedExecutionException rejected) {
      log.warn("[L095] EventLoop rejected batch of {} items: {}", bucket.size(), rejected.getMessage());
      return 0;
    }
  }

  private void flushBucketOnLoop(List<DeliveryItem> bucket) {
    Map<Channel, List<DeliveryItem>> perChannel = new LinkedHashMap<>();
    for (DeliveryItem item : bucket) {
      if (item.channel().isActive()) {
        perChannel.computeIfAbsent(item.channel(), ignored -> new ArrayList<>()).add(item);
      }
    }
    for (Map.Entry<Channel, List<DeliveryItem>> entry : perChannel.entrySet()) {
      writeChannelBatchOnLoop(entry.getKey(), entry.getValue());
    }
  }

  private void writeChannelBatchOnLoop(Channel channel, List<DeliveryItem> items) {
    if (!channel.isActive()) {
      return;
    }
    int written = 0;
    try (WriteBatchScope ignored = WriteBatchScope.open(channel)) {
      for (DeliveryItem item : items) {
        if (shouldDeliver(channel, item.priority())) {
          WriteBatchScope.write(channel, item.payload());
          written++;
        }
      }
    }
    if (written > 0) {
      this.batchChannelFlushes.incrementAndGet();
    }
  }

  /**
   * Plans bounded bidirectional {@code 0x5EEB} appearance sync pages for a newcomer entering town.
   *
   * <p>Excludes {@code newcomer} and duplicates, slicing both incoming (neighbors -> newcomer) and
   * outgoing (newcomer -> neighbors) delivery into pages of {@code pageSize}.
   */
  public static <T> BidirectionalSyncPlan<T> planBidirectionalAppearanceSync(
      T newcomer, List<T> existingNeighbors, int pageSize) {
    if (pageSize <= 0) {
      throw new IllegalArgumentException("pageSize must be >= 1");
    }
    if (existingNeighbors == null || existingNeighbors.isEmpty()) {
      return new BidirectionalSyncPlan<>(List.of(), List.of());
    }
    LinkedHashSet<T> unique = new LinkedHashSet<>();
    for (T neighbor : existingNeighbors) {
      if (neighbor != null && !Objects.equals(neighbor, newcomer)) {
        unique.add(neighbor);
      }
    }
    if (unique.isEmpty()) {
      return new BidirectionalSyncPlan<>(List.of(), List.of());
    }
    List<List<T>> pages = slicePages(new ArrayList<>(unique), pageSize);
    return new BidirectionalSyncPlan<>(pages, pages);
  }

  private static <T> List<List<T>> slicePages(List<T> items, int pageSize) {
    List<List<T>> pages = new ArrayList<>((items.size() + pageSize - 1) / pageSize);
    for (int start = 0; start < items.size(); start += pageSize) {
      int end = Math.min(start + pageSize, items.size());
      pages.add(Collections.unmodifiableList(new ArrayList<>(items.subList(start, end))));
    }
    return Collections.unmodifiableList(pages);
  }

  /**
   * Executes bidirectional paged {@code 0x5EEB} sync using {@link FramePriority#CRITICAL} so
   * visibility frames are never silently dropped and the newcomer frame is encoded once.
   */
  public BidirectionalSyncResult dispatchBidirectionalSync(
      Channel newcomerChannel,
      List<Channel> neighborChannels,
      Supplier<byte[]> newcomerFrameSupplier,
      Function<Channel, byte[]> neighborFrameBuilder,
      int pageSize) {
    if (newcomerChannel == null || !newcomerChannel.isActive()) {
      return new BidirectionalSyncResult(0, 0, 0, 0);
    }
    BidirectionalSyncPlan<Channel> plan =
        planBidirectionalAppearanceSync(newcomerChannel, neighborChannels, pageSize);
    int framesToNewcomer = deliverIncomingPages(newcomerChannel, plan, neighborFrameBuilder);
    int framesToNeighbors = deliverOutgoingPages(plan, newcomerFrameSupplier);
    return new BidirectionalSyncResult(
        plan.incomingPagesForNewcomer().size(),
        plan.outgoingPagesToNeighbors().size(),
        framesToNewcomer,
        framesToNeighbors);
  }

  private int deliverIncomingPages(
      Channel newcomerChannel,
      BidirectionalSyncPlan<Channel> plan,
      Function<Channel, byte[]> neighborFrameBuilder) {
    int total = 0;
    for (List<Channel> page : plan.incomingPagesForNewcomer()) {
      List<DeliveryItem> items = new ArrayList<>(page.size());
      for (Channel neighbor : page) {
        byte[] frame = neighborFrameBuilder.apply(neighbor);
        if (frame != null) {
          items.add(new DeliveryItem(newcomerChannel, frame, FramePriority.CRITICAL));
        }
      }
      if (!items.isEmpty()) {
        dispatchBatch(items);
        total += items.size();
      }
    }
    return total;
  }

  private int deliverOutgoingPages(
      BidirectionalSyncPlan<Channel> plan, Supplier<byte[]> newcomerFrameSupplier) {
    if (plan.outgoingPagesToNeighbors().isEmpty()) {
      return 0;
    }
    byte[] newcomerFrame = newcomerFrameSupplier.get();
    if (newcomerFrame == null) {
      return 0;
    }
    int total = 0;
    for (List<Channel> page : plan.outgoingPagesToNeighbors()) {
      BatchDispatchReport report = broadcast(page, newcomerFrame, FramePriority.CRITICAL);
      total += report.queuedItems();
    }
    return total;
  }

  public StatsSnapshot stats() {
    return new StatsSnapshot(
        this.deliveredFrames.get(),
        this.criticalDeliveredFrames.get(),
        this.droppedPositionFrames.get(),
        this.droppedNormalFrames.get(),
        this.eventLoopBuckets.get(),
        this.crossThreadSubmissions.get(),
        this.batchChannelFlushes.get());
  }

  public void resetStats() {
    this.deliveredFrames.set(0L);
    this.criticalDeliveredFrames.set(0L);
    this.droppedPositionFrames.set(0L);
    this.droppedNormalFrames.set(0L);
    this.eventLoopBuckets.set(0L);
    this.crossThreadSubmissions.set(0L);
    this.batchChannelFlushes.set(0L);
  }
}
