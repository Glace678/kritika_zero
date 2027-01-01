// 【模块职责】在 Netty 连接上接收并向阶段处理器分派有界消息。
// 【上游入口与下游输出】TcpService 安装此处理器，交付连接事件和消息给所属阶段。
// 【线程模型与不变量】单连接事件循环保持顺序；缓冲的所有权与通道生命周期一致。
// 【安全修改指南（供人类与轻量 AI 阅读）】用自有正常回环会话验证有序收发和关闭。
package org.jfzr.net;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.jfzr.game.GameContext;
import org.jfzr.handler.StageHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeRegistry;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ConnectionHandler extends ChannelDuplexHandler {
  private static final Logger log = LoggerFactory.getLogger(ConnectionHandler.class);
  public static final int PRE_AUTH_MAX_ACC_BYTES = 4096;
  static final String PROP_WORLD_STATUS_MAX_LIFETIME_SEC = "jfzr.net.worldStatusMaxLifetimeSec";
  static final int DEFAULT_WORLD_STATUS_MAX_LIFETIME_SEC = 45;
  private static final int MIN_ACC_CAPACITY = 4096;
  private static final int SHRINK_THRESHOLD_BYTES = 64 * 1024;
  private final GameContext ctx;
  private final SessionManager sessions;
  private final FrameCodec frameCodec;
  private final OpcodeRegistry opcodes;
  private final Stage stage;
  private final StageHandler handler;
  private final LongSupplier nanoClock;
  private final InboundRateLimiter rateLimiter;
  private final long maxLifetimeMillis;
  private Session session;
  private byte[] acc;
  private int defaultAccCapacity;
  private int accPos;
  private int accLen;
  private long lastRxAtNanos;
  private ScheduledFuture<?> maxLifetimeFuture;
  private boolean idleWarned;
  private boolean additionalHeaderWarned;
  private boolean unknownContainerOpcodeWarned;
  private boolean unwritableLogged;
  private boolean authenticated;
  private boolean closed;
  private boolean disconnectDelivered;
  private boolean pumpScheduled;

  public ConnectionHandler(GameContext gameContext, Stage inputStage, StageHandler stageHandler) {
    this(
        gameContext,
        gameContext != null ? gameContext.sessions() : null,
        gameContext != null ? gameContext.frameCodec() : null,
        gameContext != null ? gameContext.opcodes() : null,
        inputStage,
        stageHandler,
        System::nanoTime,
        -1L);
  }

  ConnectionHandler(
      SessionManager inputSessions,
      FrameCodec inputFrameCodec,
      OpcodeRegistry inputOpcodes,
      Stage inputStage,
      StageHandler stageHandler) {
    this(
        null,
        inputSessions,
        inputFrameCodec,
        inputOpcodes,
        inputStage,
        stageHandler,
        System::nanoTime,
        -1L);
  }

  public ConnectionHandler(
      SessionManager sessionManager,
      FrameCodec codec,
      OpcodeRegistry opcodeRegistry,
      Stage inputStage,
      StageHandler stageHandler,
      LongSupplier clock) {
    this(null, sessionManager, codec, opcodeRegistry, inputStage, stageHandler, clock, -1L);
  }

  ConnectionHandler(
      SessionManager sessionManager,
      FrameCodec codec,
      OpcodeRegistry opcodeRegistry,
      Stage inputStage,
      StageHandler stageHandler,
      LongSupplier clock,
      long worldStatusMaxLifetimeMillis) {
    this(
        null,
        sessionManager,
        codec,
        opcodeRegistry,
        inputStage,
        stageHandler,
        clock,
        worldStatusMaxLifetimeMillis);
  }

  private ConnectionHandler(
      GameContext gameContext,
      SessionManager sessionManager,
      FrameCodec codec,
      OpcodeRegistry opcodeRegistry,
      Stage inputStage,
      StageHandler stageHandler,
      LongSupplier clock,
      long worldStatusMaxLifetimeMillis) {
    this.ctx = gameContext;
    this.sessions = sessionManager;
    this.frameCodec = codec;
    this.opcodes = opcodeRegistry;
    this.stage = inputStage;
    this.handler = stageHandler;
    this.nanoClock = clock;
    this.rateLimiter = new InboundRateLimiter(inputStage);
    this.maxLifetimeMillis = resolveMaxLifetimeMillis(inputStage, worldStatusMaxLifetimeMillis);
  }

  private static long resolveMaxLifetimeMillis(Stage inputStage, long overrideMillis) {
    if (inputStage != Stage.WORLD_STATUS) {
      return 0L;
    }
    if (overrideMillis > 0L) {
      return overrideMillis;
    }
    return resolveWorldStatusMaxLifetimeMillis();
  }

  static long resolveWorldStatusMaxLifetimeMillis() {
    String raw = System.getProperty(PROP_WORLD_STATUS_MAX_LIFETIME_SEC);
    if (raw != null && !raw.isBlank()) {
      try {
        int parsed = Integer.parseInt(raw.trim());
        if (parsed > 0) {
          return TimeUnit.SECONDS.toMillis(parsed);
        }
      } catch (NumberFormatException ignored) {
        log.warn(
            "Invalid integer property {}='{}', using default {}s",
            PROP_WORLD_STATUS_MAX_LIFETIME_SEC,
            raw,
            DEFAULT_WORLD_STATUS_MAX_LIFETIME_SEC);
      }
    }
    return TimeUnit.SECONDS.toMillis(DEFAULT_WORLD_STATUS_MAX_LIFETIME_SEC);
  }

  public void channelActive(ChannelHandlerContext channelContext) {
    this.closed = false;
    this.authenticated = false;
    this.disconnectDelivered = false;
    this.pumpScheduled = false;
    this.unwritableLogged = false;
    this.idleWarned = false;
    this.additionalHeaderWarned = false;
    this.unknownContainerOpcodeWarned = false;
    this.rateLimiter.reset();
    this.session = new Session(this.sessions.nextId(), channelContext.channel(), this.stage);
    this.sessions.add(this.session);
    this.defaultAccCapacity =
        Math.min(
            this.rateLimiter.maxAccBytes(),
            Math.max(MIN_ACC_CAPACITY, this.frameCodec.dumpLimit() * 4));
    this.acc = null;
    this.accPos = 0;
    this.accLen = 0;
    this.lastRxAtNanos = this.nanoClock.getAsLong();
    log.info("[{}] 客户端接入 {}", this.stage.label(), this.session.remote());
    ReadIdleHandler.bindAuthProbe(
        channelContext.channel(),
        this.stage == Stage.WORLD_STATUS ? null : this::isSessionAuthenticated);
    this.handler.onConnect(this.session);
    this.syncAuthenticationState();
    if (!this.closed) {
      this.acc = new byte[Math.min(this.defaultAccCapacity, this.effectiveMaxAccBytes())];
    }
    this.scheduleMaxLifetime(channelContext);
    if (this.ctx != null
        && this.stage != Stage.WORLD_STATUS
        && this.frameCodec.mode() == FrameCodec.Mode.FRAMED) {
      this.ctx.startKeepAlive(this.session);
    }
  }

  private void scheduleMaxLifetime(ChannelHandlerContext channelContext) {
    this.cancelMaxLifetime();
    if (this.stage != Stage.WORLD_STATUS || this.maxLifetimeMillis <= 0L) {
      return;
    }
    if (this.closed || !channelContext.channel().isOpen()) {
      return;
    }
    this.maxLifetimeFuture =
        channelContext
            .executor()
            .schedule(
                () -> this.onMaxLifetimeExpired(channelContext),
                this.maxLifetimeMillis,
                TimeUnit.MILLISECONDS);
  }

  private void onMaxLifetimeExpired(ChannelHandlerContext channelContext) {
    this.maxLifetimeFuture = null;
    if (this.closed || !channelContext.channel().isOpen()) {
      return;
    }
    log.warn(
        "[{}] WORLD_STATUS 连接达到最大存活时长 ({}ms) —— 主动断开 | {}",
        new Object[] {
          this.session,
          this.maxLifetimeMillis,
          this.session == null ? "-" : this.session.stats()
        });
    this.c_close(channelContext, "WORLD_STATUS 最大存活超时");
  }

  private void cancelMaxLifetime() {
    ScheduledFuture<?> future = this.maxLifetimeFuture;
    if (future != null) {
      this.maxLifetimeFuture = null;
      future.cancel(false);
    }
  }

  public void channelRead(ChannelHandlerContext channelContext, Object message) {
    ByteBuf inputBuffer = (ByteBuf) message;

    try {
      if (!this.isDispatchOpen()) {
        this.discardBuffered();
        return;
      }
      if (!this.authenticated) {
        this.syncAuthenticationState();
      }
      int readableBytes = inputBuffer.readableBytes();
      if (readableBytes <= 0) {
        return;
      }

      this.session.countRx(readableBytes);
      if (this.frameCodec.mode() != FrameCodec.Mode.DUMP) {
        if (!this.rateLimiter.tryConsumeBytes(this.nanoClock.getAsLong(), readableBytes)) {
          log.warn(
              "[{}] 入站字节速率超限 ({}+{} > {} B/s) —— 断开连接",
              new Object[] {
                this.session,
                this.rateLimiter.windowBytes(),
                readableBytes,
                this.rateLimiter.maxBytesPerSec()
              });
          this.c_close("入站字节超限");
          return;
        }
        if (!this.appendFromBuf(inputBuffer, readableBytes)) {
          return;
        }
        this.pump();
        return;
      }

      if (this.stage != Stage.WORLD_STATUS) {
        ReadIdleHandler.recordReadProgress(this.session.channel());
      }
      log.info("[{}] 原始 {} 字节: [omitted]", this.session, readableBytes);
      if (this.handler instanceof StageHandler.RawObserver observer) {
        byte[] rawBytes = new byte[readableBytes];
        inputBuffer.readBytes(rawBytes);
        observer.onRawData(this.session, rawBytes, readableBytes);
      } else {
        inputBuffer.skipBytes(readableBytes);
      }
    } catch (Exception readFailure) {
      log.error(
          "[{}] 处理数据失败: {}", new Object[] {this.session, readFailure.toString(), readFailure});
      this.closed = true;
      this.discardBuffered();
      channelContext.close();
    } finally {
      ReferenceCountUtil.release(message);
    }
  }

  private void pump() {
    int dispatchedInPump = 0;
    while (this.accLen - this.accPos >= 6 && this.isDispatchOpen()) {
      int avail = this.accLen - this.accPos;
      FrameCodec.Verdict verdict = FrameCodec.validate(this.acc, this.accPos, avail);
      if (verdict.reject() == FrameCodec.Reject.NEED_MORE
          || verdict.reject() == FrameCodec.Reject.INCOMPLETE) {
        this.compactIfNeeded();
        return;
      }
      if (verdict.fatal()) {
        log.error(
            "[{}] ✘帧头非法 [{}] 前6B={} —— 立即断开（加密流不可重同步）",
            new Object[] {
              this.session, verdict.reject(), Hex.toHex(this.acc, this.accPos, Math.min(6, avail))
            });
        this.c_close("协议错误");
        return;
      }
      long now = this.nanoClock.getAsLong();
      if (!this.allowDispatch(dispatchedInPump, now)) {
        return;
      }

      int frameLength = verdict.header().totalLength();
      byte[] frameBytes = new byte[frameLength];
      System.arraycopy(this.acc, this.accPos, frameBytes, 0, frameLength);
      // Advance O(1) read cursor instead of O(N) memmove on every frame inside a multi-frame burst.
      this.accPos += frameLength;
      if (this.accPos >= this.accLen) {
        this.accPos = 0;
        this.accLen = 0;
        this.shrinkAccIfNeeded();
      }
      if (this.session.cryptEnabled()) {
        this.session.dec().decodeInPlace(frameBytes, 4, frameLength - 4);
      }

      dispatchedInPump++;
      if (this.deliverFrame(frameBytes, frameLength)) {
        this.updateIdleWatch(now);
        ReadIdleHandler.recordReadProgress(this.session.channel());
      }
    }
    if (!this.isDispatchOpen()) {
      this.discardBuffered();
    }
  }

  private boolean allowDispatch(int dispatchedInPump, long nowNanos) {
    boolean unauth = this.isUnauthenticatedStage();
    int perReadLimit = this.effectivePerReadLimit(unauth);
    if (dispatchedInPump >= perReadLimit) {
      if (unauth) {
        log.warn(
            "[{}] 未认证阶段单次读派发帧数超限 ({}/{}) —— 断开连接",
            this.session,
            dispatchedInPump + 1,
            perReadLimit);
        this.c_close("单次读帧超限");
      } else {
        this.compactIfNeeded();
        this.scheduleDeferredPump();
      }
      return false;
    }
    if (!this.rateLimiter.tryConsumeFrame(nowNanos)) {
      log.warn(
          "[{}] 入站帧速率超限 (1s={}/{}, 100ms={}/{}) —— 断开连接",
          new Object[] {
            this.session,
            this.rateLimiter.windowFrames() + 1,
            this.rateLimiter.maxFramesPerSec(),
            this.rateLimiter.subWindowFrames() + 1,
            this.rateLimiter.maxBurstFramesPer100Ms()
          });
      this.c_close("帧速率超限");
      return false;
    }
    return true;
  }

  private boolean isUnauthenticatedStage() {
    if (this.stage == Stage.WORLD_STATUS || this.stage == Stage.GATEWAY) {
      return true;
    }
    return this.session == null || this.session.account().isEmpty();
  }

  private int effectivePerReadLimit(boolean unauth) {
    int configured = this.rateLimiter.maxFramesPerRead();
    if (unauth) {
      return Math.min(configured, InboundRateLimiter.DEFAULT_MAX_FRAMES_PER_READ_UNAUTH);
    }
    return configured;
  }

  private void scheduleDeferredPump() {
    if (this.pumpScheduled || !this.isDispatchOpen()) {
      return;
    }
    this.pumpScheduled = true;
    this.session
        .channel()
        .eventLoop()
        .schedule(this::resumeDeferredPump, 1L, TimeUnit.MILLISECONDS);
  }

  private void resumeDeferredPump() {
    this.pumpScheduled = false;
    if (!this.isDispatchOpen()) {
      this.discardBuffered();
      return;
    }
    this.pump();
  }

  private void updateIdleWatch(long now) {
    long quietMillis =
        TimeUnit.NANOSECONDS.toMillis(
            KeepAliveScheduler.quietNanos(this.session.channel(), now, this.lastRxAtNanos));
    if (quietMillis >= 25_000 && !this.idleWarned) {
      log.warn(
          "[{}] transport had no inbound progress for {}ms (>=25s)",
          this.session,
          quietMillis);
    }
    this.idleWarned = quietMillis >= 25_000;
    this.lastRxAtNanos = now;
  }

  private boolean deliverFrame(byte[] frameBytes, int frameLength) {
    FrameCodec.Decoded decoded = this.frameCodec.tryDecode(frameBytes, frameLength);
    Packet outerPacket = decoded.frame();
    if (outerPacket == null) {
      if (this.stage == Stage.WORLD_STATUS) {
        this.c_close("世界状态畸形帧");
      }
      return false;
    }
    this.session.countRxFrame();
    if (FrameCodec.isAdditionalHeader(frameBytes)) {
      return this.handleAdditionalHeader(frameLength);
    }
    if (outerPacket.opcode() == FrameCodec.OP_HEARTBEAT || FrameCodec.isHeartbeat(frameBytes)) {
      return this.handleHeartbeat(frameLength);
    }
    this.dispatchDecoded(frameBytes, outerPacket);
    this.syncAuthenticationState();
    if (this.stage == Stage.WORLD_STATUS) {
      return false;
    }
    return this.isDispatchOpen();
  }

  private boolean isPreAuthStage() {
    if (this.stage == Stage.WORLD_STATUS) {
      return true;
    }
    return (this.stage == Stage.GAME || this.stage == Stage.GATEWAY)
        && (this.session == null || this.session.account().isEmpty());
  }

  private boolean isSessionAuthenticated() {
    return !this.closed
        && this.session != null
        && !this.session.isRevoked()
        && !this.isPreAuthStage();
  }

  private void syncAuthenticationState() {
    if (this.authenticated || this.closed || this.session == null) {
      return;
    }
    if (!this.isPreAuthStage()) {
      this.authenticated = true;
      ReadIdleHandler.markAuthenticated(this.session.channel());
    }
  }

  @Override
  public void write(ChannelHandlerContext channelContext, Object message, ChannelPromise promise)
      throws Exception {
    if (!this.authenticated) {
      this.syncAuthenticationState();
    }
    channelContext.write(message, promise);
  }

  private int effectiveMaxAccBytes() {
    int configuredMax = this.rateLimiter.maxAccBytes();
    return this.isPreAuthStage() ? Math.min(PRE_AUTH_MAX_ACC_BYTES, configuredMax) : configuredMax;
  }

  private boolean handleHeartbeat(int frameLength) {
    this.syncAuthenticationState();
    if (this.isPreAuthStage()) {
      return false;
    }
    if (WireDiagnostics.frames()) {
      log.info("[{}] 心跳（0x73DE/op=0x0237，{}B）—— 保活，不回执", this.session, frameLength);
    }
    return true;
  }

  private boolean handleAdditionalHeader(int frameLength) {
    if (this.isPreAuthStage()) {
      log.warn(
          "[{}] 未认证会话收到 0xFCAA AdditionalHeaderNetStream len={} —— 断开连接",
          this.session,
          frameLength);
      this.c_close("未认证额外头帧");
      return false;
    }
    if (!this.additionalHeaderWarned) {
      this.additionalHeaderWarned = true;
      log.warn(
          "[{}] 收到 0xFCAA AdditionalHeaderNetStream（内层未解，后续同类帧将抑制日志）len={} body={}",
          new Object[] {this.session, frameLength, "[omitted]"});
    }
    return false;
  }

  private void dispatchDecoded(byte[] frameBytes, Packet outerPacket) {
    Packet innerPacket = FrameCodec.unwrapContainer(frameBytes);
    if (innerPacket != null && this.opcodes != null && this.opcodes.contains(innerPacket.opcode())) {
      if (WireDiagnostics.frames()) {
        log.info(
            "[{}] 容器帧 0x73DE 外层op=0x{} → 内层 op=0x{} len={} body={}",
            new Object[] {
              this.session,
              Integer.toHexString(outerPacket.opcode()).toUpperCase(),
              Integer.toHexString(innerPacket.opcode()).toUpperCase(),
              innerPacket.bodyLength(),
              org.jfzr.protocol.FramePrivacy.preview(innerPacket.opcode(), innerPacket.body())
            });
      }
      this.dispatch(innerPacket);
      return;
    }
    if (innerPacket != null) {
      if (!this.unknownContainerOpcodeWarned) {
        this.unknownContainerOpcodeWarned = true;
        log.warn(
            "[{}] 容器解包得到未知 op=0x{} —— 判为误匹配，按外层派发（后续同类帧将抑制日志）",
            this.session,
            Integer.toHexString(innerPacket.opcode()).toUpperCase());
      } else if (WireDiagnostics.frames()) {
        log.debug(
            "[{}] 容器解包得到未知 op=0x{} —— 判为误匹配，按外层派发",
            this.session,
            Integer.toHexString(innerPacket.opcode()).toUpperCase());
      }
    }
    if (WireDiagnostics.frames()) {
      log.info(
          "[{}] 收帧 op=0x{} len={} body={}",
          new Object[] {
            this.session,
            Integer.toHexString(outerPacket.opcode()).toUpperCase(),
            outerPacket.bodyLength(),
            org.jfzr.protocol.FramePrivacy.preview(outerPacket.opcode(), outerPacket.body())
          });
    }
    this.dispatch(outerPacket);
  }

  private void dispatch(Packet packet) {
    if (this.stage != Stage.GAME || !burstRequest(packet.opcode())) {
      this.handler.onPacket(this.session, packet);
      return;
    }

    var channel = this.session.channel();
    boolean measure = WireDiagnostics.metrics();
    long start = measure ? System.nanoTime() : 0;
    try (var ignored =
        this.ctx != null ? this.ctx.writeBatch(this.session) : WriteBatchScope.open(channel)) {
      this.handler.onPacket(this.session, packet);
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
      // List/select, stage/sector load, return to village and both StageLoaded forms.
      case 58300, 36015, 26606, 53775, 65175, 36188, 36915, 55123, 37951 -> true;
      default -> false;
    };
  }

  private boolean appendFromBuf(ByteBuf src, int len) {
    int maxAcc = this.effectiveMaxAccBytes();
    int rem = this.accLen - this.accPos;
    long projected = (long) rem + len;
    if (projected > maxAcc) {
      log.warn(
          "[{}] 入站累计缓冲超限 ({} > {} B, preAuth={}) —— 断开连接",
          new Object[] {this.session, projected, maxAcc, this.isPreAuthStage()});
      this.c_close("累计缓冲超限");
      return false;
    }
    if (this.acc == null) {
      this.acc = new byte[Math.max(1, Math.min(this.defaultAccCapacity, maxAcc))];
    }
    if (this.accPos > 0 && this.accLen + len > this.acc.length) {
      this.compactIfNeeded();
    }
    if (this.accLen + len > this.acc.length) {
      int needed = this.accLen + len;
      int nextCap = Math.min(maxAcc, Math.max(this.acc.length * 2, needed));
      byte[] grown = new byte[nextCap];
      rem = this.accLen - this.accPos;
      if (rem > 0) {
        System.arraycopy(this.acc, this.accPos, grown, 0, rem);
      }

      this.acc = grown;
      this.accPos = 0;
      this.accLen = rem;
    }
    src.readBytes(this.acc, this.accLen, len);
    this.accLen += len;
    return true;
  }

  private void shrinkAccIfNeeded() {
    int threshold = Math.max(SHRINK_THRESHOLD_BYTES, this.defaultAccCapacity);
    if (this.acc != null && this.acc.length > threshold) {
      this.acc = new byte[this.defaultAccCapacity];
    }
  }

  private void clearAcc() {
    this.acc = null;
    this.accPos = 0;
    this.accLen = 0;
  }

  public int accCapacity() {
    return this.acc == null ? 0 : this.acc.length;
  }

  private void compactIfNeeded() {
    if (this.accPos == 0) {
      return;
    }

    int rem = this.accLen - this.accPos;
    if (rem > 0) {
      System.arraycopy(this.acc, this.accPos, this.acc, 0, rem);
    }
    this.accPos = 0;
    this.accLen = rem;
  }

  private boolean isDispatchOpen() {
    return !this.closed
        && this.session != null
        && !this.session.isRevoked()
        && !this.session.shutdownRequested()
        && this.session.channel() != null
        && this.session.channel().isActive();
  }

  private void discardBuffered() {
    this.accPos = 0;
    this.accLen = 0;
  }

  public int bufferedBytes() {
    return this.acc == null ? 0 : this.accLen - this.accPos;
  }

  @Override
  public void userEventTriggered(ChannelHandlerContext channelContext, Object evt) throws Exception {
    if (evt == ReadIdleHandler.ReadIdleEvent.READER_IDLE) {
      int buffered = this.accLen - this.accPos;
      log.warn(
          "[{}] 读空闲超时 stage={} bufferedBytes={} | {}",
          new Object[] {
            this.session,
            this.stage.label(),
            buffered,
            this.session == null ? "-" : this.session.stats()
          });
      this.c_close(channelContext, "读空闲超时");
      return;
    }
    super.userEventTriggered(channelContext, evt);
  }

  private void c_close(String reason) {
    this.c_close(null, reason);
  }

  private void c_close(ChannelHandlerContext channelContext, String reason) {
    this.closed = true;
    this.pumpScheduled = false;
    this.cancelMaxLifetime();
    this.discardBuffered();
    this.clearAcc();
    if (this.session != null) {
      log.warn("[{}] 主动断开（{}）| {}", new Object[] {this.session, reason, this.session.stats()});
      this.session.channel().close();
      return;
    }
    if (channelContext != null) {
      channelContext.close();
    }
  }

  public void channelInactive(ChannelHandlerContext channelContext) {
    this.closed = true;
    this.pumpScheduled = false;
    this.cancelMaxLifetime();
    this.discardBuffered();
    this.acc = null;
    if (this.session != null && !this.disconnectDelivered) {
      log.info(
          "[{}] 断开 {} | {}",
          new Object[] {
            this.session, this.session.stats(), this.session.cryptEnabled() ? "流密码已启用" : "未加密"
          });
      if (WireDiagnostics.metrics()) {
        var counts = WriteBatchScope.counts(channelContext.channel());
        log.info("[phase4] transport frames={} flushes={}", counts.frames(), counts.flushes());
      }
      Session closing = this.session;
      this.disconnectDelivered = true;
      try {
        if (this.ctx != null) {
          this.ctx.observeReturneeExit(closing);
        }
        if (this.handler instanceof StageHandler.DisconnectObserver observer) {
          observer.onDisconnect(closing);
        }
      } finally {
        this.sessions.remove(closing);
        this.clearAcc();
      }
      return;
    }
    this.clearAcc();
  }

  @Override
  public void channelWritabilityChanged(ChannelHandlerContext channelContext) {
    var channel = channelContext.channel();
    boolean writable = channel.isWritable();
    boolean transitioned = WriteBatchScope.onWritabilityChanged(channel, writable);
    if (!writable && transitioned && !this.unwritableLogged) {
      this.unwritableLogged = true;
      Object target = this.session != null ? this.session : channel.remoteAddress();
      log.warn(
          "[{}] 出站缓冲触及高水位（channel 暂不可写），pendingBytes={}",
          target,
          WriteBatchScope.pendingOutboundBytes(channel));
    } else if (writable && transitioned) {
      this.unwritableLogged = false;
    }
    channelContext.fireChannelWritabilityChanged();
  }

  @Override
  public void handlerRemoved(ChannelHandlerContext channelContext) {
    this.cancelMaxLifetime();
  }

  public void exceptionCaught(ChannelHandlerContext channelContext, Throwable error) {
    log.warn("[{}] 连接异常: {}", this.session, error.toString());
    this.closed = true;
    this.cancelMaxLifetime();
    this.discardBuffered();
    channelContext.close();
  }
}
