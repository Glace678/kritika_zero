/*
 * 【模块职责】验证普通本人进图位置上报在实际房间事件循环中脱离旧战斗监视器。
 * 【上游入口与下游输出】正常更新位置经 GameHandler；只从拥有者观测当前实际接受的位置。
 * 【线程模型与不变量】独立 Netty LocalChannel，测试线程持原战斗锁，不模拟线上游戏或第三方流量。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用固定零玩家投影的新副本，不能用真实玩家库。
 */
package org.jfzr.data;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageObservation;

public final class RoomMotionOwnerRegression {
  private static final int POSITION_SYNC = 43186;

  private static void need(boolean value, String reason) {
    if (!value) {
      throw new AssertionError(reason);
    }
  }

  private static GameContext fixture(String[] args) throws Exception {
    var setup = RoomIdentityOwnerRegression.class.getDeclaredMethod("setup", String[].class);
    setup.setAccessible(true);
    return (GameContext) setup.invoke(null, (Object) args);
  }

  private static Session seat(GameContext game, Channel channel) {
    var account = game.accounts().findOrCreate("motion-owner-fixture", "");
    var role = game.characters().create(account.id(), 0, "MotionProof", 28);
    need(role != null, "normal role creation failed");
    var session = new Session("motion-owner-fixture", channel, Stage.GAME);
    session.account("motion-owner-fixture");
    session.accountId(account.id());
    session.selectCharacter(role);
    session.currentStage("RgEvent_Training02");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("owned-motion-test");
    var frames = new RoleBusinessFrames(game);
    var scene = frames.scene(session, new float[] {1, 0, 2});
    session.playerSerial(scene.actorSerial());
    session.sceneDirection(new float[] {scene.dx(), scene.dy(), scene.dz()});
    session.scenePosition(new float[] {scene.x(), scene.y(), scene.z()});
    game.sendRaw(session, frames.scenePlayer(frames.snapshot(session.account(), role, false), scene, session));
    session.identityFrameSent(true);
    return session;
  }

  private static Packet step(Session session) {
    var move = new Packet(POSITION_SYNC, new PacketWriter().u32(session.playerSerial())
        .f32(4).f32(0).f32(6).u32(0).toByteArray());
    var positions = LootPositionCodec.read(move.opcode(), move.body());
    need(positions.size() == 1 && positions.getFirst().serial() == session.playerSerial(),
        "owner's ordinary position shape rejected");
    return move;
  }

  private static void proveOldBlock(AtomicReference<Thread> reference) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    while (System.nanoTime() < deadline) {
      var thread = reference.get();
      if (thread.getState() == Thread.State.BLOCKED
          && Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
              "org.jfzr.protocol.StageCombatState".equals(frame.getClassName())
                  && "observeMotion".equals(frame.getMethodName()))) {
        return;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("original position route did not block on the expected monitor");
  }

  private static void compare(GameHandler game, Session session, Packet move, boolean legacy) throws Exception {
    var original = session.stageRoom().combat();
    var started = new CountDownLatch(1);
    var reference = new AtomicReference<Thread>();
    Future<?> routed;
    synchronized (original) {
      routed = session.channel().eventLoop().submit(() -> {
        reference.set(Thread.currentThread());
        started.countDown();
        game.onPacket(session, move);
      });
      need(started.await(5, TimeUnit.SECONDS), "owner event not scheduled");
      if (legacy) {
        proveOldBlock(reference);
      } else {
        routed.get(5, TimeUnit.SECONDS);
      }
    }
    routed.get(5, TimeUnit.SECONDS);
    session.channel().eventLoop().submit(() -> {
      var observations = new StageObservation();
      original.observeStage(observations.next(System.nanoTime()));
      var frame = observations.read().getFirst();
      need(frame.x() == 4 && frame.y() == 0 && frame.z() == 6, "normal movement not committed exactly");
      need(frame.enemyCount() == 0 && original.settlementEpoch() == 0 && !original.settlementDone(),
          "movement changed actors or settlement");
    }).get(5, TimeUnit.SECONDS);
  }

  private static void refused(Runnable task) {
    try {
      task.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("stale or off-owner write was accepted");
  }

  private static void stale(Session session, Packet move, Channel observer) throws Exception {
    var original = session.stageRoom().combat();
    observer.eventLoop().submit(() -> {
      need(!session.channel().eventLoop().inEventLoop(), "observer shared owner loop");
      refused(() -> original.observeMotion(session, move));
    }).get(5, TimeUnit.SECONDS);
    session.channel().eventLoop().submit(() -> {
      session.leaveStageRoom();
      refused(() -> original.observeMotion(session, move));
      var observations = new StageObservation();
      session.stageRoom().combat().observeStage(observations.next(System.nanoTime()));
      need(Double.isNaN(observations.read().getFirst().x()), "departed motion reached new room");
    }).get(5, TimeUnit.SECONDS);
  }

  private static Channel connect(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new Bootstrap().group(group).channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter()).connect(address).syncUninterruptibly().channel();
  }

  private static Channel listen(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new ServerBootstrap().group(group).channel(LocalServerChannel.class)
        .childHandler(new ChannelInitializer<LocalChannel>() {
          @Override
          protected void initChannel(LocalChannel channel) {
            channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext context, Object message) {
                ReferenceCountUtil.release(message);
              }
            });
          }
        }).bind(address).syncUninterruptibly().channel();
  }

  public static void main(String[] args) throws Exception {
    boolean legacy = args.length > 3 && "legacy".equals(args[3]);
    var owner = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var peer = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var server = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("normal-motion-owner-regression");
    try (var game = fixture(args)) {
      var handler = new GameHandler(game);
      var listener = listen(server, address);
      var channel = connect(owner, address);
      var observer = connect(peer, address);
      var session = channel.eventLoop().submit(() -> seat(game, channel)).get(8, TimeUnit.SECONDS);
      var movement = step(session);
      compare(handler, session, movement, legacy);
      if (!legacy) {
        stale(session, movement, observer);
      }
      System.out.printf("ROOM_MOTION pid=%d blocked=%s accepted=4,0,6 staleRejected=%s settlement=false%n",
          ProcessHandle.current().pid(), legacy, !legacy);
      channel.close().syncUninterruptibly();
      observer.close().syncUninterruptibly();
      listener.close().syncUninterruptibly();
    } finally {
      owner.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      peer.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      server.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }
}
