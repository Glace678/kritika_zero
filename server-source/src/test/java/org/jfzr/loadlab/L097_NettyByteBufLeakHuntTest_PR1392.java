package org.jfzr.loadlab;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PoolArenaMetric;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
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
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.ChaosTower;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L097_OutboundBackpressureGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Real NIO loopback slow-consumer probe and PARANOID ByteBuf leak hunt for
 * {@link L097_OutboundBackpressureGuard}.
 */
public final class L097_NettyByteBufLeakHuntTest_PR1392 {
  private static final int SLOW_FRAME_COUNT = 64;
  private static final int SLOW_BODY_BYTES = 32 * 1024 - FrameCodec.HEADER_LEN;
  private static final int LEAK_REGRESSION_FRAMES = 50_000;
  private static final long HARD_LIMIT_BYTES = 512L * 1024L;
  private static final WriteBufferWaterMark SERVER_WATERMARK =
      new WriteBufferWaterMark(32 * 1024, 128 * 1024);

  private static final AtomicLong LEAK_REPORTS = new AtomicLong();
  private static final AtomicLong ILLEGAL_REF_COUNT_ERRORS = new AtomicLong();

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

    normalEncryptedSyncFrameRoundTrip();
    SlowConsumerReport baseline = runSlowConsumerLoopback(false);
    SlowConsumerReport guardSync = runSlowConsumerLoopback(true);
    SlowConsumerReport guardEncrypted = runSlowConsumerEncryptedFrameApi();
    writeFailureClosesChannelWithoutSboxDrift();
    paranoidFiftyThousandFrameLeakRegression();

