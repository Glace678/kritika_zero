/*
 * 【模块职责】用真正的对端事件循环验证 0x1DD9 生效与观察不依赖广域战斗锁。
 * 【上游入口与下游输出】复用正常陪练自有角色夹具；经 RoleBusinessFrames 生成标准帧，从 GameContext 下发。
 * 【线程模型与不变量】监控测试持旧战斗锁，分别观察双事件循环，旧房与异线程不得写身份。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只用固定零玩家种子的新副本，不连接线上服务或真实玩家数据库。
 */
package org.jfzr.data;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.config.ServerConfig;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleScenePlayerNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.quest.QuestXmlCorpus;

public final class RoomIdentityOwnerRegression {
  private static final int IDENTITY = RoleScenePlayerNativeCodec.OPCODE;
  private static final String SEED_SHA = "46f543883b09ebea2d2de9dfe7cb9350d66c265a71ecd413ccb2831642be865e";

  private static void need(boolean yes, String problem) {
    if (!yes) {
      throw new AssertionError(problem);
    }
  }

  private static GameContext setup(String[] args) throws Exception {
    Path source = Path.of(args[0]).toRealPath();
    Path output = Path.of(args[1]).toRealPath();
    Path original = Path.of(args[2]).toRealPath();
    need(SEED_SHA.equals(QuestXmlCorpus.digest(source)), "wrong approved test seed");
    need(!output.startsWith(original) && output.getFileName().toString().startsWith("owned-loop-"),
        "not a private scratch directory");
    Path dbFile = Files.copy(source, output.resolve("test-only.db"));
    System.setProperty("jfzr.db.path", dbFile.toString());
    System.setProperty("jfzr.resource.root", original.toString());
    System.setProperty("jfzr.frame.mode", "framed");
    try (var database = new Database(dbFile.toString())) {
      var prepare = NormalPracticeStageTrial.class.getDeclaredMethod("setup", Database.class, Path.class);
      prepare.setAccessible(true);
      prepare.invoke(null, database, original);
    }
    var config = ServerConfig.load();
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, new Database(dbFile.toString(), config.soloBalance()));
  }

  private record Actor(Session session, Packet packet) {}

  private static Actor seat(GameContext game, Channel channel) {
    var account = game.accounts().findOrCreate("identity-owner-fixture", "");
    var role = game.characters().create(account.id(), 0, "IdentityProof", 28);
    need(role != null, "normal creation failed");
    var session = new Session("identity-owner-fixture", channel, Stage.GAME);
    session.account("identity-owner-fixture");
    session.accountId(account.id());
    session.selectCharacter(role);
    var frames = new RoleBusinessFrames(game);
    var scene = frames.scene(session, new float[] {1, 0, 2});
    session.playerSerial(scene.actorSerial());
    var packet = frames.scenePlayer(frames.snapshot(session.account(), role, true), scene, session);
    RoleScenePlayerNativeCodec.decode(packet.body());
    return new Actor(session, packet);
  }

  private static void requireBlocked(AtomicReference<Thread> observed) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      var owner = observed.get();
      if (owner.getState() == Thread.State.BLOCKED
          && Arrays.stream(owner.getStackTrace()).anyMatch(frame ->
              "org.jfzr.protocol.StageCombatState".equals(frame.getClassName())
                  && "noteFrame".equals(frame.getMethodName()))) {
        return;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("legacy identity did not block");
  }

  private static void observe(GameContext game, Actor actor, Channel observer, boolean legacy) throws Exception {
    var session = actor.session();
    var combat = session.stageRoom().combat();
    var started = new CountDownLatch(1);
    var thread = new AtomicReference<Thread>();
    io.netty.util.concurrent.Future<?> sent;
    synchronized (combat) {
      sent = session.channel().eventLoop().submit(() -> {
        thread.set(Thread.currentThread());
        started.countDown();
        game.sendRaw(session, actor.packet());
      });
      need(started.await(5, TimeUnit.SECONDS), "owner start timeout");
      if (legacy) {
        requireBlocked(thread);
      } else {
        sent.get(5, TimeUnit.SECONDS);
        observer.eventLoop().submit(() -> {
          need(!session.channel().eventLoop().inEventLoop(), "not an independent observer");
          need(combat.playerSerial() == session.playerSerial(), "volatile identity publication failed");
        }).get(5, TimeUnit.SECONDS);
      }
    }
    sent.get(5, TimeUnit.SECONDS);
    need(combat.playerSerial() == session.playerSerial(), "identity publication after release failed");
  }

  private static void requireRejected(Runnable call) {
    try {
      call.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("non-current owner could mutate room identity");
  }

  private static void ownership(Actor actor, Channel observer) throws Exception {
    var session = actor.session();
    var old = session.stageRoom().combat();
    observer.eventLoop().submit(() ->
        requireRejected(() -> old.noteFrame(session, 0, IDENTITY, actor.packet().body())))
        .get(5, TimeUnit.SECONDS);
    session.channel().eventLoop().submit(() -> {
      session.leaveStageRoom();
      requireRejected(() -> old.noteFrame(session, 0, IDENTITY, actor.packet().body()));
      need(session.stageRoom().combat().playerSerial() == 0, "stale identity reached replacement room");
    }).get(5, TimeUnit.SECONDS);
  }

  private static Channel connect(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new Bootstrap().group(group).channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter()).connect(address).syncUninterruptibly().channel();
  }

  private static final class FrameInbox extends ChannelInboundHandlerAdapter {
    private final LinkedBlockingQueue<byte[]> output;
    private final AtomicReference<Throwable> failure;
    private byte[] remainder = new byte[0];

    FrameInbox(LinkedBlockingQueue<byte[]> output, AtomicReference<Throwable> failure) {
      this.output = output;
      this.failure = failure;
    }

    private void accept(ByteBuf input) {
      int received = input.readableBytes();
      int combined = Math.addExact(remainder.length, received);
      need(combined <= FrameCodec.MAX_FRAME_BYTES, "oversized local observation");
      byte[] bytes = Arrays.copyOf(remainder, combined);
      input.readBytes(bytes, remainder.length, received);
      int offset = 0;
      while (offset < combined) {
        var verdict = FrameCodec.validate(bytes, offset, combined - offset);
        need(!verdict.fatal(), "invalid local frame header: " + verdict.reject());
        if (!verdict.ok()) {
          break;
        }
        int next = offset + verdict.header().totalLength();
        if (verdict.header().opcode() == IDENTITY) {
          output.add(Arrays.copyOfRange(bytes, offset + FrameCodec.HEADER_LEN, next));
        }
        offset = next;
      }
      remainder = Arrays.copyOfRange(bytes, offset, combined);
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object message) {
      var input = (ByteBuf) message;
      try {
        accept(input);
      } finally {
        input.release();
      }
    }

    @Override
    public void channelInactive(ChannelHandlerContext context) {
      if (remainder.length != 0) {
        failure.compareAndSet(null, new IllegalStateException("incomplete local frame at close"));
      }
      context.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
      failure.compareAndSet(null, cause);
      context.close();
    }
  }

  private static Channel listen(
      MultiThreadIoEventLoopGroup group, LocalAddress addr, LinkedBlockingQueue<byte[]> output,
      AtomicReference<Throwable> receiveFailure) {
    return new ServerBootstrap().group(group).channel(LocalServerChannel.class)
        .childHandler(new ChannelInitializer<LocalChannel>() {
          @Override
          protected void initChannel(LocalChannel channel) {
            channel.pipeline().addLast(new FrameInbox(output, receiveFailure));
          }
        }).bind(addr).syncUninterruptibly().channel();
  }

  public static void main(String[] args) throws Exception {
    boolean legacy = args.length > 3 && "legacy".equals(args[3]);
    var owner = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var peer = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var server = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("room-identity-owner-regression");
    var outbound = new LinkedBlockingQueue<byte[]>();
    var receiveFailure = new AtomicReference<Throwable>();
    int wireBytes;
    try (var game = setup(args)) {
      var listener = listen(server, address, outbound, receiveFailure);
      var channel = connect(owner, address);
      var observer = connect(peer, address);
      var actor = channel.eventLoop().submit(() -> seat(game, channel)).get(8, TimeUnit.SECONDS);
      observe(game, actor, observer, legacy);
      byte[] delivered = outbound.poll(5, TimeUnit.SECONDS);
      need(Arrays.equals(actor.packet().body(), delivered), "encoded identity bytes changed");
      if (!legacy) {
        ownership(actor, observer);
      }
      wireBytes = actor.packet().bodyLength();
      channel.close().syncUninterruptibly();
      observer.close().syncUninterruptibly();
      listener.close().syncUninterruptibly();
    } finally {
      owner.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      peer.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      server.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
    var failure = receiveFailure.get();
    if (failure != null) {
      throw new AssertionError("test endpoint received an undecodable stream", failure);
    }
    System.out.printf("ROOM_IDENTITY pid=%d blocked=%s wireBytes=%d exact=true staleReject=%s%n",
        ProcessHandle.current().pid(), legacy, wireBytes, !legacy);
  }
}
