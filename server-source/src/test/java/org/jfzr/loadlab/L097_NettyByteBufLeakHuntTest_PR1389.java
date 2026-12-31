// 【模块职责】在 Netty PARANOID 泄漏检测级别下对 L097_ByteBufReleaseGuard 执行 50,000 帧与非 ByteBuf 回归压测。
// 【上游入口与下游输出】命令行直接运行 main；挂载 Logback 泄漏捕获器，验证防线胶囊在合法/畸形/异常场景下零泄漏。
// 【线程模型与不变量】单进程同步驱动 EmbeddedChannel，保留 PooledByteBufAllocator 默认池化分配，断言 refCnt 与直接内存增量归零。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持默认模式严格零泄漏；追加 `--reproduce-baseline` 可按需复现存量 ConnectionHandler Probe 1。
package org.jfzr.loadlab;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.DefaultByteBufHolder;
import io.netty.buffer.PoolArenaMetric;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.IllegalReferenceCountException;
import io.netty.util.ResourceLeakDetector;
import java.lang.reflect.Constructor;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.handler.StageHandler;
import org.jfzr.net.ConnectionHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L097_ByteBufReleaseGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class L097_NettyByteBufLeakHuntTest_PR1389 {
  private static final int MATRIX_FRAME_COUNT = 50_000;
  private static final int HOLDER_INJECTION_COUNT = 20;
  private static final PooledByteBufAllocator ALLOC = PooledByteBufAllocator.DEFAULT;

  private L097_NettyByteBufLeakHuntTest_PR1389() {}

  public static void main(String[] args) throws Exception {
    ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID);
    require(
        ResourceLeakDetector.getLevel() == ResourceLeakDetector.Level.PARANOID,
        "ResourceLeakDetector 必须处于 PARANOID 级别");

    LeakLogCapture leakCapture = attachLeakCapture();
    try {
      if (hasFlag(args, "--reproduce-baseline")) {
        reproduceBaselineProbe1(leakCapture);
        return;
      }
      runFullGuardedSuite(leakCapture);
    } finally {
      detachLeakCapture(leakCapture);
    }
  }

  private static void runFullGuardedSuite(LeakLogCapture leakCapture) {
    long baselineActive = measureActiveDirectAllocations();
    AtomicInteger illegalRefCntCount = new AtomicInteger();

    run50kFrameMatrix(illegalRefCntCount);
    runDefaultByteBufHolderInjection(illegalRefCntCount);
    runAsByteBufOrReleaseChecks(illegalRefCntCount);
    runEdgeCases(illegalRefCntCount);

    triggerGcAndLeakProbe();
    long afterActive = measureActiveDirectAllocations();
    long activeDelta = afterActive - baselineActive;
    int leaks = leakCapture.leakCount();

    System.out.printf(
        "L097_GUARD_SUITE_OK frames=%d holders=%d paranoidLeaksCaptured=%d"
            + " illegalRefCntExceptions=%d activeDirectAllocsDelta=%d%n",
        MATRIX_FRAME_COUNT, HOLDER_INJECTION_COUNT, leaks, illegalRefCntCount.get(), activeDelta);

    require(illegalRefCntCount.get() == 0, "出现 IllegalReferenceCountException: " + illegalRefCntCount.get());
    require(leaks == 0, "PARANOID 捕获到 ByteBuf 泄漏: " + leaks + " | " + leakCapture.firstLeak());
    require(activeDelta <= 0, "activeDirectAllocations 净增量 > 0: delta=" + activeDelta);
  }

  private static void run50kFrameMatrix(AtomicInteger illegalRefCntCount) {
    AtomicInteger consumed = new AtomicInteger();
    EmbeddedChannel channel = newGuardedChannel(buf -> {
      int readable = buf.readableBytes();
      if (readable > 0) {
        byte[] bytes = new byte[readable];
        buf.readBytes(bytes);
        FrameCodec.validate(bytes, bytes.length);
      }
      consumed.incrementAndGet();
    });
    try {
      for (int i = 0; i < MATRIX_FRAME_COUNT; i++) {
        ByteBuf directBuf = buildMatrixFrame(i);
        try {
          channel.writeInbound(directBuf);
        } catch (IllegalReferenceCountException ex) {
          illegalRefCntCount.incrementAndGet();
          throw ex;
        }
        require(directBuf.refCnt() == 0, "第 " + i + " 帧未释放: refCnt=" + directBuf.refCnt());
      }
      require(consumed.get() == MATRIX_FRAME_COUNT, "消费帧数不匹配: " + consumed.get());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static ByteBuf buildMatrixFrame(int index) {
    int variant = index % 6;
    byte[] payload = switch (variant) {
      case 0 -> FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
      case 1 -> FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x1000 + (index & 0xFF), new byte[32]);
      case 2 -> new byte[] {0x02, 0x00, (byte) 0xE0, 0x55, 0x01, 0x00}; // LEN_TOO_SMALL
      case 3 -> new byte[] {0x10, 0x00, 0x11, 0x22, 0x33, 0x44}; // UNKNOWN_STREAM
      case 4 -> new byte[] {0x20, 0x00, (byte) 0xE0, 0x55, 0x01}; // NEED_MORE / truncated
      default -> new byte[0]; // 0-byte ByteBuf
    };
    ByteBuf buf = ALLOC.directBuffer(Math.max(16, payload.length));
    if (payload.length > 0) {
      buf.writeBytes(payload);
    }
    return buf;
  }

  private static void runDefaultByteBufHolderInjection(AtomicInteger illegalRefCntCount) {
    for (int i = 0; i < HOLDER_INJECTION_COUNT; i++) {
      AtomicInteger handlerInvoked = new AtomicInteger();
      EmbeddedChannel channel = newGuardedChannel(buf -> handlerInvoked.incrementAndGet());
      ByteBuf inner = ALLOC.directBuffer(128);
      inner.writeZero(64);
      DefaultByteBufHolder holder = new DefaultByteBufHolder(inner);
      try {
        channel.writeInbound(holder);
        require(handlerInvoked.get() == 0, "非 ByteBuf 消息不应进入业务回调");
        require(holder.refCnt() == 0, "DefaultByteBufHolder 未释放: refCnt=" + holder.refCnt());
        require(inner.refCnt() == 0, "底层 PooledDirectByteBuf 未释放: refCnt=" + inner.refCnt());
        require(!channel.isActive(), "收到非 ByteBuf 后异常通道未关闭");
      } catch (IllegalReferenceCountException ex) {
        illegalRefCntCount.incrementAndGet();
        throw ex;
      } finally {
        channel.finishAndReleaseAll();
      }
    }
  }

  private static void runAsByteBufOrReleaseChecks(AtomicInteger illegalRefCntCount) {
    ByteBuf valid = ALLOC.directBuffer(32);
    try {
      ByteBuf accepted = L097_ByteBufReleaseGuard.asByteBufOrRelease(valid);
      require(accepted == valid && accepted.refCnt() == 1, "合法 ByteBuf 应原样返回且保持 refCnt=1");
    } finally {
      L097_ByteBufReleaseGuard.releaseSafely(valid);
      require(valid.refCnt() == 0, "合法 ByteBuf 最终应归零");
    }

    ByteBuf inner = ALLOC.directBuffer(64);
    DefaultByteBufHolder holder = new DefaultByteBufHolder(inner);
    try {
      ByteBuf rejected = L097_ByteBufReleaseGuard.asByteBufOrRelease(holder);
      require(rejected == null, "非 ByteBuf 应返回 null");
      require(holder.refCnt() == 0 && inner.refCnt() == 0, "asByteBufOrRelease 必须立即释放非 ByteBuf");
    } catch (IllegalReferenceCountException ex) {
      illegalRefCntCount.incrementAndGet();
      throw ex;
    }
  }

  private static void runEdgeCases(AtomicInteger illegalRefCntCount) {
    testNullAndPojo(illegalRefCntCount);
    testAlreadyReleasedObjects(illegalRefCntCount);
    testHandlerThrowsExceptionAndError(illegalRefCntCount);
  }

  private static void testNullAndPojo(AtomicInteger illegalRefCntCount) {
    EmbeddedChannel nullChannel = newGuardedChannel(buf -> {
      throw new AssertionError("null 消息不应进入回调");
    });
    try {
      boolean acceptedNull = L097_ByteBufReleaseGuard.safeAcceptInbound(
          nullChannel.pipeline().firstContext(), null, buf -> {});
      require(!acceptedNull && !nullChannel.isActive(), "null 消息应被拦截并关闭通道");
    } catch (IllegalReferenceCountException ex) {
      illegalRefCntCount.incrementAndGet();
      throw ex;
    } finally {
      nullChannel.finishAndReleaseAll();
    }

    EmbeddedChannel pojoChannel = newGuardedChannel(buf -> {
      throw new AssertionError("POJO 消息不应进入回调");
    });
    try {
      pojoChannel.writeInbound("plain-non-refcounted-pojo");
      require(!pojoChannel.isActive(), "非 ReferenceCounted POJO 应被拦截并关闭通道");
    } catch (IllegalReferenceCountException ex) {
      illegalRefCntCount.incrementAndGet();
      throw ex;
    } finally {
      pojoChannel.finishAndReleaseAll();
    }
  }

  private static void testAlreadyReleasedObjects(AtomicInteger illegalRefCntCount) {
    ByteBuf releasedBuf = ALLOC.directBuffer(32);
    releasedBuf.release();
    require(releasedBuf.refCnt() == 0, "预释放 ByteBuf 应为 refCnt=0");

    ByteBuf releasedInner = ALLOC.directBuffer(32);
    DefaultByteBufHolder releasedHolder = new DefaultByteBufHolder(releasedInner);
    releasedHolder.release();
    require(releasedHolder.refCnt() == 0, "预释放 Holder 应为 refCnt=0");

    try {
      boolean acceptedBuf = L097_ByteBufReleaseGuard.safeAcceptInbound(null, releasedBuf, buf -> {
        throw new AssertionError("refCnt=0 的 ByteBuf 不应进入回调");
      });
      boolean acceptedHolder = L097_ByteBufReleaseGuard.safeAcceptInbound(null, releasedHolder, buf -> {});
      require(!acceptedBuf && !acceptedHolder, "已释放对象应安全返回 false");
      require(L097_ByteBufReleaseGuard.asByteBufOrRelease(releasedBuf) == null, "已释放 ByteBuf 应返回 null");
    } catch (IllegalReferenceCountException ex) {
      illegalRefCntCount.incrementAndGet();
      throw ex;
    }
  }

  private static void testHandlerThrowsExceptionAndError(AtomicInteger illegalRefCntCount) {
    ByteBuf exBuf = ALLOC.directBuffer(32);
    boolean caughtRuntime = false;
    try {
      L097_ByteBufReleaseGuard.safeAcceptInbound(null, exBuf, buf -> {
        throw new IllegalArgumentException("synthetic-runtime-failure");
      });
    } catch (IllegalReferenceCountException ex) {
      illegalRefCntCount.incrementAndGet();
      throw ex;
    } catch (IllegalArgumentException expected) {
      caughtRuntime = true;
    }
    require(caughtRuntime && exBuf.refCnt() == 0, "RuntimeException 抛出后仍须释放 ByteBuf");

    ByteBuf errBuf = ALLOC.directBuffer(32);
    boolean caughtError = false;
    try {
      L097_ByteBufReleaseGuard.safeAcceptInbound(null, errBuf, buf -> {
        throw new AssertionError("synthetic-error-failure");
      });
    } catch (AssertionError expected) {
      caughtError = true;
    } catch (IllegalReferenceCountException ex) {
      illegalRefCntCount.incrementAndGet();
      throw ex;
    }
    require(caughtError && errBuf.refCnt() == 0, "Error 抛出后仍须释放 ByteBuf");
  }

  private static void reproduceBaselineProbe1(LeakLogCapture leakCapture) throws Exception {
    long baselineActive = measureActiveDirectAllocations();
    int leakedHolders = 0;
    int iterations = 10;
    for (int i = 0; i < iterations; i++) {
      EmbeddedChannel channel = new EmbeddedChannel(createBaselineConnectionHandler());
      ByteBuf inner = ALLOC.directBuffer(128);
      DefaultByteBufHolder holder = new DefaultByteBufHolder(inner);
      try {
        channel.writeInbound(holder);
      } catch (ClassCastException expected) {
        // 存量 ConnectionHandler.java:124 在 try-finally 之前强转触发 ClassCastException
      }
      if (holder.refCnt() > 0) {
        leakedHolders++;
      }
      channel.close();
    }
    triggerGcAndLeakProbe();
    long activeDelta = measureActiveDirectAllocations() - baselineActive;
    System.out.printf(
        "BASELINE_PROBE1_REPRO iterations=%d refCntStillPositive=%d paranoidLeaksCaptured=%d"
            + " activeDirectAllocsDelta=%d%n",
        iterations, leakedHolders, leakCapture.leakCount(), activeDelta);
    if (!leakCapture.firstLeak().isEmpty()) {
      System.out.println(leakCapture.firstLeak());
    }
  }

  private static ConnectionHandler createBaselineConnectionHandler() throws Exception {
    Constructor<ConnectionHandler> ctor =
        ConnectionHandler.class.getDeclaredConstructor(
            SessionManager.class,
            FrameCodec.class,
            OpcodeRegistry.class,
            Stage.class,
            StageHandler.class);
    ctor.setAccessible(true);
    return ctor.newInstance(
        new SessionManager(),
        new FrameCodec(FrameCodec.Mode.FRAMED, 256),
        new OpcodeRegistry(),
        Stage.GAME,
        new NoopStageHandler());
  }

  private static EmbeddedChannel newGuardedChannel(java.util.function.Consumer<ByteBuf> consumer) {
    return new EmbeddedChannel(
        new ChannelInboundHandlerAdapter() {
          @Override
          public void channelRead(ChannelHandlerContext ctx, Object msg) {
            L097_ByteBufReleaseGuard.safeAcceptInbound(ctx, msg, consumer);
          }
        });
  }

  private static long measureActiveDirectAllocations() {
    ALLOC.trimCurrentThreadCache();
    long total = 0L;
    for (PoolArenaMetric arena : ALLOC.metric().directArenas()) {
      total += arena.numActiveAllocations();
    }
    return total;
  }

  private static void triggerGcAndLeakProbe() {
    for (int i = 0; i < 6; i++) {
      System.gc();
      ByteBuf probe = ALLOC.directBuffer(16);
      probe.release();
      try {
        Thread.sleep(25L);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
        return;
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

  private static boolean hasFlag(String[] args, String flag) {
    if (args == null) {
      return false;
    }
    for (String arg : args) {
      if (flag.equals(arg)) {
        return true;
      }
    }
    return false;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static final class LeakLogCapture extends AppenderBase<ILoggingEvent> {
    private final List<String> leakMessages = new CopyOnWriteArrayList<>();

    @Override
    protected void append(ILoggingEvent event) {
      if (event.getLevel().isGreaterOrEqual(Level.ERROR)) {
        String formatted = event.getFormattedMessage();
        if (formatted != null && formatted.contains("LEAK:")) {
          this.leakMessages.add(formatted);
        }
      }
    }

    int leakCount() {
      return this.leakMessages.size();
    }

    String firstLeak() {
      return this.leakMessages.isEmpty() ? "" : this.leakMessages.get(0);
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
