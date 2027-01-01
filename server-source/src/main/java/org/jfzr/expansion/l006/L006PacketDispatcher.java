// 【模块职责】独立分发 L006 的 5 条锦标赛决胜与自动对战频道 C2S 协议并生成权威 S2C 回包。
// 【上游入口与下游输出】次日由 P12WaveRouter/GameHandler 2 行接线挂载；只读调用既有 DAO 与 PvP 服务公开 API。
// 【线程模型与不变量】无共享可变实例状态；未知 opcode 或畸形包零副作用返回 false，冷库只读查询绝不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更分发逻辑后运行 L006ProtocolRouterTest 与 6 组存量回归。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006WireCodec.AutoBattleChannel;
import org.jfzr.expansion.l006.L006WireCodec.DecodeResult;
import org.jfzr.expansion.l006.L006WireCodec.SetPvpAwaitingRequest;
import org.jfzr.expansion.l006.L006WireCodec.TournamentCancelRequest;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Isolated zero-conflict dispatcher for L006 C2S opcodes (0x2F1A, 0x658E, 0x65F4, 0x6DB9, 0xF9C3).
 */
public final class L006PacketDispatcher {
  public static final String PREF_PVP_AWAITING = "l006.pvp.awaiting";
  private static final Logger log = LoggerFactory.getLogger(L006PacketDispatcher.class);
  private static final String DEFAULT_AUTO_CHANNEL_ID = "AUTO_CH_1";
  private static final int DEFAULT_CHANNEL_CAPACITY = 100;

  private L006PacketDispatcher() {}

  public static boolean supports(int opcode) {
    return L006Opcodes.supportsC2s(opcode);
  }

  public static boolean tryHandle(GameContext context, Session clientSession, Packet packet) {
    if (context == null || clientSession == null || packet == null) {
      return false;
    }
    if (!supports(packet.opcode())) {
      return false;
    }
    return dispatch(
        context.database(),
        clientSession,
        packet,
        reply -> context.sendPacket(clientSession, reply));
  }

  public static boolean dispatch(
      Database database, Session clientSession, Packet packet, Consumer<Packet> replySink) {
    if (database == null || clientSession == null || packet == null) {
      return false;
    }
    if (!supports(packet.opcode())) {
      return false;
    }
    return dispatch(new P12WaveStateDao(database), clientSession, packet, replySink);
  }

  public static boolean dispatch(
      P12WaveStateDao stateDao,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink) {
    if (stateDao == null || clientSession == null || packet == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (!supports(opcode)) {
      return false;
    }
    DecodeResult<?> decoded = L006WireCodec.decodeC2sPayload(opcode, packet.body());
    if (!decoded.valid()) {
      log.debug("[l006] rejected malformed opcode={} reason={}", packet.opcodeHex(), decoded.error());
      return false;
    }
    Packet reply = routeDecoded(stateDao, clientSession, packet, decoded.value());
    if (reply != null && replySink != null) {
      replySink.accept(reply);
    }
    return true;
  }

  private static Packet routeDecoded(
      P12WaveStateDao stateDao, Session clientSession, Packet packet, Object decodedRequest) {
    return switch (packet.opcode()) {
      case L006Opcodes.C2S_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS ->
          handleTournamentFinalPlayerIds(stateDao, clientSession, packet);
      case L006Opcodes.C2S_GET_PVP_TOURNAMENT_WINNER ->
          handleTournamentWinner(stateDao, clientSession, packet);
      case L006Opcodes.C2S_UPDATE_PVP_TOURNAMENT_CANCEL ->
          handleTournamentCancel(stateDao, clientSession, (TournamentCancelRequest) decodedRequest);
      case L006Opcodes.OP_CANCEL_APPLY_TOURN ->
          handleCancelApplyTournament(stateDao, clientSession);
      case L006Opcodes.C2S_REQUEST_SET_PVP_AWAITING ->
          handleSetPvpAwaiting(
              stateDao, clientSession, packet, (SetPvpAwaitingRequest) decodedRequest);
      case L006Opcodes.C2S_GET_AUTO_BATTLE_CHANNEL_LIST ->
          handleAutoBattleChannelList(stateDao);
      default -> null;
    };
  }

  private static Packet handleTournamentFinalPlayerIds(
      P12WaveStateDao stateDao, Session clientSession, Packet packet) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    int characterId = Math.max(0, clientSession.characterId());
    PvpMatchService.handlePacket(stateDao, characterId, clientSession, packet, overrides);
    String key = asString(overrides.get("key"));
    String value = asString(overrides.get("value"));
    return L006WireCodec.encodeFinalPlayerIds(key, value);
  }

