/*
 * 【模块职责】用真实房间所有者和计时器验证到期脚本对象同时清理两个登记域。
 * 【上游入口与下游输出】只读自写 Stage/Action 夹具及已有测试种子；常规 0xF704 经 GameContext 出站。
 * 【线程模型与不变量】实际 LocalChannel；测试持旧战斗锁，只有房间所属事件循环可完成到期。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不造击杀、奖励或未知原版字段，不替代完整在线回归。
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
import io.netty.util.ReferenceCountUtil;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ScriptedExpiryOwnerRegression {
  private static final String AREA = "Sector01";
  private static final String STAGE = "AuthoredRoomRetirement";
  private static final String GUIDE = "AuthoredTimerGuide";
  private static final long EXPIRY_MS = 800;

  private static void need(boolean yes, String failure) {
    if (!yes) {
      throw new AssertionError(failure);
    }
  }

  private static GameContext fixture(String[] args) throws Exception {
    var method = org.jfzr.data.RoomIdentityOwnerRegression.class.getDeclaredMethod("setup", String[].class);
    method.setAccessible(true);
    return (GameContext) method.invoke(null, (Object) args);
  }

  private static StageActionCatalog actions(UniversalStageCatalog catalog) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:");
        var sql = db.createStatement()) {
      sql.execute("CREATE TABLE Npc(Id,ActionListId,RaceId,Ignorable,AiScript)");
      sql.execute("INSERT INTO Npc VALUES ('AuthoredTimerGuide','AuthoredTimerGuide',"
          + "'Destructibleobject','true','AI_Object')");
      sql.execute("CREATE TABLE ActionInfo(row_id,src_file,Id,ActionType,SpeedDependency,PlayTime,NextActionId)");
      sql.execute("INSERT INTO ActionInfo VALUES (1,'Action/AuthoredTimerGuide.xml',"
          + "'BeginGuide','ALL','NONE','0.4','SelfDestroy')");
      sql.execute("INSERT INTO ActionInfo VALUES (2,'Action/AuthoredTimerGuide.xml',"
          + "'SelfDestroy','PASSIVE','NONE','0.4','')");
      var scripts = StageActionCatalog.compile(db, catalog);
      var program = scripts.get(STAGE, AREA, GUIDE, "BeginGuide");
      need(program != null && program.nanos() == TimeUnit.MILLISECONDS.toNanos(EXPIRY_MS),
          "authored action chain");
      return scripts;
    }
  }

  private static Session seat(GameContext game, Channel channel) {
    var account = game.accounts().findOrCreate("authored-expiry-fixture", "");
    var role = game.characters().create(account.id(), 0, "ExpiryProof", 28);
    need(role != null, "normal owned role creation");
    var session = new Session("authored-expiry-fixture", channel, Stage.GAME);
    session.account("authored-expiry-fixture");
    session.accountId(account.id());
    session.selectCharacter(role);
    session.currentStage(STAGE);
    session.combatSector(AREA);
    session.villageEntry(false);
    session.dungeonRunId("authored-expiry");
    var frames = new RoleBusinessFrames(game);
    var scene = frames.scene(session, new float[] {1, 0, 2});
    session.playerSerial(scene.actorSerial());
    game.sendRaw(session, frames.scenePlayer(frames.snapshot(session.account(), role, false), scene, session));
    return session;
  }

  private static int start(GameContext game, Session session, UniversalStageCatalog catalog,
      StageActionCatalog scripts, Path resources) {
    var room = session.stageRoom();
    var combat = room.combat();
    combat.bindCombat(game.database(), resources, session, 1, 1, "NORMAL");
    int serial = combat.baseSerial(0);
    session.questNpc(serial, GUIDE);
    var actor = new Packet(0xF704,
        StageCombatState.buildCreatePopInfoNpc(0, serial, session.playerSerial(), 0, 0));
    game.sendRaw(session, actor);
    need(combat.monsterSerials().containsKey(serial) && combat.pendingAliveCount() == 0
        && combat.sectorAliveCount() == 0, "script object was not registered as noncombat");
    room.waves().bind(session, catalog, System.nanoTime());
    room.waves().registerScripts(session, scripts, List.of(actor));
    room.waves().onAllLoaded(session).run();
    need(GUIDE.equals(session.questNpcId(serial)), "timer fired before authored time");
    return serial;
  }

  private static void waitForMonitor(AtomicReference<Thread> writer, String method, String caller)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (System.nanoTime() < deadline) {
      var thread = writer.get();
      var stack = thread.getStackTrace();
      boolean blockedAt = Arrays.stream(stack).anyMatch(frame ->
          "org.jfzr.protocol.StageCombatState".equals(frame.getClassName())
              && method.equals(frame.getMethodName()));
      boolean correctCaller = caller == null || Arrays.stream(stack).anyMatch(frame ->
          "org.jfzr.world.stage.StageWaveRuntime".equals(frame.getClassName())
              && caller.equals(frame.getMethodName()));
      if (thread.getState() == Thread.State.BLOCKED && blockedAt && correctCaller) {
        return;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("baseline did not wait at " + method);
  }

  private static void expired(Session session, int serial) {
    var room = session.stageRoom().combat();
    need(!room.monsterSerials().containsKey(serial) && session.questNpcId(serial) == null,
        "normal timer failed to unlink both actor domains");
    need(room.defeatedWaveNpcCounts(session).isEmpty() && session.takeLootDeaths().isEmpty()
        && session.takeExperienceDeaths().isEmpty() && session.takeQuestDeaths().isEmpty()
        && !room.settlementDone(), "ordinary script expiry emitted a combat side effect");
  }

  private static void verifyExpiry(Session session, int serial) throws Exception {
    var lane = session.channel().eventLoop();
    var writer = new AtomicReference<Thread>();
    lane.submit(() -> writer.set(Thread.currentThread())).get(5, TimeUnit.SECONDS);
    boolean legacy = Boolean.getBoolean("fixture.scriptLegacy");
    io.netty.util.concurrent.ScheduledFuture<?> checked;
    synchronized (session.stageRoom().combat()) {
      checked = lane.schedule(() -> expired(session, serial), 2 * EXPIRY_MS, TimeUnit.MILLISECONDS);
      if (legacy) {
        waitForMonitor(writer, "tower", "current");
      } else {
        checked.get(5, TimeUnit.SECONDS);
      }
    }
    checked.get(5, TimeUnit.SECONDS);
    String blockedAt = legacy ? "tower/current" : "none";
    System.out.printf("SCRIPT_EXPIRY_OWNER pid=%d blockedAt=%s unlinkedBoth=true noCombatEffects=true%n",
        ProcessHandle.current().pid(), blockedAt);
  }

  private static void verifyNormalVisualCleanup(GameContext game, Session session) throws Exception {
    var lane = session.channel().eventLoop();
    var combat = session.stageRoom().combat();
    int pending = lane.submit(() -> {
      int serial = combat.baseSerial(1);
      var body = StageCombatState.buildCreatePopInfoNpc(1, serial, session.playerSerial(), 0, 0);
      game.sendRaw(session, new Packet(0xF704, body));
      need(combat.pendingAliveCount() == 1, "normal base frame did not await later NPC identity");
      session.questNpc(serial, GUIDE);
      return serial;
    }).get(5, TimeUnit.SECONDS);
    heldOwnerCommand(session, "flushPendingAlive", () -> {
      need(combat.flushPendingAlive(session) == 1 && combat.pendingAliveCount() == 0,
          "ordinary late classification changed");
    });
    heldOwnerCommand(session, "markDestroyed", () -> combat.markDestroyed(new int[] {pending}));
    lane.submit(() -> {
      need(combat.monsterSerials().containsKey(pending) && GUIDE.equals(session.questNpcId(pending)),
          "visual cleanup was treated as timed scripted deletion");
      need(combat.defeatedWaveNpcCounts(session).isEmpty() && session.takeLootDeaths().isEmpty()
          && session.takeExperienceDeaths().isEmpty() && session.takeQuestDeaths().isEmpty()
          && !combat.settlementDone(), "visual cleanup was incorrectly treated as a kill");
    }).get(5, TimeUnit.SECONDS);
    System.out.println("OWNER_MAINTENANCE classification=1 visual=1 kills=0 settlement=false");
  }

  private static void heldOwnerCommand(Session session, String method, Runnable command) throws Exception {
    var lane = session.channel().eventLoop();
    var writer = new AtomicReference<Thread>();
    lane.submit(() -> writer.set(Thread.currentThread())).get(5, TimeUnit.SECONDS);
    io.netty.util.concurrent.Future<?> completed;
    synchronized (session.stageRoom().combat()) {
      completed = lane.submit(command);
      if (Boolean.getBoolean("fixture.scriptLegacy")) {
        waitForMonitor(writer, method, null);
      } else {
        completed.get(5, TimeUnit.SECONDS);
      }
    }
    completed.get(5, TimeUnit.SECONDS);
  }

  private static Channel listen(MultiThreadIoEventLoopGroup server, LocalAddress address) {
    return new ServerBootstrap().group(server).channel(LocalServerChannel.class)
        .childHandler(new ChannelInitializer<LocalChannel>() {
          @Override
          protected void initChannel(LocalChannel child) {
            child.pipeline().addLast(new ChannelInboundHandlerAdapter() {
              @Override
              public void channelRead(ChannelHandlerContext context, Object input) {
                ReferenceCountUtil.release(input);
              }
            });
          }
        }).bind(address).syncUninterruptibly().channel();
  }

  public static void main(String[] args) throws Exception {
    var resources = Path.of(args[2]);
    var corpus = Path.of(args[3]);
    var catalog = UniversalStageCatalog.load(corpus, null);
    var actionBook = actions(catalog);
    var owner = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var server = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("scripted-expiry-owner");
    try (var game = fixture(args)) {
      NpcClassifier.bindResourceRoot(args[4]);
      var listener = listen(server, address);
      var channel = new Bootstrap().group(owner).channel(LocalChannel.class)
          .handler(new ChannelInboundHandlerAdapter()).connect(address).syncUninterruptibly().channel();
      var session = channel.eventLoop().submit(() -> seat(game, channel)).get(8, TimeUnit.SECONDS);
      var id = channel.eventLoop().submit(() -> start(game, session, catalog, actionBook, resources))
          .get(8, TimeUnit.SECONDS);
      verifyExpiry(session, id);
      verifyNormalVisualCleanup(game, session);
      channel.close().syncUninterruptibly();
      listener.close().syncUninterruptibly();
    } finally {
      owner.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      server.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }
}
