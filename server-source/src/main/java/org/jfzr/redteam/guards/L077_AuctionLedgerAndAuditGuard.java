// 【职责】封装拍卖行线协议事务外审计落库包装器与 Phase9Auction 复式账本托管/退押/税费/孤儿没收闭环辅助。
// 【上下游】供 Phase9Expansion、AuctionMarket 与 Phase9Auction 接入；下游调用 P12MarketAudit 与 UnifiedGameLedgerRepository。
// 【线程与不变量】事务外审计使用独立连接落库，不吞业务异常；账本辅助仅在调用方写事务内执行，保证借贷净差为 0 且托管账户无悬空负余额。
// 【验证入口】运行 org.jfzr.redteam.race.L077_AuctionLedgerAuditTest 覆盖 Probe A 事务回滚审计与 Probe C 复式账本对账。

package org.jfzr.redteam.guards;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.player;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12MarketAudit;

/**
 * Zero-conflict guard capsule for L077:
 * 1) Persists P12MarketAudit blocked events out-of-transaction after WriteTxn rollback (Probe A).
 * 2) Closes Phase9Auction bid escrow, refund, fee, and orphan forfeit double-entry postings (Probe C).
 */
public final class L077_AuctionLedgerAndAuditGuard {
  public static final int OPCODE_AUCTION_SETTLE = 0x3356;
  public static final int OPCODE_AUCTION_BID = 0x057B;
  public static final String ASSET_GOLD = "GOLD";
  public static final String SYSTEM_AUCTION_FEE = "system:" + AuctionEscrow.AUCTION_FEE_SINK;
  public static final String SYSTEM_ORPHAN_ESCROW = "system:orphan_escrow";

  private static final String SYSTEM_BALANCE_SQL = """
      INSERT INTO economy_system_account(account,asset,balance) VALUES(?,?,?)
      ON CONFLICT(account,asset) DO UPDATE SET balance=balance+excluded.balance
      RETURNING balance
      """;

  @FunctionalInterface
  public interface CheckedAction<T> {
    T execute() throws Exception;
  }

  public record ReconciliationReport(
      long journalNetSum,
      long systemAuctionFee,
      long feeLedgerSum,
      int negativeEscrowAccounts,
      long minEscrowBalance) {
    public boolean isBalanced() {
      return journalNetSum == 0L
          && systemAuctionFee == feeLedgerSum
          && negativeEscrowAccounts == 0
          && minEscrowBalance >= 0L;
    }
  }

  private L077_AuctionLedgerAndAuditGuard() {}

  public static String bidEscrowAccount(long listingId) {
    if (listingId <= 0L) {
      throw new IllegalArgumentException("listingId must be positive");
    }
    return "escrow:auction:bid:" + listingId;
  }

  /**
   * Executes a wire-protocol market transaction and persists blocked audit events out-of-transaction
   * if the inner WriteTxn rolls back due to SameAccountTradeException or AbnormalPriceBlockedException.
   */
  public static <T> T executeWithOutOfTxAudit(Database db, CheckedAction<T> action) throws Exception {
    if (action == null) {
      throw new IllegalArgumentException("action must not be null");
    }
    try {
      return action.execute();
    } catch (Exception failure) {
      recordBlockedExceptionOutOfTx(db, failure);
      throw failure;
    }
  }

  /**
   * Inspects a thrown exception (and its cause chain) for P12MarketAudit blocked exceptions
   * and persists the corresponding audit row using an independent connection outside the rolled-back tx.
   */
  public static boolean recordBlockedExceptionOutOfTx(Database db, Throwable failure) {
    if (db == null || failure == null) {
      return false;
    }
    P12MarketAudit.SameAccountTradeException sameAcc =
        findCause(failure, P12MarketAudit.SameAccountTradeException.class);
    if (sameAcc != null) {
      P12MarketAudit.recordAuditEvent(
          db,
          "SAME_ACCOUNT_BLOCK",
          sameAcc.channel(),
          sameAcc.refId(),
          sameAcc.sellerId(),
          sameAcc.buyerId(),
          "",
          0L,
          0L,
          0.0,
          true,
          "same-account wire market trade blocked (" + sameAcc.channel() + ")");
      return true;
    }
    P12MarketAudit.AbnormalPriceBlockedException abnormal =
        findCause(failure, P12MarketAudit.AbnormalPriceBlockedException.class);
    if (abnormal != null) {
      P12MarketAudit.recordAuditEvent(
          db,
          "ABNORMAL_PRICE",
          abnormal.channel(),
          abnormal.refId(),
          abnormal.sellerId(),
          abnormal.buyerId(),
          abnormal.itemId(),
          abnormal.unitPrice(),
          abnormal.referencePrice(),
          abnormal.deviationRatio(),
          true,
          "hard-blocked by price deviation threshold");
      return true;
    }
    return false;
  }

