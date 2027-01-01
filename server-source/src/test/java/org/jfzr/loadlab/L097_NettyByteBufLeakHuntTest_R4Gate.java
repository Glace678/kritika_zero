// 【职责】R4 兼容的 50,000+ 帧 PARANOID 堆外零泄漏回归门禁，覆盖原 7 类流量矩阵与 R4 新增 7 类早退分支。
// 【上下游】驱动 ConnectionHandler、InboundRateLimiter、FrameCodec、RawLzmaCodec、SboxCryptor、WriteBatchScope 与真实 NIO 回环。
// 【不变量】静态初始化强制 PARANOID 并挂双层泄漏捕获；保持 PooledByteBufAllocator.DEFAULT 启用；测试结束还原全部系统属性。
// 【修改指南】扩展流量或限流矩阵后执行 build.py 与本类 main，确认 leaks=0、refErrors=0 且 activeDirectAllocsDelta<=0。
package org.jfzr.loadlab;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.AbstractByteBuf;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.IllegalReferenceCountException;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ResourceLeakDetector;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.net.InboundRateLimiter;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RawLzmaCodec;
import org.jfzr.redteam.guards.L097_DirectMemoryTelemetryGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class L097_NettyByteBufLeakHuntTest_R4Gate {
  private static final List<String> LEAK_REPORTS = new CopyOnWriteArrayList<>();
  private static final AtomicInteger REF_COUNT_ERRORS = new AtomicInteger();
  private static final AtomicLong TOTAL_FRAMES = new AtomicLong();
  private static final PooledByteBufAllocator ALLOC = PooledByteBufAllocator.DEFAULT;
  private static final Constructor<ConnectionHandler> HANDLER_CTOR;

  static {
    ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
    installLogbackLeakTrap();
    installDetectorLeakListener();
    HANDLER_CTOR = resolveConnectionHandlerCtor();
  }

  private L097_NettyByteBufLeakHuntTest_R4Gate() {}

  public static void main(String[] args) throws Exception {
    require(
        ResourceLeakDetector.getLevel() == ResourceLeakDetector.Level.PARANOID,
        "ResourceLeakDetector must be PARANOID");
    Map<String, String> savedProps = raiseRateLimitsForLoadLab();
    silenceNoisyNetLoggers();
    try {
      verifyTelemetryGuardContract();
      verifyTelemetryDetectsDirectAllocationDelta();
      warmupAllocator();

      Map<String, Object> before = L097_DirectMemoryTelemetryGuard.snapshot();
      long startNs = System.nanoTime();

      long c1 = runCategory1ValidFrames(10_000);
      long c2 = runCategory2TruncatedHalfPackets(7_000);
      long c3 = runCategory3MalformedHeaders(7_000);
      long c4 = runCategory4CorruptedLzma(6_000);
      long c5 = runCategory5UnknownQuarantinedOpcodes(7_000);
      long c6 = runCategory6OutOfOrderSboxStreams(7_000);
      long c7 = runCategory7AbruptCancelAndNioLoopback(6_200);
      long c8 = runCategory8R4EarlyExitMatrix();

      forceGcAndDrainLeakDetector();
      Map<String, Object> after = L097_DirectMemoryTelemetryGuard.snapshot();
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

      long total = TOTAL_FRAMES.get();
      long beforeActive =
          asLong(before, L097_DirectMemoryTelemetryGuard.KEY_NETTY_ACTIVE_DIRECT_ALLOCATIONS);
      long afterActive =
          asLong(after, L097_DirectMemoryTelemetryGuard.KEY_NETTY_ACTIVE_DIRECT_ALLOCATIONS);
      long activeDelta = afterActive - beforeActive;

      System.out.printf(
          "L097_R4_SUMMARY total_frames=%d elapsed_ms=%d categories=[%d,%d,%d,%d,%d,%d,%d,%d]%n",
          total, elapsedMs, c1, c2, c3, c4, c5, c6, c7, c8);
      System.out.printf(
          "L097_R4_MEMORY before_used_direct=%d after_used_direct=%d before_active=%d after_active=%d activeDirectAllocsDelta=%d%n",
          asLong(before, L097_DirectMemoryTelemetryGuard.KEY_NETTY_USED_DIRECT_BYTES),
          asLong(after, L097_DirectMemoryTelemetryGuard.KEY_NETTY_USED_DIRECT_BYTES),
          beforeActive,
          afterActive,
          activeDelta);
      System.out.printf(
          "L097_R4_GUARDS leaks=%d refErrors=%d activeDirectAllocsDelta=%d level=%s%n",
          LEAK_REPORTS.size(),
          REF_COUNT_ERRORS.get(),
          activeDelta,
          after.get(L097_DirectMemoryTelemetryGuard.KEY_LEAK_DETECTOR_LEVEL));

      require(total >= 50_000L, "Expected >= 50,000 frames, got " + total);
      require(LEAK_REPORTS.isEmpty(), "PARANOID leak detected: " + LEAK_REPORTS);
      require(
          REF_COUNT_ERRORS.get() == 0,
          "IllegalReferenceCountException count=" + REF_COUNT_ERRORS.get());
      require(activeDelta <= 0L, "Active direct allocations net delta > 0: " + activeDelta);
    } finally {
      restoreProperties(savedProps);
    }
    verifyPropertiesRestored(savedProps);
  }

  private static void verifyTelemetryGuardContract() {
    Map<String, Object> snap = L097_DirectMemoryTelemetryGuard.snapshot();
    String[] requiredKeys = {
      L097_DirectMemoryTelemetryGuard.KEY_NETTY_USED_DIRECT_BYTES,
      L097_DirectMemoryTelemetryGuard.KEY_NETTY_USED_HEAP_BYTES,
      L097_DirectMemoryTelemetryGuard.KEY_NETTY_ACTIVE_DIRECT_ALLOCATIONS,
      L097_DirectMemoryTelemetryGuard.KEY_NETTY_ACTIVE_DIRECT_BYTES,
      L097_DirectMemoryTelemetryGuard.KEY_JVM_DIRECT_BUFFER_COUNT,
      L097_DirectMemoryTelemetryGuard.KEY_JVM_DIRECT_BUFFER_USED_BYTES,
      L097_DirectMemoryTelemetryGuard.KEY_LEAK_DETECTOR_LEVEL
    };
    for (String key : requiredKeys) {
      require(snap.containsKey(key), "Missing telemetry key: " + key);
      require(snap.get(key) != null, "Null telemetry value for key: " + key);
    }
    require(
        "PARANOID".equals(snap.get(L097_DirectMemoryTelemetryGuard.KEY_LEAK_DETECTOR_LEVEL)),
        "Unexpected leak_detector_level: "
            + snap.get(L097_DirectMemoryTelemetryGuard.KEY_LEAK_DETECTOR_LEVEL));

    Map<String, Object> target = new LinkedHashMap<>();
    target.put("source", "current_server_JVM");
    L097_DirectMemoryTelemetryGuard.enrich(target);
    for (String key : requiredKeys) {
      require(target.containsKey(key), "enrich() missing key: " + key);
    }

    for (int i = 0; i < 200; i++) {
      L097_DirectMemoryTelemetryGuard.snapshot();
    }
    long t0 = System.nanoTime();
    int samples = 1_000;
    for (int i = 0; i < samples; i++) {
      L097_DirectMemoryTelemetryGuard.snapshot();
    }
    double avgMs = (System.nanoTime() - t0) / 1_000_000.0 / samples;
    System.out.printf("L097_R4_TELEMETRY_LATENCY avg_ms=%.4f%n", avgMs);
    require(avgMs < 1.0, "Telemetry snapshot exceeded 1 ms budget: " + avgMs);
  }

  private static void verifyTelemetryDetectsDirectAllocationDelta() {
    ALLOC.trimCurrentThreadCache();
    int leakCount = 8;
    int blockSize = 64 * 1024;
    long before =
        asLong(
            L097_DirectMemoryTelemetryGuard.snapshot(),
            L097_DirectMemoryTelemetryGuard.KEY_NETTY_ACTIVE_DIRECT_ALLOCATIONS);
    List<ByteBuf> held = new ArrayList<>(leakCount);
    try {
      for (int i = 0; i < leakCount; i++) {
        held.add(ALLOC.directBuffer(blockSize));
      }
      long during =
          asLong(
              L097_DirectMemoryTelemetryGuard.snapshot(),
              L097_DirectMemoryTelemetryGuard.KEY_NETTY_ACTIVE_DIRECT_ALLOCATIONS);
      long delta = during - before;
      System.out.printf("L097_R4_TELEMETRY_DELTA expected=+%d observed=+%d%n", leakCount, delta);
      require(
          delta == leakCount,
          "Expected active direct allocation delta +" + leakCount + ", got " + delta);
    } finally {
      for (ByteBuf buf : held) {
        buf.release();
      }
      ALLOC.trimCurrentThreadCache();
    }
    long after =
        asLong(
            L097_DirectMemoryTelemetryGuard.snapshot(),
            L097_DirectMemoryTelemetryGuard.KEY_NETTY_ACTIVE_DIRECT_ALLOCATIONS);
    require(
        after - before <= 0L,
        "Direct buffers were not reclaimed after release: delta=" + (after - before));
  }

  private static long runCategory1ValidFrames(int frames) {
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    EmbeddedChannel ch =
        newEmbeddedConnection(Stage.GAME, opcodes, new NoopStageHandler(Stage.GAME, true));
    byte[] smallBody = new byte[] {1, 2, 3, 4, 5, 6, 7, 8};
    byte[] netstream = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0101, smallBody);
    byte[] heartbeat =
        FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    byte[] containerInner = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0101, smallBody);
    byte[] container = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, 0x0200, containerInner);
    byte[] additional = FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, 0x0300, smallBody);
    try {
      for (int i = 0; i < frames; i++) {
        byte[] wire = selectValidFrame(i, netstream, heartbeat, container, additional);
        writeDirectInbound(ch, wire);
        if (i == 41) {
          require(ch.isActive(), "Stage.GAME channel closed unexpectedly at frame 42 (R4 burst gate)");
        }
        if ((i & 3) == 0) {
          try (WriteBatchScope batch = WriteBatchScope.open(ch)) {
            WriteBatchScope.write(ch, netstream);
          }
          drainOutbound(ch);
        }
        TOTAL_FRAMES.incrementAndGet();
      }
      require(ch.isActive(), "Stage.GAME channel must remain active after category 1 burst");
    } finally {
      drainOutbound(ch);
      ch.finishAndReleaseAll();
    }
    return frames;
  }

  private static byte[] selectValidFrame(
      int index, byte[] netstream, byte[] heartbeat, byte[] container, byte[] additional) {
    int mod = index & 3;
    if (mod == 0) {
      return netstream;
    }
    if (mod == 1) {
      return heartbeat;
    }
    if (mod == 2) {
      return container;
    }
    return additional;
  }

  private static long runCategory2TruncatedHalfPackets(int frames) {
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    byte[] fullFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0102, new byte[48]);
    int splitAt = fullFrame.length / 2;
    EmbeddedChannel ch =
        newEmbeddedConnection(Stage.GAME, opcodes, new NoopStageHandler(Stage.GAME, true));
    try {
      for (int i = 0; i < frames; i++) {
        if (i % 10 == 0) {
          EmbeddedChannel shortLived =
              newEmbeddedConnection(Stage.GAME, opcodes, new NoopStageHandler(Stage.GAME, true));
          try {
            writeDirectSlice(shortLived, fullFrame, 0, splitAt);
          } finally {
            shortLived.finishAndReleaseAll();
          }
        } else {
          writeDirectSlice(ch, fullFrame, 0, splitAt);
          writeDirectSlice(ch, fullFrame, splitAt, fullFrame.length - splitAt);
        }
        TOTAL_FRAMES.incrementAndGet();
      }
      require(ch.isActive(), "Stage.GAME channel must remain active after category 2");
    } finally {
      ch.finishAndReleaseAll();
    }
    return frames;
  }

  private static long runCategory3MalformedHeaders(int frames) {
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    byte[][] badPayloads = {
      new byte[] {0, 0, (byte) 0xE0, 0x55, 1, 0},
      new byte[] {5, 0, (byte) 0xE0, 0x55, 1, 0},
      new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xEF, (byte) 0xBE, 1, 0},
      new byte[] {12, 0, 0x00, 0x00, 1, 0, 0, 0, 0, 0, 0, 0},
      new byte[] {(byte) 0xFE, (byte) 0xFF, (byte) 0xE0, 0x55, 1, 0, 9, 9}
    };
    for (int i = 0; i < frames; i++) {
      EmbeddedChannel ch =
          newEmbeddedConnection(Stage.GAME, opcodes, new NoopStageHandler(Stage.GAME, true));
      try {
        writeDirectInbound(ch, badPayloads[i % badPayloads.length]);
        TOTAL_FRAMES.incrementAndGet();
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    return frames;
  }

  private static long runCategory4CorruptedLzma(int frames) {
    RawLzmaCodec.Properties props = new RawLzmaCodec.Properties(3, 0, 2, 4096);
    byte[] raw = new byte[128];
    for (int i = 0; i < raw.length; i++) {
      raw[i] = (byte) (i * 31 + 7);
    }
    byte[] validCompressed = RawLzmaCodec.compress(raw, props).bytes();
    byte[] corrupted = validCompressed.clone();
    corrupted[corrupted.length / 2] ^= 0x5A;
    byte[] truncated = Arrays.copyOf(validCompressed, Math.max(1, validCompressed.length / 2));

    OpcodeRegistry opcodes = OpcodeRegistry.load();
    EmbeddedChannel ch =
        newEmbeddedConnection(Stage.GAME, opcodes, new NoopStageHandler(Stage.GAME, true));
    try {
      for (int i = 0; i < frames; i++) {
        byte[] sample = (i & 1) == 0 ? corrupted : truncated;
        byte[] framed = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, 0x0404, sample);
        writeDirectInbound(ch, framed);
        if (i < 500) {
          exerciseCorruptLzmaDecode(sample, props, raw.length);
        }
        TOTAL_FRAMES.incrementAndGet();
      }
      require(ch.isActive(), "Stage.GAME channel must remain active after category 4");
    } finally {
      ch.finishAndReleaseAll();
    }
    return frames;
  }

  private static void exerciseCorruptLzmaDecode(
      byte[] sample, RawLzmaCodec.Properties props, int rawLen) {
    ByteBuf direct = ALLOC.directBuffer(sample.length);
    try {
      direct.writeBytes(sample);
      byte[] copy = new byte[direct.readableBytes()];
      direct.readBytes(copy);
      try {
        RawLzmaCodec.decompressSized(copy, props, rawLen);
      } catch (IllegalArgumentException expected) {
        require(expected.getMessage() != null, "Expected diagnostic on corrupt LZMA");
      }
    } finally {
      direct.release();
    }
  }

  private static long runCategory5UnknownQuarantinedOpcodes(int frames) {
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    int[] unknownOps = {0xFFFF, 0xFFFE, 0xDEAD, 0xBEEF, 0x0000};
    EmbeddedChannel ch =
        newEmbeddedConnection(Stage.GAME, opcodes, new NoopStageHandler(Stage.GAME, true));
    try {
      for (int i = 0; i < frames; i++) {
        int op = unknownOps[i % unknownOps.length];
        byte[] wire =
            (i & 1) == 0
                ? FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, new byte[] {7, 8, 9, 10})
                : FrameCodec.packetBuffer(
                    FrameCodec.HASH_COMPRESSED,
                    0x0200,
                    FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, op, new byte[] {1, 2}));
        writeDirectInbound(ch, wire);
        TOTAL_FRAMES.incrementAndGet();
      }
      require(ch.isActive(), "Stage.GAME channel must remain active after category 5");
    } finally {
      ch.finishAndReleaseAll();
    }
    return frames;
  }

  private static long runCategory6OutOfOrderSboxStreams(int frames) {
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    int batchSize = 25;
    int iterations = frames / batchSize;
    for (int iter = 0; iter < iterations; iter++) {
      StageHandler stageHandler = newSboxStageHandler();
      EmbeddedChannel ch = newEmbeddedConnection(Stage.GAME, opcodes, stageHandler);
      SboxCryptor clientEnc = SboxCryptor.forServerDownlink(17);
      try {
        for (int j = 0; j < batchSize - 1; j++) {
          byte[] plain =
              FrameCodec.packetBuffer(
                  FrameCodec.HASH_NETSTREAM, 0x0101, new byte[] {(byte) j, 2, 3, 4});
          clientEnc.encodeInPlace(
              plain, FrameCodec.CRYPT_OFFSET, plain.length - FrameCodec.CRYPT_OFFSET);
          writeDirectInbound(ch, plain);
          TOTAL_FRAMES.incrementAndGet();
        }
        byte[] outOfOrder =
            FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0101, new byte[] {9, 9, 9, 9});
        outOfOrder[2] = (byte) 0xAA;
        outOfOrder[3] = (byte) 0xBB;
        writeDirectInbound(ch, outOfOrder);
        TOTAL_FRAMES.incrementAndGet();
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    return (long) iterations * batchSize;
  }

  private static StageHandler newSboxStageHandler() {
    AtomicInteger received = new AtomicInteger();
    return new StageHandler() {
      @Override
      public Stage stage() {
        return Stage.GAME;
      }

      @Override
      public void onConnect(Session session) {
        session.account("l097_r4_sbox");
        session.enableCrypt(17, 17);
      }

      @Override
      public void onPacket(Session session, Packet packet) {
        received.incrementAndGet();
      }
    };
  }

  private static long runCategory7AbruptCancelAndNioLoopback(int frames) throws Exception {
    int cancelFrames = 3_200;
    int nioFrames = frames - cancelFrames;
    runAbruptWriteQueueCancellation(cancelFrames);
    runRealNioLoopback(nioFrames);
    return frames;
  }

  private static void runAbruptWriteQueueCancellation(int frames) {
    byte[] payload = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0105, new byte[64]);
    int perChannel = 16;
    int channels = frames / perChannel;
    for (int i = 0; i < channels; i++) {
      EmbeddedChannel ch =
          (i & 1) == 0 ? new EmbeddedChannel() : new EmbeddedChannel(new BlockingOutboundHandler());
      ch.config().setAllocator(ALLOC);
      try {
        try (WriteBatchScope batch = WriteBatchScope.open(ch)) {
          for (int j = 0; j < perChannel; j++) {
            WriteBatchScope.write(ch, payload);
            TOTAL_FRAMES.incrementAndGet();
          }
          ch.close();
        }
      } finally {
        ch.finishAndReleaseAll();
      }
    }
  }

  private static void runRealNioLoopback(int frames) throws Exception {
    EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    EventLoopGroup worker = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
    EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    CountDownLatch receivedLatch = new CountDownLatch(frames);
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    StageHandler countingHandler = newCountingGameHandler(receivedLatch);
    try {
      Channel serverChannel = bindLoopbackServer(boss, worker, opcodes, countingHandler);
      int port = ((InetSocketAddress) serverChannel.localAddress()).getPort();
      Channel client = connectLoopbackClient(clientGroup, port);
      byte[] wire =
          FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0101, new byte[] {1, 2, 3, 4});
      for (int i = 0; i < frames; i++) {
        ByteBuf buf = ALLOC.directBuffer(wire.length);
        buf.writeBytes(wire);
        ChannelFuture wf = client.write(buf);
        if ((i & 31) == 31 || i == frames - 1) {
          client.flush();
          wf.sync();
        }
        TOTAL_FRAMES.incrementAndGet();
      }
      require(
          receivedLatch.await(15, TimeUnit.SECONDS), "NIO loopback did not receive all frames");
      client.close().sync();
      serverChannel.close().sync();
    } finally {
      clientGroup.shutdownGracefully(0, 3, TimeUnit.SECONDS).sync();
      worker.shutdownGracefully(0, 3, TimeUnit.SECONDS).sync();
      boss.shutdownGracefully(0, 3, TimeUnit.SECONDS).sync();
    }
  }

  private static StageHandler newCountingGameHandler(CountDownLatch receivedLatch) {
    return new StageHandler() {
      @Override
      public Stage stage() {
        return Stage.GAME;
      }

      @Override
      public void onConnect(Session session) {
        session.account("l097_r4_nio");
      }

      @Override
      public void onPacket(Session session, Packet packet) {
        receivedLatch.countDown();
      }
    };
  }

  private static Channel bindLoopbackServer(
      EventLoopGroup boss,
      EventLoopGroup worker,
      OpcodeRegistry opcodes,
      StageHandler countingHandler)
      throws InterruptedException {
    return new ServerBootstrap()
        .group(boss, worker)
        .channel(NioServerSocketChannel.class)
        .childOption(ChannelOption.ALLOCATOR, ALLOC)
        .childOption(ChannelOption.TCP_NODELAY, true)
        .childHandler(
            new ChannelInitializer<SocketChannel>() {
              @Override
              protected void initChannel(SocketChannel ch) {
                ch.pipeline().addLast(newConnectionHandler(Stage.GAME, opcodes, countingHandler));
              }
            })
        .bind("127.0.0.1", 0)
        .sync()
        .channel();
  }

  private static Channel connectLoopbackClient(EventLoopGroup clientGroup, int port)
      throws InterruptedException {
    return new Bootstrap()
        .group(clientGroup)
        .channel(NioSocketChannel.class)
        .option(ChannelOption.ALLOCATOR, ALLOC)
        .option(ChannelOption.TCP_NODELAY, true)
        .handler(
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext ctx, Object msg) {
                ReferenceCountUtil.release(msg);
              }
            })
        .connect("127.0.0.1", port)
        .sync()
        .channel();
  }

  private static long runCategory8R4EarlyExitMatrix() {
    OpcodeRegistry opcodes = OpcodeRegistry.load();
    long b1 = runR4UnauthAdditionalHeaderDisconnect(opcodes, 64);
    long b2 = runR4UnauthAccOverflowDisconnect(opcodes, 64);
    long b3 = runR4UnauthPerReadOverflowDisconnect(opcodes, 64);
    long b4 = runR4AuthDeferredPumpMidDisconnect(opcodes, 64);
    long b5 = runR4Burst100msRateLimitReject(opcodes, 16);
    long b6 = runR4ByteRateLimitReject(opcodes, 64);
    long b7 = runR4WorldStatusMalformedDisconnect(opcodes, 64);
    System.out.printf(
        "L097_R4_EARLY_EXITS unauth_fcaa=%d unauth_acc=%d unauth_per_read=%d auth_deferred_pump=%d burst_100ms=%d bps_limit=%d world_status_malformed=%d%n",
        b1, b2, b3, b4, b5, b6, b7);
    return b1 + b2 + b3 + b4 + b5 + b6 + b7;
  }

  private static long runR4UnauthAdditionalHeaderDisconnect(
      OpcodeRegistry opcodes, int iterations) {
    byte[] additional =
        FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, 0x0300, new byte[] {1, 2, 3, 4});
    for (int i = 0; i < iterations; i++) {
      EmbeddedChannel ch =
          newEmbeddedConnection(Stage.GAME, opcodes, new NoopStageHandler(Stage.GAME, false));
      try {
        writeDirectInbound(ch, additional);
        require(!ch.isActive(), "Unauthenticated 0xFCAA must close channel");
        TOTAL_FRAMES.incrementAndGet();
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    return iterations;
  }

  private static long runR4UnauthAccOverflowDisconnect(OpcodeRegistry opcodes, int iterations) {
    byte[] partialOverLimit = new byte[ConnectionHandler.PRE_AUTH_MAX_ACC_BYTES + 1];
    int declaredLen = 5000;
    partialOverLimit[0] = (byte) (declaredLen & 0xFF);
    partialOverLimit[1] = (byte) ((declaredLen >>> 8) & 0xFF);
    partialOverLimit[2] = (byte) (FrameCodec.HASH_NETSTREAM & 0xFF);
    partialOverLimit[3] = (byte) ((FrameCodec.HASH_NETSTREAM >>> 8) & 0xFF);
    partialOverLimit[4] = 0x01;
    partialOverLimit[5] = 0x01;
    for (int i = 0; i < iterations; i++) {
      EmbeddedChannel ch =
          newEmbeddedConnection(Stage.GAME, opcodes, new NoopStageHandler(Stage.GAME, false));
      try {
        writeDirectInbound(ch, partialOverLimit);
        require(!ch.isActive(), "Unauthenticated acc > 4096 must close channel");
        TOTAL_FRAMES.incrementAndGet();
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    return iterations;
  }

  private static long runR4UnauthPerReadOverflowDisconnect(OpcodeRegistry opcodes, int iterations) {
    byte[] single =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0101, new byte[] {1, 2, 3, 4});
    int burstCount = InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_UNAUTH + 1;
    byte[] coalesced = repeatFrame(single, burstCount);
    for (int i = 0; i < iterations; i++) {
      EmbeddedChannel ch =
          newEmbeddedConnection(Stage.GAME, opcodes, new NoopStageHandler(Stage.GAME, false));
      try {
        writeDirectInbound(ch, coalesced);
        require(!ch.isActive(), "Unauthenticated > 8 frames in single read must close channel");
        TOTAL_FRAMES.addAndGet(burstCount);
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    return (long) iterations * burstCount;
  }

  private static long runR4AuthDeferredPumpMidDisconnect(OpcodeRegistry opcodes, int iterations) {
    byte[] single =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0101, new byte[] {5, 6, 7, 8});
    int burstCount = 12;
    byte[] coalesced = repeatFrame(single, burstCount);
    Map<String, String> saved =
        overrideProperties(new String[][] {{InboundRateLimiter.PROP_MAX_FRAMES_PER_READ, "4"}});
    try {
      for (int i = 0; i < iterations; i++) {
        ConnectionHandler handler =
            newConnectionHandler(Stage.GAME, opcodes, new NoopStageHandler(Stage.GAME, true));
        EmbeddedChannel ch = new EmbeddedChannel(handler);
        ch.config().setAllocator(ALLOC);
        try {
          writeDirectInbound(ch, coalesced);
          require(ch.isActive(), "Authenticated deferred pump should keep channel open");
          require(handler.bufferedBytes() > 0, "Deferred pump must retain remaining buffered bytes");
          ch.close();
          ch.advanceTimeBy(2, TimeUnit.MILLISECONDS);
          ch.runScheduledPendingTasks();
          ch.runPendingTasks();
          require(!ch.isActive(), "Closed channel must stay inactive after deferred pump");
          require(handler.bufferedBytes() == 0, "Buffered bytes must be discarded on close");
          TOTAL_FRAMES.addAndGet(burstCount);
        } finally {
          ch.finishAndReleaseAll();
        }
      }
    } finally {
      restoreProperties(saved);
    }
    return (long) iterations * burstCount;
  }

  private static long runR4Burst100msRateLimitReject(OpcodeRegistry opcodes, int iterations) {
    byte[] frame =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0101, new byte[] {1, 2, 3, 4});
    int burstLimit = InboundRateLimiter.DEFAULT_MAX_BURST_GAME;
    Map<String, String> saved =
        overrideProperties(
            new String[][] {
              {InboundRateLimiter.PROP_MAX_BURST_GAME, Integer.toString(burstLimit)},
              {InboundRateLimiter.PROP_MAX_PPS_GAME, "200"}
            });
    long count = 0;
    try {
      for (int i = 0; i < iterations; i++) {
        ConnectionHandler handler =
            newConnectionHandler(
                Stage.GAME,
                opcodes,
                new NoopStageHandler(Stage.GAME, true),
                () -> 1_000_000_000L);
        EmbeddedChannel ch = new EmbeddedChannel(handler);
        ch.config().setAllocator(ALLOC);
        try {
          for (int f = 0; f < burstLimit; f++) {
            writeDirectInbound(ch, frame);
            count++;
          }
          require(ch.isActive(), "Channel should remain active at exact 100ms burst limit");
          writeDirectInbound(ch, frame);
          count++;
          require(!ch.isActive(), "Frame 41 within 100ms must close channel");
          boolean caughtClosed = false;
          try {
            writeDirectInbound(ch, frame);
          } catch (Throwable ex) {
            caughtClosed = ex instanceof ClosedChannelException;
          }
          require(caughtClosed, "Frame 42 must throw sneaky ClosedChannelException and release buf");
          count++;
        } finally {
          ch.finishAndReleaseAll();
        }
      }
    } finally {
      restoreProperties(saved);
    }
    TOTAL_FRAMES.addAndGet(count);
    return count;
  }

  private static long runR4ByteRateLimitReject(OpcodeRegistry opcodes, int iterations) {
    byte[] oversized = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x0101, new byte[300]);
    Map<String, String> saved =
        overrideProperties(new String[][] {{InboundRateLimiter.PROP_MAX_BPS, "256"}});
    try {
      for (int i = 0; i < iterations; i++) {
        ConnectionHandler handler =
            newConnectionHandler(
                Stage.GAME,
                opcodes,
                new NoopStageHandler(Stage.GAME, true),
                () -> 2_000_000_000L);
        EmbeddedChannel ch = new EmbeddedChannel(handler);
        ch.config().setAllocator(ALLOC);
        try {
          writeDirectInbound(ch, oversized);
          require(!ch.isActive(), "Exceeding maxBps must close channel");
          TOTAL_FRAMES.incrementAndGet();
        } finally {
          ch.finishAndReleaseAll();
        }
      }
    } finally {
      restoreProperties(saved);
    }
    return iterations;
  }

  private static long runR4WorldStatusMalformedDisconnect(OpcodeRegistry opcodes, int iterations) {
    byte[][] malformed = {
      new byte[] {4, 0, (byte) 0xE0, 0x55, 1, 0},
      new byte[] {10, 0, (byte) 0xEF, (byte) 0xBE, 1, 0, 0, 0, 0, 0},
      new byte[] {0, 0, 0, 0, 0, 0}
    };
    for (int i = 0; i < iterations; i++) {
      EmbeddedChannel ch =
          newEmbeddedConnection(
              Stage.WORLD_STATUS, opcodes, new NoopStageHandler(Stage.WORLD_STATUS, false));
      try {
        writeDirectInbound(ch, malformed[i % malformed.length]);
        require(!ch.isActive(), "WORLD_STATUS malformed frame must close channel");
        TOTAL_FRAMES.incrementAndGet();
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    return iterations;
  }

  private static byte[] repeatFrame(byte[] frame, int count) {
    byte[] combined = new byte[frame.length * count];
    for (int i = 0; i < count; i++) {
      System.arraycopy(frame, 0, combined, i * frame.length, frame.length);
    }
    return combined;
  }

  private static EmbeddedChannel newEmbeddedConnection(
      Stage stage, OpcodeRegistry opcodes, StageHandler stageHandler) {
    EmbeddedChannel ch = new EmbeddedChannel(newConnectionHandler(stage, opcodes, stageHandler));
    ch.config().setAllocator(ALLOC);
    return ch;
  }

  private static ConnectionHandler newConnectionHandler(
      Stage stage, OpcodeRegistry opcodes, StageHandler stageHandler) {
    return newConnectionHandler(stage, opcodes, stageHandler, System::nanoTime);
  }

  private static ConnectionHandler newConnectionHandler(
      Stage stage, OpcodeRegistry opcodes, StageHandler stageHandler, LongSupplier clock) {
    try {
      return HANDLER_CTOR.newInstance(
          new SessionManager(),
          new FrameCodec(FrameCodec.Mode.FRAMED, 4096),
          opcodes,
          stage,
          stageHandler,
          clock);
    } catch (ReflectiveOperationException ex) {
      throw new IllegalStateException("Cannot instantiate ConnectionHandler", ex);
    }
  }

  private static void writeDirectInbound(EmbeddedChannel ch, byte[] wire) {
    writeDirectSlice(ch, wire, 0, wire.length);
  }

  private static void writeDirectSlice(EmbeddedChannel ch, byte[] wire, int offset, int length) {
    ByteBuf buf = ALLOC.directBuffer(length);
    buf.writeBytes(wire, offset, length);
    try {
      ch.writeInbound(buf);
    } catch (IllegalReferenceCountException ex) {
      REF_COUNT_ERRORS.incrementAndGet();
    } catch (Throwable ex) {
      if (buf.refCnt() > 0) {
        buf.release();
      }
      sneakyThrow(ex);
    }
  }

  @SuppressWarnings("unchecked")
  private static <E extends Throwable> void sneakyThrow(Throwable throwable) throws E {
    throw (E) throwable;
  }

  private static void drainOutbound(EmbeddedChannel ch) {
    for (Object msg; (msg = ch.readOutbound()) != null; ) {
      ReferenceCountUtil.release(msg);
    }
  }

  private static void warmupAllocator() {
    for (int i = 0; i < 64; i++) {
      ByteBuf buf = ALLOC.directBuffer(256);
      buf.release();
    }
    ALLOC.trimCurrentThreadCache();
  }

  private static void forceGcAndDrainLeakDetector() throws InterruptedException {
    ALLOC.trimCurrentThreadCache();
    for (int i = 0; i < 4; i++) {
      System.gc();
      Thread.sleep(60L);
      ByteBuf probe = ALLOC.directBuffer(64);
      probe.release();
    }
    ALLOC.trimCurrentThreadCache();
  }

  private static void installLogbackLeakTrap() {
    Logger detectorLogger = (Logger) LoggerFactory.getLogger(ResourceLeakDetector.class);
    detectorLogger.setLevel(Level.WARN);
    AppenderBase<ILoggingEvent> trap =
        new AppenderBase<>() {
          @Override
          protected void append(ILoggingEvent event) {
            String msg = event.getFormattedMessage();
            if (msg != null && msg.contains("LEAK:")) {
              LEAK_REPORTS.add(msg);
            }
          }
        };
    trap.setContext(detectorLogger.getLoggerContext());
    trap.start();
    detectorLogger.addAppender(trap);
  }

  private static void installDetectorLeakListener() {
    try {
      Field field = AbstractByteBuf.class.getDeclaredField("leakDetector");
      field.setAccessible(true);
      ResourceLeakDetector<?> detector = (ResourceLeakDetector<?>) field.get(null);
      detector.setLeakListener(
          (resourceType, records) -> LEAK_REPORTS.add(resourceType + ":" + records));
    } catch (ReflectiveOperationException ex) {
      throw new IllegalStateException("Failed to install ResourceLeakDetector listener", ex);
    }
  }

  private static Constructor<ConnectionHandler> resolveConnectionHandlerCtor() {
    try {
      Constructor<ConnectionHandler> ctor =
          ConnectionHandler.class.getDeclaredConstructor(
              SessionManager.class,
              FrameCodec.class,
              OpcodeRegistry.class,
              Stage.class,
              StageHandler.class,
              LongSupplier.class);
      ctor.setAccessible(true);
      return ctor;
    } catch (ReflectiveOperationException ex) {
      throw new IllegalStateException("Failed to resolve ConnectionHandler constructor", ex);
    }
  }

  private static Map<String, String> raiseRateLimitsForLoadLab() {
    return overrideProperties(
        new String[][] {
          {InboundRateLimiter.PROP_MAX_BURST_GAME, "1000000"},
          {InboundRateLimiter.PROP_MAX_PPS_GAME, "1000000"},
          {InboundRateLimiter.PROP_MAX_BPS, "1073741824"},
          {InboundRateLimiter.PROP_MAX_FRAMES_PER_READ, "100000"}
        });
  }

  private static Map<String, String> overrideProperties(String[][] overrides) {
    Map<String, String> prev = new LinkedHashMap<>();
    for (String[] pair : overrides) {
      prev.put(pair[0], System.getProperty(pair[0]));
      System.setProperty(pair[0], pair[1]);
    }
    return prev;
  }

  private static void restoreProperties(Map<String, String> saved) {
    for (Map.Entry<String, String> entry : saved.entrySet()) {
      if (entry.getValue() == null) {
        System.clearProperty(entry.getKey());
      } else {
        System.setProperty(entry.getKey(), entry.getValue());
      }
    }
  }

  private static void verifyPropertiesRestored(Map<String, String> saved) {
    for (Map.Entry<String, String> entry : saved.entrySet()) {
      String actual = System.getProperty(entry.getKey());
      boolean match =
          entry.getValue() == null ? actual == null : entry.getValue().equals(actual);
      require(
          match,
          "System property not restored: "
              + entry.getKey()
              + " expected="
              + entry.getValue()
              + " actual="
              + actual);
    }
  }

  private static void silenceNoisyNetLoggers() {
    String[] noisy = {
      "org.jfzr.net.ConnectionHandler",
      "org.jfzr.net.WriteBatchScope",
      "org.jfzr.protocol.FrameCodec",
      "org.jfzr.protocol.OpcodeRegistry",
      "org.jfzr.session.SessionManager"
    };
    for (String name : noisy) {
      ((Logger) LoggerFactory.getLogger(name)).setLevel(Level.OFF);
    }
  }

  private static long asLong(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).longValue();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static final class NoopStageHandler implements StageHandler {
    private final Stage stage;
    private final boolean auth;

    private NoopStageHandler(Stage stage, boolean auth) {
      this.stage = stage;
      this.auth = auth;
    }

    @Override
    public Stage stage() {
      return this.stage;
    }

    @Override
    public void onConnect(Session session) {
      if (this.auth) {
        session.account("l097_r4_loadlab");
      }
    }

    @Override
    public void onPacket(Session session, Packet packet) {}
  }

  private static final class BlockingOutboundHandler extends ChannelOutboundHandlerAdapter {
    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
      ReferenceCountUtil.release(msg);
      promise.setFailure(new IllegalStateException("abrupt write cancel"));
    }
  }
}
