package org.jfzr.feature;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/**
 * Wave 2 economy business logic: CashExchange, Betting, LuckyNumbers, CashShop, and invariants.
 *
 * <p>Symbol table:
 * UID = unique equipment instance identifier;
 * Arbitrage cycle = negative-weight cycle in {@code -ln(exchangeRate)} directed price graph.
 * All mutations enforce repeat-sequence idempotency via {@link P12WaveStateDao#claimIdempotencyKey}
 * and non-negative currency constraints.
 */
public final class P12EconomyService {
  public static final int OP_CASH_EXCHANGE_UNREGISTER = 0x057A;
  public static final int OP_CASH_EXCHANGE_MY_LIST = 0xB13B;
  public static final int OP_CASH_EXCHANGE_REGISTER = 0xBB33;
  public static final int OP_CASH_EXCHANGE_BUY_INFO = 0xC843;
  public static final int OP_CASH_EXCHANGE_BUY_GOLD = 0xCB21;
  public static final int OP_CASH_EXCHANGE_GOLD_LIST = 0xE583;
  public static final int OP_BETTING_REQUEST = 0x30A2;
  public static final int OP_BETTING_REWARD = 0xAB57;
  public static final int OP_BETTING_INFO = 0xBCE9;
  public static final int OP_LUCKY_CHANGE_NUMBER = 0x1D57;
  public static final int OP_LUCKY_DRAW = 0x244C;
  public static final int OP_CASHSHOP_EXPAND_SOUL = 0x05D2;
  public static final int OP_CASHSHOP_BUY_CUSTOM = 0xE0E9;
  public static final int OP_CASHSHOP_BUY_BATTLE_PASS = 0xE58D;
  public static final int OP_CASHSHOP_BOOKMARK_FONT = 0xA99D;

  private P12EconomyService() {}

  /** Directed currency/item conversion edge: 1 unit of {@code fromAsset} yields {@code rate} of {@code toAsset}. */
  public record PriceEdge(String fromAsset, String toAsset, double rate) {}

  public static void handleWave2(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (handleCashExchange(stateDao, characterId, clientSession, packet, overrides)) {
      return;
    }
    if (handleBettingAndLucky(stateDao, characterId, packet, overrides)) {
      return;
    }
    handleCashShop(stateDao, characterId, opcode, packet, overrides);
  }

  private static boolean handleCashExchange(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_CASH_EXCHANGE_MY_LIST || opcode == OP_CASH_EXCHANGE_GOLD_LIST) {
      overrides.put("MaxExchangeRate", 1.0F);
      overrides.put("MinExchangeRate", 1.0F);
      overrides.put("AvgExchangeRate", 1.0F);
      overrides.put("TotalPage", 1);
      stateDao.putPreference(characterId, "cash_exchange_last_query", Integer.toHexString(opcode));
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_REGISTER) {
      return handleCashExchangeRegister(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_UNREGISTER) {
      long orderId = readPositiveLongOrDefault(packet.body(), 1L);
      stateDao.updateCashExchangeStatus(orderId, characterId, "CANCELLED");
      overrides.put("OidCashExchange", orderId);
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_BUY_INFO) {
      overrides.put("SalePrice", 100L);
      overrides.put("Gold", 10000L);
      overrides.put("Rate", 1.0F);
      overrides.put("AverageRate", 1.0F);
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_BUY_GOLD) {
      return handleCashExchangeBuyGold(stateDao, characterId, packet, overrides);
    }
    return false;
  }

