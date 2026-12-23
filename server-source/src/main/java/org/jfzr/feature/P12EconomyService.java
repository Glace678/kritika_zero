/* 【模块职责】处理交易所查询、金币托管和撮合；真实订单使用整数报价。
 * 【上游入口与下游输出】P12WaveHandlers 分发 0xBB33、0x057A、0xCB21，经 P12StockSaveBridge 变更角色钱包。
 * 【线程模型与不变量】先验证请求再交给单写事务；浮点汇率只供展示，所有成交必须匹配已托管金额。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用 ZenithLedgerRegression 复测精确报价、过量与不足、撤回及竞争成交。
 */

package org.jfzr.feature;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

/**
 * Wave 2 economy business logic: CashExchange, Betting, LuckyNumbers, CashShop, and live
 * economic invariants (idempotency, UID conservation, and Bellman-Ford zero-arbitrage).
 *
 * <p>Symbol table:
 * UID = unique equipment instance identifier;
 * Arbitrage cycle = negative-weight cycle in {@code -ln(exchangeRate)} directed price graph
 * constructed from live runtime NPC shop tables via {@link P12ContentCatalogDao}.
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
  public static final int OP_BETTING_GUILD_COMP_INFO = 0xD133;
  public static final int OP_LUCKY_CHANGE_NUMBER = 0x1D57;
  public static final int OP_LUCKY_DRAW = 0x244C;
  public static final int OP_LUCKY_DRAW_LANTERN = 0x42CB;
  public static final int OP_LUCKY_RANK_INFO = 0x59DC;
  public static final int OP_LUCKY_FIX_AFFIX = 0xC15E;
  public static final int OP_LUCKY_LANTERN_RANK = 0xCA27;
  public static final int OP_LUCKY_REROLL_AFFIX = 0xCD42;

  public static final int OP_CASHSHOP_PERIOD_PKG = 0x0040;
  public static final int OP_CASHSHOP_CHECK_BUYABLE = 0x0353;
  public static final int OP_CASHSHOP_EXPAND_SOUL = 0x05D2;
  public static final int OP_CASHSHOP_RENEW_INTRUSION = 0x2184;
  public static final int OP_CASHSHOP_VIP_BOOST = 0x4977;
  public static final int OP_CASHSHOP_HOT_LIST = 0x535C;
  public static final int OP_CASHSHOP_BANK_EXPAND = 0x7E88;
  public static final int OP_CASHSHOP_CHARGE_CASH = 0x890F;
  public static final int OP_CASHSHOP_MAIN_HOT_LIST = 0x8A49;
  public static final int OP_CASHSHOP_BOOKMARK_FONT = 0xA99D;
  public static final int OP_CASHSHOP_PLANT_SLOT = 0xC6C4;
  public static final int OP_CASHSHOP_MULTI_PET = 0xC6D4;
  public static final int OP_CASHSHOP_BUY_CUSTOM = 0xE0E9;
  public static final int OP_CASHSHOP_ADD_PLAYER_SLOT = 0xE2C7;
  public static final int OP_CASHSHOP_BUY_BATTLE_PASS = 0xE58D;
  public static final int OP_CASHSHOP_USE_COUPON = 0xE700;
  public static final int OP_CASHSHOP_EXPAND_AVATAR_QS = 0xFD93;

  private static final Map<Database, ArbitrageAuditResult> ARBITRAGE_CACHE =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final SecureRandom LUCKY_RNG = new SecureRandom();
  private static final long THIRTY_DAYS_MS = 30L * 86400_000L;

  private record LuckyConfig(int roundId, long minNumber, long maxNumber, long drawCostGold) {}

  private record EntitlementOffer(String productId, long price, boolean cashCurrency) {}

  private record EntitlementPurchase(int quantity, int progressedValue) {}

  private P12EconomyService() {}

  /** Directed currency/item conversion edge: 1 unit of {@code fromAsset} yields {@code rate} of {@code toAsset}. */
  public record PriceEdge(String fromAsset, String toAsset, double rate) {}

  /** Runtime NPC shop arbitrage audit result computed over real database shop tables. */
  public record ArbitrageAuditResult(int offersAudited, boolean arbitrageDetected) {}

  public static void handleWave2(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    if (P12InventoryTransformService.handle(
        stateDao, characterId, clientSession, systemName, packet, overrides)) {
      return;
    }
    if (handleCashExchange(stateDao, characterId, clientSession, packet, overrides)) {
      return;
    }
    if (handleBettingAndLucky(stateDao, characterId, packet, overrides)) {
      return;
    }
    handleCashShop(stateDao, characterId, packet.opcode(), packet, overrides);
  }

  public static void clearArbitrageCache(Database database) {
    if (database != null) {
      ARBITRAGE_CACHE.remove(database);
    }
  }

  /**
   * Live runtime arbitrage guard wired into Wave 2 shop/purchase flows. Audits real NPC shop
   * buy/sell tables in {@link P12ContentCatalogDao} once per database and rejects exploits.
   */
  public static boolean enforceRuntimeArbitrageGuard(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return true;
    }
    Database database = stateDao.database();
    ArbitrageAuditResult cached = ARBITRAGE_CACHE.get(database);
    if (cached == null) {
      cached = auditRuntimeShopArbitrage(new P12ContentCatalogDao(database));
      ARBITRAGE_CACHE.put(database, cached);
    }
    return !cached.arbitrageDetected();
  }

  /** Builds directed GOLD <-> ITEM conversion edges from real runtime NPC shop pricing tables. */
  public static List<PriceEdge> buildRuntimeShopPriceEdges(P12ContentCatalogDao catalogDao) {
    return buildRuntimeShopPriceEdges(catalogDao.loadRuntimeNpcShopOffers());
  }

  /** Builds directed GOLD <-> ITEM conversion edges from an already-loaded shop offer snapshot. */
  public static List<PriceEdge> buildRuntimeShopPriceEdges(
      List<P12ContentCatalogDao.ShopOfferPrice> offers) {
    if (offers == null || offers.isEmpty()) {
      return List.of();
    }
    List<PriceEdge> edges = new ArrayList<>(offers.size() * 2);
    for (P12ContentCatalogDao.ShopOfferPrice offer : offers) {
      if (!offer.canSell() || offer.buyGold() <= 0L || offer.unitSellPrice() <= 0L) {
        continue;
      }
      String assetNode = "ITEM:" + offer.itemId();
      double buyRate = (double) Math.max(1, offer.stackCount()) / (double) offer.buyGold();
      double sellRate = (double) offer.unitSellPrice();
      edges.add(new PriceEdge("GOLD", assetNode, buyRate));
      edges.add(new PriceEdge(assetNode, "GOLD", sellRate));
    }
    return List.copyOf(edges);
  }

  /**
   * Executes non-tautological Bellman-Ford negative-weight cycle detection against actual
   * runtime NPC shop buy/sell pricing tables in a single database read.
   */
  public static ArbitrageAuditResult auditRuntimeShopArbitrage(P12ContentCatalogDao catalogDao) {
    List<P12ContentCatalogDao.ShopOfferPrice> offers = catalogDao.loadRuntimeNpcShopOffers();
    return auditShopSnapshot(offers);
  }

  // 全量 Bellman-Ford 之外，NPC 直接回售环使用整数比较，不让相对误差吞掉大额订单的一金币利润。
  public static ArbitrageAuditResult auditShopSnapshot(List<P12ContentCatalogDao.ShopOfferPrice> offers) {
    List<PriceEdge> edges = buildRuntimeShopPriceEdges(offers);
    boolean hasCycle = !edges.isEmpty() && hasNegativeWeightArbitrageCycle(edges);
    Map<String, Long> highestSell = new HashMap<>();
    for (var offer : offers) {
      if (offer.canSell() && offer.unitSellPrice() > 0) {
        highestSell.merge(offer.itemId(), offer.unitSellPrice(), Math::max);
      }
    }
    for (var offer : offers) {
      if (offer.buyGold() > 0 && offer.stackCount() > 0
          && highestSell.getOrDefault(offer.itemId(), 0L) > offer.buyGold() / offer.stackCount()) {
        hasCycle = true;
        break;
      }
    }
    return new ArbitrageAuditResult(offers.size(), hasCycle);
  }

  private static boolean handleCashExchange(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    boolean mutation = opcode == OP_CASH_EXCHANGE_REGISTER || opcode == OP_CASH_EXCHANGE_BUY_GOLD
        || opcode == OP_CASH_EXCHANGE_UNREGISTER;
    if (mutation && clientSession.channel() != null && P12StockSaveBridge.isEnabled()
        && !P12StockSaveBridge.hasStockOwner(stateDao, characterId)) {
      overrides.put("Result", 1);
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_MY_LIST || opcode == OP_CASH_EXCHANGE_GOLD_LIST) {
      boolean all = opcode == OP_CASH_EXCHANGE_GOLD_LIST;
      double[] stats = stateDao.loadCashExchangeSummary(characterId, all);
      overrides.put("MinExchangeRate", (float) stats[2]);
      overrides.put("MaxExchangeRate", (float) stats[3]);
      overrides.put("AvgExchangeRate", (float) stats[4]);
      overrides.put("TotalGoldCount", (long) stats[1]);
      overrides.put("TotalPage", 1);
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_REGISTER) {
      return handleCashExchangeRegister(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_CASH_EXCHANGE_UNREGISTER) {
      byte[] body = EconomyEnvelope.body(clientSession, packet, 8, 8);
      long orderId = body == null ? 0L : new PacketReader(body).u64();
      if (orderId <= 0L) {
        overrides.put("Result", 1);
        return true;
      }
      P12StockSaveBridge.StockActionResult stock =
          P12StockSaveBridge.unregisterCashExchangeGoldAtomic(stateDao, characterId, orderId);
      if (stock.rejected()) {
        overrides.put("Result", 1);
      } else if (stock.applied()) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      } else {
        stateDao.updateCashExchangeStatus(orderId, characterId, "CANCELLED");
      }
      overrides.put("OidCashExchange", orderId);
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_BUY_INFO) {
      double[] stats = stateDao.loadCashExchangeSummary(characterId, true);
      float avgRate = (float) stats[4];
      overrides.put("SalePrice", 100L);
      overrides.put("Gold", Math.max(10000L, (long) stats[1]));
      overrides.put("Rate", avgRate);
      overrides.put("AverageRate", avgRate);
      return true;
    }
    if (opcode == OP_CASH_EXCHANGE_BUY_GOLD) {
      return handleCashExchangeBuyGold(stateDao, characterId, clientSession, packet, overrides);
    }
    return false;
  }

  private static boolean handleCashExchangeRegister(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int length = clientSession.channel() == null && packet.bodyLength() == 8 ? 8 : 12;
    byte[] body = EconomyEnvelope.body(clientSession, packet, length, length);
    if (body == null) {
      overrides.put("Result", 1);
      return true;
    }
    var reader = new PacketReader(body);
    long goldAmount = (int) reader.u32();
    long salePrice = (int) reader.u32();
    if (goldAmount <= 0 || salePrice <= 0 || reader.remaining() == 4 && (int) reader.u32() < 0) {
      overrides.put("Result", 1);
      return true;
    }
    float rate = (float) ((double) goldAmount / salePrice);
    P12StockSaveBridge.StockActionResult stock =
        P12StockSaveBridge.registerQuotedGoldAtomic(stateDao, characterId, goldAmount, salePrice);
    if (stock.rejected()) {
      overrides.put("Result", 1);
      return true;
    }
    if (stock.applied()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    long orderId =
        stock.applied()
            ? stock.primaryId()
            : stateDao.insertCashExchangeOrder(characterId, goldAmount, rate, "LISTED");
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
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = EconomyEnvelope.body(clientSession, packet, 16, 16);
    if (body == null) {
      overrides.put("Result", 1);
      return true;
    }
    var reader = new PacketReader(body);
    long orderSerial = reader.u64();
    int goldAmount = (int) reader.u32();
    int cashAmount = (int) reader.u32();
    if (orderSerial <= 0 || goldAmount <= 0 || cashAmount <= 0) {
      overrides.put("Result", 1);
      return true;
    }
    if (!enforceRuntimeArbitrageGuard(stateDao)) {
      overrides.put("Result", 2);
      return true;
    }
    String idemKey = "buy_gold:" + orderSerial;
    var stock = P12StockSaveBridge.buyQuotedGoldAtomic(
        stateDao, characterId, orderSerial, idemKey, goldAmount, cashAmount);
    if (stock.applied()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      overrides.put("Result", 0);
      return true;
    }
    if (stock.rejected()) {
      overrides.put("Result", 1);
      return true;
    }
    if (orderSerial > 0L && stateDao.tryMatchExistingCashExchangeOrder(orderSerial) < 0) {
      overrides.put("Result", 1);
      return true;
    }
    boolean claimed = stateDao.claimIdempotencyKey(characterId, idemKey, "CashExchange.BuyGold");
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
      if (body == null || body.length < 8) {
        overrides.put("Result", 1);
        return true;
      }
      int bettingType = (int) new PacketReader(body).u32();
      long stake = readBettingStake(body);
      if (stake <= 0L) {
        overrides.put("Result", 1);
        return true;
      }
      P12StockSaveBridge.StockActionResult stock =
          P12StockSaveBridge.placeBettingStakeAtomic(stateDao, characterId, 1, bettingType, stake);
      if (!stock.applied()) {
        overrides.put("Result", 1);
        return true;
      }
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      overrides.put("Result", 0);
      return true;
    }
    if (opcode == OP_BETTING_REWARD) {
      P12StockSaveBridge.StockActionResult stock =
          P12StockSaveBridge.claimBettingRewardAtomic(stateDao, characterId);
      if (!stock.applied()) {
        overrides.put("IsSucceeded", false);
        overrides.put("Result", 1);
        return true;
      }
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      overrides.put("IsSucceeded", true);
      stateDao.putPreference(characterId, "betting_last_reward", "CLAIMED");
      return true;
    }
    if (opcode == OP_BETTING_INFO || opcode == OP_BETTING_GUILD_COMP_INFO) {
      int tickets = stateDao.countTableRows("p12_betting_ticket", characterId);
      overrides.put("TotalTicketCount", (long) tickets);
      overrides.put("MyBettedTicketCount", (long) tickets);
      overrides.put("MyBettableTicketCount", Math.max(0L, 10L - tickets));
      overrides.put("BettingState", tickets > 0 ? 1 : 0);
      return true;
    }
    return handleLuckyNumbers(stateDao, characterId, opcode, packet, overrides);
  }

  private static boolean handleLuckyNumbers(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (!isLuckyOpcode(opcode)) {
      return false;
    }
    try {
      return executeLuckyOperation(stateDao, characterId, opcode, packet, overrides);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      if (opcode == OP_LUCKY_RANK_INFO || opcode == OP_LUCKY_LANTERN_RANK) {
        overrides.put("SyncUI", false);
      }
      return true;
    }
  }

  private static void handleCashShop(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (handleCashShopEntitlements(stateDao, characterId, opcode, packet, overrides)) {
      return;
    }
    if (opcode == OP_CASHSHOP_BOOKMARK_FONT && packet.bodyLength() >= 5) {
      PacketReader reader = new PacketReader(packet.body());
      int fontHash = (int) reader.u32();
      boolean bookmark = reader.u8() != 0;
      overrides.put("FontHash", fontHash);
      overrides.put("IsBookmark", bookmark);
      stateDao.putPreference(characterId, "damage_font_" + fontHash, Boolean.toString(bookmark));
      return;
    }
    if (opcode == OP_CASHSHOP_RENEW_INTRUSION) {
      int count = stateDao.incrementProgressionLevel(characterId, "intrusion_shop_renew", "OK", 1);
      overrides.put("RenewalCount", count);
      return;
    }
    if (opcode == OP_CASHSHOP_HOT_LIST || opcode == OP_CASHSHOP_MAIN_HOT_LIST) {
      overrides.put("OnPageProductCount", 0);
      return;
    }
    if (opcode == OP_CASHSHOP_CHECK_BUYABLE) {
      overrides.put("RemainDate", 30L);
    }
  }

  private static boolean handleCashShopEntitlements(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_CASHSHOP_CHARGE_CASH) {
      overrides.put("Result", 1);
      overrides.put("ProductNumber", 0);
      return true;
    }
    if (opcode == OP_CASHSHOP_USE_COUPON) {
      overrides.put("Result", 1);
      return true;
    }
    if (opcode == OP_CASHSHOP_BUY_CUSTOM) {
      return purchaseCustomPackage(stateDao, characterId, packet, overrides);
    }
    if (opcode == OP_CASHSHOP_EXPAND_SOUL) {
      return purchaseProgressionEntitlement(
          stateDao, characterId, opcode, "soul_capacity_expand", "soul_capacity_delta", 8,
          "SoulCapacity", 16, "soul_capacity", overrides);
    }
    if (opcode == OP_CASHSHOP_BUY_BATTLE_PASS) {
      long productId = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
      return purchaseBattlePass(stateDao, characterId, productId, overrides);
    }
    return handleCashShopExtraEntitlements(stateDao, characterId, opcode, packet, overrides);
  }

  private static boolean handleCashShopExtraEntitlements(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_CASHSHOP_ADD_PLAYER_SLOT) {
      EntitlementPurchase purchased =
          purchaseEntitlementAtomic(stateDao, characterId, opcode, 0L, "premium_player_slot", 0L, null, 0);
      if (purchased == null) {
        overrides.put("Result", 1);
        return true;
      }
      overrides.put("PremiumPlayerSlot", (long) purchased.quantity());
      return true;
    }
    if (opcode == OP_CASHSHOP_EXPAND_AVATAR_QS) {
      return purchaseProgressionEntitlement(
          stateDao, characterId, opcode, "avatar_quickslot_expand", "avatar_quickslot_capacity", 8,
          "Capacity", 0, null, overrides);
    }
    if (opcode == OP_CASHSHOP_VIP_BOOST
        || opcode == OP_CASHSHOP_PERIOD_PKG
        || opcode == OP_CASHSHOP_BANK_EXPAND
        || opcode == OP_CASHSHOP_PLANT_SLOT
        || opcode == OP_CASHSHOP_MULTI_PET) {
      String key = "entitlement_" + Integer.toHexString(opcode);
      long expiresAt = System.currentTimeMillis() + THIRTY_DAYS_MS;
      EntitlementPurchase purchased =
          purchaseEntitlementAtomic(stateDao, characterId, opcode, 0L, key, expiresAt, null, 0);
      overrides.put("Result", purchased == null ? 1 : 0);
      return true;
    }
    return false;
  }

  private static boolean purchaseCustomPackage(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    if (!enforceRuntimeArbitrageGuard(stateDao)) {
      overrides.put("Result", "ARBITRAGE_BLOCKED");
      return true;
    }
    long oid = packet.bodyLength() >= 4 ? new PacketReader(packet.body()).u32() : 0L;
    EntitlementPurchase purchased =
        purchaseEntitlementAtomic(
            stateDao, characterId, OP_CASHSHOP_BUY_CUSTOM, oid, "custom_package", 0L, null, 0);
    if (purchased == null) {
      overrides.put("Result", "PAYMENT_REQUIRED");
      return true;
    }
    stateDao.putPreference(characterId, "cashshop_custom_pkg", "PURCHASED");
    overrides.put("Result", "OK");
    return true;
  }

  private static boolean purchaseBattlePass(
      P12WaveStateDao stateDao, int characterId, long productId, Map<String, Object> overrides) {
    if (productId <= 0L) {
      overrides.put("Result", 1);
      overrides.put("OidProduct", 0);
      return true;
    }
    EntitlementPurchase purchased =
        purchaseEntitlementAtomic(
            stateDao, characterId, OP_CASHSHOP_BUY_BATTLE_PASS, productId,
            "battle_pass:" + productId, 0L, null, 0);
    if (purchased == null) {
      overrides.put("Result", 1);
      overrides.put("OidProduct", 0);
      return true;
    }
    stateDao.putPreference(characterId, "battle_pass_purchased", "true");
    overrides.put("OidProduct", (int) productId);
    return true;
  }

  private static boolean purchaseProgressionEntitlement(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      String entitlementKey,
      String progKey,
      int delta,
      String replyField,
      int baseValue,
      String prefKey,
      Map<String, Object> overrides) {
    EntitlementPurchase purchased =
        purchaseEntitlementAtomic(
            stateDao, characterId, opcode, 0L, entitlementKey, 0L, progKey, delta);
    if (purchased == null) {
      overrides.put("Result", 1);
      return true;
    }
    int finalVal = baseValue > 0 ? baseValue + purchased.progressedValue() : Math.max(delta, purchased.progressedValue());
    if (prefKey != null) {
      stateDao.putPreference(characterId, prefKey, Integer.toString(finalVal));
    }
    overrides.put(replyField, (long) finalVal);
    return true;
  }

  private static EntitlementPurchase purchaseEntitlementAtomic(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      long oidProduct,
      String entitlementKey,
      long expiresAt,
      String progKey,
      int progDelta) {
    if (stateDao == null || characterId <= 0 || !enforceRuntimeArbitrageGuard(stateDao)) {
      return null;
    }
    try {
      return stateDao.runAtomic(
          true,
          connection -> {
            if (!tableExists(connection, "cash_product")
                || !tableExists(connection, "game_character")
                || !tableExists(connection, "account")) {
              throw new BusinessRejectionException("Economy tables unavailable");
            }
            EntitlementOffer offer = lookupEntitlementOffer(connection, opcode, oidProduct);
            if (offer == null || offer.price() <= 0L) {
              throw new BusinessRejectionException("Unconfigured cash shop entitlement");
            }
            long accountId = resolveAccountId(connection, characterId);
            long balanceAfter = deductCurrency(connection, accountId, characterId, offer);
            int quantity = upsertEntitlementInTx(connection, characterId, entitlementKey, expiresAt);
            int progressed =
                progKey == null ? 0 : incrementProgressionInTx(connection, characterId, progKey, progDelta);
            logCashPurchaseInTx(connection, accountId, characterId, offer.productId(), offer.price(), balanceAfter);
            return new EntitlementPurchase(quantity, progressed);
          });
    } catch (BusinessRejectionException rejected) {
      return null;
    }
  }

  private static EntitlementOffer lookupEntitlementOffer(
      Connection connection, int opcode, long oidProduct) throws SQLException {
    boolean byOid = oidProduct > 0L;
    String sql =
        byOid
            ? "SELECT product_id, price_point, COALESCE(discount_price, 0), is_cash_usable, is_gold_usable "
                + "FROM cash_product WHERE oid_product = ? AND on_shelf = 1 LIMIT 1"
            : "SELECT product_id, price_point, COALESCE(discount_price, 0), is_cash_usable, is_gold_usable "
                + "FROM cash_product WHERE product_id = ? AND on_shelf = 1 LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      if (byOid) {
        stmt.setLong(1, oidProduct);
      } else {
        stmt.setString(1, "entitlement_" + Integer.toHexString(opcode));
      }
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        long basePrice = rows.getLong(2);
        long discount = rows.getLong(3);
        long effective = discount > 0L && discount <= basePrice ? discount : basePrice;
        boolean cashUsable = rows.getInt(4) == 1;
        boolean goldUsable = rows.getInt(5) == 1;
        if (effective <= 0L || (!cashUsable && !goldUsable)) {
          return null;
        }
        return new EntitlementOffer(rows.getString(1), effective, cashUsable);
      }
    }
  }

  private static long resolveAccountId(Connection connection, int characterId) throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id = ? AND delete_at IS NULL";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new BusinessRejectionException("Character not found");
        }
        return rows.getLong(1);
      }
    }
  }

  private static long deductCurrency(
      Connection connection, long accountId, int characterId, EntitlementOffer offer)
      throws SQLException {
    String updateSql =
        offer.cashCurrency()
            ? "UPDATE account SET cash_point = cash_point - ? WHERE id = ? AND cash_point >= ?"
            : "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?";
    long ownerId = offer.cashCurrency() ? accountId : characterId;
    try (PreparedStatement stmt = connection.prepareStatement(updateSql)) {
      stmt.setLong(1, offer.price());
      stmt.setLong(2, ownerId);
      stmt.setLong(3, offer.price());
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("Insufficient balance");
      }
    }
    String readSql =
        offer.cashCurrency()
            ? "SELECT cash_point FROM account WHERE id = ?"
            : "SELECT gold FROM game_character WHERE id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(readSql)) {
      stmt.setLong(1, ownerId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static int upsertEntitlementInTx(
      Connection connection, int characterId, String productKey, long expiresAt)
      throws SQLException {
    long now = System.currentTimeMillis();
    String upsert =
        "INSERT INTO p12_cashshop_entitlement(character_id, product_key, quantity, expires_at, updated_at)"
            + " VALUES(?, ?, 1, ?, ?) ON CONFLICT(character_id, product_key) DO UPDATE SET"
            + " quantity = quantity + 1, expires_at = MAX(expires_at, excluded.expires_at),"
            + " updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsert)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, productKey);
      stmt.setLong(3, Math.max(0L, expiresAt));
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
    try (PreparedStatement lookup =
        connection.prepareStatement(
            "SELECT quantity FROM p12_cashshop_entitlement WHERE character_id = ? AND product_key = ?")) {
      lookup.setInt(1, characterId);
      lookup.setString(2, productKey);
      try (ResultSet rows = lookup.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 1;
      }
    }
  }

  private static int incrementProgressionInTx(
      Connection connection, int characterId, String stateKey, int delta) throws SQLException {
    long now = System.currentTimeMillis();
    String upsert =
        "INSERT INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at)"
            + " VALUES(?, ?, 'EXP', ?, ?) ON CONFLICT(character_id, state_key) DO UPDATE SET"
            + " level_value = level_value + excluded.level_value, updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(upsert)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, stateKey);
      stmt.setInt(3, delta);
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
    try (PreparedStatement lookup =
        connection.prepareStatement(
            "SELECT level_value FROM p12_progression_state WHERE character_id = ? AND state_key = ?")) {
      lookup.setInt(1, characterId);
      lookup.setString(2, stateKey);
      try (ResultSet rows = lookup.executeQuery()) {
        return rows.next() ? rows.getInt(1) : delta;
      }
    }
  }

  private static void logCashPurchaseInTx(
      Connection connection,
      long accountId,
      int characterId,
      String productId,
      long price,
      long balanceAfter)
      throws SQLException {
    if (!tableExists(connection, "cash_purchase_log")) {
      return;
    }
    String sql =
        "INSERT INTO cash_purchase_log(account_id, character_id, product_id, price_point, cash_point_after, result)"
            + " VALUES(?, ?, ?, ?, ?, 'OK')";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, accountId);
      stmt.setInt(2, characterId);
      stmt.setString(3, productId);
      stmt.setLong(4, price);
      stmt.setLong(5, balanceAfter);
      stmt.executeUpdate();
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean isLuckyOpcode(int opcode) {
    return opcode == OP_LUCKY_CHANGE_NUMBER
        || opcode == OP_LUCKY_DRAW
        || opcode == OP_LUCKY_DRAW_LANTERN
        || opcode == OP_LUCKY_FIX_AFFIX
        || opcode == OP_LUCKY_REROLL_AFFIX
        || opcode == OP_LUCKY_RANK_INFO
        || opcode == OP_LUCKY_LANTERN_RANK;
  }

  private static boolean executeLuckyOperation(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_LUCKY_RANK_INFO || opcode == OP_LUCKY_LANTERN_RANK) {
      LuckyConfig cfg = stateDao.runAtomic(false, P12EconomyService::loadActiveLuckyConfig);
      overrides.put("SyncUI", cfg != null);
      overrides.put("Result", cfg == null ? 1 : 0);
      return true;
    }
    return stateDao.runAtomic(
        true,
        connection -> {
          LuckyConfig cfg = loadActiveLuckyConfig(connection);
          if (cfg == null) {
            throw new BusinessRejectionException("Lucky numbers unconfigured");
          }
          if (opcode == OP_LUCKY_CHANGE_NUMBER) {
            return applyLuckyNumberChoice(connection, characterId, cfg, packet, overrides);
          }
          if (opcode == OP_LUCKY_DRAW || opcode == OP_LUCKY_DRAW_LANTERN) {
            return applyLuckyDraw(connection, characterId, cfg, opcode, overrides);
          }
          return applyLuckyAffixUpdate(connection, characterId, cfg, opcode, overrides);
        });
  }

  private static LuckyConfig loadActiveLuckyConfig(Connection connection) throws SQLException {
    if (!tableExists(connection, "p12_lucky_config")) {
      return null;
    }
    String sql =
        "SELECT round_id, min_number, max_number, draw_cost_gold FROM p12_lucky_config"
            + " WHERE active = 1 ORDER BY round_id DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql);
        ResultSet rows = stmt.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      long min = rows.getLong(2);
      long max = rows.getLong(3);
      long cost = rows.getLong(4);
      if (min >= max || cost <= 0L) {
        return null;
      }
      return new LuckyConfig(rows.getInt(1), min, max, cost);
    }
  }

  private static boolean applyLuckyNumberChoice(
      Connection connection,
      int characterId,
      LuckyConfig cfg,
      Packet packet,
      Map<String, Object> overrides)
      throws SQLException {
    if (packet.bodyLength() < 4) {
      throw new BusinessRejectionException("Missing lucky number");
    }
    long number = new PacketReader(packet.body()).u32();
    if (number < cfg.minNumber() || number > cfg.maxNumber()) {
      throw new BusinessRejectionException("Lucky number out of range");
    }
    insertLuckyRowInTx(connection, characterId, cfg.roundId(), Long.toString(number));
    overrides.put("Number", number);
    return true;
  }

  private static boolean applyLuckyDraw(
      Connection connection,
      int characterId,
      LuckyConfig cfg,
      int opcode,
      Map<String, Object> overrides)
      throws SQLException {
    if (!tableExists(connection, "game_character")) {
      throw new BusinessRejectionException("Character table unavailable");
    }
    deductCurrency(connection, 0L, characterId, new EntitlementOffer("lucky_draw", cfg.drawCostGold(), false));
    long span = cfg.maxNumber() - cfg.minNumber() + 1L;
    long drawn = cfg.minNumber() + Math.floorMod(LUCKY_RNG.nextLong(), span);
    String prefix = opcode == OP_LUCKY_DRAW ? "DRAW:" : "LANTERN:";
    insertLuckyRowInTx(connection, characterId, cfg.roundId(), prefix + drawn);
    int draws = incrementProgressionInTx(connection, characterId, "lucky_draw_count", 1);
    overrides.put("LuckyCount", (long) draws);
    overrides.put("Number", drawn);
    return true;
  }

  private static boolean applyLuckyAffixUpdate(
      Connection connection,
      int characterId,
      LuckyConfig cfg,
      int opcode,
      Map<String, Object> overrides)
      throws SQLException {
    if (!hasLuckyBoardRow(connection, characterId, cfg.roundId())) {
      throw new BusinessRejectionException("No active lucky board");
    }
    boolean fixed = opcode == OP_LUCKY_FIX_AFFIX;
    if (!fixed) {
      deductCurrency(connection, 0L, characterId, new EntitlementOffer("lucky_reroll", cfg.drawCostGold(), false));
    }
    long now = System.currentTimeMillis();
    String sql =
        "INSERT INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at)"
            + " VALUES(?, 'affix_board_fixed', ?, ?, ?) ON CONFLICT(character_id, state_key) DO UPDATE SET"
            + " state_value = excluded.state_value, level_value = excluded.level_value, updated_at = excluded.updated_at";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, Boolean.toString(fixed));
      stmt.setInt(3, fixed ? 1 : 0);
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
    overrides.put("IsFixed", fixed);
    overrides.put("Type", 1L);
    return true;
  }

  private static void insertLuckyRowInTx(
      Connection connection, int characterId, int roundId, String numbersCsv) throws SQLException {
    String sql =
        "INSERT INTO p12_lucky_numbers(character_id, round_id, numbers_csv, status, updated_at)"
            + " VALUES(?, ?, ?, 'PICKED', ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, roundId);
      stmt.setString(3, numbersCsv);
      stmt.setLong(4, System.currentTimeMillis());
      stmt.executeUpdate();
    }
  }

  private static boolean hasLuckyBoardRow(Connection connection, int characterId, int roundId)
      throws SQLException {
    String sql = "SELECT 1 FROM p12_lucky_numbers WHERE character_id = ? AND round_id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, roundId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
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
      if (!relaxAllEdges(edges, distance)) {
        return false;
      }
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
}
