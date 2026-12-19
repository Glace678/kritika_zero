/*
 * 【模块职责】验证真实 Netty 对象计时器随房间退出撤销，不把旧回调转交新房间。
 * 【上游入口与下游输出】自写关卡图、内存自写动作时长；正常 Session 换房与生产计划器。
 * 【线程模型与不变量】两个独立事件循环，反射只读实际 Future；没有网络监听或玩家数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】旧版对照须证明 Future 未被撤销；不伪造零伤害或完整验收。
 */
package org.jfzr.world.stage;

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
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class StageRoomRetirementRegression {
  private static final String STAGE = "AuthoredRoomRetirement";
  private static final String SECTOR = "Sector01";
  private static final String NPC = "AuthoredTimerGuide";
  private static final int PLAYER = 771;

  private static void require(boolean value, String message) {
    if (!value) {
      throw new AssertionError(message);
    }
  }

  private static void await(CountDownLatch event) {
    try {
      require(event.await(8, TimeUnit.SECONDS), "lane timed out");
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new AssertionError(stopped);
    }
  }

  private static StageActionCatalog localActions(UniversalStageCatalog catalog) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:");
        var sql = db.createStatement()) {
      sql.execute("CREATE TABLE Npc(Id,ActionListId,RaceId,Ignorable,AiScript)");
      sql.execute("INSERT INTO Npc VALUES ('AuthoredTimerGuide','AuthoredTimerGuide',"
          + "'Destructibleobject','true','AI_Object')");
      sql.execute("CREATE TABLE ActionInfo(row_id, src_file, Id, ActionType, SpeedDependency, PlayTime, NextActionId)");
      sql.execute("INSERT INTO ActionInfo VALUES (1,'Action/AuthoredTimerGuide.xml',"
          + "'BeginGuide','ALL','NONE','15','SelfDestroy')");
      sql.execute("INSERT INTO ActionInfo VALUES (2,'Action/AuthoredTimerGuide.xml',"
          + "'SelfDestroy','PASSIVE','NONE','15','')");
      var scripts = StageActionCatalog.compile(db, catalog);
      var program = scripts.get(STAGE, SECTOR, NPC, "BeginGuide");
      require(program != null && program.nanos() == 30_000_000_000L,
          "authored 30-second action fixture not accepted");
      return scripts;
    }
  }

  private static StageRoom enter(Session session, UniversalStageCatalog catalog, StageActionCatalog scripts) {
    session.characterId(7);
    session.playerSerial(PLAYER);
    session.currentStage(STAGE);
    session.combatSector(SECTOR);
    session.villageEntry(false);
    session.dungeonRunId("authored-room");
    var room = session.stageRoom();
    var combat = room.combat();
    byte[] identity = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(PLAYER).array();
    combat.noteFrame(session, 0, 0x1DD9, identity);
    var initial = catalog.stage(STAGE).sectors().get(SECTOR).initial();
    for (var entry : initial) {
      session.questNpc(combat.baseSerial(entry.ordinal()), entry.npc());
    }
    room.waves().bind(session, catalog, System.nanoTime());
    List<Packet> frames = initial.stream().map(actor -> new Packet(0xF704, new byte[0])).toList();
    room.waves().registerScripts(session, scripts, frames);
    room.waves().onAllLoaded(session).run();
    return room;
  }

  private static Object read(Object owner, String name) throws ReflectiveOperationException {
    Field field = owner.getClass().getDeclaredField(name);
    field.setAccessible(true);
    return field.get(owner);
  }

  private static Future<?> liveObjectTimer(StageRoom room) throws Exception {
    var timers = (Map<?, ?>) read(read(room.waves(), "objects"), "pending");
    require(timers.size() == 1, "one actual production object timer expected");
    var timer = (Future<?>) timers.values().iterator().next();
    require(!timer.isDone(), "fixture expired before owner departure");
    return timer;
  }

  private static Channel connect(MultiThreadIoEventLoopGroup workers, LocalAddress address) {
    return new Bootstrap().group(workers).channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter()).connect(address).syncUninterruptibly().channel();
  }

  private static void runTrial(Session session, Channel observer, StageRoom room, boolean legacy)
      throws Exception {
    var queued = new CountDownLatch(1);
    var leaving = new CountDownLatch(1);
    var executed = new AtomicInteger();
    var old = new AtomicReference<Future<?>>();
    var finished = session.channel().eventLoop().submit(() -> {
      old.set(liveObjectTimer(room));
      leaving.countDown();
      await(queued);
      session.characterId(8);
      require(room != session.stageRoom(), "role switch failed to retire old room");
      require(old.get().isCancelled() != legacy, "retirement cancellation result");
      return true;
    });
    await(leaving);
    observer.eventLoop().submit(() -> {
      require(!session.channel().eventLoop().inEventLoop(), "not an independent observer");
      room.runOnOwner(executed::incrementAndGet);
      queued.countDown();
    }).get(8, TimeUnit.SECONDS);
    finished.get(8, TimeUnit.SECONDS);
    session.channel().eventLoop().submit(() -> {
      require(executed.get() == 0 && session.stageRoom().combat().playerSerial() == 0,
          "stale owner callback modified fresh room");
    }).get(8, TimeUnit.SECONDS);
    System.out.printf("ROOM_RETIRE pid=%d cancelled=%s stale=%d newRoom=true distinctLanes=true%n",
        ProcessHandle.current().pid(), old.get().isCancelled(), executed.get());
  }

  private static void inactiveTrial(
      Channel channel, UniversalStageCatalog catalog, StageActionCatalog scripts, boolean legacy)
      throws Exception {
    var session = new Session("authored-disconnect-only", channel, Stage.GAME);
    var departed = new java.util.concurrent.CompletableFuture<Boolean>();
    var staged = channel.eventLoop().submit(() -> {
      var room = enter(session, catalog, scripts);
      var timer = liveObjectTimer(room);
      channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
        @Override
        public void channelInactive(ChannelHandlerContext context) {
          try {
            require(channel.isRegistered() && !channel.isActive() && channel.eventLoop().inEventLoop(),
                "inactive callback did not run on registered owner");
            session.leaveStageRoom();
            require(room != session.stageRoom() && session.stageRoom().combat().playerSerial() == 0,
                "inactive retirement did not publish fresh room");
            departed.complete(timer.isCancelled());
          } catch (RuntimeException | AssertionError failure) {
            departed.completeExceptionally(failure);
          }
          context.fireChannelInactive();
        }
      });
      return true;
    });
    staged.get(8, TimeUnit.SECONDS);
    channel.close().syncUninterruptibly();
    boolean cancelled = departed.get(8, TimeUnit.SECONDS);
    require(cancelled != legacy, "timer cancellation during inactive callback");
    System.out.printf("ROOM_INACTIVE pid=%d cancelled=%s registeredOwner=true active=false%n",
        ProcessHandle.current().pid(), cancelled);
  }

  public static void main(String[] args) throws Exception {
    var catalog = UniversalStageCatalog.load(Path.of(args[0]), null);
    var scripts = localActions(catalog);
    boolean legacy = args.length > 1 && "legacy".equals(args[1]);
    var owner = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var peer = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var server = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("room-retirement-regression");
    try {
      var listener = new ServerBootstrap().group(server).channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel channel) {
              channel.pipeline().addLast(new ChannelInboundHandlerAdapter());
            }
          }).bind(address).syncUninterruptibly().channel();
      var channel = connect(owner, address);
      var observer = connect(peer, address);
      var session = new Session("authored-test-only", channel, Stage.GAME);
      var room = channel.eventLoop().submit(() -> enter(session, catalog, scripts)).get(8, TimeUnit.SECONDS);
      runTrial(session, observer, room, legacy);
      inactiveTrial(connect(owner, address), catalog, scripts, legacy);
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
