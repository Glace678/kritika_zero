package org.jfzr.net;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.AdaptiveRecvByteBufAllocator;
import io.netty.channel.ChannelFuture;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.jfzr.game.GameContext;
import org.jfzr.handler.StageHandler;
import org.jfzr.session.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TcpService implements AutoCloseable {
  private static final Logger log = LoggerFactory.getLogger(TcpService.class);
  private final String bindAddress;
  private final int port;
  private final Stage stage;
  private final StageHandler handler;
  private final GameContext ctx;
  private EventLoopGroup boss;
  private EventLoopGroup worker;
  private final boolean ownsGroups;
  private ChannelFuture bindFuture;

  public TcpService(String var1, int var2, Stage var3, StageHandler var4, GameContext var5) {
    this(var1, var2, var3, var4, var5, null, null);
  }

  public TcpService(String var1, int var2, Stage var3, StageHandler var4, GameContext var5,
      EventLoopGroup sharedBoss, EventLoopGroup sharedWorker) {
    this.bindAddress = var1;
    this.port = var2;
    this.stage = var3;
    this.handler = var4;
    this.ctx = var5;
    this.boss = sharedBoss;
    this.worker = sharedWorker;
    this.ownsGroups = (sharedBoss == null || sharedWorker == null);
  }

  public static EventLoopGroup createSharedBoss() {
    return new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
  }

  public static EventLoopGroup createSharedWorker() {
    return new MultiThreadIoEventLoopGroup(Boolean.getBoolean("jfzr.p9.eco") ? 1 : 2, NioIoHandler.newFactory());
  }

  public static void shutdownGroup(EventLoopGroup group) {
    terminate(group);
  }

  public void start() throws InterruptedException {
    if (this.boss == null) this.boss = createSharedBoss();
    if (this.worker == null) this.worker = createSharedWorker();
    ServerBootstrap var1 = new ServerBootstrap();
    ((ServerBootstrap)((ServerBootstrap)((ServerBootstrap)var1.group(this.boss, this.worker).channel(NioServerSocketChannel.class))
          .option(ChannelOption.SO_BACKLOG, 128))
        .option(ChannelOption.SO_REUSEADDR, true))
      .childOption(ChannelOption.TCP_NODELAY, true)
      .childOption(ChannelOption.SO_KEEPALIVE, true)
      .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(32 * 1024, 128 * 1024))
      .childOption(ChannelOption.RCVBUF_ALLOCATOR, new AdaptiveRecvByteBufAllocator(256, 2048, 65536))
      .childHandler(new ChannelInitializer<SocketChannel>() {
        {
          Objects.requireNonNull(TcpService.this);
        }

        protected void initChannel(SocketChannel var1) {
          var1.pipeline().addLast(new ChannelHandler[]{new ConnectionHandler(TcpService.this.ctx, TcpService.this.stage, TcpService.this.handler)});
        }
      });
    this.bindFuture = var1.bind(this.bindAddress, this.port).sync();
    log.info("{} \u5df2\u76d1\u542c {}:{}", new Object[]{this.stage.label(), this.bindAddress, this.port});
  }

  public int port() {
    return this.port;
  }

  public Stage stage() {
    return this.stage;
  }

  @Override
  public void close() {
    if (this.bindFuture != null) {
      var channel = this.bindFuture.channel();
      var close = channel.close();
      if (!channel.eventLoop().inEventLoop()) close.awaitUninterruptibly(5, TimeUnit.SECONDS);
    }
    if (this.ownsGroups) {
      terminate(this.boss);
      terminate(this.worker);
    }
  }

  private static void terminate(EventLoopGroup group) {
    if (group == null) return;
    var stopped = group.shutdownGracefully(0, 5, TimeUnit.SECONDS);
    for (var executor : group) {
      if (executor.inEventLoop()) return; // Never wait for the current event loop itself.
    }
    if (!stopped.awaitUninterruptibly(5, TimeUnit.SECONDS)) {
      log.warn("Timed out waiting for TCP event loops to terminate");
    }
  }
}
