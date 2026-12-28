package org.jfzr.net;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.handler.StageHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** Local synthetic payloads only; does not create a socket. */
public final class Phase4TransportRegression {
  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static byte[] fixtureBody(int index) {
    var body = new byte[index % 5 == 0 ? 12_100 : 28];
    Arrays.fill(body, (byte) index);
    return body;
  }

  private static byte[][] encryptedFixtures(int count) {
    var cipher = SboxCryptor.forServerDownlink(5);
    var frames = new byte[count][];
    for (int i = 0; i < frames.length; i++) {
      frames[i] = FrameCodec.packetBuffer(21984, 0x6000 + i, fixtureBody(i));
      cipher.encodeInPlace(frames[i], 4, frames[i].length - 4);
    }
    return frames;
  }

  private static List<byte[]> drain(EmbeddedChannel channel) {
    List<byte[]> values = new ArrayList<>();
    for (ByteBuf frame; (frame = channel.readOutbound()) != null; ) {
      var data = new byte[frame.readableBytes()];
      try {
        frame.readBytes(data);
        values.add(data);
      } finally {
        frame.release();
      }
    }
    return values;
  }

  private static void compareCiphertext() {
    var direct = new EmbeddedChannel();
    var batched = new EmbeddedChannel();
    try {
      for (byte[] bytes : encryptedFixtures(89)) {
        WriteBatchScope.write(direct, bytes);
      }

      byte[][] encoded = encryptedFixtures(89);
      try (var outer = WriteBatchScope.open(batched)) {
        for (int i = 0; i < 45; i++) {
          WriteBatchScope.write(batched, encoded[i]);
        }

        try (var nested = WriteBatchScope.open(batched)) {
          for (int i = 45; i < 89; i++) {
            WriteBatchScope.write(batched, encoded[i]);
          }

          throw new IllegalStateException("synthetic interruption");
        }
      } catch (IllegalStateException expected) {
        require(expected.getMessage().equals("synthetic interruption"), "unexpected close error");
      }
      List<byte[]> expected = drain(direct);
      List<byte[]> actual = drain(batched);
      require(expected.size() == 89 && actual.size() == 89, "must not lose a frame on exception");
      var directReader = SboxCryptor.forClientUplink(5);
      var batchReader = SboxCryptor.forClientUplink(5);
      for (int i = 0; i < expected.size(); i++) {
        byte[] before = expected.get(i), after = actual.get(i);
        require(Arrays.equals(before, after), "encrypted bytes/order changed at " + i);
        directReader.decodeInPlace(before, 4, before.length - 4);
        batchReader.decodeInPlace(after, 4, after.length - 4);
        byte[] plaintext = FrameCodec.packetBuffer(21984, 0x6000 + i, fixtureBody(i));
        require(
            Arrays.equals(before, plaintext) && Arrays.equals(after, plaintext),
            "decrypted opcode or payload changed at " + i);
      }
      require(directReader.counter() == batchReader.counter(), "stream counter drift");
      var perFrame = WriteBatchScope.counts(direct);
      var burst = WriteBatchScope.counts(batched);
      require(perFrame.frames() == 89 && perFrame.flushes() == 89, "direct count mismatch");
      require(
          burst.frames() == 89 && burst.flushes() < 20 && burst.flushes() > 1,
          "byte/count bounds failed");
      System.out.printf(
          "transport_wire_equal=89 direct_flush=%d batched_flush=%d%n",
          perFrame.flushes(), burst.flushes());
    } finally {
      direct.finishAndReleaseAll();
      batched.finishAndReleaseAll();
    }
  }

