// 【模块职责】L092 拍卖行反扫货与反投毒统一防线门面，将 5 颗修复后的防御胶囊装配为单一零冲突契约。
// 【上下游】供次日接线窗口中 Phase9GameplayRouter/AuctionMarket/P12MarketAudit/Phase9Auction 1 行调用，委托 5 颗 L092_*Guard。
// 【线程/不变量】全链路线程安全；只读检索零写锁零 128 窗遮蔽；对敲硬拦截不污染干净基准；满包一口价绝不抛出 IllegalStateException。
// 【修改后的验证入口】构建 server-source/build.py 并运行 org.jfzr.loadlab.L092_AuctionWarfareDefenseFacadeTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.feature.Phase9Auction.Settlement;
import org.jfzr.protocol.Phase9Wire.Request;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard.AuctionOp;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.SearchFilter;
import org.jfzr.redteam.guards.L092_AuctionSearchShieldGuard.SearchView;
import org.jfzr.redteam.guards.L092_BuyoutAuditAndFullBagGuard.AuditPersistResult;
import org.jfzr.redteam.guards.L092_BuyoutAuditAndFullBagGuard.BuyoutGuardResult;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DealEvaluation;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DealRequest;
import org.jfzr.redteam.guards.L092_WashTradeAntiPoisonGuard.DecisionCode;
import org.jfzr.session.Session;

/**
 * Unified zero-conflict defense facade (L092) composing the 5 hardened auction warfare capsules
 * into a single contract for next-day 1-line production wiring.
 */
public final class L092_AuctionWarfareDefenseFacade {
  private static final L092_AuctionWarfareDefenseFacade SHARED =
      new L092_AuctionWarfareDefenseFacade(
          L092_AuctionRateLimitGuard.shared(),
          new L092_AuctionSearchShieldGuard(),
          new L092_PennyFloodAndWindowGuard(),
          L092_WashTradeAntiPoisonGuard.hardenedInstance());

  public record BuyoutContext(
      String channel,
      long refId,
      String itemId,
      String grade,
      int enhanceLevel,
      long sellerAccountId,
      long buyerAccountId,
      long sellerCharId,
      long buyerCharId,
      long grossPrice,
      int quantity,
      long configuredBasePrice,
      String sellerIp,
      String buyerIp,
      String sellerDeviceFp,
      String buyerDeviceFp,
      long timestampMs) {

    public BuyoutContext {
      Objects.requireNonNull(channel, "channel");
      Objects.requireNonNull(itemId, "itemId");
      if (itemId.isBlank()) {
        throw new IllegalArgumentException("itemId must not be blank");
      }
      if (grossPrice <= 0L || quantity <= 0) {
        throw new IllegalArgumentException("grossPrice and quantity must be positive");
      }
    }

    public static BuyoutContext fromAudit(
        String channel,
        long refId,
        String itemId,
        long sellerCharId,
        long buyerCharId,
        long grossPrice,
        int quantity,
        long timestampMs) {
      return new BuyoutContext(
          channel, refId, itemId, "COMMON", 0, 0L, 0L, sellerCharId, buyerCharId,
          grossPrice, Math.max(1, quantity), 0L, "", "", "", "", timestampMs);
    }

    public DealRequest toDealRequest(long resolvedSellerAcc, long resolvedBuyerAcc) {
      return new DealRequest(
          channel, refId, itemId, grade, enhanceLevel,
          resolvedSellerAcc, resolvedBuyerAcc, sellerCharId, buyerCharId,
          grossPrice, quantity, configuredBasePrice,
          sellerIp, buyerIp, sellerDeviceFp, buyerDeviceFp, timestampMs);
    }
  }

  private final L092_AuctionRateLimitGuard rateLimitGuard;
  private final L092_AuctionSearchShieldGuard searchShieldGuard;
  private final L092_PennyFloodAndWindowGuard pennyFloodGuard;
  private final L092_WashTradeAntiPoisonGuard washTradeGuard;

  public L092_AuctionWarfareDefenseFacade() {
    this(
        new L092_AuctionRateLimitGuard(),
        new L092_AuctionSearchShieldGuard(),
        new L092_PennyFloodAndWindowGuard(),
        new L092_WashTradeAntiPoisonGuard(L092_WashTradeAntiPoisonGuard.Config.defaults(), true));
  }

  public L092_AuctionWarfareDefenseFacade(
      L092_AuctionRateLimitGuard rateLimitGuard,
      L092_AuctionSearchShieldGuard searchShieldGuard,
      L092_PennyFloodAndWindowGuard pennyFloodGuard,
      L092_WashTradeAntiPoisonGuard washTradeGuard) {
    this.rateLimitGuard = Objects.requireNonNull(rateLimitGuard, "rateLimitGuard");
    this.searchShieldGuard = Objects.requireNonNull(searchShieldGuard, "searchShieldGuard");
    this.pennyFloodGuard = Objects.requireNonNull(pennyFloodGuard, "pennyFloodGuard");
    this.washTradeGuard = Objects.requireNonNull(washTradeGuard, "washTradeGuard");
  }

