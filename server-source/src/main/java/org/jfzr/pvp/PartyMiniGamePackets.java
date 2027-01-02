// 【模块职责】把现有七类消息送到各自业务入口，再按旧协议广播。
// 【入口】PartyMiniGameService；以下方法供同包对应业务共享。
// 【不变量】保持应答、钱包和房间推送的原有先后。
// 【复核】实跑双人走棋、超时和重开 SQLite 的计分与钱包核对。
package org.jfzr.pvp;

import org.jfzr.pvp.PartyMiniGameService.ActionResult;
import org.jfzr.pvp.PartyMiniGameService.EndStageResult;
import org.jfzr.pvp.PartyMiniGameService.PlayerFinalRow;
import org.jfzr.pvp.PartyMiniGameService.StartMatchResult;
import static org.jfzr.pvp.PartyMiniGameService.MAX_MODE_TYPE;
import static org.jfzr.pvp.PartyMiniGameService.MIN_MODE_TYPE;
import static org.jfzr.pvp.PartyMiniGameService.OP_ACTION;
import static org.jfzr.pvp.PartyMiniGameService.OP_AUTO_MATCHING;
import static org.jfzr.pvp.PartyMiniGameService.OP_END_EVENT_STAGE;
import static org.jfzr.pvp.PartyMiniGameService.OP_GOAL_EVENT_STAGE;
import static org.jfzr.pvp.PartyMiniGameService.OP_READY;
import static org.jfzr.pvp.PartyMiniGameService.OP_SELECT_MODE;
import static org.jfzr.pvp.PartyMiniGameService.OP_START;
import static org.jfzr.pvp.PartyMiniGameService.RANK_ENTRY_TYPE16;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;

final class PartyMiniGamePackets {
  private PartyMiniGamePackets() {}

  private static boolean hasPositiveRewardForActor(EndStageResult result, int actorId) {
    if (result == null || result.rankings() == null || actorId <= 0) {
      return false;
    }
    for (PlayerFinalRow row : result.rankings()) {
      if (row.characterId() == actorId && row.rewardGold() > 0L) {
        return true;
      }
    }
    return false;
  }

  private record DispatchOutcome(
      long matchId, int s2cOpcode, ActionResult actionResult, EndStageResult endResult,
      boolean pointsChanged) {}

