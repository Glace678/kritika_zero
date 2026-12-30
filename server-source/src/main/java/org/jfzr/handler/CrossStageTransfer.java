// 【模块职责】解析不同地图之间已有的传送门目标，并提交、下发普通跨图转换。
// 【上游入口与下游输出】本房间通过闸门检查后调用；沿用原有刷怪、落点与发帧规则。
// 【线程模型与不变量】目的地唯一且存储成功之后才转换玩家会话。
// 【安全修改指南】按目标查询、数据库提交、会话切换和通知四步复核跨图行为。
package org.jfzr.handler;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.game.DungeonEntry;
import org.jfzr.game.MonsterLootSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageEntryResourceTxn;
import static org.jfzr.handler.GameHandler.log;

final class CrossStageTransfer {
  private CrossStageTransfer() {}

  private record CrossStageTarget(String stageType, float[] spawn) {}

  static StageInfoDao.Destination findCrossStageWarpGate(
      GameHandler game, String stage, String sector, String gate) {
    String sql =
        "SELECT DISTINCT target.StageId, target.SectorId, target.WarpGateId"
            + " FROM WarpGate origin"
            + " JOIN WarpGateLinkInfo link ON origin._parent_table='WarpGateLinkInfo'"
            + " AND origin._parent_row_id=CAST(link.row_id AS TEXT)"
            + " JOIN WarpGate target ON target._parent_table='WarpGateLinkInfo'"
            + " AND target._parent_row_id=origin._parent_row_id AND target.row_id<>origin.row_id"
            + " WHERE origin.StageId=? AND origin.SectorId=? AND origin.WarpGateId=?"
            + " AND origin.StageId<>target.StageId"
            + " ORDER BY target.StageId, target.SectorId, target.WarpGateId LIMIT 2";
    try (Connection conn = game.ctx.database().open()) {
      if (!StageSectorRouter.tableExists(conn, "WarpGate") || !StageSectorRouter.tableExists(conn, "WarpGateLinkInfo")) {
        return null;
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, stage);
        ps.setString(2, sector);
        ps.setString(3, gate);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          StageInfoDao.Destination dest =
              new StageInfoDao.Destination(rs.getString(1), rs.getString(2), rs.getString(3));
          if (rs.next()) {
            log.warn("[Game] Ambiguous cross-stage portal link: {}/{}/{}", stage, sector, gate);
            return null;
          }
          return dest;
        }
      }
    } catch (SQLException ex) {
      log.warn("[Game] cross-stage portal query failed {}/{}/{}: {}", stage, sector, gate, ex.getMessage());
      return null;
    }
  }

  static void useCrossStageLink(
      GameHandler game, Session session, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination destination) {
    if (!StageLifecycleRouter.isSessionChannelActive(session)) {
      log.warn("[Game] Cross-stage warp denied (inactive channel): char={} target={}",
          session == null ? -1 : session.characterId(), destination.stageId());
      return;
    }
    if (session.characterId() <= 0) {
      log.warn("[Game] Cross-stage warp denied (no character): target={}", destination.stageId());
      return;
    }
    if (!StageLifecycleRouter.tryBeginEntry(session)) {
      log.warn("[Game] Cross-stage warp denied (entry in progress): char={} target={}",
          session.characterId(), destination.stageId());
      return;
    }
    boolean entered = false;
    try {
      entered = executeCrossStageTransfer(game, session, fromStage, fromSector, fromGate, destination);
    } finally {
      if (!entered) {
        StageLifecycleRouter.clearEntryInProgress(session);
      }
    }
  }

  private static boolean executeCrossStageTransfer(
      GameHandler game, Session session, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination destination) {
    CrossStageTarget target = resolveCrossStageTarget(game, destination);
    if (target == null) {
      log.warn("[Game] Invalid cross-stage target: {}/{}/{}",
          destination.stageId(), destination.sectorId(), destination.gateId());
      return false;
    }
    boolean toVillage = "VILLAGE".equalsIgnoreCase(target.stageType());
    String difficulty = game.ctx.stageLicenses().difficulty(session.dungeonDifficulty());
    if (difficulty == null || difficulty.isBlank()) {
      difficulty = "NORMAL";
    }
    if (!DungeonEntry.allowCrossStage(
        game.ctx, session, destination.stageId(), session.dungeonDifficulty(), difficulty, toVillage)) {
      return false;
    }
    if (!toVillage && !new StageBusinessFrames(game.ctx).supportsStageRoute(destination.stageId())) {
      log.warn("[Game] Cross-stage warp denied (unsupported route): char={} target={}",
          session.characterId(), destination.stageId());
      return false;
    }
    if (!commitCrossStagePersistence(game, session, fromStage, fromSector, fromGate, destination, toVillage, difficulty)) {
      return false;
    }
    if (!StageLifecycleRouter.isSessionChannelActive(session)) {
      log.error("[Game] Cross-stage channel inactive after commit char={} target={}",
          session.characterId(), destination.stageId());
      StageLifecycleRouter.cleanupAfterSendFailure(session);
      return false;
    }
    applyCrossStageSessionState(game, session, destination, target, toVillage);
    emitCrossStagePacketsOrCleanup(game, session, destination, target, toVillage);
    return true;
  }

  private static boolean commitCrossStagePersistence(
      GameHandler game, Session session, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination destination, boolean toVillage, String difficulty) {
    if (toVillage) {
      return persistCrossStageTransition(game, session, fromStage, fromSector, fromGate, destination);
    }
    return authorizeAndPersistStageCrossStage(
        game, session, fromStage, fromSector, fromGate, destination, difficulty);
  }

  private static void emitCrossStagePacketsOrCleanup(
      GameHandler game, Session session, StageInfoDao.Destination destination,
      CrossStageTarget target, boolean toVillage) {
    try {
      emitCrossStagePackets(game, session, destination, target, toVillage);
    } catch (RuntimeException failure) {
      log.error("[Game] Cross-stage packet delivery failed char={} target={}: {}",
          session.characterId(), destination.stageId(), failure.getMessage(), failure);
      StageLifecycleRouter.cleanupAfterSendFailure(session);
      throw failure;
    }
  }

  private static boolean authorizeAndPersistStageCrossStage(
      GameHandler game, Session session, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination destination, String difficulty) {
    long charId = session.characterId();
    StageLicenseDao.ReturnPoint returnPoint =
        session.villageEntry() ? VillageReturnSync.departure(session) : null;
    String originVillage = session.villageEntry() ? fromStage : null;
    StageEntryResourceTxn.BeforeCommitHook persistHook = (conn, entryRecorded) -> {
      if (!entryRecorded) {
        StageEntryResourceTxn.recordEntryInTxn(
            conn, charId, destination.stageId(), difficulty, originVillage, returnPoint);
      }
      upsertWarpTransition(conn, charId, fromStage, fromSector, fromGate, destination, false);
    };
    DungeonEntry.Consumption consumption = DungeonEntry.authorizeCrossStage(
        game.ctx, session, destination.stageId(), difficulty, fromStage, persistHook);
    if (consumption == null) {
      log.warn("[Game] Cross-stage warp denied (resource gate): char={} target={} diff={}",
          charId, destination.stageId(), difficulty);
      return false;
    }
    return true;
  }

  private static CrossStageTarget resolveCrossStageTarget(GameHandler game, StageInfoDao.Destination dest) {
    if (dest.stageId() == null || dest.stageId().isBlank() || dest.sectorId() == null || dest.sectorId().isBlank()) {
      return null;
    }
    String stageType = null;
    String sql =
        "SELECT t.StageType FROM StageInfo t"
            + " JOIN Sector s ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)"
            + " WHERE t.Id=? AND s.Id=? ORDER BY t.row_id LIMIT 1";
    try (Connection conn = game.ctx.database().open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, dest.stageId());
      ps.setString(2, dest.sectorId());
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        stageType = rs.getString(1);
      }
    } catch (SQLException ex) {
      log.warn("[Game] verify cross-stage target failed {}: {}", dest.stageId(), ex.getMessage());
      return null;
    }
    if (!"VILLAGE".equalsIgnoreCase(stageType) && !"STAGE".equalsIgnoreCase(stageType)) {
      return null;
    }
    if ("STAGE".equalsIgnoreCase(stageType)
        && DungeonEntry.hasRandomSectors(game.ctx, dest.stageId())) {
      log.warn("[Game] Cross-stage warp denied (random-sector stage requires persisted route plan): target={}",
          dest.stageId());
      return null;
    }
    float[] spawn = resolveCrossStageSpawn(game, dest);
    return spawn == null ? null : new CrossStageTarget(stageType.toUpperCase(), spawn);
  }

  private static float[] resolveCrossStageSpawn(GameHandler game, StageInfoDao.Destination dest) {
    try {
      float[] portalSpawn = game.ctx.stageInfos().spawn(dest);
      if (portalSpawn != null && portalSpawn.length >= 5) {
        return portalSpawn;
      }
    } catch (RuntimeException ex) {
      log.debug("[Game] cross-stage portal spawn fallback for {}: {}", dest.stageId(), ex.getMessage());
    }
    try {
      float[] start = game.ctx.stageInfos().startingPosition(dest.stageId());
      if (start != null && start.length >= 3) {
        return new float[] {start[0], start[1], start[2], 0.0F, 1.0F};
      }
    } catch (RuntimeException ex) {
      log.debug("[Game] cross-stage starting position missing for {}: {}", dest.stageId(), ex.getMessage());
    }
    return new float[] {0.0F, 0.0F, 0.0F, 0.0F, 1.0F};
  }

  private static boolean persistCrossStageTransition(
      GameHandler game, Session session, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination dest) {
    long charId = session.characterId();
    if (charId <= 0L) {
      return false;
    }
    try (Connection conn = game.ctx.database().open()) {
      ensureWarpTransitionTable(conn);
      return commitVillageTransition(conn, charId, fromStage, fromSector, fromGate, dest);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[Game] persist cross-stage warp failed char={} -> {}: {}", charId, dest.stageId(), ex.getMessage());
      return false;
    }
  }

  private static boolean commitVillageTransition(
      Connection conn, long charId, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination dest) throws SQLException {
    conn.setAutoCommit(false);
    try {
      upsertWarpTransitionRow(conn, charId, fromStage, fromSector, fromGate, dest, true);
      recordVillageEnterInTxn(conn, charId, dest.stageId());
      conn.commit();
      return true;
    } catch (SQLException | RuntimeException ex) {
      rollbackQuietly(conn, charId, ex);
      log.warn("[Game] persist cross-stage warp failed char={} -> {}: {}", charId, dest.stageId(), ex.getMessage());
      return false;
    } finally {
      conn.setAutoCommit(true);
    }
  }

  private static void rollbackQuietly(Connection conn, long charId, Throwable primary) {
    try {
      conn.rollback();
    } catch (SQLException rollbackEx) {
      primary.addSuppressed(rollbackEx);
      log.warn("[Game] rollback cross-stage warp failed char={}: {}", charId, rollbackEx.getMessage());
    }
  }

  private static void recordVillageEnterInTxn(Connection conn, long charId, String village) throws SQLException {
    String sql =
        "INSERT INTO character_progress"
            + " (character_id, enter_count, current_village, last_enter_at, tutorial_done, tutorial_end_at)"
            + " VALUES (?, 1, ?, datetime('now'), 0, NULL)"
            + " ON CONFLICT(character_id) DO UPDATE SET"
            + " enter_count = character_progress.enter_count + 1,"
            + " current_village = excluded.current_village,"
            + " last_enter_at = excluded.last_enter_at";
    String resolvedVillage = village == null || village.isBlank() ? "Ep01Village01" : village;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setString(2, resolvedVillage);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Village visit not recorded: " + charId);
      }
    }
  }

  private static void ensureWarpTransitionTable(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_warp_transition("
              + "character_id INTEGER PRIMARY KEY, from_stage TEXT NOT NULL, from_sector TEXT NOT NULL,"
              + "from_gate TEXT NOT NULL, to_stage TEXT NOT NULL, to_sector TEXT NOT NULL,"
              + "to_gate TEXT NOT NULL, transition_type TEXT NOT NULL, transitioned_at INTEGER NOT NULL)");
    }
  }

  private static void upsertWarpTransition(
      Connection conn, long charId, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination dest, boolean toVillage) throws SQLException {
    ensureWarpTransitionTable(conn);
    upsertWarpTransitionRow(conn, charId, fromStage, fromSector, fromGate, dest, toVillage);
  }

  private static void upsertWarpTransitionRow(
      Connection conn, long charId, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination dest, boolean toVillage) throws SQLException {
    String sql =
        "INSERT INTO character_warp_transition VALUES(?,?,?,?,?,?,?,?,?)"
            + " ON CONFLICT(character_id) DO UPDATE SET"
            + " from_stage=excluded.from_stage, from_sector=excluded.from_sector, from_gate=excluded.from_gate,"
            + " to_stage=excluded.to_stage, to_sector=excluded.to_sector, to_gate=excluded.to_gate,"
            + " transition_type=excluded.transition_type, transitioned_at=excluded.transitioned_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setString(2, fromStage);
      ps.setString(3, fromSector);
      ps.setString(4, fromGate);
      ps.setString(5, dest.stageId());
      ps.setString(6, dest.sectorId());
      ps.setString(7, dest.gateId() == null ? "" : dest.gateId());
      ps.setString(8, toVillage ? "VILLAGE" : "STAGE");
      ps.setLong(9, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static void resetCrossStageSessionFields(Session session) {
    session.combatPlayerHp(-1.0);
    session.combatHits(0);
    session.clearWaveAckCounts();
    session.monsterDeathOpenedDoor(false);
    session.pendingSpawnBodies(null);
    session.pendingReopenGate(null);
    session.changeSectorLoadEndSent(false);
    session.clearedSectors().clear();
    session.nextStageEntry(false);
    DungeonEntry.clearReceipt(session);
    StageLoadRouter.clearLoadedMark(session);
    EconomyPacketRouter.beforeStage(session);
  }

  private static void applyCrossStageSessionState(
      GameHandler game, Session session, StageInfoDao.Destination dest,
      CrossStageTarget target, boolean toVillage) {
    VehicleValidationService.dismountOnSceneChange(
        game.ctx,
        session,
        toVillage,
        (sender, reply) -> Phase8GameplayRouter.broadcastToSameStage(game.ctx, sender, reply));
    StageWarpPresence.clearCharacter(game.ctx.database(), session);
    session.stageRoom().transfers().resetRun(session);
    resetCrossStageSessionFields(session);
    session.identityFrameSent(false);
    session.currentStage(dest.stageId());
    session.villageEntry(toVillage);
    float[] s = target.spawn();
    session.scenePosition(new float[] {s[0], s[1], s[2]});
    session.sceneDirection(new float[] {s[3], 0.0F, s[4]});
    String previousRunId = session.dungeonRunId();
    long previousCharacterId = session.characterId();
    String nextRunId = toVillage ? null : UUID.randomUUID().toString();
    StageLifecycleRouter.recordRunStartNanos(session, nextRunId, System.nanoTime());
    if (toVillage) {
      session.leaveStageRoom();
      session.combatSector(dest.sectorId());
      session.combatBossSector(false);
      session.sectorResetStage(null);
      session.dungeonRunId(null);
      session.dungeonRunStartedAtMillis(0L);
      session.villageASent(false);
      session.villageCSent(false);
      session.pendingSectorName(null);
      session.pendingSectorTail(null);
      session.pendingLoadEndBody(null);
    } else {
      session.leaveStageRoom();
      session.stageRoom().combat().enterSectorAfterGate(session, dest.sectorId());
      session.combatBossSector(game.ctx.stageInfos().bossSector(dest.stageId(), dest.sectorId()));
      session.dungeonRunId(nextRunId);
      session.dungeonRunStartedAtMillis(System.currentTimeMillis());
      session.sectorResetStage(dest.stageId());
      session.loadRound(0);
      session.tutorialASent(false);
      session.round1TailSent(false);
      session.postEnterSent(false);
      session.pendingLoadEndBody(
          CombatHandler.buildChangeSectorLoadEnd(
              session.playerSerial(), s[0], s[1], s[2], s[3], 0.0F, s[4]));
      session.pendingSectorName(dest.sectorId());
    }
    MonsterLootSync.purgeRunIfChanged(game.ctx, previousCharacterId, previousRunId, nextRunId);
  }

  private static void emitCrossStagePackets(
      GameHandler game, Session session, StageInfoDao.Destination dest,
      CrossStageTarget target, boolean toVillage) {
    StageBusinessFrames frames = new StageBusinessFrames(game.ctx);
    if (toVillage) {
      game.ctx.sendPacket(session, frames.joinVillage(session, dest.stageId(), dest.sectorId(), false, false, false));
      game.ctx.sendPacket(session, frames.clock());
    } else {
      for (Packet entryFrame : frames.entryData(session)) {
        game.ctx.sendPacket(session, entryFrame);
      }
    }
    float[] s = target.spawn();
    log.info("[Game] cross-stage warp -> {}/{} ({}) pos=({},{},{})",
        dest.stageId(), dest.sectorId(), target.stageType(), s[0], s[1], s[2]);
  }
}