  /**
   * Posts double-entry bid escrow deposit (and optional previous-bidder refund) inside the active tx.
   * Keeps escrow:auction:bid:<listingId> net balance strictly equal to the active bid amount.
   */
  public static void recordBidDeposit(
      Connection conn,
      long listingId,
      long bidderId,
      long bidAmount,
      long bidderGoldAfter,
      long previousBidderId,
      long previousBid,
      String refundTarget,
      long refundTargetAfter,
      String requestKey)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    requirePositive(bidAmount, "bidAmount");
    String escrow = bidEscrowAccount(listingId);
    var ledger = new UnifiedGameLedgerRepository(conn, OPCODE_AUCTION_BID, requestKey);
    if (previousBidderId == bidderId && previousBid > 0L) {
      long topUp = Math.subtractExact(bidAmount, previousBid);
      requirePositive(topUp, "topUp");
      ledger.transfer(player(bidderId), escrow, ASSET_GOLD, 0L, topUp, bidderGoldAfter, bidAmount);
      return;
    }
    long escrowAfterDeposit = Math.addExact(Math.max(0L, previousBid), bidAmount);
    ledger.transfer(
        player(bidderId), escrow, ASSET_GOLD, 0L, bidAmount, bidderGoldAfter, escrowAfterDeposit);
    if (previousBidderId > 0L && previousBid > 0L) {
      requireAccount(refundTarget, "refundTarget");
      ledger.transfer(
          escrow, refundTarget, ASSET_GOLD, 0L, previousBid, bidAmount, refundTargetAfter);
    }
  }

  /**
   * Posts double-entry refund of an expired/cancelled bid reservation from escrow:auction:bid:<id>.
   */
  public static void recordBidExpiryRefund(
      Connection conn,
      long listingId,
      long refundAmount,
      String refundTarget,
      long refundTargetAfter,
      String requestKey)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled() || refundAmount <= 0L) {
      return;
    }
    requireAccount(refundTarget, "refundTarget");
    var ledger = new UnifiedGameLedgerRepository(conn, OPCODE_AUCTION_BID, requestKey);
    ledger.transfer(
        bidEscrowAccount(listingId), refundTarget, ASSET_GOLD, 0L, refundAmount, 0L, refundTargetAfter);
  }

  /**
   * Posts double-entry orphan forfeit of an expired bid reservation from escrow:auction:bid:<id>.
   * Because recordBidDeposit credited the escrow on bid placement, net escrow balance returns to 0.
   */
  public static void recordOrphanBidForfeit(
      Connection conn, long listingId, long forfeitAmount, String requestKey) throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled() || forfeitAmount <= 0L) {
      return;
    }
    var ledger = new UnifiedGameLedgerRepository(conn, OPCODE_AUCTION_BID, requestKey);
    ledger.forfeitToOrphanEscrow(bidEscrowAccount(listingId), ASSET_GOLD, forfeitAmount);
  }

  /**
   * Posts double-entry buyout settlement including prior-bidder refund/top-up, seller net proceeds,
   * and auction fee posting to system:auction_fee.
   */
  public static void recordBuyoutSettlement(
      Connection conn,
      long listingId,
      long buyerId,
      long buyoutPrice,
      long fee,
      long buyerGoldAfter,
      long previousBidderId,
      long previousBid,
      String refundTarget,
      long refundTargetAfter,
      String sellerTarget,
      long sellerTargetAfter,
      String requestKey)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    requirePositive(buyoutPrice, "buyoutPrice");
    if (fee < 0L || fee > buyoutPrice) {
      throw new IllegalArgumentException("Invalid auction fee: " + fee);
    }
    long net = Math.subtractExact(buyoutPrice, fee);
    requireAccount(sellerTarget, "sellerTarget");
    String escrow = bidEscrowAccount(listingId);
    var ledger = new UnifiedGameLedgerRepository(conn, OPCODE_AUCTION_SETTLE, requestKey);

    if (previousBidderId == buyerId && previousBid > 0L) {
      long topUp = Math.subtractExact(buyoutPrice, previousBid);
      if (topUp > 0L) {
        ledger.transfer(
            player(buyerId), escrow, ASSET_GOLD, 0L, topUp, buyerGoldAfter, buyoutPrice);
      }
      disburseFromEscrow(conn, ledger, escrow, net, fee, sellerTarget, sellerTargetAfter);
      return;
    }

    if (previousBidderId > 0L && previousBid > 0L) {
      requireAccount(refundTarget, "refundTarget");
      ledger.transfer(escrow, refundTarget, ASSET_GOLD, 0L, previousBid, 0L, refundTargetAfter);
    }
    if (net > 0L) {
      ledger.transfer(
          player(buyerId), sellerTarget, ASSET_GOLD, 0L, net, buyerGoldAfter + fee, sellerTargetAfter);
    }
    if (fee > 0L) {
      ledger.consume(buyerId, AuctionEscrow.AUCTION_FEE_SINK, ASSET_GOLD, 0L, fee, buyerGoldAfter);
    }
  }

  /**
   * Posts double-entry won-on-expiry settlement from escrow:auction:bid:<listingId>.
   * Credits sellerTarget (or system:orphan_escrow when seller is hard-deleted) and system:auction_fee.
   */
  public static void recordWonExpiredSettlement(
      Connection conn,
      long listingId,
      long winningBid,
      long fee,
      boolean sellerExists,
      String sellerTarget,
      long sellerTargetAfter,
      String requestKey)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    requirePositive(winningBid, "winningBid");
    if (fee < 0L || fee > winningBid) {
      throw new IllegalArgumentException("Invalid auction fee: " + fee);
    }
    long net = Math.subtractExact(winningBid, fee);
    String escrow = bidEscrowAccount(listingId);
    var ledger = new UnifiedGameLedgerRepository(conn, OPCODE_AUCTION_BID, requestKey);
    if (sellerExists) {
      requireAccount(sellerTarget, "sellerTarget");
      disburseFromEscrow(conn, ledger, escrow, net, fee, sellerTarget, sellerTargetAfter);
      return;
    }
    if (net > 0L) {
      long orphanTotal = incrementSystemBalance(conn, SYSTEM_ORPHAN_ESCROW, net);
      ledger.transfer(escrow, SYSTEM_ORPHAN_ESCROW, ASSET_GOLD, 0L, net, fee, orphanTotal);
    }
    if (fee > 0L) {
      long feeTotal = incrementSystemBalance(conn, SYSTEM_AUCTION_FEE, fee);
      ledger.transfer(escrow, SYSTEM_AUCTION_FEE, ASSET_GOLD, 0L, fee, 0L, feeTotal);
    }
  }

  /**
   * Audits double-entry trial balance, system:auction_fee vs auction_fee_ledger parity,
   * and checks for any dangling negative escrow:auction:* account balances.
   */
  public static ReconciliationReport inspectReconciliation(Connection conn) throws SQLException {
    long journalNet = queryLong(conn, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal");
    long sysFee =
        queryLong(
            conn,
            "SELECT COALESCE(balance, 0) FROM economy_system_account WHERE account=? AND asset=?",
            SYSTEM_AUCTION_FEE,
            ASSET_GOLD);
    long ledgerFee =
        queryLong(conn, "SELECT COALESCE(SUM(fee_amount), 0) FROM auction_fee_ledger");
    String escrowSql = """
        SELECT COUNT(*), COALESCE(MIN(net_balance), 0)
        FROM (
          SELECT CASE WHEN side = -1 THEN source_account ELSE sink_account END AS account,
                 SUM(delta_amount) AS net_balance
          FROM economy_double_entry_journal
          WHERE asset_type = ?
          GROUP BY account
        )
        WHERE account GLOB 'escrow:auction:*' AND net_balance < 0
        """;
    int negativeCount = 0;
    long minBalance = 0L;
    try (PreparedStatement ps = conn.prepareStatement(escrowSql)) {
      ps.setString(1, ASSET_GOLD);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          negativeCount = rs.getInt(1);
          minBalance = rs.getLong(2);
        }
      }
    }
    return new ReconciliationReport(journalNet, sysFee, ledgerFee, negativeCount, minBalance);
  }

  private static void disburseFromEscrow(
      Connection conn,
      UnifiedGameLedgerRepository ledger,
      String escrow,
      long net,
      long fee,
      String sellerTarget,
      long sellerTargetAfter)
      throws SQLException {
    if (net > 0L) {
      ledger.transfer(escrow, sellerTarget, ASSET_GOLD, 0L, net, fee, sellerTargetAfter);
    }
    if (fee > 0L) {
      long feeTotal = incrementSystemBalance(conn, SYSTEM_AUCTION_FEE, fee);
      ledger.transfer(escrow, SYSTEM_AUCTION_FEE, ASSET_GOLD, 0L, fee, 0L, feeTotal);
    }
  }

  private static long incrementSystemBalance(Connection conn, String account, long delta)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(SYSTEM_BALANCE_SQL)) {
      ps.setString(1, account);
      ps.setString(2, ASSET_GOLD);
      ps.setLong(3, delta);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Failed to update economy_system_account for " + account);
        }
        return rs.getLong(1);
      }
    }
  }

  private static long queryLong(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static <T extends Throwable> T findCause(Throwable failure, Class<T> target) {
    Throwable cursor = failure;
    int depth = 0;
    while (cursor != null && depth < 16) {
      if (target.isInstance(cursor)) {
        return target.cast(cursor);
      }
      cursor = cursor.getCause();
      depth++;
    }
    return null;
  }

  private static void requirePositive(long value, String name) {
    if (value <= 0L) {
      throw new IllegalArgumentException(name + " must be positive: " + value);
    }
  }

  private static void requireAccount(String account, String name) {
    if (account == null || account.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }
}
