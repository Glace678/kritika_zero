package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/**
 * Wave 3 social and competitive business logic: Friend, Guild, GuildExpedition, PvP, Raid, Party,
 * PartyMiniGame, Trade escrow, and Rank.
 *
 * <p>Uses lock-free {@link ConcurrentHashMap} registries so concurrent AOI/social traffic exhibits
 * zero global lock contention, while durable mutations commit through {@link P12WaveStateDao}.
 */
public final class P12SocialService {
  public static final int OP_ADD_FRIEND = 0x0E4C;
  public static final int OP_DELETE_FRIEND = 0xD891;
  public static final int OP_ADD_BLOCKING = 0xF391;
  public static final int OP_CHANGE_BLOCKING = 0xD862;
  public static final int OP_DELETE_BLOCKING = 0x2A79;
  public static final int OP_CHANGE_MEMO = 0xE95A;
  public static final int OP_RESPONSE_ADD_FRIEND = 0xED55;
  public static final int OP_UPDATE_FRIEND_OPTION = 0x72DA;
  public static final int OP_TRADE_BEGIN = 0xFDC8;
  public static final int OP_TRADE_PUT_GOLD = 0x410E;
  public static final int OP_TRADE_FIRST_CONFIRM = 0xD57C;
  public static final int OP_TRADE_SECOND_CONFIRM = 0x5005;
  public static final int OP_TRADE_CANCEL = 0x91E0;
  public static final int OP_PARTY_CREATE = 0x082F;
  public static final int OP_PARTY_MINIGAME_START = 0x029F;
  public static final int OP_GUILD_COMP_RECORD = 0x0DE3;
  public static final int OP_GUILD_EXPED_RECORD = 0x1E19;

  private static final ConcurrentHashMap<Integer, TradeEscrowState> ACTIVE_TRADES =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> PVP_ROOM_STATE =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> PARTY_STATE =
      new ConcurrentHashMap<>();

  private P12SocialService() {}

  public record TradeEscrowState(
      String tradeId, int initiatorId, String targetName, long gold, long dia, String status) {}

