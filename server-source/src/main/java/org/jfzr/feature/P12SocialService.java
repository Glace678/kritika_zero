/* 【模块职责】为本地社交与交易分发会话请求，交易需双方确认且封单与库存一致。
 * 【上游入口与下游输出】0xFDC8 建单、0xD57C 锁定、0x5005 经 P12StockSaveBridge 成交或拒绝。
 * 【线程模型与不变量】按交易号原子变更内存状态，主库结算需再次比对持久化锁单；重启不复用交易号。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动交易状态机后运行 ZenithLedgerRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.UUID;
import org.jfzr.economy.zenith.TradeWire;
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

  private static final ConcurrentHashMap<String, TradeEscrowState> TRADES_BY_ID =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> CHAR_TO_TRADE =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, String> PENDING_BY_TARGET =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, String> PVP_ROOM_STATE =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, PartyRosterState> PARTY_ROSTERS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, Integer> FIRST_APPROVER = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, ConcurrentHashMap<Long, Integer>> QUANTITIES =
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
      long partnerDia,
      Set<Long> itemsA,
      Set<Long> itemsB,
      String status) {
    public TradeEscrowState(
        String tradeId,
        int initiatorId,
        int partnerId,
        String targetName,
        long gold,
        long dia,
        long partnerGold,
        Set<Long> itemsA,
        Set<Long> itemsB,
        String status) {
      this(
          tradeId,
          initiatorId,
          partnerId,
          targetName,
          gold,
          dia,
          partnerGold,
          0L,
          itemsA,
          itemsB,
          status);
    }
  }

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
      handlePvp(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("PartySystem".equals(systemName)
        || "PartyMiniGameSystem".equals(systemName)
        || "RaidSystem".equals(systemName)) {
      handlePartyAndRaid(stateDao, characterId, clientSession, systemName, packet, overrides);
      return;
    }
    if ("RankSystem".equals(systemName)) {
      handleRank(stateDao, characterId, clientSession, packet, overrides);
    }
  }

  public static TradeEscrowState currentTrade(int characterId) {
    String tradeId = CHAR_TO_TRADE.get(characterId);
    return tradeId == null ? null : TRADES_BY_ID.get(tradeId);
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
    String tradeId = CHAR_TO_TRADE.get(initiatorId);
    if (tradeId == null || partnerItems == null || partnerGold < 0L) {
      return false;
    }
    Set<Long> copyB = Set.copyOf(partnerItems);
    TradeEscrowState[] accepted = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(
        tradeId,
        (id, existing) -> {
          for (Long uid : copyB) {
            if (existing.itemsA().contains(uid)) {
              return existing;
            }
          }
          TradeEscrowState updated =
              new TradeEscrowState(
                  existing.tradeId(),
                  existing.initiatorId(),
                  partnerId,
                  existing.targetName(),
                  existing.gold(),
                  existing.dia(),
                  partnerGold,
                  existing.partnerDia(),
                  existing.itemsA(),
                  copyB,
                  "ESCROW");
          accepted[0] = updated;
          return updated;
        });
    if (accepted[0] == null) {
      return false;
    }
    if (partnerId > 0) {
      CHAR_TO_TRADE.put(partnerId, tradeId);
    }
    persistEscrow(stateDao, accepted[0]);
    return true;
  }

  private static void storeTrade(TradeEscrowState escrow) {
    TRADES_BY_ID.put(escrow.tradeId(), escrow);
    if (escrow.initiatorId() > 0) {
      CHAR_TO_TRADE.put(escrow.initiatorId(), escrow.tradeId());
    }
    if (escrow.partnerId() > 0) {
      CHAR_TO_TRADE.put(escrow.partnerId(), escrow.tradeId());
    }
  }

  private static void removeTradeIndex(TradeEscrowState escrow) {
    FIRST_APPROVER.remove(escrow.tradeId());
    QUANTITIES.remove(escrow.tradeId());
    if (escrow.initiatorId() > 0) {
      CHAR_TO_TRADE.remove(escrow.initiatorId(), escrow.tradeId());
    }
    if (escrow.partnerId() > 0) {
      CHAR_TO_TRADE.remove(escrow.partnerId(), escrow.tradeId());
    }
    if (escrow.targetName() != null && !escrow.targetName().isEmpty()) {
      PENDING_BY_TARGET.remove(escrow.targetName(), escrow.tradeId());
    }
  }

  private static void removeTrade(TradeEscrowState escrow) {
    TRADES_BY_ID.remove(escrow.tradeId(), escrow);
    removeTradeIndex(escrow);
  }

  private static int resolvePartyId(int characterId, String actorName) {
    if (characterId > 0) {
      return characterId;
    }
    return Math.max(1, actorName.hashCode() & 0x7FFFFFFF);
  }

  private static String resolveTradeIdForSession(
      P12WaveStateDao stateDao, int partyId, String actorName) {
    String directId = CHAR_TO_TRADE.get(partyId);
    if (directId != null && TRADES_BY_ID.containsKey(directId)) {
      return directId;
    }
    String matchedKey = findPendingTargetKey(stateDao, partyId, actorName);
    String pendingId = matchedKey == null ? null : PENDING_BY_TARGET.get(matchedKey);
    if (pendingId != null) {
      TradeEscrowState[] joinedHolder = new TradeEscrowState[1];
      TRADES_BY_ID.computeIfPresent(
          pendingId,
          (id, invited) -> {
            if (invited.initiatorId() == partyId || invited.partnerId() != 0
                || "LOCKED".equals(invited.status())) {
              return invited;
            }
            TradeEscrowState joined =
                new TradeEscrowState(
                    invited.tradeId(),
                    invited.initiatorId(),
                    partyId,
                    invited.targetName(),
                    invited.gold(),
                    invited.dia(),
                    invited.partnerGold(),
                    invited.partnerDia(),
                    invited.itemsA(),
                    invited.itemsB(),
                    invited.status());
            joinedHolder[0] = joined;
            return joined;
          });
      if (joinedHolder[0] != null) {
        PENDING_BY_TARGET.remove(matchedKey, pendingId);
        CHAR_TO_TRADE.put(partyId, pendingId);
        return pendingId;
      }
    }
    String soloId = "tr-" + partyId;
    TradeEscrowState created =
        new TradeEscrowState(
            soloId, partyId, 0, "Partner", 0L, 0L, 0L, Set.of(), Set.of(), "OPEN");
    storeTrade(created);
    return soloId;
  }

  private static String findPendingTargetKey(
      P12WaveStateDao stateDao, int partyId, String actorName) {
    if (actorName != null && !actorName.isEmpty() && PENDING_BY_TARGET.containsKey(actorName)) {
      return actorName;
    }
    String charName = P12StockSaveBridge.resolveCharacterName(stateDao, partyId);
    if (!charName.isEmpty() && PENDING_BY_TARGET.containsKey(charName)) {
      return charName;
    }
    return null;
  }

  private static void handleTrade(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    String actorName = clientSession.account() == null ? "Player" : clientSession.account();
    boolean live = clientSession.channel() != null && P12StockSaveBridge.isEnabled();
    if (live) {
      packet = TradeWire.decode(clientSession, packet);
      actorName = P12StockSaveBridge.resolveCharacterName(stateDao, characterId);
      if (packet == null || actorName.isBlank() || !P12StockSaveBridge.hasStockOwner(stateDao, characterId)) {
        overrides.put("Result", 1);
        return;
      }
      delegateLiveTrade(stateDao, characterId, actorName, opcode, packet.body(), overrides);
      return;
    }
    int partyId = resolvePartyId(characterId, actorName);
    if (opcode == OP_TRADE_BEGIN) {
      handleTradeBegin(stateDao, partyId, actorName, packet.body(), overrides);
      return;
    }
    if (live && currentTrade(partyId) == null
        && (opcode != OP_TRADE_ANSWER || !PENDING_BY_TARGET.containsKey(actorName))) {
      overrides.put("Result", 1);
      return;
    }
    String tradeId = resolveTradeIdForSession(stateDao, partyId, actorName);
    if (opcode == OP_TRADE_ANSWER) {
      handleTradeAnswer(stateDao, tradeId, packet.body());
      return;
    }
    if (opcode == OP_TRADE_PUT_ITEM) {
      boolean strict = live || P12StockSaveBridge.hasStockOwner(stateDao, partyId);
      handleTradePutItem(stateDao, partyId, tradeId, packet.body(), strict, overrides);
      return;
    }
    if (opcode == OP_TRADE_PUT_GOLD) {
      handleTradePutGold(stateDao, partyId, tradeId, packet.body(), overrides);
      return;
    }
    boolean strict = live || P12StockSaveBridge.hasStockOwner(stateDao, partyId);
    handleTradeConfirmOrCancel(stateDao, actorName, tradeId, opcode, partyId, strict, overrides);
  }

  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(P12SocialService.class);

  public static org.jfzr.economy.TradeTransactionService tradeService(org.jfzr.data.Database db) {
    return new org.jfzr.economy.TradeTransactionService(db);
  }

  private static void delegateLiveTrade(
      P12WaveStateDao stateDao,
      int characterId,
      String actorName,
      int opcode,
      byte[] body,
      Map<String, Object> overrides) {
    var service = tradeService(stateDao.database());
    try {
      dispatchLiveTradeOp(service, characterId, actorName, opcode, body, overrides);
    } catch (Exception failure) {
      log.warn("[trade] live op=0x{} char={} rejected: {}", Integer.toHexString(opcode), characterId, failure.getMessage());
      overrides.put("Result", 1);
    }
  }

  private static void dispatchLiveTradeOp(
      org.jfzr.economy.TradeTransactionService service,
      int characterId,
      String actorName,
      int opcode,
      byte[] body,
      Map<String, Object> overrides)
      throws Exception {
    if (opcode == OP_TRADE_BEGIN) {
      String target = P12FriendMentorService.tryReadWideStringAt(body, 0);
      var session = service.beginTrade(characterId, target.isEmpty() ? "Partner" : target);
      PENDING_BY_TARGET.put(session.targetName(), session.tradeId());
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
      int answer = body != null && body.length >= 4 ? P12FriendMentorService.readIntAt(body, 0) : 0;
      var updated = service.answerTrade(characterId, tradeId, answer == 0);
      PENDING_BY_TARGET.remove(updated.targetName(), tradeId);
      return;
    }
    if (opcode == OP_TRADE_PUT_ITEM && body != null && body.length == 16) {
      int tab = P12FriendMentorService.readIntAt(body, 4);
      int slot = P12FriendMentorService.readIntAt(body, 8);
      int qty = P12FriendMentorService.readIntAt(body, 12);
      service.putItem(characterId, tradeId, tab, slot, qty, 0L);
      return;
    }
    if (opcode == OP_TRADE_PUT_GOLD) {
      long gold = body != null && body.length >= 4 ? new PacketReader(body).u32() : 0L;
      long dia = readSecondU32(body);
      service.putCurrency(characterId, tradeId, "GOLD", gold);
      service.putCurrency(characterId, tradeId, "DIA", dia);
      overrides.put("Gold", (int) gold);
      overrides.put("Dia", (int) dia);
      return;
    }
    handleLiveTradeFinalize(service, characterId, actorName, tradeId, opcode, overrides);
  }

  private static void handleLiveTradeFinalize(
      org.jfzr.economy.TradeTransactionService service,
      int characterId,
      String actorName,
      String tradeId,
      int opcode,
      Map<String, Object> overrides)
      throws Exception {
    if (opcode == OP_TRADE_FIRST_CONFIRM) {
      service.firstConfirm(characterId, tradeId);
      overrides.put("Confirmer", actorName);
      return;
    }
    if (opcode == OP_TRADE_SECOND_CONFIRM) {
      var settled = service.secondConfirmAndSettle(characterId, tradeId);
      overrides.put("Confirmer", actorName);
      overrides.put("DiaFee", (int) settled.diaFee());
      overrides.put("Result", 0);
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      return;
    }
    if (opcode == OP_TRADE_CANCEL) {
      var cancelled = service.cancelTrade(characterId, tradeId);
      PENDING_BY_TARGET.remove(cancelled.targetName(), tradeId);
      return;
    }
    overrides.put("Result", 1);
  }

  private static String resolveActiveLiveTradeId(
      org.jfzr.economy.TradeTransactionService service, int characterId, String actorName)
      throws Exception {
    var active = service.getActiveTradeForCharacter(characterId);
    if (active != null) {
      return active.tradeId();
    }
    return PENDING_BY_TARGET.get(actorName);
  }

  private static long readSecondU32(byte[] body) {
    if (body == null || body.length < 8) {
      return 0L;
    }
    PacketReader reader = new PacketReader(body);
    reader.u32();
    return reader.u32();
  }

  private static void handleTradeBegin(
      P12WaveStateDao stateDao,
      int partyId,
      String actorName,
      byte[] body,
      Map<String, Object> overrides) {
    TradeEscrowState previous = currentTrade(partyId);
    if (previous != null) {
      removeTrade(previous);
    }
    String target = P12FriendMentorService.tryReadWideStringAt(body, 0);
    String safeTarget = target.isEmpty() ? "Partner" : target;
    String tradeId = "tr-" + partyId + "-" + UUID.randomUUID();
    TradeEscrowState escrow =
        new TradeEscrowState(
            tradeId, partyId, 0, safeTarget, 0L, 0L, 0L, 0L, Set.of(), Set.of(), "OPEN");
    storeTrade(escrow);
    PENDING_BY_TARGET.put(safeTarget, tradeId);
    persistEscrow(stateDao, escrow);
    overrides.put("Requester", actorName);
    overrides.put("Target", safeTarget);
  }

  private static void handleTradeAnswer(
      P12WaveStateDao stateDao, String tradeId, byte[] body) {
    int answerResult =
        body != null && body.length >= 4 ? P12FriendMentorService.readIntAt(body, 0) : 0;
    TradeEscrowState[] snapshot = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(
        tradeId,
        (id, existing) -> {
          if ("LOCKED".equals(existing.status())) {
            return existing;
          }
          if (answerResult != 0) {
            removeTradeIndex(existing);
            snapshot[0] = withStatus(existing, "ROLLED_BACK");
            return null;
          }
          TradeEscrowState opened = withStatus(existing, "OPEN");
          snapshot[0] = opened;
          return opened;
        });
    if (snapshot[0] != null) {
      persistEscrow(stateDao, snapshot[0]);
    }
  }

  private static void handleTradePutItem(
      P12WaveStateDao stateDao, int partyId, String tradeId, byte[] body, boolean strict,
      Map<String, Object> overrides) {
    long itemUid = readItemUid(stateDao, body, partyId, strict);
    if (itemUid <= 0L) {
      overrides.put("Result", 1);
      return;
    }
    TradeEscrowState[] snapshot = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(
        tradeId,
        (id, existing) -> {
          if ("LOCKED".equals(existing.status())) {
            overrides.put("Result", 1);
            return existing;
          }
          boolean isPartner = existing.partnerId() != 0 && partyId == existing.partnerId();
          if (isPartner && existing.itemsA().contains(itemUid)) {
            return existing;
          }
          if (!isPartner && existing.itemsB().contains(itemUid)) {
            return existing;
          }
          if (strict) {
            int quantity = P12FriendMentorService.readIntAt(body, 12);
            QUANTITIES.computeIfAbsent(id, unused -> new ConcurrentHashMap<>()).put(itemUid, quantity);
          }
          TradeEscrowState updated = appendEscrowItem(existing, isPartner, itemUid);
          snapshot[0] = updated;
          return updated;
        });
    if (snapshot[0] != null) {
      persistEscrow(stateDao, snapshot[0]);
    }
  }

  private static TradeEscrowState appendEscrowItem(
      TradeEscrowState existing, boolean isPartner, long itemUid) {
    Set<Long> nextA = existing.itemsA();
    Set<Long> nextB = existing.itemsB();
    if (isPartner) {
      LinkedHashSet<Long> updatedB = new LinkedHashSet<>(existing.itemsB());
      updatedB.add(itemUid);
      nextB = Set.copyOf(updatedB);
    } else {
      LinkedHashSet<Long> updatedA = new LinkedHashSet<>(existing.itemsA());
      updatedA.add(itemUid);
      nextA = Set.copyOf(updatedA);
    }
    return new TradeEscrowState(
        existing.tradeId(),
        existing.initiatorId(),
        existing.partnerId(),
        existing.targetName(),
        existing.gold(),
        existing.dia(),
        existing.partnerGold(),
        existing.partnerDia(),
        nextA,
        nextB,
        "ESCROW");
  }

  private static void handleTradeConfirmOrCancel(
      P12WaveStateDao stateDao,
      String actorName,
      String tradeId,
      int opcode,
      int partyId, boolean strict,
      Map<String, Object> overrides) {
    if (opcode == OP_TRADE_FIRST_CONFIRM) {
      TradeEscrowState[] locked = new TradeEscrowState[1];
      TRADES_BY_ID.computeIfPresent(
          tradeId,
          (id, existing) -> {
            if (strict && (existing.partnerId() < 1 || "LOCKED".equals(existing.status()))) {
              overrides.put("Result", 1);
              return existing;
            }
            FIRST_APPROVER.put(id, partyId);
            locked[0] = withStatus(existing, "LOCKED");
            return locked[0];
          });
      if (locked[0] != null) {
        persistEscrow(stateDao, locked[0]);
      }
      overrides.put("Confirmer", actorName);
      return;
    }
    if (opcode == OP_TRADE_SECOND_CONFIRM) {
      commitAtomicTrade(stateDao, actorName, tradeId, partyId, strict, overrides);
      return;
    }
    if (opcode == OP_TRADE_CANCEL) {
      TradeEscrowState[] cancelled = new TradeEscrowState[1];
      TRADES_BY_ID.computeIfPresent(
          tradeId,
          (id, existing) -> {
            boolean conserved =
                P12EconomyService.verifyUidConservation(
                    existing.itemsA(), existing.itemsB(), existing.itemsA(), existing.itemsB());
            removeTradeIndex(existing);
            cancelled[0] =
                new TradeEscrowState(
                    existing.tradeId(),
                    existing.initiatorId(),
                    existing.partnerId(),
                    existing.targetName(),
                    0L,
                    0L,
                    0L,
                    Set.of(),
                    Set.of(),
                    conserved ? "ROLLED_BACK" : "CONSERVATION_ERROR");
            return null;
          });
      if (cancelled[0] != null) {
        persistEscrow(stateDao, cancelled[0]);
      }
    }
  }

  private static void commitAtomicTrade(
      P12WaveStateDao stateDao,
      String actorName,
      String tradeId, int partyId, boolean strict,
      Map<String, Object> overrides) {
    overrides.put("Confirmer", actorName);
    Map<Long, Integer> quantities = QUANTITIES.get(tradeId);
    TradeEscrowState[] beforeSnap = new TradeEscrowState[1];
    TradeEscrowState[] outcome = new TradeEscrowState[1];
    int[] resultCode = {1};
    TRADES_BY_ID.computeIfPresent(
        tradeId,
        (id, existing) -> {
          Integer first = FIRST_APPROVER.get(id);
          if (strict && (first == null || first == partyId
              || partyId != existing.partnerId() && partyId != existing.initiatorId())) {
            return existing;
          }
          return evaluateTradeCommit(existing, beforeSnap, outcome, resultCode);
        });
    if (outcome[0] == null) {
      overrides.put("Result", resultCode[0]);
      return;
    }
    finalizeTradeCommit(stateDao, beforeSnap[0], outcome[0], resultCode[0], overrides,
        quantities == null ? Map.of() : Map.copyOf(quantities));
  }

  private static TradeEscrowState evaluateTradeCommit(
      TradeEscrowState existing,
      TradeEscrowState[] beforeSnap,
      TradeEscrowState[] outcome,
      int[] resultCode) {
    if (!"LOCKED".equals(existing.status())) {
      return existing;
    }
    boolean uidConserved =
        P12EconomyService.verifyUidConservation(
            existing.itemsA(), existing.itemsB(), existing.itemsB(), existing.itemsA());
    boolean nonNegative =
        existing.gold() >= 0L
            && existing.dia() >= 0L
            && existing.partnerGold() >= 0L
            && existing.partnerDia() >= 0L;
    removeTradeIndex(existing);
    beforeSnap[0] = existing;
    if (!uidConserved || !nonNegative) {
      outcome[0] = withStatus(existing, "ROLLED_BACK");
      return null;
    }
    resultCode[0] = 0;
    outcome[0] =
        new TradeEscrowState(
            existing.tradeId(),
            existing.initiatorId(),
            existing.partnerId(),
            existing.targetName(),
            existing.partnerGold(),
            existing.partnerDia(),
            existing.gold(),
            existing.dia(),
            existing.itemsB(),
            existing.itemsA(),
            "COMMITTED");
    return null;
  }

  private static void finalizeTradeCommit(
      P12WaveStateDao stateDao,
      TradeEscrowState beforeSnap,
      TradeEscrowState outcome,
      int resultCode,
      Map<String, Object> overrides,
      Map<Long, Integer> quantities) {
    if (resultCode != 0 || beforeSnap == null) {
      persistEscrow(stateDao, outcome);
      overrides.put("Result", resultCode);
      return;
    }
    P12StockSaveBridge.Outcome stockOutcome =
        P12StockSaveBridge.commitBilateralTradeAtomic(
            stateDao,
            beforeSnap,
            outcome,
            joinUids(outcome.itemsA()),
            joinUids(outcome.itemsB()), quantities);
    if (stockOutcome == P12StockSaveBridge.Outcome.REJECTED) {
      persistEscrow(stateDao, withStatus(beforeSnap, "ROLLED_BACK"));
      overrides.put("Result", 1);
      return;
    }
    if (stockOutcome == P12StockSaveBridge.Outcome.COMMITTED) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    } else {
      persistEscrow(stateDao, outcome);
    }
    long exchangedDia = Math.max(beforeSnap.dia(), beforeSnap.partnerDia());
    int diaFee = (int) Math.min(Integer.MAX_VALUE, exchangedDia / 20L);
    overrides.put("DiaToGive", (int) Math.max(0L, exchangedDia - diaFee));
    overrides.put("DiaFee", diaFee);
    overrides.put("Result", 0);
  }

  private static void handleTradePutGold(
      P12WaveStateDao stateDao,
      int partyId,
      String tradeId,
      byte[] body,
      Map<String, Object> overrides) {
    int rawGold = body != null && body.length >= 4 ? (int) new PacketReader(body).u32() : 0;
    int rawDia = 0;
    if (body != null && body.length >= 8) {
      PacketReader reader = new PacketReader(body);
      reader.u32();
      rawDia = (int) reader.u32();
    }
    if (rawGold < 0 || rawDia < 0) {
      overrides.put("Result", 1);
      overrides.put("Gold", 0);
      overrides.put("Dia", 0);
      return;
    }
    long safeGold = rawGold;
    long safeDia = rawDia;
    TradeEscrowState[] snapshot = new TradeEscrowState[1];
    TRADES_BY_ID.computeIfPresent(
        tradeId,
        (id, existing) -> {
          if ("LOCKED".equals(existing.status())) {
            overrides.put("Result", 1);
            return existing;
          }
          boolean isPartner = existing.partnerId() != 0 && partyId == existing.partnerId();
          long nextGoldA = isPartner ? existing.gold() : safeGold;
          long nextGoldB = isPartner ? safeGold : existing.partnerGold();
          long nextDiaA = isPartner ? existing.dia() : safeDia;
          long nextDiaB = isPartner ? safeDia : existing.partnerDia();
          snapshot[0] =
              new TradeEscrowState(
                  existing.tradeId(),
                  existing.initiatorId(),
                  existing.partnerId(),
                  existing.targetName(),
                  nextGoldA,
                  nextDiaA,
                  nextGoldB,
                  nextDiaB,
                  existing.itemsA(),
                  existing.itemsB(),
                  "ESCROW");
          return snapshot[0];
        });
    if (snapshot[0] != null) {
      persistEscrow(stateDao, snapshot[0]);
    }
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
    if ("GuildExpeditionSystem".equals(systemName)
        || org.jfzr.pvp.GuildExpeditionService.supports(opcode)
        || opcode == OP_GUILD_COMP_RECORD
        || opcode == OP_GUILD_STAGE_CLEAR_RANK
        || opcode == OP_GUILD_WITHDRAW_SIEGE
        || opcode == OP_GUILD_DISTRIBUTE_DIA
        || opcode == OP_GUILD_UPDATE_AUTH) {
      org.jfzr.pvp.GuildExpeditionService.handlePacket(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    String mode = "COMPETITION";
    int score = opcode == OP_GUILD_COMP_RECORD ? 100 : 0;
    if (score > 0) {
      stateDao.upsertGuildCompetition(characterId, mode, score, 1);
    }
    overrides.put("OidGuild", (long) Math.max(0, characterId));
    overrides.put("PlayerId", clientSession.account() == null ? "" : clientSession.account());
    overrides.put("RatingPoint", score);
    overrides.put("TotalPoint", (long) score);
  }

  private static void handlePvp(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (org.jfzr.pvp.PvpMatchService.supports(packet.opcode())) {
      org.jfzr.pvp.PvpMatchService.handlePacket(
          stateDao, characterId, clientSession, packet, overrides);
      Object roomState = overrides.get("RoomState");
      if (roomState instanceof String s && !s.isBlank()) {
        PVP_ROOM_STATE.put(characterId, s);
      }
      return;
    }
    overrides.put("Result", 1);
  }

  private static void handlePartyAndRaid(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if ("RaidSystem".equals(systemName) && org.jfzr.pvp.RaidInstanceService.supports(opcode)) {
      org.jfzr.pvp.RaidInstanceService.handlePacket(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("PartyMiniGameSystem".equals(systemName)
        && org.jfzr.pvp.PartyMiniGameService.supports(opcode)) {
      try {
        org.jfzr.pvp.PartyMiniGameService.handlePacket(
            stateDao, characterId, clientSession, packet, overrides);
      } catch (P12WaveStateDao.BusinessRejectionException rejected) {
        log.debug("[minigame] op=0x{} char={} rejected: {}", Integer.toHexString(opcode), characterId, rejected.getMessage());
        overrides.put("Result", 1);
      }
      return;
    }
    String account = clientSession.account() == null ? "Player" : clientSession.account();
    PartyRosterState prev = PARTY_ROSTERS.get(characterId);
    int prevScore = prev == null ? 0 : prev.minigameScore();
    String partyId = prev == null ? "party-" + characterId : prev.partyId();
    String state = systemName + ":" + Integer.toHexString(opcode).toUpperCase();
    PartyRosterState roster =
        new PartyRosterState(partyId, characterId, systemName, prevScore, state);
    PARTY_ROSTERS.put(characterId, roster);
    stateDao.upsertPartyRoster(partyId, characterId, account, systemName, prevScore, state);
    if (opcode == OP_PARTY_CREATE || opcode == OP_PARTY_MINIGAME_START) {
      stateDao.putPreference(characterId, "party_state", state);
    }
  }

  private static void handleRank(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (org.jfzr.pvp.RankingPersistenceService.supports(packet.opcode())) {
      org.jfzr.pvp.RankingPersistenceService.handlePacket(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    overrides.put("TotalCount", 0L);
    overrides.put("TotalRankCount", 0L);
    overrides.put("ListCount", 0L);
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
        source.partnerDia(),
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

  private static long readItemUid(P12WaveStateDao stateDao, byte[] body, int characterId, boolean strict) {
    if (strict) {
      if (body == null || body.length != 16 || P12FriendMentorService.readIntAt(body, 12) <= 0) {
        return -1;
      }
      int tab = P12FriendMentorService.readIntAt(body, 4);
      int slot = P12FriendMentorService.readIntAt(body, 8);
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
      int itemTab = P12FriendMentorService.readIntAt(body, 4) & 0xFFFF;
      int itemSlot = P12FriendMentorService.readIntAt(body, 8) & 0xFFFF;
      long stockUid =
          P12StockSaveBridge.resolveStockItemUidBySlot(stateDao, characterId, itemTab, itemSlot);
      if (stockUid > 0L) {
        return stockUid;
      }
      return (((long) Math.max(1, characterId)) << 32)
          | (((long) itemTab) << 16)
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
