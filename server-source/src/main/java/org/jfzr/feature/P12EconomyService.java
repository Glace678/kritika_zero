/* 【模块职责】处理交易所查询、金币托管和撮合；真实订单使用整数报价。
 * 【上游入口与下游输出】P12WaveHandlers 分发 0xBB33、0x057A、0xCB21，经 P12StockSaveBridge 变更角色钱包。
 * 【线程模型与不变量】先验证请求再交给单写事务；浮点汇率只供展示，所有成交必须匹配已托管金额。
 * 【安全修改指南（供人类与轻量 AI 阅读）】用 ZenithLedgerRegression 复测精确报价、过量与不足、撤回及竞争成交。
 */

package org.jfzr.feature;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EconomyEnvelope;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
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
  public static final int OP_LUCKY_CHANGE_NUMBER = 0x1D57;
  public static final int OP_LUCKY_DRAW = 0x244C;
  public static final int OP_LUCKY_DRAW_LANTERN = 0x42CB;
  public static final int OP_LUCKY_RANK_INFO = 0x59DC;
  public static final int OP_LUCKY_FIX_AFFIX = 0xC15E;
  public static final int OP_LUCKY_LANTERN_RANK = 0xCA27;
  public static final int OP_LUCKY_REROLL_AFFIX = 0xCD42;

  public static final int OP_CASHSHOP_PERIOD_PKG = 0x0040;
  public static final int OP_CASHSHOP_PERIOD_PKG_REWARD = 0x3287;
  public static final int OP_CASHSHOP_CHECK_BUYABLE = 0x0353;
  public static final int OP_CASHSHOP_EXPAND_SOUL = 0x05D2;
  public static final int OP_CASHSHOP_POINT_REFUND_LIST = 0x1BAD;
  public static final int OP_CASHSHOP_RENEW_INTRUSION = 0x2184;
  public static final int OP_CASHSHOP_CONTRACT_EXTEND = 0x2263;
  public static final int OP_CASHSHOP_AUTO_POST_REWARD_LIST = 0x2446;
  public static final int OP_CASHSHOP_CHECK_CONSTRAINT = 0x279C;
  public static final int OP_CASHSHOP_LIST_CUSTOM_PACKAGE = 0x321F;
  public static final int OP_CASHSHOP_PRODUCT_INFO = 0x40FF;
  public static final int OP_CASHSHOP_VIP_BOOST = 0x4977;
  public static final int OP_CASHSHOP_DISCOUNT_COUPON_LIST = 0x4B54;
  public static final int OP_CASHSHOP_HOT_LIST = 0x535C;
  public static final int OP_CASHSHOP_CANCEL_PURCHASE = 0x5706;
  public static final int OP_CASHSHOP_POPUP_CLOSE = 0x5824;
  public static final int OP_CASHSHOP_POPUP_PRODUCT_LIST = 0x5829;
  public static final int OP_CASHSHOP_DELETE_EXPIRED_EVENT = 0x762E;
  public static final int OP_CASHSHOP_BANK_EXPAND = 0x7E88;
  public static final int OP_CASHSHOP_CHARGE_CASH = 0x890F;
  public static final int OP_CASHSHOP_MAIN_HOT_LIST = 0x8A49;
  public static final int OP_CASHSHOP_RESET_GACHA_BOARD = 0x8A88;
  public static final int OP_CASHSHOP_VIP_STEP_UP = 0xA2CB;
  public static final int OP_CASHSHOP_BOOKMARK_FONT = 0xA99D;
  public static final int OP_CASHSHOP_PLANT_SLOT = 0xC6C4;
  public static final int OP_CASHSHOP_MULTI_PET = 0xC6D4;
  public static final int OP_CASHSHOP_POINT_LIST = 0xC9FE;
  public static final int OP_CASHSHOP_POPUP_OPEN = 0xCC79;
  public static final int OP_CASHSHOP_FINALIZE_CHARGE_CASH = 0xD433;
  public static final int OP_CASHSHOP_ACTIVE_POPUP = 0xD5B9;
  public static final int OP_CASHSHOP_BUY_CUSTOM = 0xE0E9;
  public static final int OP_CASHSHOP_ADD_PLAYER_SLOT = 0xE2C7;
  public static final int OP_CASHSHOP_BUY_BATTLE_PASS = 0xE58D;
  public static final int OP_CASHSHOP_USE_COUPON = 0xE700;
  public static final int OP_CASHSHOP_REALTIME_HOT_LIST = 0xF2AC;
  public static final int OP_CASHSHOP_COMBO_PACKAGE_LIST = 0xFA3F;
  public static final int OP_CASHSHOP_EXPAND_AVATAR_QS = 0xFD93;

  private static final int MAX_BET_TICKETS_PER_ROUND = 10;
  private static final long MAX_BET_STAKE = 10_000_000L;
  private static final int MAX_BETTING_PAYLOAD_BYTES = 4096;
  private static final String VALID_TICKET_STATUS_SQL = "('PLACED','CLAIMED','LOST','REFUNDED')";
  public static final int BETTING_CASE_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::BettingCaseInfo");
  public static final int GUILD_COMP_BETTING_INFO_TYPE16 =
      OpcodeHash.hash16("Apple::GuildCompetitionBettingInfo");
  public static final int LUCKY_RANK_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::LuckyNumbersRankInfo");
  public static final int LUCKY_LANTERN_RANK_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::LuckyLanternRankInfo");
  public static final int CASHSHOP_CONSTRAINT_ENTRY_TYPE16 =
      OpcodeHash.hash16("Apple::CashShopPurchaseConstraintInfo");
  public static final int CHARGED_INFO_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::CashShopChargedInfo");
  public static final int POINT_REFUND_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::CashShopPointRefundInfo");
  public static final int POINT_LIST_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::CashShopPointInfo");

  private static final String LUCKY_LEDGER_SINK = "sink:lucky";
  private static final AtomicLong LUCKY_LEDGER_SEQ = new AtomicLong();
  private static final SecureRandom LUCKY_RNG = new SecureRandom();
  private static final BigInteger FEE_BPS_DENOMINATOR = BigInteger.valueOf(10000L);
  private static final Map<Database, Boolean> BETTING_SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<Session, Integer> LAST_ENVELOPE_SEQ =
      Collections.synchronizedMap(new WeakHashMap<>());

  private record LuckyConfig(int roundId, long minNumber, long maxNumber, long drawCostGold, long fixCostGold) {}

  private record BettingRound(
      int roundId, String state, int winningOption, String winPlayer, int feeBps, long closeAt,
      long settledTotalPool, long settledWinPool) {}

  private record BettingCaseStat(int optionId, int ticketCount, long totalStake, int bettorCount) {}

  private record GuildCompBettingEntry(
      int roundId, int stateCode, long totalStake, int totalTickets, long winningOption, int feeBps, long closeAt) {}

  public record PriceEdge(String fromAsset, String toAsset, double rate) {}

  public record ArbitrageAuditResult(int offersAudited, boolean arbitrageDetected) {}

  public record CashExchangeOrderView(
      long orderId, int sellerId, long remainingGold, long remainingDia, float exchangeRate, long expiresAt, String status) {}

  public record BettingPoolSummary(
      int roundId, String state, long totalPoolStake, int totalTickets, long myStake, int myTickets,
      int winningOption, String winPlayerName, double rewardRate) {}

  public record LuckyRankEntry(int rank, int characterId, String characterName, int drawCount, long bestNumber) {}

  public record RebateClaimResult(
      boolean claimed, int resultCode, int claimedCount, long claimedPoints, long cashPointAfter) {}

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
    if (handleBettingAndLucky(stateDao, characterId, clientSession, packet, overrides)) {
      return;
    }
    if ("CashShopSystem".equals(systemName) || systemName == null || systemName.isEmpty()) {
      P12CashShop.handleCashShop(stateDao, characterId, clientSession, packet.opcode(), packet, overrides);
    }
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

  public static RebateClaimResult claimCashShopPointRebates(P12WaveStateDao stateDao, int characterId) {
    return P12EntitlementTransactions.claimPendingRebatesAtomic(stateDao, characterId, 0L);
  }

  public static RebateClaimResult claimCashShopPointRebates(
      P12WaveStateDao stateDao, int characterId, long ledgerId) {
    return P12EntitlementTransactions.claimPendingRebatesAtomic(stateDao, characterId, ledgerId);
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
            + " close_at INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,"
            + " settled_total_pool INTEGER NOT NULL DEFAULT -1, settled_win_pool INTEGER NOT NULL DEFAULT -1)");
      }
      if (!hasColumn(connection, "p12_betting_round", "settled_total_pool")) {
        try (Statement st = connection.createStatement()) {
          st.execute("ALTER TABLE p12_betting_round ADD COLUMN settled_total_pool INTEGER NOT NULL DEFAULT -1");
        }
      }
      if (!hasColumn(connection, "p12_betting_round", "settled_win_pool")) {
        try (Statement st = connection.createStatement()) {
          st.execute("ALTER TABLE p12_betting_round ADD COLUMN settled_win_pool INTEGER NOT NULL DEFAULT -1");
        }
      }
      return null;
    });
    BETTING_SCHEMA_READY.put(db, Boolean.TRUE);
  }

  public static void openBettingRound(P12WaveStateDao stateDao, int roundId, long closeAtMillis, int feeBps) {
    if (roundId <= 0) {
      throw new BusinessRejectionException("Invalid betting roundId: " + roundId);
    }
    ensureBettingSchema(stateDao);
    int safeFee = Math.max(0, Math.min(10000, feeBps));
    long now = System.currentTimeMillis();
    stateDao.runAtomic(true, conn -> {
      BettingRound existing = loadBettingRoundById(conn, roundId);
      if (existing != null) {
        throw new BusinessRejectionException(
            "Betting round already exists in state " + existing.state() + ": " + roundId);
      }
      if (countRoundTickets(conn, roundId) > 0) {
        throw new BusinessRejectionException("Betting round already has historical tickets: " + roundId);
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT OR IGNORE INTO p12_betting_round(round_id,state,winning_option,win_player_name,fee_bps,close_at,updated_at)"
              + " VALUES(?, 'OPEN', -1, '', ?, ?, ?)")) {
        ps.setInt(1, roundId);
        ps.setInt(2, safeFee);
        ps.setLong(3, Math.max(0L, closeAtMillis));
        ps.setLong(4, now);
        if (ps.executeUpdate() != 1) {
          BettingRound conflict = loadBettingRoundById(conn, roundId);
          String state = conflict == null ? "UNKNOWN" : conflict.state();
          throw new BusinessRejectionException(
              "Betting round already exists and cannot be reopened: roundId=" + roundId + ", state=" + state);
        }
      }
      return null;
    });
  }

  private static int countRoundTickets(Connection conn, int roundId) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return 0;
    }
    String sql = "SELECT COUNT(*) FROM p12_betting_ticket WHERE round_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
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
      long[] pools = readPendingRoundPools(conn, roundId, winningOption);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE p12_betting_round SET state = 'SETTLED', winning_option = ?, win_player_name = ?,"
              + " settled_total_pool = ?, settled_win_pool = ?, updated_at = ?"
              + " WHERE round_id = ? AND state IN ('OPEN','CLOSED')")) {
        ps.setInt(1, winningOption);
        ps.setString(2, winPlayer == null ? "" : winPlayer);
        ps.setLong(3, pools[0]);
        ps.setLong(4, pools[1]);
        ps.setLong(5, System.currentTimeMillis());
        ps.setInt(6, roundId);
        ps.executeUpdate();
      }
      return null;
    });
  }

  public static BettingPoolSummary loadBettingPoolSummary(P12WaveStateDao stateDao, int roundId, int characterId) {
    ensureBettingSchema(stateDao);
    return stateDao.runAtomic(false, conn -> readBettingPoolInTx(conn, roundId, characterId));
  }

  public static boolean hasPendingBettingTickets(P12WaveStateDao stateDao, long charId) {
    if (stateDao == null || charId <= 0L) {
      return false;
    }
    return stateDao.runAtomic(false, conn -> hasPendingBettingTickets(conn, charId));
  }

  public static boolean hasPendingBettingTickets(Connection conn, long charId) throws SQLException {
    Objects.requireNonNull(conn, "connection");
    if (charId <= 0L || !TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return false;
    }
    String sql = "SELECT 1 FROM p12_betting_ticket WHERE character_id = ? AND status = 'PLACED' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static byte[] verifyWriteEnvelope(
      Session clientSession, Packet packet, int minBytes, int maxBytes) {
    if (packet == null) {
      return null;
    }
    byte[] body = EconomyEnvelope.body(clientSession, packet, minBytes, maxBytes);
    if (body == null) {
      return null;
    }
    if (clientSession != null && clientSession.channel() != null) {
      byte[] raw = packet.body();
      int seq = Byte.toUnsignedInt(raw[raw.length - 3]);
      synchronized (LAST_ENVELOPE_SEQ) {
        Integer prev = LAST_ENVELOPE_SEQ.get(clientSession);
        if (prev != null && prev == seq) {
          return null;
        }
        LAST_ENVELOPE_SEQ.put(clientSession, seq);
      }
    }
    return body;
  }

  private static boolean handleBettingAndLucky(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_BETTING_REQUEST) {
      return handleBettingRequest(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_BETTING_REWARD) {
      return handleBettingReward(stateDao, characterId, clientSession, packet, overrides);
    }
    if (opcode == OP_BETTING_INFO) {
      return handleBettingInfo(stateDao, characterId, overrides);
    }
    if (opcode == OP_BETTING_GUILD_COMP_INFO) {
      return handleGuildCompetitionBettingInfo(stateDao, overrides);
    }
    return handleLuckyNumbers(stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  private static int bettingStateCode(String state) {
    return switch (state) {
      case "OPEN" -> 1;
      case "CLOSED" -> 2;
      case "SETTLED" -> 3;
      default -> 0;
    };
  }

  private static boolean handleBettingInfo(
      P12WaveStateDao stateDao, int characterId, Map<String, Object> overrides) {
    ensureBettingSchema(stateDao);
    stateDao.runAtomic(false, conn -> {
      populateBettingInfoInTx(conn, characterId, overrides);
      return null;
    });
    return true;
  }

  private static void populateBettingInfoInTx(
      Connection conn, int characterId, Map<String, Object> overrides) throws SQLException {
    BettingRound round = loadLatestBettingRound(conn);
    if (round == null) {
      putEmptyBettingInfo(overrides);
      return;
    }
    int roundId = round.roundId();
    List<BettingCaseStat> cases = readBettingCaseStats(conn, roundId);
    long[] charTotals = readCharacterRoundTotals(conn, roundId, characterId, round.winningOption());
    int totalTickets = 0;
    long totalPool = 0L;
    for (BettingCaseStat entry : cases) {
      totalTickets += entry.ticketCount();
      totalPool += entry.totalStake();
    }
    int myTickets = (int) charTotals[0];
    boolean settled = "SETTLED".equals(round.state());
    long[] pools = settled && round.winningOption() >= 0
        ? resolveSettledRoundPools(conn, round)
        : new long[] {totalPool, 0L};
    long distributable = computeDistributablePool(pools[0], round.feeBps());
    long winPool = pools[1];
    double rewardRate = settled && winPool > 0L ? (double) distributable / (double) winPool : 0.0;
    boolean isWin = settled && round.winningOption() >= 0 && winPool > 0L && charTotals[2] > 0L;
    long[] outcome = computeSettledOutcome(settled, isWin, charTotals[1], charTotals[2], pools[0], distributable, winPool);
    overrides.put("Type", 1);
    overrides.put("TotalTicketCount", (long) totalTickets);
    overrides.put("MyBettedTicketCount", (long) myTickets);
    overrides.put("MyBettableTicketCount", Math.max(0L, (long) MAX_BET_TICKETS_PER_ROUND - myTickets));
    overrides.put("BettingState", bettingStateCode(round.state()));
    overrides.put("BettingCaseList", encodeBettingCaseList(cases));
    overrides.put("WinCaseIndex", (long) round.winningOption());
    overrides.put("WinCasePlayerId", round.winPlayer());
    overrides.put("ShowWinPlayerId", settled ? round.winPlayer() : "");
    overrides.put("IsWin", isWin);
    overrides.put("MyBettingTicketCount", (long) myTickets);
    overrides.put("RewardRate", rewardRate);
    overrides.put("RewardTicketCount", outcome[0]);
    overrides.put("ReturnTicketCount", outcome[1]);
    overrides.put("RewardTicketFeeCount", outcome[2]);
  }

  private static long[] computeSettledOutcome(
      boolean settled, boolean isWin, long myStake, long myWinStake,
      long totalPool, long distributable, long winPool) {
    if (!settled) {
      return new long[] {0L, 0L, 0L};
    }
    if (winPool == 0L && totalPool > 0L) {
      return new long[] {0L, Math.min(0xFFFFFFFFL, myStake), 0L};
    }
    if (!isWin) {
      return new long[] {0L, 0L, 0L};
    }
    long gross = computeTicketPayout(myWinStake, totalPool, winPool);
    long net = computeTicketPayout(myWinStake, distributable, winPool);
    return new long[] {
        Math.min(0xFFFFFFFFL, net),
        0L,
        Math.min(0xFFFFFFFFL, Math.max(0L, gross - net))};
  }

  private static void putEmptyBettingInfo(Map<String, Object> overrides) {
    overrides.put("Type", 0);
    overrides.put("TotalTicketCount", 0L);
    overrides.put("MyBettedTicketCount", 0L);
    overrides.put("MyBettableTicketCount", (long) MAX_BET_TICKETS_PER_ROUND);
    overrides.put("BettingState", 0);
    overrides.put("BettingCaseList", ContainerPayload.arrayOf(List.of(), 0));
    overrides.put("WinCaseIndex", -1L);
    overrides.put("WinCasePlayerId", "");
    overrides.put("ShowWinPlayerId", "");
    overrides.put("IsWin", false);
    overrides.put("MyBettingTicketCount", 0L);
    overrides.put("RewardRate", 0.0);
    overrides.put("RewardTicketCount", 0L);
    overrides.put("ReturnTicketCount", 0L);
    overrides.put("RewardTicketFeeCount", 0L);
  }

  private static List<BettingCaseStat> readBettingCaseStats(Connection conn, int roundId) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return List.of();
    }
    String sql = "SELECT option_id, COUNT(*), COALESCE(SUM(stake),0), COUNT(DISTINCT character_id)"
        + " FROM p12_betting_ticket WHERE round_id = ? AND stake > 0 AND status IN " + VALID_TICKET_STATUS_SQL
        + " GROUP BY option_id ORDER BY option_id ASC";
    List<BettingCaseStat> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new BettingCaseStat(rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getInt(4)));
        }
      }
    }
    return out;
  }

  private static long[] readCharacterRoundTotals(
      Connection conn, int roundId, int characterId, int winOpt) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return new long[] {0L, 0L, 0L};
    }
    String sql = "SELECT COUNT(*), COALESCE(SUM(stake),0),"
        + " COALESCE(SUM(CASE WHEN option_id = ? THEN stake ELSE 0 END),0)"
        + " FROM p12_betting_ticket WHERE round_id = ? AND character_id = ? AND stake > 0"
        + " AND status IN " + VALID_TICKET_STATUS_SQL;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, winOpt);
      ps.setInt(2, roundId);
      ps.setInt(3, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)} : new long[] {0L, 0L, 0L};
      }
    }
  }

  private static ContainerPayload encodeBettingCaseList(List<BettingCaseStat> cases) {
    if (cases.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(cases.size());
    for (BettingCaseStat entry : cases) {
      byte[] encoded = new PacketWriter()
          .u32(entry.optionId())
          .u32(entry.ticketCount())
          .u64(entry.totalStake())
          .u32(entry.bettorCount())
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, BETTING_CASE_ENTRY_TYPE16);
  }

  private static boolean handleGuildCompetitionBettingInfo(
      P12WaveStateDao stateDao, Map<String, Object> overrides) {
    ensureBettingSchema(stateDao);
    List<GuildCompBettingEntry> entries = stateDao.runAtomic(false, P12EconomyService::readGuildCompEntriesInTx);
    overrides.put("Infos", encodeGuildCompBettingInfos(entries));
    return true;
  }

  private static List<GuildCompBettingEntry> readGuildCompEntriesInTx(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_round")) {
      return List.of();
    }
    boolean hasTickets = TradeModels.tableExists(conn, "p12_betting_ticket");
    String sql = "SELECT round_id, state, winning_option, fee_bps, close_at"
        + " FROM p12_betting_round ORDER BY round_id DESC LIMIT 10";
    List<GuildCompBettingEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        int roundId = rs.getInt(1);
        int stateCode = bettingStateCode(rs.getString(2));
        long winOpt = rs.getInt(3);
        int feeBps = rs.getInt(4);
        long closeAt = rs.getLong(5);
        long[] totals = hasTickets ? readRoundStakeAndCount(conn, roundId) : new long[] {0L, 0L};
        out.add(new GuildCompBettingEntry(roundId, stateCode, totals[0], (int) totals[1], winOpt, feeBps, closeAt));
      }
    }
    return out;
  }

  private static long[] readRoundStakeAndCount(Connection conn, int roundId) throws SQLException {
    String sql = "SELECT COALESCE(SUM(stake),0), COUNT(*) FROM p12_betting_ticket"
        + " WHERE round_id = ? AND stake > 0 AND status IN " + VALID_TICKET_STATUS_SQL;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  private static ContainerPayload encodeGuildCompBettingInfos(List<GuildCompBettingEntry> entries) {
    if (entries.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(entries.size());
    for (GuildCompBettingEntry entry : entries) {
      byte[] encoded = new PacketWriter()
          .u32(entry.roundId())
          .u32(entry.stateCode())
          .u64(entry.totalStake())
          .u32(entry.totalTickets())
          .u64(entry.winningOption())
          .u32(entry.feeBps())
          .u64(entry.closeAt())
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, GUILD_COMP_BETTING_INFO_TYPE16);
  }

  private static boolean handleBettingRequest(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!P12StockSaveBridge.isEnabled()) {
      overrides.put("Result", 1);
      return true;
    }
    byte[] body = verifyWriteEnvelope(clientSession, packet, 8, MAX_BETTING_PAYLOAD_BYTES);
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
    if (active == null
        || !"OPEN".equals(active.state())
        || (active.closeAt() > 0L && now >= active.closeAt())) {
      return false;
    }
    int roundId = active.roundId();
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
    if (!TradeModels.tableExists(conn, "game_character")
        || !hasColumn(conn, "game_character", "dia")
        || !StockLedgerRows.hasStockCharacter(conn, characterId)) {
      return false;
    }
    if (!hasColumn(conn, "game_character", "delete_at")) {
      return true;
    }
    String sql = "SELECT 1 FROM game_character WHERE id = ? AND delete_at IS NULL LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int countCharacterRoundTickets(Connection conn, int characterId, int roundId)
      throws SQLException {
    String sql = "SELECT COUNT(*) FROM p12_betting_ticket"
        + " WHERE character_id = ? AND round_id = ? AND stake > 0 AND status IN " + VALID_TICKET_STATUS_SQL;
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
    if (!TradeModels.tableExists(conn, "economy_double_entry_journal")) {
      return 0L;
    }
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
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (!P12StockSaveBridge.isEnabled()) {
      overrides.put("IsSucceeded", false);
      overrides.put("Result", 1);
      return true;
    }
    if (verifyWriteEnvelope(clientSession, packet, 0, 0) == null) {
      overrides.put("IsSucceeded", false);
      overrides.put("Result", 1);
      return true;
    }
    ensureBettingSchema(stateDao);
    BettingRound latest = stateDao.runAtomic(false, P12EconomyService::loadLatestBettingRound);
    if (latest == null) {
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
        long[] pools = resolveSettledRoundPools(conn, round);
        long totalPool = pools[0];
        long distributable = computeDistributablePool(totalPool, round.feeBps());
        long winningPool = pools[1];
        long payout = settleCharacterTicketsInTx(
            conn, characterId, roundId, round.winningOption(), totalPool, distributable, winningPool, now);
        if (payout > 0L) {
          disburseBettingPayoutInTx(conn, roundId, characterId, payout);
        }
        return payout;
      });
    } catch (BusinessRejectionException rejected) {
      return 0L;
    }
  }

  private static void disburseBettingPayoutInTx(
      Connection conn, int roundId, int characterId, long payout) throws SQLException {
    String poolAccount = bettingPoolAccount(roundId);
    long poolBalance = queryBettingPoolBalance(conn, poolAccount);
    if (poolBalance < payout) {
      throw new BusinessRejectionException(
          "Betting pool balance insufficient: roundId=" + roundId
              + ", poolBalance=" + poolBalance + ", payout=" + payout);
    }
    var ledger = new UnifiedGameLedgerRepository(
        conn, OP_BETTING_REWARD, "bet:payout:" + roundId + ":" + characterId);
    long currentGold = StockLedgerRows.readCharacterWallet(conn, characterId)[0];
    if (payout <= (long) Integer.MAX_VALUE - currentGold) {
      long[] after = StockLedgerRows.adjustCharacterWallet(conn, characterId, payout, 0L);
      if (UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(conn)) {
        StockIdentity.assertWallet(conn, characterId, after[0], after[1]);
      }
      long poolAfter = poolBalance - payout;
      ledger.transfer(
          poolAccount, UnifiedGameLedgerRepository.player(characterId), "GOLD", 0L, payout, poolAfter, after[0]);
      return;
    }
    long remaining = payout;
    int partIndex = 0;
    while (remaining > 0L) {
      int chunk = (int) Math.min(remaining, (long) Integer.MAX_VALUE);
      partIndex++;
      String sourceKey = "betting:payout:" + roundId + ":" + characterId + ":" + partIndex;
      long mailId = deliverBettingPayoutMailInTx(conn, characterId, sourceKey, chunk);
      poolBalance -= chunk;
      ledger.transfer(
          poolAccount, "escrow:mail:" + characterId + ":" + mailId, "GOLD", 0L, chunk, poolBalance, chunk);
      remaining -= chunk;
    }
  }

  private static long deliverBettingPayoutMailInTx(
      Connection conn, int characterId, String sourceKey, int payoutGold) {
    try {
      long mailId = MailService.deliverCurrencyMail(
          conn,
          characterId,
          sourceKey,
          "竞猜奖金发放",
          "您的竞猜奖金因钱包余额接近上限已通过系统邮件发放。",
          payoutGold,
          0L,
          0L,
          "竞猜系统",
          "BETTING");
      if (mailId <= 0L) {
        throw new BusinessRejectionException("Invalid betting payout mail id");
      }
      return mailId;
    } catch (IllegalArgumentException | SQLException failure) {
      throw new BusinessRejectionException("Failed to deliver betting payout mail: " + failure.getMessage());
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
    try {
      return exact.longValueExact();
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("Betting ticket payout exceeds 64-bit range");
    }
  }
  private static int findClaimableSettledRound(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT t.round_id FROM p12_betting_ticket t JOIN p12_betting_round r ON r.round_id = t.round_id"
        + " WHERE t.character_id = ? AND t.status = 'PLACED' AND r.state = 'SETTLED'"
        + " ORDER BY CASE WHEN t.option_id = r.winning_option THEN 0 ELSE 1 END ASC, t.ticket_id ASC LIMIT 1";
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
      long ticketPayout = settleSingleTicketInTx(conn, t, winOpt, refundAll, distributable, winPool, now);
      try {
        totalPayout = Math.addExact(totalPayout, ticketPayout);
      } catch (ArithmeticException overflow) {
        throw new BusinessRejectionException("Betting total payout overflow");
      }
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
    return computeTicketPayout(ticket[2], distributable, winPool);
  }

  private static BettingRound loadLatestBettingRound(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_round")) {
      return null;
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT round_id, state, winning_option, win_player_name, fee_bps, close_at,"
            + " settled_total_pool, settled_win_pool"
            + " FROM p12_betting_round ORDER BY round_id DESC LIMIT 1");
        ResultSet rs = ps.executeQuery()) {
      return rs.next()
          ? new BettingRound(
              rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getInt(5), rs.getLong(6),
              rs.getLong(7), rs.getLong(8))
          : null;
    }
  }

  private static BettingRound loadBettingRoundById(Connection conn, int roundId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT round_id, state, winning_option, win_player_name, fee_bps, close_at,"
            + " settled_total_pool, settled_win_pool"
            + " FROM p12_betting_round WHERE round_id = ?")) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new BettingRound(
                rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getInt(5), rs.getLong(6),
                rs.getLong(7), rs.getLong(8))
            : null;
      }
    }
  }

  private static long[] readPendingRoundPools(Connection conn, int roundId, int winOpt) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return new long[] {0L, 0L};
    }
    String sql = "SELECT COALESCE(SUM(stake),0), COALESCE(SUM(CASE WHEN option_id=? THEN stake ELSE 0 END),0)"
        + " FROM p12_betting_ticket WHERE round_id = ? AND stake > 0 AND status = 'PLACED'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, winOpt);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new long[] {rs.getLong(1), rs.getLong(2)} : new long[] {0L, 0L};
      }
    }
  }

  private static long[] resolveSettledRoundPools(Connection conn, BettingRound round) throws SQLException {
    if (round.settledTotalPool() >= 0L && round.settledWinPool() >= 0L) {
      return new long[] {round.settledTotalPool(), round.settledWinPool()};
    }
    return readPendingRoundPools(conn, round.roundId(), round.winningOption());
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
        + " FROM p12_betting_ticket WHERE round_id = ? AND stake > 0 AND status IN " + VALID_TICKET_STATUS_SQL;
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
      long[] pools = resolveSettledRoundPools(conn, round);
      long dist = computeDistributablePool(pools[0], round.feeBps());
      rate = pools[1] > 0L ? (double) dist / (double) pools[1] : 0.0;
    }
    return new BettingPoolSummary(roundId, round == null ? "" : round.state(), totalStake, totalCount,
        myStake, myCount, round == null ? -1 : round.winningOption(), round == null ? "" : round.winPlayer(), rate);
  }

  private static boolean handleLuckyNumbers(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (!isLuckyOpcode(opcode)) {
      return false;
    }
    try {
      return executeLuckyOperation(stateDao, characterId, clientSession, opcode, packet, overrides);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      if (opcode == OP_LUCKY_RANK_INFO || opcode == OP_LUCKY_LANTERN_RANK) {
        overrides.put("SyncUI", false);
      }
      return true;
    }
  }

  private static boolean isLuckyOpcode(int opcode) {
    return opcode == OP_LUCKY_CHANGE_NUMBER || opcode == OP_LUCKY_DRAW || opcode == OP_LUCKY_DRAW_LANTERN
        || opcode == OP_LUCKY_FIX_AFFIX || opcode == OP_LUCKY_REROLL_AFFIX
        || opcode == OP_LUCKY_RANK_INFO || opcode == OP_LUCKY_LANTERN_RANK;
  }

  private static byte[] verifyLuckyWriteEnvelope(Session clientSession, int opcode, Packet packet) {
    if (opcode == OP_LUCKY_CHANGE_NUMBER) {
      return verifyWriteEnvelope(clientSession, packet, 4, 4);
    }
    if (opcode == OP_LUCKY_FIX_AFFIX) {
      byte[] body = verifyWriteEnvelope(clientSession, packet, 0, 4);
      return body != null && (body.length == 0 || body.length == 4) ? body : null;
    }
    return verifyWriteEnvelope(clientSession, packet, 0, 0);
  }

  private static boolean executeLuckyOperation(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_LUCKY_RANK_INFO || opcode == OP_LUCKY_LANTERN_RANK) {
      LuckyConfig cfg = stateDao.runAtomic(false, P12EconomyService::loadActiveLuckyConfig);
      boolean lantern = opcode == OP_LUCKY_LANTERN_RANK;
      List<LuckyRankEntry> ranks = cfg == null ? List.of() : loadLuckyLeaderboard(stateDao, lantern, 20);
      overrides.put("SyncUI", cfg != null);
      overrides.put("Result", cfg == null ? 1 : 0);
      overrides.put("_luckyRankCount", ranks.size());
      overrides.put("_luckyRankEntries", ranks);
      overrides.put(lantern ? "LuckyLanternRanks" : "LuckyNumbersRanks", encodeLuckyRankPayload(ranks, lantern));
      return true;
    }
    byte[] body = verifyLuckyWriteEnvelope(clientSession, opcode, packet);
    if (body == null) {
      throw new BusinessRejectionException("Invalid lucky request envelope");
    }
    return stateDao.runAtomic(true, connection -> {
      LuckyConfig cfg = loadActiveLuckyConfig(connection);
      if (cfg == null) {
        throw new BusinessRejectionException("Lucky numbers unconfigured");
      }
      if (opcode == OP_LUCKY_CHANGE_NUMBER) {
        return applyLuckyNumberChoice(connection, characterId, cfg, body, overrides);
      }
      if (opcode == OP_LUCKY_DRAW || opcode == OP_LUCKY_DRAW_LANTERN) {
        return applyLuckyDraw(connection, characterId, cfg, opcode, overrides);
      }
      return applyLuckyAffixUpdate(connection, characterId, cfg, opcode, body, overrides);
    });
  }

  public static List<LuckyRankEntry> loadLuckyLeaderboard(P12WaveStateDao stateDao, boolean lantern, int limit) {
    if (stateDao == null || limit <= 0) {
      return List.of();
    }
    return stateDao.runAtomic(false, conn -> {
      LuckyConfig cfg = loadActiveLuckyConfig(conn);
      if (cfg == null) {
        return List.of();
      }
      String prefix = lantern ? "LANTERN:%" : "DRAW:%";
      boolean hasChar = TradeModels.tableExists(conn, "game_character");
      String nameCol = hasChar ? "COALESCE(c.name, '')" : "''";
      String join = hasChar ? " LEFT JOIN game_character c ON c.id = l.character_id" : "";
      String sql = "SELECT l.character_id, " + nameCol + ", COUNT(*),"
          + " MAX(CAST(SUBSTR(l.numbers_csv, INSTR(l.numbers_csv, ':') + 1) AS INTEGER)) AS best_num,"
          + " MIN(l.updated_at) AS first_ts FROM p12_lucky_numbers l" + join
          + " WHERE l.round_id = ? AND l.numbers_csv LIKE ?"
          + " GROUP BY l.character_id ORDER BY best_num DESC, COUNT(*) DESC, first_ts ASC, l.character_id ASC LIMIT ?";
      List<LuckyRankEntry> out = new ArrayList<>();
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, cfg.roundId());
        ps.setString(2, prefix);
        ps.setInt(3, limit);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            out.add(new LuckyRankEntry(out.size() + 1, rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getLong(4)));
          }
        }
      }
      return List.copyOf(out);
    });
  }

  private static LuckyConfig loadActiveLuckyConfig(Connection connection) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_lucky_config")) {
      return null;
    }
    boolean hasFixCost = hasColumn(connection, "p12_lucky_config", "fix_cost_gold");
    String sql = "SELECT round_id, min_number, max_number, draw_cost_gold"
        + (hasFixCost ? ", COALESCE(fix_cost_gold, 0)" : ", 0")
        + " FROM p12_lucky_config WHERE active = 1 ORDER BY round_id DESC LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql); ResultSet rows = stmt.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      long min = rows.getLong(2);
      long max = rows.getLong(3);
      long cost = rows.getLong(4);
      long fixCost = Math.max(0L, rows.getLong(5));
      return min >= max || cost <= 0L ? null : new LuckyConfig(rows.getInt(1), min, max, cost, fixCost);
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

  private static boolean applyLuckyNumberChoice(
      Connection connection, int characterId, LuckyConfig cfg, byte[] body, Map<String, Object> overrides)
      throws SQLException {
    if (body == null || body.length < 4) {
      throw new BusinessRejectionException("Missing lucky number");
    }
    long number = new PacketReader(body).u32();
    if (number < cfg.minNumber() || number > cfg.maxNumber()) {
      throw new BusinessRejectionException("Lucky number out of range");
    }
    insertLuckyRowInTx(connection, characterId, cfg.roundId(), Long.toString(number));
    overrides.put("Number", number);
    return true;
  }

  private static boolean applyLuckyDraw(
      Connection connection, int characterId, LuckyConfig cfg, int opcode, Map<String, Object> overrides)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      throw new BusinessRejectionException("Character table unavailable");
    }
    var fee = new P12EntitlementTransactions.EntitlementOffer("lucky_draw", cfg.drawCostGold(), false);
    long goldAfter = P12EntitlementTransactions.deductCurrency(connection, 0L, characterId, fee);
    long span = cfg.maxNumber() - cfg.minNumber() + 1L;
    long drawn = cfg.minNumber() + Math.floorMod(LUCKY_RNG.nextLong(), span);
    String prefix = opcode == OP_LUCKY_DRAW ? "DRAW:" : "LANTERN:";
    insertLuckyRowInTx(connection, characterId, cfg.roundId(), prefix + drawn);
    int draws = P12EntitlementTransactions.incrementProgressionInTx(connection, characterId, "lucky_draw_count", 1);
    recordLuckyGoldConsumeInTx(
        connection, characterId, opcode, cfg.roundId(), "draw", draws, cfg.drawCostGold(), goldAfter);
    overrides.put("LuckyCount", (long) draws);
    overrides.put("Number", drawn);
    return true;
  }

  private static boolean applyLuckyAffixUpdate(
      Connection connection, int characterId, LuckyConfig cfg, int opcode, byte[] body, Map<String, Object> overrides)
      throws SQLException {
    if (!hasLuckyBoardRow(connection, characterId, cfg.roundId(), null)) {
      throw new BusinessRejectionException("No active lucky board");
    }
    boolean fixed = opcode == OP_LUCKY_FIX_AFFIX;
    int rerolls = 0;
    if (!fixed) {
      var fee = new P12EntitlementTransactions.EntitlementOffer("lucky_reroll", cfg.drawCostGold(), false);
      long goldAfter = P12EntitlementTransactions.deductCurrency(connection, 0L, characterId, fee);
      rerolls = P12EntitlementTransactions.incrementProgressionInTx(connection, characterId, "lucky_reroll_count", 1);
      recordLuckyGoldConsumeInTx(
          connection, characterId, opcode, cfg.roundId(), "reroll", rerolls, cfg.drawCostGold(), goldAfter);
    } else {
      if (isAffixBoardFixedInTx(connection, characterId)) {
        throw new BusinessRejectionException("Affix board already fixed");
      }
      boolean lanternLock = cfg.fixCostGold() > 0L || (body != null && body.length >= 4)
          || hasLuckyBoardRow(connection, characterId, cfg.roundId(), "LANTERN:%");
      if (lanternLock) {
        long lockCost = cfg.fixCostGold() > 0L ? cfg.fixCostGold() : cfg.drawCostGold();
        var fee = new P12EntitlementTransactions.EntitlementOffer("lucky_fix_affix", lockCost, false);
        long goldAfter = P12EntitlementTransactions.deductCurrency(connection, 0L, characterId, fee);
        int locks = P12EntitlementTransactions.incrementProgressionInTx(
            connection, characterId, "lucky_affix_lock_count", 1);
        recordLuckyGoldConsumeInTx(
            connection, characterId, opcode, cfg.roundId(), "fix", locks, lockCost, goldAfter);
      }
    }
    long now = System.currentTimeMillis();
    try (PreparedStatement stmt = connection.prepareStatement(
        "INSERT INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at)"
            + " VALUES(?, 'affix_board_fixed', ?, ?, ?) ON CONFLICT(character_id, state_key) DO UPDATE SET"
            + " state_value = excluded.state_value, level_value = excluded.level_value, updated_at = excluded.updated_at")) {
      stmt.setInt(1, characterId);
      stmt.setString(2, Boolean.toString(fixed));
      stmt.setInt(3, fixed ? 1 : 0);
      stmt.setLong(4, now);
      stmt.executeUpdate();
    }
    overrides.put("IsFixed", fixed);
    overrides.put("RerollCount", (long) rerolls);
    overrides.put("Type", 1L);
    return true;
  }

  private static boolean isAffixBoardFixedInTx(Connection connection, int characterId) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_progression_state")) {
      return false;
    }
    String sql = "SELECT level_value, state_value FROM p12_progression_state"
        + " WHERE character_id = ? AND state_key = 'affix_board_fixed' LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        return rows.getInt(1) != 0 || "true".equalsIgnoreCase(rows.getString(2));
      }
    }
  }

  private static void recordLuckyGoldConsumeInTx(
      Connection connection, int characterId, int opcode, int roundId, String action,
      int seqCount, long amount, long goldAfter) throws SQLException {
    if (amount <= 0L || !UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    String requestKey = "lucky:" + action + ":" + characterId + ":" + roundId + ":"
        + seqCount + ":" + LUCKY_LEDGER_SEQ.incrementAndGet();
    var ledger = new UnifiedGameLedgerRepository(connection, opcode, requestKey);
    ledger.consume(characterId, LUCKY_LEDGER_SINK, "GOLD", 0L, amount, goldAfter);
  }

  private static ContainerPayload encodeLuckyRankPayload(List<LuckyRankEntry> ranks, boolean lantern) {
    if (ranks.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    int elemType16 = lantern ? LUCKY_LANTERN_RANK_ENTRY_TYPE16 : LUCKY_RANK_ENTRY_TYPE16;
    List<byte[]> items = new ArrayList<>(ranks.size());
    for (LuckyRankEntry entry : ranks) {
      String name = entry.characterName() == null ? "" : entry.characterName();
      byte[] encoded = new PacketWriter()
          .u32(entry.rank())
          .u64(entry.characterId())
          .bytes(RoleListBuilder.wstr(name))
          .u32(entry.drawCount())
          .u32(entry.bestNumber())
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, elemType16);
  }

  private static void insertLuckyRowInTx(
      Connection connection, int characterId, int roundId, String numbersCsv) throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(
        "INSERT INTO p12_lucky_numbers(character_id, round_id, numbers_csv, status, updated_at)"
            + " VALUES(?, ?, ?, 'PICKED', ?)")) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, roundId);
      stmt.setString(3, numbersCsv);
      stmt.setLong(4, System.currentTimeMillis());
      stmt.executeUpdate();
    }
  }

  private static boolean hasLuckyBoardRow(Connection connection, int characterId, int roundId, String prefixLike)
      throws SQLException {
    String sql = prefixLike == null
        ? "SELECT 1 FROM p12_lucky_numbers WHERE character_id = ? AND round_id = ? LIMIT 1"
        : "SELECT 1 FROM p12_lucky_numbers WHERE character_id = ? AND round_id = ? AND numbers_csv LIKE ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, roundId);
      if (prefixLike != null) {
        stmt.setString(3, prefixLike);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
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
    if (body.length != 12 && body.length != 16) {
      return 0L;
    }
    int tag16 = reader.u16();
    int type16 = reader.u16();
    if (body.length == 12 && type16 == 14652 && tag16 > 0) {
      long count = reader.u32();
      if (count <= 0L || count > 1000L) {
        return 0L;
      }
      int rem = reader.remaining();
      if (rem != 0 && rem != count * 4L && rem != count * 8L) {
        return 0L;
      }
      return count * 100L;
    }
    if (tag16 != 0 || type16 != 0) {
      return 0L;
    }
    if (body.length == 12) {
      long stake32 = reader.u32();
      return stake32 > 0L && stake32 <= MAX_BET_STAKE ? stake32 : 0L;
    }
    long stake64 = reader.u64();
    return stake64 > 0L && stake64 <= MAX_BET_STAKE ? stake64 : 0L;
  }
}
