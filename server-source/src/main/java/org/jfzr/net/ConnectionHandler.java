package org.jfzr.net;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.jfzr.game.GameContext;
import org.jfzr.handler.StageHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.FramePrivacy;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketHandler;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Low-GC Netty inbound frame decoder & dispatcher supporting both GameContext/StageHandler
 * production pipelines and standalone SessionManager/PacketHandler test harnesses.
 */
public final class ConnectionHandler extends ChannelInboundHandlerAdapter {
  private static final Logger log = LoggerFactory.getLogger(ConnectionHandler.class);

  public static final int STREAM_GAME = 21984;
  public static final int STREAM_HEARTBEAT = 29662;
  public static final int STREAM_ALT = 64682;
  public static final int OPCODE_HEARTBEAT = 0x0237;
  private static final int MIN_FRAME_SIZE = 6;
  private static final int INITIAL_ACC_CAPACITY = 4096;
  private static final int MAX_ACC_CAPACITY = 4 * 1024 * 1024;
  private static final byte[] EMPTY_BYTES = new byte[0];

  private final GameContext ctx;
  private final Stage stage;
  private final StageHandler stageHandler;
  private final SessionManager standaloneSessions;
  private final PacketHandler packetHandler;

  private Session session;
  private byte[] acc = EMPTY_BYTES;
  private int accReadOff;
  private int accLen;
  private long lastRxAtNanos;
  private boolean idleWarned;

  public ConnectionHandler(GameContext context, Stage stage, StageHandler handler) {
    this.ctx = Objects.requireNonNull(context, "context");
    this.stage = Objects.requireNonNull(stage, "stage");
    this.stageHandler = Objects.requireNonNull(handler, "handler");
    this.standaloneSessions = context.sessions();
    this.packetHandler = null;
  }

  public ConnectionHandler(SessionManager sessions, PacketHandler handler) {
    this.ctx = null;
    this.stage = Stage.GAME;
    this.stageHandler = null;
    this.standaloneSessions = Objects.requireNonNull(sessions, "sessions");
    this.packetHandler = Objects.requireNonNull(handler, "handler");
  }

  public SessionManager sessions() { return this.standaloneSessions; }
  public Session session() { return this.session; }

  @Override
  public void channelActive(ChannelHandlerContext chCtx) {
    if (this.ctx != null) {
      this.session = new Session(this.ctx.sessions().nextId(), chCtx.channel(), this.stage);
      this.ctx.sessions().add(this.session);
      this.acc = new byte[Math.max(INITIAL_ACC_CAPACITY, this.ctx.frameCodec().dumpLimit() * 4)];
      this.accReadOff = 0;
      this.accLen = 0;
      this.lastRxAtNanos = System.nanoTime();
      log.info("[{}] 客户端接入 {}", this.stage.label(), this.session.remote());
      this.stageHandler.onConnect(this.session);
      if (this.stage != Stage.WORLD_STATUS && this.ctx.frameCodec().mode() == FrameCodec.Mode.FRAMED) {
        this.ctx.startKeepAlive(this.session);
      }
    } else {
      this.session = this.standaloneSessions.create(chCtx.channel());
      this.acc = new byte[INITIAL_ACC_CAPACITY];
      this.accReadOff = 0;
      this.accLen = 0;
      this.lastRxAtNanos = System.nanoTime();
      try (WriteBatchScope ignored = WriteBatchScope.open(chCtx.channel())) {
        this.packetHandler.onConnect(this.session);
      }
    }
  }

  @Override
  public void channelRead(ChannelHandlerContext chCtx, Object msg) {
    if (!(msg instanceof ByteBuf in)) {
      chCtx.fireChannelRead(msg);
      return;
    }
    try {
      int readable = in.readableBytes();
      if (readable <= 0) {
        return;
      }
      if (this.ctx != null && this.ctx.frameCodec().mode() == FrameCodec.Mode.DUMP) {
        byte[] dump = new byte[readable];
        in.readBytes(dump);
        this.session.countRx(readable);
        log.info("[{}] 原始 {} 字节: {}", this.session, readable, "[omitted]");
        this.stageHandler.onRawData(this.session, dump, readable);
        return;
      }
      ensureWritableTail(readable);
      in.readBytes(this.acc, this.accLen, readable);
      this.accLen += readable;
      if (this.ctx != null) {
        this.session.countRx(readable);
        pumpStageContext();
      } else {
        pumpStandalone(chCtx);
      }
    } catch (Exception ex) {
      log.error("[{}] 处理数据失败: {}", this.session, ex.toString(), ex);
      chCtx.close();
    } finally {
      ReferenceCountUtil.release(msg);
    }
  }

