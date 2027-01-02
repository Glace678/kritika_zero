// 【职责】封装材料托管拍卖 net >= 0 结算净额判定与零净收益跳卖家打款守卫，对齐普通拍卖与旧版成交契约。
// 【上下游】供 AuctionEscrow.pay（L384-L410）单行接线；下游复用 Phase9Auction.calculateFee、MailService 与 UnifiedGameLedgerRepository。
// 【线程与不变量】无状态静态工具，仅在调用方 SQLite 写事务内执行；严格保持 fee + net == cost，net == 0 时绝不调用 ledger.transfer(..., 0)。
// 【验证入口】运行 org.jfzr.redteam.race.L077_EscrowMinNetBoundaryTest 验证基线拒买复现、边界矩阵与复式账本借贷平衡。

package org.jfzr.redteam.guards;

import static org.jfzr.economy.zenith.UnifiedGameLedgerRepository.player;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.Phase9Auction;

/**
 * Zero-conflict settlement guard capsule for L077:
 * Allows 1-gold material escrow listings (net == 0 after minimum 1-gold fee) to settle cleanly
 * without invoking zero-unit ledger transfers.
 */
public final class L077_EscrowMinNetBoundaryGuard {
  private static final String AUCTION_SENDER = "拍卖行";
  private static final String ASSET_GOLD = "GOLD";
  private static final String GOLD_DELTA_SQL = """
      UPDATE game_character SET gold=gold+?1 WHERE id=?2 AND typeof(gold)='integer'
        AND gold BETWEEN 0 AND 2147483647 AND gold+?1 BETWEEN 0 AND 2147483647 RETURNING gold
      """;
  private static final String POSTED_GOLD_SQL = "SELECT gold FROM game_character WHERE id=?";
  private static final String READ_GOLD_SQL = """
      SELECT gold FROM game_character WHERE id=? AND typeof(gold)='integer'
        AND gold BETWEEN 0 AND 2147483647
      """;
  private static final String READ_GOLD_ACTIVE_SQL = READ_GOLD_SQL + " AND delete_at IS NULL";

  public record SettlementNet(
      long cost,
      int feeBps,
      long fee,
      long net,
      boolean shouldCreditSeller,
      boolean shouldCollectFee) {}

  private L077_EscrowMinNetBoundaryGuard() {}

  public static SettlementNet computeSettlementNet(long cost) {
    return computeSettlementNet(cost, Phase9Auction.feeBps());
  }

  /**
   * Computes auction escrow fee and seller net proceeds while preserving the exact
   * {@link Phase9Auction#calculateFee(long, int)} formula. Accepts {@code net >= 0};
   * when {@code net == 0}, {@code shouldCreditSeller} is {@code false}.
   */
  public static SettlementNet computeSettlementNet(long cost, int feeBps) {
    if (cost <= 0L || cost > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Invalid escrow settlement cost: " + cost);
    }
    if (feeBps < 0) {
      throw new IllegalArgumentException("Invalid auction feeBps: " + feeBps);
    }
    long fee = Phase9Auction.calculateFee(cost, feeBps);
    long net = Math.subtractExact(cost, fee);
    if (fee < 0L || net < 0L || Math.addExact(fee, net) != cost) {
      throw new IllegalArgumentException(
          "Escrow settlement conservation violated: cost=" + cost + ", fee=" + fee + ", net=" + net);
    }
    return new SettlementNet(cost, feeBps, fee, net, net > 0L, fee > 0L);
  }

  public static SettlementNet settleEscrowPayment(
      Connection connection,
      UnifiedGameLedgerRepository ledger,
      long oid,
      int lotQty,
      long seller,
      long buyer,
      long cost)
      throws SQLException {
    return settleEscrowPayment(
        connection, ledger, oid, lotQty, seller, buyer, cost, Phase9Auction.feeBps());
  }

  /**
   * Single-line wiring entry for {@code AuctionEscrow.pay}: deducts {@code cost} from buyer,
   * credits seller (wallet or full-wallet mail fallback) only when {@code net > 0},
   * and posts {@code system:auction_fee} only when {@code fee > 0}.
   */
  public static SettlementNet settleEscrowPayment(
      Connection connection,
      UnifiedGameLedgerRepository ledger,
      long oid,
      int lotQty,
      long seller,
      long buyer,
      long cost,
      int feeBps)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(ledger, "ledger");
    if (oid <= 0L || lotQty <= 0 || seller <= 0L || buyer <= 0L || seller == buyer) {
      throw new IllegalArgumentException("Invalid escrow settlement participants or lot");
    }
    SettlementNet breakdown = computeSettlementNet(cost, feeBps);
    long buyerBalance = querySingleLong(connection, GOLD_DELTA_SQL, -cost, buyer);
    require(querySingleLong(connection, POSTED_GOLD_SQL, buyer) == buyerBalance);
    if (breakdown.shouldCreditSeller()) {
      creditSellerProceeds(connection, ledger, oid, lotQty, seller, buyer, buyerBalance, breakdown);
    }
    if (breakdown.shouldCollectFee()) {
      ledger.consume(buyer, AuctionEscrow.AUCTION_FEE_SINK, ASSET_GOLD, 0L, breakdown.fee(), buyerBalance);
    }
    return breakdown;
  }

  private static void creditSellerProceeds(
      Connection connection,
      UnifiedGameLedgerRepository ledger,
      long oid,
      int lotQty,
      long seller,
      long buyer,
      long buyerBalance,
      SettlementNet breakdown)
      throws SQLException {
    long net = breakdown.net();
    long fee = breakdown.fee();
    String readGoldSql = TradeModels.columnExists(connection, "game_character", "delete_at")
        ? READ_GOLD_ACTIVE_SQL
        : READ_GOLD_SQL;
    long sellerCurrent = querySingleLong(connection, readGoldSql, seller);
    if (net <= (long) Integer.MAX_VALUE - sellerCurrent) {
      long sellerBalance = querySingleLong(connection, GOLD_DELTA_SQL, net, seller);
      require(querySingleLong(connection, POSTED_GOLD_SQL, seller) == sellerBalance);
      ledger.transfer(player(buyer), player(seller), ASSET_GOLD, 0L, net, buyerBalance + fee, sellerBalance);
      return;
    }
    String mailKey = "auction:escrow-proceeds:" + oid + ":" + lotQty;
    long mailId = MailService.deliverCurrencyMail(
        connection,
        seller,
        mailKey,
        "拍卖售出结算",
        "您的材料挂单已成交，因钱包余额已达上限，扣除手续费后收益已随信寄出。",
        Math.toIntExact(net),
        0L,
        0L,
        AUCTION_SENDER,
        "AUCTION");
    require(mailId > 0L);
    ledger.transfer(
        player(buyer), "escrow:mail:" + seller + ":" + mailId, ASSET_GOLD, 0L, net, buyerBalance + fee, net);
  }

  private static long querySingleLong(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        stmt.setObject(i + 1, args[i]);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        require(rows.next());
        long value = rows.getLong(1);
        require(!rows.wasNull() && !rows.next());
        return value;
      }
    }
  }

  private static void require(boolean ok) {
    if (!ok) {
      throw new IllegalArgumentException("Invalid or expired player listing");
    }
  }
}
