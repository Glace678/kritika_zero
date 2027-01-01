/* 【模块职责】验证副本轮次切换清场、关键字段可见性、单调实例 ID 与离房波次序号退役。
 * 【上游入口与下游输出】直接调用 Session、StageRoom 与 StageWaveSerials 公开接口及离线/本地 Netty 通道。
 * 【线程模型与不变量】覆盖离线线程与真实 Netty 事件循环两条路径，保持默认波次首号 505801 契约。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅做内存级单元测试，不依赖数据库或外部网络。
 */

package org.jfzr.hardening;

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
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.jfzr.redteam.guards.L084_SessionEntryLockGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;
import org.jfzr.session.StageWaveSerials;

public final class L141DungeonProgressIsolationTest {
  private static final int EXPECTED_FIRST_SERIAL = Integer.getInteger("jfzr.waveSerialStart", 505800) + 1;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void testDungeonRunIdSwitchResetsRunState() {
    Session session = new Session("l141-run-switch", null, Stage.GAME);
    session.currentStage("Stage_Test");
    session.entrySector("Sector01");
    session.combatSector("Sector02");
    session.dungeonDifficulty(3);
    session.dungeonRunId("run-1");

    session.clearedSectors().add("Stage_Test/Sector01");
    session.waveAckCount(0, 2);
    session.pendingLoadEndBody(new byte[] {1, 2, 3});
    session.pendingReopenGate("GateA");
    session.pendingSectorName("Sector02");
    session.pendingSectorTail(new int[] {7, 8});
    session.pendingSpawnBodies(List.of(new byte[] {9}));
    session.monsterDeathOpenedDoor(true);
    session.changeSectorLoadEndSent(true);
    session.availableAllScanned(true);
    session.loadRound(4);
    session.gate().open("run-1 load");
    session.gate().intercept(0xF704, new byte[] {4, 5});
    session.stageRoom().metrics().kill(System.nanoTime());

    session.dungeonRunId("run-2");

    check("run-2".equals(session.dungeonRunId()), "dungeonRunId should update to run-2");
    check(session.clearedSectors().isEmpty(), "clearedSectors leaked across dungeonRunId");
    check(session.waveAckCount(0) == 0, "waveAckCounts leaked across dungeonRunId");
    check(session.pendingLoadEndBody() == null, "pendingLoadEndBody leaked across dungeonRunId");
    check(session.pendingReopenGate() == null, "pendingReopenGate leaked across dungeonRunId");
    check(session.pendingSectorName() == null, "pendingSectorName leaked across dungeonRunId");
    check(session.pendingSectorTail() == null, "pendingSectorTail leaked across dungeonRunId");
    check(session.pendingSpawnBodies() == null, "pendingSpawnBodies leaked across dungeonRunId");
    check(!session.monsterDeathOpenedDoor(), "monsterDeathOpenedDoor leaked across dungeonRunId");
    check(!session.changeSectorLoadEndSent(), "changeSectorLoadEndSent leaked across dungeonRunId");
    check(!session.availableAllScanned(), "availableAllScanned leaked across dungeonRunId");
    check(session.loadRound() == 0, "loadRound leaked across dungeonRunId");
    check(!session.gate().isOpen(), "loading gate remained open across dungeonRunId");
    check("Stage_Test".equals(session.currentStage()), "currentStage must be preserved");
    check("Sector01".equals(session.entrySector()), "entrySector must be preserved");
    check("Sector02".equals(session.combatSector()), "combatSector must be preserved");
    check(session.dungeonDifficulty() == 3, "dungeonDifficulty must be preserved");

    session.clearedSectors().add("Stage_Test/Sector02");
    session.waveAckCount(1, 5);
    session.dungeonRunId("run-2");
    check(session.clearedSectors().contains("Stage_Test/Sector02"), "same dungeonRunId must not clear state");
    check(session.waveAckCount(1) == 5, "same dungeonRunId must not clear waveAckCounts");
  }