  private void ensureWritableTail(int incoming) {
    int unread = this.accLen - this.accReadOff;
    if (unread == 0) {
      this.accReadOff = 0;
      this.accLen = 0;
    }
    if (this.acc.length - this.accLen >= incoming) {
      return;
    }
    if (this.accReadOff > 0 && (this.acc.length - unread) >= incoming) {
      System.arraycopy(this.acc, this.accReadOff, this.acc, 0, unread);
      this.accReadOff = 0;
      this.accLen = unread;
      return;
    }
    long required = (long) unread + (long) incoming;
    if (required > MAX_ACC_CAPACITY) {
      throw new IllegalStateException("Inbound accumulator exceeded max cap: " + required);
    }
    int nextCap = Math.max(INITIAL_ACC_CAPACITY, this.acc.length);
    while (nextCap < required) {
      nextCap = Math.min(MAX_ACC_CAPACITY, nextCap << 1);
    }
    byte[] grown = new byte[nextCap];
    if (unread > 0) {
      System.arraycopy(this.acc, this.accReadOff, grown, 0, unread);
    }
    this.acc = grown;
    this.accReadOff = 0;
    this.accLen = unread;
  }

  private void pumpStandalone(ChannelHandlerContext chCtx) {
    Session cur = this.session;
    if (cur == null || cur.isClosed()) {
      this.accReadOff = 0;
      this.accLen = 0;
      return;
    }
    try (WriteBatchScope ignored = WriteBatchScope.open(chCtx.channel())) {
      while ((this.accLen - this.accReadOff) >= MIN_FRAME_SIZE) {
        int start = this.accReadOff;
        int frameSize = u16le(this.acc, start);
        int stream = u16le(this.acc, start + 2);
        if (frameSize < MIN_FRAME_SIZE || !FrameCodec.isKnownStreamHash(stream)) {
          this.accReadOff = 0;
          this.accLen = 0;
          chCtx.close();
          return;
        }
        if ((this.accLen - start) < frameSize) {
          break;
        }
        this.accReadOff += frameSize;
        if (cur.cryptEnabled()) {
          cur.dec().decodeInPlace(this.acc, start + 4, frameSize - 4);
        }
        int opcode = u16le(this.acc, start + 4);
        cur.recordRx(frameSize);
        if (stream == STREAM_HEARTBEAT && opcode == OPCODE_HEARTBEAT && frameSize == MIN_FRAME_SIZE) {
          cur.touch();
          continue;
        }
        int bodyLen = frameSize - MIN_FRAME_SIZE;
        byte[] body =
            bodyLen == 0
                ? EMPTY_BYTES
                : Arrays.copyOfRange(this.acc, start + MIN_FRAME_SIZE, start + frameSize);
        this.packetHandler.onPacket(cur, new Packet(opcode, body));
      }
    } finally {
      if (this.accReadOff >= this.accLen) {
        this.accReadOff = 0;
        this.accLen = 0;
      }
    }
  }

