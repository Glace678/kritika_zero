// 【模块职责】以 Netty EmbeddedChannel 与共享 EventLoop 回归校验 L095 慢消费者分级丢帧、分桶批刷与 0x5EEB 双向分页。
// 【上游入口与下游输出】直接调用 L095_SlowConsumerBatchGuard 与 WriteBatchScope，不依赖数据库或真实外网。
// 【线程模型与不变量】所有通道在 finally 块彻底释放，断言慢消费者 100% 丢弃可覆盖位置帧且 100% 保留关键帧。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增用例保持确定性且不引入固定睡眠等待，通过 main 入口一键执行。
package org.jfzr.loadlab;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.redteam.guards.L095_SlowConsumerBatchGuard;
import org.jfzr.redteam.guards.L095_SlowConsumerBatchGuard.BatchDispatchReport;
import org.jfzr.redteam.guards.L095_SlowConsumerBatchGuard.BidirectionalSyncPlan;
import org.jfzr.redteam.guards.L095_SlowConsumerBatchGuard.BidirectionalSyncResult;
import org.jfzr.redteam.guards.L095_SlowConsumerBatchGuard.DeliveryItem;
import org.jfzr.redteam.guards.L095_SlowConsumerBatchGuard.FramePriority;
import org.jfzr.redteam.guards.L095_SlowConsumerBatchGuard.StatsSnapshot;

/** Deterministic Netty tests for L095 slow-consumer graded drop & EventLoop-bucketed batching. */
public final class L095_SlowConsumerBatchGuardTest {
  private L095_SlowConsumerBatchGuardTest() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static final class FlushGate extends ChannelOutboundHandlerAdapter {
    private boolean blocked = true;
    private ChannelHandlerContext savedCtx;

    @Override
    public void flush(ChannelHandlerContext ctx) {
      this.savedCtx = ctx;
      if (!this.blocked) {
        ctx.flush();
      }
    }

    void unblockAndFlush() {
      this.blocked = false;
      if (this.savedCtx != null && this.savedCtx.channel().isActive()) {
        this.savedCtx.flush();
      }
    }
  }

  private static List<byte[]> drain(EmbeddedChannel channel) {
    List<byte[]> frames = new ArrayList<>();
    for (ByteBuf buf; (buf = channel.readOutbound()) != null; ) {
      byte[] data = new byte[buf.readableBytes()];
      try {
        buf.readBytes(data);
        frames.add(data);
      } finally {
        buf.release();
      }
    }
    return frames;
  }

  private static byte[] taggedFrame(int tag, int size) {
    byte[] payload = new byte[size];
    payload[0] = (byte) (tag >> 24);
    payload[1] = (byte) (tag >> 16);
    payload[2] = (byte) (tag >> 8);
    payload[3] = (byte) tag;
    return payload;
  }

  private static int readTag(byte[] frame) {
    return ((frame[0] & 0xFF) << 24)
        | ((frame[1] & 0xFF) << 16)
        | ((frame[2] & 0xFF) << 8)
        | (frame[3] & 0xFF);
  }

  private static EmbeddedChannel createUnwritableSlowChannel(FlushGate gate, int highWaterMark) {
    EmbeddedChannel channel = new EmbeddedChannel(gate);
    channel
        .config()
        .setWriteBufferWaterMark(new WriteBufferWaterMark(highWaterMark / 4, highWaterMark));
    // Fill outbound buffer above highWaterMark while flush is blocked so channel.isWritable()==false
    byte[] filler = new byte[highWaterMark + 4096];
    channel.write(io.netty.buffer.Unpooled.wrappedBuffer(filler));
    require(!channel.isWritable(), "slow channel must become unwritable after exceeding high watermark");
    require(channel.isActive(), "slow channel must remain active");
    return channel;
  }