  private static Packet handleTournamentWinner(
      P12WaveStateDao stateDao, Session clientSession, Packet packet) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    int characterId = Math.max(0, clientSession.characterId());
    PvpMatchService.handlePacket(stateDao, characterId, clientSession, packet, overrides);
    String winnerId = asString(overrides.get("WinnerPlayerId"));
    return L006WireCodec.encodeTournamentWinner(winnerId);
  }

  private static Packet handleTournamentCancel(
      P12WaveStateDao stateDao, Session clientSession, TournamentCancelRequest request) {
    int characterId = Math.max(0, clientSession.characterId());
    int seasonId = PvpMatchService.activeSeasonId(stateDao);
    if (!request.cancel()) {
      boolean isCancel = isTournamentCancelledReadOnly(stateDao, seasonId);
      return L006WireCodec.encodeTournamentCancel(isCancel);
    }
    if (characterId <= 0) {
      return L006WireCodec.encodeTournamentCancel(false);
    }
    L006TournamentGuardService.UpdateCancelResult result =
        L006TournamentGuardService.handleUpdateCancel(
            stateDao, seasonId, characterId, System.currentTimeMillis());
    return result.s2cPacket() != null
        ? result.s2cPacket()
        : L006WireCodec.encodeTournamentCancel(result.cancelled());
  }

  private static Packet handleCancelApplyTournament(
      P12WaveStateDao stateDao, Session clientSession) {
    int characterId = Math.max(0, clientSession.characterId());
    int seasonId = PvpMatchService.activeSeasonId(stateDao);
    if (characterId <= 0) {
      return L006WireCodec.encodeCancelApplyTournament(1);
    }
    L006TournamentGuardService.UpdateCancelResult result =
        L006TournamentGuardService.handleUpdateCancel(
            stateDao, seasonId, characterId, System.currentTimeMillis());
    return L006WireCodec.encodeCancelApplyTournament(result.resultCode());
  }

  private static Packet handleSetPvpAwaiting(
      P12WaveStateDao stateDao,
      Session clientSession,
      Packet packet,
      SetPvpAwaitingRequest request) {
    int characterId = Math.max(0, clientSession.characterId());
    if (characterId > 0) {
      stateDao.putPreference(characterId, PREF_PVP_AWAITING, request.awaiting() ? "1" : "0");
      PvpMatchService.handlePacket(
          stateDao, characterId, clientSession, packet, new LinkedHashMap<>());
    }
    String accountId = clientSession.account() == null ? "" : clientSession.account();
    String playerId = resolvePlayerName(stateDao, characterId, accountId);
    return L006WireCodec.encodePartialDynamicAwaiting(
        stateDao, characterId, accountId, playerId, request.awaiting());
  }

  private static Packet handleAutoBattleChannelList(P12WaveStateDao stateDao) {
    ChannelLoad load = loadAutoBattleChannelLoad(stateDao);
    String status =
        load.activePlayers()
            + "/"
            + DEFAULT_CHANNEL_CAPACITY
            + " rooms="
            + load.activeRooms();
    List<AutoBattleChannel> channels = List.of(new AutoBattleChannel(DEFAULT_AUTO_CHANNEL_ID, status));
    return L006WireCodec.encodeAutoBattleChannels(channels);
  }

  private record ChannelLoad(int activeRooms, int activePlayers) {}

  private static ChannelLoad loadAutoBattleChannelLoad(P12WaveStateDao stateDao) {
    try (Connection conn = stateDao.database().open()) {
      if (!tableExists(conn, "p14_auto_room")) {
        return new ChannelLoad(0, 0);
      }
      int rooms = scalarCount(conn, "SELECT COUNT(*) FROM p14_auto_room");
      int players =
          tableExists(conn, "p14_auto_seat")
              ? scalarCount(conn, "SELECT COUNT(*) FROM p14_auto_seat")
              : 0;
      return new ChannelLoad(rooms, players);
    } catch (SQLException failure) {
      log.warn("[l006] failed to query auto-battle channel load", failure);
      return new ChannelLoad(0, 0);
    }
  }

  private static boolean isTournamentCancelledReadOnly(P12WaveStateDao stateDao, int seasonId) {
    try (Connection conn = stateDao.database().open()) {
      if (!tableExists(conn, "pvp_tournament_schedule")) {
        return false;
      }
      String sql = "SELECT phase FROM pvp_tournament_schedule WHERE season_id = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, seasonId);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() && PvpMatchService.TOURN_CANCELLED.equals(rs.getString(1));
        }
      }
    } catch (SQLException failure) {
      log.warn("[l006] failed to query tournament cancel phase", failure);
      return false;
    }
  }

  private static String resolvePlayerName(
      P12WaveStateDao stateDao, int characterId, String fallback) {
    if (characterId <= 0) {
      return fallback;
    }
    try (Connection conn = stateDao.database().open()) {
      if (!tableExists(conn, "game_character")) {
        return fallback;
      }
      CharacterDao.Character found = new CharacterDao(stateDao.database()).findById(characterId);
      if (found != null && found.name() != null && !found.name().isBlank()) {
        return found.name();
      }
      return fallback;
    } catch (SQLException | RuntimeException failure) {
      log.debug("[l006] character lookup fell back to session account for id={}", characterId);
      return fallback;
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int scalarCount(Connection conn, String sql) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
    }
  }

  private static String asString(Object value) {
    return value == null ? "" : String.valueOf(value);
  }
}
