/* 【模块职责】验证真实加载门放行后才发布初始 NPC 名册，旧代际和复制的包体不会被认领。
 * 【上游入口与下游输出】自有角色与合法原生 NPC 包；GameContext 写入，旁观者读不可变名册。
 * 【线程模型与不变量】真正 Netty LocalChannel 分属两条事件循环；原有字节和清场逻辑不改。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅固定隔离种子；不连接云、外网或读取真实玩家库。
 */

package org.jfzr.data;

import static org.jfzr.testing.GameAssertions.require;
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
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class InitialNpcRosterGateRegression {
  private static final int NPC_SERIAL = 505801;
  private static final int BASE_SERIAL = Integer.getInteger("jfzr.baseNpcSerialStart", 900000);
  private static final int BASE_ACTOR = 0xF704;
  private static final String NPC = "AuthoredStageObserver";
  private static final int LOAD_END = 0x9F65;
  private static final int WAVE_ACTOR = 0x6D54;

  private static GameContext setup(String[] args) throws Exception {
    var method = RoomIdentityOwnerRegression.class.getDeclaredMethod("setup", String[].class);
    method.setAccessible(true);
    return (GameContext) method.invoke(null, (Object) args);
  }

  /** Existing product without the observation API is an intentional baseline red, not a linkage failure. */
  private static Object roster(StageRoom room) throws Exception {
    try {
      return StageRoom.class.getMethod("initialRoster").invoke(room);
    } catch (NoSuchMethodException absent) {
      return null;
    }
  }

  private static Packet seat(GameContext game, Session session) {
    var account = game.accounts().findOrCreate("initial-roster-fixture", "");
    var role = game.characters().create(account.id(), 0, "RosterProof", 28);
    require(role != null, "normal owned role creation");
    session.account("initial-roster-fixture");
    session.accountId(account.id());
    session.selectCharacter(role);
    session.currentStage("RgEvent_Training02");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("owner-roster");
    var roles = new RoleBusinessFrames(game);
    var scene = roles.scene(session, new float[] {1, 0, 2});
    session.playerSerial(scene.actorSerial());
    var identity = roles.scenePlayer(roles.snapshot(session.account(), role, false), scene, session);
    game.sendPacket(session, identity);
    return new Packet(WAVE_ACTOR, WaveSpawner.buildCreateNpc(
        new WaveSpawner.WaveNpc(NPC, 1, 2, 0, 0, 1, 1, "", 1, 1, 1, 620),
        NPC_SERIAL, scene.actorSerial()));
  }

  private record ActorFrames(Packet wave, Packet base) {}

  private static ActorFrames registerOnOwner(GameContext game, Session session, Packet wave) {
    var room = session.stageRoom();
    game.sendPacket(session, wave);
    int baseId = room.combat().baseSerial(0);
    require(baseId == BASE_SERIAL && room.combat().baseSerial(0) == baseId, "entry ordinal identity drifted");
    session.questNpc(baseId, NPC);
    var base = new Packet(BASE_ACTOR,
        StageCombatState.buildCreatePopInfoNpc(0, baseId, session.playerSerial(), 620, 620));
    game.sendRaw(session, base);
    var registered = room.combat().monsterSerials();
    require(registered.size() == 2 && registered.containsKey(NPC_SERIAL) && registered.containsKey(BASE_SERIAL),
        "production sender did not register wave and base NPC");
    return new ActorFrames(wave, base);
  }

  private static Packet load(GameContext game, Session session) throws Exception {
    var frames = new StageBusinessFrames(game);
    var room = session.stageRoom();
    var load = frames.loadEnd(session);
    require(roster(room) == null, "load end encoding published a roster before actual wire");
    game.sendRaw(session, new Packet(LOAD_END, load.body().clone()));
    require(roster(room) == null, "equal body bytes claimed the roster");
    require(session.gate().open("authored-load"), "suspend loading gate required");
    game.sendPacket(session, load);
    require(roster(room) == null, "roster published while load was suspended");
    return load;
  }

  private static ActorFrames register(GameContext game, Session session, Packet wave) throws Exception {
    var room = session.stageRoom();
    require(roster(room) == null, "new room exposed roster before observing NPCs");
    var started = new CountDownLatch(1);
    var running = new AtomicReference<Thread>();
    boolean legacy = Boolean.getBoolean("fixture.actorRegistryLegacy");
    io.netty.util.concurrent.Future<ActorFrames> registered;
    synchronized (room.combat()) {
      registered = session.channel().eventLoop().submit(() -> {
        running.set(Thread.currentThread());
        started.countDown();
        return registerOnOwner(game, session, wave);
      });
      require(started.await(5, TimeUnit.SECONDS), "real actor registration did not start");
      if (legacy) {
        waitForActorMonitor(running);
      } else {
        registered.get(5, TimeUnit.SECONDS);
      }
      require(roster(room) == null, "uncommitted registration presented a complete roster");
    }
    var frames = registered.get(5, TimeUnit.SECONDS);
    System.out.printf("ACTOR_REGISTRY_LANE pid=%d registrationBlocked=%s packets=2%n",
        ProcessHandle.current().pid(), legacy);
    return frames;
  }

  private static void waitForActorMonitor(AtomicReference<Thread> running) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    while (System.nanoTime() < deadline) {
      var thread = running.get();
      if (thread.getState() == Thread.State.BLOCKED
          && Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
              "org.jfzr.protocol.StageCombatState".equals(frame.getClassName())
                  && "noteFrame".equals(frame.getMethodName()))) {
        return;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("original actor registration did not wait in noteFrame");
  }

  private static void verifyCaptureBlocked(AtomicReference<Thread> running) throws Exception {
    long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    while (System.nanoTime() < limit) {
      var thread = running.get();
      if (thread.getState() == Thread.State.BLOCKED
          && Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
              "org.jfzr.protocol.StageCombatState".equals(frame.getClassName())
                  && "captureEntryRoster".equals(frame.getMethodName()))) {
        return;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("original gate release did not block in initial roster capture");
  }

  private static void release(GameContext game, Session session) throws Exception {
    var started = new CountDownLatch(1);
    var running = new AtomicReference<Thread>();
    boolean legacy = Boolean.getBoolean("fixture.rosterLegacy");
    io.netty.util.concurrent.Future<Integer> released;
    synchronized (session.stageRoom().combat()) {
      released = session.channel().eventLoop().submit(() -> {
        running.set(Thread.currentThread());
        started.countDown();
        return session.gate().close(session, (owner, opcode, body) ->
            game.sendRaw(owner, new Packet(opcode, body)), "authored ready");
      });
      require(started.await(5, TimeUnit.SECONDS), "real gate release did not start");
      if (legacy) {
        verifyCaptureBlocked(running);
      } else {
        require(released.get(5, TimeUnit.SECONDS) == 1 && roster(session.stageRoom()) != null,
            "real gate release waited for unrelated room monitor");
      }
    }
    require(released.get(5, TimeUnit.SECONDS) == 1, "real gate did not release exactly one load end");
    System.out.printf("ROSTER_COMMIT_LANE pid=%d captureBlocked=%s published=true%n",
        ProcessHandle.current().pid(), legacy);
  }

  private static void examine(StageRoom room) throws Exception {
    Object published = roster(room);
    require(published != null, "actual Gate release did not publish real registered actors");
    var immutable = (Map<?, ?>) published.getClass().getMethod("actors").invoke(published);
    require(immutable.size() == 2 && immutable.containsKey(NPC_SERIAL) && immutable.containsKey(BASE_SERIAL),
        "observer saw partial/foreign roster");
    inspect(immutable.get(NPC_SERIAL));
    inspect(immutable.get(BASE_SERIAL));
  }

  private static void inspect(Object actor) throws Exception {
    var type = actor.getClass();
    require(NPC.equals(type.getMethod("npcId").invoke(actor))
        && "HOSTILE".equals(type.getMethod("kind").invoke(actor).toString())
        && Boolean.TRUE.equals(type.getMethod("alive").invoke(actor))
        && Boolean.FALSE.equals(type.getMethod("destroyed").invoke(actor)), "initial NPC facts changed");
  }

  private static void awaitBlocked(AtomicReference<Thread> executing) throws Exception {
    long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    while (System.nanoTime() < limit) {
      var thread = executing.get();
      if (thread.getState() == Thread.State.BLOCKED
          && Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
              "org.jfzr.protocol.StageCombatState".equals(frame.getClassName())
                  && "baseSerial".equals(frame.getMethodName()))) {
        return;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("original base allocation monitor not observed");
  }

  private static void awaitSerial(Session session, boolean legacy) throws Exception {
    var room = session.stageRoom().combat();
    var started = new CountDownLatch(1);
    var executing = new AtomicReference<Thread>();
    io.netty.util.concurrent.Future<Integer> issued;
    synchronized (room) {
      issued = session.channel().eventLoop().submit(() -> {
        executing.set(Thread.currentThread());
        started.countDown();
        return room.baseSerial(1);
      });
      require(started.await(5, TimeUnit.SECONDS), "allocation did not start");
      if (legacy) {
        awaitBlocked(executing);
      } else {
        require(issued.get(5, TimeUnit.SECONDS) == BASE_SERIAL + 1, "owner allocation blocked or rewound");
      }
    }
    require(issued.get(5, TimeUnit.SECONDS) == BASE_SERIAL + 1, "next ordinal did not retain monotonic namespace");
  }

  private static void mustReject(Runnable work) {
    try {
      work.run();
    } catch (IllegalStateException handled) {
      return;
    }
    throw new AssertionError("alien lane or retired room allocated an actor serial");
  }

  private static Packet reentry(GameContext game, Session session, boolean legacy) throws Exception {
    var room = session.stageRoom();
    var first = roster(room);
    room.combat().setCurrentSector(session, "Sector01");
    require(roster(room) == first, "ordinary duplicate discarded earlier roster");
    require(room.combat().baseSerial(0) == BASE_SERIAL, "ordinary duplicate changed base serial");
    room.combat().enterSectorAfterGate(session, "Sector01");
    require(room.combat().baseSerial(0) == BASE_SERIAL + 2, "same-name authoritative entry re-used old serial");
    require(roster(room) == null, "same-name reentry retained roster");
    var stale = new StageBusinessFrames(game).loadEnd(session);
    require(session.gate().open("stale-generation-fixture"), "suspend loading gate required");
    game.sendPacket(session, stale);
    room.combat().enterSectorAfterGate(session, "Sector01");
    session.gate().close(session, (owner, opcode, body) ->
        game.sendRaw(owner, new Packet(opcode, body)), "same-name test ready");
    require(roster(room) == null, "same old body pointer crossed generation");
    session.leaveStageRoom();
    require(roster(room) == null, "retired room leaked old roster");
    if (!legacy) {
      mustReject(() -> room.combat().baseSerial(1));
    }
    require(session.stageRoom().combat().baseSerial(0) == BASE_SERIAL, "fresh room inherited prior namespace");
    return stale;
  }

  private static final class Inbox extends ChannelInboundHandlerAdapter {
    private final LinkedBlockingQueue<Packet> frames;
    private final AtomicReference<Throwable> failure;
    private byte[] tail = new byte[0];

    Inbox(LinkedBlockingQueue<Packet> frames, AtomicReference<Throwable> failure) {
      this.frames = frames;
      this.failure = failure;
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
      failure.compareAndSet(null, cause);
      context.close();
    }

    @Override
    public void channelInactive(ChannelHandlerContext context) {
      if (tail.length > 0) {
        failure.compareAndSet(null, new IllegalStateException("trailing partial local frame"));
      }
      context.fireChannelInactive();
    }

    @Override
    public void channelRead(ChannelHandlerContext context, Object input) {
      var buffer = (ByteBuf) input;
      try {
        receive(buffer);
      } finally {
        buffer.release();
      }
    }

    private void receive(ByteBuf buffer) {
      byte[] data = Arrays.copyOf(tail, tail.length + buffer.readableBytes());
      buffer.readBytes(data, tail.length, buffer.readableBytes());
      int next = 0;
      while (next < data.length) {
        var verdict = FrameCodec.validate(data, next, data.length - next);
        require(!verdict.fatal(), "invalid known normal frame");
        if (!verdict.ok()) {
          break;
        }
        int end = next + verdict.header().totalLength();
        int op = verdict.header().opcode();
        if (op == WAVE_ACTOR || op == BASE_ACTOR || op == LOAD_END) {
          frames.add(new Packet(op, Arrays.copyOfRange(data, next + FrameCodec.HEADER_LEN, end)));
        }
        next = end;
      }
      tail = Arrays.copyOfRange(data, next, data.length);
    }
  }

  private static Channel connect(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new Bootstrap().group(group).channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter()).connect(address).syncUninterruptibly().channel();
  }

  private static void verifyNext(LinkedBlockingQueue<Packet> wire, Packet expected) throws Exception {
    var actual = wire.poll(5, TimeUnit.SECONDS);
    require(actual != null && actual.opcode() == expected.opcode() && Arrays.equals(actual.body(), expected.body()),
        "exact normal wave or deferred load-end changed");
  }

  public static void main(String[] args) throws Exception {
    boolean legacy = args.length > 4 && "legacy".equals(args[4]);
    var owner = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var observer = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("actual-roster-gate-observer");
    var wire = new LinkedBlockingQueue<Packet>();
    var failure = new AtomicReference<Throwable>();
    try (var game = setup(args)) {
      org.jfzr.protocol.NpcClassifier.bindResourceRoot(args[3]);
      var listener = new ServerBootstrap().group(observer).channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel child) {
              child.pipeline().addLast(new Inbox(wire, failure));
            }
          }).bind(address).syncUninterruptibly().channel();
      var channel = connect(owner, address);
      var session = new Session("initial-roster-fixture", channel, Stage.GAME);
      var wave = channel.eventLoop().submit(() -> seat(game, session)).get(8, TimeUnit.SECONDS);
      var actors = register(game, session, wave);
      var loadEnd = channel.eventLoop().submit(() -> load(game, session)).get(8, TimeUnit.SECONDS);
      release(game, session);
      verifyNext(wire, actors.wave());
      verifyNext(wire, actors.base());
      verifyNext(wire, loadEnd);
      verifyNext(wire, loadEnd);
      observer.next().submit(() -> {
        examine(session.stageRoom());
        if (!Boolean.getBoolean("fixture.actorRegistryLegacy")) {
          mustReject(() -> session.stageRoom().combat().monsterSerials());
          mustReject(() -> session.stageRoom().combat().aliveSerials());
          mustReject(() -> session.stageRoom().combat().sectorKindCount());
        }
        if (!legacy) {
          mustReject(() -> session.stageRoom().combat().baseSerial(1));
        }
        return true;
      }).get(8, TimeUnit.SECONDS);
      awaitSerial(session, legacy);
      var stale = channel.eventLoop().submit(() -> reentry(game, session, legacy)).get(8, TimeUnit.SECONDS);
      verifyNext(wire, stale);
      channel.close().syncUninterruptibly();
      listener.close().syncUninterruptibly();
      observer.next().submit(() -> require(failure.get() == null, "wire observer failed: " + failure.get()))
          .get(8, TimeUnit.SECONDS);
      System.out.printf(
        "INITIAL_ROSTER pid=%d actors=2 gate=true cloneIgnored=true staleIgnored=true wireExact=true%n",
          ProcessHandle.current().pid());
      System.out.printf("BASE_SERIAL_OWNER pid=%d blocked=%s monotonic=true fresh=true%n",
          ProcessHandle.current().pid(), legacy);
    } finally {
      owner.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      observer.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }
}
