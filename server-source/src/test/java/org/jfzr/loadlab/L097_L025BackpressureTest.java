// 【模块职责】验证 L025SyncChaosTowerGuard 0x73D2 出站路径复用 L097_OutboundBackpressureGuard 的背压断连、线缆一致性与 PARANOID 零泄漏。
// 【上游入口与下游输出】独立压测入口直接驱动 L025SyncChaosTowerGuard 与 L097_OutboundBackpressureGuard，输出基线与防线对比指标。
// 【线程模型与不变量】所有通道写入均在对应 NIO EventLoop 串行执行；启用 PooledByteBufAllocator 与 PARANOID 检测且泄漏计数恒为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持零修改存量业务代码，改动后以 -Dio.netty.leakDetection.level=PARANOID 运行本类确认退出码 0。

package org.jfzr.loadlab;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PoolArenaMetric;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.IllegalReferenceCountException;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ResourceLeakDetector;
import io.netty.util.ResourceLeakDetectorFactory;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.jfzr.combat.ChaosTower;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.expansion.l025.L025SyncChaosTowerGuard;
import org.jfzr.expansion.l025.L025SyncChaosTowerGuard.EmitResult;
import org.jfzr.expansion.l025.L025SyncChaosTowerGuard.PlayerSnapshot;
import org.jfzr.expansion.l025.L025SyncChaosTowerGuard.SyncContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L097_OutboundBackpressureGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Exclusive NIO loopback backpressure & PARANOID leak regression suite for L025 0x73D2 sync frames
 * routed through {@link L097_OutboundBackpressureGuard#deliverSyncPacket(Session, Packet)}.
 */
public final class L097_L025BackpressureTest {
  private static final int SLOW_BURST_FRAMES = 6_000;
  private static final int STRESS_NORMAL_FRAMES = 10_000;
  private static final int STRESS_CANCEL_ROUNDS = 4;
  private static final int STRESS_CANCEL_FRAMES = 600;
  private static final long HARD_LIMIT_BYTES = 512L * 1024L;
  private static final long NETTY_ENTRY_OVERHEAD = 96L;
  private static final WriteBufferWaterMark WATERMARK = new WriteBufferWaterMark(32768, 131072);

  private static final AtomicLong LEAK_REPORTS = new AtomicLong();
  private static final AtomicLong ILLEGAL_REFCNT = new AtomicLong();

  static {
    ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
    ResourceLeakDetectorFactory.setResourceLeakDetectorFactory(
        new CountingLeakDetectorFactory(LEAK_REPORTS));
  }

  public static void main(String[] args) throws Exception {
    require(
        ResourceLeakDetector.getLevel() == ResourceLeakDetector.Level.PARANOID,
        "ResourceLeakDetector must be PARANOID");
    require(
        L097_OutboundBackpressureGuard.maxPendingWriteBytes() == HARD_LIMIT_BYTES,
        "Expected 512 KiB default maxPendingWriteBytes");

    WireParityReport parity = verifyWireParityWithGuard();
    SlowReport baseline = runSlowConsumerLoopback(false);
    SlowReport guarded = runSlowConsumerLoopback(true);
    StressReport stress = runParanoidTenThousandFrameStress();

    System.out.printf(
        "L097_L025_WIRE_PARITY frameBytes=%d bodyBytes=%d streamHash=0x%04X opcode=0x%04X parity=100%%%n",
        parity.frameBytes(), parity.bodyBytes(), parity.streamHash(), parity.opcode());
    System.out.printf(
        "L097_L025_BASELINE peakPending=%d channelStillActive=%s sentFrames=%d%n",
        baseline.peakPending(), baseline.channelStillActive(), baseline.acceptedFrames());
    System.out.printf(
        "L097_L025_GUARD peakPendingBeforeLastWrite=%d peakPending=%d channelStillActive=%s acceptedFrames=%d sboxCounter=%d expectedSbox=%d%n",
        guarded.peakPendingBeforeWrite(),
        guarded.peakPending(),
        guarded.channelStillActive(),
        guarded.acceptedFrames(),
        guarded.sboxCounter(),
        guarded.expectedSbox());
    System.out.printf(
        "L097_L025_STRESS totalFrames=%d normalFrames=%d cancelledFrames=%d paranoidLeaks=%d illegalRefCnt=%d activeDirectAllocsDelta=%d%n",
        stress.totalFrames(),
        stress.normalFrames(),
        stress.cancelledFrames(),
        stress.paranoidLeaks(),
        stress.illegalRefCnt(),
        stress.activeDirectAllocsDelta());
  }

  private static WireParityReport verifyWireParityWithGuard() throws Exception {
    SyncContext ctx = sampleContext("parity-run", 15, ChaosTower.SYNC_ENTER);
    Packet built = L025SyncChaosTowerGuard.buildPacket(ctx);
    int frameLen = FrameCodec.HEADER_LEN + built.body().length;
    byte[] baselineWire = emitViaOriginalL025(ctx, 29, frameLen);
    byte[] guardedWire = emitViaGuardedLoopback(ctx, 29, frameLen);

    require(Arrays.equals(baselineWire, guardedWire), "Encrypted wire bytes diverged from L025");
    int streamHash = FrameCodec.peekStreamHash(guardedWire);
    require(streamHash == FrameCodec.HASH_NETSTREAM, "Expected streamHash 0x55E0 (21984)");
    require(FrameCodec.peekTotalLength(guardedWire) == frameLen, "Frame length mismatch");

    byte[] decrypted = Arrays.copyOf(guardedWire, guardedWire.length);
    SboxCryptor clientDec = SboxCryptor.forClientUplink(29);
    clientDec.decodeInPlace(decrypted, FrameCodec.CRYPT_OFFSET, decrypted.length - FrameCodec.CRYPT_OFFSET);
    int opcode = FrameCodec.peekOpcode(decrypted);
    require(opcode == ChaosTower.OP_SYNC_CHAOS_TOWER, "Expected opcode 0x73D2");
    byte[] decodedBody = Arrays.copyOfRange(decrypted, FrameCodec.HEADER_LEN, decrypted.length);
    require(Arrays.equals(built.body(), decodedBody), "Decrypted 0x73D2 body mismatch");
    return new WireParityReport(frameLen, built.body().length, streamHash, opcode);
  }

  private static byte[] emitViaOriginalL025(SyncContext ctx, int key, int expectedLen) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("l025-orig", channel, Stage.GAME);
      session.enableCrypt(key, key);
      EmitResult res = new L025SyncChaosTowerGuard().emitIfAllowed(session, ctx);
      require(res.emitted(), "Original L025 emitIfAllowed did not emit");
      channel.runPendingTasks();
      ByteBuf out = channel.readOutbound();
      require(out != null && out.readableBytes() == expectedLen, "Original L025 outbound mismatch");
      byte[] wire = new byte[out.readableBytes()];
      out.readBytes(wire);
      out.release();
      return wire;
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static byte[] emitViaGuardedLoopback(SyncContext ctx, int key, int expectedLen)
      throws Exception {
    LoopbackPair pair = openLoopback(true);
    ByteBuf received = PooledByteBufAllocator.DEFAULT.directBuffer(expectedLen);
    try {
      CountDownLatch gotFrame = new CountDownLatch(1);
      attachReader(pair.client(), received, new AtomicLong(), expectedLen, gotFrame);
      Session session = new Session("l025-guard-parity", pair.serverSide(), Stage.GAME);
      session.enableCrypt(key, key);
      CountDownLatch sent = new CountDownLatch(1);
      pair.serverSide().eventLoop().execute(() -> {
        EmitResult res = new L025SyncChaosTowerGuard().emitIfAllowed(
            ctx, p -> L097_OutboundBackpressureGuard.deliverSyncPacket(session, p));
        require(res.emitted(), "Guarded L025 emitIfAllowed did not emit");
        sent.countDown();
      });
      require(sent.await(5, TimeUnit.SECONDS), "Guarded parity send timed out");
      require(gotFrame.await(5, TimeUnit.SECONDS), "Guarded parity receive timed out");
      byte[] wire = new byte[expectedLen];
      received.readBytes(wire);
      return wire;
    } finally {
      received.release();
      pair.close();
    }
  }

  private static SlowReport runSlowConsumerLoopback(boolean useGuard) throws Exception {
    triggerGcAndLeakScan();
    long activeBefore = activeDirectAllocations();
    long leaksBefore = LEAK_REPORTS.get();
    LoopbackPair pair = openLoopback(false);
    try {
      Session session = new Session(useGuard ? "l025-guard" : "l025-base", pair.serverSide(), Stage.GAME);
      int initKey = 37;
      session.enableCrypt(initKey, initKey);
      SlowReport report = executeSlowBurst(pair.serverSide(), session, useGuard, initKey);
      verifySlowBurstAssertions(pair.serverSide(), useGuard, report);
      pair.close();
      triggerGcAndLeakScan();
      if (useGuard) {
        long delta = activeDirectAllocations() - activeBefore;
        require(LEAK_REPORTS.get() == leaksBefore, "PARANOID leak in slow-consumer guard");
        require(delta <= 0, "Slow-consumer guard activeDirectAllocsDelta > 0: " + delta);
      }
      return new SlowReport(
          report.peakPendingBeforeWrite(),
          report.peakPending(),
          useGuard ? pair.serverSide().isActive() : report.channelStillActive(),
          report.acceptedFrames(),
          report.sboxCounter(),
          report.expectedSbox());
    } finally {
      pair.close();
    }
  }

  private static SlowReport executeSlowBurst(
      Channel srvCh, Session session, boolean useGuard, int initKey) throws InterruptedException {
    AtomicLong peakBeforeWrite = new AtomicLong();
    AtomicLong peakPending = new AtomicLong();
    AtomicInteger accepted = new AtomicInteger();
    AtomicInteger encBytes = new AtomicInteger();
    AtomicBoolean activeAfter = new AtomicBoolean(true);
    AtomicInteger sboxAfter = new AtomicInteger();
    CountDownLatch done = new CountDownLatch(1);
    L025SyncChaosTowerGuard guard = new L025SyncChaosTowerGuard();

    srvCh.eventLoop().execute(() -> {
      for (int i = 1; i <= SLOW_BURST_FRAMES; i++) {
        String runId = "slow-run-" + i;
        SyncContext ctx = sampleContext(runId, (i % 20) + 1, ChaosTower.SYNC_ENTER);
        long pendingBefore = L097_OutboundBackpressureGuard.pendingOutboundBytes(srvCh);
        long sentBefore = session.sentBytes();
        emitSync(guard, session, ctx, useGuard);
        guard.clearRun(runId);
        long sentDelta = session.sentBytes() - sentBefore;
        if (sentDelta > 0) {
          peakBeforeWrite.accumulateAndGet(pendingBefore, Math::max);
          accepted.incrementAndGet();
          encBytes.addAndGet((int) (sentDelta - FrameCodec.CRYPT_OFFSET));
        }
        long pendingAfter = L097_OutboundBackpressureGuard.pendingOutboundBytes(srvCh);
        peakPending.accumulateAndGet(pendingAfter, Math::max);
      }
      activeAfter.set(srvCh.isActive());
      sboxAfter.set(((SboxCryptor) session.enc()).counter());
      done.countDown();
    });

    require(done.await(15, TimeUnit.SECONDS), "Slow consumer burst timed out");
    return new SlowReport(
        peakBeforeWrite.get(),
        peakPending.get(),
        activeAfter.get(),
        accepted.get(),
        sboxAfter.get(),
        initKey + encBytes.get());
  }

  private static void emitSync(
      L025SyncChaosTowerGuard guard, Session session, SyncContext ctx, boolean useGuard) {
    if (useGuard) {
      guard.emitIfAllowed(ctx, p -> L097_OutboundBackpressureGuard.deliverSyncPacket(session, p));
      return;
    }
    guard.emitIfAllowed(session, ctx);
  }

  private static void verifySlowBurstAssertions(Channel srvCh, boolean useGuard, SlowReport r)
      throws InterruptedException {
    if (!useGuard) {
      require(r.peakPending() > HARD_LIMIT_BYTES, "Baseline must exceed 512 KiB: " + r.peakPending());
      require(r.channelStillActive(), "Baseline bypass unexpectedly closed channel");
      return;
    }
    srvCh.closeFuture().await(5, TimeUnit.SECONDS);
    require(!srvCh.isActive(), "Guard must close slow-consumer channel at 512 KiB");
    require(
        r.peakPendingBeforeWrite() <= HARD_LIMIT_BYTES,
        "Guard accepted write above 512 KiB: " + r.peakPendingBeforeWrite());
    require(
        r.peakPending() <= HARD_LIMIT_BYTES + NETTY_ENTRY_OVERHEAD,
        "Guard peakPending exceeded 512 KiB + 96B Netty entry overhead: " + r.peakPending());
    require(r.acceptedFrames() < SLOW_BURST_FRAMES, "Guard did not stop slow-consumer writes");
    require(
        r.sboxCounter() == r.expectedSbox(),
        "S-box advanced on rejected frames: actual=" + r.sboxCounter() + " expected=" + r.expectedSbox());
  }

  private static StressReport runParanoidTenThousandFrameStress() throws Exception {
    triggerGcAndLeakScan();
    long activeBefore = activeDirectAllocations();
    long leaksBefore = LEAK_REPORTS.get();
    long refErrorsBefore = ILLEGAL_REFCNT.get();

    sendNormalStressFrames(STRESS_NORMAL_FRAMES);
    int cancelledFrames = sendAndCancelSlowStressFrames();

    triggerGcAndLeakScan();
    long activeDelta = activeDirectAllocations() - activeBefore;
    long leaks = LEAK_REPORTS.get() - leaksBefore;
    long refErrors = ILLEGAL_REFCNT.get() - refErrorsBefore;
    require(leaks == 0, "PARANOID leaks detected: " + leaks);
    require(refErrors == 0, "IllegalReferenceCountException detected: " + refErrors);
    require(activeDelta <= 0, "activeDirectAllocsDelta must be <= 0, actual=" + activeDelta);
    return new StressReport(
        STRESS_NORMAL_FRAMES + cancelledFrames,
        STRESS_NORMAL_FRAMES,
        cancelledFrames,
        leaks,
        refErrors,
        activeDelta);
  }

  private static void sendNormalStressFrames(int frameCount) throws Exception {
    Packet sample = L025SyncChaosTowerGuard.buildPacket(sampleContext("ref", 10, ChaosTower.SYNC_BUFF));
    long expectedBytes = (long) frameCount * (FrameCodec.HEADER_LEN + sample.body().length);
    LoopbackPair pair = openLoopback(true);
    try {
      AtomicLong receivedBytes = new AtomicLong();
      CountDownLatch allReceived = new CountDownLatch(1);
      attachReader(pair.client(), null, receivedBytes, expectedBytes, allReceived);
      Session session = new Session("l025-stress-10k", pair.serverSide(), Stage.GAME);
      session.enableCrypt(61, 61);
      sendNormalBatches(pair.serverSide(), session, new L025SyncChaosTowerGuard(), frameCount);
      require(
          allReceived.await(15, TimeUnit.SECONDS),
          "10k stress received only " + receivedBytes.get() + "/" + expectedBytes);
      require(receivedBytes.get() == expectedBytes, "10k stress byte count mismatch");
    } finally {
      pair.close();
    }
  }

  private static void sendNormalBatches(
      Channel srvCh, Session session, L025SyncChaosTowerGuard guard, int frameCount)
      throws InterruptedException {
    int batchSize = 250;
    for (int offset = 0; offset < frameCount; offset += batchSize) {
      int start = offset;
      int count = Math.min(batchSize, frameCount - offset);
      CountDownLatch batchDone = new CountDownLatch(1);
      srvCh.eventLoop().execute(() -> {
        try {
          for (int j = 0; j < count; j++) {
            String runId = "stress-" + (start + j);
            SyncContext ctx = sampleContext(runId, ((start + j) % 20) + 1, ChaosTower.SYNC_BUFF);
            emitSync(guard, session, ctx, true);
            guard.clearRun(runId);
          }
        } catch (IllegalReferenceCountException e) {
          ILLEGAL_REFCNT.incrementAndGet();
          throw e;
        } finally {
          batchDone.countDown();
        }
      });
      require(batchDone.await(5, TimeUnit.SECONDS), "10k stress batch timed out");
    }
  }

  private static int sendAndCancelSlowStressFrames() throws Exception {
    int totalAttempted = 0;
    for (int round = 0; round < STRESS_CANCEL_ROUNDS; round++) {
      LoopbackPair pair = openLoopback(false);
      try {
        Session session = new Session("l025-cancel-" + round, pair.serverSide(), Stage.GAME);
        session.enableCrypt(71 + round, 71 + round);
        L025SyncChaosTowerGuard guard = new L025SyncChaosTowerGuard();
        int r = round;
        CountDownLatch done = new CountDownLatch(1);
        pair.serverSide().eventLoop().execute(() -> {
          runCancelRound(pair.serverSide(), session, guard, r);
          done.countDown();
        });
        require(done.await(5, TimeUnit.SECONDS), "Cancel round timed out");
        totalAttempted += STRESS_CANCEL_FRAMES;
      } finally {
        pair.close();
      }
    }
    return totalAttempted;
  }

  private static void runCancelRound(
      Channel srvCh, Session session, L025SyncChaosTowerGuard guard, int round) {
    try {
      for (int i = 0; i < STRESS_CANCEL_FRAMES; i++) {
        String runId = "cancel-" + round + "-" + i;
        emitSync(guard, session, sampleContext(runId, (i % 20) + 1, ChaosTower.SYNC_CLEAR), true);
        guard.clearRun(runId);
        if (i == STRESS_CANCEL_FRAMES / 2) {
          srvCh.close();
        }
      }
    } catch (IllegalReferenceCountException e) {
      ILLEGAL_REFCNT.incrementAndGet();
      throw e;
    }
  }

  private static SyncContext sampleContext(String runId, int floor, int changeType) {
    return new SyncContext(
        runId, changeType, 12, 3, 2, floor, 180L, 12000, 4, 1_700_000_000_000L,
        List.of(new PlayerSnapshot(1001L, 7, "l097_tester", true)));
  }

  private static void attachReader(
      Channel client, ByteBuf sink, AtomicLong counter, long expected, CountDownLatch done) {
    client.pipeline().addLast(new ChannelInboundHandlerAdapter() {
      @Override
      public void channelRead(ChannelHandlerContext ctx, Object msg) {
        ByteBuf buf = (ByteBuf) msg;
        try {
          int readable = buf.readableBytes();
          if (sink != null) {
            sink.writeBytes(buf);
          }
          if (counter.addAndGet(readable) >= expected) {
            done.countDown();
          }
        } catch (IllegalReferenceCountException e) {
          ILLEGAL_REFCNT.incrementAndGet();
          throw e;
        } finally {
          ReferenceCountUtil.release(buf);
        }
      }
    });
  }

  private static LoopbackPair openLoopback(boolean clientAutoRead) throws InterruptedException {
    EventLoopGroup boss = new NioEventLoopGroup(1);
    EventLoopGroup worker = new NioEventLoopGroup(1);
    EventLoopGroup clientGroup = new NioEventLoopGroup(1);
    AtomicReference<Channel> serverSide = new AtomicReference<>();
    CountDownLatch accepted = new CountDownLatch(1);
    Channel serverBind = bindServer(boss, worker, ch -> {
      serverSide.set(ch);
      accepted.countDown();
    });
    int port = ((InetSocketAddress) serverBind.localAddress()).getPort();
    Channel client = connectClient(clientGroup, port, clientAutoRead);
    require(accepted.await(5, TimeUnit.SECONDS), "Loopback accept timed out");
    return new LoopbackPair(boss, worker, clientGroup, serverBind, serverSide.get(), client);
  }

  private static Channel bindServer(
      EventLoopGroup boss, EventLoopGroup worker, Consumer<Channel> onAccept) {
    return new ServerBootstrap()
        .group(boss, worker)
        .channel(NioServerSocketChannel.class)
        .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
        .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
        .childOption(ChannelOption.TCP_NODELAY, true)
        .childOption(ChannelOption.SO_SNDBUF, 32 * 1024)
        .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WATERMARK)
        .childHandler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {
            onAccept.accept(ch);
          }
        })
        .bind("127.0.0.1", 0)
        .syncUninterruptibly()
        .channel();
  }

  private static Channel connectClient(EventLoopGroup group, int port, boolean autoRead) {
    return new Bootstrap()
        .group(group)
        .channel(NioSocketChannel.class)
        .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
        .option(ChannelOption.TCP_NODELAY, true)
        .option(ChannelOption.SO_RCVBUF, 16 * 1024)
        .option(ChannelOption.AUTO_READ, autoRead)
        .handler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {}
        })
        .connect("127.0.0.1", port)
        .syncUninterruptibly()
        .channel();
  }

  private static long activeDirectAllocations() {
    long total = 0L;
    for (PoolArenaMetric arena : PooledByteBufAllocator.DEFAULT.metric().directArenas()) {
      total += arena.numActiveAllocations();
    }
    return total;
  }

  private static void triggerGcAndLeakScan() throws InterruptedException {
    for (int i = 0; i < 3; i++) {
      System.gc();
      Thread.sleep(50L);
    }
    ByteBuf probe = PooledByteBufAllocator.DEFAULT.directBuffer(64);
    probe.release();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static final class LoopbackPair {
    private final EventLoopGroup boss, worker, clientGroup;
    private final Channel serverBind, serverSide, client;
    private boolean closed;

    private LoopbackPair(
        EventLoopGroup boss, EventLoopGroup worker, EventLoopGroup clientGroup,
        Channel serverBind, Channel serverSide, Channel client) {
      this.boss = boss;
      this.worker = worker;
      this.clientGroup = clientGroup;
      this.serverBind = serverBind;
      this.serverSide = serverSide;
      this.client = client;
    }

    private Channel serverSide() { return serverSide; }
    private Channel client() { return client; }

    private void close() {
      if (closed) {
        return;
      }
      closed = true;
      client.close().syncUninterruptibly();
      serverSide.close().syncUninterruptibly();
      serverBind.close().syncUninterruptibly();
      clientGroup.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      worker.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private record WireParityReport(int frameBytes, int bodyBytes, int streamHash, int opcode) {}
  private record SlowReport(
      long peakPendingBeforeWrite, long peakPending, boolean channelStillActive,
      int acceptedFrames, int sboxCounter, int expectedSbox) {}
  private record StressReport(
      int totalFrames, int normalFrames, int cancelledFrames,
      long paranoidLeaks, long illegalRefCnt, long activeDirectAllocsDelta) {}

  private static final class CountingLeakDetectorFactory extends ResourceLeakDetectorFactory {
    private final AtomicLong counter;
    private CountingLeakDetectorFactory(AtomicLong counter) { this.counter = counter; }

    @Override
    @SuppressWarnings("deprecation")
    public <T> ResourceLeakDetector<T> newResourceLeakDetector(
        Class<T> resource, int samplingInterval, long maxActive) {
      return new CountingLeakDetector<>(resource, samplingInterval, counter);
    }

    @Override
    public <T> ResourceLeakDetector<T> newResourceLeakDetector(
        Class<T> resource, int samplingInterval) {
      return new CountingLeakDetector<>(resource, samplingInterval, counter);
    }
  }

  private static final class CountingLeakDetector<T> extends ResourceLeakDetector<T> {
    private final AtomicLong counter;
    private CountingLeakDetector(Class<T> resource, int samplingInterval, AtomicLong counter) {
      super(resource, samplingInterval);
      this.counter = counter;
    }

    @Override
    protected void reportTracedLeak(String resourceType, String records) {
      counter.incrementAndGet();
      super.reportTracedLeak(resourceType, records);
    }

    @Override
    protected void reportUntracedLeak(String resourceType) {
      counter.incrementAndGet();
      super.reportUntracedLeak(resourceType);
    }
  }
}