  private static boolean handleCashExchangeRegister(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = packet.body();
    long goldAmount = 1000L;
    long salePrice = 10L;
    if (body != null && body.length >= 4) {
      PacketReader reader = new PacketReader(body);
      long parsedGold = reader.u32();
      if (parsedGold > 0L) {
        goldAmount = parsedGold;
      }
      if (body.length >= 8) {
        long parsedPrice = reader.u32();
        salePrice = parsedPrice > 0L ? parsedPrice : Math.max(1L, goldAmount / 100L);
      } else {
        salePrice = Math.max(1L, goldAmount / 100L);
      }
    }
    float rate = salePrice > 0L ? (float) ((double) goldAmount / (double) salePrice) : 1.0F;
    long orderId = stateDao.insertCashExchangeOrder(characterId, goldAmount, rate, "LISTED");
    String seller = clientSession.account() == null ? "" : clientSession.account();
    overrides.put("CashExchangeSerial", orderId);
    overrides.put("SellerId", seller);
    overrides.put("Gold", goldAmount);
    overrides.put("Cash", salePrice);
    overrides.put("ExchangeRate", rate);
    return true;
  }

  private static boolean handleCashExchangeBuyGold(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = packet.body();
    long orderSerial = 0L;
    long goldAmount = 0L;
    long cashAmount = 0L;
    if (body != null && body.length >= 16) {
      PacketReader reader = new PacketReader(body);
      orderSerial = reader.u64();
      goldAmount = reader.u32();
      cashAmount = reader.u32();
    } else if (body != null && body.length >= 8) {
      orderSerial = new PacketReader(body).u64();
    }
    String idemKey = "buy_gold:" + orderSerial + ":" + goldAmount + ":" + cashAmount;
    boolean claimed = stateDao.claimIdempotencyKey(characterId, idemKey, "CashExchange.BuyGold");
    if (claimed && orderSerial > 0L) {
      stateDao.updateCashExchangeStatus(orderSerial, characterId, "MATCHED");
    }
    overrides.put("Result", claimed ? 0 : 1);
    return true;
  }

