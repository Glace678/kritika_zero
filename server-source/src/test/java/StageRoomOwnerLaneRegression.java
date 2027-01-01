/* 【模块职责】验证实有双事件循环下的房间归属、结算保留与换房陈旧回调。
 * 【上游入口与下游输出】绑定同进程两个 Netty 本地通道，调用正式 StageCombatState。
 * 【线程模型与不变量】两个独立事件循环；闩锁只用于安排换房与旧命令提交的顺序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不连接真实服务器、不改数据库、不替代完整结算测试。
 */

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageRoomOwnerLaneRegression {
  private static void need(boolean condition, String problem) {
    if (!condition) {
      throw new AssertionError(problem);
    }
  }

  private static void await(CountDownLatch signal) {
    try {
      need(signal.await(10, TimeUnit.SECONDS), "owner or observer did not run");
    } catch (InterruptedException stopped) {
      Thread.currentThread().interrupt();
      throw new AssertionError(stopped);
    }
  }

  private static Channel dial(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new Bootstrap().group(group).channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter()).connect(address).syncUninterruptibly().channel();
  }

  private static void bindOwnerBossSector(Session owner) {
    if (owner.characterId() <= 0) {
      owner.characterId(1);
    }
    owner.playerSerial(1001);
    owner.dungeonRunId("owner-lane-run");
    owner.currentStage("OwnerLaneStage");
    owner.combatSector("Sector01");
    owner.combatBossSector(true);
    try {
      var dir = java.nio.file.Files.createTempDirectory("owner-lane-stage-");
      try {
        var dbDir = dir.resolve("Common/Database");
        java.nio.file.Files.createDirectories(dbDir.resolve("Stage"));
        java.nio.file.Files.writeString(
            dbDir.resolve("Stage/OwnerLaneStage.xml"),
            "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
                + "<Id value=\"OwnerLaneStage\"/><StageType value=\"Normal\"/>"
                + "<StartingSectorId value=\"Sector01\"/><StartingPosition value=\"(0,0)\"/>"
                + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
                + "<Id value=\"Sector01\"/><SectorPath value=\"/Test/S1\"/>"
                + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
                + "</item></Sectors></item></Stage></allm>");
        java.nio.file.Files.writeString(
            dbDir.resolve("StageList.xml"),
            "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/OwnerLaneStage.xml\"/></StageList></allm>");
        var catalog = org.jfzr.world.stage.UniversalStageCatalog.load(dir);
        owner.stageRoom().waves().bind(owner, catalog, System.nanoTime());
      } finally {
        try (var walk = java.nio.file.Files.walk(dir)) {
          walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
            try {
              java.nio.file.Files.deleteIfExists(path);
            } catch (Exception ignored) {
            }
          });
        }
      }
    } catch (Exception failure) {
      throw new AssertionError("Failed to bind minimal owner-lane catalog", failure);
    }
  }

  private static void oldRoom(Session owner, Channel observer) {
    owner.channel().eventLoop().submit(() -> owner.characterId(1)).syncUninterruptibly();
    var room = owner.stageRoom();
    var combat = room.combat();
    var settled = new CountDownLatch(1);
    var claim = new AtomicLong(-1);
    owner.channel().eventLoop().submit(() -> {
      room.runOnOwner(() -> {
        need(owner.channel().eventLoop().inEventLoop(), "start not inline on owner");
        bindOwnerBossSector(owner);
        combat.setBossSerial(505701);
        need(combat.onMonsterDeath(owner, 505701), "normal boss clear did not publish");
      });
      need(combat.settlementDone(), "owner start was not inline");
    }).syncUninterruptibly();
    observer.eventLoop().submit(() -> {
      need(!owner.channel().eventLoop().inEventLoop(), "test observer shares owner lane");
      need(combat.settlementDone(), "cross-thread normal observer missed boss result");
      room.runOnOwner(() -> {
        need(owner.channel().eventLoop().inEventLoop(), "settlement ran on observer");
        long prior = combat.settlementEpoch();
        long first = combat.reserveSettlement(prior);
        need(first == prior + 1, "first claim changed version");
        need(combat.reserveSettlement() < 0, "duplicate claim");
        combat.retrySettlement(first);
        need(combat.reserveSettlement(prior) < 0, "old claim revived after retry");
        claim.set(combat.reserveSettlement(first));
        need(claim.get() == first + 1, "same epoch retry did not reserve once");
        need(combat.reserveSettlement() < 0, "retried claim duplicated");
        settled.countDown();
      });
    }).syncUninterruptibly();
    await(settled);
    need(claim.get() > 0, "owner did not reserve settlement");
    owner.channel().eventLoop().submit(() -> {
      combat.resetSectorClear();
      combat.retrySettlement(claim.get());
      need(combat.reserveSettlement() < 0, "stale claim revived reset");
    }).syncUninterruptibly();
  }

  private static void newRoom(Session owner, Channel observer) {
    var old = owner.stageRoom();
    var entered = new CountDownLatch(1);
    var queued = new CountDownLatch(1);
    var stale = new AtomicInteger();
    var transition = owner.channel().eventLoop().submit(() -> {
      entered.countDown();
      await(queued);
      owner.leaveStageRoom();
    });
    await(entered);
    observer.eventLoop().submit(() -> {
      old.runOnOwner(stale::incrementAndGet);
      queued.countDown();
    }).syncUninterruptibly();
    transition.syncUninterruptibly();
    owner.channel().eventLoop().submit(() ->
        need(stale.get() == 0, "old queued callback touched new room")).syncUninterruptibly();
    observer.eventLoop().submit(() -> {
      need(owner.stageRoom() != old, "new room not published");
      need(!owner.stageRoom().combat().settlementDone(), "new room inherited old result");
    }).syncUninterruptibly();
    var fresh = new CountDownLatch(1);
    owner.stageRoom().runOnOwner(fresh::countDown);
    await(fresh);
  }

  private static void delayedAcrossSector(Session owner, Channel observer) {
    var room = owner.stageRoom();
    var combat = room.combat();
    var firstSector = new AtomicLong();
    var queued = new CountDownLatch(1);
    var ready = new CountDownLatch(1);
    var stale = new AtomicLong(Long.MIN_VALUE);
    var switchSector = owner.channel().eventLoop().submit(() -> {
      bindOwnerBossSector(owner);
      combat.setBossSerial(505701);
      need(combat.onMonsterDeath(owner, 505701), "first sector did not complete");
      firstSector.set(combat.settlementEpoch());
      ready.countDown();
      await(queued);
      combat.resetSectorClear();
      bindOwnerBossSector(owner);
      combat.setBossSerial(505702);
      need(combat.onMonsterDeath(owner, 505702), "second sector did not complete");
    });
    await(ready);
    observer.eventLoop().submit(() -> {
      room.runOnOwner(() -> stale.set(combat.reserveSettlement(firstSector.get())));
      queued.countDown();
    }).syncUninterruptibly();
    switchSector.syncUninterruptibly();
    owner.channel().eventLoop().submit(() -> {
      need(stale.get() == -1, "old sector unexpectedly claimed the current settlement");
      need(combat.reserveSettlement(combat.settlementEpoch()) >= 0, "current sector claim was consumed");
      need(combat.reserveSettlement() < 0, "current sector claimed twice");
    }).syncUninterruptibly();
  }

  private static void requireBlocked(AtomicReference<Thread> caller) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while (System.nanoTime() < deadline) {
      if (caller.get().getState() == Thread.State.BLOCKED) {
        return;
      }
      java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
    throw new AssertionError("original or detached observation did not take the battle monitor");
  }

  private static void verifyDetachedMonitor(Channel observer) {
    var combat = new StageCombatState();
    var entered = new CountDownLatch(1);
    var caller = new AtomicReference<Thread>();
    var reads = new AtomicLong(-1);
    synchronized (combat) {
      observer.eventLoop().execute(() -> {
        caller.set(Thread.currentThread());
        entered.countDown();
        reads.set(combat.settlementEpoch());
      });
      await(entered);
      requireBlocked(caller);
      need(reads.get() == -1, "detached read escaped old monitor");
    }
    observer.eventLoop().submit(() -> need(reads.get() == 0, "detached read lost")).syncUninterruptibly();
  }

  private static void verifyLiveMonitor(Session owner, Channel observer, boolean legacy) {
    var combat = owner.stageRoom().combat();
    var entered = new CountDownLatch(1);
    var finished = new CountDownLatch(1);
    var caller = new AtomicReference<Thread>();
    synchronized (combat) {
      owner.channel().eventLoop().execute(() -> {
        caller.set(Thread.currentThread());
        entered.countDown();
        combat.setBossSerial(505703);
        finished.countDown();
      });
      await(entered);
      if (legacy) {
        requireBlocked(caller);
      } else {
        await(finished);
        var reading = observer.eventLoop().submit(() -> {
          need(combat.bossSerial() == 505703 && !combat.settlementDone(), "owner snapshot not published");
          need(combat.settlementEpoch() == 0, "setting boss unexpectedly changed epoch");
        });
        need(reading.awaitUninterruptibly(3, TimeUnit.SECONDS) && reading.isSuccess(),
            "live observer still waits for the broad monitor or missed snapshot");
      }
    }
    await(finished);
    observer.eventLoop().submit(() -> need(combat.bossSerial() == 505703, "live read lost")).syncUninterruptibly();
  }

  private static void revokedOwnerBlocksCallbacksAndRetiresCleanly(Session owner, Channel observer) {
    var room = owner.stageRoom();
    var combat = room.combat();
    var entered = new CountDownLatch(1);
    var queued = new CountDownLatch(1);
    var queuedExecuted = new AtomicInteger();
    var directExecuted = new AtomicInteger();
    var crossExecuted = new AtomicInteger();

    owner.channel().eventLoop().submit(() -> {
      combat.monsterHp(9001, 500.0);
      need(combat.monsterHp(9001) == 500.0, "monster HP setup failed before revoke");
    }).syncUninterruptibly();

    var revokeOnOwner = owner.channel().eventLoop().submit(() -> {
      entered.countDown();
      await(queued);
      owner.revoke();
      need(owner.isRevoked() && owner.channel().isActive(),
          "revoked session must still have active channel during async close window");
      room.runOnOwner(directExecuted::incrementAndGet);
    });
    await(entered);
    observer.eventLoop().submit(() -> {
      room.runOnOwner(queuedExecuted::incrementAndGet);
      queued.countDown();
    }).syncUninterruptibly();
    revokeOnOwner.syncUninterruptibly();

    observer.eventLoop().submit(() -> room.runOnOwner(crossExecuted::incrementAndGet))
        .syncUninterruptibly();
    owner.channel().eventLoop().submit(() -> {
      need(queuedExecuted.get() == 0, "queued runOnOwner callback ran after session revoke");
      need(directExecuted.get() == 0, "same-thread runOnOwner callback ran after session revoke");
      need(crossExecuted.get() == 0, "cross-thread runOnOwner callback ran after session revoke");
      owner.leaveStageRoom();
      need(owner.stageRoom() != room, "revoked session leaveStageRoom did not publish fresh room");
      need(combat.monsterHp(9001) < 0.0, "retireDeparting did not clear monster HP for revoked session");
    }).syncUninterruptibly();
  }

  public static void main(String[] args) {
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var owners = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var observers = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("p14-owned-room-test");
    try {
      var listener = new ServerBootstrap().group(accepting).channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel child) {
              child.pipeline().addLast(new ChannelInboundHandlerAdapter());
            }
          }).bind(address).syncUninterruptibly().channel();
      Channel channel = dial(owners, address);
      Channel observer = dial(observers, address);
      var owner = new Session("authored-owner", channel, Stage.GAME);
      oldRoom(owner, observer);
      delayedAcrossSector(owner, observer);
      newRoom(owner, observer);
      boolean legacy = args.length > 0 && args[0].equals("legacy");
      verifyLiveMonitor(owner, observer, legacy);
      verifyDetachedMonitor(observer);
      revokedOwnerBlocksCallbacksAndRetiresCleanly(owner, observer);
      System.out.println("settlement witness: boss=505703, epoch=0, detached monitor held; legacy=" + legacy);
      channel.close().syncUninterruptibly();
      observer.close().syncUninterruptibly();
      listener.close().syncUninterruptibly();
      System.out.println("PASS real LocalChannel owners/observer + boss reservation, reset & closed old room");
    } finally {
      owners.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      observers.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }
}