  public static L092_AuctionWarfareDefenseFacade shared() {
    return SHARED;
  }

  public L092_AuctionRateLimitGuard rateLimitGuard() {
    return rateLimitGuard;
  }

  public L092_AuctionSearchShieldGuard searchShieldGuard() {
    return searchShieldGuard;
  }

  public L092_PennyFloodAndWindowGuard pennyFloodGuard() {
    return pennyFloodGuard;
  }

  public L092_WashTradeAntiPoisonGuard washTradeGuard() {
    return washTradeGuard;
  }

  // ---------------------------------------------------------------------------
  // 1. Opcode Rate Limit (0x4498 / 0x3356 / 0x7373 / 0x16B4 / 0x9E6C)
  // ---------------------------------------------------------------------------

  public L092_AuctionRateLimitGuard.Decision checkOpcodeRateLimit(
      long characterId, int opcode, long nowMs) {
    return checkOpcodeRateLimit(characterId, "char-ip:" + characterId, opcode, nowMs);
  }

  public L092_AuctionRateLimitGuard.Decision checkOpcodeRateLimit(
      long characterId, String remoteIp, int opcode, long nowMs) {
    Optional<AuctionOp> op = L092_AuctionRateLimitGuard.resolveOpcode(opcode);
    if (op.isEmpty()) {
      return L092_AuctionRateLimitGuard.Decision.allow(Double.POSITIVE_INFINITY);
    }
    String accountKey = characterId > 0L ? "char:" + characterId : "unknown-account";
    return rateLimitGuard.tryAcquire(accountKey, remoteIp, op.get(), nowMs);
  }

  public boolean allowPacket(Session session, int opcode) {
    return rateLimitGuard.allowPacket(session, opcode);
  }

  public boolean allowPacket(Session session, int opcode, long nowMs) {
    return rateLimitGuard.allowPacket(session, opcode, nowMs);
  }

  // ---------------------------------------------------------------------------
  // 2. Unoccluded Read-Only Search + Batch Enchant + Short-TTL Snapshot
  // ---------------------------------------------------------------------------

  public SearchView searchAuctionReadOnly(
      Database db, SqliteWriteBatchEngine engine, long nowSec, SearchFilter filter)
      throws Exception {
    return searchShieldGuard.searchReadOnly(db, engine, nowSec, filter);
  }

  public SearchView searchAuctionReadOnly(
      Database db, SqliteWriteBatchEngine engine, long nowSec, Request request)
      throws Exception {
    return searchShieldGuard.searchReadOnly(db, engine, nowSec, request);
  }

  public boolean isMarketEpochReadyReadOnly(
      Database db, SqliteWriteBatchEngine engine, long nowSec) throws Exception {
    return searchShieldGuard.isMarketEpochReadyReadOnly(db, engine, nowSec);
  }

  public void invalidateSearchCategory(String category) {
    searchShieldGuard.invalidateCategory(category);
  }

  public void invalidateAllSearchSnapshots() {
    searchShieldGuard.invalidateAll();
  }

  public static boolean shouldSkipObserveWrite(int opcode) {
    return L092_AuctionSearchShieldGuard.shouldSkipObserveWrite(opcode);
  }

  // ---------------------------------------------------------------------------
  // 3. Bounded 1-Gold Penny Listing / Cancel Flood Control
  // ---------------------------------------------------------------------------

  public L092_PennyFloodAndWindowGuard.Decision checkPennyListingOrCancel(
      long sellerId, long unitPrice, long nowMs) {
    return checkPennyListingOrCancel(sellerId, unitPrice, nowMs, false);
  }

  public L092_PennyFloodAndWindowGuard.Decision checkPennyListingOrCancel(
      long sellerId, long unitPrice, long nowMs, boolean isCancel) {
    long nowSec = Math.max(0L, nowMs) / 1000L;
    if (isCancel) {
      return pennyFloodGuard.checkAndRecordCancel(sellerId, unitPrice, nowSec);
    }
    return pennyFloodGuard.checkAndRecordList(sellerId, 0L, unitPrice, nowSec);
  }

  public L092_PennyFloodAndWindowGuard.Decision checkPennyListingOrCancel(
      Connection conn, long sellerId, long unitPrice, long nowMs, boolean isCancel)
      throws SQLException {
    long nowSec = Math.max(0L, nowMs) / 1000L;
    if (isCancel) {
      return pennyFloodGuard.checkAndRecordCancel(conn, sellerId, unitPrice, nowSec);
    }
    return pennyFloodGuard.checkAndRecordList(conn, sellerId, unitPrice, nowSec);
  }

