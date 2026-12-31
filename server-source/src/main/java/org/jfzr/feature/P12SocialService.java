/* 【模块职责】为本地社交与交易分发会话请求，交易需双方确认且封单与库存一致。
 * 【上游入口与下游输出】0xFDC8 建单、0xD57C 锁定、0x5005 经 P12StockSaveBridge 成交或拒绝。
 * 【线程模型与不变量】按交易号原子变更内存状态，主库结算需再次比对持久化锁单；重启不复用交易号。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动交易状态机后运行 ZenithLedgerRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import static org.jfzr.feature.TradeEscrowBook.QUANTITIES;

import static org.jfzr.feature.TradeEscrowBook.TRADES_BY_ID;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.economy.zenith.TradeWire;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.social.community.FriendPushBridge;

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
  private static final int OP_GUILD_EXPED_TOP_RECORD = 0xD65A;
  public static final int OP_GUILD_STAGE_CLEAR_RANK = 0x7C10;
  public static final int OP_GUILD_WITHDRAW_SIEGE = 0x47C9;
  public static final int OP_GUILD_DISTRIBUTE_DIA = 0xDABA;
  public static final int OP_GUILD_UPDATE_AUTH = 0xCA1A;

  public static final int OP_PVP_CREATE_ROOM = 0xD178;
  public static final int OP_PVP_JOIN_ROOM = 0x37D6;
  public static final int OP_PVP_KICK = 0x1073;
  public static final int OP_PVP_RANK_LIST = 0x6897;
  public static final int OP_RANK_WORLD_BOSS_RESULT = 0xB010;

  private P12SocialService() {}

  public record OnlineCharacterPresence(
      int characterId,
      String channelId,
      String channelName,
      String currentStageId,
      int currentStageHash,
      boolean inParty,
      int pvpGradeNumber) {
    public OnlineCharacterPresence {
      channelId = channelId == null ? "" : channelId;
      channelName = channelName == null ? "" : channelName;
      currentStageId = currentStageId == null ? "" : currentStageId;
    }
  }

  public interface SocialPresenceLookup {
    Optional<OnlineCharacterPresence> findOnlineCharacter(int characterId);

    boolean isAccountOnline(long accountId);
  }

  public interface SocialPacketPusher {
    void pushToCharacter(int characterId, int opcode, byte[] payload);

    void pushToAccount(long accountId, int opcode, byte[] payload);
  }

  private static final SocialPresenceLookup NOOP_PRESENCE = new SocialPresenceLookup() {
    @Override
    public Optional<OnlineCharacterPresence> findOnlineCharacter(int characterId) {
      return Optional.empty();
    }

    @Override
    public boolean isAccountOnline(long accountId) {
      return false;
    }
  };

  private static final SocialPacketPusher NOOP_PUSHER = new SocialPacketPusher() {
    @Override
    public void pushToCharacter(int characterId, int opcode, byte[] payload) {}

    @Override
    public void pushToAccount(long accountId, int opcode, byte[] payload) {}
  };

  private static volatile SocialPresenceLookup socialPresenceLookup = NOOP_PRESENCE;
  private static volatile SocialPacketPusher socialPacketPusher = NOOP_PUSHER;

  public static void setSocialPresenceLookup(SocialPresenceLookup lookup) {
    socialPresenceLookup = lookup == null ? NOOP_PRESENCE : lookup;
  }

  public static void setSocialPacketPusher(SocialPacketPusher pusher) {
    socialPacketPusher = pusher == null ? NOOP_PUSHER : pusher;
  }

  public static SocialPresenceLookup socialPresenceLookup() {
    return socialPresenceLookup;
  }

  public static SocialPacketPusher socialPacketPusher() {
    return socialPacketPusher;
  }

  public static boolean hasSocialPacketPusher() {
    return socialPacketPusher != NOOP_PUSHER;
  }

  public static void onCharacterOnline(P12WaveStateDao dao, Session session) {
    FriendPushBridge.onCharacterOnline(dao, session);
  }

  public record TradeEscrowState(String tradeId, int initiatorId, int partnerId, String targetName,
      long gold, long dia, long partnerGold, long partnerDia, Set<Long> itemsA, Set<Long> itemsB,
      String status) {
    public TradeEscrowState(String tradeId, int initiatorId, int partnerId, String targetName,
        long gold, long dia, long partnerGold, Set<Long> itemsA, Set<Long> itemsB, String status) {
      this(tradeId, initiatorId, partnerId, targetName, gold, dia, partnerGold, 0L, itemsA, itemsB,
          status);
    }
  }

  public record
      PartyRosterState(String partyId, int leaderId, String mode, int minigameScore, String status) {}

  public static void handleWave3(P12WaveStateDao stateDao, int characterId, Session clientSession,
      String systemName, Packet packet, Map<String, Object> overrides) {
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
      handlePvp(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("PartySystem".equals(systemName) || "PartyMiniGameSystem".equals(systemName)
        || "RaidSystem".equals(systemName)) {
      PartyAndRankActivity.handlePartyAndRaid(stateDao, characterId, clientSession, systemName, packet, overrides);
      return;
    }
    if ("RankSystem".equals(systemName)) {
      PartyAndRankActivity.handleRank(stateDao, characterId, clientSession, packet, overrides);
    }
  }

  public static TradeEscrowState currentTrade(int characterId) {
    return TradeEscrowBook.currentTrade(characterId);
  }

  public static PartyRosterState currentPartyRoster(int characterId) {
    return PartyAndRankActivity.currentPartyRoster(characterId);
  }

  /**
   * Registers partner-side escrow assets for bilateral two-party trade testing and live swap.
   * Rejects any UID overlapping with Party A's escrowed items.
   */
  public static boolean registerPartnerEscrow(P12WaveStateDao stateDao, int initiatorId,
      int partnerId, long partnerGold, Set<Long> partnerItems) {
    return TradeEscrowBook.registerPartnerEscrow(stateDao, initiatorId, partnerId, partnerGold, partnerItems);
  }

  private static void handleTrade(P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    String actorName = clientSession.account() == null ? "Player" : clientSession.account();
    boolean live = clientSession.channel() != null && P12StockSaveBridge.isEnabled();
    if (live) {
      packet = TradeWire.decode(clientSession, packet);
      actorName = P12StockSaveBridge.resolveCharacterName(stateDao, characterId);
      if (packet == null || actorName.isBlank()
          || !P12StockSaveBridge.hasStockOwner(stateDao, characterId)) {
        overrides.put("Result", 1);
        return;
      }
      delegateLiveTrade(stateDao, characterId, actorName, opcode, packet.body(), overrides);
      return;
    }
    int partyId = TradeEscrowBook.resolvePartyId(characterId, actorName);
    if (opcode == OP_TRADE_BEGIN) {
      TradeOfferEdits.handleTradeBegin(stateDao, partyId, actorName, packet.body(), overrides);
      return;
    }
    String tradeId = TradeEscrowBook.resolveTradeIdForSession(stateDao, partyId, actorName);
    if (opcode == OP_TRADE_ANSWER) {
      TradeOfferEdits.handleTradeAnswer(stateDao, partyId, tradeId, packet.body(), overrides);
      return;
    }
    if (opcode == OP_TRADE_PUT_ITEM) {
      boolean strict = P12StockSaveBridge.hasStockOwner(stateDao, partyId);
      handleTradePutItem(stateDao, partyId, tradeId, packet.body(), strict, overrides);
      return;
    }
    if (opcode == OP_TRADE_PUT_GOLD) {
      TradeOfferEdits.handleTradePutGold(stateDao, partyId, tradeId, packet.body(), overrides);
      return;
    }
    boolean strict = P12StockSaveBridge.hasStockOwner(stateDao, partyId);
    TradeSettlements.handleTradeConfirmOrCancel(
        stateDao, actorName, tradeId, opcode, partyId, strict, packet.body(), overrides);
  }

  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(P12SocialService.class);

  public static org.jfzr.economy.TradeTransactionService tradeService(org.jfzr.data.Database db) {
    return socialPresenceLookup == NOOP_PRESENCE
        ? new org.jfzr.economy.TradeTransactionService(db)
        : new org.jfzr.economy.TradeTransactionService(db, P12SocialService::validateSameTownPresence);
  }

  private static void validateSameTownPresence(long initiatorId, long targetId) {
    SocialPresenceLookup lookup = socialPresenceLookup;
    if (lookup == NOOP_PRESENCE) {
      return;
    }
    if (initiatorId <= 0L || targetId <= 0L
        || initiatorId > Integer.MAX_VALUE || targetId > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid trade presence participant");
    }
    Optional<OnlineCharacterPresence> initiator = lookup.findOnlineCharacter((int) initiatorId);
    Optional<OnlineCharacterPresence> target = lookup.findOnlineCharacter((int) targetId);
    if (initiator == null || target == null || initiator.isEmpty() || target.isEmpty()) {
      throw new IllegalArgumentException("Trade participant is offline");
    }
    OnlineCharacterPresence initPresence = initiator.get();
    OnlineCharacterPresence targetPresence = target.get();
    if (initPresence.currentStageId().isBlank()
        || !initPresence.currentStageId().equals(targetPresence.currentStageId())
        || !initPresence.channelId().equals(targetPresence.channelId())) {
      throw new IllegalArgumentException("Trade target is not in same channel and town");
    }
  }

  public static void onCharacterDisconnect(org.jfzr.data.Database db, long characterId) {
    if (characterId <= 0L) {
      return;
    }
    if (TradeEscrowBook.cancelInMemoryForCharacter(characterId)) {
      log.info("[trade] disconnect cleared in-memory escrow char={}", characterId);
    }
    if (db == null) {
      return;
    }
    try {
      var cancelled = tradeService(db).cancelActiveTradeForCharacter(characterId);
      if (cancelled != null) {
        log.info("[trade] disconnect rolled back trade={} char={} status={}",
            cancelled.tradeId(), characterId, cancelled.status());
      }
    } catch (Exception failure) {
      log.warn("[trade] disconnect cancel failed char={}: {}", characterId, failure.getMessage());
    }
    FriendPushBridge.onCharacterDisconnect(db, characterId);
  }

  /**
   * Idempotent mentor auto-graduation hook for character level-up.
   *
   * <p>External integration point (outside FriendSystem boundary): invoke from
   * {@code CharacterProgressionDao} (after committing {@code game_character.level} update) or its
   * level-up caller ({@code MonsterExperienceSync} / progression service) when
   * {@code newLevel >= 60}.
   */
  public static boolean onApprenticeLevelUp(
      P12WaveStateDao stateDao, long apprenticeId, int currentLevel) {
    return P12FriendMentorService.onApprenticeLevelUp(stateDao, apprenticeId, currentLevel);
  }

  /**
   * Idempotent mentor milestone and auto-graduation hook for party stage clears.
   *
   * <p>External integration point (outside FriendSystem boundary): invoke from stage clear
   * settlement ({@code StageWaveRuntime} / {@code P12CombatStageService}) after committing clear
   * results, passing online party character IDs and a unique stage instance {@code clearKey}.
   *
   * @return number of active mentor-apprentice pairs actually advanced for this {@code clearKey}
   */
  public static int onPartyStageCleared(
      P12WaveStateDao stateDao,
      Collection<Long> memberCharacterIds,
      int pointsDelta,
      String clearKey) {
    return P12FriendMentorService.onPartyStageCleared(
        stateDao, memberCharacterIds, pointsDelta, clearKey);
  }

  // Normal currency/item business starts after the transport decoded its request.
  public static void delegateLiveTrade(P12WaveStateDao stateDao, int characterId, String actorName,
      int opcode, byte[] body, Map<String, Object> overrides) {
    var service = tradeService(stateDao.database());
    try {
      dispatchLiveTradeOp(service, characterId, actorName, opcode, body, overrides);
    } catch (Exception failure) {
      log.warn("[trade] live op=0x{} char={} rejected: {}", Integer.toHexString(opcode), characterId,
          failure.getMessage());
      overrides.put("Result", 1);
    }
  }

  private static void dispatchLiveTradeOp(org.jfzr.economy.TradeTransactionService service,
      int characterId, String actorName, int opcode, byte[] body, Map<String, Object> overrides)
      throws Exception {
    if (opcode == OP_TRADE_BEGIN) {
      String target = P12WireDecoders.tryReadWideStringAt(body, 0);
      var session = service.beginTrade(characterId, target.isEmpty() ? "Partner" : target);
      overrides.put("Requester", actorName);
      overrides.put("Target", session.targetName());
      return;
    }
    String tradeId = resolveActiveLiveTradeId(service, characterId, actorName);
    if (tradeId == null) {
      overrides.put("Result", 1);
      return;
    }
    if (opcode == OP_TRADE_ANSWER) {
      int answer = body != null && body.length >= 4 ? P12WireDecoders.readIntAt(body, 0) : 0;
      service.answerTrade(characterId, tradeId, answer == 0);
      return;
    }
    if (opcode == OP_TRADE_PUT_ITEM && body != null && body.length == 16) {
      int tab = P12WireDecoders.readIntAt(body, 4);
      int slot = P12WireDecoders.readIntAt(body, 8);
      int qty = P12WireDecoders.readIntAt(body, 12);
      service.putItem(characterId, tradeId, tab, slot, qty, 0L);
      return;
    }
    if (opcode == OP_TRADE_PUT_GOLD) {
      long gold = body != null && body.length >= 4 ? new PacketReader(body).u32() : 0L;
      long dia = readSecondU32(body);
      int safeGold = Math.toIntExact(gold);
      int safeDia = Math.toIntExact(dia);
      service.putCurrencyOffer(characterId, tradeId, safeGold, safeDia);
      overrides.put("Gold", safeGold);
      overrides.put("Dia", safeDia);
      return;
    }
    handleLiveTradeFinalize(service, characterId, actorName, tradeId, opcode, body, overrides);
  }

  private static void handleLiveTradeFinalize(org.jfzr.economy.TradeTransactionService service,
      int characterId, String actorName, String tradeId, int opcode, byte[] body,
      Map<String, Object> overrides) throws Exception {
    if (opcode == OP_TRADE_FIRST_CONFIRM) {
      Integer expectedVersion = parseOptionalExpectedVersion(body);
      if (expectedVersion != null) {
        service.firstConfirm(characterId, tradeId, expectedVersion);
      } else {
        service.firstConfirm(characterId, tradeId);
      }
      overrides.put("Confirmer", actorName);
      return;
    }
    if (opcode == OP_TRADE_SECOND_CONFIRM) {
      Integer expectedVersion = parseOptionalExpectedVersion(body);
      var settled = expectedVersion != null
          ? service.secondConfirmAndSettle(characterId, tradeId, expectedVersion)
          : service.secondConfirmAndSettle(characterId, tradeId);
      overrides.put("Confirmer", actorName);
      overrides.put("DiaFee", Math.toIntExact(settled.diaFee()));
      overrides.put("Result", 0);
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      return;
    }
    if (opcode == OP_TRADE_CANCEL) {
      service.cancelTrade(characterId, tradeId);
      return;
    }
    overrides.put("Result", 1);
  }

  static Integer parseOptionalExpectedVersion(byte[] body) {
    if (body == null || body.length == 0) {
      return null;
    }
    if (body.length != 4) {
      throw new IllegalArgumentException("Invalid trade confirm payload length: " + body.length);
    }
    long raw = new PacketReader(body).u32();
    if (raw > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid expected trade version: " + raw);
    }
    return (int) raw;
  }

  private static String resolveActiveLiveTradeId(org.jfzr.economy.TradeTransactionService service,
      int characterId, String actorName) throws Exception {
    var active = service.getActiveTradeForCharacter(characterId);
    if (active != null) {
      return active.tradeId();
    }
    var pending = service.findPendingInviteForTarget(actorName);
    return pending == null ? null : pending.tradeId();
  }

  private static long readSecondU32(byte[] body) {
    if (body == null || body.length < 8) {
      return 0L;
    }
    PacketReader reader = new PacketReader(body);
    reader.u32();
    return reader.u32();
  }

  private static void handleTradePutItem(P12WaveStateDao stateDao, int partyId, String tradeId,
      byte[] body, boolean strict, Map<String, Object> overrides) {
    long itemUid = readItemUid(stateDao, body, partyId, strict);
    if (itemUid <= 0L || tradeId == null || tradeId.isEmpty()) {
      overrides.put("Result", 1);
      return;
    }
    TradeEscrowState[] snapshot = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(tradeId, (id, existing) -> {
      boolean isParticipant = partyId == existing.initiatorId()
          || (existing.partnerId() > 0 && partyId == existing.partnerId());
      boolean editable = "OPEN".equals(existing.status()) || "ESCROW".equals(existing.status());
      if (!isParticipant || !editable) {
        overrides.put("Result", 1);
        return existing;
      }
      boolean isPartner = existing.partnerId() != 0 && partyId == existing.partnerId();
      if ((isPartner && existing.itemsA().contains(itemUid))
          || (!isPartner && existing.itemsB().contains(itemUid))) {
        overrides.put("Result", 1);
        return existing;
      }
      if (strict) {
        int quantity = P12WireDecoders.readIntAt(body, 12);
        QUANTITIES.computeIfAbsent(id, unused -> new ConcurrentHashMap<>()).put(itemUid, quantity);
      }
      TradeEscrowState updated = TradeOfferEdits.appendEscrowItem(existing, isPartner, itemUid);
      snapshot[0] = updated;
      return updated;
    });
    if (snapshot[0] == null) {
      overrides.putIfAbsent("Result", 1);
      return;
    }
    TradeEscrowBook.persistEscrow(stateDao, snapshot[0]);
  }

  private static void handleGuild(P12WaveStateDao stateDao, int characterId, Session clientSession,
      String systemName, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if ("GuildExpeditionSystem".equals(systemName)
        || org.jfzr.pvp.GuildExpeditionService.supports(opcode) || opcode == OP_GUILD_COMP_RECORD
        || opcode == OP_GUILD_STAGE_CLEAR_RANK || opcode == OP_GUILD_WITHDRAW_SIEGE
        || opcode == OP_GUILD_DISTRIBUTE_DIA || opcode == OP_GUILD_UPDATE_AUTH) {
      org.jfzr.pvp.GuildExpeditionService.handlePacket(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    overrides.put("OidGuild", (long) Math.max(0, characterId));
    overrides.put("PlayerId", clientSession.account() == null ? "" : clientSession.account());
    overrides.put("RatingPoint", 0);
    overrides.put("TotalPoint", 0L);
  }

  private static void handlePvp(P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (!org.jfzr.pvp.PvpMatchService.supports(packet.opcode())) {
      overrides.put("Result", 1);
      return;
    }
    org.jfzr.pvp.PvpMatchService.handlePacket(stateDao, characterId, clientSession, packet, overrides);
  }

  private static long readItemUid(
      P12WaveStateDao stateDao, byte[] body, int characterId, boolean strict) {
    if (strict) {
      if (body == null || body.length != 16 || P12WireDecoders.readIntAt(body, 12) <= 0) {
        return -1;
      }
      int tab = P12WireDecoders.readIntAt(body, 4);
      int slot = P12WireDecoders.readIntAt(body, 8);
      if (tab < 0 || tab > 65535 || slot < 0 || slot > 4095) {
        return -1;
      }
      return P12StockSaveBridge.resolveStockItemUidBySlot(stateDao, characterId, tab, slot);
    }
    // Isolated compatibility mode without any stock owner has no inventory to mutate.
    if (body == null) {
      return (long) characterId * 100L + 1L;
    }
    if (body.length >= 16) {
      int itemTab = P12WireDecoders.readIntAt(body, 4) & 0xFFFF;
      int itemSlot = P12WireDecoders.readIntAt(body, 8) & 0xFFFF;
      long stockUid =
          P12StockSaveBridge.resolveStockItemUidBySlot(stateDao, characterId, itemTab, itemSlot);
      if (stockUid > 0L) {
        return stockUid;
      }
      return (((long) Math.max(1, characterId)) << 32) | (((long) itemTab) << 16)
          | Integer.toUnsignedLong(itemSlot);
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