  private static void testOpcodeClassification() {
    require(
        L095_SlowConsumerBatchGuard.classifyOpcode(3872) == FramePriority.DROPPABLE_POSITION,
        "3872 must be DROPPABLE_POSITION");
    require(
        L095_SlowConsumerBatchGuard.classifyOpcode(0xA8B2) == FramePriority.DROPPABLE_POSITION,
        "0xA8B2 must be DROPPABLE_POSITION");
    require(
        L095_SlowConsumerBatchGuard.classifyOpcode(0x66DC) == FramePriority.DROPPABLE_POSITION,
        "0x66DC must be DROPPABLE_POSITION");
    require(
        L095_SlowConsumerBatchGuard.classifyOpcode(0x1379) == FramePriority.DROPPABLE_POSITION,
        "0x1379 must be DROPPABLE_POSITION");
    require(
        L095_SlowConsumerBatchGuard.classifyOpcode(0xFE79) == FramePriority.NORMAL,
        "0xFE79 chat megaphone must be NORMAL");
    require(
        L095_SlowConsumerBatchGuard.classifyOpcode(0x4E4A) == FramePriority.NORMAL,
        "0x4E4A chat broadcast must be NORMAL");
    require(
        L095_SlowConsumerBatchGuard.classifyOpcode(0x2F5A) == FramePriority.CRITICAL,
        "0x2F5A other player detail must be CRITICAL");
    require(
        L095_SlowConsumerBatchGuard.classifyOpcode(0x5EEB) == FramePriority.CRITICAL,
        "0x5EEB create other player must be CRITICAL");
    require(
        L095_SlowConsumerBatchGuard.classifyOpcode(0x1234) == FramePriority.CRITICAL,
        "unknown opcode must default safely to CRITICAL");
  }

  private static void testSlowConsumerDropsPositionAndPreservesCritical() {
    var guard = new L095_SlowConsumerBatchGuard(true, 128L * 1024L, 384L * 1024L);
    var gate = new FlushGate();
    EmbeddedChannel slow = createUnwritableSlowChannel(gate, 128 * 1024);
    EmbeddedChannel healthy = new EmbeddedChannel();
    try {
      List<DeliveryItem> batch = new ArrayList<>();
      int positionCount = 200;
      int criticalCount = 15;
      for (int i = 0; i < positionCount; i++) {
        byte[] pos = taggedFrame(0x10000 + i, 128);
        batch.add(new DeliveryItem(slow, pos, FramePriority.DROPPABLE_POSITION));
        batch.add(new DeliveryItem(healthy, pos, FramePriority.DROPPABLE_POSITION));
      }
      for (int i = 0; i < criticalCount; i++) {
        byte[] crit = taggedFrame(0x20000 + i, 256);
        batch.add(new DeliveryItem(slow, crit, FramePriority.CRITICAL));
        batch.add(new DeliveryItem(healthy, crit, FramePriority.CRITICAL));
      }

      guard.dispatchBatch(batch);

      StatsSnapshot stats = guard.stats();
      require(
          stats.droppedPositionFrames() == positionCount,
          "slow consumer must drop 100% of DROPPABLE_POSITION frames, got "
              + stats.droppedPositionFrames());
      require(
          stats.criticalDeliveredFrames() == criticalCount * 2L,
          "100% of CRITICAL frames must be delivered to both channels, got "
              + stats.criticalDeliveredFrames());
      require(slow.isActive(), "slow consumer must survive without hitting 512 KiB kick limit");

      gate.unblockAndFlush();
      List<byte[]> slowOut = drain(slow);
      // 1 initial filler + 15 CRITICAL frames (0 position frames)
      require(
          slowOut.size() == 1 + criticalCount,
          "slow consumer should receive only filler + critical frames, got " + slowOut.size());
      for (int i = 0; i < criticalCount; i++) {
        require(
            readTag(slowOut.get(i + 1)) == 0x20000 + i,
            "CRITICAL frame order drifted at index " + i);
      }

      List<byte[]> healthyOut = drain(healthy);
      require(
          healthyOut.size() == positionCount + criticalCount,
          "healthy consumer must receive 100% of frames, got " + healthyOut.size());
      require(
          WriteBatchScope.counts(healthy).flushes() <= 8,
          "healthy consumer batching must avoid per-frame flush storm");
    } finally {
      slow.finishAndReleaseAll();
      healthy.finishAndReleaseAll();
    }
  }