  private void pumpStageContext() {
    while ((this.accLen - this.accReadOff) >= MIN_FRAME_SIZE) {
      int start = this.accReadOff;
      int unread = this.accLen - start;
      int frameLen = u16le(this.acc, start);
      int stream = u16le(this.acc, start + 2);
      if (frameLen < MIN_FRAME_SIZE || !FrameCodec.isKnownStreamHash(stream)) {
        // Delegate to FrameCodec.validate for exact diagnostic reject classification.
        byte[] head = Arrays.copyOfRange(this.acc, start, start + Math.min(6, unread));
        FrameCodec.Verdict verdict = FrameCodec.validate(head, head.length);
        log.error(
            "[{}] ✘帧头非法 [{}] 前6B={} —— 立即断开（加密流不可重同步）",
            this.session,
            verdict.reject(),
            Hex.toHex(head, 0, head.length));
        closeOnProtocolError();
        return;
      }
      if (unread < frameLen) {
        return;
      }

      byte[] frameBytes = Arrays.copyOfRange(this.acc, start, start + frameLen);
      // Advance read offset before decrypt/dispatch so a failed callback cannot re-process bytes.
      this.accReadOff += frameLen;
      if (this.accReadOff >= this.accLen) {
        this.accReadOff = 0;
        this.accLen = 0;
      }

      if (this.session.cryptEnabled()) {
        this.session.dec().decodeInPlace(frameBytes, 4, frameLen - 4);
      }

      long now = System.nanoTime();
      long quietMillis =
          TimeUnit.NANOSECONDS.toMillis(
              KeepAliveScheduler.quietNanos(this.session.channel(), now, this.lastRxAtNanos));
      if (quietMillis >= 25_000 && !this.idleWarned) {
        log.warn(
            "[{}] transport had no inbound or successful outbound progress for {}ms (>=25s)",
            this.session,
            quietMillis);
      }
      this.idleWarned = quietMillis >= 25_000;
      this.lastRxAtNanos = now;

      FrameCodec.Decoded decoded = this.ctx.frameCodec().tryDecode(frameBytes, frameLen);
      if (decoded.frame() != null) {
        this.session.countRxFrame();
        Packet outer = decoded.frame();
        if (outer.opcode() == OPCODE_HEARTBEAT || FrameCodec.isHeartbeat(frameBytes)) {
          if (WireDiagnostics.frames()) {
            log.info("[{}] 心跳（0x73DE/op=0x0237，{}B）—— 保活，不回执", this.session, frameLen);
          }
          continue;
        }
        if (FrameCodec.isAdditionalHeader(frameBytes)) {
          log.warn(
              "[{}] 收到 0xFCAA AdditionalHeaderNetStream（内层未解）len={} body={}",
              this.session,
              frameLen,
              "[omitted]");
          continue;
        }
        Packet inner = FrameCodec.unwrapContainer(frameBytes);
        if (inner != null && this.ctx.opcodes().contains(inner.opcode())) {
          if (WireDiagnostics.frames()) {
            log.info(
                "[{}] 容器帧 0x73DE 外层op=0x{} → 内层 op=0x{} len={} body={}",
                this.session,
                Integer.toHexString(outer.opcode()).toUpperCase(),
                Integer.toHexString(inner.opcode()).toUpperCase(),
                inner.bodyLength(),
                FramePrivacy.preview(inner.opcode(), inner.body()));
          }
          dispatchStagePacket(inner);
        } else {
          if (inner != null) {
            log.warn(
                "[{}] 容器解包得到未知 op=0x{} —— 判为误匹配，按外层派发",
                this.session,
                Integer.toHexString(inner.opcode()).toUpperCase());
          }
          if (WireDiagnostics.frames()) {
            log.info(
                "[{}] 收帧 op=0x{} len={} body={}",
                this.session,
                Integer.toHexString(outer.opcode()).toUpperCase(),
                outer.bodyLength(),
                FramePrivacy.preview(outer.opcode(), outer.body()));
          }
          dispatchStagePacket(outer);
        }
      }
    }
  }

  private void dispatchStagePacket(Packet packet) {
    if (this.stage != Stage.GAME || !burstRequest(packet.opcode())) {
      this.stageHandler.onPacket(this.session, packet);
      return;
    }
    var channel = this.session.channel();
    boolean measure = WireDiagnostics.metrics();
    long start = measure ? System.nanoTime() : 0L;
    try (WriteBatchScope ignored = this.ctx.writeBatch(this.session)) {
      this.stageHandler.onPacket(this.session, packet);
    } finally {
      if (this.session.characterId() > 0) {
        switch (packet.opcode()) {
          case 26606, 37951, 53775, 55123, 65175 -> KeepAliveScheduler.loading(channel, true);
          case 36188, 36915 -> KeepAliveScheduler.loading(channel, false);
          default -> {}
        }
      }
      if (measure) {
        log.info("[phase4] handle op={} ns={}", packet.opcodeHex(), System.nanoTime() - start);
      }
    }
  }

  private static boolean burstRequest(int opcode) {
    return switch (opcode) {
      case 58300, 36015, 26606, 53775, 65175, 36188, 36915, 55123, 37951 -> true;
      default -> false;
    };
  }

  private void closeOnProtocolError() {
    if (this.session != null) {
      log.warn("[{}] 主动断开（协议错误）| {}", this.session, this.session.stats());
      this.session.channel().close();
    }
  }

  @Override
  public void channelInactive(ChannelHandlerContext chCtx) {
    Session cur = this.session;
    this.session = null;
    try {
      KeepAliveScheduler.stop(chCtx.channel());
      if (cur != null) {
        if (this.ctx != null) {
          log.info(
              "[{}] 断开 {} | {}",
              cur,
              cur.stats(),
              cur.cryptEnabled() ? "流密码已启用" : "未加密");
          if (WireDiagnostics.metrics()) {
            WriteBatchScope.Counts counts = WriteBatchScope.counts(chCtx.channel());
            log.info("[phase4] transport frames={} flushes={}", counts.frames(), counts.flushes());
          }
          this.stageHandler.onDisconnect(cur);
        } else if (this.packetHandler != null) {
          this.packetHandler.onDisconnect(cur);
        }
      }
    } finally {
      this.acc = EMPTY_BYTES;
      this.accReadOff = 0;
      this.accLen = 0;
      if (cur != null) {
        this.standaloneSessions.remove(cur);
      }
    }
  }

  @Override
  public void exceptionCaught(ChannelHandlerContext chCtx, Throwable cause) {
    log.warn("[{}] 连接异常: {}", this.session != null ? this.session : chCtx.channel(), cause.toString());
    chCtx.close();
  }

  private static int u16le(byte[] buf, int off) {
    return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
  }
}
