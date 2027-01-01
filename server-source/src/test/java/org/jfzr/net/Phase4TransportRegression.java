package org.jfzr.net;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.handler.StageHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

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

  private static EmbeddedChannel slowConsumerChannel(
      FlushGate gate, AtomicInteger unwritableEvents, AtomicBoolean lastWritable) {
    var pipe =
        new EmbeddedChannel(
            gate,
            new ChannelInboundHandlerAdapter() {
              @Override
              public void channelWritabilityChanged(ChannelHandlerContext ctx) {
                boolean writable = ctx.channel().isWritable();
                lastWritable.set(writable);
                if (WriteBatchScope.onWritabilityChanged(ctx.channel(), writable) && !writable) {
                  unwritableEvents.incrementAndGet();
                }
                ctx.fireChannelWritabilityChanged();
              }
            });
    pipe.config().setWriteBufferWaterMark(new WriteBufferWaterMark(32 * 1024, 128 * 1024));
    return pipe;
  }

  private static void transientBurstRecoversWithoutFrameLoss() {
    var gate = new FlushGate();
    var unwritableEvents = new AtomicInteger();
    var lastWritable = new AtomicBoolean(true);
    var pipe = slowConsumerChannel(gate, unwritableEvents, lastWritable);
    var cipher = SboxCryptor.forServerDownlink(5);
    var reader = SboxCryptor.forClientUplink(5);
    try {
      byte[][] plaintexts = new byte[12][];
      try (var ignored = WriteBatchScope.open(pipe)) {
        for (int i = 0; i < plaintexts.length; i++) {
          var body = new byte[16 * 1024];
          Arrays.fill(body, (byte) (i + 1));
          plaintexts[i] = FrameCodec.packetBuffer(21984, 0x6100 + i, body);
          byte[] encrypted = plaintexts[i].clone();
          cipher.encodeInPlace(encrypted, 4, encrypted.length - 4);
          WriteBatchScope.write(pipe, encrypted);
        }
      }
      require(!pipe.isWritable(), "burst above 128 KiB should mark channel unwritable");
      require(pipe.isActive(), "transient burst below 512 KiB must not close channel");
      require(unwritableEvents.get() == 1, "expected one unwritable transition");

      gate.unblockAndFlush();
      require(pipe.isWritable() && lastWritable.get(), "draining should restore writability");
      List<byte[]> received = drain(pipe);
      require(received.size() == plaintexts.length, "transient burst lost frames");
      for (int i = 0; i < plaintexts.length; i++) {
        byte[] frame = received.get(i);
        reader.decodeInPlace(frame, 4, frame.length - 4);
        require(Arrays.equals(frame, plaintexts[i]), "ciphertext stream drifted at " + i);
      }
      require(reader.counter() == cipher.counter(), "stream cipher counter mismatch after burst");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void slowConsumerHardLimitClosesChannel() {
    var gate = new FlushGate();
    var unwritableEvents = new AtomicInteger();
    var lastWritable = new AtomicBoolean(true);
    var pipe = slowConsumerChannel(gate, unwritableEvents, lastWritable);
    try {
      long peakPending = 0L;
      byte[] payload = new byte[16 * 1024];
      try (var ignored = WriteBatchScope.open(pipe)) {
        for (int i = 0; i < 64; i++) {
          WriteBatchScope.write(pipe, payload);
          peakPending = Math.max(peakPending, WriteBatchScope.pendingOutboundBytes(pipe));
        }
      }
      pipe.runPendingTasks();
      require(!pipe.isActive(), "sustained slow consumer must be closed at hard limit");
      require(
          peakPending <= 512L * 1024L,
          "pending outbound bytes exceeded hard limit: " + peakPending);
      long framesAfterClose = WriteBatchScope.counts(pipe).frames();
      WriteBatchScope.write(pipe, payload);
      require(
          WriteBatchScope.counts(pipe).frames() == framesAfterClose,
          "closed channel must not accept additional writes");
      require(
          WriteBatchScope.pendingOutboundBytes(pipe) == 0L,
          "closed channel should not retain pending bytes");
      System.out.printf(
          "slow_consumer_hard_limit_closed=true peak_pending=%d frames=%d%n",
          peakPending, framesAfterClose);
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
      require(
          conn.accCapacity() == ConnectionHandler.PRE_AUTH_MAX_ACC_BYTES,
          "unexpected initial pre-auth acc capacity: " + conn.accCapacity());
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

  private static void unwritableGraceTimeoutClosesChannel() {
    var gate = new FlushGate();
    var unwritableEvents = new AtomicInteger();
    var lastWritable = new AtomicBoolean(true);
    var pipe = slowConsumerChannel(gate, unwritableEvents, lastWritable);
    var now = new AtomicLong(1_000L);
    var ticks = new AtomicLong();
    pipe.freezeTime();
    try {
      KeepAliveScheduler.start(pipe, 10, 7, ticks::incrementAndGet, now::get);
      byte[] chunk = new byte[16 * 1024];
      for (int i = 0; i < 10; i++) {
        WriteBatchScope.write(pipe, chunk);
      }
      require(!pipe.isWritable() && pipe.isActive(), "channel should be unwritable but active");
      advance(pipe, now, 4);
      require(pipe.isActive() && ticks.get() == 0, "grace period should not expire before 5s");
      advance(pipe, now, 6);
      pipe.runPendingTasks();
      require(!pipe.isActive(), "keepalive tick must close channel stalled past grace period");
      require(ticks.get() == 0, "stalled channel must not send keepalive frame before closing");
      System.out.println("slow_consumer_grace_timeout_closed=true keepalive_suppressed=true");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void halfPacketIdleAndBufferShrink() throws Exception {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new CountingStageHandler(Stage.GAME, "player1");
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GAME, probe);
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

    var shrinkProbe = new CountingStageHandler(Stage.GAME, "player1");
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
    var probe = new CountingStageHandler(Stage.GAME, "player1");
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

  private static byte[] slowDripHeader(int totalLength) {
    byte[] header = new byte[6];
    header[0] = (byte) (totalLength & 0xFF);
    header[1] = (byte) ((totalLength >>> 8) & 0xFF);
    header[2] = (byte) (FrameCodec.HASH_NETSTREAM & 0xFF);
    header[3] = (byte) ((FrameCodec.HASH_NETSTREAM >>> 8) & 0xFF);
    header[4] = 0x34;
    header[5] = 0x12;
    return header;
  }

  private static void slowDripOneByteDoesNotRefreshReadIdle() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new CountingStageHandler(Stage.WORLD_STATUS);
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.WORLD_STATUS, probe, now::get);
    var pipe = openFrozen(15, now, conn);
    try {
      ByteBuf header = Unpooled.wrappedBuffer(slowDripHeader(FrameCodec.MAX_FRAME_U16));
      pipe.writeInbound(header);
      require(header.refCnt() == 0, "slow-drip header ByteBuf leaked");
      advance(pipe, now, 14);
      ByteBuf drip = Unpooled.wrappedBuffer(new byte[] {0x01});
      pipe.writeInbound(drip);
      require(drip.refCnt() == 0, "slow-drip 1B ByteBuf leaked");
      require(pipe.isActive() && sessions.size() == 1, "closed before 15s read idle");
      advance(pipe, now, 1);
      pipe.runPendingTasks();
      require(!pipe.isActive(), "1B slow-drip bypassed 15s READER_IDLE");
      require(
          sessions.size() == 0 && conn.accCapacity() == 0 && probe.disconnects.get() == 1,
          "slow-drip close leaked session or acc buffer");
      System.out.println("probe1a_slow_drip_closed=true sessions=0 acc=0");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void fragmentedValidFrameRefreshesReadIdle() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new CountingStageHandler(Stage.GAME, "player1");
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GAME, probe, now::get);
    var pipe = openFrozen(45, now, conn);
    try {
      byte[] frame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x6101, new byte[64]);
      advance(pipe, now, 20);
      ByteBuf part1 = Unpooled.wrappedBuffer(frame, 0, 20);
      pipe.writeInbound(part1);
      require(part1.refCnt() == 0 && pipe.isActive(), "first fragment failed");
      advance(pipe, now, 20);
      ByteBuf part2 = Unpooled.wrappedBuffer(frame, 20, frame.length - 20);
      pipe.writeInbound(part2);
      require(part2.refCnt() == 0 && probe.packets.get() == 1, "second fragment did not complete frame");
      advance(pipe, now, 44);
      require(pipe.isActive() && sessions.size() == 1, "completed frame did not refresh read idle");
      advance(pipe, now, 1);
      pipe.runPendingTasks();
      require(!pipe.isActive() && sessions.size() == 0, "idle timeout after completed frame failed");
      System.out.println("fragmented_valid_frame_refreshes_idle=true");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void dumpModeRefreshesReadIdleOnRawBytes() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.DUMP, 4096);
    var probe = new CountingStageHandler(Stage.GAME);
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GAME, probe, now::get);
    var pipe = openFrozen(15, now, conn);
    try {
      for (int i = 0; i < 3; i++) {
        advance(pipe, now, 10);
        ByteBuf raw = Unpooled.wrappedBuffer(new byte[] {0x42});
        pipe.writeInbound(raw);
        require(raw.refCnt() == 0, "DUMP raw ByteBuf leaked");
        require(pipe.isActive() && sessions.size() == 1, "DUMP mode closed despite raw bytes at step " + i);
      }
      advance(pipe, now, 15);
      pipe.runPendingTasks();
      require(!pipe.isActive() && sessions.size() == 0, "DUMP mode did not idle-close when silent");
      System.out.println("dump_mode_raw_idle_refresh=true");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void unauthenticatedHeartbeatDoesNotKeepAlive() {
    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    for (Stage stage : new Stage[] {Stage.GAME, Stage.GATEWAY}) {
      var sessions = new SessionManager();
      var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
      var probe = new CountingStageHandler(stage);
      var now = new AtomicLong();
      var conn = new ConnectionHandler(sessions, codec, null, stage, probe, now::get);
      var pipe = openFrozen(45, now, conn);
      try {
        for (int i = 0; i < 4 && pipe.isActive(); i++) {
          advance(pipe, now, 10);
          ByteBuf buf = Unpooled.wrappedBuffer(hb);
          pipe.writeInbound(buf);
          require(buf.refCnt() == 0, "unauth heartbeat ByteBuf leaked");
        }
        advance(pipe, now, 5);
        pipe.runPendingTasks();
        require(!pipe.isActive(), stage + " unauth heartbeat kept connection alive past 45s");
        require(
            sessions.size() == 0 && conn.accCapacity() == 0,
            stage + " unauth heartbeat close leaked state");
      } finally {
        pipe.finishAndReleaseAll();
      }
    }

    var wsSessions = new SessionManager();
    var wsCodec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var wsProbe = new CountingStageHandler(Stage.WORLD_STATUS);
    var wsNow = new AtomicLong();
    var wsConn = new ConnectionHandler(wsSessions, wsCodec, null, Stage.WORLD_STATUS, wsProbe, wsNow::get);
    var wsPipe = openFrozen(15, wsNow, wsConn);
    try {
      advance(wsPipe, wsNow, 10);
      wsPipe.writeInbound(Unpooled.wrappedBuffer(hb));
      require(wsPipe.isActive() && wsSessions.size() == 1, "WORLD_STATUS closed before 15s idle");
      advance(wsPipe, wsNow, 5);
      wsPipe.runPendingTasks();
      require(!wsPipe.isActive() && wsSessions.size() == 0, "WORLD_STATUS heartbeat kept connection alive past 15s");
      System.out.println("probe2_unauth_heartbeat_blocked=true world_status_hb_blocked=true");
    } finally {
      wsPipe.finishAndReleaseAll();
    }
  }

  private static void additionalHeaderDisconnectsUnauthAndSuppressesAuthKeepalive() {
    byte[] fcaa = FrameCodec.packetBuffer(FrameCodec.HASH_ADDITIONAL, 0x0001, new byte[4]);
    for (Stage stage : new Stage[] {Stage.GAME, Stage.GATEWAY}) {
      var sessions = new SessionManager();
      var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
      var probe = new CountingStageHandler(stage);
      var now = new AtomicLong();
      var conn = new ConnectionHandler(sessions, codec, null, stage, probe, now::get);
      var pipe = openFrozen(45, now, conn);
      try {
        ByteBuf burst = Unpooled.buffer(fcaa.length * 3);
        burst.writeBytes(fcaa).writeBytes(fcaa).writeBytes(fcaa);
        pipe.writeInbound(burst);
        pipe.runPendingTasks();
        require(burst.refCnt() == 0, stage + " 0xFCAA ByteBuf leaked");
        require(!pipe.isActive(), stage + " unauth 0xFCAA did not close connection");
        require(
            sessions.size() == 0 && conn.accCapacity() == 0 && probe.packets.get() == 0,
            stage + " unauth 0xFCAA leaked state");
      } finally {
        pipe.finishAndReleaseAll();
      }
    }

    var authSessions = new SessionManager();
    var authCodec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var authProbe = new CountingStageHandler(Stage.GAME, "player1");
    var authNow = new AtomicLong();
    var authConn = new ConnectionHandler(authSessions, authCodec, null, Stage.GAME, authProbe, authNow::get);
    var authPipe = openFrozen(45, authNow, authConn);
    try {
      for (int i = 0; i < 4; i++) {
        advance(authPipe, authNow, 10);
        ByteBuf buf = Unpooled.wrappedBuffer(fcaa);
        authPipe.writeInbound(buf);
        require(buf.refCnt() == 0, "auth 0xFCAA ByteBuf leaked");
        require(authPipe.isActive(), "auth 0xFCAA closed prematurely at step " + i);
      }
      advance(authPipe, authNow, 5);
      authPipe.runPendingTasks();
      require(!authPipe.isActive() && authSessions.size() == 0, "auth 0xFCAA refreshed read idle");
      System.out.println("probe2_fcaa_unauth_closed=true auth_fcaa_no_keepalive=true");
    } finally {
      authPipe.finishAndReleaseAll();
    }
  }

  private static void writabilityRecoveryResetsGraceTimerAndHandlerTracksState() {
    var gate = new FlushGate();
    var pipe = new EmbeddedChannel(gate);
    pipe.pipeline().addLast(new ConnectionHandler(null, org.jfzr.session.Stage.GAME, null));
    pipe.config().setWriteBufferWaterMark(new WriteBufferWaterMark(32 * 1024, 128 * 1024));
    var now = new AtomicLong(0L);
    WriteBatchScope.useClock(pipe, now::get);
    try {
      byte[] chunk = new byte[16 * 1024];
      for (int i = 0; i < 10; i++) {
        WriteBatchScope.write(pipe, chunk);
      }
      require(!pipe.isWritable() && pipe.isActive(), "first stall should be unwritable and active");

      now.addAndGet(TimeUnit.SECONDS.toNanos(4));
      gate.unblockAndFlush();
      drain(pipe);
      require(pipe.isWritable(), "drain should reset ConnectionHandler/WriteBatchScope state");

      gate.blocked = true;
      for (int i = 0; i < 10; i++) {
        WriteBatchScope.write(pipe, chunk);
      }
      require(!pipe.isWritable() && pipe.isActive(), "second stall should start fresh grace window");

      now.addAndGet(TimeUnit.SECONDS.toNanos(4));
      WriteBatchScope.write(pipe, chunk);
      require(pipe.isActive(), "fresh grace window must not expire at 4s");

      now.addAndGet(TimeUnit.SECONDS.toNanos(2));
      WriteBatchScope.write(pipe, chunk);
      pipe.runPendingTasks();
      require(!pipe.isActive(), "write path must close channel once grace window exceeds 5s");
      System.out.println("writability_recovery_resets_grace=true write_stall_closed=true");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void unwritableGraceClosesWithoutKeepaliveOrFurtherWrites() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new CountingStageHandler(Stage.GAME, "player_slow");
    var now = new AtomicLong(1_000L);
    var gate = new FlushGate();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GAME, probe, now::get);
    var pipe = new EmbeddedChannel();
    pipe.freezeTime();
    pipe.config().setWriteBufferWaterMark(new WriteBufferWaterMark(32 * 1024, 128 * 1024));
    pipe.pipeline().addLast("flushGate", gate);
    pipe.pipeline().addLast("readIdle", new ReadIdleHandler(TimeUnit.SECONDS.toNanos(45), now::get));
    pipe.pipeline().addLast("connection", conn);
    pipe.pipeline().fireChannelActive();
    WriteBatchScope.useClock(pipe, now::get);
    try {
      require(sessions.size() == 1, "session should activate before backpressure stall");
      byte[] chunk = new byte[16 * 1024];
      for (int i = 0; i < 10; i++) {
        WriteBatchScope.write(pipe, chunk);
      }
      require(!pipe.isWritable() && pipe.isActive(), "channel should become unwritable and stay active");

      advance(pipe, now, 4);
      require(pipe.isActive() && sessions.size() == 1, "channel must remain active at 4s");

      advance(pipe, now, 1);
      pipe.runPendingTasks();
      require(!pipe.isActive(), "unwritable channel must close at 5s without keepalive or further writes");
      require(
          WriteBatchScope.pendingOutboundBytes(pipe) == 0L,
          "pending outbound bytes must be released after grace timeout close");
      require(sessions.size() == 0, "session must be removed after grace timeout close");
      System.out.println("unwritable_grace_no_keepalive_closed=true pending_bytes=0 sessions=0");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void writabilityRecoveryCancelsGraceTimerAndRearmsOnNextStall() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new CountingStageHandler(Stage.GAME, "player_recover");
    var now = new AtomicLong(1_000L);
    var gate = new FlushGate();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.GAME, probe, now::get);
    var pipe = new EmbeddedChannel();
    pipe.freezeTime();
    pipe.config().setWriteBufferWaterMark(new WriteBufferWaterMark(32 * 1024, 128 * 1024));
    pipe.pipeline().addLast("flushGate", gate);
    pipe.pipeline().addLast("connection", conn);
    pipe.pipeline().fireChannelActive();
    WriteBatchScope.useClock(pipe, now::get);
    try {
      byte[] chunk = new byte[16 * 1024];
      for (int i = 0; i < 10; i++) {
        WriteBatchScope.write(pipe, chunk);
      }
      require(!pipe.isWritable() && pipe.isActive(), "initial stall should mark channel unwritable");

      advance(pipe, now, 4);
      require(pipe.isActive(), "channel must remain active at 4s before recovery");

      gate.unblockAndFlush();
      drain(pipe);
      require(pipe.isWritable(), "unblocking flush gate should restore writability");

      advance(pipe, now, 10);
      pipe.runPendingTasks();
      require(pipe.isActive() && sessions.size() == 1, "recovered channel must not be closed by cancelled grace timer");

      gate.blocked = true;
      for (int i = 0; i < 10; i++) {
        WriteBatchScope.write(pipe, chunk);
      }
      require(!pipe.isWritable() && pipe.isActive(), "second stall should arm a fresh grace timer");

      advance(pipe, now, 4);
      require(pipe.isActive(), "second stall must remain active at 4s");

      advance(pipe, now, 1);
      pipe.runPendingTasks();
      require(!pipe.isActive(), "second stall must close channel at 5s");
      require(
          WriteBatchScope.pendingOutboundBytes(pipe) == 0L && sessions.size() == 0,
          "second stall close must release pending bytes and session");
      System.out.println("writability_recovery_cancels_timer=true rearmed_grace_closed=true");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static ByteBuf coalescedFrames(int count, int bodyLen) {
    var payload = new byte[bodyLen];
    var buf = Unpooled.buffer(count * (6 + bodyLen));
    for (int i = 0; i < count; i++) {
      buf.writeBytes(FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x6100 + (i & 0xFF), payload));
    }
    return buf;
  }

  private static void postCloseStopsPumpAndReleasesBuffer() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(10));
    var dispatches = new AtomicInteger();
    var disconnects = new AtomicInteger();
    StageHandler.DisconnectObserver handler =
        new StageHandler.DisconnectObserver() {
          @Override
          public Stage stage() {
            return Stage.GATEWAY;
          }

          @Override
          public void onConnect(Session session) {}

          @Override
          public void onPacket(Session session, Packet packet) {
            if (dispatches.incrementAndGet() == 1) {
              session.channel().close();
            }
          }

          @Override
          public void onDisconnect(Session session) {
            disconnects.incrementAndGet();
          }
        };
    var inbound = new ConnectionHandler(sessions, codec, opcodes, Stage.GATEWAY, handler, now::get);
    var channel = new EmbeddedChannel(inbound);
    try {
      require(sessions.size() == 1, "session not registered on connect");
      ByteBuf fiveFrames = coalescedFrames(5, 16);
      channel.writeInbound(fiveFrames);
      channel.runPendingTasks();
      int postCloseDispatches = dispatches.get() - 1;
      require(postCloseDispatches == 0, "expected 0 post-close dispatches, got " + postCloseDispatches);
      require(!channel.isActive(), "channel should be inactive after first-frame close");
      require(fiveFrames.refCnt() == 0, "inbound ByteBuf leaked refCnt=" + fiveFrames.refCnt());
      require(sessions.size() == 0, "session leaked after close");
      require(inbound.bufferedBytes() == 0, "undispatched buffer retained after close");
      require(disconnects.get() == 1, "disconnect callback missing");
      System.out.printf(
          "probe3_post_close_dispatches=%d buf_refcnt=%d sessions=%d%n",
          postCloseDispatches, fiveFrames.refCnt(), sessions.size());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void perConnectionPpsLimitAndWindowReset() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(20));
    var dispatches = new AtomicInteger();
    StageHandler handler =
        new StageHandler() {
          @Override
          public Stage stage() {
            return Stage.WORLD_STATUS;
          }

          @Override
          public void onConnect(Session session) {}

          @Override
          public void onPacket(Session session, Packet packet) {
            dispatches.incrementAndGet();
          }
        };
    var inbound =
        new ConnectionHandler(sessions, codec, opcodes, Stage.WORLD_STATUS, handler, now::get);
    var channel = new EmbeddedChannel(inbound);
    try {
      for (int batch = 0; batch < 2; batch++) {
        ByteBuf firstBatch = coalescedFrames(8, 8);
        channel.writeInbound(firstBatch);
        require(firstBatch.refCnt() == 0, "first batch ByteBuf leaked");
      }
      require(dispatches.get() == 16 && channel.isActive(), "16 fps within WORLD_STATUS limit failed");

      now.addAndGet(TimeUnit.SECONDS.toNanos(1));
      for (int batch = 0; batch < 2; batch++) {
        ByteBuf secondBatch = coalescedFrames(8, 8);
        channel.writeInbound(secondBatch);
        require(secondBatch.refCnt() == 0, "second batch ByteBuf leaked");
      }
      require(dispatches.get() == 32 && channel.isActive(), "window reset after 1s failed");

      now.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
      ByteBuf overflow = coalescedFrames(1, 8);
      channel.writeInbound(overflow);
      channel.runPendingTasks();
      require(overflow.refCnt() == 0, "overflow ByteBuf leaked");
      require(dispatches.get() == 32, "17th frame in 1s window should not be dispatched");
      require(!channel.isActive(), "PPS overflow did not close channel");
      require(sessions.size() == 0 && inbound.bufferedBytes() == 0, "PPS overflow leaked state");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void perReadFrameBudgetDisconnectsBurst() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(30));
    var dispatches = new AtomicInteger();
    StageHandler handler =
        new StageHandler() {
          @Override
          public Stage stage() {
            return Stage.GAME;
          }

          @Override
          public void onConnect(Session session) {}

          @Override
          public void onPacket(Session session, Packet packet) {
            dispatches.incrementAndGet();
          }
        };
    var inbound = new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, handler, now::get);
    var channel = new EmbeddedChannel(inbound);
    try {
      ByteBuf burst = coalescedFrames(65, 8);
      channel.writeInbound(burst);
      channel.runPendingTasks();
      require(burst.refCnt() == 0, "burst ByteBuf leaked");
      require(
          dispatches.get() == InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_UNAUTH,
          "expected 8 frames before unauth per-read cap, got " + dispatches.get());
      require(!channel.isActive(), "per-read frame cap did not close channel");
      require(sessions.size() == 0 && inbound.bufferedBytes() == 0, "per-read cap leaked state");
      System.out.printf(
          "per_read_budget_dispatched=%d active=%s sessions=%d%n",
          dispatches.get(), channel.isActive(), sessions.size());
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void inboundBpsAndAccumulatorLimits() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(40));
    var dispatches = new AtomicInteger();
    StageHandler handler =
        new StageHandler() {
          @Override
          public Stage stage() {
            return Stage.GAME;
          }

          @Override
          public void onConnect(Session session) {}

          @Override
          public void onPacket(Session session, Packet packet) {
            dispatches.incrementAndGet();
          }
        };

    // 1) Accumulator cap: 131072 bytes > 2 * MAX_FRAME_U16 (131070) but < 256 KiB/s BPS cap.
    var accInbound = new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, handler, now::get);
    var accChannel = new EmbeddedChannel(accInbound);
    try {
      ByteBuf oversized = Unpooled.buffer(131_072).writeZero(131_072);
      accChannel.writeInbound(oversized);
      accChannel.runPendingTasks();
      require(oversized.refCnt() == 0, "oversized ByteBuf leaked");
      require(!accChannel.isActive(), "accumulator ceiling did not close channel");
      require(sessions.size() == 0 && accInbound.bufferedBytes() == 0, "accumulator cap leaked state");
    } finally {
      accChannel.finishAndReleaseAll();
    }

    // 2) BPS cap: 3 * 100 KiB > 256 KiB/s within one second (authenticated session).
    var bpsHandler = new CountingStageHandler(Stage.GAME, "player1");
    var bpsInbound = new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, bpsHandler, now::get);
    var bpsChannel = new EmbeddedChannel(bpsInbound);
    try {
      for (int i = 0; i < 3; i++) {
        ByteBuf chunk = coalescedFrames(2, 50_000);
        bpsChannel.writeInbound(chunk);
        require(chunk.refCnt() == 0, "BPS chunk ByteBuf leaked at " + i);
      }
      bpsChannel.runPendingTasks();
      require(!bpsChannel.isActive(), "BPS cap did not close channel");
      require(sessions.size() == 0 && bpsInbound.bufferedBytes() == 0, "BPS cap leaked state");
    } finally {
      bpsChannel.finishAndReleaseAll();
    }

    // 3) System property override for per-stage PPS.
    String prev = System.getProperty(InboundRateLimiter.PROP_MAX_PPS_GATEWAY);
    System.setProperty(InboundRateLimiter.PROP_MAX_PPS_GATEWAY, "4");
    try {
      dispatches.set(0);
      var propInbound =
          new ConnectionHandler(sessions, codec, opcodes, Stage.GATEWAY, handler, now::get);
      var propChannel = new EmbeddedChannel(propInbound);
      try {
        ByteBuf five = coalescedFrames(5, 8);
        propChannel.writeInbound(five);
        propChannel.runPendingTasks();
        require(five.refCnt() == 0, "override ByteBuf leaked");
        require(dispatches.get() == 4, "expected 4 dispatched under override, got " + dispatches.get());
        require(!propChannel.isActive(), "override PPS did not close channel");
        require(sessions.size() == 0 && propInbound.bufferedBytes() == 0, "override leaked state");
      } finally {
        propChannel.finishAndReleaseAll();
      }
    } finally {
      if (prev == null) {
        System.clearProperty(InboundRateLimiter.PROP_MAX_PPS_GATEWAY);
      } else {
        System.setProperty(InboundRateLimiter.PROP_MAX_PPS_GATEWAY, prev);
      }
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

  private static void unknownContainerOpcodeWarnsOncePerSession() {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    require(!opcodes.contains(0xFFFF), "0xFFFF 不应注册在 OpcodeRegistry 中");
    byte[] unknownContainerBody =
        FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0xFFFF, new byte[0]);
    byte[] frameBytes = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, 0x6101, unknownContainerBody);

    Logger connLogger = (Logger) LoggerFactory.getLogger(ConnectionHandler.class);
    Level prevLevel = connLogger.getLevel();
    var appender = new ListAppender<ILoggingEvent>();
    appender.start();
    connLogger.addAppender(appender);
    if (WireDiagnostics.frames()) {
      connLogger.setLevel(Level.DEBUG);
    }
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(50));
    var probe = new CountingStageHandler(Stage.GAME);
    var inbound = new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, probe, now::get);
    var channel = new EmbeddedChannel(inbound);
    try {
      for (int i = 0; i < 10; i++) {
        ByteBuf buf = Unpooled.wrappedBuffer(frameBytes);
        channel.writeInbound(buf);
        require(buf.refCnt() == 0, "未知容器帧 ByteBuf 泄漏 index=" + i);
      }
      long warnCount =
          appender.list.stream()
              .filter(
                  e ->
                      e.getLevel() == Level.WARN
                          && e.getFormattedMessage().contains("容器解包得到未知"))
              .count();
      long debugCount =
          appender.list.stream()
              .filter(
                  e ->
                      e.getLevel() == Level.DEBUG
                          && e.getFormattedMessage().contains("容器解包得到未知"))
              .count();
      require(warnCount == 1, "单会话 10 帧未知容器内层 opcode 应仅输出 1 条 WARN，实际=" + warnCount);
      require(probe.packets.get() == 10, "10 帧未知容器帧应全部回退外层派发，实际=" + probe.packets.get());
      if (WireDiagnostics.frames()) {
        require(debugCount == 9, "开启 WireDiagnostics.frames() 时后续 9 帧应输出 DEBUG，实际=" + debugCount);
      } else {
        require(debugCount == 0, "关闭 WireDiagnostics.frames() 时不应输出 DEBUG，实际=" + debugCount);
      }

      // 模拟同处理器重新激活新会话，确认 unknownContainerOpcodeWarned 正确重置。
      channel.pipeline().fireChannelInactive();
      channel.pipeline().fireChannelActive();
      for (int i = 0; i < 2; i++) {
        ByteBuf buf = Unpooled.wrappedBuffer(frameBytes);
        channel.writeInbound(buf);
        require(buf.refCnt() == 0, "重激活后未知容器帧 ByteBuf 泄漏 index=" + i);
      }
      long totalWarns =
          appender.list.stream()
              .filter(
                  e ->
                      e.getLevel() == Level.WARN
                          && e.getFormattedMessage().contains("容器解包得到未知"))
              .count();
      require(totalWarns == 2, "新会话激活后首帧应再次输出 1 条 WARN，实际总计=" + totalWarns);
      require(probe.packets.get() == 12, "重激活后外层派发计数异常，实际=" + probe.packets.get());
      System.out.printf(
          "unknown_container_opcode_warns=%d debugs=%d dispatched=%d%n",
          totalWarns, debugCount, probe.packets.get());
    } finally {
      channel.finishAndReleaseAll();
      connLogger.detachAppender(appender);
      appender.stop();
      connLogger.setLevel(prevLevel);
    }
    require(sessions.size() == 0, "未知容器测试结束后会话未释放");
  }

  private static void worldStatusQuotaIsolationAndNonPositiveFallback() {
    ConnectionQuota wsQuota = ConnectionQuota.defaultFor(Stage.WORLD_STATUS);
    ConnectionQuota gwQuota = ConnectionQuota.defaultFor(Stage.GATEWAY);
    ConnectionQuota gameQuota = ConnectionQuota.defaultFor(Stage.GAME);
    require(wsQuota == ConnectionQuota.worldStatus(), "WORLD_STATUS must use dedicated quota pool");
    require(gwQuota == ConnectionQuota.shared(), "GATEWAY must use shared core quota pool");
    require(gameQuota == ConnectionQuota.shared(), "GAME must use shared core quota pool");
    require(wsQuota != gwQuota, "WORLD_STATUS quota pool must be isolated from core pool");

    String prevWsGlobal = System.getProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL);
    String prevWsPerIp = System.getProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP);
    String prevCoreGlobal = System.getProperty(ConnectionQuota.PROP_MAX_GLOBAL);
    String prevCorePerIp = System.getProperty(ConnectionQuota.PROP_MAX_PER_IP);
    try {
      for (String invalid : new String[] {"0", "-1", "-512", "not-a-number"}) {
        System.setProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL, invalid);
        System.setProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP, invalid);
        System.setProperty(ConnectionQuota.PROP_MAX_GLOBAL, invalid);
        System.setProperty(ConnectionQuota.PROP_MAX_PER_IP, invalid);

        var wsAcquire = wsQuota.tryAcquire("198.51.100.1");
        try {
          require(wsAcquire.allowed(), "WORLD_STATUS acquire failed for invalid prop=" + invalid);
          require(
              wsAcquire.maxGlobal() == ConnectionQuota.DEFAULT_WORLD_STATUS_MAX_GLOBAL,
              "WORLD_STATUS global limit did not fall back for " + invalid + ": " + wsAcquire.maxGlobal());
          require(
              wsAcquire.maxPerIp() == ConnectionQuota.DEFAULT_WORLD_STATUS_MAX_PER_IP,
              "WORLD_STATUS per-IP limit did not fall back for " + invalid + ": " + wsAcquire.maxPerIp());
        } finally {
          if (wsAcquire.permit() != null) {
            wsAcquire.permit().release();
          }
        }

        var coreAcquire = gwQuota.tryAcquire("198.51.100.1");
        try {
          require(coreAcquire.allowed(), "core acquire failed for invalid prop=" + invalid);
          require(
              coreAcquire.maxGlobal() == ConnectionQuota.DEFAULT_MAX_GLOBAL,
              "core global limit did not fall back for " + invalid + ": " + coreAcquire.maxGlobal());
          require(
              coreAcquire.maxPerIp() == ConnectionQuota.DEFAULT_MAX_PER_IP,
              "core per-IP limit did not fall back for " + invalid + ": " + coreAcquire.maxPerIp());
        } finally {
          if (coreAcquire.permit() != null) {
            coreAcquire.permit().release();
          }
        }
      }
      require(wsQuota.activeGlobal() == 0 && gwQuota.activeGlobal() == 0, "default quota pools leaked permits");
      System.out.println("world_status_quota_isolated=true non_positive_fallback=true");
    } finally {
      restoreProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_GLOBAL, prevWsGlobal);
      restoreProperty(ConnectionQuota.PROP_WORLD_STATUS_MAX_PER_IP, prevWsPerIp);
      restoreProperty(ConnectionQuota.PROP_MAX_GLOBAL, prevCoreGlobal);
      restoreProperty(ConnectionQuota.PROP_MAX_PER_IP, prevCorePerIp);
    }
  }

  private static void worldStatusMaxLifetimeDisconnectsDespiteHeartbeatsAndFrames() {
    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    byte[] validFrame = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x6101, new byte[0]);
    verifyWorldStatusMaxLifetimeWithFrame(hb, "heartbeat");
    verifyWorldStatusMaxLifetimeWithFrame(validFrame, "valid_frame");

    String prevLifetime = System.getProperty(ConnectionHandler.PROP_WORLD_STATUS_MAX_LIFETIME_SEC);
    try {
      for (String invalid : new String[] {"0", "-10", "invalid"}) {
        System.setProperty(ConnectionHandler.PROP_WORLD_STATUS_MAX_LIFETIME_SEC, invalid);
        require(
            ConnectionHandler.resolveWorldStatusMaxLifetimeMillis()
                == TimeUnit.SECONDS.toMillis(ConnectionHandler.DEFAULT_WORLD_STATUS_MAX_LIFETIME_SEC),
            "invalid maxLifetime prop did not fall back to 45s: " + invalid);
      }
      System.setProperty(ConnectionHandler.PROP_WORLD_STATUS_MAX_LIFETIME_SEC, "20");
      var sessions = new SessionManager();
      var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
      var probe = new CountingStageHandler(Stage.WORLD_STATUS);
      var now = new AtomicLong();
      var conn = new ConnectionHandler(sessions, codec, null, Stage.WORLD_STATUS, probe, now::get);
      var pipe = openFrozen(60, now, conn);
      try {
        advance(pipe, now, 10);
        ByteBuf buf = Unpooled.wrappedBuffer(hb);
        pipe.writeInbound(buf);
        require(buf.refCnt() == 0 && pipe.isActive(), "custom 20s maxLifetime closed prematurely at 10s");
        advance(pipe, now, 10);
        pipe.runPendingTasks();
        require(!pipe.isActive(), "custom 20s maxLifetime did not close at 20s");
        require(
            sessions.size() == 0 && conn.accCapacity() == 0 && probe.disconnects.get() == 1,
            "custom maxLifetime close leaked session or acc buffer");
      } finally {
        pipe.finishAndReleaseAll();
      }
      System.out.println("world_status_max_lifetime_45s=true prop_override=20s fallback=45s");
    } finally {
      restoreProperty(ConnectionHandler.PROP_WORLD_STATUS_MAX_LIFETIME_SEC, prevLifetime);
    }
  }

  private static void verifyWorldStatusMaxLifetimeWithFrame(byte[] frame, String label) {
    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var probe = new CountingStageHandler(Stage.WORLD_STATUS);
    var now = new AtomicLong();
    var conn = new ConnectionHandler(sessions, codec, null, Stage.WORLD_STATUS, probe, now::get);
    var pipe = openFrozen(60, now, conn);
    try {
      for (int i = 1; i <= 4; i++) {
        advance(pipe, now, 10);
        ByteBuf buf = Unpooled.wrappedBuffer(frame);
        pipe.writeInbound(buf);
        require(buf.refCnt() == 0, label + " ByteBuf leaked at step " + i);
        require(
            pipe.isActive() && sessions.size() == 1,
            "WORLD_STATUS " + label + " closed before 45s at " + (i * 10) + "s");
      }
      advance(pipe, now, 4);
      require(pipe.isActive() && sessions.size() == 1, "WORLD_STATUS " + label + " closed at 44s");
      advance(pipe, now, 1);
      pipe.runPendingTasks();
      require(!pipe.isActive(), "WORLD_STATUS " + label + " stayed open past 45s max lifetime");
      require(
          sessions.size() == 0 && conn.accCapacity() == 0 && probe.disconnects.get() == 1,
          "WORLD_STATUS " + label + " max-lifetime close leaked state");
    } finally {
      pipe.finishAndReleaseAll();
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static final class CountingStageHandler implements StageHandler.DisconnectObserver {
    private final Stage stage;
    private final String autoAccount;
    private final AtomicInteger connects = new AtomicInteger();
    private final AtomicInteger packets = new AtomicInteger();
    private final AtomicInteger disconnects = new AtomicInteger();

    private CountingStageHandler(Stage stage) {
      this(stage, "");
    }

    private CountingStageHandler(Stage stage, String autoAccount) {
      this.stage = stage;
      this.autoAccount = autoAccount == null ? "" : autoAccount;
    }

    @Override
    public Stage stage() {
      return stage;
    }

    @Override
    public void onConnect(Session session) {
      if (!autoAccount.isEmpty()) {
        session.account(autoAccount);
      }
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

  private static void negativeClockLowRateDoesNotDisconnect() {
    var limiter = new InboundRateLimiter(Stage.GAME);
    long t = -1_000_000_000_000L;
    for (int i = 0; i < 250; i++) {
      require(limiter.tryConsumeFrame(t), "negative-clock low-rate frame rejected at " + i);
      require(
          limiter.windowFrames() == 1,
          "expected windowFrames=1 at " + i + ", got " + limiter.windowFrames());
      t += TimeUnit.SECONDS.toNanos(2);
    }

    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    var now = new AtomicLong(-1_000_000_000_000L);
    var probe = new CountingStageHandler(Stage.GATEWAY);
    var inbound = new ConnectionHandler(sessions, codec, opcodes, Stage.GATEWAY, probe, now::get);
    var channel = new EmbeddedChannel(inbound);
    try {
      for (int i = 0; i < 40; i++) {
        ByteBuf frame = coalescedFrames(1, 8);
        channel.writeInbound(frame);
        require(frame.refCnt() == 0, "negative-clock low-rate ByteBuf leaked at " + i);
        require(channel.isActive(), "negative-clock low-rate connection closed at frame " + i);
        now.addAndGet(TimeUnit.SECONDS.toNanos(5));
      }
      require(probe.packets.get() == 40, "expected 40 dispatched frames, got " + probe.packets.get());
      require(channel.isActive() && sessions.size() == 1, "gateway connection should stay active");
    } finally {
      channel.finishAndReleaseAll();
    }
    System.out.println("negative_clock_low_rate_ok=true");
  }

  private static void negativeClockZeroCrossingClearsWindow() {
    var limiter = new InboundRateLimiter(Stage.WORLD_STATUS);
    long negativeT = -50_000_000L;
    for (int i = 0; i < InboundRateLimiter.DEFAULT_MAX_PPS_WORLD_STATUS; i++) {
      require(limiter.tryConsumeFrame(negativeT), "WORLD_STATUS frame rejected at " + i);
    }
    require(limiter.tryConsumeBytes(negativeT, 1024), "WORLD_STATUS bytes rejected before zero crossing");
    require(!limiter.tryConsumeFrame(negativeT), "17th frame at negative timestamp should be rejected");
    require(limiter.windowFrames() == 16 && limiter.windowBytes() == 1024, "unexpected pre-crossing totals");

    long positiveT = 10_000_000_000L;
    require(limiter.tryConsumeFrame(positiveT), "frame after zero crossing + >1s silence rejected");
    require(
        limiter.windowFrames() == 1 && limiter.windowBytes() == 0,
        "stale negative-clock buckets not cleared after zero crossing: frames="
            + limiter.windowFrames()
            + " bytes="
            + limiter.windowBytes());

    limiter.reset();
    require(limiter.tryConsumeFrame(-250_000_000L), "frame after reset at negative clock rejected");
    require(limiter.windowFrames() == 1, "unexpected windowFrames after reset");
    System.out.println("negative_clock_zero_crossing_cleared=true");
  }

  private static void negativeClockSameSecondBurstRejected() {
    var limiter = new InboundRateLimiter(Stage.WORLD_STATUS);
    long baseT = -500_000_000_000L;
    for (int i = 0; i < InboundRateLimiter.DEFAULT_MAX_PPS_WORLD_STATUS; i++) {
      long ts = baseT + TimeUnit.MILLISECONDS.toNanos(i * 50L);
      require(limiter.tryConsumeFrame(ts), "same-second burst frame rejected prematurely at " + i);
    }
    require(
        !limiter.tryConsumeFrame(baseT + TimeUnit.MILLISECONDS.toNanos(900)),
        "17th frame within 1s under negative clock must be rejected");

    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    var now = new AtomicLong(-500_000_000_000L);
    var probe = new CountingStageHandler(Stage.WORLD_STATUS);
    var inbound =
        new ConnectionHandler(sessions, codec, opcodes, Stage.WORLD_STATUS, probe, now::get);
    var channel = new EmbeddedChannel(inbound);
    try {
      for (int batch = 0; batch < 2; batch++) {
        ByteBuf part = coalescedFrames(8, 8);
        channel.writeInbound(part);
        require(part.refCnt() == 0, "negative-clock burst part ByteBuf leaked");
      }
      ByteBuf overflow = coalescedFrames(1, 8);
      channel.writeInbound(overflow);
      channel.runPendingTasks();
      require(overflow.refCnt() == 0, "negative-clock burst ByteBuf leaked");
      require(probe.packets.get() == 16, "expected 16 frames before burst reject, got " + probe.packets.get());
      require(!channel.isActive(), "negative-clock same-second burst did not close channel");
      require(sessions.size() == 0 && inbound.bufferedBytes() == 0, "negative-clock burst leaked state");
    } finally {
      channel.finishAndReleaseAll();
    }
    System.out.println("negative_clock_burst_rejected=true");
  }

  private static void preAuthGameRateLimitAndAuthUpgrade() {
    // 1) InboundRateLimiter(Stage.GAME, false) 预认证档与 markAuthenticated() 升档保留滑窗计数。
    var limiter = new InboundRateLimiter(Stage.GAME, false);
    long t0 = TimeUnit.SECONDS.toNanos(200);
    require(
        limiter.maxBytesPerSec() == InboundRateLimiter.DEFAULT_MAX_BPS_UNAUTH
            && limiter.maxFramesPerSec() == InboundRateLimiter.DEFAULT_MAX_PPS_GATEWAY
            && limiter.maxBurstFramesPer100Ms() == InboundRateLimiter.DEFAULT_MAX_BURST_GATEWAY
            && limiter.maxFramesPerRead() == InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_UNAUTH,
        "pre-auth GAME limiter thresholds mismatch");
    for (int i = 0; i < 10; i++) {
      require(limiter.tryConsumeFrame(t0), "pre-auth GAME frame rejected prematurely at " + i);
    }
    require(limiter.tryConsumeBytes(t0, 2048), "pre-auth GAME bytes rejected prematurely");
    limiter.markAuthenticated();
    require(
        limiter.maxBytesPerSec() == InboundRateLimiter.DEFAULT_MAX_BPS
            && limiter.maxFramesPerSec() == InboundRateLimiter.DEFAULT_MAX_PPS_GAME
            && limiter.maxBurstFramesPer100Ms() == InboundRateLimiter.DEFAULT_MAX_BURST_GAME
            && limiter.maxFramesPerRead() == InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_GAME,
        "authenticated GAME limiter thresholds mismatch after markAuthenticated");
    require(
        limiter.windowFrames() == 10
            && limiter.subWindowFrames() == 10
            && limiter.windowBytes() == 2048,
        "markAuthenticated must preserve in-window consumption counters");
    limiter.reset(false);
    require(
        limiter.maxBytesPerSec() == InboundRateLimiter.DEFAULT_MAX_BPS_UNAUTH
            && limiter.windowFrames() == 0
            && limiter.windowBytes() == 0,
        "reset(false) did not restore pre-auth thresholds and clear window");

    var sessions = new SessionManager();
    var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 256);
    var opcodes = OpcodeRegistry.load();
    var now = new AtomicLong(TimeUnit.SECONDS.toNanos(300));

    // 2) 未认证 Stage.GAME 超过 16 KiB/s 立即断开并清理会话与缓冲。
    var bpsProbe = new CountingStageHandler(Stage.GAME);
    var bpsConn = new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, bpsProbe, now::get);
    var bpsPipe = new EmbeddedChannel(bpsConn);
    try {
      ByteBuf over16KiB = Unpooled.buffer(17 * 1024).writeZero(17 * 1024);
      bpsPipe.writeInbound(over16KiB);
      bpsPipe.runPendingTasks();
      require(over16KiB.refCnt() == 0, "unauth GAME >16KiB ByteBuf leaked");
      require(!bpsPipe.isActive(), "unauth GAME >16KiB/s did not close channel");
      require(
          sessions.size() == 0 && bpsConn.bufferedBytes() == 0 && bpsConn.accCapacity() == 0,
          "unauth GAME >16KiB/s leaked session or buffer");
    } finally {
      bpsPipe.finishAndReleaseAll();
    }

    // 3) 未认证 Stage.GAME 超过 16 burst/100ms 立即断开并清理会话与缓冲。
    var burstProbe = new CountingStageHandler(Stage.GAME);
    var burstConn = new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, burstProbe, now::get);
    var burstPipe = new EmbeddedChannel(burstConn);
    try {
      for (int batch = 0; batch < 2; batch++) {
        ByteBuf eight = coalescedFrames(8, 8);
        burstPipe.writeInbound(eight);
        require(eight.refCnt() == 0, "unauth GAME burst batch ByteBuf leaked");
      }
      require(
          burstProbe.packets.get() == 16 && burstPipe.isActive(),
          "unauth GAME should accept 16 frames within 100ms burst");
      ByteBuf seventeenth = coalescedFrames(1, 8);
      burstPipe.writeInbound(seventeenth);
      burstPipe.runPendingTasks();
      require(seventeenth.refCnt() == 0, "unauth GAME 17th frame ByteBuf leaked");
      require(!burstPipe.isActive(), "unauth GAME 17th frame in 100ms did not close channel");
      require(
          burstProbe.packets.get() == 16
              && sessions.size() == 0
              && burstConn.bufferedBytes() == 0
              && burstConn.accCapacity() == 0,
          "unauth GAME burst disconnect leaked state");
    } finally {
      burstPipe.finishAndReleaseAll();
    }

    // 4) 同一 Stage.GAME 连接认证（设置 session.account）后升档至 256 KiB/s / 200 pps / 40 burst/100ms 正常放行。
    var upgradeDispatches = new AtomicInteger();
    StageHandler upgradeHandler =
        new StageHandler() {
          @Override
          public Stage stage() {
            return Stage.GAME;
          }

          @Override
          public void onConnect(Session session) {}

          @Override
          public void onPacket(Session session, Packet packet) {
            upgradeDispatches.incrementAndGet();
            if (packet.opcode() == 0x6101) {
              session.account("game_upgrade_player");
            }
          }
        };
    var upConn = new ConnectionHandler(sessions, codec, opcodes, Stage.GAME, upgradeHandler, now::get);
    var upPipe = new EmbeddedChannel(upConn);
    try {
      byte[] login = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x6101, new byte[16]);
      upPipe.writeInbound(Unpooled.wrappedBuffer(login));
      require(upPipe.isActive() && upgradeDispatches.get() == 1, "GAME login frame failed");

      // 认证后同一连接发送 40 KiB 单帧（> 16 KiB/s 未认证上限）与 30 帧突发（> 16 burst/100ms 未认证上限）均放行。
      byte[] largePostAuth = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x6102, new byte[40 * 1024]);
      upPipe.writeInbound(Unpooled.wrappedBuffer(largePostAuth));
      require(upPipe.isActive() && upgradeDispatches.get() == 2, "authenticated GAME rejected 40KiB frame");

      for (int batch = 0; batch < 2; batch++) {
        ByteBuf fifteen = coalescedFrames(15, 8);
        upPipe.writeInbound(fifteen);
        require(fifteen.refCnt() == 0, "post-auth burst ByteBuf leaked");
      }
      require(
          upPipe.isActive() && upgradeDispatches.get() == 32 && sessions.size() == 1,
          "authenticated GAME should allow 32 frames within 100ms burst, got " + upgradeDispatches.get());
    } finally {
      upPipe.finishAndReleaseAll();
    }
    require(sessions.size() == 0, "upgrade test leaked session on finish");
    System.out.println("preauth_game_ratelimit_and_auth_upgrade=true");
  }

  private static void preAuthHeartbeatImmediatelyClosesGameAndGatewayOnly() {
    byte[] hb = FrameCodec.packetBuffer(FrameCodec.HASH_COMPRESSED, FrameCodec.OP_HEARTBEAT, new byte[0]);
    byte[] normal = FrameCodec.packetBuffer(FrameCodec.HASH_NETSTREAM, 0x6101, new byte[8]);

    for (Stage stage : new Stage[] {Stage.GAME, Stage.GATEWAY}) {
      var sessions = new SessionManager();
      var codec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
      var probe = new CountingStageHandler(stage);
      var now = new AtomicLong();
      var conn = new ConnectionHandler(sessions, codec, null, stage, probe, now::get);
      var pipe = openFrozen(45, now, conn);
      try {
        ByteBuf sticky = Unpooled.buffer(hb.length + normal.length);
        sticky.writeBytes(hb).writeBytes(normal);
        pipe.writeInbound(sticky);
        pipe.runPendingTasks();
        require(sticky.refCnt() == 0, stage + " pre-auth heartbeat ByteBuf leaked");
        require(!pipe.isActive(), stage + " did not immediately close on first pre-auth OP_HEARTBEAT");
        require(
            probe.packets.get() == 0
                && sessions.size() == 0
                && conn.bufferedBytes() == 0
                && conn.accCapacity() == 0,
            stage + " pre-auth heartbeat close leaked state or dispatched trailing frame");
      } finally {
        pipe.finishAndReleaseAll();
      }
    }

    // WORLD_STATUS 仍仅忽略心跳，不立即断连，按 15s 读空闲断开。
    var wsSessions = new SessionManager();
    var wsCodec = new FrameCodec(FrameCodec.Mode.FRAMED, 4096);
    var wsProbe = new CountingStageHandler(Stage.WORLD_STATUS);
    var wsNow = new AtomicLong();
    var wsConn = new ConnectionHandler(wsSessions, wsCodec, null, Stage.WORLD_STATUS, wsProbe, wsNow::get);
    var wsPipe = openFrozen(15, wsNow, wsConn);
    try {
      ByteBuf wsHb = Unpooled.wrappedBuffer(hb);
      wsPipe.writeInbound(wsHb);
      require(wsHb.refCnt() == 0, "WORLD_STATUS heartbeat ByteBuf leaked");
      require(wsPipe.isActive() && wsSessions.size() == 1, "WORLD_STATUS should not immediately close on heartbeat");
      advance(wsPipe, wsNow, 15);
      wsPipe.runPendingTasks();
      require(!wsPipe.isActive() && wsSessions.size() == 0, "WORLD_STATUS did not close on read idle");
    } finally {
      wsPipe.finishAndReleaseAll();
    }
    System.out.println("preauth_heartbeat_immediate_close=true world_status_preserved=true");
  }

  public static void main(String[] args) throws Exception {
    compareCiphertext();
    frameLimitAndNesting();
    writeFailureClosesStream();
    virtualKeepalive();
    transientBurstRecoversWithoutFrameLoss();
    slowConsumerHardLimitClosesChannel();
    unwritableGraceTimeoutClosesChannel();
    writabilityRecoveryResetsGraceTimerAndHandlerTracksState();
    unwritableGraceClosesWithoutKeepaliveOrFurtherWrites();
    writabilityRecoveryCancelsGraceTimerAndRearmsOnNextStall();
    postCloseStopsPumpAndReleasesBuffer();
    perConnectionPpsLimitAndWindowReset();
    perReadFrameBudgetDisconnectsBurst();
    inboundBpsAndAccumulatorLimits();
    negativeClockLowRateDoesNotDisconnect();
    negativeClockZeroCrossingClearsWindow();
    negativeClockSameSecondBurstRejected();
    quietNanosNotMaskedByOutboundWrite();
    silentConnectionReadIdleDisconnect();
    halfPacketIdleAndBufferShrink();
    activeHeartbeatStaysConnected();
    slowDripOneByteDoesNotRefreshReadIdle();
    fragmentedValidFrameRefreshesReadIdle();
    dumpModeRefreshesReadIdleOnRawBytes();
    unauthenticatedHeartbeatDoesNotKeepAlive();
    additionalHeaderDisconnectsUnauthAndSuppressesAuthKeepalive();
    connectionQuotaLimitsAndIdempotency();
    unknownContainerOpcodeWarnsOncePerSession();
    worldStatusQuotaIsolationAndNonPositiveFallback();
    worldStatusMaxLifetimeDisconnectsDespiteHeartbeatsAndFrames();
    preAuthGameRateLimitAndAuthUpgrade();
    preAuthHeartbeatImmediatelyClosesGameAndGatewayOnly();
  }
}
