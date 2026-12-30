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
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import static org.jfzr.handler.GameHandler.log;

final class CrossStageTransfer {
  private CrossStageTransfer() {}

  private record CrossStageTarget(String stageType, float[] spawn) {}

  private record Transition(long characterId, String fromStage, String fromSector, String fromGate,
      String toStage, String toSector, String toGate, String type, long at) {}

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
      if (!StageSectorRouter.tableExists(conn, "WarpGate")
          || !StageSectorRouter.tableExists(conn, "WarpGateLinkInfo")) {
        return null;
      }
      return uniqueCrossStageLink(conn, sql, stage, sector, gate);
    } catch (SQLException ex) {
      log.warn("[Game] cross-stage portal query failed {}/{}/{}: {}",
          stage, sector, gate, ex.getMessage());
      return null;
    }
  }

  private static StageInfoDao.Destination uniqueCrossStageLink(
      Connection connection, String sql, String stage, String sector, String gate)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, stage);
      ps.setString(2, sector);
      ps.setString(3, gate);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        var destination = new StageInfoDao.Destination(rs.getString(1), rs.getString(2), rs.getString(3));
        if (rs.next()) {
          log.warn("[Game] Ambiguous cross-stage portal link: {}/{}/{}", stage, sector, gate);
          return null;
        }
        return destination;
      }
    }
  }

  static void useCrossStageLink(
      GameHandler game, Session session, String fromStage, String fromSector,
      String fromGate, StageInfoDao.Destination destination) {
    CrossStageTarget target = resolveCrossStageTarget(game, destination);
    if (target == null) {
      log.warn("[Game] Invalid cross-stage target: {}/{}/{}",
          destination.stageId(), destination.sectorId(), destination.gateId());
      return;
    }
    boolean toVillage = "VILLAGE".equalsIgnoreCase(target.stageType());
    String difficulty = game.ctx.stageLicenses().difficulty(session.dungeonDifficulty());
    if (difficulty == null || difficulty.isBlank()) {
      difficulty = "NORMAL";
    }
    if (!toVillage && session.characterId() > 0
        && !game.ctx.stageLicenses().allowed(session.characterId(), destination.stageId(), difficulty)) {
      log.warn("[Game] Cross-stage warp denied (no license): char={} target={} diff={}",
          session.characterId(), destination.stageId(), difficulty);
      return;
    }
    if (!persistCrossStageTransition(game, session, fromStage, fromSector, fromGate,
        destination, toVillage, difficulty)) {
      return;
    }
    applyCrossStageSessionState(game, session, destination, target, toVillage);
    emitCrossStagePackets(game, session, destination, target, toVillage);
  }

  private static CrossStageTarget resolveCrossStageTarget(GameHandler game, StageInfoDao.Destination dest) {
    if (dest.stageId() == null || dest.stageId().isBlank()
        || dest.sectorId() == null || dest.sectorId().isBlank()) {
      return null;
    }
    String stageType = null;
    String sql =
        "SELECT t.StageType FROM StageInfo t"
            + " JOIN Sector s ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)"
            + " WHERE t.Id=? AND s.Id=? ORDER BY t.row_id LIMIT 1";
    try (Connection conn = game.ctx.database().open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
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
      String fromGate, StageInfoDao.Destination dest, boolean toVillage, String difficulty) {
    long charId = session.characterId();
    if (charId <= 0L) {
      return true;
    }
    var transition = new Transition(charId, fromStage, fromSector, fromGate, dest.stageId(),
        dest.sectorId(), dest.gateId() == null ? "" : dest.gateId(),
        toVillage ? "VILLAGE" : "STAGE", System.currentTimeMillis());
    try (Connection connection = game.ctx.database().open(); var txn = new WriteTxn(connection)) {
      storeTransition(connection, transition);
      if (toVillage) {
        game.ctx.progress().recordVillageEnter(connection, charId, dest.stageId());
      } else {
        StageLicenseDao.ReturnPoint returnPoint =
            session.villageEntry() ? VillageReturnSync.departure(session) : null;
        String originVillage = session.villageEntry() ? fromStage : null;
        game.ctx.stageLicenses().recordEntry(
            connection, charId, dest.stageId(), difficulty, originVillage, returnPoint);
      }
      requireTransition(connection, transition);
      txn.commit();
      return true;
    } catch (SQLException | RuntimeException ex) {
      log.warn("[Game] persist cross-stage warp failed char={} -> {}: {}",
          charId, dest.stageId(), ex.getMessage());
      return false;
    }
  }

  private static void storeTransition(Connection connection, Transition transition) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute("""
          CREATE TABLE IF NOT EXISTS character_warp_transition(
            character_id INTEGER PRIMARY KEY, from_stage TEXT NOT NULL, from_sector TEXT NOT NULL,
            from_gate TEXT NOT NULL, to_stage TEXT NOT NULL, to_sector TEXT NOT NULL,
            to_gate TEXT NOT NULL, transition_type TEXT NOT NULL, transitioned_at INTEGER NOT NULL)
          """);
    }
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
    session.stageRoom().transfers().cancel();
    session.clearedSectors().clear();
    session.clearWaveAckCounts();
    session.pendingSectorTail(null);
    session.pendingReopenGate(null);
    session.monsterDeathOpenedDoor(false);
    session.changeSectorLoadEndSent(false);
    session.identityFrameSent(false);
    session.currentStage(dest.stageId());
    session.villageEntry(toVillage);
    session.stageRoom().combat().setCurrentSector(session, dest.sectorId());
    session.combatBossSector(!toVillage && game.ctx.stageInfos().bossSector(dest.stageId(), dest.sectorId()));
    float[] s = target.spawn();
    session.scenePosition(new float[] {s[0], s[1], s[2]});
    session.sceneDirection(new float[] {s[3], 0.0F, s[4]});
    if (toVillage) {
      session.dungeonRunId(null);
      session.dungeonRunStartedAtMillis(0L);
      session.villageASent(false);
      session.villageCSent(false);
      session.pendingLoadEndBody(null);
    } else {
      session.dungeonRunId(UUID.randomUUID().toString());
      session.dungeonRunStartedAtMillis(System.currentTimeMillis());
      session.sectorResetStage(dest.stageId());
      session.loadRound(0);
      session.tutorialASent(false);
      session.round1TailSent(false);
      session.postEnterSent(false);
      session.pendingLoadEndBody(
          CombatHandler.buildChangeSectorLoadEnd(
              session.playerSerial(), s[0], s[1], s[2], s[3], 0.0F, s[4]));
    }
    session.pendingSectorName(dest.sectorId());
  }

  private static void emitCrossStagePackets(
      GameHandler game, Session session, StageInfoDao.Destination dest,
      CrossStageTarget target, boolean toVillage) {
    StageBusinessFrames frames = new StageBusinessFrames(game.ctx);
    if (toVillage) {
      game.ctx.sendPacket(session,
          frames.joinVillage(session, dest.stageId(), dest.sectorId(), false, false, false));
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
