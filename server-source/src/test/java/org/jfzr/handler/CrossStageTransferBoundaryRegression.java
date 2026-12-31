// 【模块职责】无头自包含回归测试：覆盖跨关传送前置准入、路由预检、同名扇区重置与回城退房清理。
// 【上游入口与下游输出】基于 EmbeddedChannel 与 Database.applySchema() 临时 SQLite 库，直接驱动 CrossStageTransfer 与 StageLoadRouter。
// 【线程模型与不变量】所有状态隔离在临时目录与内存 Channel，结束后自动清理，不依赖私有 jfzr.db 或外部 Resource。
// 【安全修改指南】新增跨关门禁或运行态重置字段时，同步补充断言并验证零脏写与不误发副本尾帧。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.ChaosTower;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;

public final class CrossStageTransferBoundaryRegression {
  private static int checks;

  private CrossStageTransferBoundaryRegression() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.replay.legacyFallback", "false");
    Path dir = Files.createTempDirectory("cross-stage-boundary-");
    var config = buildConfig(dir.resolve("test.db"), dir.toString());
    var db = new Database(config.databasePath(), SoloBalance.VANILLA);
    EmbeddedChannel channel = new EmbeddedChannel();
    GameContext ctx = null;
    try {
      seedTempResources(dir);
      seedTempDb(db);
      ctx = constructContext(config, db);
      GameHandler handler = new GameHandler(ctx);
      testUnselectedCharacterRejected(handler, channel, db);
      testAuthorizationDeniedWithoutDirtyWrites(handler, ctx, channel, db);
      testRandomSectorPrecheckRejected(handler, ctx, channel, db);
      testSameNamedSectorResetsRuntimeState(handler, ctx, channel, db);
      testCrossStageReturnVillageLeavesRoomAndClearsPending(handler, ctx, channel, db);
      testReturnVillagePersistFailureRollsBackWarpTransition(handler, ctx, channel, db);
      testZeroCostCrossStagePersistFailureRollsBackEntry(handler, ctx, channel, db);
      testFindCrossStageWarpGateStrictTwoEndpointsAndMembership(handler);
      testChaosTowerTemplateTargetRejected(handler, ctx, channel, db);
      testMissingTargetWarpGateRejected(handler, ctx, channel, db);
      testMissingSpawnAndStartingPositionFailClosed(handler, ctx, channel, db);
      testCrossStageDrainsPendingMonsterExperienceOnCommitOnly(handler, ctx, channel, db);
      testInvalidDifficultyFallsBackToNormalWireOnCommitOnly(handler, ctx, channel, db);
      System.out.println("PASS CrossStageTransferBoundaryRegression checks=" + checks);
    } finally {
      channel.finishAndReleaseAll();
      if (ctx != null) {
        ctx.close();
      } else {
        db.close();
      }
      deleteTempDir(dir);
    }
  }

  private static void testUnselectedCharacterRejected(
      GameHandler handler, EmbeddedChannel channel, Database db) throws Exception {
    Session session = new Session("no-char", channel, Stage.GAME);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    var dest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", dest);
    List<Integer> ops = drainOpcodes(channel);
    check("StageA".equals(session.currentStage()), "unselected char keeps currentStage");
    check("Sector01".equals(session.combatSector()), "unselected char keeps combatSector");
    check(ops.isEmpty(), "unselected char emits no packets: " + ops);
    check(warpTransitionCount(db) == 0, "unselected char writes no warp transition");
  }

  private static void testAuthorizationDeniedWithoutDirtyWrites(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);

    var levelGated = new StageInfoDao.Destination("StageHighLevel", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", levelGated);
    check("StageA".equals(session.currentStage()), "out-of-range level keeps currentStage");
    check(drainOpcodes(channel).isEmpty(), "out-of-range level emits no packets");
    check(warpTransitionCount(db) == 0, "out-of-range level writes no warp transition");

    var unlicensed = new StageInfoDao.Destination("StageUnlicensed", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", unlicensed);
    check("StageA".equals(session.currentStage()), "missing license keeps currentStage");
    check(drainOpcodes(channel).isEmpty(), "missing license emits no packets");
    check(warpTransitionCount(db) == 0, "missing license writes no warp transition");

    var lockedVillage = new StageInfoDao.Destination("VillageLocked", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", lockedVillage);
    check("StageA".equals(session.currentStage()) && !session.villageEntry(), "locked village denied");
    check(drainOpcodes(channel).isEmpty(), "locked village emits no packets");
    check(warpTransitionCount(db) == 0, "locked village writes no warp transition");
  }

  private static void testRandomSectorPrecheckRejected(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);

    var randomStage = new StageInfoDao.Destination("StageRandom", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", randomStage);
    check("StageA".equals(session.currentStage()), "random-sector stage keeps currentStage");
    check("Sector01".equals(session.combatSector()), "random-sector stage keeps combatSector");
    check(drainOpcodes(channel).isEmpty(), "random-sector stage emits no packets");
    check(warpTransitionCount(db) == 0, "random-sector stage writes no warp transition");
  }

  private static void testSameNamedSectorResetsRuntimeState(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-stage-a");
    session.entrySector("OldEntrySector");
    session.nextStageEntry(true);
    session.pendingVillageReturn(
        new StageLicenseDao.ReturnPoint(1L, "VillageUnlocked", "Sector01", 3.0F, 0.0F, 4.0F));
    session.clearedSectors().add("StageA/Sector01");
    session.pendingSectorTail(new int[] {1, 2, 3, 4, 0, -1});

    StageRoom oldRoom = session.stageRoom();
    StageCombatState oldCombat = oldRoom.combat();
    markSectorClearedAndSettled(oldCombat);
    check(readSectorCleared(oldCombat), "precondition: StageA/Sector01 cleared=true");
    check(oldCombat.settlementDone(), "precondition: StageA/Sector01 settlementDone=true");
    oldCombat.statusEffect("stale-stage-a-buff", Map.of("Atk", 77.0), System.currentTimeMillis() + 60_000L);
    check(oldCombat.verifySkillCooldown(session.playerSerial(), 0x22334455, 1_000L, 20_000L),
        "precondition: skill cooldown recorded on old combat");
    check(session.gate().open("cross-stage-a"), "precondition: LoadingGate opened on StageA");
    check(session.gate().intercept(0xF704, new byte[] {1, 2, 3, 4}),
        "precondition: 0xF704 suspended in LoadingGate");
    AtomicInteger staleDeferred = new AtomicInteger();
    oldRoom.transfers().deferLoadEnd(session, 10L, staleDeferred::incrementAndGet);

    var dest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", dest);
    List<Integer> ops = drainOpcodes(channel);
    channel.advanceTimeBy(100L, java.util.concurrent.TimeUnit.MILLISECONDS);
    channel.runPendingTasks();

    StageRoom newRoom = session.stageRoom();
    StageCombatState newCombat = newRoom.combat();
    check(newRoom != oldRoom, "cross-stage dungeon transfer rebuilds StageRoom");
    check(!session.gate().isOpen(), "cross-stage dungeon transfer discards LoadingGate");
    check("StageB".equals(session.currentStage()), "transitioned to StageB");
    check("Sector01".equals(session.combatSector()), "entered same-named Sector01");
    check("StageB".equals(session.sectorResetStage()), "sectorResetStage updated to StageB");
    check(session.pendingSectorName() == null, "pendingSectorName cleared for dungeon cross-stage");
    check("Sector01".equals(session.entrySector()), "entrySector updated to destination Sector01");
    check(!session.nextStageEntry(), "nextStageEntry cleared for dungeon cross-stage");
    check(session.pendingVillageReturn() == null, "pendingVillageReturn cleared for dungeon cross-stage");
    check(newCombat.sectorEntryGeneration() > 0, "new room entryGeneration initialized > 0");
    check(!readSectorCleared(newCombat), "same-named sector cleared reset to false");
    check(!newCombat.settlementDone(), "same-named sector settlementDone reset to false");
    check(readModifierEffects(newCombat).isEmpty(), "new room does not inherit old modifiers");
    check(readSkillCooldowns(newCombat).isEmpty(), "new room does not inherit old skillCooldownReadyMs");
    check(session.clearedSectors().isEmpty(), "clearedSectors emptied");
    check(session.pendingSectorTail() == null, "pendingSectorTail cleared");
    check(staleDeferred.get() == 0, "old deferred transfer callback cancelled by resetRun");
    check(ops.contains(36249) && ops.contains(60229), "emitted StartStage and clock: " + ops);
    check("StageB".equals(queryString(db, "SELECT to_stage FROM character_warp_transition WHERE character_id=1")),
        "persisted StageB transition");

    channel.eventLoop().execute(() -> handler.onPacket(session, new Packet(0xFE97, new byte[0])));
    channel.eventLoop().execute(() -> handler.onPacket(session, new Packet(0x9033, new byte[0])));
    List<Integer> postLoadOps = drainOpcodes(channel);
    check(session.round1TailSent(), "first 0x9033 sets round1TailSent=true without changedSector misdetection");
    check(session.postEnterSent(), "first 0x9033 sets postEnterSent=true");
    check(!postLoadOps.contains(0xF704), "cross-stage dungeon load does not replay gated 0xF704: " + postLoadOps);

    channel.eventLoop().execute(() -> handler.onPacket(session, new Packet(0x9033, new byte[0])));
    List<Integer> replayOps = drainOpcodes(channel);
    check(session.round1TailSent(), "replayed 0x9033 keeps round1TailSent=true");
    check(session.pendingSectorName() == null, "replayed 0x9033 keeps pendingSectorName=null");
    check(!replayOps.contains(0xF704), "replayed 0x9033 does not replay gated 0xF704: " + replayOps);
  }

  private static void testCrossStageReturnVillageLeavesRoomAndClearsPending(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    int enterCountBefore = queryInt(db, "SELECT enter_count FROM character_progress WHERE character_id=1");
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageB");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-stage-b");
    session.entrySector("OldEntrySector");
    session.nextStageEntry(true);
    session.pendingVillageReturn(
        new StageLicenseDao.ReturnPoint(1L, "VillageUnlocked", "Sector01", 3.0F, 0.0F, 4.0F));
    session.availableAllScanned(true);
    session.pendingSectorName("Sector01");
    session.pendingSectorTail(new int[] {1, 2, 3, 4, 0, -1});
    check(session.gate().open("cross-stage-to-village"), "precondition: LoadingGate opened on StageB");
    check(session.gate().intercept(0xF704, new byte[] {9, 8, 7, 6}),
        "precondition: 0xF704 suspended before village transfer");
    StageRoom oldRoom = session.stageRoom();

    var villageDest = new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageB", "Sector01", "WarpGate01", villageDest);
    List<Integer> warpOps = drainOpcodes(channel);

    check("VillageUnlocked".equals(session.currentStage()), "transitioned to VillageUnlocked");
    check(session.villageEntry(), "villageEntry set to true");
    check("Sector01".equals(session.entrySector()), "entrySector updated to destination Sector01 on return village");
    check(session.pendingVillageReturn() == null, "pendingVillageReturn cleared on return village");
    check(!session.nextStageEntry(), "nextStageEntry cleared on return village");
    check(session.stageRoom() != oldRoom, "old dungeon StageRoom retired via leaveStageRoom");
    check(!session.gate().isOpen(), "cross-stage village transfer discards LoadingGate");
    check(session.pendingSectorName() == null, "pendingSectorName cleared on return village");
    check(session.pendingSectorTail() == null, "pendingSectorTail cleared on return village");
    check(warpOps.contains(42021) && warpOps.contains(60229), "emitted JoinVillage and clock: " + warpOps);
    check("VillageUnlocked".equals(queryString(db, "SELECT to_stage FROM character_warp_transition WHERE character_id=1")),
        "persisted village warp transition");
    check("VillageUnlocked".equals(queryString(db, "SELECT current_village FROM character_progress WHERE character_id=1")),
        "persisted village enter");
    check(queryInt(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == enterCountBefore + 1,
        "village enter_count incremented by 1");

    StageLoadRouter.onStageLoaded(handler, session, new Packet(0x9033, new byte[0]));
    List<Integer> loadedOps = drainOpcodes(channel);
    check(session.pendingSectorName() == null, "pendingSectorName remains null after StageLoaded");
    check(loadedOps.contains(12378), "VillageLoadEnd emitted on village StageLoaded: " + loadedOps);
    check(!loadedOps.contains(0xF704), "no gated 0xF704 replayed on village StageLoaded: " + loadedOps);
    check(!loadedOps.contains(0x15F7), "no dungeon AllLoadEnd emitted on village StageLoaded: " + loadedOps);
  }

  private static void testReturnVillagePersistFailureRollsBackWarpTransition(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    int enterCountBefore = queryInt(db, "SELECT enter_count FROM character_progress WHERE character_id=1");
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_warp_transition WHERE character_id=1");
      st.execute(
          "CREATE TRIGGER trg_boundary_progress_fail BEFORE UPDATE ON character_progress "
              + "BEGIN SELECT RAISE(ABORT, 'injected_progress_fail'); END");
    }
    try {
      Session session = newSelectedSession(ctx, channel, 1L);
      session.currentStage("StageB");
      session.combatSector("Sector01");
      session.villageEntry(false);

      var villageDest = new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01");
      CrossStageTransfer.useCrossStageLink(handler, session, "StageB", "Sector01", "WarpGate01", villageDest);
      List<Integer> ops = drainOpcodes(channel);
      check(ops.isEmpty(), "return village persist failure emits no outbound packets: " + ops);
      check(!ops.contains(42021) && !ops.contains(60229),
          "return village persist failure emits no JoinVillage or clock: " + ops);
      check("StageB".equals(session.currentStage()) && !session.villageEntry(),
          "return village persist failure keeps session stage and villageEntry unchanged");
      check(queryInt(db, "SELECT COUNT(*) FROM character_warp_transition WHERE character_id=1") == 0,
          "return village persist failure rolls back character_warp_transition");
      check(queryInt(db, "SELECT enter_count FROM character_progress WHERE character_id=1") == enterCountBefore,
          "return village persist failure keeps character_progress unchanged");
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS trg_boundary_progress_fail");
      }
    }
  }

  private static void testZeroCostCrossStagePersistFailureRollsBackEntry(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    int entriesBefore = entryCount(db, 1L);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM character_warp_transition WHERE character_id=1");
      st.execute(
          "CREATE TRIGGER trg_boundary_warp_fail BEFORE INSERT ON character_warp_transition "
              + "BEGIN SELECT RAISE(ABORT, 'injected_warp_fail'); END");
    }
    try {
      Session session = newSelectedSession(ctx, channel, 1L);
      session.currentStage("StageA");
      session.combatSector("Sector01");
      session.villageEntry(false);

      var dest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
      CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", dest);
      List<Integer> ops = drainOpcodes(channel);
      check(ops.contains(1293), "zero-cost cross-stage persist failure emits 1293: " + ops);
      check(!ops.contains(36249) && !ops.contains(60229),
          "zero-cost cross-stage persist failure emits no business packets: " + ops);
      check("StageA".equals(session.currentStage()) && !session.villageEntry(),
          "zero-cost cross-stage persist failure keeps session unchanged");
      check(entryCount(db, 1L) == entriesBefore,
          "zero-cost cross-stage persist failure rolls back character_dungeon_entry");
      check(warpTransitionCount(db) == 0,
          "zero-cost cross-stage persist failure leaves no warp transition row");
    } finally {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("DROP TRIGGER IF EXISTS trg_boundary_warp_fail");
      }
    }
  }

  private static void testFindCrossStageWarpGateStrictTwoEndpointsAndMembership(GameHandler handler) {
    StageInfoDao.Destination valid =
        CrossStageTransfer.findCrossStageWarpGate(handler, "StageA", "Sector01", "WarpGate01");
    check(
        valid != null
            && "StageB".equals(valid.stageId())
            && "Sector01".equals(valid.sectorId())
            && "WarpGate01".equals(valid.gateId()),
        "valid 2-endpoint cross-stage link resolves uniquely to StageB/Sector01/WarpGate01");

    StageInfoDao.Destination threeEndpoint =
        CrossStageTransfer.findCrossStageWarpGate(handler, "StageA", "Sector01", "WarpGate3");
    check(threeEndpoint == null, "3-endpoint malformed link (2 same-stage + 1 cross-stage) rejected");

    StageInfoDao.Destination missingTargetGate =
        CrossStageTransfer.findCrossStageWarpGate(handler, "StageA", "Sector01", "WarpGateGhost");
    check(missingTargetGate == null, "2-endpoint link with missing target sector gate rejected");
  }

  private static void testChaosTowerTemplateTargetRejected(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    clearWarpTransitions(db);
    int entriesBefore = entryCount(db, 1L);
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);

    var towerDest = new StageInfoDao.Destination(ChaosTower.ID, "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", towerDest);
    check("StageA".equals(session.currentStage()), "ChaosTower_Rank target keeps currentStage");
    check("Sector01".equals(session.combatSector()), "ChaosTower_Rank target keeps combatSector");
    check(drainOpcodes(channel).isEmpty(), "ChaosTower_Rank target emits no packets");
    check(warpTransitionCount(db) == 0, "ChaosTower_Rank target writes no warp transition");
    check(entryCount(db, 1L) == entriesBefore, "ChaosTower_Rank target writes no dungeon entry");
  }

  private static void testMissingTargetWarpGateRejected(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    clearWarpTransitions(db);
    int entriesBefore = entryCount(db, 1L);
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);

    var missingGateDest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGateMissing");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", missingGateDest);
    check("StageA".equals(session.currentStage()), "missing target gate keeps currentStage");
    check("Sector01".equals(session.combatSector()), "missing target gate keeps combatSector");
    check(drainOpcodes(channel).isEmpty(), "missing target gate emits no packets");
    check(warpTransitionCount(db) == 0, "missing target gate writes no warp transition");
    check(entryCount(db, 1L) == entriesBefore, "missing target gate writes no dungeon entry");
  }

  private static void testMissingSpawnAndStartingPositionFailClosed(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    clearWarpTransitions(db);
    int entriesBefore = entryCount(db, 1L);
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.scenePosition(new float[] {7.0F, 0.0F, 9.0F});

    var noSpawnDest = new StageInfoDao.Destination("StageNoSpawn", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", noSpawnDest);
    float[] pos = session.scenePosition();
    check("StageA".equals(session.currentStage()), "missing spawn keeps currentStage");
    check("Sector01".equals(session.combatSector()), "missing spawn keeps combatSector");
    check(pos != null && pos.length == 3 && pos[0] == 7.0F && pos[1] == 0.0F && pos[2] == 9.0F,
        "missing spawn does not overwrite session scenePosition with origin");
    check(drainOpcodes(channel).isEmpty(), "missing spawn emits no packets");
    check(warpTransitionCount(db) == 0, "missing spawn writes no warp transition");
    check(entryCount(db, 1L) == entriesBefore, "missing spawn writes no dungeon entry");
  }

  private static void testCrossStageDrainsPendingMonsterExperienceOnCommitOnly(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    clearWarpTransitions(db);
    long expBefore = queryLong(db, "SELECT exp FROM game_character WHERE id=1");
    Session session = newSelectedSession(ctx, channel, 1L);
    session.currentStage("StageA");
    session.combatSector("Sector01");
    session.villageEntry(false);
    session.dungeonRunId("run-xp-stage-a");
    session.combatPlayerHp(100.0);
    session.questNpc(9001, "TestGoblin");
    session.noteQuestDeath(9001);

    var deniedDest = new StageInfoDao.Destination("StageUnlicensed", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", deniedDest);
    check(drainOpcodes(channel).isEmpty(), "denied cross-stage emits no packets");
    check(queryLong(db, "SELECT exp FROM game_character WHERE id=1") == expBefore,
        "denied cross-stage does not grant pending monster exp");
    check(queryInt(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=9001") == 0,
        "denied cross-stage does not persist monster_exp_death");

    var stageBDest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageA", "Sector01", "WarpGate01", stageBDest);
    List<Integer> toStageOps = drainOpcodes(channel);
    check("StageB".equals(session.currentStage()), "cross-stage dungeon transfer committed to StageB");
    check(toStageOps.contains(36249), "cross-stage dungeon transfer emitted StartStage: " + toStageOps);
    check(queryInt(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=9001 AND stage_id='StageA' AND run_id='run-xp-stage-a'") == 1,
        "committed cross-stage dungeon transfer drained and persisted StageA monster kill exp");
    long expAfterStageB = queryLong(db, "SELECT exp FROM game_character WHERE id=1");
    check(expAfterStageB == expBefore + 100L,
        "committed cross-stage dungeon transfer increased character exp by 100, got=" + (expAfterStageB - expBefore));
    check(session.takeExperienceDeaths().isEmpty(),
        "experienceDeaths cleared after cross-stage dungeon commit and reset");

    StageLifecycleRouter.clearEntryInProgress(session);
    session.combatPlayerHp(100.0);
    session.questNpc(9002, "TestGoblin");
    session.noteQuestDeath(9002);
    var villageDest = new StageInfoDao.Destination("VillageUnlocked", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, session, "StageB", "Sector01", "WarpGate01", villageDest);
    List<Integer> toVillageOps = drainOpcodes(channel);
    check("VillageUnlocked".equals(session.currentStage()) && session.villageEntry(),
        "cross-stage return village committed to VillageUnlocked");
    check(toVillageOps.contains(42021), "cross-stage return village emitted JoinVillage: " + toVillageOps);
    check(queryInt(db, "SELECT COUNT(*) FROM monster_exp_death WHERE npc_serial=9002 AND stage_id='StageB'") == 1,
        "committed cross-stage return village drained and persisted StageB monster kill exp");
    long expAfterVillage = queryLong(db, "SELECT exp FROM game_character WHERE id=1");
    check(expAfterVillage == expAfterStageB + 100L,
        "committed cross-stage return village increased character exp by 100, got=" + (expAfterVillage - expAfterStageB));
    check(session.takeExperienceDeaths().isEmpty(),
        "experienceDeaths cleared after cross-stage village commit and reset");
  }

  private static void testInvalidDifficultyFallsBackToNormalWireOnCommitOnly(
      GameHandler handler, GameContext ctx, EmbeddedChannel channel, Database db) throws Exception {
    clearWarpTransitions(db);
    Session deniedSession = newSelectedSession(ctx, channel, 1L);
    deniedSession.currentStage("StageA");
    deniedSession.combatSector("Sector01");
    deniedSession.villageEntry(false);
    deniedSession.dungeonDifficulty(-1);

    var unlicensed = new StageInfoDao.Destination("StageUnlicensed", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, deniedSession, "StageA", "Sector01", "WarpGate01", unlicensed);
    check(drainOpcodes(channel).isEmpty(), "denied cross-stage with invalid difficulty emits no packets");
    check(deniedSession.dungeonDifficulty() == -1,
        "denied cross-stage preserves original dungeonDifficulty without mutation");

    Session noneSession = newSelectedSession(ctx, channel, 1L);
    noneSession.currentStage("StageA");
    noneSession.combatSector("Sector01");
    noneSession.villageEntry(false);
    noneSession.dungeonDifficulty(0);
    var stageBDest = new StageInfoDao.Destination("StageB", "Sector01", "WarpGate01");
    CrossStageTransfer.useCrossStageLink(handler, noneSession, "StageA", "Sector01", "WarpGate01", stageBDest);
    check(drainOpcodes(channel).isEmpty(), "explicit NONE difficulty (0) fails closed without NORMAL fallback");
    check("StageA".equals(noneSession.currentStage()), "explicit NONE difficulty keeps currentStage");
    check(noneSession.dungeonDifficulty() == 0, "explicit NONE difficulty preserves dungeonDifficulty=0");

    Session fallbackSession = newSelectedSession(ctx, channel, 1L);
    fallbackSession.currentStage("StageA");
    fallbackSession.combatSector("Sector01");
    fallbackSession.villageEntry(false);
    fallbackSession.dungeonDifficulty(999);
    CrossStageTransfer.useCrossStageLink(handler, fallbackSession, "StageA", "Sector01", "WarpGate01", stageBDest);
    List<Packet> frames = drainFrames(channel);
    check("StageB".equals(fallbackSession.currentStage()), "unmapped difficulty falls back to NORMAL and enters StageB");
    check(fallbackSession.dungeonDifficulty() == 1,
        "committed fallback writes back authoritative NORMAL wire value 1, got=" + fallbackSession.dungeonDifficulty());
    Integer wireDifficulty = extractStartStageDifficulty(frames);
    check(wireDifficulty != null && wireDifficulty == 1,
        "StartStage(36249) carries fallback NORMAL difficulty=1, got=" + wireDifficulty);
  }

  private static void clearWarpTransitions(Database db) throws Exception {
    try (Connection conn = db.open()) {
      if (StageSectorRouter.tableExists(conn, "character_warp_transition")) {
        try (Statement st = conn.createStatement()) {
          st.execute("DELETE FROM character_warp_transition");
        }
      }
    }
  }

  private static int entryCount(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(
            "SELECT COUNT(*) FROM character_dungeon_entry WHERE character_id=" + charId)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static Session newSelectedSession(GameContext ctx, EmbeddedChannel channel, long charId) {
    Session session = new Session("boundary-" + charId, channel, Stage.GAME);
    session.account("boundaryUser");
    session.accountId(1L);
    ctx.sessions().claimAccountOwnership(session);
    session.playerSerial(1001);
    var role = ctx.characters().findById(charId);
    check(role != null, "seeded character exists");
    session.selectCharacter(role);
    session.dungeonDifficulty(1);
    return session;
  }

  private static void markSectorClearedAndSettled(StageCombatState combat) throws Exception {
    Field sectorsField = StageCombatState.class.getDeclaredField("sectors");
    sectorsField.setAccessible(true);
    Object sectors = sectorsField.get(combat);
    Field clearedField = sectors.getClass().getDeclaredField("cleared");
    clearedField.setAccessible(true);
    clearedField.setBoolean(sectors, true);

    combat.setBossSerial(777);
    Field settlementField = StageCombatState.class.getDeclaredField("settlement");
    settlementField.setAccessible(true);
    Object settlement = settlementField.get(combat);
    var markDead = settlement.getClass().getDeclaredMethod("markDead", int.class);
    markDead.setAccessible(true);
    markDead.invoke(settlement, 777);
    var publish = settlement.getClass().getDeclaredMethod("publish");
    publish.setAccessible(true);
    publish.invoke(settlement);
  }

  private static boolean readSectorCleared(StageCombatState combat) throws Exception {
    Field sectorsField = StageCombatState.class.getDeclaredField("sectors");
    sectorsField.setAccessible(true);
    Object sectors = sectorsField.get(combat);
    Field clearedField = sectors.getClass().getDeclaredField("cleared");
    clearedField.setAccessible(true);
    return clearedField.getBoolean(sectors);
  }

  private static Map<?, ?> readModifierEffects(StageCombatState combat) throws Exception {
    Field modifiersField = StageCombatState.class.getDeclaredField("modifiers");
    modifiersField.setAccessible(true);
    Object modifiers = modifiersField.get(combat);
    Field effectsField = modifiers.getClass().getDeclaredField("effects");
    effectsField.setAccessible(true);
    return (Map<?, ?>) effectsField.get(modifiers);
  }

  private static Map<?, ?> readSkillCooldowns(StageCombatState combat) throws Exception {
    Field cooldownsField = StageCombatState.class.getDeclaredField("skillCooldownReadyMs");
    cooldownsField.setAccessible(true);
    return (Map<?, ?>) cooldownsField.get(combat);
  }

  private static void seedTempDb(Database db) throws Exception {
    db.applySchema();
    try (Connection c = db.open(); Statement s = c.createStatement()) {
      createStaticTables(s);
      seedWorldRows(s);
      seedMonsterExperienceFixtures(s);
    }
  }

  private static void createStaticTables(Statement s) throws Exception {
    s.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
    s.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, StartingSectorId TEXT, StartingPosition TEXT, StartingRectangle TEXT, ClearExp TEXT, ClearGold TEXT, Level TEXT, IsStageLevelByPlayer TEXT, RandomSector_Enable TEXT, MaxDailyPlayCount TEXT, MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT, EnterLevelRange TEXT, StageClearRewardRule_Id TEXT, LinkedStageId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, SectorCenterPosition TEXT, SectorPath TEXT, IsBossSector TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS PopInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _parent_type TEXT, _ordinal TEXT, NpcId TEXT, Position TEXT, Direction TEXT, LocationId TEXT, TeamId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS FixedNpc(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, Scale TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS FixedNpcByQuest(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Visible TEXT, QuestId TEXT, QuestType TEXT, MinimumDifficulty TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS WarpGate(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, Id TEXT, Position TEXT, Direction TEXT, StageId TEXT, SectorId TEXT, WarpGateId TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS WarpGateLinkInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT, DefaultQuest TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS Quest(row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, CompleteNpc TEXT, AcceptNpc TEXT, StageIds TEXT, src_file TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition(quest_id TEXT PRIMARY KEY, category TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_enum(name TEXT PRIMARY KEY, wire_value INTEGER, evidence TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_difficulty_rule(stage_id TEXT, difficulty TEXT, PRIMARY KEY(stage_id, difficulty))");
    s.execute("CREATE TABLE IF NOT EXISTS stage_default_license(class_code TEXT, stage_id TEXT, difficulty TEXT, source TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS quest_stage_license_reward(stage_id TEXT, difficulty TEXT, quest_id TEXT, event TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_stage_license(character_id INTEGER, stage_id TEXT, difficulty TEXT, oid INTEGER, license_type INTEGER, source TEXT, PRIMARY KEY(character_id, stage_id, difficulty))");
    s.execute("CREATE TABLE IF NOT EXISTS character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, stage_id TEXT, difficulty TEXT, origin_village TEXT, origin_sector TEXT, origin_x REAL, origin_y REAL, origin_z REAL, entered_at INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest(character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0, notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest_history(character_id INTEGER, quest_id TEXT, completed_at INTEGER, submitted_at INTEGER, archived_at INTEGER, PRIMARY KEY(character_id, quest_id))");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest_title(character_id INTEGER, oid INTEGER, title_id TEXT, source_quest TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS character_quest_equip_unlock(character_id INTEGER, equip_part TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS sector_frame_segment(stage_id TEXT, sector_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_frame_segment(stage_id TEXT, phase TEXT, start_frame INTEGER, end_frame INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS role_protocol_scene_rule(key TEXT PRIMARY KEY, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER, slot TEXT, item_id TEXT, enhance INTEGER DEFAULT 0, PRIMARY KEY(character_id, slot))");
    s.execute("CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL)");
    s.execute("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
    s.execute("CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
  }

  private static void seedWorldRows(Statement s) throws Exception {
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('default_village','VillageUnlocked'),('warp_spawn_margin','1.0'),('stage_license.level_unlock','false')");
    s.execute("INSERT OR IGNORE INTO stage_difficulty_enum VALUES('NONE',0,'test'),('NORMAL',1,'test'),('CHALLENGE',2,'test')");
    s.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,'WARRIOR','1','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(1,'StageA','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(2,'StageB','STAGE','Sector01','(1,2)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(3,'StageHighLevel','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','25','false','false','0','1','false','(20,30)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(4,'StageUnlicensed','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(5,'StageRandom','STAGE','Sector01','(0,0)','(0,0,4,4)','100','100','5','false','true','0','1','false','(1,60)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(6,'VillageUnlocked','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','1','false','false','0','1','false','','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(7,'VillageLocked','VILLAGE','Sector01','(3,4)','(0,0,8,8)','0','0','30','false','false','0','30','false','','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(8,'StageNoSpawn','STAGE','Sector01','','','100','100','5','false','false','0','1','false','(1,60)','','')");
    s.execute("INSERT OR IGNORE INTO StageInfo VALUES(9,'" + ChaosTower.ID + "','STAGE','Sector01','(1,2)','(0,0,4,4)','100','100','5','false','false','0','1','false','(1,60)','','')");
    for (int i = 1; i <= 9; i++) {
      s.execute("INSERT OR IGNORE INTO Sector VALUES(" + i + ",'StageInfo','" + i + "','0','Sector01','(0,0,0)','sector_" + i + "','false')");
    }
    s.execute("INSERT OR IGNORE INTO Sector VALUES(10,'StageInfo','1','1','Sector02','(0,0,0)','sector_10','false')");
    for (int i = 1; i <= 7; i++) {
      s.execute("INSERT OR IGNORE INTO WarpGate VALUES(" + (100 + i) + ",'Sector','" + i + "','0','WarpGate01','(1,2)','(0,0,1)','','','')");
    }
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(108,'Sector','8','0','WarpGate01','','','','','')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(109,'Sector','9','0','WarpGate01','(1,2)','(0,0,1)','','','')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(110,'Sector','1','1','WarpGate3','(2,2)','(0,0,1)','','','')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(111,'Sector','10','0','WarpGate3','(3,3)','(0,0,1)','','','')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(112,'Sector','1','2','WarpGateGhost','(4,4)','(0,0,1)','','','')");
    s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(201,'StageInfo','1','0')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(301,'WarpGateLinkInfo','201','0','','','','StageA','Sector01','WarpGate01')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(302,'WarpGateLinkInfo','201','1','','','','StageB','Sector01','WarpGate01')");
    s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(202,'StageInfo','1','1')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(303,'WarpGateLinkInfo','202','0','','','','StageA','Sector01','WarpGate3')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(304,'WarpGateLinkInfo','202','1','','','','StageA','Sector02','WarpGate3')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(305,'WarpGateLinkInfo','202','2','','','','StageB','Sector01','WarpGate01')");
    s.execute("INSERT OR IGNORE INTO WarpGateLinkInfo VALUES(203,'StageInfo','1','2')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(306,'WarpGateLinkInfo','203','0','','','','StageA','Sector01','WarpGateGhost')");
    s.execute("INSERT OR IGNORE INTO WarpGate VALUES(307,'WarpGateLinkInfo','203','1','','','','StageB','Sector01','WarpGateMissing')");
    for (int i : List.of(1, 2, 3, 4, 5, 8, 9)) {
      s.execute("INSERT OR IGNORE INTO PopInfo VALUES(" + i + ",'Sector','" + i + "','Apple::Sdb::Sector','0','TestGoblin','(2,0,2)','(0,0,1)','','1')");
    }
    for (String stage : List.of("StageA", "StageB", "StageHighLevel", "StageUnlicensed", "StageRandom", "StageNoSpawn", ChaosTower.ID)) {
      s.execute("INSERT OR IGNORE INTO stage_difficulty_rule VALUES('" + stage + "','NORMAL')");
    }
    s.execute("INSERT OR IGNORE INTO account(id,login,password_hash,cash_point) VALUES(1,'boundaryUser','x',0)");
    s.execute("INSERT OR IGNORE INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold) VALUES(1,1,0,'HeroBoundary',1,5,0,100)");
    s.execute("INSERT OR IGNORE INTO character_progress(character_id,tutorial_done,current_village) VALUES(1,1,'VillageUnlocked')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageA','NORMAL',1,0,'TEST')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageB','NORMAL',2,0,'TEST')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageHighLevel','NORMAL',3,0,'TEST')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageRandom','NORMAL',4,0,'TEST')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'StageNoSpawn','NORMAL',5,0,'TEST')");
    s.execute("INSERT OR IGNORE INTO character_stage_license VALUES(1,'" + ChaosTower.ID + "','NORMAL',6,0,'TEST')");
  }

  private static void seedMonsterExperienceFixtures(Statement s) throws Exception {
    s.execute("ALTER TABLE StageInfo ADD COLUMN EnableGiveExpWhenNpcDie TEXT DEFAULT 'true'");
    s.execute("ALTER TABLE ClassInfo ADD COLUMN ActionListId TEXT DEFAULT ''");
    s.execute("ALTER TABLE character_equipment ADD COLUMN equip_id INTEGER NOT NULL DEFAULT 0");
    s.execute("ALTER TABLE character_equipment ADD COLUMN source TEXT");
    s.execute("ALTER TABLE character_equipment ADD COLUMN note TEXT");
    s.execute("ALTER TABLE character_equipment ADD COLUMN updated_at TEXT");
    s.execute("ALTER TABLE character_equipment ADD COLUMN instance_id INTEGER");
    s.execute("CREATE TABLE IF NOT EXISTS Npc(row_id INTEGER PRIMARY KEY, Id TEXT, RaceId TEXT, Ignorable TEXT, AiScript TEXT, HpGaugeLine TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS NamedNpc(row_id INTEGER PRIMARY KEY, Id TEXT, BaseNpcId TEXT, Rank TEXT, Ignorable TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS monster_loot_npc_definition(npc_id TEXT PRIMARY KEY, definition_xml TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS monster_exp_setting(key TEXT PRIMARY KEY, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS monster_exp_curve(level INTEGER PRIMARY KEY, base_exp INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS monster_exp_multiplier(kind TEXT, name TEXT, multiplier REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS monster_exp_level_diff(min_difference INTEGER, max_difference INTEGER, slope REAL, intercept REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS monster_exp_death(character_id INTEGER NOT NULL, run_id TEXT NOT NULL, stage_id TEXT NOT NULL, sector_id TEXT NOT NULL, npc_serial INTEGER NOT NULL, npc_id TEXT NOT NULL, npc_level INTEGER NOT NULL, amount INTEGER NOT NULL, reason TEXT NOT NULL, PRIMARY KEY(character_id, run_id, stage_id, npc_serial))");
    s.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER, updated_at TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER, event_key TEXT, amount INTEGER, source TEXT, old_level INTEGER, new_level INTEGER, old_exp INTEGER, new_exp INTEGER, old_sp INTEGER, new_sp INTEGER, base_amount INTEGER, multiplier REAL, UNIQUE(character_id, event_key))");
    s.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS skill_level_growth_rule(skill_id TEXT, enabled INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS Skill(Id TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT, SkillType TEXT, SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER, SkillDetailInfo_MaxLevel INTEGER, SkillDetailInfo_AutoLearnSkillLevel INTEGER, SkillDetailInfo_LimitedLevel INTEGER, SkillDetailInfo_SpToLearn INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS SkillPointInfo(row_id INTEGER, Id TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo(row_id INTEGER, LevelRange TEXT, GainSkillPoint INTEGER, _parent_table TEXT, _parent_row_id TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, tab INTEGER DEFAULT 0, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, equipped INTEGER DEFAULT 0, option_choice TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS class_actor_status_default(class_code TEXT, status_key TEXT, value REAL, source TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER, required_rating REAL)");
    s.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
    s.execute("CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
    s.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT, status_value REAL, vip_step TEXT, step_level INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER, min_point INTEGER, tier TEXT, sub INTEGER)");
    s.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER, membership_expire INTEGER, vip_point INTEGER)");
    s.execute("INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(5, 100.0)");
    s.execute("INSERT OR IGNORE INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),('primary_step','1'),('primary_step_bonus','0'),('primary_linear','0'),('critical_BaseProbability','0'),('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')");
    s.execute("INSERT OR IGNORE INTO Npc(Id, RaceId, Ignorable, AiScript) VALUES('TestGoblin','actor','false','walk')");
    s.execute("INSERT OR IGNORE INTO monster_loot_npc_definition VALUES('TestGoblin','<item><Level value=\"5\"/><ClassType value=\"basic\"/><DefaultStatus><item type=\"pair\"><key value=\"Exp\"/><value value=\"100\"/></item></DefaultStatus></item>')");
    s.execute("INSERT OR IGNORE INTO monster_exp_setting VALUES('stage_default_give_exp','true'),('npc_default_give_exp','true'),('rate_min','0'),('rate_max','2'),('grant_min','1'),('grant_max','10000'),('dead_player_rate','0.5')");
    s.execute("INSERT OR IGNORE INTO monster_exp_curve VALUES(5, 100)");
    s.execute("INSERT OR IGNORE INTO monster_exp_multiplier VALUES('CLASS','basic',1.0),('RANK','NORMAL',1.0)");
    s.execute("INSERT OR IGNORE INTO monster_exp_level_diff VALUES(-200, 200, 0, 1)");
    s.execute("INSERT OR IGNORE INTO gameplay_setting VALUES('progression.max_level','70'),('progression.experience_multiplier','1')");
    s.execute("INSERT OR IGNORE INTO character_exp_curve VALUES(5, 10000),(6, 20000)");
    s.execute("INSERT OR IGNORE INTO character_progression(character_id, skill_points) VALUES(1, 0)");
  }

  private static ServerConfig buildConfig(Path dbPath, String resourceRoot) {
    return new ServerConfig(
        "127.0.0.1", 23333, 23332, 23331,
        dbPath.toString(), resourceRoot, ServerConfig.FrameMode.FRAMED, 4096,
        "TestWorld", "COMFORTABLE", "127.0.0.1", "INFO",
        false, 65389, false, false, "13", false, 6, 8, 30, 15, false, "",
        SoloBalance.VANILLA);
  }

  private static GameContext constructContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static List<Packet> drainFrames(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Packet> frames = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        byte[] bytes = new byte[buf.readableBytes()];
        buf.readBytes(bytes);
        for (int offset = 0; offset + 6 <= bytes.length; ) {
          int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
          if (length < 6 || length > bytes.length - offset) {
            break;
          }
          int opcode = (bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8);
          byte[] body = new byte[length - 6];
          System.arraycopy(bytes, offset + 6, body, 0, body.length);
          frames.add(new Packet(opcode, body));
          offset += length;
        }
      } finally {
        buf.release();
      }
    }
    return frames;
  }

  private static Integer extractStartStageDifficulty(List<Packet> frames) {
    for (Packet frame : frames) {
      if (frame.opcode() == 36249) {
        var decoded = StageLifecycleNativeCodec.decode(36249, frame.body());
        Object value = decoded.values().get("Difficulty");
        if (value instanceof Number number) {
          return number.intValue();
        }
      }
    }
    return null;
  }

  private static List<Integer> drainOpcodes(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> opcodes = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (!(msg instanceof ByteBuf buf)) {
        continue;
      }
      try {
        appendOpcodes(buf, opcodes);
      } finally {
        buf.release();
      }
    }
    return opcodes;
  }

  private static void appendOpcodes(ByteBuf buffer, List<Integer> opcodes) {
    byte[] bytes = new byte[buffer.readableBytes()];
    buffer.readBytes(bytes);
    for (int offset = 0; offset + 6 <= bytes.length; ) {
      int length = (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8);
      if (length < 6 || length > bytes.length - offset) {
        return;
      }
      opcodes.add((bytes[offset + 4] & 255) | ((bytes[offset + 5] & 255) << 8));
      offset += length;
    }
  }

  private static int warpTransitionCount(Database db) throws Exception {
    try (Connection conn = db.open()) {
      if (!StageSectorRouter.tableExists(conn, "character_warp_transition")) {
        return 0;
      }
      try (Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM character_warp_transition")) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void seedTempResources(Path root) throws Exception {
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 100;\n");
    Files.writeString(
        formulaDir.resolve("PlayerStatus.lua"),
        "PlayerStatus = {};\n"
            + "PlayerStatus[\"DEFAULT\"] = {};\n"
            + "PlayerStatus[\"DEFAULT\"][\"MaxHp\"] = {}; PlayerStatus[\"DEFAULT\"][\"MaxHp\"].Basis = 100; PlayerStatus[\"DEFAULT\"][\"MaxHp\"].Increment = 50;\n");
    Files.writeString(
        formulaDir.resolve("UpdateStatus.lua"),
        "local hasFloatStatusList = { \"MoveSpeed\" }\n"
            + "function CommonStatusInit(actor)\n"
            + "  actor:SetFloat(\"MoveSpeed\", 1.0)\n"
            + "end\n"
            + "function CalculatePlayerStatus(actor)\n"
            + "  actor:SetFloat(\"MonsterKillExpBonusRate\", 0.0)\n"
            + "end\n");
    Files.writeString(formulaDir.resolve("RequiredValueTable.lua"), "RequiredArmorList[1] = 10;\n");
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<allm><StageDifficultySettings><item><Id value=\"NORMAL\"/><StatusIncreaseRate>"
            + "<item><key value=\"MaxHp\"/><value value=\"1.0\"/></item>"
            + "</StatusIncreaseRate></item></StageDifficultySettings></allm>\n");
  }

  private static void deleteTempDir(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (java.io.IOException ignored) {
          throw new java.io.UncheckedIOException(ignored);
        }
      });
    }
  }

  private static void check(boolean ok, String label) {
    checks++;
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
  }
}
