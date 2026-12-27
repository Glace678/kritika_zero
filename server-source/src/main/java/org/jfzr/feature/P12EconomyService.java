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
import org.jfzr.economy.TradeModels;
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

  private static final SecureRandom LUCKY_RNG = new SecureRandom();

  private record LuckyConfig(int roundId, long minNumber, long maxNumber, long drawCostGold) {}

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
    if (P12CashExchange.handleCashExchange(stateDao, characterId, clientSession, packet, overrides)) {
      return;
    }
    if (handleBettingAndLucky(stateDao, characterId, packet, overrides)) {
      return;
    }
    P12CashShop.handleCashShop(stateDao, characterId, packet.opcode(), packet, overrides);
  }

  public static void clearArbitrageCache(Database database) {
    P12MarketAudit.clearArbitrageCache(database);
  }

  /**
   * Live runtime arbitrage guard wired into Wave 2 shop/purchase flows. Audits real NPC shop
   * buy/sell tables in {@link P12ContentCatalogDao} once per database and rejects exploits.
   */
  public static boolean enforceRuntimeArbitrageGuard(P12WaveStateDao stateDao) {
    return P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao);
  }

  /** Builds directed GOLD <-> ITEM conversion edges from real runtime NPC shop pricing tables. */
  public static List<PriceEdge> buildRuntimeShopPriceEdges(P12ContentCatalogDao catalogDao) {
    return P12MarketAudit.buildRuntimeShopPriceEdges(catalogDao);
  }

  /** Builds directed GOLD <-> ITEM conversion edges from an already-loaded shop offer snapshot. */
  public static List<PriceEdge> buildRuntimeShopPriceEdges(
      List<P12ContentCatalogDao.ShopOfferPrice> offers) {
    return P12MarketAudit.buildRuntimeShopPriceEdges(offers);
  }

  /**
   * Executes non-tautological Bellman-Ford negative-weight cycle detection against actual
   * runtime NPC shop buy/sell pricing tables in a single database read.
   */
  public static ArbitrageAuditResult auditRuntimeShopArbitrage(P12ContentCatalogDao catalogDao) {
    return P12MarketAudit.auditRuntimeShopArbitrage(catalogDao);
  }

  // 全量 Bellman-Ford 之外，NPC 直接回售环使用整数比较，不让相对误差吞掉大额订单的一金币利润。
  public static ArbitrageAuditResult auditShopSnapshot(List<P12ContentCatalogDao.ShopOfferPrice> offers) {
    return P12MarketAudit.auditShopSnapshot(offers);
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
    if (!TradeModels.tableExists(connection, "p12_lucky_config")) {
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
    if (!TradeModels.tableExists(connection, "game_character")) {
      throw new BusinessRejectionException("Character table unavailable");
    }
    var fee = new P12EntitlementTransactions.EntitlementOffer("lucky_draw", cfg.drawCostGold(), false);
    P12EntitlementTransactions.deductCurrency(connection, 0L, characterId, fee);
    long span = cfg.maxNumber() - cfg.minNumber() + 1L;
    long drawn = cfg.minNumber() + Math.floorMod(LUCKY_RNG.nextLong(), span);
    String prefix = opcode == OP_LUCKY_DRAW ? "DRAW:" : "LANTERN:";
    insertLuckyRowInTx(connection, characterId, cfg.roundId(), prefix + drawn);
    int draws = P12EntitlementTransactions.incrementProgressionInTx(
        connection, characterId, "lucky_draw_count", 1);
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
      var fee = new P12EntitlementTransactions.EntitlementOffer("lucky_reroll", cfg.drawCostGold(), false);
      P12EntitlementTransactions.deductCurrency(connection, 0L, characterId, fee);
    }
    long now = System.currentTimeMillis();
    String sql =
        "INSERT INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at)"
            + " VALUES(?, 'affix_board_fixed', ?, ?, ?) ON CONFLICT(character_id, state_key) DO UPDATE SET"
            + " state_value = excluded.state_value, level_value = excluded.level_value,"
            + " updated_at = excluded.updated_at";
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
    return P12MarketAudit.verifyUidConservation(beforePartyA, beforePartyB, afterPartyA, afterPartyB);
  }

  /**
   * Bellman-Ford arbitrage detector: returns {@code true} if the price graph contains any
   * buy-low/sell-high cycle whose multiplicative gain exceeds {@code 1.0 + 1e-9}.
   */
  public static boolean hasNegativeWeightArbitrageCycle(List<PriceEdge> edges) {
    return P12MarketAudit.hasNegativeWeightArbitrageCycle(edges);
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