  private static void testNormalPriorityWatermarks() {
    var guard = new L095_SlowConsumerBatchGuard(true, 128L * 1024L, 384L * 1024L);
    var gate = new FlushGate();
    EmbeddedChannel slow = createUnwritableSlowChannel(gate, 128 * 1024);
    try {
      // Unwritable at ~132 KiB (< 384 KiB): NORMAL allowed, DROPPABLE_POSITION dropped
      require(
          guard.shouldDeliver(slow, FramePriority.NORMAL, 200L * 1024L),
          "NORMAL chat frame must be allowed below elevated 384 KiB threshold");
      require(
          !guard.shouldDeliver(slow, FramePriority.DROPPABLE_POSITION, 200L * 1024L),
          "DROPPABLE_POSITION must be dropped when unwritable");
      // Unwritable at >= 384 KiB: NORMAL shed, CRITICAL still preserved
      require(
          !guard.shouldDeliver(slow, FramePriority.NORMAL, 384L * 1024L),
          "NORMAL must be shed when unwritable and pendingBytes >= 384 KiB");
      require(
          guard.shouldDeliver(slow, FramePriority.CRITICAL, 512L * 1024L),
          "CRITICAL must never be dropped even at 512 KiB");

      StatsSnapshot stats = guard.stats();
      require(stats.droppedNormalFrames() == 1, "expected 1 dropped NORMAL frame");
      require(stats.droppedPositionFrames() == 1, "expected 1 dropped POSITION frame");
      require(stats.criticalDeliveredFrames() == 1, "expected 1 CRITICAL delivered");
    } finally {
      slow.finishAndReleaseAll();
    }
  }