  private static void testVolatileFieldsOnSessionDungeonProgress() throws Exception {
    Class<?> progressClass = Class.forName("org.jfzr.session.SessionDungeonProgress");
    String[] expectedVolatileFields = {
      "dungeonRunId",
      "dungeonRunStartedAtMillis",
      "stageLicenseCharacterId",
      "stageLicenseWires",
      "combatBossSector"
    };
    for (String fieldName : expectedVolatileFields) {
      Field field = progressClass.getDeclaredField(fieldName);
      check(Modifier.isVolatile(field.getModifiers()), "Field must be volatile: " + fieldName);
    }
  }

  private static void testEntryStateSnapshotRestoreOrderCompatibility() {
    Session session = new Session("l141-snapshot", null, Stage.GAME);
    session.dungeonRunId("aborted-run");
    session.clearedSectors().add("Stage_Old/Sector99");
    session.pendingSectorName("Sector99");

    // Simulate EntryStateSnapshot.restore(): dungeonRunId is restored before backfilling sector state.
    session.currentStage("Stage_Restored");
    session.dungeonDifficulty(2);
    session.dungeonRunId("restored-run");
    session.combatSector("Sector03");
    session.combatBossSector(true);
    session.clearedSectors().clear();
    session.clearedSectors().add("Stage_Restored/Sector01");
    session.pendingSectorName("Sector03");
    session.pendingSectorTail(new int[] {11, 12});
    session.pendingLoadEndBody(new byte[] {21, 22});

    check("restored-run".equals(session.dungeonRunId()), "restored runId mismatch");
    check("Stage_Restored".equals(session.currentStage()), "restored currentStage mismatch");
    check(session.dungeonDifficulty() == 2, "restored dungeonDifficulty mismatch");
    check("Sector03".equals(session.combatSector()), "restored combatSector mismatch");
    check(session.combatBossSector(), "restored combatBossSector mismatch");
    check(session.clearedSectors().equals(java.util.Set.of("Stage_Restored/Sector01")),
        "restored clearedSectors mismatch");
    check("Sector03".equals(session.pendingSectorName()), "restored pendingSectorName mismatch");
    check(Arrays.equals(session.pendingSectorTail(), new int[] {11, 12}), "restored pendingSectorTail mismatch");
    check(Arrays.equals(session.pendingLoadEndBody(), new byte[] {21, 22}), "restored pendingLoadEndBody mismatch");
  }

  private static void assertRetiredAndReplaced(Session session, StageRoom departed, int emittedSerial) {
    StageWaveSerials oldSerials = departed.waveSerials();
    check(oldSerials.isRetired(), "departing waveSerials must be retired");
    check(oldSerials.publishedCount() == 0, "departing publishedCount must be 0");
    check(!oldSerials.contains(emittedSerial), "departing waveSerials must not contain old serial");

    oldSerials.emitted(emittedSerial + 1);
    check(oldSerials.publishedCount() == 0, "retired emitted() must be ignored");
    check(!oldSerials.contains(emittedSerial + 1), "retired emitted() must not record serial");

    boolean rejectedNext = false;
    try {
      oldSerials.next();
    } catch (IllegalStateException expected) {
      rejectedNext = true;
    }
    check(rejectedNext, "retired next() must throw IllegalStateException");

    StageRoom replacement = session.stageRoom();
    check(replacement != departed, "leaveStageRoom must publish a fresh StageRoom");
    check(replacement.stageInstanceId() > departed.stageInstanceId(),
        "stageInstanceId must strictly increase after leaveStageRoom");
    check(session.stageInstanceId() == replacement.stageInstanceId(),
        "session.stageInstanceId() must match current StageRoom");
    check(!replacement.waveSerials().isRetired(), "new room waveSerials must be active");
    check(replacement.waveSerials().publishedCount() == 0, "new room publishedCount must start at 0");
    check(replacement.waveSerials().next() == EXPECTED_FIRST_SERIAL,
        "new room first wave serial must remain " + EXPECTED_FIRST_SERIAL);
  }

