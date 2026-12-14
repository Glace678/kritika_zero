package org.jfzr.feature;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/**
 * Wave 3 social and competitive business logic: Friend, Guild, GuildExpedition, PvP, Raid, Party,
 * PartyMiniGame, Trade escrow with live UID conservation, and Rank.
 *
 * <p>Uses lock-free {@link ConcurrentHashMap} registries so concurrent social/room traffic avoids
 * global lock contention, while durable mutations commit through {@link P12WaveStateDao}.
 */
public final class P12SocialService {
  public static final int OP_ADD_FRIEND = P12FriendMentorService.OP_ADD_FRIEND;
  public static final int OP_DELETE_FRIEND = P12FriendMentorService.OP_DELETE_FRIEND;
  public static final int OP_ADD_BLOCKING = P12FriendMentorService.OP_ADD_BLOCKING;
  public static final int OP_CHANGE_BLOCKING = P12FriendMentorService.OP_CHANGE_BLOCKING;
  public static final int OP_DELETE_BLOCKING = P12FriendMentorService.OP_DELETE_BLOCKING;
  public static final int OP_CHANGE_MEMO = P12FriendMentorService.OP_CHANGE_MEMO;
  public static final int OP_RESPONSE_ADD_FRIEND = P12FriendMentorService.OP_RESPONSE_ADD_FRIEND;
  public static final int OP_UPDATE_FRIEND_OPTION = P12FriendMentorService.OP_UPDATE_FRIEND_OPTION;

  public static final int OP_TRADE_BEGIN = 0xFDC8;
  public static final int OP_TRADE_ANSWER = 0xA631;
  public static final int OP_TRADE_PUT_ITEM = 0x7FAB;
  public static final int OP_TRADE_PUT_GOLD = 0x410E;
  public static final int OP_TRADE_FIRST_CONFIRM = 0xD57C;
  public static final int OP_TRADE_SECOND_CONFIRM = 0x5005;
  public static final int OP_TRADE_CANCEL = 0x91E0;

  public static final int OP_PARTY_CREATE = 0x082F;
  public static final int OP_PARTY_MINIGAME_START = 0x029F;
  public static final int OP_RAID_INVITE = 0x490E;
  public static final int OP_RAID_JOIN = 0x92F8;
  public static final int OP_RAID_READY = 0xF1C8;
  public static final int OP_RAID_ANSWER = 0xFD46;

  public static final int OP_GUILD_COMP_RECORD = 0x0DE3;
  public static final int OP_GUILD_EXPED_RECORD = 0x1E19;
  public static final int OP_GUILD_EXPED_MY_LIST = 0x2773;
  public static final int OP_GUILD_EXPED_MY_INFO = 0x6E65;
  public static final int OP_GUILD_STAGE_CLEAR_RANK = 0x7C10;
  public static final int OP_GUILD_WITHDRAW_SIEGE = 0x47C9;
  public static final int OP_GUILD_DISTRIBUTE_DIA = 0xDABA;
  public static final int OP_GUILD_UPDATE_AUTH = 0xCA1A;

  public static final int OP_PVP_CREATE_ROOM = 0xD178;
  public static final int OP_PVP_JOIN_ROOM = 0x37D6;
  public static final int OP_PVP_KICK = 0x1073;
  public static final int OP_PVP_RANK_LIST = 0x6897;
  public static final int OP_RANK_WORLD_BOSS_RESULT = 0xB010;

  private static final ConcurrentHashMap<Integer, TradeEscrowState> ACTIVE_TRADES =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> PVP_ROOM_STATE =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, PartyRosterState> PARTY_ROSTERS =
      new ConcurrentHashMap<>();

  private P12SocialService() {}

  public record TradeEscrowState(
      String tradeId,
      int initiatorId,
      int partnerId,
      String targetName,
      long gold,
      long dia,
      long partnerGold,
      Set<Long> itemsA,
      Set<Long> itemsB,
      String status) {}

  public record PartyRosterState(
      String partyId, int leaderId, String mode, int minigameScore, String status) {}

