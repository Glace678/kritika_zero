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
import org.jfzr.combat.ChaosTower;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.feature.WriteTxn;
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

  private record Transition(long characterId, String fromStage, String fromSector, String fromGate,
      String toStage, String toSector, String toGate, String type, long at) {}

  private static final String CROSS_STAGE_LINK_SQL =
      "SELECT DISTINCT target.StageId, target.SectorId, target.WarpGateId"
          + " FROM WarpGate origin"
          + " JOIN WarpGateLinkInfo link ON origin._parent_table='WarpGateLinkInfo'"
          + " AND origin._parent_row_id=CAST(link.row_id AS TEXT)"
          + " JOIN WarpGate target ON target._parent_table='WarpGateLinkInfo'"
          + " AND target._parent_row_id=origin._parent_row_id AND target.row_id<>origin.row_id"
          + " JOIN StageInfo originStage ON originStage.Id=origin.StageId"
          + " JOIN Sector originSector ON originSector._parent_table='StageInfo'"
          + " AND originSector._parent_row_id=CAST(originStage.row_id AS TEXT)"
          + " AND originSector.Id=origin.SectorId"
          + " JOIN WarpGate originGate ON originGate._parent_table='Sector'"
          + " AND originGate._parent_row_id=CAST(originSector.row_id AS TEXT)"
          + " AND originGate.Id=origin.WarpGateId"
          + " JOIN StageInfo targetStage ON targetStage.Id=target.StageId"
          + " JOIN Sector targetSector ON targetSector._parent_table='StageInfo'"
          + " AND targetSector._parent_row_id=CAST(targetStage.row_id AS TEXT)"
          + " AND targetSector.Id=target.SectorId"
          + " JOIN WarpGate targetGate ON targetGate._parent_table='Sector'"
          + " AND targetGate._parent_row_id=CAST(targetSector.row_id AS TEXT)"
          + " AND targetGate.Id=target.WarpGateId"
          + " WHERE origin.StageId=? AND origin.SectorId=? AND origin.WarpGateId=?"
          + " AND origin.StageId<>target.StageId"
          + " AND (SELECT COUNT(*) FROM WarpGate ep"
          + " WHERE ep._parent_table='WarpGateLinkInfo'"
          + " AND ep._parent_row_id=CAST(link.row_id AS TEXT))=2"
          + " ORDER BY target.StageId, target.SectorId, target.WarpGateId LIMIT 2";

  static StageInfoDao.Destination findCrossStageWarpGate(
      GameHandler game, String stage, String sector, String gate) {
    if (isBlank(stage) || isBlank(sector) || isBlank(gate)) {
      return null;
    }
    try (Connection conn = game.ctx.database().open()) {
      if (!hasCrossStagePortalTables(conn)) {
        return null;
      }
      return queryCrossStageDestination(conn, stage, sector, gate);
    } catch (SQLException ex) {
      log.warn("[Game] cross-stage portal query failed {}/{}/{}: {}", stage, sector, gate, ex.getMessage());
      return null;
    }
  }

  private static boolean hasCrossStagePortalTables(Connection conn) throws SQLException {
    return StageSectorRouter.tableExists(conn, "WarpGate")
        && StageSectorRouter.tableExists(conn, "WarpGateLinkInfo")
        && StageSectorRouter.tableExists(conn, "StageInfo")
        && StageSectorRouter.tableExists(conn, "Sector");
  }

  private static StageInfoDao.Destination queryCrossStageDestination(
      Connection conn, String stage, String sector, String gate) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(CROSS_STAGE_LINK_SQL)) {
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
  }

  static void useCrossStageLink(
      GameHandler game, Session session, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination destination) {
    if (!StageLifecycleRouter.isSessionChannelActive(session)) {
      log.warn("[Game] Cross-stage warp denied (session channel inactive): char={} target={}",
          session == null ? 0 : session.characterId(), destination.stageId());
      return;
    }
    if (!StageLifecycleRouter.tryAcquireEntry(session)) {
      log.warn("[Game] Cross-stage warp denied (stage entry already in progress): char={} target={}",
          session.characterId(), destination.stageId());
      return;
    }
    boolean entered = false;
    try {
      entered = executeCrossStageLink(game, session, fromStage, fromSector, fromGate, destination);
    } finally {
      if (!entered) {
        StageLifecycleRouter.clearEntryInProgress(session);
      }
    }
  }

  private static boolean executeCrossStageLink(
      GameHandler game, Session session, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination destination) {
    if (session.characterId() <= 0) {
      log.warn("[Game] Cross-stage warp denied (no character): target={}", destination.stageId());
      return false;
    }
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
    boolean persisted = toVillage
        ? persistCrossStageTransition(game, session, fromStage, fromSector, fromGate, destination)
        : authorizeAndPersistStageCrossStage(
            game, session, fromStage, fromSector, fromGate, destination, difficulty);
    if (!persisted) {
      return false;
    }
    applyCrossStageSessionState(game, session, destination, target, toVillage);
    return deliverCrossStageFrames(game, session, destination, target, toVillage);
  }

  private static boolean deliverCrossStageFrames(
      GameHandler game, Session session, StageInfoDao.Destination destination,
      CrossStageTarget target, boolean toVillage) {
    if (!StageLifecycleRouter.isSessionChannelActive(session)) {
      log.error("[Game] cross-stage channel inactive after commit char={} target={}",
          session.characterId(), destination.stageId());
      StageLifecycleRouter.cleanupAfterSendFailure(session);
      return false;
    }
    try {
      emitCrossStagePackets(game, session, destination, target, toVillage);
      return true;
    } catch (RuntimeException failure) {
      log.error("[Game] cross-stage post-commit frame delivery failed char={} target={}: {}",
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
      if (!StageLifecycleRouter.isSessionChannelActive(session)) {
        throw new IllegalStateException("Session channel inactive before cross-stage commit");
      }
      if (!entryRecorded) {
        StageEntryResourceTxn.recordEntryInTxn(
            conn, charId, destination.stageId(), difficulty, originVillage, returnPoint);
      }
      ensureWarpTransitionTable(conn);
      var transition = transition(charId, fromStage, fromSector, fromGate, destination, "STAGE");
      storeTransition(conn, transition);
      requireTransition(conn, transition);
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
    if (dest == null || isBlank(dest.stageId()) || isBlank(dest.sectorId()) || isBlank(dest.gateId())) {
      return null;
    }
    if (ChaosTower.ID.equalsIgnoreCase(dest.stageId())) {
      log.warn("[Game] Cross-stage warp denied (ChaosTower template stage): target={}", dest.stageId());
      return null;
    }
    String stageType = verifyTargetStageAndGate(game, dest);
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

  private static String verifyTargetStageAndGate(GameHandler game, StageInfoDao.Destination dest) {
    String sql =
        "SELECT t.StageType FROM StageInfo t"
            + " JOIN Sector s ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)"
            + " WHERE t.Id=? AND s.Id=? ORDER BY t.row_id LIMIT 1";
    try (Connection conn = game.ctx.database().open()) {
      String stageType = queryStageType(conn, sql, dest);
      if (stageType == null) {
        return null;
      }
      if (!targetGateExists(game, conn, dest)) {
        log.warn("[Game] Cross-stage warp denied (missing target warp gate): target={}/{}/{}",
            dest.stageId(), dest.sectorId(), dest.gateId());
        return null;
      }
      return stageType;
    } catch (SQLException ex) {
      log.warn("[Game] verify cross-stage target failed {}: {}", dest.stageId(), ex.getMessage());
      return null;
    }
  }

  private static String queryStageType(
      Connection conn, String sql, StageInfoDao.Destination dest) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, dest.stageId());
      ps.setString(2, dest.sectorId());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static boolean targetGateExists(
      GameHandler game, Connection conn, StageInfoDao.Destination dest) throws SQLException {
    var graph = game.ctx.stageInfos().catalog().stage(dest.stageId());
    if (graph != null) {
      var sector = graph.sectors().get(dest.sectorId());
      return sector != null && sector.gates().containsKey(dest.gateId());
    }
    if (!StageSectorRouter.tableExists(conn, "WarpGate")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM WarpGate g"
            + " JOIN Sector s ON g._parent_table='Sector' AND g._parent_row_id=CAST(s.row_id AS TEXT)"
            + " JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)"
            + " WHERE t.Id=? AND s.Id=? AND g.Id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, dest.stageId());
      ps.setString(2, dest.sectorId());
      ps.setString(3, dest.gateId());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static float[] resolveCrossStageSpawn(GameHandler game, StageInfoDao.Destination dest) {
    try {
      float[] portalSpawn = game.ctx.stageInfos().spawn(dest);
      if (allFinite(portalSpawn, 5)) {
        return portalSpawn;
      }
    } catch (RuntimeException ex) {
      log.debug("[Game] cross-stage portal spawn fallback for {}: {}", dest.stageId(), ex.getMessage());
    }
    try {
      float[] start = game.ctx.stageInfos().startingPosition(dest.stageId());
      if (allFinite(start, 3)) {
        return new float[] {start[0], start[1], start[2], 0.0F, 1.0F};
      }
    } catch (RuntimeException ex) {
      log.debug("[Game] cross-stage starting position missing for {}: {}", dest.stageId(), ex.getMessage());
    }
    log.warn("[Game] Cross-stage warp denied (missing or non-finite spawn): target={}/{}/{}",
        dest.stageId(), dest.sectorId(), dest.gateId());
    return null;
  }

  private static boolean allFinite(float[] values, int count) {
    if (values == null || values.length < count) {
      return false;
    }
    for (int i = 0; i < count; i++) {
      if (!Float.isFinite(values[i])) {
        return false;
      }
    }
    return true;
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static boolean persistCrossStageTransition(
      GameHandler game, Session session, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination dest) {
    long charId = session.characterId();
    if (charId <= 0L || !StageLifecycleRouter.isSessionChannelActive(session)) {
      return false;
    }
    try (Connection conn = game.ctx.database().open()) {
      ensureWarpTransitionTable(conn);
      try (WriteTxn txn = WriteTxn.withFiveSecondWait(conn)) {
        var transition = transition(charId, fromStage, fromSector, fromGate, dest, "VILLAGE");
        storeTransition(conn, transition);
        game.ctx.progress().recordVillageEnter(conn, charId, dest.stageId(), false);
        requireTransition(conn, transition);
        txn.commit();
        return true;
      }
    } catch (SQLException | RuntimeException ex) {
      log.warn("[Game] persist cross-stage warp failed char={} -> {}: {}", charId, dest.stageId(), ex.getMessage());
      return false;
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

  private static Transition transition(long characterId, String stage, String sector, String gate,
      StageInfoDao.Destination destination, String type) {
    return new Transition(characterId, stage, sector, gate, destination.stageId(), destination.sectorId(),
        destination.gateId(), type, System.currentTimeMillis());
  }

  private static void storeTransition(Connection connection, Transition transition) throws SQLException {
    String sql = """
        INSERT INTO character_warp_transition(
          character_id,from_stage,from_sector,from_gate,to_stage,to_sector,
          to_gate,transition_type,transitioned_at)
        VALUES(?,?,?,?,?,?,?,?,?)
        ON CONFLICT(character_id) DO UPDATE SET
          from_stage=excluded.from_stage, from_sector=excluded.from_sector,
          from_gate=excluded.from_gate, to_stage=excluded.to_stage,
          to_sector=excluded.to_sector, to_gate=excluded.to_gate,
          transition_type=excluded.transition_type, transitioned_at=excluded.transitioned_at
        """;
    try (PreparedStatement add = connection.prepareStatement(sql)) {
      bindTransition(add, transition);
      if (add.executeUpdate() != 1) {
        throw new SQLException("Cross-stage transition was not recorded: " + transition.characterId());
      }
    }
  }

  private static void requireTransition(Connection connection, Transition transition) throws SQLException {
    String sql = """
        SELECT 1 FROM character_warp_transition
        WHERE character_id=? AND from_stage=? AND from_sector=? AND from_gate=?
          AND to_stage=? AND to_sector=? AND to_gate=? AND transition_type=? AND transitioned_at=?
        """;
    try (PreparedStatement find = connection.prepareStatement(sql)) {
      bindTransition(find, transition);
      try (ResultSet row = find.executeQuery()) {
        if (!row.next()) {
          throw new SQLException("Stored cross-stage transition differs: " + transition.characterId());
        }
      }
    }
  }

  private static void bindTransition(PreparedStatement statement, Transition transition)
      throws SQLException {
    statement.setLong(1, transition.characterId());
    statement.setString(2, transition.fromStage());
    statement.setString(3, transition.fromSector());
    statement.setString(4, transition.fromGate());
    statement.setString(5, transition.toStage());
    statement.setString(6, transition.toSector());
    statement.setString(7, transition.toGate());
    statement.setString(8, transition.type());
    statement.setLong(9, transition.at());
  }

  private static void applyCrossStageSessionState(
      GameHandler game, Session session, StageInfoDao.Destination dest,
      CrossStageTarget target, boolean toVillage) {
    StageLifecycleRouter.cancelActiveTradeOnSceneChange(
        game, session, toVillage ? "cross-stage-village" : "cross-stage-dungeon");
    VehicleValidationService.dismountOnSceneChange(
        game.ctx,
        session,
        toVillage,
        (sender, reply) -> Phase8GameplayRouter.broadcastToSameStage(game.ctx, sender, reply));
    StageWarpPresence.clearCharacter(game.ctx.database(), session);
    String previousRunId = session.dungeonRunId();
    long previousCharacterId = session.characterId();
    String nextRunId = toVillage ? null : UUID.randomUUID().toString();
    StageLifecycleRouter.resetRunCombatState(session, toVillage, nextRunId);
    session.nextStageEntry(false);
    session.identityFrameSent(false);
    session.currentStage(dest.stageId());
    session.villageEntry(toVillage);
    session.pendingVillageReturn(null);
    session.nextStageEntry(false);
    session.entrySector(dest.sectorId());
    session.pendingSectorName(null);
    session.pendingSectorTail(null);
    float[] s = target.spawn();
    session.scenePosition(new float[] {s[0], s[1], s[2]});
    session.sceneDirection(new float[] {s[3], 0.0F, s[4]});
    if (toVillage) {
      session.combatSector(dest.sectorId());
      session.combatBossSector(false);
      session.sectorResetStage(null);
      session.villageASent(false);
      session.villageCSent(false);
      session.pendingLoadEndBody(null);
    } else {
      session.stageRoom().combat().enterSectorAfterGate(session, dest.sectorId());
      session.combatBossSector(game.ctx.stageInfos().bossSector(dest.stageId(), dest.sectorId()));
      session.sectorResetStage(dest.stageId());
      session.loadRound(0);
      session.tutorialASent(false);
      session.round1TailSent(false);
      session.postEnterSent(false);
      session.pendingLoadEndBody(
          CombatHandler.buildChangeSectorLoadEnd(
              session.playerSerial(), s[0], s[1], s[2], s[3], 0.0F, s[4]));
      session.pendingSectorName(null);
    }
    MonsterLootSync.purgeRunIfChanged(game.ctx, previousCharacterId, previousRunId, nextRunId);
    if (session.gate() != null) {
      session.gate().open("CrossStageTransfer(0x16B4)");
    }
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