  private static void frameLimitAndNesting() {
    var pipe = new EmbeddedChannel();
    try {
      try (var outer = WriteBatchScope.open(pipe)) {
        try (var inner = WriteBatchScope.open(pipe)) {
          for (int i = 0; i < 31; i++) {
            WriteBatchScope.write(pipe, new byte[8]);
          }
        }
        require(
            WriteBatchScope.counts(pipe).flushes() == 0,
            "inner scope prematurely flushed outer scope");
        WriteBatchScope.write(pipe, new byte[8]);
        require(WriteBatchScope.counts(pipe).flushes() == 1, "frame cap did not flush");
        WriteBatchScope.write(pipe, new byte[8]);
      }
      require(
          WriteBatchScope.counts(pipe).flushes() == 2 && drain(pipe).size() == 33,
          "outer scope failed to flush remainder");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void writeFailureClosesStream() {
    var pipe =
        new EmbeddedChannel(
            new ChannelOutboundHandlerAdapter() {
              @Override
              public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                ReferenceCountUtil.release(msg);
                promise.setFailure(new IllegalStateException("synthetic outbound failure"));
              }
            });
    try {
      WriteBatchScope.write(pipe, new byte[8]);
      pipe.runPendingTasks();
      require(!pipe.isActive(), "encrypted state cannot survive a lost outbound write");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void advance(EmbeddedChannel pipe, AtomicLong now, int seconds) {
    now.addAndGet(TimeUnit.SECONDS.toNanos(seconds));
    pipe.advanceTimeBy(seconds, TimeUnit.SECONDS);
    pipe.runScheduledPendingTasks();
  }

  private static void virtualKeepalive() {
    var pipe = new EmbeddedChannel();
    var now = new AtomicLong();
    var ticks = new AtomicLong();
    pipe.freezeTime();
    try {
      KeepAliveScheduler.start(pipe, 10, 7, ticks::incrementAndGet, now::get);
      KeepAliveScheduler.start(pipe, 10, 7, ticks::incrementAndGet, now::get);
      advance(pipe, now, 5);
      require(ticks.get() == 0, "normal cadence too early");
      KeepAliveScheduler.loading(pipe, true);
      advance(pipe, now, 2);
      require(ticks.get() == 1, "loading deadline should be seven seconds from last send");
      advance(pipe, now, 7);
      require(ticks.get() == 2, "second loading heartbeat missing or duplicated");
      KeepAliveScheduler.loading(pipe, false);
      advance(pipe, now, 9);
      require(ticks.get() == 2, "returning to normal did not extend the next period");
      advance(pipe, now, 1);
      require(ticks.get() == 3, "normal deadline missing");
      pipe.close();
      advance(pipe, now, 35);
      require(ticks.get() == 3, "closed channel retained a keepalive task");
      System.out.println("virtual_keepalive=10s/7s one_task=true cancelled_on_close=true");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void quietNanosNotMaskedByOutboundWrite() {
    var pipe = new EmbeddedChannel();
    var now = new AtomicLong();
    pipe.freezeTime();
    try {
      KeepAliveScheduler.start(pipe, 10, 7, () -> {}, now::get);
      long lastRead = now.get();
      advance(pipe, now, 10);
      KeepAliveScheduler.onWrite(pipe);
      advance(pipe, now, 20);
      long quietSec = TimeUnit.NANOSECONDS.toSeconds(KeepAliveScheduler.quietNanos(pipe, now.get(), lastRead));
      require(quietSec == 30, "outbound write masked inbound read quiet time: " + quietSec);
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static EmbeddedChannel openFrozen(long idleSeconds, AtomicLong now, ConnectionHandler conn) {
    var pipe = new EmbeddedChannel();
    pipe.freezeTime();
    pipe.pipeline().addLast("readIdle", new ReadIdleHandler(TimeUnit.SECONDS.toNanos(idleSeconds), now::get));
    pipe.pipeline().addLast("connection", conn);
    pipe.pipeline().fireChannelActive();
    return pipe;
  }

  private static void silentConnectionReadIdleDisconnect() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new CountingStageHandler(Stage.GAME);
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GAME, probe);
    var pipe = openFrozen(45, now, conn);
    try {
      require(sessions.size() == 1 && probe.connects.get() == 1, "session did not activate");
      require(conn.accCapacity() == 16_384, "unexpected initial acc capacity: " + conn.accCapacity());
      advance(pipe, now, 20);
      WriteBatchScope.write(pipe, FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]));
      advance(pipe, now, 24);
      require(pipe.isActive() && sessions.size() == 1, "disconnected before 45s read idle");
      advance(pipe, now, 1);
      pipe.runPendingTasks();
      require(!pipe.isActive(), "silent connection was not closed on READER_IDLE");
      require(sessions.size() == 0 && probe.disconnects.get() == 1, "session not released on idle close");
      require(conn.accCapacity() == 0, "acc buffer not cleared on channelInactive");
      System.out.println("read_idle_silent_close=true outbound_masked=false acc_cleared=true");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void halfPacketIdleAndBufferShrink() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new CountingStageHandler(Stage.GATEWAY);
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GATEWAY, probe);
    var pipe = openFrozen(45, now, conn);
    try {
      byte[] stalledHeader = new byte[20_000];
      stalledHeader[0] = (byte) 0xFF;
      stalledHeader[1] = (byte) 0xFF;
      stalledHeader[2] = (byte) (FrameCodec.HASH_NETSTREAM & 0xFF);
      stalledHeader[3] = (byte) ((FrameCodec.HASH_NETSTREAM >> 8) & 0xFF);
      stalledHeader[4] = 0x34;
      stalledHeader[5] = 0x12;
      pipe.writeInbound(Unpooled.wrappedBuffer(stalledHeader));
      require(conn.accCapacity() >= 20_000, "acc did not grow for half packet");
      advance(pipe, now, 45);
      pipe.runPendingTasks();
      require(!pipe.isActive() && sessions.size() == 0 && conn.accCapacity() == 0, "half packet leaked after idle");
    } finally {
      pipe.finishAndReleaseAll();
    }

    var shrinkProbe = new CountingStageHandler(Stage.GAME);
    var shrinkConn = new ConnectionHandler(sessions, codec, null, Stage.GAME, shrinkProbe);
    var shrinkPipe = new EmbeddedChannel(shrinkConn);
    try {
      byte[] frameA = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x6101, new byte[40_000]);
      byte[] frameB = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x6102, new byte[40_000]);
      ByteBuf burst = Unpooled.buffer(frameA.length + frameB.length);
      burst.writeBytes(frameA).writeBytes(frameB);
      shrinkPipe.writeInbound(burst);
      require(shrinkProbe.packets.get() == 2, "burst frames not delivered");
      require(shrinkConn.accCapacity() == 16_384, "acc did not shrink back after burst: " + shrinkConn.accCapacity());
      System.out.println("half_packet_idle_close=true burst_acc_shrunk=16384");
    } finally {
      shrinkPipe.finishAndReleaseAll();
    }
    require(sessions.size() == 0 && shrinkConn.accCapacity() == 0, "shrink channel leaked resources");
  }

  private static void activeHeartbeatStaysConnected() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new CountingStageHandler(Stage.GAME);
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GAME, probe);
    var pipe = openFrozen(45, now, conn);
    try {
      byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
      for (int i = 0; i < 5; i++) {
        advance(pipe, now, 20);
        pipe.writeInbound(Unpooled.wrappedBuffer(hb));
        require(pipe.isActive() && sessions.size() == 1, "active heartbeat session closed at step " + i);
      }
      System.out.println("active_heartbeat_kept_alive=true");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void connectionQuotaLimitsAndIdempotency() {
    var quota = new ConnectionQuota(3, 2);
    var a1 = quota.tryAcquire("10.0.0.1");
    var a2 = quota.tryAcquire("10.0.0.1");
    var a3 = quota.tryAcquire("10.0.0.1");
    require(a1.allowed() && a2.allowed() && !a3.allowed(), "per-IP quota failed");
    require("per_ip_limit".equals(a3.reason()) && a3.permit() == null, "unexpected per-IP reject");
    var b1 = quota.tryAcquire("10.0.0.2");
    var b2 = quota.tryAcquire("10.0.0.3");
    require(b1.allowed() && !b2.allowed() && "global_limit".equals(b2.reason()), "global quota failed");
    a1.permit().release();
    a1.permit().release();
    require(quota.activeGlobal() == 2 && quota.activeForIp("10.0.0.1") == 1, "double release underflowed");
    a2.permit().release();
    b1.permit().release();
    require(quota.activeGlobal() == 0 && quota.activeForIp("10.0.0.1") == 0, "quota leaked after release");

    var noPerIp = new ConnectionQuota(2, 0);
    var c1 = noPerIp.tryAcquire("10.0.0.9");
    var c2 = noPerIp.tryAcquire("10.0.0.9");
    var c3 = noPerIp.tryAcquire("10.0.0.9");
    require(c1.allowed() && c2.allowed() && !c3.allowed() && "global_limit".equals(c3.reason()), "perIp=0 failed");
    c1.permit().release();
    c2.permit().release();
    require(noPerIp.activeGlobal() == 0, "noPerIp quota leaked");
    System.out.println("connection_quota_unit=ok");
  }

  private static final class CountingStageHandler implements StageHandler.DisconnectObserver {
    private final Stage stage;
    private final AtomicInteger connects = new AtomicInteger();
    private final AtomicInteger packets = new AtomicInteger();
    private final AtomicInteger disconnects = new AtomicInteger();

    private CountingStageHandler(Stage stage) {
      this.stage = stage;
    }

    @Override
    public Stage stage() {
      return stage;
    }

    @Override
    public void onConnect(Session session) {
      connects.incrementAndGet();
    }

    @Override
    public void onPacket(Session session, Packet packet) {
      packets.incrementAndGet();
    }

    @Override
    public void onDisconnect(Session session) {
      disconnects.incrementAndGet();
    }
  }

  public static void main(String[] args) throws Exception {
    compareCiphertext();
    frameLimitAndNesting();
    writeFailureClosesStream();
    virtualKeepalive();
    quietNanosNotMaskedByOutboundWrite();
    silentConnectionReadIdleDisconnect();
    halfPacketIdleAndBufferShrink();
    activeHeartbeatStaysConnected();
    connectionQuotaLimitsAndIdempotency();
  }
}