  static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    long now = PartyMiniGameService.nowMillis();
    String name = session != null && session.account() != null ? session.account() : "";
    int serial = PartyMiniGameBroadcaster.resolveSerialFromSession(session, characterId);
    overrides.put("ActorSerial", serial);
    try {
      DispatchOutcome outcome =
          dispatchPacket(dao, characterId, session, name, serial, op, packet.body(), now, overrides);
      overrides.put("Result", 0);
      publishAfterDispatch(dao, outcome, characterId, serial, session, overrides);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      if (op == OP_GOAL_EVENT_STAGE || op == OP_END_EVENT_STAGE) {
        overrides.put("zenith.suppressUnresolvedReply", true);
      }
    }
  }

  private static DispatchOutcome dispatchPacket(
      P12WaveStateDao dao, int characterId, Session session, String name, int serial, int op,
      byte[] body, long now, Map<String, Object> overrides) {
    if (op == OP_AUTO_MATCHING) {
      int modeType = decodeModeType(body, "AutoMatching");
      long matchedId = PartyMiniGameLobby.autoMatch(dao, characterId, name, modeType);
      if (matchedId <= 0L) {
        throw new BusinessRejectionException("Auto match failed: " + characterId);
      }
      PartyMiniGameService.registerPlayerSerial(matchedId, characterId, session);
      return new DispatchOutcome(matchedId, 0, null, null, false);
    }
    if (op == OP_END_EVENT_STAGE) {
      validateEndEventStageBody(body);
      EndStageResult endResult = PartyMiniGameBoard.endActiveEventStage(dao, characterId, now);
      PartyMiniGameService.registerPlayerSerial(endResult.matchId(), characterId, session);
      overrides.put("Rank", encodeRankPayload(endResult.matchId(), endResult.rankings()));
      overrides.put("IsFinalSector", true);
      if (endResult.newlySettled() && hasPositiveRewardForActor(endResult, characterId)) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
      List<P12StockSaveBridge.InventorySlotSync> actorSlots = endResult.syncedSlotsFor(characterId);
      if (endResult.newlySettled() && !actorSlots.isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, actorSlots);
      }
      return new DispatchOutcome(
          endResult.matchId(), PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, null, endResult, false);
    }
    long matchId = PartyMiniGameLobby.findActiveMatchId(dao, characterId);
    if (matchId <= 0L) {
      throw new BusinessRejectionException("No active minigame match: " + characterId);
    }
    PartyMiniGameService.registerPlayerSerial(matchId, characterId, session);
    return dispatchActiveMatchPacket(dao, matchId, characterId, serial, op, body, now, overrides);
  }

  private static DispatchOutcome dispatchActiveMatchPacket(
      P12WaveStateDao dao, long matchId, int characterId, int serial, int op,
      byte[] body, long now, Map<String, Object> overrides) {
    if (op == OP_START) {
      validateStartBody(body);
      StartMatchResult started = PartyMiniGameService.startMatchDetailed(dao, matchId, characterId, now);
      if (!started.started()) {
        throw new BusinessRejectionException("Start minigame rejected: " + matchId);
      }
      overrides.put("FirstPlayerIndex", (long) started.firstPlayerIndex());
      overrides.put("MarbleBoardIndex", (long) started.boardIndex());
      overrides.put("ActorSerial", PartyMiniGameService.resolvePlayerSerial(matchId, started.firstActorId()));
      return new DispatchOutcome(matchId, PartyMiniGameBroadcaster.S2C_START, null, null, false);
    }
    if (op == OP_READY) {
      boolean isReady = decodeReadyFlag(body);
      if (!PartyMiniGameLobby.setReady(dao, matchId, characterId, isReady)) {
        throw new BusinessRejectionException("Ready rejected: " + matchId);
      }
      overrides.put("IsReady", isReady);
      return new DispatchOutcome(matchId, PartyMiniGameBroadcaster.S2C_READY, null, null, false);
    }
    if (op == OP_SELECT_MODE) {
      int modeType = decodeModeType(body, "SelectMode");
      if (!PartyMiniGameLobby.selectMode(dao, matchId, characterId, modeType)) {
        throw new BusinessRejectionException("Select mode rejected: " + matchId);
      }
      List<Integer> memberIds = loadOrderedMatchPlayers(dao, matchId);
      overrides.put("Type", modeType);
      overrides.put("PlayerSerialList", encodePlayerSerialList(matchId, memberIds));
      return new DispatchOutcome(
          matchId, PartyMiniGameBroadcaster.S2C_SELECT_MODE, null, null, false);
    }
    if (op == OP_ACTION) {
      validateActionBody(body);
      ActionResult res = PartyMiniGameService.performAction(dao, matchId, characterId, 0, now);
      overrides.put("TotalTurnCount", (long) res.turnNumber());
      overrides.put("DiceNumber", (long) res.diceRoll());
      overrides.put("NewPosition", (long) res.newPos());
      overrides.put("TimeOverCount", (long) res.timeOverCount());
      overrides.put("NextActorSerial", PartyMiniGameService.resolvePlayerSerial(matchId, res.nextActorId()));
      if (!res.syncedSlots().isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, res.syncedSlots());
      }
      if (res.tileReward() != null) {
        PartyMiniGameService.notifyTileReward(matchId, characterId, serial, res.tileReward());
      }
      return new DispatchOutcome(
          matchId, PartyMiniGameBroadcaster.S2C_ACTION, res, null, res.deltaScore() > 0);
    }
    if (op == OP_GOAL_EVENT_STAGE) {
      validateGoalEventStageBody(body);
      long lapMs = PartyMiniGameService.goalEventStage(dao, matchId, characterId, now);
      overrides.put("PlayerSerial", PartyMiniGameService.resolvePlayerSerial(matchId, characterId));
      overrides.put("LapTime", lapMs / 1000.0f);
      return new DispatchOutcome(matchId, PartyMiniGameBroadcaster.S2C_GOAL_EVENT_STAGE, null, null, true);
    }
    return new DispatchOutcome(matchId, 0, null, null, false);
  }

  private static void enqueueActorPush(Map<String, Object> overrides, Packet packet) {
    if (overrides == null || packet == null) {
      return;
    }
    Object existing = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
    List<Packet> queue;
    if (existing instanceof ArrayList<?> list) {
      @SuppressWarnings("unchecked")
      List<Packet> mutable = (List<Packet>) list;
      queue = mutable;
    } else if (existing instanceof List<?> list) {
      queue = new ArrayList<>(list.size() + 1);
      for (Object item : list) {
        if (item instanceof Packet existingPacket) {
          queue.add(existingPacket);
        }
      }
      overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, queue);
    } else {
      queue = new ArrayList<>(2);
      overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, queue);
    }
    queue.add(packet);
  }

  private static void publishAfterDispatch(
      P12WaveStateDao dao, DispatchOutcome outcome, int characterId, int serial, Session session,
      Map<String, Object> overrides) {
    if (outcome == null || outcome.matchId() <= 0L) {
      return;
    }
    if (outcome.endResult() != null) {
      publishEndStage(outcome.matchId(), characterId, session, outcome.endResult(), overrides);
      return;
    }
    PartyMiniGameBroadcaster.register(outcome.matchId(), characterId, session);
    if (outcome.s2cOpcode() > 0) {
      PartyMiniGameBroadcaster.broadcastReplyToOthers(
          outcome.matchId(), characterId, outcome.s2cOpcode(), overrides);
    }
    if (outcome.actionResult() != null) {
      publishTileRewardIfEarned(
          outcome.matchId(), characterId, serial, outcome.actionResult(), overrides);
    }
    if (outcome.pointsChanged()) {
      publishChangedEventPoints(dao, outcome.matchId(), characterId, overrides);
    }
  }

  private static void publishEndStage(
      long matchId, int actorId, Session session, EndStageResult endResult,
      Map<String, Object> overrides) {
    if (!endResult.newlySettled()) {
      PartyMiniGameBroadcaster.broadcastReplyToOthers(
          matchId, actorId, PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, overrides);
      return;
    }
    PartyMiniGameBroadcaster.register(matchId, actorId, session);
    Map<Integer, Session> members = PartyMiniGameBroadcaster.clearRoom(matchId);
    PartyMiniGameService.unregisterPlayerSerial(matchId, actorId, true);
    Packet endPush = PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_NORMAL);
    enqueueActorPush(overrides, endPush);
    if (members.isEmpty()) {
      return;
    }
    Packet stageReply =
        P12BinaryWireCodec.encodeS2c(PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, overrides);
    PartyMiniGameBroadcaster.deliverToMap(members, actorId, stageReply);
    PartyMiniGameBroadcaster.deliverToMap(members, actorId, endPush);
  }

  private static void publishTileRewardIfEarned(
      long matchId, int actorId, int serial, ActionResult action, Map<String, Object> overrides) {
    if (action.deltaScore() <= 0 || action.newPos() % 3 != 0) {
      return;
    }
    long count = action.newPos() % 6 == 0 ? 45L : 20L;
    Packet rewardPush =
        PartyMiniGameBroadcaster.encodeTileReward(serial, "Gold", count, action.newPos());
    PartyMiniGameBroadcaster.broadcastToOthers(matchId, actorId, rewardPush);
    enqueueActorPush(overrides, rewardPush);
  }

  private static void publishChangedEventPoints(
      P12WaveStateDao dao, long matchId, int actorId, Map<String, Object> overrides) {
    if (!PartyMiniGameBroadcaster.hasRoom(matchId)) {
      return;
    }
    Map<Integer, Integer> scores = loadMatchScores(dao, matchId);
    if (scores.isEmpty()) {
      return;
    }
    Packet pointPush = PartyMiniGameBroadcaster.encodeChangedEventPoint(matchId, scores);
    PartyMiniGameBroadcaster.broadcastToOthers(matchId, actorId, pointPush);
    enqueueActorPush(overrides, pointPush);
  }

  private static Map<Integer, Integer> loadMatchScores(P12WaveStateDao dao, long matchId) {
    return dao.runAtomic(false, conn -> {
      Map<Integer, Integer> scores = new LinkedHashMap<>();
      String sql = "SELECT character_id, score FROM minigame_player WHERE match_id=? ORDER BY character_id ASC";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, matchId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            scores.put(rs.getInt(1), rs.getInt(2));
          }
        }
      }
      return scores;
    });
  }

  private static int decodeModeType(byte[] body, String opName) {
    if (body == null || body.length == 0) {
      return MIN_MODE_TYPE;
    }
    if (body.length != 4) {
      throw new BusinessRejectionException(opName + " invalid payload length: " + body.length);
    }
    int modeType = (int) new PacketReader(body).u32();
    if (modeType < MIN_MODE_TYPE || modeType > MAX_MODE_TYPE) {
      throw new BusinessRejectionException(opName + " modeType out of range: " + modeType);
    }
    return modeType;
  }

  private static boolean decodeReadyFlag(byte[] body) {
    if (body == null || body.length == 0) {
      return true;
    }
    if (body.length != 1) {
      throw new BusinessRejectionException("Ready invalid payload length: " + body.length);
    }
    int raw = new PacketReader(body).u8();
    if (raw > 1) {
      throw new BusinessRejectionException("Ready invalid bool byte: " + raw);
    }
    return raw == 1;
  }

  private static void validateActionBody(byte[] body) {
    if (body == null || body.length == 0) {
      return;
    }
    if (body.length != 4) {
      throw new BusinessRejectionException("Action invalid payload length: " + body.length);
    }
    int actionParam = (int) new PacketReader(body).u32();
    if (actionParam < 0) {
      throw new BusinessRejectionException("Action invalid parameter: " + actionParam);
    }
  }

  private static void validateStartBody(byte[] body) {
    if (body == null || body.length == 0) {
      return;
    }
    if (body.length != 4) {
      throw new BusinessRejectionException("Start invalid payload length: " + body.length);
    }
    int startParam = (int) new PacketReader(body).u32();
    if (startParam < 0) {
      throw new BusinessRejectionException("Start invalid parameter: " + startParam);
    }
  }

  private static void validateGoalEventStageBody(byte[] body) {
    if (body == null || body.length == 0) {
      return;
    }
    if (body.length != 4) {
      throw new BusinessRejectionException("GoalEventStage invalid payload length: " + body.length);
    }
    float reportedLap = Float.intBitsToFloat((int) new PacketReader(body).u32());
    if (!Float.isFinite(reportedLap) || reportedLap < 0.0f) {
      throw new BusinessRejectionException("GoalEventStage invalid lap payload");
    }
  }

  private static void validateEndEventStageBody(byte[] body) {
    if (body == null || body.length == 0) {
      return;
    }
    if (body.length != 1) {
      throw new BusinessRejectionException("EndEventStage invalid payload length: " + body.length);
    }
    int raw = new PacketReader(body).u8();
    if (raw > 1) {
      throw new BusinessRejectionException("EndEventStage invalid bool byte: " + raw);
    }
  }

  private static List<Integer> loadOrderedMatchPlayers(P12WaveStateDao dao, long matchId) {
    return dao.runAtomic(false, conn -> {
      PartyMiniGameSchema.ensure(conn);
      return PartyMiniGameRoster.loadRemainingPlayerIds(conn, matchId);
    });
  }

  private static ContainerPayload encodePlayerSerialList(long matchId, List<Integer> characterIds) {
    if (characterIds == null || characterIds.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(characterIds.size());
    for (int charId : characterIds) {
      items.add(new PacketWriter().u32(PartyMiniGameService.resolvePlayerSerial(matchId, charId)).toByteArray());
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  static ContainerPayload encodeRankPayload(long matchId, List<PlayerFinalRow> rankings) {
    if (rankings == null || rankings.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rankings.size());
    for (PlayerFinalRow row : rankings) {
      String playerName = row.playerName() == null ? "" : row.playerName();
      byte[] encoded = new PacketWriter()
          .u32(row.rank())
          .u32(PartyMiniGameService.resolvePlayerSerial(matchId, row.characterId()))
          .bytes(RoleListBuilder.wstr(playerName))
          .u32(row.score())
          .u64(row.lapTimeMs())
          .u64(row.rewardGold())
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, RANK_ENTRY_TYPE16);
  }
}
