/* 【模块职责】处理交易所查询、金币托管和撮合；真实订单使用整数报价。
 * 【上游入口与下游输出】P12WaveHandlers 分发 0xBB33、0x057A、0xCB21，经 P12StockSaveBridge 变更角色钱包。
 * 【线程模型与不变量】先验证请求再交给单写事务；浮点汇率只供展示，所有成交必须匹配已托管金额。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用 ZenithLedgerRegression 复测精确报价、过量与不足、撤回及竞争成交。
 */

package org.jfzr.feature;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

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
  public static final int OP_LUCKY_CHANGE_NUMBER = ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER;
  public static final int OP_LUCKY_DRAW = ContractAndLuckyService.OP_LUCKY_DRAW;
  public static final int OP_LUCKY_DRAW_LANTERN = ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN;
  public static final int OP_LUCKY_EVENT_EXPIRED = ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED;
  public static final int OP_LUCKY_RANK_INFO = ContractAndLuckyService.OP_LUCKY_RANK_INFO;
  public static final int OP_LUCKY_FIX_AFFIX = ContractAndLuckyService.OP_LUCKY_FIX_AFFIX;
  public static final int OP_LUCKY_LANTERN_RANK = ContractAndLuckyService.OP_LUCKY_LANTERN_RANK;
  public static final int OP_LUCKY_REROLL_AFFIX = ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX;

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

  private static final int MAX_BET_TICKETS_PER_ROUND = 10;
  private static final long MAX_BET_STAKE = 10_000_000L;
  public static final int LUCKY_RANK_ENTRY_TYPE16 = ContractLuckyEngine.LUCKY_RANK_ENTRY_TYPE16;
  public static final int LUCKY_LANTERN_RANK_ENTRY_TYPE16 =
      ContractLuckyEngine.LUCKY_LANTERN_RANK_ENTRY_TYPE16;

  private static final BigInteger FEE_BPS_DENOMINATOR = BigInteger.valueOf(10000L);
  private static final BigInteger MAX_WALLET_GOLD = BigInteger.valueOf(Integer.MAX_VALUE);
  private static final Map<Database, Boolean> BETTING_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  private record BettingRound(int roundId, String state, int winningOption, String winPlayer, int feeBps, long closeAt) {}

  public record PriceEdge(String fromAsset, String toAsset, double rate) {}

  public record ArbitrageAuditResult(int offersAudited, boolean arbitrageDetected) {}

  public record CashExchangeOrderView(
      long orderId, int sellerId, long remainingGold, long remainingDia, float exchangeRate, long expiresAt, String status) {}

  public record BettingPoolSummary(
      int roundId, String state, long totalPoolStake, int totalTickets, long myStake, int myTickets,
      int winningOption, String winPlayerName, double rewardRate) {}

  public record LuckyRankEntry(int rank, int characterId, String characterName, int drawCount, long bestNumber) {}

  private P12EconomyService() {}

  public static void handleWave2(
      P12WaveStateDao stateDao, int characterId, Session clientSession, String systemName,
      Packet packet, Map<String, Object> overrides) {
    if (P12InventoryTransformService.handle(stateDao, characterId, clientSession, systemName, packet, overrides)) {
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

  public static void clearArbitrageCache(Database database) { P12MarketAudit.clearArbitrageCache(database); }

  public static boolean enforceRuntimeArbitrageGuard(P12WaveStateDao stateDao) {
    return P12MarketAudit.enforceRuntimeArbitrageGuard(stateDao);
  }

  public static List<PriceEdge> buildRuntimeShopPriceEdges(P12ContentCatalogDao catalogDao) {
    return P12MarketAudit.buildRuntimeShopPriceEdges(catalogDao);
  }

  public static List<PriceEdge> buildRuntimeShopPriceEdges(List<P12ContentCatalogDao.ShopOfferPrice> offers) {
    return P12MarketAudit.buildRuntimeShopPriceEdges(offers);
  }

  public static ArbitrageAuditResult auditRuntimeShopArbitrage(P12ContentCatalogDao catalogDao) {
    return P12MarketAudit.auditRuntimeShopArbitrage(catalogDao);
  }

  public static ArbitrageAuditResult auditShopSnapshot(List<P12ContentCatalogDao.ShopOfferPrice> offers) {
    return P12MarketAudit.auditShopSnapshot(offers);
  }

  public static int expireCashExchangeOrders(P12WaveStateDao stateDao, long nowMillis) {
    return P12CashExchange.expireStaleOrders(stateDao, nowMillis);
  }

  public static List<CashExchangeOrderView> listActiveCashExchangeOrders(
      P12WaveStateDao stateDao, int characterId, boolean all) {
    return P12CashExchange.listActiveOrders(stateDao, characterId, all);
  }

  public static int loadCashShopQuotaUsed(P12WaveStateDao stateDao, int characterId, String quotaKey) {
    return P12EntitlementTransactions.loadQuotaState(stateDao, characterId, quotaKey).usedCount();
  }

  public static boolean verifyUidConservation(
      Set<Long> beforePartyA, Set<Long> beforePartyB, Set<Long> afterPartyA, Set<Long> afterPartyB) {
    return P12MarketAudit.verifyUidConservation(beforePartyA, beforePartyB, afterPartyA, afterPartyB);
  }

  public static boolean verifyCashExchangeConservation(
      long sellerGoldBefore, long sellerDiaBefore, long buyerGoldBefore, long buyerDiaBefore,
      long sellerGoldAfter, long sellerDiaAfter, long buyerGoldAfter, long buyerDiaAfter,
      long escrowedGoldDelta, long feeDia) {
    return P12MarketAudit.verifyCashExchangeConservation(
        sellerGoldBefore, sellerDiaBefore, buyerGoldBefore, buyerDiaBefore,
        sellerGoldAfter, sellerDiaAfter, buyerGoldAfter, buyerDiaAfter, escrowedGoldDelta, feeDia);
  }

  public static boolean verifyBettingPoolConservation(long totalPoolStake, long totalPayout, long feeCollected) {
    return P12MarketAudit.verifyBettingPoolConservation(totalPoolStake, totalPayout, feeCollected);
  }

  public static boolean hasNegativeWeightArbitrageCycle(List<PriceEdge> edges) {
    return P12MarketAudit.hasNegativeWeightArbitrageCycle(edges);
  }

  private static void ensureBettingSchema(P12WaveStateDao stateDao) {
    if (stateDao == null || stateDao.database() == null) {
      return;
    }
    Database db = stateDao.database();
    if (Boolean.TRUE.equals(BETTING_SCHEMA_READY.get(db))) {
      return;
    }
    stateDao.runAtomic(true, connection -> {
      try (Statement st = connection.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS p12_betting_round ("
            + "round_id INTEGER PRIMARY KEY, state TEXT NOT NULL, winning_option INTEGER NOT NULL DEFAULT -1,"
            + " win_player_name TEXT NOT NULL DEFAULT '', fee_bps INTEGER NOT NULL DEFAULT 0,"
            + " close_at INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
      }
      return null;
    });
    BETTING_SCHEMA_READY.put(db, Boolean.TRUE);
  }

  public static void openBettingRound(P12WaveStateDao stateDao, int roundId, long closeAtMillis, int feeBps) {
    ensureBettingSchema(stateDao);
    int safeFee = Math.max(0, Math.min(10000, feeBps));
    long now = System.currentTimeMillis();
    stateDao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR REPLACE INTO p12_betting_round(round_id,state,winning_option,win_player_name,fee_bps,close_at,updated_at)"
              + " VALUES(?, 'OPEN', -1, '', ?, ?, ?)")) {
        ps.setInt(1, roundId);
        ps.setInt(2, safeFee);
        ps.setLong(3, Math.max(0L, closeAtMillis));
        ps.setLong(4, now);
        ps.executeUpdate();
      }
      return null;
    });
  }

  public static void closeBettingRound(P12WaveStateDao stateDao, int roundId) {
    ensureBettingSchema(stateDao);
    stateDao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE p12_betting_round SET state = 'CLOSED', updated_at = ? WHERE round_id = ? AND state = 'OPEN'")) {
        ps.setLong(1, System.currentTimeMillis());
        ps.setInt(2, roundId);
        ps.executeUpdate();
      }
      return null;
    });
  }

  public static void settleBettingRound(P12WaveStateDao stateDao, int roundId, int winningOption, String winPlayer) {
    ensureBettingSchema(stateDao);
    stateDao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE p12_betting_round SET state = 'SETTLED', winning_option = ?, win_player_name = ?, updated_at = ?"
              + " WHERE round_id = ? AND state IN ('OPEN','CLOSED')")) {
        ps.setInt(1, winningOption);
        ps.setString(2, winPlayer == null ? "" : winPlayer);
        ps.setLong(3, System.currentTimeMillis());
        ps.setInt(4, roundId);
        ps.executeUpdate();
      }
      return null;
    });
  }

  public static BettingPoolSummary loadBettingPoolSummary(P12WaveStateDao stateDao, int roundId, int characterId) {
    ensureBettingSchema(stateDao);
    return stateDao.runAtomic(false, conn -> readBettingPoolInTx(conn, roundId, characterId));
  }

  private static boolean handleBettingAndLucky(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_BETTING_REQUEST) {
      return handleBettingRequest(stateDao, characterId, packet, overrides);
    }
    if (opcode == OP_BETTING_REWARD) {
      return handleBettingReward(stateDao, characterId, overrides);
    }
    if (opcode == OP_BETTING_INFO || opcode == OP_BETTING_GUILD_COMP_INFO) {
      BettingPoolSummary pool = loadBettingPoolSummary(stateDao, 0, characterId);
      int stateCode = switch (pool.state()) {
        case "OPEN" -> 1;
        case "CLOSED" -> 2;
        case "SETTLED" -> 3;
        default -> pool.myTickets() > 0 ? 1 : 0;
      };
      overrides.put("TotalTicketCount", (long) pool.totalTickets());
      overrides.put("MyBettedTicketCount", (long) pool.myTickets());
      overrides.put("MyBettableTicketCount", Math.max(0L, (long) MAX_BET_TICKETS_PER_ROUND - pool.myTickets()));
      overrides.put("BettingState", stateCode);
      overrides.put("WinCaseIndex", (long) Math.max(0, pool.winningOption()));
      overrides.put("WinCasePlayerId", pool.winPlayerName());
      overrides.put("RewardRate", pool.rewardRate());
      return true;
    }
    return ContractAndLuckyService.handleWave2Lucky(
        stateDao == null ? null : stateDao.database(), characterId, packet, overrides);
  }

  private static boolean handleBettingRequest(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    if (!P12StockSaveBridge.isEnabled()) {
      overrides.put("Result", 1);
      return true;
    }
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
    ensureBettingSchema(stateDao);
    if (!placeBettingStakeAtomic(stateDao, characterId, bettingType, stake)) {
      overrides.put("Result", 1);
      return true;
    }
    overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    overrides.put("Result", 0);
    return true;
  }

  private static boolean placeBettingStakeAtomic(
      P12WaveStateDao stateDao, int characterId, int optionId, long stake) {
    if (stateDao == null || characterId <= 0 || stake <= 0L || stake > Integer.MAX_VALUE) {
      return false;
    }
    if (!enforceRuntimeArbitrageGuard(stateDao)) {
      return false;
    }
    long now = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(true, conn ->
          placeBettingStakeInTx(conn, characterId, optionId, stake, now));
    } catch (BusinessRejectionException rejected) {
      return false;
    }
  }

  private static boolean placeBettingStakeInTx(
      Connection conn, int characterId, int optionId, long stake, long now) throws SQLException {
    if (!hasStockWallet(conn, characterId)) {
      return false;
    }
    BettingRound active = loadLatestBettingRound(conn);
    int roundId = 1;
    if (active != null) {
      boolean closed = !"OPEN".equals(active.state())
          || (active.closeAt() > 0L && now >= active.closeAt());
      if (closed) {
        return false;
      }
      roundId = active.roundId();
    }
    if (countCharacterRoundTickets(conn, characterId, roundId) >= MAX_BET_TICKETS_PER_ROUND) {
      return false;
    }
    long nextGold = StockLedgerRows.adjustCharacterWallet(conn, characterId, -stake, 0L)[0];
    long ticketId = StockLedgerRows.insertBettingTicketInTx(
        conn, characterId, roundId, optionId, stake, now);
    if (ticketId <= 0L) {
      throw new BusinessRejectionException("Failed to persist betting ticket");
    }
    String poolAccount = bettingPoolAccount(roundId);
    var ledger = new UnifiedGameLedgerRepository(
        conn, OP_BETTING_REQUEST, "bet:stake:" + roundId + ":" + ticketId);
    long poolAfter = Math.addExact(queryBettingPoolBalance(conn, poolAccount), stake);
    ledger.transfer(
        UnifiedGameLedgerRepository.player(characterId), poolAccount, "GOLD", 0L, stake, nextGold, poolAfter);
    return true;
  }

  private static boolean hasStockWallet(Connection conn, int characterId) throws SQLException {
    return TradeModels.tableExists(conn, "game_character")
        && hasColumn(conn, "game_character", "dia")
        && StockLedgerRows.hasStockCharacter(conn, characterId);
  }

  private static int countCharacterRoundTickets(Connection conn, int characterId, int roundId)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM p12_betting_ticket WHERE character_id = ? AND round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String bettingPoolAccount(int roundId) {
    return "betting:round:" + roundId;
  }

  private static long queryBettingPoolBalance(Connection conn, String poolAccount) throws SQLException {
    String sql = "SELECT COALESCE(SUM(CASE WHEN sink_account = ? AND side = 1 THEN delta_amount"
        + " WHEN source_account = ? AND side = -1 THEN delta_amount ELSE 0 END), 0)"
        + " FROM economy_double_entry_journal";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, poolAccount);
      ps.setString(2, poolAccount);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean handleBettingReward(
      P12WaveStateDao stateDao, int characterId, Map<String, Object> overrides) {
    ensureBettingSchema(stateDao);
    BettingRound latest = stateDao.runAtomic(false, P12EconomyService::loadLatestBettingRound);
    if (latest == null) {
      var stock = P12StockSaveBridge.claimBettingRewardAtomic(stateDao, characterId);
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
    if (!P12StockSaveBridge.isEnabled()) {
      overrides.put("IsSucceeded", false);
      overrides.put("Result", 1);
      return true;
    }
    long payout = claimSettledBettingPayoutAtomic(stateDao, characterId);
    if (payout <= 0L) {
      overrides.put("IsSucceeded", false);
      overrides.put("Result", 1);
      return true;
    }
    overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    overrides.put("IsSucceeded", true);
    stateDao.putPreference(characterId, "betting_last_reward", "CLAIMED");
    return true;
  }

  private static long claimSettledBettingPayoutAtomic(P12WaveStateDao stateDao, int characterId) {
    long now = System.currentTimeMillis();
    try {
      return stateDao.runAtomic(true, conn -> {
        if (!hasStockWallet(conn, characterId)) {
          return 0L;
        }
        int roundId = findClaimableSettledRound(conn, characterId);
        if (roundId <= 0) {
          return 0L;
        }
        BettingRound round = loadBettingRoundById(conn, roundId);
        if (round == null || !"SETTLED".equals(round.state())) {
          return 0L;
        }
        long[] pools = readRoundPools(conn, roundId, round.winningOption());
        long totalPool = pools[0];
        long distributable = computeDistributablePool(totalPool, round.feeBps());
        long winningPool = pools[1];
        long payout = settleCharacterTicketsInTx(
            conn, characterId, roundId, round.winningOption(), totalPool, distributable, winningPool, now);
        if (payout > 0L) {
          long[] after = StockLedgerRows.adjustCharacterWallet(conn, characterId, payout, 0L);
          if (UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(conn)) {
            StockIdentity.assertWallet(conn, characterId, after[0], after[1]);
          }
          String poolAccount = bettingPoolAccount(roundId);
          var ledger = new UnifiedGameLedgerRepository(
              conn, OP_BETTING_REWARD, "bet:payout:" + roundId + ":" + characterId);
          long poolAfter = Math.max(0L, queryBettingPoolBalance(conn, poolAccount) - payout);
          ledger.transfer(
              poolAccount, UnifiedGameLedgerRepository.player(characterId), "GOLD", 0L, payout, poolAfter, after[0]);
        }
        return payout;
      });
    } catch (BusinessRejectionException rejected) {
      return 0L;
    }
  }

  public static long computeDistributablePool(long totalPool, int feeBps) {
    if (totalPool <= 0L) {
      return 0L;
    }
    int safeFeeBps = Math.max(0, Math.min(10000, feeBps));
    BigInteger total = BigInteger.valueOf(totalPool);
    BigInteger fee = total.multiply(BigInteger.valueOf(safeFeeBps)).divide(FEE_BPS_DENOMINATOR);
    return total.subtract(fee).longValueExact();
  }

  public static long computeTicketPayout(long stake, long distributable, long winPool) {
    if (stake <= 0L || distributable <= 0L || winPool <= 0L) {
      return 0L;
    }
    BigInteger exact =
        BigInteger.valueOf(stake)
            .multiply(BigInteger.valueOf(distributable))
            .divide(BigInteger.valueOf(winPool));
    if (exact.signum() < 0 || exact.compareTo(MAX_WALLET_GOLD) > 0) {
      throw new BusinessRejectionException("Betting ticket payout exceeds wallet ceiling");
    }
    return exact.longValueExact();
  }

  private static int findClaimableSettledRound(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT t.round_id FROM p12_betting_ticket t JOIN p12_betting_round r ON r.round_id = t.round_id"
        + " WHERE t.character_id = ? AND t.status = 'PLACED' AND r.state = 'SETTLED' ORDER BY t.ticket_id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long settleCharacterTicketsInTx(
      Connection conn, int characterId, int roundId, int winOpt,
      long totalPool, long distributable, long winPool, long now)
      throws SQLException {
    long totalPayout = 0L;
    boolean refundAll = winPool == 0L && totalPool > 0L;
    List<long[]> tickets = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT ticket_id, option_id, stake FROM p12_betting_ticket"
            + " WHERE character_id = ? AND round_id = ? AND status = 'PLACED' ORDER BY ticket_id ASC")) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          tickets.add(new long[] {rs.getLong(1), rs.getInt(2), rs.getLong(3)});
        }
      }
    }
    for (long[] t : tickets) {
      totalPayout = Math.addExact(
          totalPayout, settleSingleTicketInTx(conn, t, winOpt, refundAll, distributable, winPool, now));
    }
    return totalPayout;
  }

  private static long settleSingleTicketInTx(
      Connection conn, long[] ticket, int winOpt, boolean refundAll, long distributable, long winPool, long now)
      throws SQLException {
    boolean won = !refundAll && ticket[1] == winOpt && winPool > 0L;
    String nextStatus = "LOST";
    if (refundAll) {
      nextStatus = "REFUNDED";
    } else if (won) {
      nextStatus = "CLAIMED";
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE p12_betting_ticket SET status = ?, updated_at = ? WHERE ticket_id = ? AND status = 'PLACED'")) {
      up.setString(1, nextStatus);
      up.setLong(2, now);
      up.setLong(3, ticket[0]);
      if (up.executeUpdate() != 1) {
        return 0L;
      }
    }
    if (refundAll) {
      return ticket[2];
    }
    if (!won) {
      return 0L;
    }
    return BigInteger.valueOf(ticket[2])
        .multiply(BigInteger.valueOf(distributable))
        .divide(BigInteger.valueOf(winPool))
        .longValueExact();
  }

  private static BettingRound loadLatestBettingRound(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_round")) {
      return null;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT round_id, state, winning_option, win_player_name, fee_bps, close_at"
            + " FROM p12_betting_round ORDER BY round_id DESC LIMIT 1");
        ResultSet rs = ps.executeQuery()) {
      return rs.next()
          ? new BettingRound(rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getInt(5), rs.getLong(6))
          : null;
    }
  }

  private static BettingRound loadBettingRoundById(Connection conn, int roundId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT round_id, state, winning_option, win_player_name, fee_bps, close_at"
            + " FROM p12_betting_round WHERE round_id = ?")) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new BettingRound(rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getInt(5), rs.getLong(6))
            : null;
      }
    }
  }

  private static long[] readRoundPools(Connection conn, int roundId, int winOpt) throws SQLException {
    String sql = "SELECT COALESCE(SUM(stake),0), COALESCE(SUM(CASE WHEN option_id=? THEN stake ELSE 0 END),0)"
        + " FROM p12_betting_ticket WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, winOpt);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  private static BettingPoolSummary readBettingPoolInTx(Connection conn, int requestedRound, int characterId)
      throws SQLException {
    BettingRound round = requestedRound > 0 ? loadBettingRoundById(conn, requestedRound) : loadLatestBettingRound(conn);
    int roundId = round != null ? round.roundId() : (requestedRound > 0 ? requestedRound : 1);
    long totalStake = 0L;
    int totalCount = 0;
    long myStake = 0L;
    int myCount = 0;
    String sql = "SELECT COUNT(*), COALESCE(SUM(stake),0),"
        + " COALESCE(SUM(CASE WHEN character_id=? THEN 1 ELSE 0 END),0),"
        + " COALESCE(SUM(CASE WHEN character_id=? THEN stake ELSE 0 END),0)"
        + " FROM p12_betting_ticket WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, characterId);
      ps.setInt(3, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          totalCount = rs.getInt(1);
          totalStake = rs.getLong(2);
          myCount = rs.getInt(3);
          myStake = rs.getLong(4);
        }
      }
    }
    double rate = 0.0;
    if (round != null && round.winningOption() >= 0) {
      long[] pools = readRoundPools(conn, roundId, round.winningOption());
      long dist = computeDistributablePool(pools[0], round.feeBps());
      rate = pools[1] > 0L ? (double) dist / (double) pools[1] : 0.0;
    }
    return new BettingPoolSummary(roundId, round == null ? "" : round.state(), totalStake, totalCount,
        myStake, myCount, round == null ? -1 : round.winningOption(), round == null ? "" : round.winPlayer(), rate);
  }

  public static List<LuckyRankEntry> loadLuckyLeaderboard(P12WaveStateDao stateDao, boolean lantern, int limit) {
    if (stateDao == null || limit <= 0) {
      return List.of();
    }
    try {
      return ContractAndLuckyService.loadLuckyLeaderboard(stateDao.database(), lantern, limit);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load lucky leaderboard", failure);
    }
  }

  private static boolean hasColumn(Connection conn, String table, String column) throws SQLException {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private static long readBettingStake(byte[] body) {
    if (body == null || body.length < 8) {
      return 0L;
    }
    PacketReader reader = new PacketReader(body);
    reader.u32();
    if (body.length == 8) {
      long rawStake = reader.u32();
      return rawStake > 0L && rawStake <= MAX_BET_STAKE ? rawStake : 0L;
    }
    if (body.length < 12) {
      return 0L;
    }
    int tag16 = reader.u16();
    int type16 = reader.u16();
    if (type16 == 14652 && tag16 > 0) {
      long count = reader.u32();
      return count > 0L && count <= 1000L ? count * 100L : 0L;
    }
    if (tag16 != 0 || type16 != 0) {
      return 0L;
    }
    if (body.length == 12) {
      long stake32 = reader.u32();
      return stake32 > 0L && stake32 <= MAX_BET_STAKE ? stake32 : 0L;
    }
    if (body.length == 16) {
      long stake64 = reader.u64();
      return stake64 > 0L && stake64 <= MAX_BET_STAKE ? stake64 : 0L;
    }
    return 0L;
  }
}
