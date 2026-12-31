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
import java.util.Arrays;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageInfoDao;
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
import org.jfzr.world.stage.StagePortals;
import static org.jfzr.handler.GameHandler.log;

public final class StageSectorRouter {
  public static final double PORTAL_REACH_TOLERANCE = 2.5;
  private static final String PORTAL_REACH_TOLERANCE_PROP = "jfzr.stage.portalReachTolerance";
  private static final String REQUIRE_WARP_PRESENCE_PROP = "jfzr.stage.requireWarpPresence";
  private static final int F_STEP_IN_WARP_GATE = 25479;
  private static final int MAX_WARP_GATE_CHARS = 256;

  public record WarpGateState(
      long characterId,
      String stageId,
      String sectorId,
      String gateId,
      boolean stepIn,
      String locationEffect,
      long updatedAtMillis) {}

  private record StepInEvent(String playerId, boolean stepIn, String warpGateId) {}

  private record PortalContext(String stageId, String sectorId) {}

  public static WarpGateState activeWarpGateState(long characterId, String stageId, String sectorId) {
    return StageWarpPresence.active(characterId, stageId, sectorId);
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
    if (payload == null || payload.length < 4) {
      return "";
    }
    for (int offset = 0; offset + 2 <= payload.length; offset++) {
      int units = (payload[offset] & 255) | ((payload[offset + 1] & 255) << 8);
      if (units <= 1) {
        continue;
      }
      int start = offset + 2;
      if (units <= payload.length - start) {
        String ascii = new String(payload, start, units, StandardCharsets.US_ASCII);
        if (hasGatePrefix(ascii)) {
          return ascii.replace("\u0000", "");
        }
      }
      if (units * 2 <= payload.length - start) {
        String wide = new String(payload, start, (units - 1) * 2, StandardCharsets.UTF_16LE);
        if (hasGatePrefix(wide)) {
          return wide;
        }
      }
    }
    return "";
  }

  private static boolean hasGatePrefix(String name) {
    return name.startsWith("StageStartWarpGate") || name.startsWith("Warp");
  }

  static void onStepInWarpGate(GameHandler game, Session clientSession, Packet packet) {
    byte[] currentBody = packet.body() == null ? new byte[0] : packet.body();
    StepInEvent event = parseStepInWarpGate(currentBody);
    String gateId = event.warpGateId();
    if (GameHandler.WARP_UPLINK_LOG) {
      log.info(
          "[Game] StepInWarpGate(0x75AA) gate='{}' stepIn={} len={} body={}",
          gateId, event.stepIn(), currentBody.length,
          Hex.toHex(currentBody, 0, Math.min(currentBody.length, 48)));
    }
    if (gateId.isBlank() || clientSession.characterId() <= 0) {
      return;
    }
    CharacterDao.Character character = CombatActionRouter.charOf(game, clientSession);
    if (character == null || character.name() == null || character.name().isBlank()) {
      return;
    }
    String stageId = clientSession.currentStage();
    String sectorId = clientSession.combatSector();
    if (stageId == null || stageId.isBlank() || sectorId == null || sectorId.isBlank()) {
      return;
    }
    if (!isValidWarpGate(game, clientSession, stageId, sectorId, gateId)) {
      log.debug(
          "[Game] Rejected invalid warp gate 0x75AA char={} stage={} sector={} gate={}",
          clientSession.characterId(), stageId, sectorId, gateId);
      return;
    }
    if (event.stepIn()
        && !withinPortalReach(game, clientSession, stageId, sectorId, gateId, "0x75AA")) {
      return;
    }
    long charId = clientSession.characterId();
    String effect = resolveLocationEffect(game, stageId, sectorId, gateId);
    WarpGateState state = new WarpGateState(
        charId, stageId, sectorId, gateId, event.stepIn(), effect, System.currentTimeMillis());
    if (!StageWarpPresence.store(game.ctx.database(), clientSession, state)) {
      return;
    }
    byte[] reply = new PacketWriter()
        .bytes(RoleListBuilder.wstr(character.name()))
        .u8(event.stepIn() ? 1 : 0)
        .bytes(RoleListBuilder.wstr(gateId))
        .toByteArray();
    game.ctx.sendPacket(clientSession, new Packet(F_STEP_IN_WARP_GATE, reply));
  }

