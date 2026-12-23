// 【模块职责】地图区域切换、传送门和连接收到确认。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】区块和房间按当前跑本绑定；过期回调不得推进别人。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.game.MonsterExperienceSync;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageLicenseSync;
import org.jfzr.game.StageSegmentSynthesizer;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import static org.jfzr.handler.GameHandler.log;

public final class StageSectorRouter {
  private static final int F_STEP_IN_WARP_GATE = 25479;
  private static final Map<String, WarpGateState> ACTIVE_GATE_STATES = new ConcurrentHashMap<>();

  public record WarpGateState(
      long characterId,
      String stageId,
      String sectorId,
      String gateId,
      boolean stepIn,
      String locationEffect,
      long updatedAtMillis) {}

  private record StepInEvent(String playerId, boolean stepIn, String warpGateId) {}

  private record CrossStageTarget(String stageType, float[] spawn) {}

  public static WarpGateState activeWarpGateState(long characterId, String stageId, String sectorId) {
    if (characterId <= 0L || stageId == null || sectorId == null) {
      return null;
    }
    return ACTIVE_GATE_STATES.get(gateStateKey(characterId, stageId, sectorId));
  }

  private static String gateStateKey(long characterId, String stageId, String sectorId) {
    return characterId + ":" + stageId + ":" + sectorId;
  }
  static void onEnterPopStageWarpGate(GameHandler game, Session clientSession, Packet packet) {
    CharacterDao.Character currentCharacter = CombatActionRouter.charOf(game, clientSession);
    String gateName = readGateName(packet.body());
    log.info(
        "[Game] ★EnterPopStageWarpGate(0x65D5) 踏入副本选择传送门 门名='{}' 角色={} len={} body={}",
        new Object[] {
          gateName,
          currentCharacter == null ? "?" : currentCharacter.name(),
          packet.bodyLength(),
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40))
        });
    if (currentCharacter != null) {
      if (!gateName.isBlank()) {
        VillageReturnSync.enterGate(clientSession);
        log.info(
            "[dungeon-return] stage-list gate={} pre-gate report={}",
            gateName,
            clientSession.gateReturnPoint());
      }

      StageLicenseSync.publish(game.ctx, clientSession);
    }
  }

  static String readGateName(byte[] payload) {
    if (payload != null && payload.length >= 4) {
      for (int index = 0; index + 2 <= payload.length; index++) {
        int number = payload[index] & 255 | (payload[index + 1] & 255) << 8;
        int currentNumber = index + 2 + number;
        if (number > 1 && currentNumber <= payload.length) {
          String text = new String(payload, index + 2, number, StandardCharsets.US_ASCII);
          if (text.startsWith("StageStartWarpGate") || text.startsWith("Warp")) {
            return text.replace("\u0000", "");
          }
        }

        int localNumber = index + 2 + number * 2;
        if (number > 1 && localNumber <= payload.length) {
          String currentText =
              new String(payload, index + 2, number * 2 - 2, StandardCharsets.UTF_16LE);
          if (currentText.startsWith("StageStartWarpGate") || currentText.startsWith("Warp")) {
            return currentText;
          }
        }
      }

      return "";
    } else {
      return "";
    }
  }

  static void onStepInWarpGate(GameHandler game, Session clientSession, Packet packet) {
    byte[] currentBody = packet.body() == null ? new byte[0] : packet.body();
    StepInEvent event = parseStepInWarpGate(currentBody);
    String gateId = event.warpGateId();
    if (GameHandler.WARP_UPLINK_LOG) {
      log.info(
          "[Game] StepInWarpGate(0x75AA) gate='{}' stepIn={} len={} body={}",
          gateId, event.stepIn(), currentBody.length, Hex.toHex(currentBody, 0, Math.min(currentBody.length, 48)));
    }
    if (gateId.isBlank() || clientSession.characterId() <= 0) {
      return;
    }
    String stageId = clientSession.currentStage() == null ? "" : clientSession.currentStage();
    String sectorId = clientSession.combatSector() == null ? "" : clientSession.combatSector();
    long charId = clientSession.characterId();
    String effect = resolveLocationEffect(game, stageId, sectorId, gateId);
    WarpGateState state = new WarpGateState(
        charId, stageId, sectorId, gateId, event.stepIn(), effect, System.currentTimeMillis());
    updateWarpGateState(game, state);
    CharacterDao.Character character = CombatActionRouter.charOf(game, clientSession);
    String playerId = event.playerId();
    if (playerId.isBlank() && character != null) {
      playerId = character.name();
    }
    if (!playerId.isBlank()) {
      byte[] reply = new PacketWriter()
          .bytes(RoleListBuilder.wstr(playerId))
          .u8(event.stepIn() ? 1 : 0)
          .bytes(RoleListBuilder.wstr(gateId))
          .toByteArray();
      game.ctx.sendPacket(clientSession, new Packet(F_STEP_IN_WARP_GATE, reply));
    }
  }

  private static StepInEvent parseStepInWarpGate(byte[] body) {
    if (body == null || body.length < 5) {
      return new StepInEvent("", true, "");
    }
    try {
      PacketReader reader = new PacketReader(body);
      String playerId = readPrefixedUtf16(reader);
      if (reader.remaining() >= 3) {
        boolean stepIn = reader.u8() != 0;
        String gateId = readPrefixedUtf16(reader);
        if (!gateId.isBlank() && reader.remaining() <= 3) {
          return new StepInEvent(playerId, stepIn, gateId);
        }
      }
    } catch (RuntimeException ex) {
      log.debug("[Game] 0x75AA strict parse fallback: {}", ex.getMessage());
    }
    return new StepInEvent("", true, readLegacyStepInGate(body));
  }

  private static String readPrefixedUtf16(PacketReader reader) {
    if (reader.remaining() < 2) {
      throw new IllegalArgumentException("Missing utf16 length");
    }
    int chars = reader.u16();
    if (chars < 0 || chars > 256 || chars * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid utf16 length");
    }
    byte[] raw = reader.bytes(chars * 2);
    return new String(raw, StandardCharsets.UTF_16LE).replace("\u0000", "");
  }

  private static String readLegacyStepInGate(byte[] body) {
    int offset = 15;
    if (body.length < offset + 2) {
      return "";
    }
    int chars = (body[offset] & 255) | ((body[offset + 1] & 255) << 8);
    if (chars <= 0 || offset + 2 + chars * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, chars * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
  }

  private static String resolveLocationEffect(GameHandler game, String stageId, String sectorId, String gateId) {
    if (stageId.isBlank() || sectorId.isBlank()) {
      return "WARP_GATE:" + gateId;
    }
    String sql =
        "SELECT e.Id FROM SectorSpecificEventInfo e"
            + " JOIN Sector s ON e._parent_table='Sector' AND e._parent_row_id=CAST(s.row_id AS TEXT)"
            + " JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)"
            + " WHERE t.Id=? AND s.Id=? ORDER BY e.row_id LIMIT 1";
    try (Connection conn = game.ctx.database().open()) {
      if (!tableExists(conn, "SectorSpecificEventInfo")) {
        return "WARP_GATE:" + gateId;
      }
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, stageId);
        ps.setString(2, sectorId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()) {
            return rs.getString(1);
          }
        }
      }
    } catch (SQLException ex) {
      log.warn("[Game] resolve location effect failed {}/{}: {}", stageId, sectorId, ex.getMessage());
    }
    return "WARP_GATE:" + gateId;
  }

  private static void updateWarpGateState(GameHandler game, WarpGateState state) {
    String key = gateStateKey(state.characterId(), state.stageId(), state.sectorId());
    if (state.stepIn()) {
      ACTIVE_GATE_STATES.put(key, state);
    } else {
      ACTIVE_GATE_STATES.remove(key);
    }
    try (Connection conn = game.ctx.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_location_effect_state("
              + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, sector_id TEXT NOT NULL,"
              + "gate_id TEXT NOT NULL, step_in INTEGER NOT NULL, location_effect TEXT NOT NULL,"
              + "updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, stage_id, sector_id, gate_id))");
      String sql =
          "INSERT INTO character_location_effect_state"
              + "(character_id,stage_id,sector_id,gate_id,step_in,location_effect,updated_at)"
              + " VALUES(?,?,?,?,?,?,?) ON CONFLICT(character_id,stage_id,sector_id,gate_id) DO UPDATE SET"
              + " step_in=excluded.step_in, location_effect=excluded.location_effect, updated_at=excluded.updated_at";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, state.characterId());
        ps.setString(2, state.stageId());
        ps.setString(3, state.sectorId());
        ps.setString(4, state.gateId());
        ps.setInt(5, state.stepIn() ? 1 : 0);
        ps.setString(6, state.locationEffect());
        ps.setLong(7, state.updatedAtMillis());
        ps.executeUpdate();
      }
    } catch (SQLException ex) {
      log.warn("[Game] persist 0x75AA state failed char={} gate={}: {}", state.characterId(), state.gateId(), ex.getMessage());
    }
  }

  static void onChangeSector(GameHandler game, Session session, Packet packet) {
    if (!GameHandler.SECTOR_SWITCH_ENABLED) {
      return;
    }
    String stage = session.currentStage();
    String sector = session.combatSector();
    String gate = org.jfzr.world.stage.StagePortals.requestedGate(packet);
    if (stage == null || sector == null || gate == null) {
      log.debug("[Game] Ignoring incomplete sector request: stage={}, sector={}, gate={}", stage, sector, gate);
      return;
    }
    var room = session.stageRoom().combat();
    var tower = room.hasTower() ? room.tower() : null;
    if (tower != null) {
      advanceTower(game, session, room, tower, gate);
      return;
    }
    var reason = session.stageRoom().waves().passage(session, room, stage, sector);
    if (reason != org.jfzr.world.stage.StageWaveRuntime.Passage.READY) {
      log.debug("[Game] Gate {} held at {}/{}: reason={}, alive={}, pending={}, entry={}",
          gate, stage, sector, reason, room.sectorAliveCount(), room.pendingAliveCount(), room.sectorEntryGeneration());
      return;
    }
    var previous = session.stageRoom().transfers().previous(session, gate);
    var destination = game.ctx.stageInfos().destination(stage, sector, gate, previous);
    if (destination == null) {
      destination = findCrossStageWarpGate(game, stage, sector, gate);
    }
    if (destination == null) {
      log.warn("[Game] No portal link: {}/{}/{}", stage, sector, gate);
      return;
    }
    if (!stage.equals(destination.stageId())) {
      useCrossStageLink(game, session, stage, sector, gate, destination);
      return;
    }
    useSectorLink(game, session, stage, sector, gate, destination);
  }

  private static StageInfoDao.Destination findCrossStageWarpGate(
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
      if (!tableExists(conn, "WarpGate") || !tableExists(conn, "WarpGateLinkInfo")) {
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

  private static void useCrossStageLink(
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
    if (!persistCrossStageTransition(game, session, fromStage, fromSector, fromGate, destination, toVillage, difficulty)) {
      return;
    }
    applyCrossStageSessionState(game, session, destination, target, toVillage);
    emitCrossStagePackets(game, session, destination, target, toVillage);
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
    try (Connection conn = game.ctx.database().open(); Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_warp_transition("
              + "character_id INTEGER PRIMARY KEY, from_stage TEXT NOT NULL, from_sector TEXT NOT NULL,"
              + "from_gate TEXT NOT NULL, to_stage TEXT NOT NULL, to_sector TEXT NOT NULL,"
              + "to_gate TEXT NOT NULL, transition_type TEXT NOT NULL, transitioned_at INTEGER NOT NULL)");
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
      if (toVillage) {
        game.ctx.progress().recordVillageEnter(charId, dest.stageId());
      } else {
        StageLicenseDao.ReturnPoint returnPoint = session.villageEntry() ? VillageReturnSync.departure(session) : null;
        String originVillage = session.villageEntry() ? fromStage : null;
        game.ctx.stageLicenses().recordEntry(charId, dest.stageId(), difficulty, originVillage, returnPoint);
      }
      return true;
    } catch (SQLException | RuntimeException ex) {
      log.warn("[Game] persist cross-stage warp failed char={} -> {}: {}", charId, dest.stageId(), ex.getMessage());
      return false;
    }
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

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void advanceTower(GameHandler game, Session clientSession,
      org.jfzr.protocol.StageCombatState room, org.jfzr.combat.ChaosTower tower, String gateName) {
    if (!room.towerMayAdvance() || !tower.advance(gateName)) {
      return;
    }

    room.enterSectorAfterGate(clientSession, tower.source().sector());
    clientSession.clearWaveAckCounts();
    clientSession.combatBossSector(tower.last());
    clientSession.monsterDeathOpenedDoor(false);
    clientSession.changeSectorLoadEndSent(false);
    clientSession.stageRoom().transfers().cancel();
    float[] pos = tower.center();
    clientSession.scenePosition(pos);
    clientSession.gate().open("Tower floor transition");
    game.ctx.sendPacket(clientSession, tower.geometry(clientSession));
    game.ctx.sendPacket(clientSession, new StageBusinessFrames(game.ctx).clock());
    clientSession.pendingSectorName(tower.source().sector());
    clientSession.pendingSectorTail(new int[] {1, 0, 1, 0, 1, -1});
    clientSession.pendingLoadEndBody(
        CombatHandler.buildChangeSectorLoadEnd(
            clientSession.playerSerial(), pos[0], pos[1], pos[2], 0, 0, 1));
  }

  static void useSectorLink(GameHandler game,
      Session clientSession,
      String currentStage,
      String combatSector,
      String gateName,
      StageInfoDao.Destination destination) {
    StageSegmentSynthesizer.TransferPlan transferPlan;
    try (Connection currentConnection = game.ctx.database().open()) {
      transferPlan =
          StageSegmentSynthesizer.sectorTransfer(
              currentConnection, game.ctx.stageInfos(), currentStage, destination.sectorId());
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read sector business content failed", sqlFailure);
    }

    if (transferPlan == null) {
      log.warn("[Game] Missing authored sector transfer plan for {}/{}", currentStage, destination.sectorId());
      return;
    }
    enterLinkedSector(game, clientSession, currentStage, combatSector, gateName, destination, transferPlan);
  }

  static void enterLinkedSector(GameHandler game,
      Session clientSession,
      String currentStage,
      String combatSector,
      String gateName,
      StageInfoDao.Destination destination,
      StageSegmentSynthesizer.TransferPlan transferPlan) {
    float[] spawn = game.ctx.stageInfos().spawn(destination);
    if (spawn == null || spawn.length < 5) {
      log.warn("[Game] Missing spawn geometry for {}/{}/{}", destination.stageId(), destination.sectorId(),
          destination.gateId());
      return;
    }
    boolean wasCleared =
        clientSession.clearedSectors().contains(currentStage + "/" + destination.sectorId());
    if (wasCleared) {
      clientSession.pendingReopenGate(destination.sectorId());
    }

    game.questSync.drainDeaths(clientSession);
    MonsterExperienceSync.drain(game.ctx, clientSession);
    clientSession.stageRoom().combat().enterSectorAfterGate(clientSession, destination.sectorId());
    clientSession.combatBossSector(transferPlan.boss());
    // A sector generation changes even when it has no initial spawn frames.
    clientSession.stageRoom().waves().bind(clientSession, game.ctx.stageInfos().catalog(), System.nanoTime());
    clientSession.baseNpcIds(game.ctx.stageInfos().baseNpcs(currentStage, destination.sectorId()));
    clientSession.clearWaveAckCounts();
    StagePresentationFrames.sendSectorFrames(game, clientSession, "pre");
    clientSession.changeSectorLoadEndSent(false);
    clientSession.gate().open("ChangeSector(0xD753)");
    if (GameHandler.EXTRA_SWITCH_FRAMES) {
      RoleIdentityFrames.sendIdentityFrameAt(game,
          clientSession, CombatActionRouter.charOf(game, clientSession), spawn[0], spawn[1], spawn[2]);
    }

    clientSession.scenePosition(new float[] {spawn[0], spawn[1], spawn[2]});
    clientSession.sceneDirection(new float[] {spawn[3], 0.0F, spawn[4]});
    RoleEquipmentFrames.sendSetEquipment(game, clientSession, CombatActionRouter.charOf(game, clientSession), "sector equipment");
    StageBusinessFrames stageBusinessFrames = new StageBusinessFrames(game.ctx);
    game.ctx.sendPacket(
        clientSession, stageBusinessFrames.changeSector(clientSession, destination));
    game.ctx.sendPacket(clientSession, stageBusinessFrames.clock());
    clientSession.pendingSectorName(destination.sectorId());
    clientSession.pendingSectorTail(transferPlan.pendingTail(wasCleared));
    clientSession.stageRoom().transfers().begin(clientSession, combatSector, gateName, destination);
    clientSession.pendingLoadEndBody(
        CombatHandler.buildChangeSectorLoadEnd(
            clientSession.playerSerial(), spawn[0], spawn[1], spawn[2], spawn[3], 0.0F, spawn[4]));
    logTransfer(currentStage, combatSector, gateName, destination, wasCleared);
  }

  static void logTransfer(
      String currentStage,
      String combatSector,
      String gateName,
      StageInfoDao.Destination destination,
      boolean wasCleared) {
    log.info(
        "[Game] business portal {}/{}/{} -> {}/{} cleared={}",
        new Object[] {
          currentStage, combatSector, gateName, currentStage, destination.sectorId(), wasCleared
        });
  }
}
