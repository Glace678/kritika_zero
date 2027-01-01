// 【模块职责】L094 安全下行同步投递胶囊回归与停服竞态压测套件。
// 【上游入口与下游输出】独立可执行 main 与 runAll 入口，验证 L094_SafeOutboundSyncGuard、WriteBatchScope 与 S-box 密流一致性。
// 【线程模型与不变量】每次用例使用独立通道与本地 EventLoopGroup 并在 finally 彻底释放，不依赖外部端口或全局状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 L094_SafeOutboundSyncGuard 或 WriteBatchScope 后须重跑本套件并保持 0 退出码。

package org.jfzr.loadlab;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoop;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.util.ReferenceCountUtil;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.net.WriteBatchScope;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L094_SafeOutboundSyncGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Live-fire regression and shutdown-race stress suite for {@link L094_SafeOutboundSyncGuard}.
 *
 * <p>Verifies:
 * <ol>
 *   <li>Normal sync delivery creates and traverses {@link WriteBatchScope} with wire-identical
 *       S-box ciphertext.
 *   <li>Shutdown EventLoop and concurrent shutdown-race calls return {@code false} with 0 uncaught
 *       {@link RejectedExecutionException}.
 *   <li>Weak-network outbound write failure triggers {@link WriteBatchScope}'s {@code WRITE_RESULT}
 *       channel closure to prevent S-box stream desynchronization.
 *   <li>Channel closing while a cross-thread task is queued skips encryption and preserves S-box
 *       counter state.
 * </ol>
 */
public final class L094_SafeOutboundSyncTest {
  private static final int TEST_OPCODE = 0x6242;
  private static final int TEST_ENC_KEY = 17;
  private static final int TEST_DEC_KEY = 29;
  private static int assertions;