  private static void testStageInstanceIdMonotonicAndWaveSerialsRetireOffline() {
    Session s1 = new Session("l141-offline-1", null, Stage.GAME);
    StageRoom r1 = s1.stageRoom();
    check(r1.stageInstanceId() > 0L, "stageInstanceId must be positive");
    check(s1.stageInstanceId() == r1.stageInstanceId(), "session proxy must match room stageInstanceId");
    check(!r1.waveSerials().isRetired(), "fresh room waveSerials must not be retired");

    int first = r1.waveSerials().next();
    check(first == EXPECTED_FIRST_SERIAL, "first serial must be " + EXPECTED_FIRST_SERIAL);
    r1.waveSerials().emitted(first);
    check(r1.waveSerials().publishedCount() == 1, "publishedCount must be 1");
    check(r1.waveSerials().contains(first), "contains must be true before retire");

    s1.leaveStageRoom();
    assertRetiredAndReplaced(s1, r1, first);

    Session s2 = new Session("l141-offline-2", null, Stage.GAME);
    check(s2.stageInstanceId() > s1.stageInstanceId(),
        "stageInstanceId must be globally monotonic across sessions");
  }

  private static void testLiveRoomWaveSerialsRetireOnLeaveStageRoom() throws Exception {
    var worker = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var server = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var addr = new LocalAddress("l141-live-retire");
    try {
      Channel listener = new ServerBootstrap().group(server).channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
            @Override
            protected void initChannel(LocalChannel ch) {
              ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
            }
          }).bind(addr).syncUninterruptibly().channel();
      Channel client = new Bootstrap().group(worker).channel(LocalChannel.class)
          .handler(new ChannelInboundHandlerAdapter()).connect(addr).syncUninterruptibly().channel();
      Session session = new Session("l141-live", client, Stage.GAME);
      client.eventLoop().submit(() -> {
        StageRoom r1 = session.stageRoom();
        int first = r1.waveSerials().next();
        check(first == EXPECTED_FIRST_SERIAL, "live room first serial must be " + EXPECTED_FIRST_SERIAL);
        r1.waveSerials().emitted(first);
        check(r1.waveSerials().publishedCount() == 1, "live room publishedCount must be 1");
        session.leaveStageRoom();
        assertRetiredAndReplaced(session, r1, first);
      }).get(10, TimeUnit.SECONDS);
      client.close().syncUninterruptibly();
      listener.close().syncUninterruptibly();
    } finally {
      worker.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
      server.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testWaveSerialsOverflowGuard() throws Exception {
    StageWaveSerials serials = StageWaveSerials.offline();
    Field lastField = StageWaveSerials.class.getDeclaredField("last");
    lastField.setAccessible(true);
    lastField.setInt(serials, Integer.MAX_VALUE - 1);

    check(serials.next() == Integer.MAX_VALUE, "should allocate Integer.MAX_VALUE before exhausting");
    boolean overflowRejected = false;
    try {
      serials.next();
    } catch (IllegalStateException expected) {
      overflowRejected = true;
    }
    check(overflowRejected, "next() at Integer.MAX_VALUE must throw IllegalStateException");
  }

  private static void seedRunState(Session session, String sector, int loadRound) {
    session.clearedSectors().add("Stage_Test/" + sector);
    session.waveAckCount(0, 3);
    session.pendingLoadEndBody(new byte[] {1, 2, 3});
    session.pendingReopenGate("GateA");
    session.pendingSectorName(sector);
    session.pendingSectorTail(new int[] {7, 8});
    session.pendingSpawnBodies(List.of(new byte[] {9}));
    session.monsterDeathOpenedDoor(true);
    session.changeSectorLoadEndSent(true);
    session.availableAllScanned(true);
    session.loadRound(loadRound);
    session.gate().open("seed-" + sector);
    session.gate().intercept(0xF704, new byte[] {4, 5});
  }

  private static void assertRunStateCleared(Session session, String label) {
    check(session.clearedSectors().isEmpty(), label + ": clearedSectors must be cleared");
    check(session.waveAckCount(0) == 0, label + ": waveAckCounts must be cleared");
    check(session.pendingLoadEndBody() == null, label + ": pendingLoadEndBody must be cleared");
    check(session.pendingReopenGate() == null, label + ": pendingReopenGate must be cleared");
    check(session.pendingSectorName() == null, label + ": pendingSectorName must be cleared");
    check(session.pendingSectorTail() == null, label + ": pendingSectorTail must be cleared");
    check(session.pendingSpawnBodies() == null, label + ": pendingSpawnBodies must be cleared");
    check(!session.monsterDeathOpenedDoor(), label + ": monsterDeathOpenedDoor must be cleared");
    check(!session.changeSectorLoadEndSent(), label + ": changeSectorLoadEndSent must be cleared");
    check(!session.availableAllScanned(), label + ": availableAllScanned must be cleared");
    check(session.loadRound() == 0, label + ": loadRound must be reset to 0");
    check(!session.gate().isOpen(), label + ": gate must be discarded");
    check(session.gate().bufferedFrames() == 0, label + ": gate buffers must be cleared");
  }

  private static void testNullInitPreservesStateWhileChangeAndClearReset() {
    Session session = new Session("l141-null-init", null, Stage.GAME);
    seedRunState(session, "Sector02", 4);

    session.dungeonRunId(null);
    session.dungeonRunId("run-1");
    check("run-1".equals(session.dungeonRunId()), "null->run-1: dungeonRunId must update");
    check("Sector02".equals(session.pendingSectorName()), "null->run-1: pendingSectorName must be preserved");
    check(session.clearedSectors().contains("Stage_Test/Sector02"), "null->run-1: clearedSectors must be preserved");
    check(session.loadRound() == 4, "null->run-1: loadRound must be preserved");
    check(session.waveAckCount(0) == 3, "null->run-1: waveAckCount must be preserved");
    check(session.gate().isOpen() && session.gate().bufferedFrames() == 1, "null->run-1: gate must be preserved");

    session.dungeonRunId("run-2");
    check("run-2".equals(session.dungeonRunId()), "run-1->run-2: dungeonRunId must update");
    assertRunStateCleared(session, "run-1->run-2");

    seedRunState(session, "Sector03", 5);
    session.dungeonRunId(null);
    check(session.dungeonRunId() == null, "run-2->null: dungeonRunId must be cleared");
    assertRunStateCleared(session, "run-2->null");
  }

  private static void testL084SnapshotRestoreFromNullPreservesLoadRound() {
    Session source = new Session("l141-l084-src", null, Stage.GAME);
    source.characterId(42);
    source.dungeonRunId("run-restored");
    source.loadRound(6);
    source.pendingSectorName("Sector04");
    source.clearedSectors().add("Stage_Test/Sector01");
    L084_SessionEntryLockGuard.SessionSnapshot snapshot =
        L084_SessionEntryLockGuard.SessionSnapshot.capture(source);

    Session target = new Session("l141-l084-dst", null, Stage.GAME);
    target.characterId(42);
    check(target.dungeonRunId() == null, "target should start with null dungeonRunId");
    snapshot.restore(target);

    check("run-restored".equals(target.dungeonRunId()), "restore: dungeonRunId mismatch");
    check(target.loadRound() == 6, "restore from null dungeonRunId must preserve loadRound");
    check("Sector04".equals(target.pendingSectorName()), "restore: pendingSectorName mismatch");
    check(target.clearedSectors().contains("Stage_Test/Sector01"), "restore: clearedSectors mismatch");
  }

  public static void main(String[] args) throws Exception {
    testDungeonRunIdSwitchResetsRunState();
    testNullInitPreservesStateWhileChangeAndClearReset();
    testL084SnapshotRestoreFromNullPreservesLoadRound();
    testVolatileFieldsOnSessionDungeonProgress();
    testEntryStateSnapshotRestoreOrderCompatibility();
    testStageInstanceIdMonotonicAndWaveSerialsRetireOffline();
    testLiveRoomWaveSerialsRetireOnLeaveStageRoom();
    testWaveSerialsOverflowGuard();
    System.out.println("L141DungeonProgressIsolationTest PASSED");
  }
}