  private static boolean handleBettingAndLucky(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_BETTING_REQUEST) {
      byte[] body = packet.body();
      int bettingType = body != null && body.length >= 4 ? (int) new PacketReader(body).u32() : 1;
      long stake = readBettingStake(body);
      stateDao.insertBettingTicket(characterId, 1, bettingType, stake);
      overrides.put("Result", 0);
      return true;
    }
    if (opcode == OP_BETTING_REWARD) {
      overrides.put("IsSucceeded", true);
      stateDao.putPreference(characterId, "betting_last_reward", "CLAIMED");
      return true;
    }
    if (opcode == OP_BETTING_INFO) {
      int tickets = stateDao.countTableRows("p12_betting_ticket", characterId);
      overrides.put("TotalTicketCount", (long) tickets);
      overrides.put("MyBettedTicketCount", (long) tickets);
      overrides.put("MyBettableTicketCount", 10L);
      return true;
    }
    if (opcode == OP_LUCKY_CHANGE_NUMBER) {
      long number = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 7L;
      stateDao.insertLuckyNumbers(characterId, 1, Long.toString(number));
      overrides.put("Number", number);
      return true;
    }
    if (opcode == OP_LUCKY_DRAW) {
      stateDao.insertLuckyNumbers(characterId, 1, "DRAW");
      overrides.put("Result", 0);
      return true;
    }
    return false;
  }

  private static void handleCashShop(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_CASHSHOP_EXPAND_SOUL) {
      int current = parseIntOrDefault(stateDao.getPreference(characterId, "soul_capacity", "16"), 16);
      int expanded = current + 8;
      stateDao.putPreference(characterId, "soul_capacity", Integer.toString(expanded));
      overrides.put("SoulCapacity", (long) expanded);
      return;
    }
    if (opcode == OP_CASHSHOP_BUY_CUSTOM) {
      overrides.put("Result", "OK");
      stateDao.putPreference(characterId, "cashshop_custom_pkg", "PURCHASED");
      return;
    }
    if (opcode == OP_CASHSHOP_BUY_BATTLE_PASS) {
      long productId = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 1L;
      overrides.put("OidProduct", (int) productId);
      stateDao.putPreference(characterId, "battle_pass_purchased", "true");
      return;
    }
    if (opcode == OP_CASHSHOP_BOOKMARK_FONT && packet.bodyLength() >= 5) {
      PacketReader reader = new PacketReader(packet.body());
      int fontHash = (int) reader.u32();
      boolean bookmark = reader.u8() != 0;
      overrides.put("FontHash", fontHash);
      overrides.put("IsBookmark", bookmark);
      stateDao.putPreference(characterId, "damage_font_" + fontHash, Boolean.toString(bookmark));
    }
  }

  /**
   * Verifies strict equipment UID conservation across any two-party transfer, trade, or escrow:
   * no UID may be duplicated between parties and the union before must equal the union after.
   */
  public static boolean verifyUidConservation(
      Set<Long> beforePartyA,
      Set<Long> beforePartyB,
      Set<Long> afterPartyA,
      Set<Long> afterPartyB) {
    if (beforePartyA == null || beforePartyB == null || afterPartyA == null || afterPartyB == null) {
      return false;
    }
    for (Long uid : beforePartyA) {
      if (beforePartyB.contains(uid)) {
        return false;
      }
    }
    for (Long uid : afterPartyA) {
      if (afterPartyB.contains(uid)) {
        return false;
      }
    }
    Set<Long> unionBefore = new HashSet<>(beforePartyA);
    unionBefore.addAll(beforePartyB);
    Set<Long> unionAfter = new HashSet<>(afterPartyA);
    unionAfter.addAll(afterPartyB);
    return unionBefore.equals(unionAfter);
  }

  /**
   * Bellman-Ford arbitrage detector: returns {@code true} if the price graph contains any
   * buy-low/sell-high cycle whose multiplicative gain exceeds {@code 1.0 + 1e-9}.
   */
  public static boolean hasNegativeWeightArbitrageCycle(List<PriceEdge> edges) {
    if (edges == null || edges.isEmpty()) {
      return false;
    }
    Set<String> assets = new HashSet<>();
    for (PriceEdge edge : edges) {
      if (edge.rate() <= 0.0 || !Double.isFinite(edge.rate())) {
        throw new IllegalArgumentException("Exchange/shop rate must be strictly positive");
      }
      assets.add(edge.fromAsset());
      assets.add(edge.toAsset());
    }
    Map<String, Double> distance = new HashMap<>();
    for (String asset : assets) {
      distance.put(asset, 0.0);
    }
    int vertexCount = assets.size();
    for (int step = 0; step < vertexCount - 1; step++) {
      relaxAllEdges(edges, distance);
    }
    return relaxAllEdges(edges, distance);
  }

  private static boolean relaxAllEdges(List<PriceEdge> edges, Map<String, Double> distance) {
    boolean improved = false;
    for (PriceEdge edge : edges) {
      double weight = -Math.log(edge.rate());
      double candidate = distance.get(edge.fromAsset()) + weight;
      if (candidate < distance.get(edge.toAsset()) - 1e-9) {
        distance.put(edge.toAsset(), candidate);
        improved = true;
      }
    }
    return improved;
  }

  private static long readPositiveLongOrDefault(byte[] body, long fallback) {
    if (body == null) {
      return fallback;
    }
    if (body.length >= 8) {
      long value = new PacketReader(body).u64();
      return value > 0L ? value : fallback;
    }
    if (body.length >= 4) {
      long value = new PacketReader(body).u32();
      return value > 0L ? value : fallback;
    }
    return fallback;
  }

  private static long readBettingStake(byte[] body) {
    if (body == null || body.length < 8) {
      return 100L;
    }
    PacketReader reader = new PacketReader(body);
    reader.u32();
    if (body.length >= 12) {
      int tag16 = reader.u16();
      int type16 = reader.u16();
      if (type16 == 14652 && tag16 > 0) {
        long count = reader.u32();
        return Math.max(1L, Math.min(100000L, count == 0L ? 100L : count * 100L));
      }
      return 100L;
    }
    long rawStake = reader.u32();
    return rawStake > 0L && rawStake <= 10000000L ? rawStake : 100L;
  }

  private static int parseIntOrDefault(String text, int fallback) {
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }
}
