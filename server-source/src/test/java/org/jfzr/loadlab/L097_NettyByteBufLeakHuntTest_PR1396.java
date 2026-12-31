// 【模块职责】L097 出站批处理嵌套乱序关闭卡死复现与 L097_WriteBatchDepthGuard 自愈回归测试。
// 【上游入口与下游输出】独立 main 入口驱动 EmbeddedChannel 夹具，校验 WriteBatchScope 基线缺陷与防线自愈效果及 PARANOID 泄漏计数。
// 【线程模型与不变量】主测试在 EmbeddedChannel 所属事件循环内执行，跨线程用例在独立工作线程触发拒绝；所有 ByteBuf 必须完整释放。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先构建 server.jar，并以 -Dio.netty.leakDetection.level=paranoid 执行本类 main。
package org.jfzr.loadlab;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.util.ResourceLeakDetector;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.redteam.guards.L097_WriteBatchDepthGuard;
import org.slf4j.LoggerFactory;

/**
 * L097 回归验证：对比裸 WriteBatchScope 乱序关闭滞留现象与 L097_WriteBatchDepthGuard 自愈防线。
 */
public final class L097_NettyByteBufLeakHuntTest_PR1396 {
  private static final int PROBE_FRAME_COUNT = 10;
  // 每帧 134 字节载荷 + Netty ChannelOutboundBuffer 单条目 96 字节开销 = 230 字节，10 帧对应 2300 字节
  private static final int PROBE_FRAME_BYTES = 134;

  private L097_NettyByteBufLeakHuntTest_PR1396() {}

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static byte[] framePayload(int seq) {
    byte[] payload = new byte[PROBE_FRAME_BYTES];
    Arrays.fill(payload, (byte) (seq + 1));
    return payload;
  }

  private static long pendingOutboundBytes(Channel channel) {
    Channel.Unsafe unsafe = channel.unsafe();
    ChannelOutboundBuffer outbound = unsafe == null ? null : unsafe.outboundBuffer();
    return outbound == null ? 0L : outbound.totalPendingWriteBytes();
  }

  private static int drainAndRelease(EmbeddedChannel channel) {
    int count = 0;
    for (ByteBuf buf; (buf = channel.readOutbound()) != null; ) {
      try {
        require(buf.readableBytes() > 0, "冲刷出的 ByteBuf 不应为空");
        count++;
      } finally {
        boolean released = buf.release();
        require(released && buf.refCnt() == 0, "出站 ByteBuf 释放后 refCnt 必须归零");
      }
    }
    return count;
  }

  /** Probe 4 基线对照：裸 WriteBatchScope 乱序关闭后 depth 永久卡死在 1，10 帧全部滞留。 */
  private static void probe4BaselineRawWriteBatchScopeStuckDepth() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      WriteBatchScope outer = WriteBatchScope.open(channel);
      WriteBatchScope inner = WriteBatchScope.open(channel);
      boolean outOfOrderThrew = false;
      try {
        outer.close();
      } catch (IllegalStateException expected) {
        outOfOrderThrew = true;
      }
      inner.close();

      int flushedImmediately = 0;
      for (int i = 0; i < PROBE_FRAME_COUNT; i++) {
        WriteBatchScope.write(channel, framePayload(i));
        flushedImmediately += drainAndRelease(channel);
      }
      long trappedBytes = pendingOutboundBytes(channel);
      require(outOfOrderThrew, "基线 Probe 4 应抛出乱序关闭 IllegalStateException");
      require(flushedImmediately == 0, "基线 Probe 4 后续 10 帧应滞留未立即冲刷");
      require(
          trappedBytes >= (long) PROBE_FRAME_COUNT * PROBE_FRAME_BYTES,
          "基线 Probe 4 滞留字节数应不小于载荷总长，实际=" + trappedBytes);
      System.out.printf(
          "PROBE4_BASELINE outOfOrderThrew=%s writesSubmitted=%d flushedImmediately=%d trappedPendingOutboundBytes=%d%n",
          outOfOrderThrew, PROBE_FRAME_COUNT, flushedImmediately, trappedBytes);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** L097 防线验证：嵌套乱序关闭后 depth 自动归零，后续 10 帧 100% 立即冲刷且零滞留。 */
  private static void guardRecoversOutOfOrderCloseAndFlushesSubsequentWrites() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      L097_WriteBatchDepthGuard.GuardedScope outer = L097_WriteBatchDepthGuard.open(channel);
      L097_WriteBatchDepthGuard.GuardedScope inner = L097_WriteBatchDepthGuard.open(channel);
      L097_WriteBatchDepthGuard.write(channel, framePayload(0));

