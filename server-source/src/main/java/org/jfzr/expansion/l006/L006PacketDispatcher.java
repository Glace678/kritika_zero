// 【模块职责】独立分发 L006 的 5 条锦标赛决胜与自动对战频道 C2S 协议并收敛委托全部四项 L006 子服务。
// 【上游入口与下游输出】次日由 P12WaveRouter/GameHandler 2 行接线挂载；委托归档、赛程守卫、备战状态机与频道聚合服务。
// 【线程模型与不变量】无额外可变实例状态（频控托管于并发安全子服务）；未知 opcode 或畸形包零副作用返回 false，冷库只读零建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更分发逻辑后运行 L006ProtocolRouterTest 及全部 L006 专属测试。
package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006AutoBattleChannelService.ChannelQueryResult;
import org.jfzr.expansion.l006.L006AutoBattleChannelService.ChannelSnapshot;
import org.jfzr.expansion.l006.L006PvpAwaitingService.AwaitingToggleResult;
import org.jfzr.expansion.l006.L006TournamentGuardService.CrownLockRow;
import org.jfzr.expansion.l006.L006TournamentGuardService.UpdateCancelResult;
import org.jfzr.expansion.l006.L006TournamentWireCodec.FinalistSnapshot;
import org.jfzr.expansion.l006.L006TournamentWireCodec.HallOfFameEntry;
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
  private static final Logger log = LoggerFactory.getLogger(L006PacketDispatcher.class);
  private static final L006AutoBattleChannelService AUTO_BATTLE_CHANNEL_SERVICE =
      new L006AutoBattleChannelService();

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
    return dispatch(
        new P12WaveStateDao(database),
        clientSession,
        packet,
        replySink,
        System.currentTimeMillis());
  }

  public static boolean dispatch(
      P12WaveStateDao stateDao,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink) {
    return dispatch(stateDao, clientSession, packet, replySink, System.currentTimeMillis());
  }

  public static boolean dispatch(
      P12WaveStateDao stateDao,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink,
      long nowMs) {
    if (stateDao == null || clientSession == null || packet == null) {
      return false;
    }
    int opcode = packet.opcode();
    if (!supports(opcode)) {
      return false;
    }
    if (opcode == L006Opcodes.C2S_GET_AUTO_BATTLE_CHANNEL_LIST) {
      return handleAutoBattleChannelList(stateDao, clientSession, packet, replySink);
    }
    DecodeResult<?> decoded = L006WireCodec.decodeC2sPayload(opcode, packet.body());
    if (!decoded.valid()) {
      log.debug("[l006] rejected malformed opcode={} reason={}", packet.opcodeHex(), decoded.error());
      return false;
    }
    Packet reply = routeDecoded(stateDao, clientSession, packet, decoded.value(), nowMs);
    if (reply != null && replySink != null) {
      replySink.accept(reply);
    }
    return true;
  }

  private static Packet routeDecoded(
      P12WaveStateDao stateDao,
      Session clientSession,
      Packet packet,
      Object decodedRequest,
      long nowMs) {
    return switch (packet.opcode()) {
      case L006Opcodes.C2S_GET_PVP_TOURNAMENT_FINAL_PLAYER_IDS ->
          handleTournamentFinalPlayerIds(stateDao, clientSession, packet);
      case L006Opcodes.C2S_GET_PVP_TOURNAMENT_WINNER ->
          handleTournamentWinner(stateDao, clientSession, packet, nowMs);
      case L006Opcodes.C2S_UPDATE_PVP_TOURNAMENT_CANCEL ->
          handleTournamentCancel(
              stateDao, clientSession, (TournamentCancelRequest) decodedRequest, nowMs);
      case L006Opcodes.C2S_REQUEST_SET_PVP_AWAITING ->
          handleSetPvpAwaiting(
              stateDao, clientSession, (SetPvpAwaitingRequest) decodedRequest, nowMs);
      default -> null;
    };
  }

  private static Packet handleTournamentFinalPlayerIds(
      P12WaveStateDao stateDao, Session clientSession, Packet packet) {
    int seasonId = PvpMatchService.activeSeasonId(stateDao);
    Optional<FinalistSnapshot> frozen =
        L006TournamentArchiveService.queryLatestFinalSnapshot(stateDao.database(), seasonId);
    if (frozen.isPresent()) {
      FinalistSnapshot snapshot = frozen.get();
      return L006WireCodec.encodeFinalPlayerIds(
          snapshot.redNameFrozen(), snapshot.blueNameFrozen());
    }
    Map<String, Object> overrides = new LinkedHashMap<>();
    int characterId = Math.max(0, clientSession.characterId());
    PvpMatchService.handlePacket(stateDao, characterId, clientSession, packet, overrides);
    return L006WireCodec.encodeFinalPlayerIds(
        asString(overrides.get("key")), asString(overrides.get("value")));
  }

  private static Packet handleTournamentWinner(
      P12WaveStateDao stateDao, Session clientSession, Packet packet, long nowMs) {
    int seasonId = PvpMatchService.activeSeasonId(stateDao);
    Optional<HallOfFameEntry> champion =
        L006TournamentArchiveService.queryDisplayChampion(stateDao.database(), seasonId, nowMs);
    if (champion.isPresent()) {
      return L006WireCodec.encodeTournamentWinner(champion.get().winnerNameFrozen());
    }
    CrownLockRow crowned = L006TournamentGuardService.loadCrownedWinner(stateDao, seasonId);
    if (crowned != null && !crowned.winnerName().isBlank()) {
      return L006WireCodec.encodeTournamentWinner(crowned.winnerName());
    }
    Map<String, Object> overrides = new LinkedHashMap<>();
    int characterId = Math.max(0, clientSession.characterId());
    PvpMatchService.handlePacket(stateDao, characterId, clientSession, packet, overrides);
    return L006WireCodec.encodeTournamentWinner(asString(overrides.get("WinnerPlayerId")));
  }

  private static Packet handleTournamentCancel(
      P12WaveStateDao stateDao,
      Session clientSession,
      TournamentCancelRequest request,
      long nowMs) {
    int characterId = Math.max(0, clientSession.characterId());
    int seasonId = PvpMatchService.activeSeasonId(stateDao);
    if (request.cancel()) {
      UpdateCancelResult result =
          L006TournamentGuardService.handleUpdateCancel(stateDao, seasonId, characterId, nowMs);
      return result.s2cPacket();
    }
    boolean isCancel = isTournamentCancelledReadOnly(stateDao, seasonId);
    return L006WireCodec.encodeTournamentCancel(isCancel);
  }

  private static Packet handleSetPvpAwaiting(
      P12WaveStateDao stateDao,
      Session clientSession,
      SetPvpAwaitingRequest request,
      long nowMs) {
    int characterId = Math.max(0, clientSession.characterId());
    int seasonId = PvpMatchService.activeSeasonId(stateDao);
    AwaitingToggleResult result =
        L006PvpAwaitingService.setAwaiting(
            stateDao, characterId, seasonId, 0L, request.awaiting(), nowMs);
    if (!result.accepted()) {
      log.debug(
          "[l006] rejected 0x6DB9 charId={} code={} reason={}",
          characterId,
          result.resultCode(),
          result.reason());
      return null;
    }
    if (!result.broadcastRequired()) {
      return null;
    }
    String accountId = clientSession.account() == null ? "" : clientSession.account();
    String playerId = resolvePlayerName(stateDao, characterId, accountId);
    return L006WireCodec.encodePartialDynamicAwaiting(
        stateDao, characterId, accountId, playerId, result.awaiting());
  }

  private static boolean handleAutoBattleChannelList(
      P12WaveStateDao stateDao,
      Session clientSession,
      Packet packet,
      Consumer<Packet> replySink) {
    int characterId = Math.max(0, clientSession.characterId());
    ChannelQueryResult result =
        AUTO_BATTLE_CHANNEL_SERVICE.handleGetAutoBattleChannelList(
            stateDao, characterId, packet.body());
    if (!result.allowed()) {
      log.debug("[l006] rejected 0xF9C3 charId={} reason={}", characterId, result.rejectReason());
      return false;
    }
    Packet reply = encodeNativeAutoBattleChannels(result.channels());
    if (replySink != null) {
      replySink.accept(reply);
    }
    return true;
  }

  private static Packet encodeNativeAutoBattleChannels(List<ChannelSnapshot> snapshots) {
    List<AutoBattleChannel> channels = new ArrayList<>(snapshots.size());
    for (ChannelSnapshot snapshot : snapshots) {
      String channelKey = String.valueOf(snapshot.channelId());
      String status =
          snapshot.channelName()
              + " players="
              + snapshot.activePlayers()
              + " rooms="
              + snapshot.activeRooms()
              + "/"
              + snapshot.maxRooms()
              + " minCp="
              + snapshot.minCombatPower();
      channels.add(new AutoBattleChannel(channelKey, status));
    }
    return L006WireCodec.encodeAutoBattleChannels(channels);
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

  private static String asString(Object value) {
    return value == null ? "" : String.valueOf(value);
  }
}
