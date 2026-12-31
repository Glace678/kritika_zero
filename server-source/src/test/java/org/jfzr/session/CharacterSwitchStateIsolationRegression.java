// 【模块职责】无头验证同连接切换角色、直接退选及 53506 重置时的副本状态隔离契约。
// 【上游入口与下游输出】依赖编译后的自有服务端与运行库，不依赖外部私有 jfzr.db。
// 【线程模型与不变量】单线程构造 Session，断言切角后旧角色副本进度与门控帧零残留，同角赋值幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增 SessionDungeonProgress 可变字段时须同步补齐填充与断言。

package org.jfzr.session;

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
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageWaveRuntime;

public final class CharacterSwitchStateIsolationRegression {
  private static int checks;

  private CharacterSwitchStateIsolationRegression() {}

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    checks++;
  }

  private static Session newSession() {
    Session session = new Session("char-switch-test", null, Stage.GAME);
    session.account("switch-tester");
    return session;
  }

  private static void populateDungeonState(Session session) {
    session.dungeonRunId("run-char-a");
    session.dungeonRunStartedAtMillis(123456789L);
    SessionDungeonProgress.recordRunStartNanos(
        session.stageRoom(), "run-char-a", System.nanoTime() - 3_000_000_000L);
    session.currentStage("Ep01Stage02");
    session.combatSector("Sector02");
    session.entrySector("Sector01");
    session.sectorResetStage("Ep01Stage02");
    session.pendingSectorName("Sector03");
    session.pendingSectorTail(new int[] {1, 2, 3, 4, 1, 0});
    session.pendingLoadEndBody(new byte[] {1, 2, 3, 4});
    session.pendingReopenGate("Sector02");
    session.pendingSpawnBodies(List.of(new byte[] {9, 8}));
    session.clearedSectors().add("Sector01");
    session.clearedSectors().add("Sector02");
    session.waveAckCount(0, 3);
    session.waveAckCount(1, 2);
    session.stageLicenseWires(session.characterId(), Map.of("Ep01Stage02", 7));
    session.loadRound(2);
    session.dungeonDifficulty(3);
    populateFlagsAndEncounter(session);
  }

  private static void populateFlagsAndEncounter(Session session) {
    session.tutorialASent(true);
    session.nextStageEntry(true);
    session.postEnterSent(true);
    session.round1TailSent(true);
    session.availableAllScanned(true);
    session.monsterDeathOpenedDoor(true);
    session.changeSectorLoadEndSent(true);
    session.combatBossSector(true);
    session.questNpc(5001, "Mob_Goblin");
    session.combatPlayerHp(850.0);
    session.pendingInventoryRestore(2);
    session.pendingVillageReturn(
        new StageLicenseDao.ReturnPoint(101L, "Village01", "Sector00", 1f, 2f, 3f));
    session.villageEntry(true);
    session.villageASent(true);
    session.villageCSent(true);
    session.enter151Pending(true);
    session.gate().open("charA-loading");
    int gatedOp = LoadingGate.GATED_OPS.iterator().next();
    session.gate().intercept(gatedOp, new byte[] {42});
  }

  private static void assertDungeonReset(Session session, String label) {
    check(session.currentStage() == null, label + ": currentStage leaked");
    check(session.combatSector() == null, label + ": combatSector leaked");
    check(session.entrySector() == null, label + ": entrySector leaked");
    check(session.sectorResetStage() == null, label + ": sectorResetStage leaked");
    check(session.pendingSectorName() == null, label + ": pendingSectorName leaked");
    check(session.pendingSectorTail() == null, label + ": pendingSectorTail leaked");
    check(session.pendingLoadEndBody() == null, label + ": pendingLoadEndBody leaked");
    check(session.pendingReopenGate() == null, label + ": pendingReopenGate leaked");
    check(session.pendingSpawnBodies() == null, label + ": pendingSpawnBodies leaked");
    check(session.clearedSectors().isEmpty(), label + ": clearedSectors leaked");
    check(session.waveAckCount(0) == 0 && session.waveAckCount(1) == 0, label + ": waveAckCounts leaked");
    check(session.stageLicenseCharacterId() == -1L, label + ": stageLicenseCharacterId leaked");
    check(session.stageLicenseWires().isEmpty(), label + ": stageLicenseWires leaked");
    check(session.loadRound() == 0, label + ": loadRound leaked");
    check(session.dungeonDifficulty() == 1, label + ": dungeonDifficulty leaked");
    check(session.dungeonRunId() == null, label + ": dungeonRunId leaked");
    check(session.dungeonRunStartedAtMillis() == 0L, label + ": dungeonRunStartedAtMillis leaked");
    check(
        SessionDungeonProgress.runStartNanos(session.stageRoom(), "run-char-a") == null,
        label + ": monotonic runStartNanos leaked");
    assertFlagsAndGateReset(session, label);
  }

  private static void assertFlagsAndGateReset(Session session, String label) {
    check(!session.tutorialASent(), label + ": tutorialASent leaked");
    check(!session.nextStageEntry(), label + ": nextStageEntry leaked");
    check(!session.postEnterSent(), label + ": postEnterSent leaked");
    check(!session.round1TailSent(), label + ": round1TailSent leaked");
    check(!session.availableAllScanned(), label + ": availableAllScanned leaked");
    check(!session.monsterDeathOpenedDoor(), label + ": monsterDeathOpenedDoor leaked");
    check(!session.changeSectorLoadEndSent(), label + ": changeSectorLoadEndSent leaked");
    check(!session.combatBossSector(), label + ": combatBossSector leaked");
    check(session.questNpcId(5001) == null, label + ": questNpcs leaked");
    check(session.combatPlayerHp() == -1.0, label + ": combatPlayerHp leaked");
    check(session.pendingInventoryRestore() == 0, label + ": pendingInventoryRestore leaked");
    check(session.pendingVillageReturn() == null, label + ": pendingVillageReturn leaked");
    check(!session.villageEntry(), label + ": villageEntry leaked");
    check(!session.villageASent(), label + ": villageASent leaked");
    check(!session.villageCSent(), label + ": villageCSent leaked");
    check(!session.enter151Pending(), label + ": enter151Pending leaked");
    check(!session.gate().isOpen(), label + ": loading gate remained open");
    AtomicInteger flushed = new AtomicInteger();
    int closed = session.gate().close(session, (s, op, body) -> flushed.incrementAndGet(), "verify");
    check(closed == 0 && flushed.get() == 0, label + ": old gate packets flushed");
  }

  private static void directSwitchWithout53506() {
    Session session = newSession();
    session.characterId(101);
    populateDungeonState(session);
    StageRoom oldRoom = session.stageRoom();

    session.characterId(202);

    check(session.characterId() == 202, "direct switch: characterId not updated");
    check(session.stageRoom() != oldRoom, "direct switch: StageRoom not rotated");
    assertDungeonReset(session, "directSwitchWithout53506");
  }

  private static void listPlayersWithout53506ThenSelect() {
    Session session = newSession();
    session.characterId(101);
    populateDungeonState(session);
    StageRoom oldRoom = session.stageRoom();

    session.characterId(-1);
    check(session.characterId() == -1, "onListPlayers: characterId not cleared");
    check(session.stageRoom() != oldRoom, "onListPlayers: StageRoom not rotated");
    assertDungeonReset(session, "onListPlayers");

    session.characterId(202);
    check(session.characterId() == 202, "reselect after list: characterId mismatch");
    assertDungeonReset(session, "reselectAfterListPlayers");
    check(session.nextLoadRound() == 1, "reselect after list: loadRound did not restart at 1");
  }

  private static void sameCharacterIdIsIdempotent() {
    Session session = newSession();
    session.characterId(101);
    populateDungeonState(session);
    StageRoom sameRoom = session.stageRoom();

    session.characterId(101);

    check(session.stageRoom() == sameRoom, "idempotent: StageRoom unexpectedly rotated");
    check("Ep01Stage02".equals(session.currentStage()), "idempotent: currentStage cleared");
    check("Sector02".equals(session.combatSector()), "idempotent: combatSector cleared");
    check("Sector03".equals(session.pendingSectorName()), "idempotent: pendingSectorName cleared");
    check(session.pendingSectorTail() != null, "idempotent: pendingSectorTail cleared");
    check(session.pendingLoadEndBody() != null, "idempotent: pendingLoadEndBody cleared");
    check(session.clearedSectors().contains("Sector01"), "idempotent: clearedSectors cleared");
    check(session.loadRound() == 2, "idempotent: loadRound cleared");
    check(session.dungeonDifficulty() == 3, "idempotent: dungeonDifficulty cleared");
    check(session.waveAckCount(0) == 3, "idempotent: waveAckCounts cleared");
    check(session.gate().isOpen(), "idempotent: gate discarded");
    check(session.combatPlayerHp() == 850.0, "idempotent: combatPlayerHp cleared");
    check(session.villageEntry(), "idempotent: villageEntry cleared");
    check(
        SessionDungeonProgress.runStartNanos(session.stageRoom(), "run-char-a") != null,
        "idempotent: monotonic runStartNanos cleared");
  }

  private static void standard53506ResetPreserved() {
    Session session = newSession();
    session.characterId(101);
    populateDungeonState(session);
    session.playerSelected(true);
    session.playerSerial(777);
    session.identityFrameSent(true);
    session.equipmentPublishedRevision("rev-1");
    session.actorStatusPublishedRevision("stat-1");
    session.actorStatusValues(Map.of("MaxHp", 1000.0));
    session.equipmentListRevisions().put(101L, "list-rev-1");
    StageRoom oldRoom = session.stageRoom();

    SessionSelectionSync.reset(session);

    check(session.characterId() == -1, "53506 reset: characterId not -1");
    check(session.stageRoom() != oldRoom, "53506 reset: StageRoom not rotated");
    check(!session.playerSelected(), "53506 reset: playerSelected leaked");
    check(session.playerSerial() == 0, "53506 reset: playerSerial leaked");
    check(!session.identityFrameSent(), "53506 reset: identityFrameSent leaked");
    check(session.equipmentPublishedRevision() == null, "53506 reset: equipmentPublishedRevision leaked");
    check(session.actorStatusPublishedRevision() == null, "53506 reset: actorStatusPublishedRevision leaked");
    check(session.actorStatusValues().isEmpty(), "53506 reset: actorStatusValues leaked");
    check(session.equipmentListRevisions().isEmpty(), "53506 reset: equipmentListRevisions leaked");
    assertDungeonReset(session, "standard53506Reset");

    populateDungeonState(session);
    SessionSelectionSync.reset(session);
    assertDungeonReset(session, "repeat53506WhenAlreadyDeselected");
  }

  @SuppressWarnings("unchecked")
  private static void putPendingWave(
      StageWaveRuntime waves, StageGraph.Key key, ScheduledFuture<?> future) {
    try {
      Field field = StageWaveRuntime.class.getDeclaredField("pending");
      field.setAccessible(true);
      ((Map<StageGraph.Key, ScheduledFuture<?>>) field.get(waves)).put(key, future);
    } catch (ReflectiveOperationException failure) {
      throw new AssertionError("Failed to seed pending wave task", failure);
    }
  }

  private static void ownerEventLoopSwitchRetiresWaves() throws Exception {
    var worker = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var accepting = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress("char-switch-wave-retire");
    Channel listener = null;
    Channel ch = null;
    try {
      listener =
          new ServerBootstrap()
              .group(accepting)
              .channel(LocalServerChannel.class)
              .childHandler(
                  new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel child) {
                      child.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                  })
              .bind(addr)
              .syncUninterruptibly()
              .channel();
      ch =
          new Bootstrap()
              .group(worker)
              .channel(LocalChannel.class)
              .handler(new ChannelInboundHandlerAdapter())
              .connect(addr)
              .syncUninterruptibly()
              .channel();

      Session session = new Session("char-switch-wave", ch, Stage.GAME);
      session.account("switch-tester");
      Channel ownerCh = ch;
      ownerCh
          .eventLoop()
          .submit(
              () -> {
                session.characterId(101);
                StageRoom roomA = session.stageRoom();
                ScheduledFuture<?> waveA =
                    ownerCh.eventLoop().schedule(() -> {}, 60, TimeUnit.SECONDS);
                putPendingWave(roomA.waves(), new StageGraph.Key(1, 1), waveA);

                session.characterId(202);
                check(session.stageRoom() != roomA, "owner-loop switch rotates StageRoom");
                check(waveA.isCancelled(), "owner-loop switch cancels pending wave task");

                StageRoom roomB = session.stageRoom();
                ScheduledFuture<?> waveB =
                    ownerCh.eventLoop().schedule(() -> {}, 60, TimeUnit.SECONDS);
                putPendingWave(roomB.waves(), new StageGraph.Key(2, 1), waveB);

                SessionSelectionSync.reset(session);
                check(session.stageRoom() != roomB, "owner-loop reset rotates StageRoom");
                check(waveB.isCancelled(), "owner-loop reset cancels pending wave task");
              })
          .syncUninterruptibly();
    } finally {
      if (ch != null) {
        ch.close().syncUninterruptibly();
      }
      if (listener != null) {
        listener.close().syncUninterruptibly();
      }
      worker.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      accepting.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  public static void main(String[] args) throws Exception {
    directSwitchWithout53506();
    listPlayersWithout53506ThenSelect();
    sameCharacterIdIsIdempotent();
    standard53506ResetPreserved();
    ownerEventLoopSwitchRetiresWaves();
    System.out.println("CharacterSwitchStateIsolationRegression: " + checks + " checks passed");
  }
}
