package org.jfzr.net;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.AdaptiveRecvByteBufAllocator;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.net.InetSocketAddress;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.jfzr.game.GameContext;
import org.jfzr.handler.StageHandler;
import org.jfzr.protocol.PacketHandler;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Netty TCP server wrapper preserving MultiThreadIoEventLoopGroup / NioIoHandler compatibility
 * while enabling PooledByteBufAllocator and multi-worker I/O scaling.
 */
public final class TcpService implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(TcpService.class);

  private final String name;
  private final String bindAddress;
  private final int port;
  private final Stage stage;
  private final StageHandler stageHandler;
  private final GameContext ctx;
  private final SessionManager standaloneSessions;
  private final PacketHandler packetHandler;
  private EventLoopGroup boss;
  private EventLoopGroup worker;
  private ChannelFuture bindFuture;

  public TcpService(
      String bindAddress, int port, Stage stage, StageHandler handler, GameContext context) {
    this.name = stage.label();
    this.bindAddress = bindAddress;
    this.port = port;
    this.stage = Objects.requireNonNull(stage, "stage");
    this.stageHandler = Objects.requireNonNull(handler, "handler");
    this.ctx = Objects.requireNonNull(context, "context");
    this.standaloneSessions = context.sessions();
    this.packetHandler = null;
  }

  public TcpService(
      String name, String host, int port, SessionManager sessions, PacketHandler handler) {
    this.name = Objects.requireNonNull(name, "name");
    this.bindAddress = host == null || host.isBlank() ? "0.0.0.0" : host;
    this.port = port;
    this.stage = Stage.GAME;
    this.stageHandler = null;
    this.ctx = null;
    this.standaloneSessions = Objects.requireNonNull(sessions, "sessions");
    this.packetHandler = Objects.requireNonNull(handler, "handler");
  }

  public void start() throws InterruptedException {
    int workerThreads = Math.max(2, Runtime.getRuntime().availableProcessors() * 2);
    this.boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    this.worker = new MultiThreadIoEventLoopGroup(workerThreads, NioIoHandler.newFactory());
    ServerBootstrap bootstrap =
        new ServerBootstrap()
            .group(this.boss, this.worker)
            .channel(NioServerSocketChannel.class)
            .option(ChannelOption.SO_BACKLOG, 512)
            .option(ChannelOption.SO_REUSEADDR, true)
            .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
            .childOption(ChannelOption.TCP_NODELAY, true)
            .childOption(ChannelOption.SO_KEEPALIVE, true)
            .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
            .childOption(
                ChannelOption.WRITE_BUFFER_WATER_MARK,
                new WriteBufferWaterMark(32 * 1024, 128 * 1024))
            .childOption(
                ChannelOption.RCVBUF_ALLOCATOR,
                new AdaptiveRecvByteBufAllocator(256, 2048, 65536))
            .childHandler(
                new ChannelInitializer<SocketChannel>() {
                  @Override
                  protected void initChannel(SocketChannel ch) {
                    ConnectionHandler connHandler =
                        ctx != null
                            ? new ConnectionHandler(ctx, stage, stageHandler)
                            : new ConnectionHandler(standaloneSessions, packetHandler);
                    ch.pipeline().addLast("jfzr-conn", connHandler);
                  }
                });
    this.bindFuture = bootstrap.bind(this.bindAddress, this.port).sync();
    log.info("{} 已监听 {}:{}", this.name, this.bindAddress, boundPort());
  }

  public int port() { return this.port; }

  public int boundPort() {
    if (this.bindFuture != null
        && this.bindFuture.channel().localAddress() instanceof InetSocketAddress addr) {
      return addr.getPort();
    }
    return this.port;
  }

  public Stage stage() { return this.stage; }
  public SessionManager sessions() { return this.standaloneSessions; }

  @Override
  public void close() {
    if (this.bindFuture != null) {
      var channel = this.bindFuture.channel();
      var closeFuture = channel.close();
      if (!channel.eventLoop().inEventLoop()) {
        closeFuture.awaitUninterruptibly(5, TimeUnit.SECONDS);
      }
      this.bindFuture = null;
    }
    if (this.ctx == null && this.standaloneSessions != null) {
      this.standaloneSessions.closeAll();
    }
    terminate(this.boss);
    terminate(this.worker);
  }

  private static void terminate(EventLoopGroup group) {
    if (group == null) return;
    var stopped = group.shutdownGracefully(0, 5, TimeUnit.SECONDS);
    for (var executor : group) {
      if (executor.inEventLoop()) return;
    }
    if (!stopped.awaitUninterruptibly(5, TimeUnit.SECONDS)) {
      log.warn("Timed out waiting for TCP event loops to terminate");
    }
  }
}