  private static PortalContext resolvePortalContext(
      Session clientSession, String stageId, String sectorId) {
    var room = clientSession.stageRoom().combat();
    if (room.hasTower()) {
      var source = room.tower().source();
      return new PortalContext(source.stage(), source.sector());
    }
    return new PortalContext(stageId, sectorId);
  }

  private static double portalReachTolerance() {
    String raw = System.getProperty(PORTAL_REACH_TOLERANCE_PROP);
    if (raw == null || raw.isBlank()) {
      return PORTAL_REACH_TOLERANCE;
    }
    try {
      double parsed = Double.parseDouble(raw.trim());
      if (Double.isFinite(parsed) && parsed >= 0.0) {
        return parsed;
      }
    } catch (NumberFormatException ex) {
      log.warn("[Game] Invalid {}='{}': {}", PORTAL_REACH_TOLERANCE_PROP, raw, ex.getMessage());
    }
    return PORTAL_REACH_TOLERANCE;
  }

  private static boolean withinPortalReach(
      GameHandler game, Session session, String stageId, String sectorId, String gateId, String op) {
    PortalContext ctx = resolvePortalContext(session, stageId, sectorId);
    if (ctx.stageId() == null || ctx.stageId().isBlank()
        || ctx.sectorId() == null || ctx.sectorId().isBlank()) {
      return false;
    }
    var stageGraph = game.ctx.stageInfos().catalog().stage(ctx.stageId());
    if (!StagePortals.hasGatePosition(stageGraph, ctx.sectorId(), gateId)) {
      log.debug("[Game] Portal {} fallback (no StageGraph position): char={} {}/{}/{}",
          op, session.characterId(), ctx.stageId(), ctx.sectorId(), gateId);
      return true;
    }
    float[] pos = session.scenePosition();
    double tolerance = portalReachTolerance();
    if (pos == null || pos.length < 3
        || !StagePortals.withinGateReach(stageGraph, ctx.sectorId(), gateId, pos[0], pos[2], tolerance)) {
      log.debug("[Game] Rejected {} out-of-reach char={} {}/{}/{} pos={} tol={}",
          op, session.characterId(), ctx.stageId(), ctx.sectorId(), gateId,
          Arrays.toString(pos), tolerance);
      return false;
    }
    return true;
  }

  private static boolean passesWarpPresenceGuard(
      Session session, String stageId, String sectorId, String gateId, boolean crossStage) {
    if (!Boolean.getBoolean(REQUIRE_WARP_PRESENCE_PROP) || session.villageEntry() || crossStage) {
      return true;
    }
    WarpGateState active = activeWarpGateState(session.characterId(), stageId, sectorId);
    if (active != null && active.stepIn() && gateId.equals(active.gateId())) {
      return true;
    }
    log.debug("[Game] Rejected 0xD753 without active warp presence: char={} {}/{}/{}",
        session.characterId(), stageId, sectorId, gateId);
    return false;
  }

  private static boolean isValidWarpGate(
      GameHandler game, Session clientSession, String stageId, String sectorId, String gateId) {
    PortalContext ctx = resolvePortalContext(clientSession, stageId, sectorId);
    if (ctx.stageId() == null || ctx.stageId().isBlank()
        || ctx.sectorId() == null || ctx.sectorId().isBlank()) {
      return false;
    }
    var stageGraph = game.ctx.stageInfos().catalog().stage(ctx.stageId());
    if (StagePortals.hasGate(stageGraph, ctx.sectorId(), gateId)) {
      return true;
    }
    return hasStaticWarpGate(game, ctx.stageId(), ctx.sectorId(), gateId);
  }

