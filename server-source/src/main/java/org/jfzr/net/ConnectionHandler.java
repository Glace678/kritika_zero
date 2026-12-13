package org.jfzr.net;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;
import java.util.concurrent.TimeUnit;
import org.jfzr.game.GameContext;
import org.jfzr.handler.StageHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ConnectionHandler extends ChannelInboundHandlerAdapter {
  private static final Logger log = LoggerFactory.getLogger(ConnectionHandler.class);
  private final GameContext ctx;
  private final Stage stage;
  private final StageHandler handler;
  private Session session;
  private byte[] acc;
  private int accPos;
  private int accLen;
  private long lastRxAtNanos;
  private boolean idleWarned;

  public ConnectionHandler(GameContext var1, Stage var2, StageHandler var3) {
    this.ctx = var1;
    this.stage = var2;
    this.handler = var3;
  }

  public void channelActive(ChannelHandlerContext var1) {
    this.session = new Session(this.ctx.sessions().nextId(), var1.channel(), this.stage);
    this.ctx.sessions().add(this.session);
    this.acc = new byte[this.ctx.frameCodec().dumpLimit() * 4];
    this.lastRxAtNanos = System.nanoTime();
    log.info("[{}] \u5ba2\u6237\u7aef\u63a5\u5165 {}", this.stage.label(), this.session.remote());
    this.handler.onConnect(this.session);
    if (this.stage != Stage.WORLD_STATUS && this.ctx.frameCodec().mode() == FrameCodec.Mode.FRAMED) {
      this.ctx.startKeepAlive(this.session);
    }
  }

  public void channelRead(ChannelHandlerContext var1, Object var2) {
    ByteBuf var3 = (ByteBuf)var2;

    try {
      int var4 = var3.readableBytes();
      if (var4 <= 0) {
        return;
      }

      this.session.countRx(var4);
      if (this.ctx.frameCodec().mode() != FrameCodec.Mode.DUMP) {
        this.appendFromBuf(var3, var4);
        this.pump();
        return;
      }

      byte[] var5 = new byte[var4];
      var3.readBytes(var5);
      log.info("[{}] \u539f\u59cb {} \u5b57\u8282: {}", new Object[]{this.session, var4, "[omitted]"});
      this.handler.onRawData(this.session, var5, var4);
    } catch (Exception var9) {
      log.error("[{}] \u5904\u7406\u6570\u636e\u5931\u8d25: {}", new Object[]{this.session, var9.toString(), var9});
      var1.close();
    } finally {
      ReferenceCountUtil.release(var2);
    }
  }

  private void pump() {
    while (this.accLen - this.accPos >= 6) {
      int avail = this.accLen - this.accPos;
      FrameCodec.Verdict var1 = FrameCodec.validate(this.acc, this.accPos, avail);
      if (var1.reject() == FrameCodec.Reject.NEED_MORE || var1.reject() == FrameCodec.Reject.INCOMPLETE) {
        this.compactIfNeeded();
        return;
      }

      if (var1.fatal()) {
        log.error(
          "[{}] \u2718\u5e27\u5934\u975e\u6cd5 [{}] \u524d6B={} \u2014\u2014 \u7acb\u5373\u65ad\u5f00\uff08\u52a0\u5bc6\u6d41\u4e0d\u53ef\u91cd\u540c\u6b65\uff09",
          new Object[]{this.session, var1.reject(), Hex.toHex(this.acc, this.accPos, Math.min(6, avail))}
        );
        this.c_close();
        return;
      }

      int var2 = var1.header().totalLength();
      byte[] var3 = new byte[var2];
      System.arraycopy(this.acc, this.accPos, var3, 0, var2);
      // Advance O(1) read cursor instead of O(N) memmove on every frame inside a multi-frame burst.
      this.accPos += var2;
      if (this.accPos >= this.accLen) {
        this.accPos = 0;
        this.accLen = 0;
      }
      if (this.session.cryptEnabled()) {
        this.session.dec().decodeInPlace(var3, 4, var2 - 4);
      }

      long now = System.nanoTime();
      long quietMillis = TimeUnit.NANOSECONDS.toMillis(
          KeepAliveScheduler.quietNanos(this.session.channel(), now, this.lastRxAtNanos));
      if (quietMillis >= 25_000 && !this.idleWarned) {
        log.warn("[{}] transport had no inbound or successful outbound progress for {}ms (>=25s)",
            this.session, quietMillis);
      }
      this.idleWarned = quietMillis >= 25_000;
      this.lastRxAtNanos = now;
      FrameCodec.Decoded var8 = this.ctx.frameCodec().tryDecode(var3, var2);
      if (var8.frame() != null) {
        this.session.countRxFrame();
        Packet var9 = var8.frame();
        if (var9.opcode() == 567 || FrameCodec.isHeartbeat(var3)) {
          if (WireDiagnostics.frames()) {
            log.info("[{}] \u5fc3\u8df3\uff080x73DE/op=0x0237\uff0c{}B\uff09\u2014\u2014 \u4fdd\u6d3b\uff0c\u4e0d\u56de\u6267", this.session, var2);
          }
          continue;
        }

        if (FrameCodec.isAdditionalHeader(var3)) {
          log.warn(
            "[{}] \u6536\u5230 0xFCAA AdditionalHeaderNetStream\uff08\u5185\u5c42\u672a\u89e3\uff09len={} body={}",
            new Object[]{this.session, var2, "[omitted]"}
          );
          continue;
        }

        Packet var10 = FrameCodec.unwrapContainer(var3);
        if (var10 != null && this.ctx.opcodes().contains(var10.opcode())) {
          if (WireDiagnostics.frames()) {
            log.info(
              "[{}] \u5bb9\u5668\u5e27 0x73DE \u5916\u5c42op=0x{} \u2192 \u5185\u5c42 op=0x{} len={} body={}",
              new Object[]{
                this.session,
                Integer.toHexString(var9.opcode()).toUpperCase(),
                Integer.toHexString(var10.opcode()).toUpperCase(),
                var10.bodyLength(),
                org.jfzr.protocol.FramePrivacy.preview(var10.opcode(), var10.body())
              }
            );
          }
          this.dispatch(var10);
        } else if (var10 != null) {
          log.warn(
            "[{}] \u5bb9\u5668\u89e3\u5305\u5f97\u5230\u672a\u77e5 op=0x{} \u2014\u2014 \u5224\u4e3a\u8bef\u5339\u914d\uff0c\u6309\u5916\u5c42\u6d3e\u53d1",
            this.session,
            Integer.toHexString(var10.opcode()).toUpperCase()
          );
          if (WireDiagnostics.frames()) {
            log.info(
              "[{}] \u6536\u5e27 op=0x{} len={} body={}",
              new Object[]{
                this.session, Integer.toHexString(var9.opcode()).toUpperCase(), var9.bodyLength(), org.jfzr.protocol.FramePrivacy.preview(var9.opcode(), var9.body())
              }
            );
          }
          this.dispatch(var9);
        } else {
          if (WireDiagnostics.frames()) {
            log.info(
              "[{}] \u6536\u5e27 op=0x{} len={} body={}",
              new Object[]{
                this.session, Integer.toHexString(var9.opcode()).toUpperCase(), var9.bodyLength(), org.jfzr.protocol.FramePrivacy.preview(var9.opcode(), var9.body())
              }
            );
          }
          this.dispatch(var9);
        }
      }

    }
  }

  private void dispatch(Packet packet) {
    if (this.stage != Stage.GAME || !burstRequest(packet.opcode())) {
      this.handler.onPacket(this.session, packet);
      return;
    }

    var channel = this.session.channel();
    boolean measure = WireDiagnostics.metrics();
    long start = measure ? System.nanoTime() : 0;
    try (var ignored = this.ctx.writeBatch(this.session)) {
      this.handler.onPacket(this.session, packet);
    } finally {
      if (this.session.characterId() > 0) {
        switch (packet.opcode()) {
          case 26606, 37951, 53775, 55123, 65175 -> KeepAliveScheduler.loading(channel, true);
          case 36188, 36915 -> KeepAliveScheduler.loading(channel, false);
          default -> { }
        }
      }

      if (measure) {
        log.info("[phase4] handle op={} ns={}", packet.opcodeHex(), System.nanoTime() - start);
      }
    }
  }

  private static boolean burstRequest(int opcode) {
    return switch (opcode) {
      // List/select, stage/sector load, return to village and both StageLoaded forms.
      case 58300, 36015, 26606, 53775, 65175, 36188, 36915, 55123, 37951 -> true;
      default -> false;
    };
  }

  private void appendFromBuf(ByteBuf src, int len) {
    if (this.accPos > 0 && this.accLen + len > this.acc.length) {
      this.compactIfNeeded();
    }
    if (this.accLen + len > this.acc.length) {
      int nextCap = Math.max(this.acc.length * 2, this.accLen + len);
      byte[] grown = new byte[nextCap];
      int rem = this.accLen - this.accPos;
      if (rem > 0) System.arraycopy(this.acc, this.accPos, grown, 0, rem);
      this.acc = grown;
      this.accPos = 0;
      this.accLen = rem;
    }
    src.readBytes(this.acc, this.accLen, len);
    this.accLen += len;
  }

  private void compactIfNeeded() {
    if (this.accPos == 0) return;
    int rem = this.accLen - this.accPos;
    if (rem > 0) {
      System.arraycopy(this.acc, this.accPos, this.acc, 0, rem);
    }
    this.accPos = 0;
    this.accLen = rem;
  }

  private void c_close() {
    if (this.session != null) {
      log.warn("[{}] \u4e3b\u52a8\u65ad\u5f00\uff08\u534f\u8bae\u9519\u8bef\uff09| {}", this.session, this.session.stats());
      this.session.channel().close();
    }
  }

  public void channelInactive(ChannelHandlerContext var1) {
    if (this.session != null) {
      log.info(
        "[{}] \u65ad\u5f00 {} | {}",
        new Object[]{this.session, this.session.stats(), this.session.cryptEnabled() ? "\u6d41\u5bc6\u7801\u5df2\u542f\u7528" : "\u672a\u52a0\u5bc6"}
      );
      if (WireDiagnostics.metrics()) {
        var counts = WriteBatchScope.counts(var1.channel());
        log.info("[phase4] transport frames={} flushes={}", counts.frames(), counts.flushes());
      }
      this.handler.onDisconnect(this.session);
      this.ctx.sessions().remove(this.session);
    }
  }

  public void exceptionCaught(ChannelHandlerContext var1, Throwable var2) {
    log.warn("[{}] \u8fde\u63a5\u5f02\u5e38: {}", this.session, var2.toString());
    var1.close();
  }
}
