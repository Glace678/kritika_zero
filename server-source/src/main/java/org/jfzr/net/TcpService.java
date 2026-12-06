package org.jfzr.net;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import java.util.Objects;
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
  private ChannelFuture bindFuture;

  public TcpService(String var1, int var2, Stage var3, StageHandler var4, GameContext var5) {
    this.bindAddress = var1;
    this.port = var2;
    this.stage = var3;
    this.handler = var4;
    this.ctx = var5;
  }

  public void start() throws InterruptedException {
    this.boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    this.worker = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
    ServerBootstrap var1 = new ServerBootstrap();
    ((ServerBootstrap)((ServerBootstrap)((ServerBootstrap)var1.group(this.boss, this.worker).channel(NioServerSocketChannel.class))
          .option(ChannelOption.SO_BACKLOG, 128))
        .option(ChannelOption.SO_REUSEADDR, true))
      .childOption(ChannelOption.TCP_NODELAY, true)
      .childOption(ChannelOption.SO_KEEPALIVE, true)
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
    try {
      if (this.bindFuture != null) {
        this.bindFuture.channel().close().sync();
      }
    } catch (InterruptedException var5) {
      Thread.currentThread().interrupt();
    } finally {
      if (this.boss != null) {
        this.boss.shutdownGracefully();
      }

      if (this.worker != null) {
        this.worker.shutdownGracefully();
      }
    }
  }
}
