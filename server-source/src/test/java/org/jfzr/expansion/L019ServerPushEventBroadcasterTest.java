// 【模块职责】独立回归验证 L019 零阻塞广播总线的过滤矩阵、慢连接跳过、流密码同步与二次复核契约。
// 【上游入口与下游输出】通过独立 main 入口执行，直接驱动 ServerPushEventBroadcaster 与 Netty EmbeddedChannel/DefaultEventLoop。
// 【线程模型与不变量】所有出站 ByteBuf 均在断言后显式 release 并校验 refCnt == 0；DefaultEventLoop 在 finally 中优雅关闭。
// 【安全修改指南（供人类与轻量 AI 阅读）】使用 javac --release 21 编译并以 java 直接运行，退出码 0 代表全量断言通过。
package org.jfzr.expansion;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultEventLoop;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.expansion.l019.BroadcastMetricsSnapshot;
import org.jfzr.expansion.l019.BroadcastReceipt;
import org.jfzr.expansion.l019.ServerPushEventBroadcaster;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L019ServerPushEventBroadcasterTest {
  private static final int OP_WORLD_NOTICE = 0x2DBC;
  private static int assertions;

  public static void main(String[] args) throws Exception {
    testDualFilteringMatrix();
    testDirectCandidateFilteringIncludesRevokedAndClosed();
    testSlowConnectionSkipAndCipherSync();
    testTargetEventLoopSecondaryRecheck();
    testIndependentEncryptionAndZeroLeak();
    testDeliverNoticeAdapterEquivalence();
    System.out.println("L019ServerPushEventBroadcasterTest PASS: assertions=" + assertions);
  }

  private static void testDualFilteringMatrix() {
    SessionManager manager = new SessionManager();
    EmbeddedChannel worldCh = new EmbeddedChannel();
    EmbeddedChannel gatewayCh = new EmbeddedChannel();
    EmbeddedChannel noHandshakeCh = new EmbeddedChannel();
    EmbeddedChannel emptyAccountCh = new EmbeddedChannel();
    EmbeddedChannel noCharCh = new EmbeddedChannel();
    EmbeddedChannel revokedCh = new EmbeddedChannel();
    EmbeddedChannel closedCh = new EmbeddedChannel();
    EmbeddedChannel validCh1 = new EmbeddedChannel();
    EmbeddedChannel validCh2 = new EmbeddedChannel();

    Session world = newValidSession("world", worldCh, Stage.WORLD_STATUS, "u_world", 1);
    Session gateway = newValidSession("gw", gatewayCh, Stage.GATEWAY, "u_gw", 2);
    Session noHandshake = newValidSession("nohs", noHandshakeCh, Stage.GAME, "u_nohs", 3);
    noHandshake.handshakeDone(false);
    Session emptyAccount = newValidSession("noacc", emptyAccountCh, Stage.GAME, "", 4);
    Session noChar = newValidSession("nochar", noCharCh, Stage.GAME, "u_nochar", -1);
    Session revoked = newValidSession("rev", revokedCh, Stage.GAME, "u_rev", 5);
    revoked.revoke();
    Session closed = newValidSession("closed", closedCh, Stage.GAME, "u_closed", 6);
    closedCh.close();
    Session nullCh = newValidSession("nullch", null, Stage.GAME, "u_nullch", 7);
    Session valid1 = newValidSession("ok1", validCh1, Stage.GAME, "player1", 101);
    Session valid2 = newValidSession("ok2", validCh2, Stage.GAME, "player2", 102);

    for (Session s :
        List.of(world, gateway, noHandshake, emptyAccount, noChar, revoked, closed, nullCh, valid1, valid2)) {
      manager.add(s);
    }

    assertFalse(ServerPushEventBroadcaster.isEligible(null), "null session must be ineligible");
    assertFalse(ServerPushEventBroadcaster.isEligible(world), "WORLD_STATUS must be ineligible");
    assertFalse(ServerPushEventBroadcaster.isEligible(gateway), "GATEWAY must be ineligible");
    assertTrue(ServerPushEventBroadcaster.isEligible(valid1), "valid1 must be eligible");

    byte[] payload = "maintenance-notice".getBytes(StandardCharsets.UTF_8);
    byte[] expectedFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OP_WORLD_NOTICE, payload);
    ServerPushEventBroadcaster broadcaster = new ServerPushEventBroadcaster(manager);
    BroadcastReceipt receipt =
        broadcaster.broadcastToAuthenticatedGame(new Packet(OP_WORLD_NOTICE, payload));

    assertEquals(OP_WORLD_NOTICE, receipt.opcode(), "receipt opcode");
    assertEquals(expectedFrame.length, receipt.frameLength(), "receipt frameLength");
    assertEquals(
        6,
        receipt.attempted(),
        "SessionManager.byStage(GAME) evicts revoked/closed leaving 6 GAME candidates");
    assertEquals(2, receipt.written(), "only 2 valid sessions written");
    assertEquals(4, receipt.skippedIneligible(), "4 remaining ineligible GAME sessions skipped");
    assertEquals(0, receipt.droppedUnwritable(), "no unwritable drops");

    for (EmbeddedChannel ch : List.of(worldCh, gatewayCh, noHandshakeCh, emptyAccountCh, noCharCh, revokedCh, closedCh)) {
      assertNull(ch.readOutbound(), "ineligible channel must receive 0 frames");
    }
    assertBytesEquals(expectedFrame, readAndReleaseFrame(validCh1), "valid1 frame");
    assertBytesEquals(expectedFrame, readAndReleaseFrame(validCh2), "valid2 frame");
    assertEquals(expectedFrame.length, valid1.sentBytes(), "valid1 countTx");
    finishChannels(worldCh, gatewayCh, noHandshakeCh, emptyAccountCh, noCharCh, revokedCh, closedCh, validCh1, validCh2);
  }

  private static void testDirectCandidateFilteringIncludesRevokedAndClosed() {
    SessionManager manager = new SessionManager();
    EmbeddedChannel worldCh = new EmbeddedChannel();
    EmbeddedChannel gatewayCh = new EmbeddedChannel();
    EmbeddedChannel noHandshakeCh = new EmbeddedChannel();
    EmbeddedChannel emptyAccountCh = new EmbeddedChannel();
    EmbeddedChannel noCharCh = new EmbeddedChannel();
    EmbeddedChannel revokedCh = new EmbeddedChannel();
    EmbeddedChannel closedCh = new EmbeddedChannel();
    EmbeddedChannel validCh1 = new EmbeddedChannel();
    EmbeddedChannel validCh2 = new EmbeddedChannel();

    Session world = newValidSession("d-world", worldCh, Stage.WORLD_STATUS, "u_world", 1);
    Session gateway = newValidSession("d-gw", gatewayCh, Stage.GATEWAY, "u_gw", 2);
    Session noHandshake = newValidSession("d-nohs", noHandshakeCh, Stage.GAME, "u_nohs", 3);
    noHandshake.handshakeDone(false);
    Session emptyAccount = newValidSession("d-noacc", emptyAccountCh, Stage.GAME, "", 4);
    Session noChar = newValidSession("d-nochar", noCharCh, Stage.GAME, "u_nochar", -1);
    Session revoked = newValidSession("d-rev", revokedCh, Stage.GAME, "u_rev", 5);
    revoked.revoke();
    Session closed = newValidSession("d-closed", closedCh, Stage.GAME, "u_closed", 6);
    closedCh.close();
    Session nullCh = newValidSession("d-nullch", null, Stage.GAME, "u_nullch", 7);
    Session valid1 = newValidSession("d-ok1", validCh1, Stage.GAME, "player1", 101);
    Session valid2 = newValidSession("d-ok2", validCh2, Stage.GAME, "player2", 102);

    assertFalse(ServerPushEventBroadcaster.isEligible(revoked), "revoked must be ineligible");
    assertFalse(ServerPushEventBroadcaster.isEligible(closed), "closed must be ineligible");
    assertFalse(ServerPushEventBroadcaster.isEligible(noHandshake), "noHandshake must be ineligible");
    assertFalse(ServerPushEventBroadcaster.isEligible(emptyAccount), "emptyAccount must be ineligible");
    assertFalse(ServerPushEventBroadcaster.isEligible(noChar), "noChar must be ineligible");
    assertFalse(ServerPushEventBroadcaster.isEligible(nullCh), "nullCh must be ineligible");

    List<Session> directCandidates =
        List.of(world, gateway, noHandshake, emptyAccount, noChar, revoked, closed, nullCh, valid1, valid2);
    byte[] payload = "direct-matrix-notice".getBytes(StandardCharsets.UTF_8);
    byte[] expectedFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OP_WORLD_NOTICE, payload);
    ServerPushEventBroadcaster broadcaster = new ServerPushEventBroadcaster(manager);
    BroadcastReceipt receipt =
        broadcaster.broadcastToSessions(directCandidates, new Packet(OP_WORLD_NOTICE, payload));

    assertEquals(OP_WORLD_NOTICE, receipt.opcode(), "direct receipt opcode");
    assertEquals(expectedFrame.length, receipt.frameLength(), "direct receipt frameLength");
    assertEquals(10, receipt.attempted(), "all 10 direct candidates attempted");
    assertEquals(2, receipt.written(), "only 2 valid sessions written");
    assertEquals(8, receipt.skippedIneligible(), "all 8 ineligible sessions including revoked/closed skipped");
    assertEquals(0, receipt.droppedUnwritable(), "no unwritable drops in direct matrix");

    for (EmbeddedChannel ch : List.of(worldCh, gatewayCh, noHandshakeCh, emptyAccountCh, noCharCh, revokedCh, closedCh)) {
      assertNull(ch.readOutbound(), "direct ineligible channel must receive 0 frames");
    }
    assertBytesEquals(expectedFrame, readAndReleaseFrame(validCh1), "direct valid1 frame");
    assertBytesEquals(expectedFrame, readAndReleaseFrame(validCh2), "direct valid2 frame");
    finishChannels(worldCh, gatewayCh, noHandshakeCh, emptyAccountCh, noCharCh, revokedCh, closedCh, validCh1, validCh2);
  }

  private static void testSlowConnectionSkipAndCipherSync() {
    SessionManager manager = new SessionManager();
    EmbeddedChannel slowCh = new EmbeddedChannel();
    slowCh.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1, 2));
    EmbeddedChannel fastCh = new EmbeddedChannel();

    int slowDecKey = 2024;
    int fastDecKey = 4096;
    Session slow = newValidSession("slow", slowCh, Stage.GAME, "slow_user", 201);
    slow.enableCrypt(1001, slowDecKey);
    Session fast = newValidSession("fast", fastCh, Stage.GAME, "fast_user", 202);
    fast.enableCrypt(1002, fastDecKey);
    manager.add(slow);
    manager.add(fast);

    slowCh.write(Unpooled.wrappedBuffer(new byte[16]));
    assertFalse(slowCh.isWritable(), "slow channel must be unwritable");
    assertTrue(fastCh.isWritable(), "fast channel must be writable");

    ICryptor slowClientDec = CryptorFactory.clientUplink(slowDecKey);
    ICryptor fastClientDec = CryptorFactory.clientUplink(fastDecKey);
    ServerPushEventBroadcaster broadcaster = new ServerPushEventBroadcaster(manager);

    byte[] payload1 = "notice-frame-1".getBytes(StandardCharsets.UTF_8);
    BroadcastReceipt r1 = broadcaster.broadcastToAuthenticatedGame(OP_WORLD_NOTICE, payload1);
    assertEquals(1, r1.written(), "round 1 written");
    assertEquals(1, r1.droppedUnwritable(), "round 1 droppedUnwritable");

    byte[] fastWire1 = readAndReleaseFrame(fastCh);
    fastClientDec.decodeInPlace(fastWire1, FrameCodec.CRYPT_OFFSET, fastWire1.length - FrameCodec.CRYPT_OFFSET);
    assertBytesEquals(
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OP_WORLD_NOTICE, payload1),
        fastWire1,
        "fast channel frame 1 decrypted");

    slowCh.flush();
    ByteBuf filler = slowCh.readOutbound();
    assertTrue(filler != null && filler.readableBytes() == 16, "slow filler drained");
    filler.release();
    assertEquals(0, filler.refCnt(), "filler refCnt == 0");
    assertNull(slowCh.readOutbound(), "slow channel must not contain skipped frame 1");
    assertTrue(slowCh.isWritable(), "slow channel writable after flush");

    byte[] payload2 = "notice-frame-2".getBytes(StandardCharsets.UTF_8);
    BroadcastReceipt r2 = broadcaster.broadcastToAuthenticatedGame(OP_WORLD_NOTICE, payload2);
    assertEquals(2, r2.written(), "round 2 written");
    assertEquals(0, r2.droppedUnwritable(), "round 2 droppedUnwritable");

    byte[] expected2 = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OP_WORLD_NOTICE, payload2);
    byte[] slowWire2 = readAndReleaseFrame(slowCh);
    slowClientDec.decodeInPlace(slowWire2, FrameCodec.CRYPT_OFFSET, slowWire2.length - FrameCodec.CRYPT_OFFSET);
    assertBytesEquals(expected2, slowWire2, "slow channel frame 2 decrypted without cipher drift");

    byte[] fastWire2 = readAndReleaseFrame(fastCh);
    fastClientDec.decodeInPlace(fastWire2, FrameCodec.CRYPT_OFFSET, fastWire2.length - FrameCodec.CRYPT_OFFSET);
    assertBytesEquals(expected2, fastWire2, "fast channel frame 2 decrypted");

    BroadcastMetricsSnapshot snap = broadcaster.metricsSnapshot();
    assertEquals(3, snap.written(), "cumulative written");
    assertEquals(1, snap.droppedUnwritable(), "cumulative droppedUnwritable");
    finishChannels(slowCh, fastCh);
  }

  private static void testTargetEventLoopSecondaryRecheck() throws Exception {
    DefaultEventLoop loop = new DefaultEventLoop();
    LocalAddress address = new LocalAddress("l019-recheck-" + UUID.randomUUID());
    AtomicInteger receivedMessages = new AtomicInteger();
    Channel serverCh = null;
    Channel clientCh1 = null;
    Channel clientCh2 = null;
    try {
      serverCh =
          new ServerBootstrap()
              .group(loop)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new io.netty.channel.ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                      ch.pipeline()
                          .addLast(
                              new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                  receivedMessages.incrementAndGet();
                                  if (msg instanceof ByteBuf buf) {
                                    buf.release();
                                  }
                                }
                              });
                    }
                  })
              .bind(address)
              .sync()
              .channel();

      clientCh1 = connectLocal(loop, address);
      clientCh2 = connectLocal(loop, address);

      SessionManager manager = new SessionManager();
      Session toRevoke = newValidSession("loop-rev", clientCh1, Stage.GAME, "loop_u1", 301);
      Session toDeselect = newValidSession("loop-desel", clientCh2, Stage.GAME, "loop_u2", 302);
      manager.add(toRevoke);
      manager.add(toDeselect);

      CountDownLatch paused = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      loop.execute(
          () -> {
            paused.countDown();
            try {
              release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
          });
      assertTrue(paused.await(5, TimeUnit.SECONDS), "event loop paused");

      ServerPushEventBroadcaster broadcaster = new ServerPushEventBroadcaster(manager);
      BroadcastReceipt receipt =
          broadcaster.broadcastToAuthenticatedGame(
              OP_WORLD_NOTICE, "race-check".getBytes(StandardCharsets.UTF_8));
      assertEquals(2, receipt.enqueued(), "off-loop tasks enqueued");
      assertEquals(0, receipt.written(), "not yet written while loop paused");

      toRevoke.revoke();
      toDeselect.characterId(-1);
      release.countDown();

      CountDownLatch drained = new CountDownLatch(1);
      loop.execute(drained::countDown);
      assertTrue(drained.await(5, TimeUnit.SECONDS), "event loop drained");

      BroadcastMetricsSnapshot snap = broadcaster.metricsSnapshot();
      assertEquals(2, snap.enqueued(), "metrics enqueued");
      assertEquals(0, snap.written(), "metrics written == 0 after loop recheck");
      assertEquals(2, snap.skippedOnLoopRecheck(), "both sessions skipped on loop recheck");
      assertEquals(0, receivedMessages.get(), "peer received 0 frames");
    } finally {
      closeQuietly(clientCh1);
      closeQuietly(clientCh2);
      closeQuietly(serverCh);
      loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
    }
  }

  private static void testIndependentEncryptionAndZeroLeak() {
    SessionManager manager = new SessionManager();
    EmbeddedChannel chA = new EmbeddedChannel();
    EmbeddedChannel chB = new EmbeddedChannel();
    int keyA = 1111;
    int keyB = 9999;

    Session sessionA = newValidSession("encA", chA, Stage.GAME, "alice", 401);
    sessionA.enableCrypt(10, keyA);
    Session sessionB = newValidSession("encB", chB, Stage.GAME, "bob", 402);
    sessionB.enableCrypt(20, keyB);
    manager.add(sessionA);
    manager.add(sessionB);

    byte[] payload = "boss-spawn-event-payload".getBytes(StandardCharsets.UTF_8);
    byte[] expectedPlain = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OP_WORLD_NOTICE, payload);
    ServerPushEventBroadcaster broadcaster = new ServerPushEventBroadcaster(manager);
    BroadcastReceipt receipt = broadcaster.broadcastToAuthenticatedGame(OP_WORLD_NOTICE, payload);
    assertEquals(2, receipt.written(), "both encrypted sessions written");

    byte[] wireA = readAndReleaseFrame(chA);
    byte[] wireB = readAndReleaseFrame(chB);
    assertFalse(Arrays.equals(wireA, wireB), "distinct keys must produce distinct ciphertexts");

    ICryptor decA = CryptorFactory.clientUplink(keyA);
    ICryptor decB = CryptorFactory.clientUplink(keyB);
    decA.decodeInPlace(wireA, FrameCodec.CRYPT_OFFSET, wireA.length - FrameCodec.CRYPT_OFFSET);
    decB.decodeInPlace(wireB, FrameCodec.CRYPT_OFFSET, wireB.length - FrameCodec.CRYPT_OFFSET);

    assertBytesEquals(expectedPlain, wireA, "sessionA plaintext matches");
    assertBytesEquals(expectedPlain, wireB, "sessionB plaintext matches");
    FrameCodec codec = new FrameCodec(FrameCodec.Mode.FRAMED, 0);
    FrameCodec.Decoded decodedA = codec.tryDecode(wireA, wireA.length);
    FrameCodec.Decoded decodedB = codec.tryDecode(wireB, wireB.length);
    assertEquals(OP_WORLD_NOTICE, decodedA.frame().opcode(), "decodedA opcode");
    assertEquals(OP_WORLD_NOTICE, decodedB.frame().opcode(), "decodedB opcode");
    assertBytesEquals(payload, decodedA.frame().body(), "decodedA body");
    assertBytesEquals(payload, decodedB.frame().body(), "decodedB body");
    finishChannels(chA, chB);
  }

  private static void testDeliverNoticeAdapterEquivalence() {
    SessionManager manager = new SessionManager();
    EmbeddedChannel worldCh = new EmbeddedChannel();
    EmbeddedChannel gwCh = new EmbeddedChannel();
    EmbeddedChannel noHsCh = new EmbeddedChannel();
    EmbeddedChannel revCh = new EmbeddedChannel();
    EmbeddedChannel slowCh = new EmbeddedChannel();
    slowCh.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1, 2));
    slowCh.write(Unpooled.wrappedBuffer(new byte[16]));
    EmbeddedChannel okCh1 = new EmbeddedChannel();
    EmbeddedChannel okCh2 = new EmbeddedChannel();

    Session world = newValidSession("w", worldCh, Stage.WORLD_STATUS, "w", 1);
    Session gw = newValidSession("g", gwCh, Stage.GATEWAY, "g", 2);
    Session noHs = newValidSession("nh", noHsCh, Stage.GAME, "nh", 3);
    noHs.handshakeDone(false);
    Session rev = newValidSession("rv", revCh, Stage.GAME, "rv", 4);
    rev.revoke();
    Session nullCh = newValidSession("nc", null, Stage.GAME, "nc", 5);
    Session slow = newValidSession("sl", slowCh, Stage.GAME, "sl", 6);
    Session ok1 = newValidSession("o1", okCh1, Stage.GAME, "o1", 7);
    Session ok2 = newValidSession("o2", okCh2, Stage.GAME, "o2", 8);

    byte[] payload = "gm-world-notice".getBytes(StandardCharsets.UTF_8);
    Packet packet = new Packet(OP_WORLD_NOTICE, payload);
    byte[] expected = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, OP_WORLD_NOTICE, payload);

    ServerPushEventBroadcaster broadcaster = new ServerPushEventBroadcaster(manager);
    BiConsumer<Session, Packet> callback = broadcaster.asNoticeBroadcaster();
    for (Session s : List.of(world, gw, noHs, rev, nullCh, slow, ok1, ok2)) {
      callback.accept(s, packet);
    }

    BroadcastMetricsSnapshot snap = broadcaster.metricsSnapshot();
    assertEquals(8, snap.attempted(), "adapter attempted");
    assertEquals(5, snap.skippedIneligible(), "adapter skippedIneligible");
    assertEquals(1, snap.droppedUnwritable(), "adapter droppedUnwritable");
    assertEquals(2, snap.written(), "adapter written");

    assertBytesEquals(expected, readAndReleaseFrame(okCh1), "adapter ok1 frame");
    assertBytesEquals(expected, readAndReleaseFrame(okCh2), "adapter ok2 frame");
    for (EmbeddedChannel ch : List.of(worldCh, gwCh, noHsCh, revCh)) {
      assertNull(ch.readOutbound(), "adapter ineligible channel has 0 frames");
    }
    slowCh.flush();
    ByteBuf filler = slowCh.readOutbound();
    filler.release();
    assertNull(slowCh.readOutbound(), "adapter slow channel has 0 notice frames");
    finishChannels(worldCh, gwCh, noHsCh, revCh, slowCh, okCh1, okCh2);
  }

  private static Session newValidSession(
      String id, Channel channel, Stage stage, String account, int characterId) {
    Session session = new Session(id, channel, stage);
    session.handshakeDone(true);
    session.account(account);
    if (characterId > 0) {
      session.characterId(characterId);
    }
    return session;
  }

  private static Channel connectLocal(DefaultEventLoop loop, LocalAddress address) throws Exception {
    return new Bootstrap()
        .group(loop)
        .channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter())
        .connect(address)
        .sync()
        .channel();
  }

  private static byte[] readAndReleaseFrame(EmbeddedChannel channel) {
    ByteBuf buf = channel.readOutbound();
    assertTrue(buf != null, "expected outbound ByteBuf");
    byte[] bytes = new byte[buf.readableBytes()];
    buf.readBytes(bytes);
    buf.release();
    assertEquals(0, buf.refCnt(), "outbound ByteBuf refCnt must be 0 after release");
    assertNull(channel.readOutbound(), "expected single outbound frame");
    return bytes;
  }

  private static void finishChannels(EmbeddedChannel... channels) {
    for (EmbeddedChannel ch : channels) {
      ch.finishAndReleaseAll();
    }
  }

  private static void closeQuietly(Channel channel) {
    if (channel != null && channel.isOpen()) {
      channel.close().syncUninterruptibly();
    }
  }

  private static void assertTrue(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void assertFalse(boolean condition, String message) {
    assertTrue(!condition, message);
  }

  private static void assertNull(Object value, String message) {
    assertTrue(value == null, message + " (actual=" + value + ")");
  }

  private static void assertEquals(long expected, long actual, String message) {
    assertTrue(expected == actual, message + " (expected=" + expected + ", actual=" + actual + ")");
  }

  private static void assertBytesEquals(byte[] expected, byte[] actual, String message) {
    assertTrue(Arrays.equals(expected, actual), message);
  }
}
