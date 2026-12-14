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
  public static final int OP_GUILD_STAGE_CLEAR_RANK = 0x7C10;
  public static final int OP_GUILD_WITHDRAW_SIEGE = 0x47C9;
  public static final int OP_GUILD_DISTRIBUTE_DIA = 0xDABA;
  public static final int OP_PVP_CREATE_ROOM = 0xD178;
  public static final int OP_PVP_JOIN_ROOM = 0x37D6;
  public static final int OP_PVP_KICK = 0x1073;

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
    if (opcode == OP_RESPONSE_ADD_FRIEND) {
      handleResponseAddFriend(stateDao, characterId, packet, overrides);
      return;
    }
    String targetName = tryReadWideStringAt(packet.body(), 0);
    if (targetName.isEmpty()) {
      return;
    }
    populateFriendIdentity(characterId, targetName, overrides);
    if (opcode == OP_ADD_FRIEND) {
      stateDao.upsertFriendRelation(characterId, targetName, "FRIEND", "");
      return;
    }
    if (opcode == OP_ADD_BLOCKING) {
      String memo = tryReadWideStringAt(packet.body(), nextWideStringOffset(packet.body(), 0));
      overrides.put("Memo", memo);
      stateDao.upsertFriendRelation(characterId, targetName, "BLOCKED", memo);
      return;
    }
    if (opcode == OP_CHANGE_BLOCKING) {
      int secondOff = nextWideStringOffset(packet.body(), 0);
      String changeType = tryReadWideStringAt(packet.body(), secondOff);
      int thirdOff = nextWideStringOffset(packet.body(), secondOff);
      String changeValue = tryReadWideStringAt(packet.body(), thirdOff);
      overrides.put("ChangeType", changeType);
      overrides.put("Memo", changeValue);
      stateDao.upsertFriendRelation(characterId, targetName, "BLOCKED", changeValue);
      return;
    }
    if (opcode == OP_DELETE_FRIEND || opcode == OP_DELETE_BLOCKING) {
      stateDao.deleteFriendRelation(characterId, targetName);
      return;
    }
    if (opcode == OP_CHANGE_MEMO) {
      String memo = tryReadWideStringAt(packet.body(), nextWideStringOffset(packet.body(), 0));
      overrides.put("Memo", memo);
      stateDao.upsertFriendRelation(characterId, targetName, "FRIEND", memo);
    }
  }

  private static void handleResponseAddFriend(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body();
    int responseType = body != null && body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    overrides.put("Type", responseType);
    String targetName = tryReadWideStringAt(body, 4);
    if (targetName.isEmpty()) {
      return;
    }
    populateFriendIdentity(characterId, targetName, overrides);
    if (responseType == 0) {
      stateDao.deleteFriendRelation(characterId, targetName);
    } else {
      stateDao.upsertFriendRelation(characterId, targetName, "FRIEND", "");
    }
  }

  private static void populateFriendIdentity(
      int characterId, String targetName, Map<String, Object> overrides) {
    long stableId = targetName.hashCode() & 0x7FFFFFFFL;
    overrides.put("TargetPlayerId", targetName);
    overrides.put("CharacterName", targetName);
    overrides.put("ClassName", "Warrior");
    overrides.put("Level", 1L);
    overrides.put("OidFriend_Apply", stableId);
    overrides.put("OidFriend_Block", stableId);
    overrides.put("OidAccount", (long) Math.max(1, characterId));
    overrides.put("OnLine", true);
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
      String target = tryReadWideStringAt(packet.body(), 0);
      String safeTarget = target.isEmpty() ? "Partner" : target;
      String tradeId = "tr-" + characterId + "-" + (safeTarget.hashCode() & 0x7FFFFFFFL);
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
      handleTradePutGold(stateDao, characterId, existing, packet.body(), overrides);
      return;
    }
    if (opcode == OP_TRADE_FIRST_CONFIRM) {
      TradeEscrowState locked =
          new TradeEscrowState(
              existing.tradeId(),
              characterId,
              existing.targetName(),
              existing.gold(),
              existing.dia(),
              "LOCKED");
      ACTIVE_TRADES.put(characterId, locked);
      stateDao.upsertTradeEscrow(
          locked.tradeId(), characterId, 0, locked.gold(), locked.dia(), "", "", "LOCKED");
      overrides.put("Confirmer", actorName);
      return;
    }
    if (opcode == OP_TRADE_SECOND_CONFIRM) {
      if (!"LOCKED".equals(existing.status())) {
        overrides.put("Result", 1);
        overrides.put("Confirmer", actorName);
        return;
      }
      ACTIVE_TRADES.remove(characterId);
      stateDao.upsertTradeEscrow(
          existing.tradeId(), characterId, 0, existing.gold(), existing.dia(), "", "", "COMMITTED");
      overrides.put("Confirmer", actorName);
      return;
    }
    if (opcode == OP_TRADE_CANCEL) {
      ACTIVE_TRADES.remove(characterId);
      stateDao.upsertTradeEscrow(existing.tradeId(), characterId, 0, 0L, 0L, "", "", "ROLLED_BACK");
    }
  }

  private static void handleTradePutGold(
      P12WaveStateDao stateDao,
      int characterId,
      TradeEscrowState existing,
      byte[] body,
      Map<String, Object> overrides) {
    long rawGold = body != null && body.length >= 4 ? new PacketReader(body).u32() : 0L;
    long rawDia = 0L;
    if (body != null && body.length >= 8) {
      PacketReader reader = new PacketReader(body);
      reader.u32();
      rawDia = reader.u32();
    }
    long safeGold = Math.min(Integer.MAX_VALUE, Math.max(0L, rawGold));
    long safeDia = Math.min(Integer.MAX_VALUE, Math.max(0L, rawDia));
    TradeEscrowState updated =
        new TradeEscrowState(
            existing.tradeId(), characterId, existing.targetName(), safeGold, safeDia, "ESCROW");
    ACTIVE_TRADES.put(characterId, updated);
    stateDao.upsertTradeEscrow(
        updated.tradeId(), characterId, 0, safeGold, safeDia, "", "", "ESCROW");
    overrides.put("Gold", (int) safeGold);
    overrides.put("Dia", (int) safeDia);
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
    int opcode = packet.opcode();
    if (opcode == OP_GUILD_STAGE_CLEAR_RANK) {
      overrides.put("Result", "SUCCESS");
    } else if (opcode == OP_GUILD_WITHDRAW_SIEGE || opcode == OP_GUILD_DISTRIBUTE_DIA) {
      overrides.put("Result", "OK");
    }
  }

  private static void handlePvp(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    String state = "ACTIVE_" + Integer.toHexString(opcode).toUpperCase();
    PVP_ROOM_STATE.put(characterId, state);
    stateDao.upsertPvpMatch(characterId, "ARENA", 1200, 1, 0, state);
    if (opcode == OP_PVP_CREATE_ROOM || opcode == OP_PVP_KICK) {
      overrides.put("Result", "SUCCESS");
    } else if (opcode == OP_PVP_JOIN_ROOM) {
      overrides.put("Result", "OK");
    } else {
      overrides.put("Result", 0);
    }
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

  private static String tryReadWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static int nextWideStringOffset(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 2 > body.length) {
      return -1;
    }
    int codeUnits = (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
    int next = offset + 2 + codeUnits * 2;
    return codeUnits >= 1 && next <= body.length ? next : -1;
  }
}
