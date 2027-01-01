// 【职责】L097 4 套防线胶囊 PARANOID 自检与 5 处生产热路径接线巡检/强验收双模门禁。
// 【上下游】命令行以 --audit-capsules（默认）或 --verify-wired 运行，直连 4 套防线胶囊与 5 处生产目标类。
// 【线程模型与不变量】强制开启 ResourceLeakDetector.Level.PARANOID 与 PooledByteBufAllocator.DEFAULT，零修改存量代码。
// 【修改指南】完成 5 处单行接线后执行 --verify-wired 确认 5/5 PASS、0 泄漏且 activeDirectAllocsDelta <= 0。
package org.jfzr.loadlab;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.DefaultByteBufHolder;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.IllegalReferenceCountException;
import io.netty.util.ResourceLeakDetector;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.combat.ChaosTower;
import org.jfzr.combat.ChaosTowerPlanFiles;
import org.jfzr.expansion.l025.L025SyncChaosTowerGuard;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L097_ByteBufReleaseGuard;
import org.jfzr.redteam.guards.L097_DirectMemoryTelemetryGuard;
import org.jfzr.redteam.guards.L097_OutboundBackpressureGuard;
import org.jfzr.redteam.guards.L097_WriteBatchDepthGuard;
import org.jfzr.runtime.p18.RuntimeTelemetry;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class L097_ProductionWiringAuditTest {
  private static final PooledByteBufAllocator ALLOC = PooledByteBufAllocator.DEFAULT;
  private static final int HOLDER_COUNT = 10;
  private static final int SLOW_FRAME_COUNT = 64;
  private static final int SLOW_BODY_BYTES = 32 * 1024 - FrameCodec.HEADER_LEN;
  private static final long HARD_LIMIT_BYTES = 512L * 1024L;
  private static final int BATCH_PROBE_FRAMES = 10;
  private static final int BATCH_FRAME_BYTES = 134;
  private static final WriteBufferWaterMark SERVER_WATERMARK =
      new WriteBufferWaterMark(32 * 1024, 128 * 1024);

  private static final String[] TELEMETRY_KEYS = {
    L097_DirectMemoryTelemetryGuard.KEY_NETTY_USED_DIRECT_BYTES,
    L097_DirectMemoryTelemetryGuard.KEY_NETTY_USED_HEAP_BYTES,
    L097_DirectMemoryTelemetryGuard.KEY_NETTY_ACTIVE_DIRECT_ALLOCATIONS,
    L097_DirectMemoryTelemetryGuard.KEY_NETTY_ACTIVE_DIRECT_BYTES,
    L097_DirectMemoryTelemetryGuard.KEY_JVM_DIRECT_BUFFER_COUNT,
    L097_DirectMemoryTelemetryGuard.KEY_JVM_DIRECT_BUFFER_USED_BYTES,
    L097_DirectMemoryTelemetryGuard.KEY_LEAK_DETECTOR_LEVEL
  };

  static {
    ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
  }

  private L097_ProductionWiringAuditTest() {}

  public static void main(String[] args) throws Exception {
    require(
        ResourceLeakDetector.getLevel() == ResourceLeakDetector.Level.PARANOID,
        "ResourceLeakDetector 必须处于 PARANOID 级别");
    boolean verifyWired = parseMode(args);
    LeakLogCapture leakCapture = attachLeakCapture();
    try {
      if (verifyWired) {
        runVerifyWiredMode(leakCapture);
      } else {
        runAuditCapsulesMode(leakCapture);
      }
    } finally {
      detachLeakCapture(leakCapture);
    }
  }

  private static boolean parseMode(String[] args) {
    if (args == null || args.length == 0) {
      return false;
    }
    boolean verify = false;
    for (String arg : args) {
      if ("--verify-wired".equals(arg)) {
        verify = true;
      } else if (!"--audit-capsules".equals(arg)) {
        throw new IllegalArgumentException("未知参数: " + arg + "（仅支持 --audit-capsules 或 --verify-wired）");
      }
    }
    return verify;
  }

  private static void runAuditCapsulesMode(LeakLogCapture leakCapture) throws Exception {
    verifyAllFourCapsules(leakCapture);
    List<SiteResult> sites = probeAllFiveProductionSites(false, leakCapture);
    int wiredCount = 0;
    for (SiteResult site : sites) {
      String status = site.wired() ? "WIRED_PASS" : "PENDING_WIRING";
      if (site.wired()) {
        wiredCount++;
      }
      System.out.printf("L097_PROD_SITE site=%s status=%s detail=%s%n", site.name(), status, site.detail());
    }
    int pendingCount = sites.size() - wiredCount;
    System.out.printf(
        "L097_AUDIT_SUMMARY mode=audit-capsules capsules=4/4 wired=%d/%d pending=%d/%d level=%s%n",
        wiredCount, sites.size(), pendingCount, sites.size(), ResourceLeakDetector.getLevel().name());
  }

  private static void runVerifyWiredMode(LeakLogCapture leakCapture) throws Exception {
    List<SiteResult> sites = probeAllFiveProductionSites(true, leakCapture);
    int passed = 0;
    List<String> failedNames = new ArrayList<>();
    for (SiteResult site : sites) {
      String status = site.wired() ? "WIRED_PASS" : "FAILED_UNWIRED";
      if (site.wired()) {
        passed++;
      } else {
        failedNames.add(site.name());
      }
      System.out.printf("L097_PROD_SITE site=%s status=%s detail=%s%n", site.name(), status, site.detail());
    }
    System.out.printf(
        "L097_VERIFY_SUMMARY mode=verify-wired passed=%d/%d paranoidLeaks=%d level=%s%n",
        passed, sites.size(), leakCapture.leakCount(), ResourceLeakDetector.getLevel().name());
    if (!failedNames.isEmpty()) {
      System.err.println("L097_VERIFY_WIRED_FAILED sites=" + failedNames);
      System.exit(1);
    }
  }

  private static void verifyAllFourCapsules(LeakLogCapture leakCapture) throws Exception {
    warmupAllocator();
    long activeBefore = activeDirectAllocations();
    int leaksBefore = leakCapture.leakCount();
    AtomicInteger illegalRefCnt = new AtomicInteger();

    verifyByteBufReleaseCapsule(illegalRefCnt);
    verifyOutboundBackpressureCapsule();
    verifyWriteBatchDepthCapsule();
    verifyDirectMemoryTelemetryCapsule();

    triggerGcAndLeakProbe();
    long activeDelta = activeDirectAllocations() - activeBefore;
    int newLeaks = leakCapture.leakCount() - leaksBefore;

    System.out.printf(
        "L097_CAPSULE_AUDIT_PASS capsules=4/4 paranoidLeaks=%d illegalRefCnt=%d activeDirectAllocsDelta=%d%n",
        newLeaks, illegalRefCnt.get(), activeDelta);

    require(illegalRefCnt.get() == 0, "胶囊出现 IllegalReferenceCountException: " + illegalRefCnt.get());
    require(newLeaks == 0, "胶囊存在 PARANOID 泄漏: " + leakCapture.firstLeak());
    require(activeDelta <= 0L, "胶囊活跃直接内存净增量 > 0: " + activeDelta);
  }

  private static void verifyByteBufReleaseCapsule(AtomicInteger illegalRefCnt) {
    for (int i = 0; i < HOLDER_COUNT; i++) {
      EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
          L097_ByteBufReleaseGuard.safeAcceptInbound(ctx, msg, buf -> {
            throw new AssertionError("非 ByteBuf 不应进入回调");
          });
        }
      });
      ByteBuf inner = ALLOC.directBuffer(128);
      DefaultByteBufHolder holder = new DefaultByteBufHolder(inner);
      try {
        ch.writeInbound(holder);
        require(holder.refCnt() == 0 && inner.refCnt() == 0, "ByteBufReleaseGuard 未释放 Holder");
        require(!ch.isActive(), "ByteBufReleaseGuard 未关闭异常通道");
      } catch (IllegalReferenceCountException ex) {
        illegalRefCnt.incrementAndGet();
        throw ex;
      } finally {
        ch.finishAndReleaseAll();
      }
    }
    ByteBuf valid = ALLOC.directBuffer(32);
    boolean accepted = L097_ByteBufReleaseGuard.safeAcceptInbound(null, valid, buf -> {});
    require(accepted && valid.refCnt() == 0, "ByteBufReleaseGuard 未释放合法 ByteBuf");
  }

  private static void verifyOutboundBackpressureCapsule() throws Exception {
    BackpressureOutcome syncOutcome = runSlowConsumerLoopback(L097_OutboundBackpressureGuard::writeSyncFrame);
    require(!syncOutcome.channelStillActive(), "OutboundBackpressureGuard.writeSyncFrame 未在 512 KiB 断连");
    require(syncOutcome.peakPendingBytes() <= HARD_LIMIT_BYTES, "writeSyncFrame 峰值超 512 KiB");

    BackpressureOutcome encOutcome = runSlowConsumerLoopback((session, packet) -> {
      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
      session.enc().encodeInPlace(frame, FrameCodec.CRYPT_OFFSET, frame.length - FrameCodec.CRYPT_OFFSET);
      L097_OutboundBackpressureGuard.writeEncryptedFrame(session, frame);
    });
    require(!encOutcome.channelStillActive(), "OutboundBackpressureGuard.writeEncryptedFrame 未在 512 KiB 断连");
    require(encOutcome.peakPendingBytes() <= HARD_LIMIT_BYTES, "writeEncryptedFrame 峰值超 512 KiB");
  }

  private static void verifyWriteBatchDepthCapsule() {
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      var outer = L097_WriteBatchDepthGuard.open(ch);
      var inner = L097_WriteBatchDepthGuard.open(ch);
      boolean threw = false;
      try {
        outer.close();
      } catch (IllegalStateException expected) {
        threw = true;
      }
      inner.close();
      require(threw && L097_WriteBatchDepthGuard.activeDepth(ch) == 0, "WriteBatchDepthGuard 未自愈深度");
      int flushed = writeBatchAndDrain(ch);
      require(flushed == BATCH_PROBE_FRAMES, "WriteBatchDepthGuard 恢复后未立即冲刷: " + flushed);
      require(L097_OutboundBackpressureGuard.pendingOutboundBytes(ch) == 0L, "WriteBatchDepthGuard 存在滞留字节");
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyDirectMemoryTelemetryCapsule() {
    Map<String, Object> snap = L097_DirectMemoryTelemetryGuard.snapshot();
    for (String key : TELEMETRY_KEYS) {
      require(snap.get(key) != null, "DirectMemoryTelemetryGuard 缺字段: " + key);
    }
    require("PARANOID".equals(snap.get(L097_DirectMemoryTelemetryGuard.KEY_LEAK_DETECTOR_LEVEL)),
        "leak_detector_level 应为 PARANOID");
    long base = L097_DirectMemoryTelemetryGuard.activeDirectAllocations();
    List<ByteBuf> held = new ArrayList<>();
    try {
      for (int i = 0; i < 8; i++) {
        held.add(ALLOC.directBuffer(64));
      }
      long delta = L097_DirectMemoryTelemetryGuard.activeDirectAllocations() - base;
      require(delta == 8L, "DirectMemoryTelemetryGuard 活跃增量期望 +8，实际 +" + delta);
    } finally {
      for (ByteBuf buf : held) {
        buf.release();
      }
    }
  }

  private static List<SiteResult> probeAllFiveProductionSites(
      boolean strictVerify, LeakLogCapture leakCapture) throws Exception {
    List<SiteResult> results = new ArrayList<>(5);
    results.add(probeConnectionHandlerSite(strictVerify, leakCapture));
    results.add(probeReflectionBackpressureSite(
        "ChaosTowerPlanFiles.java:L238", ChaosTowerPlanFiles.class));
    results.add(probeReflectionBackpressureSite(
        "L025SyncChaosTowerGuard.java:L178", L025SyncChaosTowerGuard.class));
    results.add(probeWriteBatchScopeSite());
    results.add(probeRuntimeTelemetrySite());
    return results;
  }

  private static SiteResult probeConnectionHandlerSite(
      boolean strictVerify, LeakLogCapture leakCapture) throws Exception {
    long activeBefore = activeDirectAllocations();
    int leaksBefore = leakCapture.leakCount();
    int refCntPositive = 0;
    List<DefaultByteBufHolder> auditCleanup = strictVerify ? null : new ArrayList<>();

    for (int i = 0; i < HOLDER_COUNT; i++) {
      EmbeddedChannel ch = new EmbeddedChannel(createProductionConnectionHandler());
      ByteBuf inner = ALLOC.directBuffer(128);
      DefaultByteBufHolder holder = new DefaultByteBufHolder(inner);
      try {
        ch.writeInbound(holder);
      } catch (ClassCastException expectedUnwired) {
        // 未接线时 ConnectionHandler:L240 裸强转可能抛出 ClassCastException
      } finally {
        ch.close();
      }
      if (holder.refCnt() > 0) {
        refCntPositive++;
        if (auditCleanup != null) {
          auditCleanup.add(holder);
        }
      }
    }
    if (auditCleanup != null) {
      for (DefaultByteBufHolder holder : auditCleanup) {
        L097_ByteBufReleaseGuard.releaseSafely(holder);
      }
      String detail = String.format("iterations=%d refCntStillPositive=%d", HOLDER_COUNT, refCntPositive);
      return new SiteResult("ConnectionHandler.java:L240", refCntPositive == 0, detail);
    }
    triggerGcAndLeakProbe();
    long activeDelta = activeDirectAllocations() - activeBefore;
    int newLeaks = leakCapture.leakCount() - leaksBefore;
    boolean wired = refCntPositive == 0 && newLeaks == 0 && activeDelta <= 0L;
    String detail = String.format(
        "iterations=%d refCntStillPositive=%d paranoidLeaks=%d activeDirectAllocsDelta=%d",
        HOLDER_COUNT, refCntPositive, newLeaks, activeDelta);
    return new SiteResult("ConnectionHandler.java:L240", wired, detail);
  }

  private static SiteResult probeReflectionBackpressureSite(String siteName, Class<?> targetClass)
      throws Exception {
    Method writeSyncFrame = targetClass.getDeclaredMethod("writeSyncFrame", Session.class, Packet.class);
    writeSyncFrame.setAccessible(true);
    BackpressureOutcome outcome = runSlowConsumerLoopback((session, packet) -> {
      try {
        writeSyncFrame.invoke(null, session, packet);
      } catch (InvocationTargetException ex) {
        Throwable cause = ex.getCause();
        if (cause instanceof RuntimeException runtime) {
          throw runtime;
        }
        throw new IllegalStateException("反射调用 " + siteName + " 失败", cause);
      } catch (IllegalAccessException ex) {
        throw new IllegalStateException("反射访问 " + siteName + " 失败", ex);
      }
    });
    boolean wired = !outcome.channelStillActive() && outcome.peakPendingBytes() <= HARD_LIMIT_BYTES;
    String detail = String.format(
        "peakPendingBytes=%d limit=%d channelStillActive=%s",
        outcome.peakPendingBytes(), HARD_LIMIT_BYTES, outcome.channelStillActive());
    return new SiteResult(siteName, wired, detail);
  }

  private static SiteResult probeWriteBatchScopeSite() {
    EmbeddedChannel ch = new EmbeddedChannel();
    try {
      WriteBatchScope outer = WriteBatchScope.open(ch);
      WriteBatchScope inner = WriteBatchScope.open(ch);
      boolean outOfOrderThrew = false;
      try {
        outer.close();
      } catch (IllegalStateException expected) {
        outOfOrderThrew = true;
      }
      try {
        inner.close();
      } catch (IllegalStateException expectedAfterRecovery) {
        // 接线后 outer.close() 已归零 depth，inner.close() 命中乱序保护属预期行为
      }
      int flushedImmediately = writeBatchAndDrain(ch);
      long trappedBytes = L097_OutboundBackpressureGuard.pendingOutboundBytes(ch);
      boolean wired = outOfOrderThrew && flushedImmediately == BATCH_PROBE_FRAMES && trappedBytes == 0L;
      String detail = String.format(
          "outOfOrderThrew=%s flushedImmediately=%d/%d trappedPendingOutboundBytes=%d",
          outOfOrderThrew, flushedImmediately, BATCH_PROBE_FRAMES, trappedBytes);
      return new SiteResult("WriteBatchScope.java:L269", wired, detail);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static SiteResult probeRuntimeTelemetrySite() {
    Map<String, Object> snap = RuntimeTelemetry.snapshot();
    int present = 0;
    for (String key : TELEMETRY_KEYS) {
      if (snap.get(key) != null) {
        present++;
      }
    }
    Object level = snap.get(L097_DirectMemoryTelemetryGuard.KEY_LEAK_DETECTOR_LEVEL);
    boolean wired = present == TELEMETRY_KEYS.length && "PARANOID".equals(level);
    String detail = String.format(
        "presentKeys=%d/%d leakDetectorLevel=%s", present, TELEMETRY_KEYS.length, String.valueOf(level));
    return new SiteResult("RuntimeTelemetry.java:L174", wired, detail);
  }

  private static BackpressureOutcome runSlowConsumerLoopback(FrameWriter writer) throws Exception {
    EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    EventLoopGroup worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    EventLoopGroup clientGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    try {
      AtomicReference<Channel> serverRef = new AtomicReference<>();
      CountDownLatch accepted = new CountDownLatch(1);
      Channel serverBind = bindLoopbackServer(boss, worker, serverRef, accepted);
      int port = ((InetSocketAddress) serverBind.localAddress()).getPort();
      Channel client = connectSlowClient(clientGroup, port);
      require(accepted.await(5, TimeUnit.SECONDS), "回环建连超时");

      Channel srvCh = serverRef.get();
      Session session = new Session("l097-audit", srvCh, Stage.GAME);
      session.enableCrypt(33, 33);
      Packet packet = new Packet(ChaosTower.OP_SYNC_CHAOS_TOWER, filledBytes(SLOW_BODY_BYTES, (byte) 0x5A));
      AtomicLong peakPending = new AtomicLong();
      AtomicBoolean stillActive = new AtomicBoolean(true);
      CountDownLatch done = new CountDownLatch(1);

      srvCh.eventLoop().execute(() -> {
        for (int i = 0; i < SLOW_FRAME_COUNT; i++) {
          writer.write(session, packet);
          long pending = L097_OutboundBackpressureGuard.pendingOutboundBytes(srvCh);
          peakPending.accumulateAndGet(pending, Math::max);
        }
        stillActive.set(srvCh.isActive());
        done.countDown();
      });

      require(done.await(5, TimeUnit.SECONDS), "慢消费回环发送超时");
      srvCh.closeFuture().await(200, TimeUnit.MILLISECONDS);
      boolean activeResult = srvCh.isActive() && stillActive.get();
      client.close().syncUninterruptibly();
      srvCh.close().syncUninterruptibly();
      serverBind.close().syncUninterruptibly();
      return new BackpressureOutcome(peakPending.get(), activeResult);
    } finally {
      shutdownGroups(clientGroup, worker, boss);
    }
  }

  private static Channel bindLoopbackServer(
      EventLoopGroup boss, EventLoopGroup worker, AtomicReference<Channel> serverRef, CountDownLatch accepted) {
    return new ServerBootstrap()
        .group(boss, worker)
        .channel(NioServerSocketChannel.class)
        .childOption(ChannelOption.ALLOCATOR, ALLOC)
        .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, SERVER_WATERMARK)
        .childOption(ChannelOption.SO_SNDBUF, 16 * 1024)
        .childHandler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {
            serverRef.set(ch);
            accepted.countDown();
          }
        })
        .bind(new InetSocketAddress("127.0.0.1", 0))
        .syncUninterruptibly()
        .channel();
  }

  private static Channel connectSlowClient(EventLoopGroup clientGroup, int port) {
    return new Bootstrap()
        .group(clientGroup)
        .channel(NioSocketChannel.class)
        .option(ChannelOption.ALLOCATOR, ALLOC)
        .option(ChannelOption.AUTO_READ, false)
        .option(ChannelOption.SO_RCVBUF, 16 * 1024)
        .handler(new ChannelInitializer<SocketChannel>() {
          @Override
          protected void initChannel(SocketChannel ch) {}
        })
        .connect(new InetSocketAddress("127.0.0.1", port))
        .syncUninterruptibly()
        .channel();
  }

  private static int writeBatchAndDrain(EmbeddedChannel ch) {
    int flushed = 0;
    for (int i = 0; i < BATCH_PROBE_FRAMES; i++) {
      WriteBatchScope.write(ch, filledBytes(BATCH_FRAME_BYTES, (byte) (i + 1)));
      for (ByteBuf buf; (buf = ch.readOutbound()) != null; ) {
        try {
          flushed++;
        } finally {
          buf.release();
        }
      }
    }
    return flushed;
  }

  private static ConnectionHandler createProductionConnectionHandler() throws Exception {
    Constructor<ConnectionHandler> ctor = ConnectionHandler.class.getDeclaredConstructor(
        SessionManager.class, FrameCodec.class, OpcodeRegistry.class, Stage.class, StageHandler.class);
    ctor.setAccessible(true);
    return ctor.newInstance(
        new SessionManager(),
        new FrameCodec(FrameCodec.Mode.FRAMED, 256),
        new OpcodeRegistry(),
        Stage.GAME,
        new NoopStageHandler());
  }

  private static void warmupAllocator() {
    ByteBuf warm = ALLOC.directBuffer(64);
    warm.release();
  }

  private static long activeDirectAllocations() {
    ALLOC.trimCurrentThreadCache();
    return L097_DirectMemoryTelemetryGuard.activeDirectAllocations();
  }

  private static void triggerGcAndLeakProbe() {
    for (int i = 0; i < 6; i++) {
      System.gc();
      ByteBuf probe = ALLOC.directBuffer(16);
      probe.release();
      try {
        Thread.sleep(25L);
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        return;
      }
    }
  }

  private static byte[] filledBytes(int len, byte value) {
    byte[] data = new byte[len];
    Arrays.fill(data, value);
    return data;
  }

  private static void shutdownGroups(EventLoopGroup... groups) {
    for (EventLoopGroup group : groups) {
      if (group != null) {
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
      }
    }
  }

  private static LeakLogCapture attachLeakCapture() {
    Logger detectorLogger = (Logger) LoggerFactory.getLogger(ResourceLeakDetector.class);
    LeakLogCapture appender = new LeakLogCapture();
    appender.start();
    detectorLogger.addAppender(appender);
    return appender;
  }

  private static void detachLeakCapture(LeakLogCapture appender) {
    Logger detectorLogger = (Logger) LoggerFactory.getLogger(ResourceLeakDetector.class);
    detectorLogger.detachAppender(appender);
    appender.stop();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  @FunctionalInterface
  private interface FrameWriter {
    void write(Session session, Packet packet);
  }

  private record BackpressureOutcome(long peakPendingBytes, boolean channelStillActive) {}

  private record SiteResult(String name, boolean wired, String detail) {}

  private static final class LeakLogCapture extends AppenderBase<ILoggingEvent> {
    private final List<String> leaks = new CopyOnWriteArrayList<>();

    @Override
    protected void append(ILoggingEvent event) {
      if (event.getLevel().isGreaterOrEqual(Level.ERROR)) {
        String msg = event.getFormattedMessage();
        if (msg != null && msg.contains("LEAK:")) {
          this.leaks.add(msg);
        }
      }
    }

    int leakCount() {
      return this.leaks.size();
    }

    String firstLeak() {
      return this.leaks.isEmpty() ? "" : this.leaks.get(0);
    }
  }

  private static final class NoopStageHandler implements StageHandler {
    @Override
    public Stage stage() {
      return Stage.GAME;
    }

    @Override
    public void onConnect(Session clientSession) {}

    @Override
    public void onPacket(Session clientSession, Packet packet) {}
  }
}