      boolean outOfOrderThrew = false;
      try {
        outer.close();
      } catch (IllegalStateException expected) {
        outOfOrderThrew = true;
      }
      require(outOfOrderThrew, "防线乱序关闭仍应向上报告 IllegalStateException");
      require(L097_WriteBatchDepthGuard.activeDepth(channel) == 0, "乱序关闭后通道深度必须归零");
      require(
          L097_WriteBatchDepthGuard.outOfOrderRecoveries(channel) == 1L,
          "乱序关闭自愈计数应递增为 1");
      require(drainAndRelease(channel) == 1, "乱序关闭前已写入的 1 帧应在自愈时立即冲刷");

      // inner 与 outer 重复调用 close() 必须保持幂等无异常
      inner.close();
      inner.close();
      outer.close();

      int flushedImmediately = 0;
      for (int i = 0; i < PROBE_FRAME_COUNT; i++) {
        L097_WriteBatchDepthGuard.write(channel, framePayload(i));
        flushedImmediately += drainAndRelease(channel);
      }
      long trappedBytes = pendingOutboundBytes(channel);
      require(
          flushedImmediately == PROBE_FRAME_COUNT,
          "防线保护后后续 10 帧必须 100% 立即冲刷，实际=" + flushedImmediately);
      require(trappedBytes == 0L, "防线保护后滞留字节必须归零，实际=" + trappedBytes);
      System.out.printf(
          "L097_GUARD_OUT_OF_ORDER outOfOrderThrew=%s writesSubmitted=%d flushedImmediately=%d trappedPendingOutboundBytes=%d%n",
          outOfOrderThrew, PROBE_FRAME_COUNT, flushedImmediately, trappedBytes);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** 3 层嵌套中间层乱序关闭：s2 先关回落至深度 1，外层 s1 正常关闭后深度归零。 */
  private static void guardThreeLevelMiddleOutOfOrderClose() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      try (var s1 = L097_WriteBatchDepthGuard.open(channel)) {
        var s2 = L097_WriteBatchDepthGuard.open(channel);
        var s3 = L097_WriteBatchDepthGuard.open(channel);
        L097_WriteBatchDepthGuard.write(channel, framePayload(1));
        boolean threw = false;
        try {
          s2.close();
        } catch (IllegalStateException expected) {
          threw = true;
        }
        require(threw, "3 层嵌套中间乱序关闭应抛出 IllegalStateException");
        require(L097_WriteBatchDepthGuard.activeDepth(channel) == 1, "中间乱序关闭后深度应安全回落至 1");
        s3.close();
      }
      require(L097_WriteBatchDepthGuard.activeDepth(channel) == 0, "外层关闭后深度必须归零");
      require(drainAndRelease(channel) == 1, "3 层嵌套中写入的 1 帧应已冲刷");