  private static boolean hasStaticWarpGate(
      GameHandler game, String stageId, String sectorId, String gateId) {
    String sectorSql =
        "SELECT 1 FROM WarpGate g"
            + " JOIN Sector s ON g._parent_table='Sector' AND g._parent_row_id=CAST(s.row_id AS TEXT)"
            + " JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)"
            + " WHERE t.Id=? AND s.Id=? AND g.Id=? LIMIT 1";
    String linkSql =
        "SELECT 1 FROM WarpGate"
            + " WHERE _parent_table='WarpGateLinkInfo' AND StageId=? AND SectorId=? AND WarpGateId=? LIMIT 1";
    try (Connection conn = game.ctx.database().open()) {
      if (!tableExists(conn, "WarpGate")) {
        return false;
      }
      if (tableExists(conn, "Sector") && tableExists(conn, "StageInfo")
          && queryGateExists(conn, sectorSql, stageId, sectorId, gateId)) {
        return true;
      }
      return queryGateExists(conn, linkSql, stageId, sectorId, gateId);
    } catch (SQLException ex) {
      log.warn("[Game] validate warp gate failed {}/{}/{}: {}", stageId, sectorId, gateId, ex.getMessage());
      return false;
    }
  }

  private static boolean queryGateExists(
      Connection conn, String sql, String stageId, String sectorId, String gateId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageId);
      ps.setString(2, sectorId);
      ps.setString(3, gateId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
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
    if (chars < 0 || chars > MAX_WARP_GATE_CHARS || chars * 2 > reader.remaining()) {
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
    if (chars <= 0 || chars > MAX_WARP_GATE_CHARS || offset + 2 + chars * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, chars * 2, StandardCharsets.UTF_16LE).replace("\u0000", "");
  }

  private static String resolveLocationEffect(
      GameHandler game, String stageId, String sectorId, String gateId) {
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

  static void onChangeSector(GameHandler game, Session session, Packet packet) {
    if (!GameHandler.SECTOR_SWITCH_ENABLED) {
      return;
    }
    String stage = session.currentStage();
    String sector = session.combatSector();
    String gate = StagePortals.requestedGate(packet);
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
          gate, stage, sector, reason, room.sectorAliveCount(), room.pendingAliveCount(),
          room.sectorEntryGeneration());
      return;
    }
    var previous = session.stageRoom().transfers().previous(session, gate);
    var destination = game.ctx.stageInfos().destination(stage, sector, gate, previous);
    if (destination == null) {
      destination = CrossStageTransfer.findCrossStageWarpGate(game, stage, sector, gate);
    }
    if (destination == null) {
      log.warn("[Game] No portal link: {}/{}/{}", stage, sector, gate);
      return;
    }
    if (!withinPortalReach(game, session, stage, sector, gate, "0xD753")) {
      return;
    }
    boolean crossStage = !stage.equals(destination.stageId());
    if (!passesWarpPresenceGuard(session, stage, sector, gate, crossStage)) {
      return;
    }
    if (crossStage) {
      CrossStageTransfer.useCrossStageLink(game, session, stage, sector, gate, destination);
      return;
    }
    useSectorLink(game, session, stage, sector, gate, destination);
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String query = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(query)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void advanceTower(GameHandler game, Session clientSession,
      org.jfzr.protocol.StageCombatState room, org.jfzr.combat.ChaosTower tower, String gateName) {
    if (!room.towerMayAdvance()) {
      return;
    }
    String stageId = clientSession.currentStage();
    String sectorId = clientSession.combatSector();
    if (!withinPortalReach(game, clientSession, stageId, sectorId, gateName, "0xD753/tower")
        || !passesWarpPresenceGuard(clientSession, stageId, sectorId, gateName, false)) {
      return;
    }
    if (!tower.advance(gateName)) {
      return;
    }

    StageLifecycleRouter.cancelActiveTradeOnSceneChange(game, clientSession, "tower-advance");
    StageWarpPresence.clearCharacter(game.ctx.database(), clientSession);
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

    StageLifecycleRouter.cancelActiveTradeOnSceneChange(game, clientSession, "change-sector");
    StageWarpPresence.clearCharacter(game.ctx.database(), clientSession);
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
    if (!wasCleared && !clientSession.villageEntry()) {
      game.questSync.dispatchSectorCinematic(clientSession, false);
    }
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