  private static void testEventLoopBucketBatch500Connections() throws Exception {
    int connectionCount = 500;
    int framesPerConnection = 4;
    var guard = new L095_SlowConsumerBatchGuard(true, 128L * 1024L, 384L * 1024L);
    EventLoopGroup sharedLoop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepted = new CopyOnWriteArrayList<Channel>();
    var acceptedLatch = new CountDownLatch(connectionCount);
    var clientChannels = new ArrayList<Channel>(connectionCount);
    var address = new LocalAddress("l095-batch-500-test");
    Channel serverChannel = null;
    try {
      serverChannel =
          new ServerBootstrap()
              .group(sharedLoop)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      accepted.add(ch);
                      acceptedLatch.countDown();
                    }
                  })
              .bind(address)
              .sync()
              .channel();

      Bootstrap clientBootstrap =
          new Bootstrap()
              .group(clientGroup)
              .channel(LocalChannel.class)
              .handler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      // No-op client pipeline for loopback sink
                    }
                  });
      for (int i = 0; i < connectionCount; i++) {
        clientChannels.add(clientBootstrap.connect(address).sync().channel());
      }
      require(acceptedLatch.await(10, TimeUnit.SECONDS), "500 local connections did not accept");
      require(accepted.size() == connectionCount, "expected 500 accepted server channels");

      List<DeliveryItem> items = new ArrayList<>(connectionCount * framesPerConnection);
      byte[] payload = taggedFrame(0x500, 64);
      for (int f = 0; f < framesPerConnection; f++) {
        for (Channel ch : accepted) {
          items.add(new DeliveryItem(ch, payload, FramePriority.DROPPABLE_POSITION));
        }
      }

      // Dispatch from off-loop main thread: all 500 channels share 1 EventLoop -> 1 submission
      BatchDispatchReport report = guard.dispatchBatch(items);
      require(
          report.eventLoopBuckets() == 1,
          "all 500 channels share 1 EventLoop, expected 1 bucket, got " + report.eventLoopBuckets());
      require(
          report.crossThreadSubmissions() == 1,
          "expected 1 cross-thread EventLoop submission (down from 500), got "
              + report.crossThreadSubmissions());
      require(
          report.queuedItems() == connectionCount * framesPerConnection,
          "expected all 2000 items queued");

      // Await EventLoop completion and verify 1 flush per channel for all 500 channels
      List<WriteBatchScope.Counts> counts =
          sharedLoop
              .next()
              .submit(
                  () -> {
                    List<WriteBatchScope.Counts> result = new ArrayList<>(accepted.size());
                    for (Channel ch : accepted) {
                      result.add(WriteBatchScope.counts(ch));
                    }
                    return result;
                  })
              .get(10, TimeUnit.SECONDS);

      long totalFrames = 0L;
      long totalFlushes = 0L;
      for (WriteBatchScope.Counts c : counts) {
        require(c.frames() == framesPerConnection, "expected 4 frames per channel, got " + c.frames());
        require(c.flushes() == 1, "expected exactly 1 flush per channel per batch, got " + c.flushes());
        totalFrames += c.frames();
        totalFlushes += c.flushes();
      }
      require(totalFrames == (long) connectionCount * framesPerConnection, "frame sum mismatch");
      require(totalFlushes == connectionCount, "flush sum should be 1 per channel");
      StatsSnapshot stats = guard.stats();
      require(stats.batchChannelFlushes() == connectionCount, "batchChannelFlushes mismatch");
      require(stats.crossThreadSubmissions() == 1, "stats crossThreadSubmissions mismatch");
      System.out.printf(
          "l095_500conn_batch=ok buckets=%d crossThreadSubmits=%d frames=%d flushes=%d%n",
          report.eventLoopBuckets(), report.crossThreadSubmissions(), totalFrames, totalFlushes);
    } finally {
      for (Channel ch : clientChannels) {
        ch.close().syncUninterruptibly();
      }
      if (serverChannel != null) {
        serverChannel.close().syncUninterruptibly();
      }
      clientGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
      sharedLoop.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testBidirectional0x5EEBPagedSync() {
    var guard = new L095_SlowConsumerBatchGuard(true, 128L * 1024L, 384L * 1024L);
    // 1. Pure pagination & self-exclusion check
    List<String> roster = new ArrayList<>();
    roster.add("newcomer");
    for (int i = 0; i < 50; i++) {
      roster.add("neighbor-" + i);
    }
    roster.add("neighbor-0"); // duplicate
    BidirectionalSyncPlan<String> plan =
        L095_SlowConsumerBatchGuard.planBidirectionalAppearanceSync("newcomer", roster, 16);
    require(plan.incomingPagesForNewcomer().size() == 4, "50 neighbors / 16 => 4 pages");
    require(plan.outgoingPagesToNeighbors().size() == 4, "50 neighbors / 16 => 4 outgoing pages");
    require(plan.incomingPagesForNewcomer().get(0).size() == 16, "page 0 must have 16 items");
    require(plan.incomingPagesForNewcomer().get(3).size() == 2, "last page must have 2 items");
    for (List<String> page : plan.incomingPagesForNewcomer()) {
      require(!page.contains("newcomer"), "newcomer must be excluded from neighbor pages");
    }

    // 2. End-to-end EmbeddedChannel bidirectional dispatch (including 1 slow consumer neighbor)
    EmbeddedChannel newcomer = new EmbeddedChannel();
    var slowGate = new FlushGate();
    EmbeddedChannel slowNeighbor = createUnwritableSlowChannel(slowGate, 128 * 1024);
    EmbeddedChannel fastNeighborA = new EmbeddedChannel();
    EmbeddedChannel fastNeighborB = new EmbeddedChannel();
    List<Channel> neighbors = Arrays.asList(newcomer, slowNeighbor, fastNeighborA, fastNeighborB);
    AtomicInteger newcomerEncodeCount = new AtomicInteger();
    try {
      BidirectionalSyncResult result =
          guard.dispatchBidirectionalSync(
              newcomer,
              neighbors,
              () -> {
                newcomerEncodeCount.incrementAndGet();
                return taggedFrame(0x5EEB0001, 96);
              },
              ch -> taggedFrame(0x5EEB1000 + System.identityHashCode(ch) % 1000, 96),
              2);

      require(newcomerEncodeCount.get() == 1, "newcomer 0x5EEB frame must be encoded only once");
      require(result.newcomerPages() == 2, "3 neighbors with pageSize=2 => 2 pages");
      require(result.neighborPages() == 2, "3 neighbors with pageSize=2 => 2 outgoing pages");
      require(result.framesToNewcomer() == 3, "newcomer must receive 3 neighbor 0x5EEB frames");
      require(result.framesToNeighbors() == 3, "all 3 neighbors must receive newcomer 0x5EEB");

      require(drain(newcomer).size() == 3, "newcomer channel must receive 3 frames");
      require(drain(fastNeighborA).size() == 1, "fastNeighborA must receive newcomer frame");
      require(drain(fastNeighborB).size() == 1, "fastNeighborB must receive newcomer frame");
      slowGate.unblockAndFlush();
      List<byte[]> slowFrames = drain(slowNeighbor);
      require(
          slowFrames.size() == 2 && readTag(slowFrames.get(1)) == 0x5EEB0001,
          "slow consumer neighbor must still receive CRITICAL 0x5EEB newcomer frame");
      require(guard.stats().droppedPositionFrames() == 0, "0x5EEB sync must have 0 drops");
    } finally {
      newcomer.finishAndReleaseAll();
      slowNeighbor.finishAndReleaseAll();
      fastNeighborA.finishAndReleaseAll();
      fastNeighborB.finishAndReleaseAll();
    }
  }

  public static void main(String[] args) throws Exception {
    testOpcodeClassification();
    testSlowConsumerDropsPositionAndPreservesCritical();
    testNormalPriorityWatermarks();
    testEventLoopBucketBatch500Connections();
    testBidirectional0x5EEBPagedSync();
    System.out.println("L095_SlowConsumerBatchGuardTest: ALL PASSED");
  }
}