  public void assertListingOrCancelAllowed(
      Connection conn, long sellerId, long unitPrice, long nowMs, boolean isCancel)
      throws SQLException {
    long nowSec = Math.max(0L, nowMs) / 1000L;
    if (isCancel) {
      pennyFloodGuard.assertCancelAllowed(conn, sellerId, unitPrice, nowSec);
      return;
    }
    pennyFloodGuard.assertListAllowed(conn, sellerId, unitPrice, nowSec);
  }

  // ---------------------------------------------------------------------------
  // 4. Hardened Wash-Trade Anti-Poison Evaluation & Audit
  // ---------------------------------------------------------------------------

  public DealEvaluation evaluateAndAuditBuyout(Connection conn, BuyoutContext ctx)
      throws SQLException {
    Objects.requireNonNull(ctx, "ctx");
    long sellerAcc = resolveAccountIdIfMissing(conn, ctx.sellerAccountId(), ctx.sellerCharId());
    long buyerAcc = resolveAccountIdIfMissing(conn, ctx.buyerAccountId(), ctx.buyerCharId());
    DealRequest req = ctx.toDealRequest(sellerAcc, buyerAcc);
    DealEvaluation eval = washTradeGuard.validateAndRecordDeal(req);
    persistAuditIfAutoCommit(conn, req, eval);
    return eval;
  }

  public DealEvaluation enforceBuyoutOrThrow(Connection conn, BuyoutContext ctx)
      throws SQLException {
    DealEvaluation eval = evaluateAndAuditBuyout(conn, ctx);
    if (eval.allowed()) {
      return eval;
    }
    if (eval.decisionCode() == DecisionCode.BLOCK_SAME_ACCOUNT) {
      throw new P12MarketAudit.SameAccountTradeException(
          ctx.channel(), ctx.refId(), ctx.sellerCharId(), ctx.buyerCharId());
    }
    long unitPrice = Math.max(1L, ctx.grossPrice() / ctx.quantity());
    throw new P12MarketAudit.AbnormalPriceBlockedException(
        ctx.channel(), ctx.refId(), ctx.sellerCharId(), ctx.buyerCharId(),
        ctx.itemId(), unitPrice, eval.referenceMedianPrice(), eval.priceRatio());
  }

  private static long resolveAccountIdIfMissing(
      Connection conn, long existingAccountId, long characterId) throws SQLException {
    if (existingAccountId > 0L || conn == null || characterId <= 0L) {
      return existingAccountId;
    }
    if (!TradeModels.tableExists(conn, "game_character")) {
      return existingAccountId;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT account_id FROM game_character WHERE id=? LIMIT 1")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void persistAuditIfAutoCommit(
      Connection conn, DealRequest req, DealEvaluation eval) throws SQLException {
    if (conn == null || !conn.getAutoCommit()) {
      return;
    }
    if (eval.allowed() && eval.decisionCode() == DecisionCode.ALLOWED) {
      return;
    }
    if (eval.allowed() && eval.decisionCode() == DecisionCode.COLD_START_SEED) {
      return;
    }
    String eventType =
        eval.decisionCode() == DecisionCode.BLOCK_SAME_ACCOUNT
            ? "SAME_ACCOUNT_BLOCK"
            : "ABNORMAL_PRICE";
    String detail = "L092 facade decision=" + eval.decisionCode().name()
        + " pairCount=" + eval.pairDealCount()
        + " sameOrigin=" + eval.sameOriginDetected();
    long ts = req.timestampMs() > 0L ? req.timestampMs() : System.currentTimeMillis();
    P12MarketAudit.recordAuditEventInTx(
        conn, eventType, req.channel(), req.refId(), req.sellerCharId(), req.buyerCharId(),
        req.itemId(), req.unitPrice(), eval.referenceMedianPrice(), eval.priceRatio(),
        !eval.allowed(), detail, ts);
  }

  // ---------------------------------------------------------------------------
  // 5. Full-Bag Buyout Protection & Out-of-Tx Rollback Audit
  // ---------------------------------------------------------------------------

  public BuyoutGuardResult executeBuyoutGuarded(
      Database db, long buyerId, long listingId, Callable<Settlement> action) {
    return L092_BuyoutAuditAndFullBagGuard.executeBuyoutWithFullBagGuard(
        db, buyerId, listingId, action);
  }

  public static void insertBuyoutItemOrRejectFullBag(
      Connection conn, long buyerId, long listingId, EscrowedItemSpec resolved) throws Exception {
    L092_BuyoutAuditAndFullBagGuard.insertBuyoutItemOrRejectFullBag(
        conn, buyerId, listingId, resolved);
  }

  public static AuditPersistResult recordRejectedAuditOutOfTx(Database db, Throwable rejected) {
    return L092_BuyoutAuditAndFullBagGuard.recordRejectedAuditOutOfTx(db, rejected);
  }
}