    System.out.printf(
        "L097_PROBE3_BASELINE peakPending=%d channelStillActive=%s sentFrames=%d%n",
        baseline.peakPendingBytes(), baseline.channelStillActive(), baseline.acceptedFrames());
    System.out.printf(
        "L097_PROBE3_GUARD_SYNC peakPending=%d channelStillActive=%s acceptedFrames=%d sboxCounter=%d%n",
        guardSync.peakPendingBytes(),
        guardSync.channelStillActive(),
        guardSync.acceptedFrames(),
        guardSync.sboxCounter());
    System.out.printf(
        "L097_PROBE3_GUARD_ENC peakPending=%d channelStillActive=%s acceptedFrames=%d%n",
        guardEncrypted.peakPendingBytes(),
        guardEncrypted.channelStillActive(),
        guardEncrypted.acceptedFrames());
    System.out.printf(
        "L097_ALL_PASS leakReports=%d illegalRefCount=%d%n",
        LEAK_REPORTS.get(), ILLEGAL_REF_COUNT_ERRORS.get());
  }

  private static void normalEncryptedSyncFrameRoundTrip() throws Exception {
    int frameCount = 16;
    int bodyLen = 128;
    int frameLen = FrameCodec.HEADER_LEN + bodyLen;
    int totalExpectedBytes = frameCount * frameLen;

    EventLoopGroup boss = new NioEventLoopGroup(1);
    EventLoopGroup worker = new NioEventLoopGroup(1);
    EventLoopGroup clientGroup = new NioEventLoopGroup(1);
    try {
      AtomicReference<Channel> serverSide = new AtomicReference<>();
      CountDownLatch accepted = new CountDownLatch(1);
      ByteBuf received = PooledByteBufAllocator.DEFAULT.directBuffer(totalExpectedBytes);
      CountDownLatch allReceived = new CountDownLatch(1);

      Channel serverBind =
          bindLoopbackServer(
              boss,
              worker,
              ch -> {
                serverSide.set(ch);
                accepted.countDown();
              });
      int port = ((InetSocketAddress) serverBind.localAddress()).getPort();
      Channel client =
          connectLoopbackClient(
              clientGroup,
              port,
              true,
              ch ->
                  ch.pipeline()
                      .addLast(
                          new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                              ByteBuf buf = (ByteBuf) msg;
                              try {
                                received.writeBytes(buf);
                                if (received.readableBytes() >= totalExpectedBytes) {
                                  allReceived.countDown();
                                }
                              } finally {
                                ReferenceCountUtil.release(buf);
                              }
                            }
                          }));

      require(accepted.await(5, TimeUnit.SECONDS), "server accept timed out");
      Channel srvCh = serverSide.get();
      Session session = new Session("l097-normal", srvCh, Stage.GAME);
      session.enableCrypt(17, 17);
      SboxCryptor clientDec = SboxCryptor.forClientUplink(17);

      byte[][] expectedFrames = new byte[frameCount][];
      CountDownLatch sentLatch = new CountDownLatch(1);
      srvCh
          .eventLoop()
          .execute(
              () -> {
                for (int i = 0; i < frameCount; i++) {
                  byte[] body = new byte[bodyLen];
                  Arrays.fill(body, (byte) (0x20 + i));
                  Packet packet = new Packet(ChaosTower.OP_SYNC_CHAOS_TOWER, body);
                  expectedFrames[i] =
                      FrameCodec.packetBuffer(
                          FrameCodec.HASH_NETSTREAM, ChaosTower.OP_SYNC_CHAOS_TOWER, body);
                  boolean ok = L097_OutboundBackpressureGuard.writeSyncFrame(session, packet);
                  require(ok, "normal writeSyncFrame failed at index " + i);
                }
                sentLatch.countDown();
              });

      require(sentLatch.await(5, TimeUnit.SECONDS), "send latch timed out");
      require(allReceived.await(5, TimeUnit.SECONDS), "client did not receive all frames");

      for (int i = 0; i < frameCount; i++) {
        byte[] wire = new byte[frameLen];
        received.readBytes(wire);
        require(
            FrameCodec.peekStreamHash(wire) == FrameCodec.HASH_NETSTREAM,
            "header hash 21984 mismatch");
        clientDec.decodeInPlace(wire, FrameCodec.CRYPT_OFFSET, wire.length - FrameCodec.CRYPT_OFFSET);
        require(Arrays.equals(wire, expectedFrames[i]), "decrypted frame mismatch at " + i);
      }
      require(
          ((SboxCryptor) session.enc()).counter() == clientDec.counter(),
          "S-box counter mismatch after normal round-trip");

      received.release();
      client.close().syncUninterruptibly();
      srvCh.close().syncUninterruptibly();
      serverBind.close().syncUninterruptibly();
    } finally {
      shutdownGroups(clientGroup, worker, boss);
    }
  }

  private static SlowConsumerReport runSlowConsumerLoopback(boolean useGuard) throws Exception {
    long activeBefore = activeDirectAllocations();
    long leaksBefore = LEAK_REPORTS.get();
    EventLoopGroup boss = new NioEventLoopGroup(1);
    EventLoopGroup worker = new NioEventLoopGroup(1);
    EventLoopGroup clientGroup = new NioEventLoopGroup(1);
    try {
      AtomicReference<Channel> serverSide = new AtomicReference<>();
      CountDownLatch accepted = new CountDownLatch(1);
      Channel serverBind =
          bindLoopbackServer(
              boss,
              worker,
              ch -> {
                serverSide.set(ch);
                accepted.countDown();
              });
      int port = ((InetSocketAddress) serverBind.localAddress()).getPort();
      Channel client = connectLoopbackClient(clientGroup, port, false, ch -> {});

      require(accepted.await(5, TimeUnit.SECONDS), "slow consumer accept timed out");
      Channel srvCh = serverSide.get();
      Session session = new Session(useGuard ? "l097-guard" : "l097-base", srvCh, Stage.GAME);
      session.enableCrypt(33, 33);

      AtomicLong peakPending = new AtomicLong();
      AtomicInteger acceptedFrames = new AtomicInteger();
      AtomicBoolean activeAfterBurst = new AtomicBoolean(true);
      AtomicInteger sboxCounterAfterBurst = new AtomicInteger();
      CountDownLatch done = new CountDownLatch(1);

      byte[] body = new byte[SLOW_BODY_BYTES];
      Arrays.fill(body, (byte) 0x5A);
      Packet packet = new Packet(ChaosTower.OP_SYNC_CHAOS_TOWER, body);

      srvCh
          .eventLoop()
          .execute(
              () -> {
                for (int i = 0; i < SLOW_FRAME_COUNT; i++) {
                  if (useGuard) {
                    if (L097_OutboundBackpressureGuard.writeSyncFrame(session, packet)) {
                      acceptedFrames.incrementAndGet();
                    }
                  } else {
                    byte[] frame =
                        FrameCodec.packetBuffer(
                            FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
                    session
                        .enc()
                        .encodeInPlace(
                            frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
                    srvCh.writeAndFlush(Unpooled.wrappedBuffer(frame));
                    acceptedFrames.incrementAndGet();
                  }
                  long pending = L097_OutboundBackpressureGuard.pendingOutboundBytes(srvCh);
                  peakPending.accumulateAndGet(pending, Math::max);
                }
                activeAfterBurst.set(srvCh.isActive());
                sboxCounterAfterBurst.set(((SboxCryptor) session.enc()).counter());
                done.countDown();
              });

      require(done.await(5, TimeUnit.SECONDS), "slow consumer burst timed out");
      if (useGuard) {
        srvCh.closeFuture().await(5, TimeUnit.SECONDS);
        require(!srvCh.isActive(), "guard must close slow-consumer channel at 512 KiB");
        require(
            peakPending.get() <= HARD_LIMIT_BYTES,
            "guard peakPending exceeded 512 KiB: " + peakPending.get());
        int expectedCounter =
            33 + acceptedFrames.get() * (FrameCodec.HEADER_LEN + SLOW_BODY_BYTES - FrameCodec.CRYPT_OFFSET);
        require(
            sboxCounterAfterBurst.get() == expectedCounter,
            "S-box counter advanced on rejected frames: actual="
                + sboxCounterAfterBurst.get()
                + " expected="
                + expectedCounter);
      } else {
        require(
            peakPending.get() > HARD_LIMIT_BYTES,
            "baseline probe should exceed 512 KiB, actual=" + peakPending.get());
        require(activeAfterBurst.get(), "baseline direct write unexpectedly closed channel");
      }

      client.close().syncUninterruptibly();
      srvCh.close().syncUninterruptibly();
      serverBind.close().syncUninterruptibly();
      SlowConsumerReport report =
          new SlowConsumerReport(
              peakPending.get(),
              useGuard ? srvCh.isActive() : activeAfterBurst.get(),
              acceptedFrames.get(),
              sboxCounterAfterBurst.get());
      shutdownGroups(clientGroup, worker, boss);
      clientGroup = null;
      worker = null;
      boss = null;

      triggerGcAndLeakScan();
      long activeAfter = activeDirectAllocations();
      long delta = activeAfter - activeBefore;
      if (useGuard) {
        require(
            LEAK_REPORTS.get() == leaksBefore,
            "PARANOID leak detected in slow-consumer guard test");
        require(
            delta <= 0,
            "active direct allocations net delta must be <= 0, actual=" + delta);
      }
      return report;
    } finally {
      shutdownGroups(clientGroup, worker, boss);
    }
  }

  private static SlowConsumerReport runSlowConsumerEncryptedFrameApi() throws Exception {
    long activeBefore = activeDirectAllocations();
    long leaksBefore = LEAK_REPORTS.get();
    EventLoopGroup boss = new NioEventLoopGroup(1);
    EventLoopGroup worker = new NioEventLoopGroup(1);
    EventLoopGroup clientGroup = new NioEventLoopGroup(1);
    try {
      AtomicReference<Channel> serverSide = new AtomicReference<>();
      CountDownLatch accepted = new CountDownLatch(1);
      Channel serverBind =
          bindLoopbackServer(
              boss,
              worker,
              ch -> {
                serverSide.set(ch);
                accepted.countDown();
              });
      int port = ((InetSocketAddress) serverBind.localAddress()).getPort();
      Channel client = connectLoopbackClient(clientGroup, port, false, ch -> {});

      require(accepted.await(5, TimeUnit.SECONDS), "slow consumer enc-api accept timed out");
      Channel srvCh = serverSide.get();
      Session session = new Session("l097-guard-enc", srvCh, Stage.GAME);
      session.enableCrypt(41, 41);

      AtomicLong peakPending = new AtomicLong();
      AtomicInteger acceptedFrames = new AtomicInteger();
      CountDownLatch done = new CountDownLatch(1);
      byte[] body = new byte[SLOW_BODY_BYTES];
      Arrays.fill(body, (byte) 0x3C);

      srvCh
          .eventLoop()
          .execute(
              () -> {
                for (int i = 0; i < SLOW_FRAME_COUNT; i++) {
                  byte[] frame =
                      FrameCodec.packetBuffer(
                          FrameCodec.HASH_NETSTREAM, ChaosTower.OP_SYNC_CHAOS_TOWER, body);
                  session
                      .enc()
                      .encodeInPlace(
                          frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
                  if (L097_OutboundBackpressureGuard.writeEncryptedFrame(session, frame)) {
                    acceptedFrames.incrementAndGet();
                  }
                  long pending = L097_OutboundBackpressureGuard.pendingOutboundBytes(srvCh);
                  peakPending.accumulateAndGet(pending, Math::max);
                }
                done.countDown();
              });

      require(done.await(5, TimeUnit.SECONDS), "enc-api burst timed out");
      srvCh.closeFuture().await(5, TimeUnit.SECONDS);
      require(!srvCh.isActive(), "writeEncryptedFrame must close slow-consumer channel at 512 KiB");
      require(
          peakPending.get() <= HARD_LIMIT_BYTES,
          "writeEncryptedFrame peakPending exceeded 512 KiB: " + peakPending.get());

      client.close().syncUninterruptibly();
      srvCh.close().syncUninterruptibly();
      serverBind.close().syncUninterruptibly();
      SlowConsumerReport report =
          new SlowConsumerReport(peakPending.get(), srvCh.isActive(), acceptedFrames.get(), 0);
      shutdownGroups(clientGroup, worker, boss);
      clientGroup = null;
      worker = null;
      boss = null;

      triggerGcAndLeakScan();
      require(LEAK_REPORTS.get() == leaksBefore, "PARANOID leak detected in writeEncryptedFrame");
      long delta = activeDirectAllocations() - activeBefore;
      require(
          delta <= 0,
          "active direct allocations net delta > 0 in writeEncryptedFrame, actual=" + delta);
      return report;
    } finally {
      shutdownGroups(clientGroup, worker, boss);
    }
  }

  private static void writeFailureClosesChannelWithoutSboxDrift() {
    int trials = 20;
    int closedCount = 0;
    for (int i = 0; i < trials; i++) {
      EmbeddedChannel channel =
          new EmbeddedChannel(
              new ChannelOutboundHandlerAdapter() {
                @Override
                public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                  ReferenceCountUtil.release(msg);
                  promise.tryFailure(new IOException("simulated outbound write failure"));
                }
              });
      try {
        Session session = new Session("l097-fail-" + i, channel, Stage.GAME);
        session.enableCrypt(77, 77);
        Packet packet = new Packet(ChaosTower.OP_SYNC_CHAOS_TOWER, new byte[64]);
        L097_OutboundBackpressureGuard.writeSyncFrame(session, packet);
        channel.runPendingTasks();
        if (!channel.isActive()) {
          closedCount++;
        }
        int counterAfterFailure = ((SboxCryptor) session.enc()).counter();
        boolean acceptedAfterClose =
            L097_OutboundBackpressureGuard.writeSyncFrame(session, packet);
        require(!acceptedAfterClose, "closed channel must reject subsequent writes");
        require(
            ((SboxCryptor) session.enc()).counter() == counterAfterFailure,
            "S-box counter must not advance after write-failure close");
      } finally {
        channel.finishAndReleaseAll();
      }
    }
    require(
        closedCount == trials,
        "write failure close rate must be 100%, got " + closedCount + "/" + trials);
  }

  private static void paranoidFiftyThousandFrameLeakRegression() throws Exception {
    int bodyLen = 58;
    int frameLen = FrameCodec.HEADER_LEN + bodyLen;
    long totalBytes = (long) LEAK_REGRESSION_FRAMES * frameLen;

    triggerGcAndLeakScan();
    long activeBefore = activeDirectAllocations();
    long leaksBefore = LEAK_REPORTS.get();
    long refErrorsBefore = ILLEGAL_REF_COUNT_ERRORS.get();

    EventLoopGroup boss = new NioEventLoopGroup(1);
    EventLoopGroup worker = new NioEventLoopGroup(1);
    EventLoopGroup clientGroup = new NioEventLoopGroup(1);
    try {
      AtomicReference<Channel> serverSide = new AtomicReference<>();
      CountDownLatch accepted = new CountDownLatch(1);
      AtomicLong receivedBytes = new AtomicLong();
      CountDownLatch allReceived = new CountDownLatch(1);

      Channel serverBind =
          bindLoopbackServer(
              boss,
              worker,
              ch -> {
                serverSide.set(ch);
                accepted.countDown();
              });
      int port = ((InetSocketAddress) serverBind.localAddress()).getPort();
      Channel client =
          connectLoopbackClient(
              clientGroup,
              port,
              true,
              ch ->
                  ch.pipeline()
                      .addLast(
                          new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                              ByteBuf buf = (ByteBuf) msg;
                              try {
                                long total = receivedBytes.addAndGet(buf.readableBytes());
                                if (total >= totalBytes) {
                                  allReceived.countDown();
                                }
                              } catch (IllegalReferenceCountException e) {
                                ILLEGAL_REF_COUNT_ERRORS.incrementAndGet();
                                throw e;
                              } finally {
                                ReferenceCountUtil.release(buf);
                              }
                            }
                          }));

      require(accepted.await(5, TimeUnit.SECONDS), "50k regression accept timed out");
      Channel srvCh = serverSide.get();
      Session session = new Session("l097-50k", srvCh, Stage.GAME);
      session.enableCrypt(99, 99);
      byte[] body = new byte[bodyLen];
      Arrays.fill(body, (byte) 0x11);
      Packet packet = new Packet(ChaosTower.OP_SYNC_CHAOS_TOWER, body);

      int batchSize = 250;
      for (int sent = 0; sent < LEAK_REGRESSION_FRAMES; sent += batchSize) {
        int count = Math.min(batchSize, LEAK_REGRESSION_FRAMES - sent);
        CountDownLatch batchDone = new CountDownLatch(1);
        srvCh
            .eventLoop()
            .execute(
                () -> {
                  try {
                    for (int j = 0; j < count; j++) {
                      boolean ok = L097_OutboundBackpressureGuard.writeSyncFrame(session, packet);
                      require(ok, "50k regression write failed");
                    }
                  } catch (IllegalReferenceCountException e) {
                    ILLEGAL_REF_COUNT_ERRORS.incrementAndGet();
                    throw e;
                  } finally {
                    batchDone.countDown();
                  }
                });
        require(batchDone.await(5, TimeUnit.SECONDS), "50k batch timed out");
      }

      require(
          allReceived.await(15, TimeUnit.SECONDS),
          "50k regression client received only " + receivedBytes.get() + "/" + totalBytes);
      require(receivedBytes.get() == totalBytes, "50k regression byte count mismatch");

      client.close().syncUninterruptibly();
      srvCh.close().syncUninterruptibly();
      serverBind.close().syncUninterruptibly();
    } finally {
      shutdownGroups(clientGroup, worker, boss);
    }

    triggerGcAndLeakScan();
    long activeAfter = activeDirectAllocations();
    long delta = activeAfter - activeBefore;
    require(
        LEAK_REPORTS.get() == leaksBefore,
        "PARANOID leak reports must be 0, got " + (LEAK_REPORTS.get() - leaksBefore));
    require(
        ILLEGAL_REF_COUNT_ERRORS.get() == refErrorsBefore,
        "IllegalReferenceCountException must be 0");
    require(
        delta <= 0,
        "50k regression active direct allocations net delta must be <= 0, actual=" + delta);
    System.out.printf(
        "L097_50K_PARANOID frames=%d bytes=%d directAllocDelta=%d leaks=%d refErrors=%d%n",
        LEAK_REGRESSION_FRAMES,
        totalBytes,
        delta,
        LEAK_REPORTS.get() - leaksBefore,
        ILLEGAL_REF_COUNT_ERRORS.get() - refErrorsBefore);
  }

  private static Channel bindLoopbackServer(
      EventLoopGroup boss, EventLoopGroup worker, java.util.function.Consumer<Channel> onAccept) {
    ServerBootstrap sb =
        new ServerBootstrap()
            .group(boss, worker)
            .channel(NioServerSocketChannel.class)
            .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
            .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
            .childOption(ChannelOption.TCP_NODELAY, true)
            .childOption(ChannelOption.SO_SNDBUF, 32 * 1024)
            .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, SERVER_WATERMARK)
            .childHandler(
                new ChannelInitializer<SocketChannel>() {
                  @Override
                  protected void initChannel(SocketChannel ch) {
                    onAccept.accept(ch);
                  }
                });
    ChannelFuture bind = sb.bind("127.0.0.1", 0).syncUninterruptibly();
    return bind.channel();
  }

  private static Channel connectLoopbackClient(
      EventLoopGroup group,
      int port,
      boolean autoRead,
      java.util.function.Consumer<SocketChannel> init) {
    Bootstrap cb =
        new Bootstrap()
            .group(group)
            .channel(NioSocketChannel.class)
            .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
            .option(ChannelOption.TCP_NODELAY, true)
            .option(ChannelOption.SO_RCVBUF, 16 * 1024)
            .option(ChannelOption.AUTO_READ, autoRead)
            .handler(
                new ChannelInitializer<SocketChannel>() {
                  @Override
                  protected void initChannel(SocketChannel ch) {
                    init.accept(ch);
                  }
                });
    return cb.connect("127.0.0.1", port).syncUninterruptibly().channel();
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

  private static void shutdownGroups(EventLoopGroup... groups) {
    for (EventLoopGroup group : groups) {
      if (group != null) {
        group.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private record SlowConsumerReport(
      long peakPendingBytes, boolean channelStillActive, int acceptedFrames, int sboxCounter) {}

  private static final class CountingLeakDetectorFactory extends ResourceLeakDetectorFactory {
    private final AtomicLong counter;

    private CountingLeakDetectorFactory(AtomicLong counter) {
      this.counter = counter;
    }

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
