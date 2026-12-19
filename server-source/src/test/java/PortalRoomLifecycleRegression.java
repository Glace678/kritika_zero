/*
 * 【模块职责】依据真实关卡双端门回归一次过门只换一次房间结算版本。
 * 【上游入口与下游输出】原 Stage 图选择端点，两个 Netty 循环读取/更新公开房间生命周期接口。
 * 【线程模型与不变量】写在房间 owner，观察在另一事件循环；未假造玩家儿包或结算。
 * 【安全修改指南】此测试不模拟完整 GameContext/TCP，也不替代真实玩家走位与房门触发。
 */
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StagePortals;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class PortalRoomLifecycleRegression {
  private record Portal(String start, String gate, StageGraph.Endpoint dest, float[] spawn) {}

  private static void need(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
  }

  private static Portal originalPortal(Path root, Path index) {
    var catalog = UniversalStageCatalog.load(root, index);
    var source = Objects.requireNonNull(catalog.stage("Ep01Stage01"));
    String start = source.start();
    for (String name : source.sectors().get(start).gates().keySet().stream().sorted().toList()) {
      var dest = StagePortals.destination(source, start, name);
      if (dest != null && !start.equals(dest.sector())) {
        var reverse = StagePortals.destination(source, dest.sector(), dest.gate());
        need(reverse != null && reverse.sector().equals(start) && reverse.gate().equals(name),
            "missing source reciprocal gate");
        var arrival = source.sectors().get(dest.sector());
        return new Portal(start, name, dest, StagePortals.spawn(arrival, dest.gate(), 4));
      }
    }
    throw new AssertionError("no authentic ordinary first-stage gate");
  }

  private static Channel connect(MultiThreadIoEventLoopGroup loop, Channel server) {
    return new Bootstrap().group(loop).channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter()).connect(server.localAddress())
        .syncUninterruptibly().channel();
  }

  private static long change(Session actor, String dest, boolean legacy) {
    var combat = actor.stageRoom().combat();
    long before = combat.settlementEpoch();
    if (legacy) {
      combat.resetSectorClear();
      combat.setCurrentSector(actor, dest);
      combat.resetWaveSerials();
    } else {
      combat.enterSectorAfterGate(actor, dest);
    }
    need(actor.combatSector().equals(dest), "destination not applied");
    need(!combat.settlementDone() && combat.reserveSettlement(before) == -1, "stale settlement revived");
    return combat.settlementEpoch() - before;
  }

  private static void awaitOldBlock(AtomicReference<Thread> waiting) throws Exception {
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
    while (System.nanoTime() < until) {
      var thread = waiting.get();
      if (thread.getState() == Thread.State.BLOCKED
          && Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
              "org.jfzr.protocol.StageCombatState".equals(frame.getClassName())
                  && "enterSectorAfterGate".equals(frame.getMethodName()))) {
        return;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("old owner transfer did not wait at the real entry method");
  }

  private static long heldTransfer(Session actor, String destination, boolean oldMonitor) throws Exception {
    var combat = actor.stageRoom().combat();
    var entering = new CountDownLatch(1);
    var writer = new AtomicReference<Thread>();
    io.netty.util.concurrent.Future<Long> switchSector;
    synchronized (combat) {
      switchSector = actor.channel().eventLoop().submit(() -> {
        writer.set(Thread.currentThread());
        entering.countDown();
        return change(actor, destination, false);
      });
      need(entering.await(5, TimeUnit.SECONDS), "normal transfer never started");
      if (oldMonitor) {
        awaitOldBlock(writer);
      } else {
        need(switchSector.get(5, TimeUnit.SECONDS) == 1, "normal owner transfer waited for battle monitor");
      }
    }
    return switchSector.get(5, TimeUnit.SECONDS);
  }

  private static void requireRejected(Runnable command) {
    try {
      command.run();
    } catch (IllegalStateException expected) {
      return;
    }
    throw new AssertionError("retired room or off-owner lane accepted a sector entry");
  }

  private static void trial(Channel owner, Channel observer, Portal portal, boolean legacy) throws Exception {
    var actor = new Session("authored-portal-owner", owner, Stage.GAME);
    var combat = actor.stageRoom().combat();
    owner.eventLoop().submit(() -> {
      actor.currentStage(portal.dest().stage());
      actor.combatSector(portal.start());
      int old = combat.baseSerial(0);
      need(old > 0 && combat.baseSerial(0) == old, "starting ordinal lost identity");
    }).get(5, TimeUnit.SECONDS);
    boolean oldMonitor = Boolean.getBoolean("fixture.sectorLegacy");
    String destination = portal.dest().sector();
    long changed = legacy
        ? owner.eventLoop().submit(() -> change(actor, destination, true)).get(5, TimeUnit.SECONDS)
        : heldTransfer(actor, destination, oldMonitor);
    need(changed == (legacy ? 2 : 1), "wrong number of reset publications for a real portal");
    long same = owner.eventLoop().submit(() -> {
      long before = combat.sectorEntryGeneration();
      int serial = combat.baseSerial(0);
      combat.setCurrentSector(actor, destination);
      need(combat.sectorEntryGeneration() == before && combat.baseSerial(0) == serial,
          "ordinary same-sector repeat advanced epoch or changed ordinal");
      long publication = change(actor, destination, legacy);
      need(combat.baseSerial(0) > serial && combat.sectorEntryGeneration() == before + 1,
          "fresh same-named instance reused serials or did not advance once");
      return publication;
    }).get(5, TimeUnit.SECONDS);
    need(same == 1, "same-named next instance did not reset exactly once");
    long[] result = {changed, same};
    observer.eventLoop().submit(() -> {
      need(!owner.eventLoop().inEventLoop(), "not a different event loop");
      need(combat.settlementEpoch() == result[0] + result[1] && !combat.settlementDone(),
          "observer snapshot drift");
    }).syncUninterruptibly();
    if (!legacy && !oldMonitor) {
      observer.eventLoop().submit(() ->
          requireRejected(() -> combat.enterSectorAfterGate(actor, destination))).get(5, TimeUnit.SECONDS);
      owner.eventLoop().submit(() -> {
        actor.leaveStageRoom();
        requireRejected(() -> combat.enterSectorAfterGate(actor, destination));
        need(actor.stageRoom().combat().sectorEntryGeneration() == 0, "retired entry touched replacement");
      }).get(5, TimeUnit.SECONDS);
    }
    System.out.printf("OWNER_SECTOR pid=%d blocked=%s oldActorEpochs=%d,%d%n",
        ProcessHandle.current().pid(), oldMonitor, changed, same);
    System.out.println("PORTAL PASS name=" + portal.gate() + " destination=" + portal.dest()
        + " spawn=" + Arrays.toString(portal.spawn())
        + " distinctEpochs=" + result[0] + " sameEpochs=" + result[1]);
  }

  public static void main(String[] args) throws Exception {
    var portal = originalPortal(Path.of(args[0]), Path.of(args[1]));
    boolean legacy = args.length == 3 && args[2].equals("legacy");
    var listening = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var owners = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var observers = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var initializer = new ChannelInitializer<LocalChannel>() {
      @Override
      protected void initChannel(LocalChannel channel) {
        channel.pipeline().addLast(new ChannelInboundHandlerAdapter());
      }
    };
    try {
      var server = new ServerBootstrap().group(listening).channel(LocalServerChannel.class)
          .childHandler(initializer).bind(LocalAddress.ANY).syncUninterruptibly().channel();
      Channel owner = connect(owners, server);
      Channel observer = connect(observers, server);
      trial(owner, observer, portal, legacy);
      owner.close().syncUninterruptibly();
      observer.close().syncUninterruptibly();
      server.close().syncUninterruptibly();
    } finally {
      owners.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      observers.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      listening.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }
}