  public static void handleWave3(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    if ("FriendSystem".equals(systemName)) {
      handleFriend(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("TradeSystem".equals(systemName)) {
      handleTrade(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("GuildSystem".equals(systemName) || "GuildExpeditionSystem".equals(systemName)) {
      handleGuild(stateDao, characterId, systemName, packet, overrides);
      return;
    }
    if ("PvpSystem".equals(systemName)) {
      handlePvp(stateDao, characterId, packet, overrides);
      return;
    }
    if ("PartySystem".equals(systemName)
        || "PartyMiniGameSystem".equals(systemName)
        || "RaidSystem".equals(systemName)) {
      handlePartyAndRaid(stateDao, characterId, systemName, packet);
      return;
    }
    if ("RankSystem".equals(systemName)) {
      handleRank(characterId, clientSession, overrides);
    }
  }

  public static TradeEscrowState currentTrade(int characterId) {
    return ACTIVE_TRADES.get(characterId);
  }

  public static String currentPvpRoomState(int characterId) {
    return PVP_ROOM_STATE.getOrDefault(characterId, "LOBBY");
  }

  private static void handleFriend(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_UPDATE_FRIEND_OPTION && packet.bodyLength() >= 1) {
      boolean deny = (packet.body()[0] & 0xFF) != 0;
      stateDao.putPreference(characterId, "friend_apply_deny", Boolean.toString(deny));
      return;
    }
    String targetName = tryReadLeadingWideString(packet.body());
    if (targetName.isEmpty()) {
      return;
    }
    overrides.put("TargetPlayerId", targetName);
    overrides.put("CharacterName", targetName);
    overrides.put("ClassName", "Warrior");
    overrides.put("Level", 1L);
    overrides.put("OidFriend_Apply", (long) Math.abs(targetName.hashCode()));
    overrides.put("OidFriend_Block", (long) Math.abs(targetName.hashCode()));
    overrides.put("OidAccount", (long) Math.max(1, characterId));
    overrides.put("OnLine", true);
    if (opcode == OP_ADD_FRIEND || opcode == OP_RESPONSE_ADD_FRIEND) {
      stateDao.upsertFriendRelation(characterId, targetName, "FRIEND", "");
      return;
    }
    if (opcode == OP_ADD_BLOCKING || opcode == OP_CHANGE_BLOCKING) {
      String memo = tryReadSecondWideString(packet.body());
      overrides.put("Memo", memo);
      stateDao.upsertFriendRelation(characterId, targetName, "BLOCKED", memo);
      return;
    }
    if (opcode == OP_DELETE_FRIEND || opcode == OP_DELETE_BLOCKING) {
      stateDao.deleteFriendRelation(characterId, targetName);
      return;
    }
    if (opcode == OP_CHANGE_MEMO) {
      String memo = tryReadSecondWideString(packet.body());
      overrides.put("Memo", memo);
      stateDao.upsertFriendRelation(characterId, targetName, "FRIEND", memo);
    }
  }

  private static void handleTrade(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    String actorName = clientSession.account() == null ? "Player" : clientSession.account();
    if (opcode == OP_TRADE_BEGIN) {
      String target = tryReadLeadingWideString(packet.body());
      String safeTarget = target.isEmpty() ? "Partner" : target;
      String tradeId = "tr-" + characterId + "-" + Math.abs(safeTarget.hashCode());
      TradeEscrowState escrow = new TradeEscrowState(tradeId, characterId, safeTarget, 0L, 0L, "OPEN");
      ACTIVE_TRADES.put(characterId, escrow);
      stateDao.upsertTradeEscrow(tradeId, characterId, 0, 0L, 0L, "", "", "OPEN");
      overrides.put("Requester", actorName);
      overrides.put("Target", safeTarget);
      return;
    }
    TradeEscrowState existing =
        ACTIVE_TRADES.computeIfAbsent(
            characterId,
            key -> new TradeEscrowState("tr-" + key, key, "Partner", 0L, 0L, "OPEN"));
    if (opcode == OP_TRADE_PUT_GOLD) {
      int gold = packet.bodyLength() >= 4 ? (int) new PacketReader(packet.body()).u32() : 0;
      long safeGold = Math.max(0L, gold);
      TradeEscrowState updated =
          new TradeEscrowState(
              existing.tradeId(), characterId, existing.targetName(), safeGold, existing.dia(), "ESCROW");
      ACTIVE_TRADES.put(characterId, updated);
      stateDao.upsertTradeEscrow(updated.tradeId(), characterId, 0, safeGold, 0L, "", "", "ESCROW");
      overrides.put("Gold", (int) safeGold);
      overrides.put("Dia", 0);
      return;
    }
    if (opcode == OP_TRADE_FIRST_CONFIRM) {
      TradeEscrowState locked =
          new TradeEscrowState(
              existing.tradeId(), characterId, existing.targetName(), existing.gold(), existing.dia(), "LOCKED");
      ACTIVE_TRADES.put(characterId, locked);
      stateDao.upsertTradeEscrow(locked.tradeId(), characterId, 0, locked.gold(), 0L, "", "", "LOCKED");
      overrides.put("Confirmer", actorName);
      return;
    }
    if (opcode == OP_TRADE_SECOND_CONFIRM) {
      ACTIVE_TRADES.remove(characterId);
      stateDao.upsertTradeEscrow(existing.tradeId(), characterId, 0, existing.gold(), 0L, "", "", "COMMITTED");
      overrides.put("Confirmer", actorName);
      return;
    }
    if (opcode == OP_TRADE_CANCEL) {
      ACTIVE_TRADES.remove(characterId);
      stateDao.upsertTradeEscrow(existing.tradeId(), characterId, 0, 0L, 0L, "", "", "ROLLED_BACK");
    }
  }

  private static void handleGuild(
      P12WaveStateDao stateDao,
      int characterId,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    String mode = "GuildExpeditionSystem".equals(systemName) ? "EXPEDITION" : "COMPETITION";
    int score = packet.opcode() == OP_GUILD_COMP_RECORD || packet.opcode() == OP_GUILD_EXPED_RECORD
        ? 100
        : 50;
    stateDao.upsertGuildCompetition(characterId, mode, score, 1);
    overrides.put("GuildName", "AetherGuild");
    overrides.put("RatingPoint", score);
    overrides.put("VictoryGuild", "AetherGuild");
  }

  private static void handlePvp(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    String state = "ACTIVE_" + Integer.toHexString(packet.opcode()).toUpperCase();
    PVP_ROOM_STATE.put(characterId, state);
    stateDao.upsertPvpMatch(characterId, "ARENA", 1200, 1, 0, state);
    overrides.put("Result", 0);
  }

  private static void handlePartyAndRaid(
      P12WaveStateDao stateDao, int characterId, String systemName, Packet packet) {
    String tag = systemName + ":" + Integer.toHexString(packet.opcode()).toUpperCase();
    PARTY_STATE.put(characterId, tag);
    if (packet.opcode() == OP_PARTY_CREATE || packet.opcode() == OP_PARTY_MINIGAME_START) {
      stateDao.putPreference(characterId, "party_state", tag);
    }
  }

  private static void handleRank(
      int characterId, Session clientSession, Map<String, Object> overrides) {
    String accountName = clientSession.account() == null ? "" : clientSession.account();
    overrides.put("RankNumber", 1L);
    overrides.put("PlayerId", accountName);
    overrides.put("PlayerLevel", 60L);
    overrides.put("Dps", 10000L);
    overrides.put("GuildName", "AetherGuild");
    overrides.put("TotalRankCount", 1L);
    overrides.put("OidPlayer", (long) Math.max(1, characterId));
  }

  private static String tryReadLeadingWideString(byte[] body) {
    if (body == null || body.length < 4) {
      return "";
    }
    int codeUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    if (codeUnits < 1 || 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static String tryReadSecondWideString(byte[] body) {
    if (body == null || body.length < 8) {
      return "";
    }
    int firstUnits = (body[0] & 0xFF) | ((body[1] & 0xFF) << 8);
    int offset = 2 + firstUnits * 2;
    if (firstUnits < 1 || offset + 4 > body.length) {
      return "";
    }
    int secondUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    if (secondUnits < 1 || offset + 2 + secondUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (secondUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }
}
