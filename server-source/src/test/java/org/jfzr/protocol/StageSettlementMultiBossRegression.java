/* 【模块职责】验证多 Boss 同屏与分波场景下的 StageSettlementState 存活集与结算阻断不变量。
 * 【上游入口与下游输出】直接驱动 StageSettlementState、StageSettlementCoordinator 与 StageCombatState。
 * 【线程模型与不变量】覆盖单线程离线监视器与真实 LocalChannel 所有者事件循环，核验快照集合不可变性。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不连接真实服务器或数据库；修改结算逻辑后独立运行本回归验证。
 */

package org.jfzr.protocol;

import static org.jfzr.testing.GameAssertions.require;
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
import java.util.concurrent.TimeUnit;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StageSettlementMultiBossRegression {
  private static void verifySameScreenDualBossState() {
    var state = new StageSettlementState(() -> {});
    state.boss(0);
    require(state.read().bossSerial() == 0 && !state.read().bossDead(), "serial 0 must be ignored");
    require(!state.read().isBoss(0) && !state.markDead(0), "serial 0 must not be boss or markDead");

    state.boss(101);
    state.boss(102);
    var bothAlive = state.read();
    require(bothAlive.isBoss(101) && bothAlive.isBoss(102), "both bosses must be registered");
    require(!bothAlive.isBoss(999), "unregistered serial must not be boss");
    require(!bothAlive.bossDead() && !bothAlive.limitsCombat(), "dual boss must start alive");
    verifyImmutableSnapshot(bothAlive);

    require(!state.markDead(999), "unregistered serial markDead must return false");
    require(!state.markDead(101), "killing first of two bosses must return false");
    require(!state.read().bossDead(), "bossDead must stay false while 102 is alive");
    require(!state.markDead(101), "duplicate markDead(101) must be idempotent");

    state.boss(101);
    require(state.read().deadBossSerials().contains(101), "re-registering dead boss 101 must not revive it");
    require(!state.read().bossDead(), "boss 102 is still alive");

    require(state.markDead(102), "killing last live boss must return true");
    require(state.read().bossDead() && state.read().limitsCombat(), "all bosses dead must set bossDead");
    require(!state.markDead(102), "duplicate markDead(102) must not return true twice");
  }

  private static void verifyMultiWaveBossState() {
    var state = new StageSettlementState(() -> {});
    state.boss(201);
    require(state.markDead(201), "killing sole wave-1 boss must return true");
    require(state.read().bossDead(), "wave-1 boss should be dead");

    state.boss(202);
    var wave2 = state.read();
    require(wave2.isBoss(201) && wave2.isBoss(202), "both wave bosses must remain tracked");
    require(!wave2.bossDead() && !wave2.limitsCombat(), "new wave boss 202 must reset bossDead to false");
    require(!state.markDead(201), "re-marking dead wave-1 boss must return false");

    require(state.markDead(202), "killing wave-2 boss must return true");
    require(state.read().bossDead(), "all wave bosses dead must set bossDead");
    require(!state.markDead(202), "duplicate wave-2 markDead must return false");

    state.publish();
    long epochBefore = state.read().epoch();
    state.boss(203);
    var afterDone = state.read();
    require(afterDone.done() && afterDone.pending(), "boss() after done must preserve done/pending");
    require(afterDone.epoch() == epochBefore, "boss() after done must not change epoch");

    state.reset();
    var cleared = state.read();
    require(cleared.bossSerial() == 0 && cleared.bossSerials().isEmpty() && cleared.deadBossSerials().isEmpty(),
        "reset must clear boss serials");
    require(!cleared.bossDead() && !cleared.done() && !cleared.pending(), "reset must clear settlement flags");
    require(cleared.epoch() == epochBefore + 1, "reset must increment epoch");
  }

  private static void verifyImmutableSnapshot(StageSettlementState.Snapshot snapshot) {
    try {
      snapshot.bossSerials().add(888);
      throw new AssertionError("bossSerials set must be unmodifiable");
    } catch (UnsupportedOperationException expected) {
      // Expected for immutable snapshot.
    }
    try {
      snapshot.deadBossSerials().add(888);
      throw new AssertionError("deadBossSerials set must be unmodifiable");
    } catch (UnsupportedOperationException expected) {
      // Expected for immutable snapshot.
    }
  }

  private static org.jfzr.world.stage.UniversalStageCatalog loadMinimalBossCatalog(
      String stageId, String sectorId) {
    try {
      var dir = java.nio.file.Files.createTempDirectory("multi-boss-stage-");
      try {
        var dbDir = dir.resolve("Common/Database");
        java.nio.file.Files.createDirectories(dbDir.resolve("Stage"));
        java.nio.file.Files.writeString(
            dbDir.resolve("Stage/" + stageId + ".xml"),
            "<allm><Stage><item type=\"Apple::Sdb::StageInfo\">"
                + "<Id value=\"" + stageId + "\"/><StageType value=\"Normal\"/>"
                + "<StartingSectorId value=\"" + sectorId + "\"/><StartingPosition value=\"(0,0)\"/>"
                + "<Level value=\"1\"/><Sectors><item type=\"Apple::Sdb::Sector\">"
                + "<Id value=\"" + sectorId + "\"/><SectorPath value=\"/Test/S3\"/>"
                + "<SectorCenterPosition value=\"(0,0,0)\"/><IsBossSector value=\"true\"/>"
                + "</item></Sectors></item></Stage></allm>");
        java.nio.file.Files.writeString(
            dbDir.resolve("StageList.xml"),
            "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/"
                + stageId + ".xml\"/></StageList></allm>");
        return org.jfzr.world.stage.UniversalStageCatalog.load(dir);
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
      throw new IllegalStateException("Failed to build minimal boss catalog", failure);
    }
  }

  private static void verifySameScreenDualBossRoom(Session owner) {
    var catalog = loadMinimalBossCatalog("MultiBossStage", "Sector03");
    owner.channel().eventLoop().submit(() -> {
      owner.characterId(1);
      owner.playerSerial(1001);
      owner.villageEntry(false);
      owner.currentStage("MultiBossStage");
      owner.dungeonDifficulty(1);
      owner.dungeonRunId("run-dual-boss");
      var combat = owner.stageRoom().combat();
      combat.resetSectorClear();
      owner.combatSector("Sector03");
      owner.combatBossSector(true);
      owner.stageRoom().waves().bind(owner, catalog, System.nanoTime());
      combat.setBossSerial(101);
      combat.setBossSerial(102);
      require(StageSettlementCoordinator.isBossSerial(combat, 101), "coordinator must see boss 101");
      require(StageSettlementCoordinator.isBossSerial(combat, 102), "coordinator must see boss 102");
      require(!StageSettlementCoordinator.isBossSerial(combat, 103), "coordinator must reject non-boss");

      require(!combat.onMonsterDeath(owner, 101), "killing first boss must not publish settlement");
      require(!combat.settlementDone(), "settlementDone must stay false after first boss death");
      require(!combat.sectors.checkBossClear(0), "checkBossClear must block while second boss lives");
      require(combat.reserveSettlement() < 0, "no settlement claim before all bosses die");

      require(combat.onMonsterDeath(owner, 102), "killing second boss must publish settlement");
      require(combat.settlementDone(), "settlementDone must be true after second boss death");
      require(!combat.sectors.checkBossClear(0), "checkBossClear must not republish after done");
      require(combat.reserveSettlement() >= 0, "settlement must be reservable once after all bosses die");
    }).syncUninterruptibly();
  }

  private static void verifyMultiWaveBossRoom(Session owner) {
    var catalog = loadMinimalBossCatalog("MultiBossStage", "Sector03");
    owner.channel().eventLoop().submit(() -> {
      owner.characterId(1);
      owner.playerSerial(1001);
      owner.villageEntry(false);
      owner.currentStage("MultiBossStage");
      owner.dungeonDifficulty(1);
      owner.dungeonRunId("run-wave-boss");
      var combat = owner.stageRoom().combat();
      combat.resetSectorClear();
      owner.combatSector("Sector03");
      owner.combatBossSector(true);
      owner.stageRoom().waves().bind(owner, catalog, System.nanoTime());
      combat.setBossSerial(201);
      require(combat.settlement.markDead(201), "wave-1 boss markDead must return true");
      require(combat.settlement.read().bossDead(), "wave-1 bossDead should be true before wave 2");

      combat.setBossSerial(202);
      require(!combat.settlement.read().bossDead(), "wave-2 boss registration must reset bossDead to false");
      require(!combat.sectors.checkBossClear(0), "checkBossClear must block when wave-2 boss spawns before publish");
      require(!combat.settlementDone(), "settlementDone must remain false while wave-2 boss lives");

      require(combat.onMonsterDeath(owner, 202), "killing wave-2 boss must publish settlement");
      require(combat.settlementDone(), "settlementDone must be true after wave-2 boss dies");
      require(combat.bossSerial() == 202, "finishing boss serial should be 202");
      require(combat.reserveSettlement() >= 0, "wave-2 settlement must be reservable once");
    }).syncUninterruptibly();
  }

  private static Channel dial(MultiThreadIoEventLoopGroup group, LocalAddress address) {
    return new Bootstrap().group(group).channel(LocalChannel.class)
        .handler(new ChannelInboundHandlerAdapter()).connect(address).syncUninterruptibly().channel();
  }

  public static void main(String[] args) {
    verifySameScreenDualBossState();
    verifyMultiWaveBossState();

    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var owners = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var address = new LocalAddress("stage-settlement-multi-boss-regression");
    try {
      var listener = new ServerBootstrap().group(accepting).channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel child) {
              child.pipeline().addLast(new ChannelInboundHandlerAdapter());
            }
          }).bind(address).syncUninterruptibly().channel();
      Channel channel = dial(owners, address);
      var owner = new Session("multi-boss-owner", channel, Stage.GAME);
      verifySameScreenDualBossRoom(owner);
      verifyMultiWaveBossRoom(owner);
      channel.close().syncUninterruptibly();
      listener.close().syncUninterruptibly();
      System.out.println("PASS StageSettlementMultiBossRegression (dual-boss + wave-boss + edge cases)");
    } finally {
      owners.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }
}