      int flushedImmediately = 0;
      for (int i = 0; i < PROBE_FRAME_COUNT; i++) {
        WriteBatchScope.write(channel, framePayload(i));
        flushedImmediately += drainAndRelease(channel);
      }
      require(flushedImmediately == PROBE_FRAME_COUNT, "3 层恢复后后续 10 帧必须立即冲刷");
      require(pendingOutboundBytes(channel) == 0L, "3 层恢复后滞留字节必须为 0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** runBatched 回调抛异常（含内部泄漏未关闭子作用域）时确定性归零并冲刷。 */
  private static void guardRunBatchedCallbackExceptionRecoversCleanly() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      boolean callbackThrew = false;
      try {
        L097_WriteBatchDepthGuard.runBatched(
            channel,
            () -> {
              L097_WriteBatchDepthGuard.write(channel, framePayload(0));
              // 故意在回调内打开子作用域且不关闭，随后抛出业务异常
              L097_WriteBatchDepthGuard.open(channel);
              L097_WriteBatchDepthGuard.write(channel, framePayload(1));
              throw new IllegalArgumentException("synthetic callback failure");
            });
      } catch (IllegalArgumentException expected) {
        callbackThrew = "synthetic callback failure".equals(expected.getMessage());
        require(expected.getSuppressed().length == 1, "泄漏子作用域自愈异常应作为 suppressed 保留");
      }
      require(callbackThrew, "runBatched 必须原样向上抛出回调异常");
      require(L097_WriteBatchDepthGuard.activeDepth(channel) == 0, "回调异常后通道深度必须归零");
      require(drainAndRelease(channel) == 2, "回调异常前写入的 2 帧必须已冲刷");

      int flushedImmediately = 0;
      for (int i = 0; i < PROBE_FRAME_COUNT; i++) {
        WriteBatchScope.write(channel, framePayload(i));
        flushedImmediately += drainAndRelease(channel);
      }
      require(flushedImmediately == PROBE_FRAME_COUNT, "回调异常恢复后后续 10 帧必须 100% 立即冲刷");
      require(pendingOutboundBytes(channel) == 0L, "回调异常恢复后滞留字节必须为 0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** 正常 LIFO 嵌套行为与 32 帧批量合并吞吐收益回归校验。 */
  private static void guardPreservesNormalLifoBatchingSemantics() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      L097_WriteBatchDepthGuard.runBatched(
          channel,
          () -> {
            L097_WriteBatchDepthGuard.runBatched(
                channel,
                () -> {
                  for (int i = 0; i < 31; i++) {
                    L097_WriteBatchDepthGuard.write(channel, new byte[8]);
                  }
                });
            require(
                WriteBatchScope.counts(channel).flushes() == 0,
                "内层正常关闭不应提前冲刷外层批次");
            L097_WriteBatchDepthGuard.write(channel, new byte[8]);
            require(
                WriteBatchScope.counts(channel).flushes() == 1,
                "达到 32 帧阈值时应触发批量合并冲刷");
            L097_WriteBatchDepthGuard.write(channel, new byte[8]);
          });
      require(
          WriteBatchScope.counts(channel).flushes() == 2 && drainAndRelease(channel) == 33,
          "外层关闭应冲刷剩余帧且总冲刷次数为 2");
      require(L097_WriteBatchDepthGuard.activeDepth(channel) == 0, "正常退出后深度应为 0");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** 批处理中途通道关闭（含低水位背压/对端断开）时跳过 flush 且不卡死深度。 */
  private static void guardSkipsFlushWhenChannelInactiveMidBatch() {
    EmbeddedChannel channel = new EmbeddedChannel();
    channel.config().setWriteBufferWaterMark(new WriteBufferWaterMark(64, 128));
    try {
      var outer = L097_WriteBatchDepthGuard.open(channel);
      var inner = L097_WriteBatchDepthGuard.open(channel);
      L097_WriteBatchDepthGuard.write(channel, framePayload(0));
      channel.close();
      require(!channel.isActive(), "通道关闭后应处于非活跃状态");

      boolean threw = false;
      try {
        outer.close();
      } catch (IllegalStateException expected) {
        threw = true;
      }
      require(threw, "非活跃通道乱序关闭仍应报告 IllegalStateException");
      inner.close();
      require(L097_WriteBatchDepthGuard.activeDepth(channel) == 0, "非活跃通道乱序关闭后深度应归零");
      require(pendingOutboundBytes(channel) == 0L, "非活跃通道关闭后待发字节应清零");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  /** 跨线程误调用校验：非 eventLoop 线程调用 open/runBatched/close 必须抛出 IllegalStateException。 */
  private static void guardRejectsCrossThreadInvocation() throws Exception {
    MultiThreadIoEventLoopGroup group =
        new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    LocalChannel channel = new LocalChannel();
    try {
      group.register(channel).syncUninterruptibly();
      AtomicReference<L097_WriteBatchDepthGuard.GuardedScope> ownerScope = new AtomicReference<>();
      channel
          .eventLoop()
          .submit(() -> ownerScope.set(L097_WriteBatchDepthGuard.open(channel)))
          .syncUninterruptibly();

      CountDownLatch latch = new CountDownLatch(1);
      AtomicReference<Throwable> openError = new AtomicReference<>();
      AtomicReference<Throwable> runError = new AtomicReference<>();
      AtomicReference<Throwable> closeError = new AtomicReference<>();
      Thread worker =
          new Thread(
              () -> {
                try {
                  L097_WriteBatchDepthGuard.open(channel);
                } catch (Throwable t) {
                  openError.set(t);
                }
                try {
                  L097_WriteBatchDepthGuard.runBatched(channel, () -> {});
                } catch (Throwable t) {
                  runError.set(t);
                }
                try {
                  ownerScope.get().close();
                } catch (Throwable t) {
                  closeError.set(t);
                } finally {
                  latch.countDown();
                }
              },
              "l097-cross-thread-check");
      worker.start();
      require(latch.await(5, TimeUnit.SECONDS), "跨线程校验工作线程超时");
      require(
          openError.get() instanceof IllegalStateException,
          "跨线程 open 必须抛出 IllegalStateException");
      require(
          runError.get() instanceof IllegalStateException,
          "跨线程 runBatched 必须抛出 IllegalStateException");
      require(
          closeError.get() instanceof IllegalStateException,
          "跨线程 close 必须抛出 IllegalStateException");

      channel.eventLoop().submit(() -> ownerScope.get().close()).syncUninterruptibly();
    } finally {
      channel.close().syncUninterruptibly();
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  /** 配合 PARANOID 泄漏检测器执行池化 ByteBuf 分配释放压测，确保零泄漏。 */
  private static void exercisePooledBuffersUnderParanoidDetector() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      for (int round = 0; round < 64; round++) {
        ByteBuf direct = PooledByteBufAllocator.DEFAULT.directBuffer(PROBE_FRAME_BYTES);
        try {
          direct.writeBytes(framePayload(round));
          byte[] snapshot = new byte[direct.readableBytes()];
          direct.readBytes(snapshot);
          L097_WriteBatchDepthGuard.runBatched(
              channel, () -> L097_WriteBatchDepthGuard.write(channel, snapshot));
        } finally {
          direct.release();
        }
        require(drainAndRelease(channel) == 1, "每轮池化缓冲写入应精确冲刷 1 帧");
      }
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static long countParanoidLeaks(ListAppender<ILoggingEvent> appender) {
    System.gc();
    ByteBuf probe = PooledByteBufAllocator.DEFAULT.directBuffer(16);
    probe.release();
    System.gc();
    long leakCount = 0L;
    for (ILoggingEvent event : appender.list) {
      String msg = event.getFormattedMessage();
      if (msg != null && msg.contains("LEAK:")) {
        leakCount++;
      }
    }
    return leakCount;
  }

  public static void main(String[] args) throws Exception {
    ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
    Logger leakLogger = (Logger) LoggerFactory.getLogger(ResourceLeakDetector.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    leakLogger.addAppender(appender);
    try {
      probe4BaselineRawWriteBatchScopeStuckDepth();
      guardRecoversOutOfOrderCloseAndFlushesSubsequentWrites();
      guardThreeLevelMiddleOutOfOrderClose();
      guardRunBatchedCallbackExceptionRecoversCleanly();
      guardPreservesNormalLifoBatchingSemantics();
      guardSkipsFlushWhenChannelInactiveMidBatch();
      guardRejectsCrossThreadInvocation();
      exercisePooledBuffersUnderParanoidDetector();

      long leakCount = countParanoidLeaks(appender);
      require(leakCount == 0L, "PARANOID 泄漏计数必须为 0，实际=" + leakCount);
      System.out.printf(
          "L097_NETTY_BYTEBUF_LEAK_HUNT_PASS paranoidLeakCount=%d%n", leakCount);
    } finally {
      leakLogger.detachAppender(appender);
      appender.stop();
    }
  }
}