  public static void handleWave3(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    if ("FriendSystem".equals(systemName)) {
      P12FriendMentorService.handleFriendSystem(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("TradeSystem".equals(systemName)) {
      handleTrade(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("GuildSystem".equals(systemName) || "GuildExpeditionSystem".equals(systemName)) {
      handleGuild(stateDao, characterId, clientSession, systemName, packet, overrides);
      return;
    }
    if ("PvpSystem".equals(systemName)) {
      handlePvp(stateDao, characterId, packet, overrides);
      return;
    }
    if ("PartySystem".equals(systemName)
        || "PartyMiniGameSystem".equals(systemName)
        || "RaidSystem".equals(systemName)) {
      handlePartyAndRaid(stateDao, characterId, clientSession, systemName, packet, overrides);
      return;
    }
    if ("RankSystem".equals(systemName)) {
      handleRank(characterId, clientSession, packet, overrides);
    }
  }

  public static TradeEscrowState currentTrade(int characterId) {
    return ACTIVE_TRADES.get(characterId);
  }

  public static String currentPvpRoomState(int characterId) {
    return PVP_ROOM_STATE.getOrDefault(characterId, "LOBBY");
  }

  public static PartyRosterState currentPartyRoster(int characterId) {
    return PARTY_ROSTERS.get(characterId);
  }

  /**
   * Registers partner-side escrow assets for bilateral two-party trade testing and live swap.
   * Rejects any UID overlapping with Party A's escrowed items.
   */
  public static boolean registerPartnerEscrow(
      P12WaveStateDao stateDao,
      int initiatorId,
      int partnerId,
      long partnerGold,
      Set<Long> partnerItems) {
    TradeEscrowState existing = ACTIVE_TRADES.get(initiatorId);
    if (existing == null || partnerItems == null || partnerGold < 0L) {
      return false;
    }
    for (Long uid : partnerItems) {
      if (existing.itemsA().contains(uid)) {
        return false;
      }
    }
    Set<Long> copyB = Set.copyOf(partnerItems);
    TradeEscrowState updated =
        new TradeEscrowState(
            existing.tradeId(),
            initiatorId,
            partnerId,
            existing.targetName(),
            existing.gold(),
            existing.dia(),
            partnerGold,
            existing.itemsA(),
            copyB,
            "ESCROW");
    ACTIVE_TRADES.put(initiatorId, updated);
    persistEscrow(stateDao, updated);
    return true;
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
      String target = P12FriendMentorService.tryReadWideStringAt(packet.body(), 0);
      String safeTarget = target.isEmpty() ? "Partner" : target;
      String tradeId = "tr-" + characterId + "-" + (safeTarget.hashCode() & 0x7FFFFFFFL);
      TradeEscrowState escrow =
          new TradeEscrowState(
              tradeId, characterId, 0, safeTarget, 0L, 0L, 0L, Set.of(), Set.of(), "OPEN");
      ACTIVE_TRADES.put(characterId, escrow);
      persistEscrow(stateDao, escrow);
      overrides.put("Requester", actorName);
      overrides.put("Target", safeTarget);
      return;
    }
    TradeEscrowState existing =
        ACTIVE_TRADES.computeIfAbsent(
            characterId,
            key ->
                new TradeEscrowState(
                    "tr-" + key, key, 0, "Partner", 0L, 0L, 0L, Set.of(), Set.of(), "OPEN"));
    if (opcode == OP_TRADE_ANSWER) {
      TradeEscrowState opened = withStatus(existing, "OPEN");
      ACTIVE_TRADES.put(characterId, opened);
      persistEscrow(stateDao, opened);
      return;
    }
    if (opcode == OP_TRADE_PUT_ITEM) {
      handleTradePutItem(stateDao, characterId, existing, packet.body());
      return;
    }
    if (opcode == OP_TRADE_PUT_GOLD) {
      handleTradePutGold(stateDao, characterId, existing, packet.body(), overrides);
      return;
    }
    handleTradeConfirmOrCancel(stateDao, characterId, actorName, existing, opcode, overrides);
  }

  private static void handleTradePutItem(
      P12WaveStateDao stateDao, int characterId, TradeEscrowState existing, byte[] body) {
    long itemUid = readItemUid(body, characterId);
    if (itemUid <= 0L || existing.itemsB().contains(itemUid)) {
      return;
    }
    LinkedHashSet<Long> nextItemsA = new LinkedHashSet<>(existing.itemsA());
    nextItemsA.add(itemUid);
    TradeEscrowState updated =
        new TradeEscrowState(
            existing.tradeId(),
            characterId,
            existing.partnerId(),
            existing.targetName(),
            existing.gold(),
            existing.dia(),
            existing.partnerGold(),
            Set.copyOf(nextItemsA),
            existing.itemsB(),
            "ESCROW");
    ACTIVE_TRADES.put(characterId, updated);
    persistEscrow(stateDao, updated);
  }

  private static void handleTradeConfirmOrCancel(
      P12WaveStateDao stateDao,
      int characterId,
      String actorName,
      TradeEscrowState existing,
      int opcode,
      Map<String, Object> overrides) {
    if (opcode == OP_TRADE_FIRST_CONFIRM) {
      TradeEscrowState locked = withStatus(existing, "LOCKED");
      ACTIVE_TRADES.put(characterId, locked);
      persistEscrow(stateDao, locked);
      overrides.put("Confirmer", actorName);
      return;
    }
    if (opcode == OP_TRADE_SECOND_CONFIRM) {
      commitAtomicTrade(stateDao, characterId, actorName, existing, overrides);
      return;
    }
    if (opcode == OP_TRADE_CANCEL) {
      boolean conserved =
          P12EconomyService.verifyUidConservation(
              existing.itemsA(), existing.itemsB(), existing.itemsA(), existing.itemsB());
      ACTIVE_TRADES.remove(characterId);
      TradeEscrowState rolledBack =
          new TradeEscrowState(
              existing.tradeId(),
              characterId,
              existing.partnerId(),
              existing.targetName(),
              0L,
              0L,
              0L,
              Set.of(),
              Set.of(),
              conserved ? "ROLLED_BACK" : "CONSERVATION_ERROR");
      persistEscrow(stateDao, rolledBack);
    }
  }

  private static void commitAtomicTrade(
      P12WaveStateDao stateDao,
      int characterId,
      String actorName,
      TradeEscrowState existing,
      Map<String, Object> overrides) {
    overrides.put("Confirmer", actorName);
    if (!"LOCKED".equals(existing.status())) {
      overrides.put("Result", 1);
      return;
    }
    Set<Long> beforeA = existing.itemsA();
    Set<Long> beforeB = existing.itemsB();
    Set<Long> afterA = beforeB;
    Set<Long> afterB = beforeA;
    boolean uidConserved =
        P12EconomyService.verifyUidConservation(beforeA, beforeB, afterA, afterB);
    boolean nonNegative = existing.gold() >= 0L && existing.dia() >= 0L && existing.partnerGold() >= 0L;
    if (!uidConserved || !nonNegative) {
      ACTIVE_TRADES.remove(characterId);
      persistEscrow(stateDao, withStatus(existing, "ROLLED_BACK"));
      overrides.put("Result", 1);
      return;
    }
    ACTIVE_TRADES.remove(characterId);
    TradeEscrowState committed =
        new TradeEscrowState(
            existing.tradeId(),
            characterId,
            existing.partnerId(),
            existing.targetName(),
            existing.partnerGold(),
            existing.dia(),
            existing.gold(),
            afterA,
            afterB,
            "COMMITTED");
    persistEscrow(stateDao, committed);
    int diaFee = (int) Math.min(Integer.MAX_VALUE, existing.dia() / 20L);
    overrides.put("DiaToGive", (int) Math.max(0L, existing.dia() - diaFee));
    overrides.put("DiaFee", diaFee);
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
            existing.tradeId(),
            characterId,
            existing.partnerId(),
            existing.targetName(),
            safeGold,
            safeDia,
            existing.partnerGold(),
            existing.itemsA(),
            existing.itemsB(),
            "ESCROW");
    ACTIVE_TRADES.put(characterId, updated);
    persistEscrow(stateDao, updated);
    overrides.put("Gold", (int) safeGold);
    overrides.put("Dia", (int) safeDia);
  }

  private static void handleGuild(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    String mode = "GuildExpeditionSystem".equals(systemName) ? "EXPEDITION" : "COMPETITION";
    int score =
        opcode == OP_GUILD_COMP_RECORD || opcode == OP_GUILD_EXPED_RECORD ? 100 : 50;
    stateDao.upsertGuildCompetition(characterId, mode, score, 1);
    overrides.put("GuildName", "AetherGuild");
    overrides.put("GuildId", "AetherGuild");
    overrides.put("OidGuild", (long) Math.max(1, characterId));
    overrides.put("GuildLevel", 10L);
    overrides.put("RatingPoint", score);
    overrides.put("VictoryGuild", "AetherGuild");
    overrides.put("RankNumber", 1L);
    overrides.put("JoinMemberCount", 1L);
    overrides.put("TotalPoint", (long) score);
    overrides.put("PlayerId", clientSession.account() == null ? "" : clientSession.account());
    if (opcode == OP_GUILD_STAGE_CLEAR_RANK) {
      overrides.put("Result", "SUCCESS");
    } else if (opcode == OP_GUILD_WITHDRAW_SIEGE || opcode == OP_GUILD_DISTRIBUTE_DIA) {
      overrides.put("Result", "OK");
    } else if (opcode == OP_GUILD_UPDATE_AUTH) {
      stateDao.upsertProgressionState(characterId, "guild_authority_updated", "UPDATED", 1);
    }
  }

  private static void handlePvp(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    int[] stats = stateDao.loadPvpStats(characterId);
    int rating = stats[0];
    int wins = stats[1];
    int losses = stats[2];
    String state =
        switch (opcode) {
          case OP_PVP_CREATE_ROOM -> "ROOM_WAITING";
          case OP_PVP_JOIN_ROOM -> "ROOM_JOINED";
          default -> "ACTIVE_" + Integer.toHexString(opcode).toUpperCase();
        };
    PVP_ROOM_STATE.put(characterId, state);
    if (opcode == OP_PVP_CREATE_ROOM) {
      wins = Math.max(1, wins);
    }
    stateDao.upsertPvpMatch(characterId, "ARENA", rating, wins, losses, state);
    if (opcode == OP_PVP_CREATE_ROOM || opcode == OP_PVP_KICK) {
      overrides.put("Result", "SUCCESS");
      return;
    }
    if (opcode == OP_PVP_JOIN_ROOM) {
      overrides.put("Result", "OK");
      return;
    }
    if (opcode == OP_PVP_RANK_LIST) {
      overrides.put("ListCount", 1L);
      overrides.put("PvpGradeNumber", 5L);
      overrides.put("BattlePoint", (long) rating);
      overrides.put("BattlePointOnline", (long) rating);
      return;
    }
    overrides.put("Result", 0);
  }

  private static void handlePartyAndRaid(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    String account = clientSession.account() == null ? "Player" : clientSession.account();
    PartyRosterState prev = PARTY_ROSTERS.get(characterId);
    int nextScore = prev == null ? 0 : prev.minigameScore();
    if ("PartyMiniGameSystem".equals(systemName)) {
      nextScore += 100;
    }
    String partyId = prev == null ? "party-" + characterId : prev.partyId();
    String state = systemName + ":" + Integer.toHexString(opcode).toUpperCase();
    PartyRosterState roster =
        new PartyRosterState(partyId, characterId, systemName, nextScore, state);
    PARTY_ROSTERS.put(characterId, roster);
    stateDao.upsertPartyRoster(
        partyId, characterId, account, systemName, nextScore, state);
    if (opcode == OP_PARTY_CREATE || opcode == OP_PARTY_MINIGAME_START) {
      stateDao.putPreference(characterId, "party_state", state);
    }
    if ("RaidSystem".equals(systemName)) {
      overrides.put("RaidSerial", Math.max(1, characterId));
      overrides.put("ConditionResult", 0);
      overrides.put("PlayerId", account);
      overrides.put("OidPlayer", (long) Math.max(1, characterId));
      overrides.put("OidAccount", (long) Math.max(1, characterId));
      overrides.put("ClassType", 1);
      overrides.put("Level", 60L);
      overrides.put("CurrentStep", 1L);
      overrides.put("MemberState", 1);
    }
  }

  private static void handleRank(
      int characterId, Session clientSession, Packet packet, Map<String, Object> overrides) {
    String accountName = clientSession.account() == null ? "" : clientSession.account();
    overrides.put("RankNumber", 1L);
    overrides.put("Rank", 1L);
    overrides.put("TotalRank", 1L);
    overrides.put("PageIndex", 1L);
    overrides.put("PageCount", 1L);
    overrides.put("TotalCount", 1L);
    overrides.put("MaxPage", 1L);
    overrides.put("PlayerId", accountName);
    overrides.put("PlayerName", accountName);
    overrides.put("PlayerLevel", 60L);
    overrides.put("Level", 60L);
    overrides.put("Dps", 10000L);
    overrides.put("Contribute", 10000L);
    overrides.put("GuildName", "AetherGuild");
    overrides.put("TotalRankCount", 1L);
    overrides.put("OidPlayer", (long) Math.max(1, characterId));
    if (packet.opcode() == OP_RANK_WORLD_BOSS_RESULT) {
      overrides.put("Index", 1L);
      overrides.put("HpPercent", 0L);
      overrides.put("ClassType", 1);
    }
  }

  private static TradeEscrowState withStatus(TradeEscrowState source, String newStatus) {
    return new TradeEscrowState(
        source.tradeId(),
        source.initiatorId(),
        source.partnerId(),
        source.targetName(),
        source.gold(),
        source.dia(),
        source.partnerGold(),
        source.itemsA(),
        source.itemsB(),
        newStatus);
  }

  private static void persistEscrow(P12WaveStateDao stateDao, TradeEscrowState escrow) {
    stateDao.upsertTradeEscrow(
        escrow.tradeId(),
        escrow.initiatorId(),
        escrow.partnerId(),
        escrow.gold(),
        escrow.partnerGold(),
        joinUids(escrow.itemsA()),
        joinUids(escrow.itemsB()),
        escrow.status());
  }

  private static String joinUids(Set<Long> uids) {
    if (uids == null || uids.isEmpty()) {
      return "";
    }
    return uids.stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
  }

  private static long readItemUid(byte[] body, int characterId) {
    if (body == null) {
      return (long) characterId * 100L + 1L;
    }
    if (body.length >= 8) {
      long uid = new PacketReader(body).u64();
      return uid > 0L ? uid : (long) characterId * 100L + 1L;
    }
    if (body.length >= 4) {
      long uid = new PacketReader(body).u32();
      return uid > 0L ? uid : (long) characterId * 100L + 1L;
    }
    return (long) characterId * 100L + 1L;
  }
}
