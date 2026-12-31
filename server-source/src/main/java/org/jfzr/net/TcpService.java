// 【模块职责】创建并管理服务器的 Netty TCP 监听及处理器管线。
// 【上游入口与下游输出】启动层提供监听参数和事件循环组，服务安装 ConnectionHandler。
// 【线程模型与不变量】区分共享组与服务所有权，关闭不应误释放其他监听资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】用本机回环验证启动、连接及正常关闭。
package org.jfzr.net;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.AdaptiveRecvByteBufAllocator;
import io.netty.channel.ChannelFuture;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jfzr.game.GameContext;
import org.jfzr.handler.StageHandler;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TcpService implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(TcpService.class);
  static final long QUOTA_REJECT_WARN_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(5);
  private final String bindAddress;
  private final int port;
  private final Stage stage;
  private final StageHandler handler;
  private final GameContext ctx;
  private final ConnectionQuota quota;
  private final ConnectionRateLimiter rateLimiter;
  private final long readerIdleMillis;
  private final Supplier<ConnectionHandler> handlerFactory;
  private final LongSupplier nanoClock;
  private final long quotaRejectWarnWindowNanos;
  private final RejectWarnThrottle quotaRejectWarnThrottle = new RejectWarnThrottle();
  private final RejectWarnThrottle rateLimitRejectWarnThrottle = new RejectWarnThrottle();
  private EventLoopGroup boss;
  private EventLoopGroup worker;
  private final boolean ownsBoss;
  private final boolean ownsWorker;
  private int boundPort;
  private ChannelFuture bindFuture;

  public TcpService(
      String inputBindAddress,
      int inputPort,
      Stage inputStage,
      StageHandler inputHandler,
      GameContext inputCtx) {
    this(inputBindAddress, inputPort, inputStage, inputHandler, inputCtx, null, null);
  }

  public TcpService(
      String inputBindAddress,
      int inputPort,
      Stage inputStage,
      StageHandler inputHandler,
      GameContext inputCtx,
      EventLoopGroup sharedBoss,
      EventLoopGroup sharedWorker) {
    this(
        inputBindAddress,
        inputPort,
        inputStage,
        inputHandler,
        inputCtx,
        sharedBoss,
        sharedWorker,
        null,
        -1L,
        null);
  }

  public static TcpService withHandlerFactory(
      String inputBindAddress,
      int inputPort,
      Stage inputStage,
      StageHandler inputHandler,
      Supplier<ConnectionHandler> inputHandlerFactory) {
    return new TcpService(
        inputBindAddress,
        inputPort,
        inputStage,
        inputHandler,
        null,
        null,
        null,
        ConnectionQuota.shared(),
        -1L,
        inputHandlerFactory);
  }

  TcpService(
      String inputBindAddress,
      int inputPort,
      Stage inputStage,
      StageHandler inputHandler,
      GameContext inputCtx,
      EventLoopGroup sharedBoss,
      EventLoopGroup sharedWorker,
      ConnectionQuota inputQuota,
      long inputReaderIdleMillis,
      Supplier<ConnectionHandler> inputHandlerFactory) {
    this(
        inputBindAddress,
        inputPort,
        inputStage,
        inputHandler,
        inputCtx,
        sharedBoss,
        sharedWorker,
        inputQuota,
        ConnectionRateLimiter.shared(),
        inputReaderIdleMillis,
        inputHandlerFactory,
        System::nanoTime,
        QUOTA_REJECT_WARN_WINDOW_NANOS);
  }

  TcpService(
      String inputBindAddress,
      int inputPort,
      Stage inputStage,
      StageHandler inputHandler,
      GameContext inputCtx,
      EventLoopGroup sharedBoss,
      EventLoopGroup sharedWorker,
      ConnectionQuota inputQuota,
      ConnectionRateLimiter inputRateLimiter,
      long inputReaderIdleMillis,
      Supplier<ConnectionHandler> inputHandlerFactory) {
    this(
        inputBindAddress,
        inputPort,
        inputStage,
        inputHandler,
        inputCtx,
        sharedBoss,
        sharedWorker,
        inputQuota,
        inputRateLimiter,
        inputReaderIdleMillis,
        inputHandlerFactory,
        System::nanoTime,
        QUOTA_REJECT_WARN_WINDOW_NANOS);
  }

  TcpService(
      String inputBindAddress,
      int inputPort,
      Stage inputStage,
      StageHandler inputHandler,
      GameContext inputCtx,
      EventLoopGroup sharedBoss,
      EventLoopGroup sharedWorker,
      ConnectionQuota inputQuota,
      long inputReaderIdleMillis,
      Supplier<ConnectionHandler> inputHandlerFactory,
      LongSupplier inputNanoClock,
      long inputQuotaRejectWarnWindowNanos) {
    this(
        inputBindAddress,
        inputPort,
        inputStage,
        inputHandler,
        inputCtx,
        sharedBoss,
        sharedWorker,
        inputQuota,
        ConnectionRateLimiter.shared(),
        inputReaderIdleMillis,
        inputHandlerFactory,
        inputNanoClock,
        inputQuotaRejectWarnWindowNanos);
  }

  TcpService(
      String inputBindAddress,
      int inputPort,
      Stage inputStage,
      StageHandler inputHandler,
      GameContext inputCtx,
      EventLoopGroup sharedBoss,
      EventLoopGroup sharedWorker,
      ConnectionQuota inputQuota,
      ConnectionRateLimiter inputRateLimiter,
      long inputReaderIdleMillis,
      Supplier<ConnectionHandler> inputHandlerFactory,
      LongSupplier inputNanoClock,
      long inputQuotaRejectWarnWindowNanos) {
    this.bindAddress = inputBindAddress;
    this.port = inputPort;
    this.boundPort = inputPort;
    this.stage = inputStage;
    this.handler = inputHandler;
    this.ctx = inputCtx;
    this.quota = inputQuota == null ? ConnectionQuota.defaultFor(inputStage) : inputQuota;
    this.rateLimiter =
        inputRateLimiter == null ? ConnectionRateLimiter.shared() : inputRateLimiter;
    this.readerIdleMillis = inputReaderIdleMillis;
    this.handlerFactory = inputHandlerFactory;
    this.nanoClock = inputNanoClock == null ? System::nanoTime : inputNanoClock;
    this.quotaRejectWarnWindowNanos =
        inputQuotaRejectWarnWindowNanos > 0L
            ? inputQuotaRejectWarnWindowNanos
            : QUOTA_REJECT_WARN_WINDOW_NANOS;
    this.boss = sharedBoss;
    this.worker = sharedWorker;
    this.ownsBoss = sharedBoss == null;
    this.ownsWorker = sharedWorker == null;
  }

  ConnectionQuota quota() {
    return this.quota;
  }

  public static EventLoopGroup createSharedBoss() {
    return new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
  }

  public static EventLoopGroup createSharedWorker() {
    return new MultiThreadIoEventLoopGroup(
        Boolean.getBoolean("jfzr.p9.eco") ? 1 : 2, NioIoHandler.newFactory());
  }

  public static void shutdownGroup(EventLoopGroup group) {
    terminate(group);
  }

  public void start() throws InterruptedException {
    if (this.boss == null) {
      this.boss = createSharedBoss();
    }

    if (this.worker == null) {
      this.worker = createSharedWorker();
    }

    var bootstrap = listenerSettings().group(boss, worker).childHandler(new ChannelInitializer<SocketChannel>() {
      @Override
      protected void initChannel(SocketChannel socket) {
        initializeClientChannel(socket);
      }
    });
    bindFuture = bootstrap.bind(bindAddress, port).sync();
    boundPort = ((InetSocketAddress) bindFuture.channel().localAddress()).getPort();
    log.info("{} 已监听 {}:{}", stage.label(), bindAddress, boundPort);
  }

  private void initializeClientChannel(SocketChannel socket) {
    ConnectionRateLimiter.Decision rateDecision = rateLimiter.tryAcquire(stage, socket);
    if (!rateDecision.allowed()) {
      logRateLimitRejectionIfAllowed(socket, rateDecision);
      socket.close();
      return;
    }

    ConnectionQuota.AcquireResult acquired = quota.tryAcquire(socket);
    if (!acquired.allowed()) {
      logQuotaRejectionIfAllowed(socket, acquired);
      socket.close();
      return;
    }

    ConnectionQuota.Permit permit = acquired.permit();
    socket.closeFuture().addListener(ignored -> permit.release());
    socket.pipeline().addLast("quotaRelease", new QuotaReleaseHandler(permit));
    long idleMs =
        readerIdleMillis > 0L ? readerIdleMillis : ReadIdleHandler.resolveIdleTimeoutMs(stage);
    socket.pipeline().addLast("readIdle", new ReadIdleHandler(idleMs));
    ConnectionHandler connectionHandler =
        handlerFactory != null ? handlerFactory.get() : new ConnectionHandler(ctx, stage, handler);
    socket.pipeline().addLast("connection", connectionHandler);
  }

  private void logRateLimitRejectionIfAllowed(
      SocketChannel socket, ConnectionRateLimiter.Decision rateDecision) {
    if (!rateLimitRejectWarnThrottle.tryClaimWindow(
        nanoClock.getAsLong(), quotaRejectWarnWindowNanos)) {
      rateLimitRejectWarnThrottle.recordSuppressed();
      return;
    }
    long suppressed = rateLimitRejectWarnThrottle.drainSuppressed();
    if (suppressed > 0L) {
      log.warn(
          "[{}] 拒绝超速建连 stage={} remoteIp={} remote={} reason={} cps={} burst={} suppressed={}",
          new Object[] {
            stage.label(),
            stage.label(),
            rateDecision.remoteIp(),
            socket.remoteAddress(),
            rateDecision.reason(),
            rateDecision.maxCps(),
            rateDecision.maxBurst(),
            suppressed
          });
      return;
    }
    log.warn(
        "[{}] 拒绝超速建连 stage={} remoteIp={} remote={} reason={} cps={} burst={}",
        new Object[] {
          stage.label(),
          stage.label(),
          rateDecision.remoteIp(),
          socket.remoteAddress(),
          rateDecision.reason(),
          rateDecision.maxCps(),
          rateDecision.maxBurst()
        });
  }

  private void logQuotaRejectionIfAllowed(
      SocketChannel socket, ConnectionQuota.AcquireResult acquired) {
    if (!quotaRejectWarnThrottle.tryClaimWindow(
        nanoClock.getAsLong(), quotaRejectWarnWindowNanos)) {
      quotaRejectWarnThrottle.recordSuppressed();
      return;
    }
    long suppressed = quotaRejectWarnThrottle.drainSuppressed();
    if (suppressed > 0L) {
      log.warn(
          "[{}] 拒绝超额连接 remote={} reason={} global={}/{} perIp={}/{} suppressed={}",
          new Object[] {
            stage.label(),
            socket.remoteAddress(),
            acquired.reason(),
            acquired.activeGlobal(),
            acquired.maxGlobal(),
            acquired.activeForIp(),
            acquired.maxPerIp(),
            suppressed
          });
      return;
    }
    log.warn(
        "[{}] 拒绝超额连接 remote={} reason={} global={}/{} perIp={}/{}",
        new Object[] {
          stage.label(),
          socket.remoteAddress(),
          acquired.reason(),
          acquired.activeGlobal(),
          acquired.maxGlobal(),
          acquired.activeForIp(),
          acquired.maxPerIp()
        });
  }

  private static final class RejectWarnThrottle {
    private final AtomicBoolean warned = new AtomicBoolean(false);
    private final AtomicLong lastWarnNanos = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong suppressed = new AtomicLong(0L);

    private boolean tryClaimWindow(long nowNanos, long windowNanos) {
      if (!warned.get()) {
        if (lastWarnNanos.compareAndSet(Long.MIN_VALUE, nowNanos)) {
          warned.set(true);
          return true;
        }
        return false;
      }
      long last = lastWarnNanos.get();
      if (nowNanos - last < windowNanos) {
        return false;
      }
      return lastWarnNanos.compareAndSet(last, nowNanos);
    }

    private void recordSuppressed() {
      suppressed.incrementAndGet();
    }

    private long drainSuppressed() {
      return suppressed.getAndSet(0L);
    }
  }

  private static final class QuotaReleaseHandler extends ChannelInboundHandlerAdapter {
    private final ConnectionQuota.Permit permit;

    private QuotaReleaseHandler(ConnectionQuota.Permit permit) {
      this.permit = permit;
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
      permit.release();
      ctx.fireChannelInactive();
    }
  }

  private static ServerBootstrap listenerSettings() {
    return new ServerBootstrap()
        .channel(NioServerSocketChannel.class)
        .option(ChannelOption.SO_BACKLOG, 128)
        .option(ChannelOption.SO_REUSEADDR, true)
        .childOption(ChannelOption.TCP_NODELAY, true)
        .childOption(ChannelOption.SO_KEEPALIVE, true)
        .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(32 * 1024, 128 * 1024))
        .childOption(ChannelOption.RCVBUF_ALLOCATOR, new AdaptiveRecvByteBufAllocator(256, 2048, 65536));
  }

  public int port() {
    return boundPort;
  }

  public Stage stage() {
    return this.stage;
  }

  @Override
  public void close() {
    if (this.bindFuture != null) {
      var channel = this.bindFuture.channel();
      var close = channel.close();
      if (!channel.eventLoop().inEventLoop()) {
        close.awaitUninterruptibly(5, TimeUnit.SECONDS);
      }
    }
    if (ownsBoss) {
      terminate(boss);
    }
    if (ownsWorker) {
      terminate(worker);
    }
  }

  private static void terminate(EventLoopGroup group) {
    if (group == null) {
      return;
    }

    var stopped = group.shutdownGracefully(0, 5, TimeUnit.SECONDS);
    for (var executor : group) {
      if (executor.inEventLoop()) {
        return;
      }
      // Never wait for the current event loop itself.
    }
    if (!stopped.awaitUninterruptibly(5, TimeUnit.SECONDS)) {
      log.warn("Timed out waiting for TCP event loops to terminate");
    }
  }
}