  private L094_SafeOutboundSyncTest() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS L094_SafeOutboundSyncTest (" + assertions + " assertions)");
  }

  public static void runAll() throws Exception {
    assertions = 0;
    testNormalDeliveryCreatesWriteBatchScopeAndMatchesSboxWire();
    testCrossThreadDeliveryRoutesThroughWriteBatchScope();
    testShutdownEventLoopReturnsFalseWithZeroRejectedException();
    testToctouRejectedExecutionExceptionIsCaught();
    testConcurrentShutdownRaceStressZeroUncaughtExceptions();
    testWeakNetworkWriteFailureClosesChannelAndProtectsSbox();
    testChannelClosedWhileQueuedSkipsEncryptionAndProtectsSbox();
    testNullAndInactiveEdgeCases();
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L094_SafeOutboundSyncTest assertion failed: " + label);
    }
  }

  private static Packet samplePacket(int seed) {
    byte[] body = new byte[32];
    for (int i = 0; i < body.length; i++) {
      body[i] = (byte) ((seed * 31 + i) & 0xFF);
    }
    return new Packet(TEST_OPCODE, body);
  }

  private static byte[] readSingleOutbound(EmbeddedChannel channel) {
    ByteBuf buf = channel.readOutbound();
    check(buf != null, "expected non-null outbound ByteBuf");
    try {
      byte[] bytes = new byte[buf.readableBytes()];
      buf.readBytes(bytes);
      return bytes;
    } finally {
      buf.release();
    }
  }

  private static void testNormalDeliveryCreatesWriteBatchScopeAndMatchesSboxWire() {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("l094-sync-normal", channel, Stage.GAME);
      session.enableCrypt(TEST_ENC_KEY, TEST_DEC_KEY);
      Packet packet = samplePacket(1);

      check(
          WriteBatchScope.counts(channel).frames() == 0,
          "WriteBatchScope frame count must start at 0");

      boolean delivered =
          L094_SafeOutboundSyncGuard.deliverSyncPacket(
              session, packet, FrameCodec.HASH_NETSTREAM);
      check(delivered, "normal in-loop delivery must return true");

      WriteBatchScope.Counts counts = WriteBatchScope.counts(channel);
      check(counts.frames() == 1, "WriteBatchScope must record 1 frame");
      check(counts.flushes() == 1, "WriteBatchScope must record 1 flush");

      byte[] wire = readSingleOutbound(channel);
      byte[] expectedPlain =
          FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
      check(wire.length == expectedPlain.length, "wire frame length must match plaintext length");
      check(!Arrays.equals(wire, expectedPlain), "S-box encrypted wire must differ from plaintext");
      check(session.sentBytes() == wire.length, "session sentBytes must match wire length");

      SboxCryptor clientDec = SboxCryptor.forClientUplink(TEST_DEC_KEY);
      clientDec.decodeInPlace(wire, FrameCodec.CRYPT_OFFSET, wire.length - FrameCodec.CRYPT_OFFSET);
      check(
          Arrays.equals(wire, expectedPlain),
          "decrypted wire frame must match FrameCodec.packetBuffer byte-for-byte");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void testCrossThreadDeliveryRoutesThroughWriteBatchScope() throws Exception {
    LocalChannelPair pair = LocalChannelPair.open();
    try {
      Session session = new Session("l094-sync-cross", pair.serverSide, Stage.GAME);
      session.enableCrypt(TEST_ENC_KEY, TEST_DEC_KEY);
      Packet packet = samplePacket(2);

      CountDownLatch receivedLatch = new CountDownLatch(1);
      AtomicReference<byte[]> receivedWire = new AtomicReference<>();
      pair.clientSide
          .pipeline()
          .addLast(
              new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                  ByteBuf buf = (ByteBuf) msg;
                  try {
                    byte[] data = new byte[buf.readableBytes()];
                    buf.readBytes(data);
                    receivedWire.set(data);
                    receivedLatch.countDown();
                  } finally {
                    buf.release();
                  }
                }
              });

      boolean scheduled =
          L094_SafeOutboundSyncGuard.deliverSyncPacket(
              session, packet, FrameCodec.HASH_NETSTREAM);
      check(scheduled, "cross-thread delivery must return true when scheduled");
      check(
          receivedLatch.await(5, TimeUnit.SECONDS),
          "client side must receive cross-thread sync frame within 5s");

      WriteBatchScope.Counts counts =
          pair.serverSide
              .eventLoop()
              .submit(() -> WriteBatchScope.counts(pair.serverSide))
              .get(5, TimeUnit.SECONDS);
      check(counts.frames() == 1, "cross-thread delivery must traverse WriteBatchScope");
      check(counts.flushes() == 1, "cross-thread delivery must flush through WriteBatchScope");

      byte[] wire = receivedWire.get();
      byte[] expectedPlain =
          FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, packet.opcode(), packet.body());
      SboxCryptor clientDec = SboxCryptor.forClientUplink(TEST_DEC_KEY);
      clientDec.decodeInPlace(wire, FrameCodec.CRYPT_OFFSET, wire.length - FrameCodec.CRYPT_OFFSET);
      check(
          Arrays.equals(wire, expectedPlain),
          "cross-thread decrypted frame must match FrameCodec.packetBuffer");
    } finally {
      pair.close();
    }
  }

  private static void testShutdownEventLoopReturnsFalseWithZeroRejectedException() throws Exception {
    DefaultEventLoopGroup shuttingDownGroup = new DefaultEventLoopGroup(1);
    EventLoop closedLoop = shuttingDownGroup.next();
    shuttingDownGroup.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).sync();
    check(closedLoop.isShuttingDown(), "test EventLoop must report isShuttingDown() == true");

    Channel activeChannelOnClosedLoop = proxyActiveChannel(closedLoop);
    Session session = new Session("l094-sync-closed-loop", activeChannelOnClosedLoop, Stage.GAME);
    session.enableCrypt(TEST_ENC_KEY, TEST_DEC_KEY);
    SboxCryptor enc = (SboxCryptor) session.enc();
    long counterBefore = enc.counter();

    boolean result =
        L094_SafeOutboundSyncGuard.deliverSyncPacket(
            session, samplePacket(3), FrameCodec.HASH_NETSTREAM);
    check(!result, "deliverSyncPacket must return false when EventLoop is shutting down");
    check(
        enc.counter() == counterBefore,
        "S-box counter must not advance when EventLoop is shutting down");
    check(session.sentBytes() == 0L, "sentBytes must remain 0 when EventLoop is shutting down");
  }

  private static void testToctouRejectedExecutionExceptionIsCaught() {
    EventLoop rejectingLoop =
        (EventLoop)
            Proxy.newProxyInstance(
                EventLoop.class.getClassLoader(),
                new Class<?>[] {EventLoop.class},
                (proxy, method, args) -> {
                  String name = method.getName();
                  if ("isShuttingDown".equals(name) || "inEventLoop".equals(name)) {
                    return false;
                  }
                  if ("execute".equals(name)) {
                    throw new RejectedExecutionException("simulated TOCTOU EventLoop shutdown");
                  }
                  return defaultValue(method.getReturnType());
                });

    Channel channel = proxyActiveChannel(rejectingLoop);
    Session session = new Session("l094-sync-toctou", channel, Stage.GAME);
    session.enableCrypt(TEST_ENC_KEY, TEST_DEC_KEY);
    SboxCryptor enc = (SboxCryptor) session.enc();
    long counterBefore = enc.counter();

    boolean result =
        L094_SafeOutboundSyncGuard.deliverSyncPacket(
            session, samplePacket(4), FrameCodec.HASH_NETSTREAM);
    check(!result, "TOCTOU RejectedExecutionException must be caught and return false");
    check(
        enc.counter() == counterBefore,
        "S-box counter must not advance on RejectedExecutionException");
  }

  private static void testConcurrentShutdownRaceStressZeroUncaughtExceptions() throws Exception {
    int rounds = 12;
    int workersPerRound = 8;
    int callsPerWorker = 80;
    AtomicInteger uncaughtExceptions = new AtomicInteger();
    AtomicInteger postShutdownAccepted = new AtomicInteger();

    for (int round = 0; round < rounds; round++) {
      LocalChannelPair pair = LocalChannelPair.open();
      Session session = new Session("l094-race-" + round, pair.serverSide, Stage.GAME);
      session.enableCrypt(TEST_ENC_KEY, TEST_DEC_KEY);
      Packet packet = samplePacket(100 + round);

      CountDownLatch startGate = new CountDownLatch(1);
      ExecutorService workers = Executors.newFixedThreadPool(workersPerRound);
      try {
        Future<?>[] futures = new Future<?>[workersPerRound];
        for (int w = 0; w < workersPerRound; w++) {
          futures[w] =
              workers.submit(
                  () -> {
                    try {
                      startGate.await(5, TimeUnit.SECONDS);
                      for (int i = 0; i < callsPerWorker; i++) {
                        L094_SafeOutboundSyncGuard.deliverSyncPacket(
                            session, packet, FrameCodec.HASH_NETSTREAM);
                      }
                    } catch (Throwable failure) {
                      uncaughtExceptions.incrementAndGet();
                    }
                  });
        }

        startGate.countDown();
        Thread.yield();
        pair.group.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).sync();

        for (Future<?> future : futures) {
          future.get(10, TimeUnit.SECONDS);
        }

        if (L094_SafeOutboundSyncGuard.deliverSyncPacket(
            session, packet, FrameCodec.HASH_NETSTREAM)) {
          postShutdownAccepted.incrementAndGet();
        }
      } finally {
        workers.shutdownNow();
        pair.close();
      }
    }

    check(
        uncaughtExceptions.get() == 0,
        "concurrent shutdown race stress must produce 0 uncaught exceptions");
    check(
        postShutdownAccepted.get() == 0,
        "post-shutdown deliverSyncPacket calls must always return false");
  }

  private static void testWeakNetworkWriteFailureClosesChannelAndProtectsSbox() {
    EmbeddedChannel failingChannel =
        new EmbeddedChannel(
            new ChannelOutboundHandlerAdapter() {
              @Override
              public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                ReferenceCountUtil.release(msg);
                promise.setFailure(new IllegalStateException("simulated weak-network write failure"));
              }
            });
    try {
      Session session = new Session("l094-sync-weak-net", failingChannel, Stage.GAME);
      session.enableCrypt(TEST_ENC_KEY, TEST_DEC_KEY);
      SboxCryptor enc = (SboxCryptor) session.enc();

      boolean firstResult =
          L094_SafeOutboundSyncGuard.deliverSyncPacket(
              session, samplePacket(5), FrameCodec.HASH_NETSTREAM);
      failingChannel.runPendingTasks();

      check(firstResult, "initial write attempt should invoke WriteBatchScope.write");
      check(
          !failingChannel.isActive(),
          "WriteBatchScope WRITE_RESULT listener must immediately close channel on write failure");

      long counterAfterFailure = enc.counter();
      boolean secondResult =
          L094_SafeOutboundSyncGuard.deliverSyncPacket(
              session, samplePacket(6), FrameCodec.HASH_NETSTREAM);
      check(!secondResult, "subsequent delivery on closed channel must return false");
      check(
          enc.counter() == counterAfterFailure,
          "S-box counter must not advance after channel is closed by write failure");
    } finally {
      failingChannel.finishAndReleaseAll();
    }
  }

  private static void testChannelClosedWhileQueuedSkipsEncryptionAndProtectsSbox()
      throws Exception {
    LocalChannelPair deterministicPair = LocalChannelPair.open();
    try {
      Session session =
          new Session("l094-sync-queued-close-det", deterministicPair.serverSide, Stage.GAME);
      session.enableCrypt(TEST_ENC_KEY, TEST_DEC_KEY);
      SboxCryptor enc = (SboxCryptor) session.enc();
      long counterBefore = enc.counter();

      CountDownLatch blockerEntered = new CountDownLatch(1);
      CountDownLatch syncQueued = new CountDownLatch(1);
      deterministicPair.serverSide
          .eventLoop()
          .execute(
              () -> {
                blockerEntered.countDown();
                try {
                  syncQueued.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                }
                // Close the channel synchronously on the EventLoop right before the queued
                // deliverSyncPacket runnable executes next in the FIFO queue.
                deterministicPair.serverSide.unsafe().close(deterministicPair.serverSide.voidPromise());
              });

      check(blockerEntered.await(5, TimeUnit.SECONDS), "deterministic blocker must enter EventLoop");
      boolean accepted =
          L094_SafeOutboundSyncGuard.deliverSyncPacket(
              session, samplePacket(8), FrameCodec.HASH_NETSTREAM);
      check(accepted, "cross-thread call while active must enqueue runnable");
      syncQueued.countDown();

      // Drain the EventLoop so the queued writeSyncFrame runnable finishes.
      WriteBatchScope.Counts counts =
          deterministicPair.serverSide
              .eventLoop()
              .submit(() -> WriteBatchScope.counts(deterministicPair.serverSide))
              .get(5, TimeUnit.SECONDS);

      check(!deterministicPair.serverSide.isActive(), "channel must be inactive after close");
      check(
          enc.counter() == counterBefore,
          "S-box counter must not advance when channel closed before queued task executed");
      check(
          session.sentBytes() == 0L,
          "session sentBytes must remain 0 when channel closed before queued task executed");
      check(
          counts.frames() == 0L,
          "WriteBatchScope must record 0 frames when channel closed while queued");
    } finally {
      deterministicPair.close();
    }
  }

  private static void testNullAndInactiveEdgeCases() {
    Packet packet = samplePacket(9);
    check(
        !L094_SafeOutboundSyncGuard.deliverSyncPacket(null, packet, FrameCodec.HASH_NETSTREAM),
        "null session must return false");

    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("l094-sync-edge", channel, Stage.GAME);
      check(
          !L094_SafeOutboundSyncGuard.deliverSyncPacket(session, null, FrameCodec.HASH_NETSTREAM),
          "null packet must return false");

      Session nullChannelSession = new Session("l094-sync-null-ch", null, Stage.GAME);
      check(
          !L094_SafeOutboundSyncGuard.deliverSyncPacket(
              nullChannelSession, packet, FrameCodec.HASH_NETSTREAM),
          "null channel must return false");

      channel.close().syncUninterruptibly();
      check(
          !L094_SafeOutboundSyncGuard.deliverSyncPacket(session, packet),
          "inactive channel must return false");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Channel proxyActiveChannel(EventLoop loop) {
    return (Channel)
        Proxy.newProxyInstance(
            Channel.class.getClassLoader(),
            new Class<?>[] {Channel.class},
            (proxy, method, args) -> {
              String name = method.getName();
              if ("isActive".equals(name)) {
                return true;
              }
              if ("eventLoop".equals(name)) {
                return loop;
              }
              if ("toString".equals(name)) {
                return "ProxyActiveChannel";
              }
              return defaultValue(method.getReturnType());
            });
  }

  private static Object defaultValue(Class<?> returnType) {
    if (returnType == boolean.class) {
      return false;
    }
    if (returnType == int.class) {
      return 0;
    }
    if (returnType == long.class) {
      return 0L;
    }
    return null;
  }

  private static final class LocalChannelPair {
    final DefaultEventLoopGroup group;
    final Channel acceptor;
    final Channel clientSide;
    final Channel serverSide;

    private LocalChannelPair(
        DefaultEventLoopGroup group, Channel acceptor, Channel clientSide, Channel serverSide) {
      this.group = group;
      this.acceptor = acceptor;
      this.clientSide = clientSide;
      this.serverSide = serverSide;
    }

    static LocalChannelPair open() throws Exception {
      DefaultEventLoopGroup group = new DefaultEventLoopGroup(1);
      LocalAddress address = new LocalAddress("l094-sync-" + UUID.randomUUID());
      CountDownLatch acceptedLatch = new CountDownLatch(1);
      AtomicReference<Channel> serverRef = new AtomicReference<>();

      Channel acceptor =
          new ServerBootstrap()
              .group(group)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      serverRef.set(ch);
                      acceptedLatch.countDown();
                    }
                  })
              .bind(address)
              .sync()
              .channel();

      Channel client =
          new Bootstrap()
              .group(group)
              .channel(LocalChannel.class)
              .handler(new ChannelInboundHandlerAdapter())
              .connect(address)
              .sync()
              .channel();

      check(acceptedLatch.await(5, TimeUnit.SECONDS), "LocalChannel server accept timed out");
      return new LocalChannelPair(group, acceptor, client, serverRef.get());
    }

    void close() {
      try {
        if (clientSide != null && clientSide.isOpen()) {
          clientSide.close().awaitUninterruptibly(2, TimeUnit.SECONDS);
        }
        if (serverSide != null && serverSide.isOpen()) {
          serverSide.close().awaitUninterruptibly(2, TimeUnit.SECONDS);
        }
        if (acceptor != null && acceptor.isOpen()) {
          acceptor.close().awaitUninterruptibly(2, TimeUnit.SECONDS);
        }
      } finally {
        if (!group.isShuttingDown()) {
          group.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).awaitUninterruptibly(2, TimeUnit.SECONDS);
        }
      }
    }
  }
}
