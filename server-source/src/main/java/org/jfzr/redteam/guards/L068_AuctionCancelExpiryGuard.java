// 【职责】封装拍卖撤单的到期时间窗互斥守卫与带 expires_at > ? 约束的原子 CAS SQL 模板（L068）。
// 【上下游】供 Phase9Auction.cancelListing/executeCancel 与 AuctionMarket.settleDisplayedListing 接线，复用调用方 SQLite 事务连接。
// 【线程与不变量】纯无状态静态方法；严格保持撤单条件 nowSec < expiresAt 与到期清扫 expires_at <= nowSec 互为补集，零 1 秒真空期。
// 【验证入口】以 python3 server-source/build.py 编译并运行 org.jfzr.redteam.fuzz.L068_AuctionCancelExpiryFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import org.jfzr.feature.Phase9Auction;

/**
 * 拍卖撤单到期时间窗防线胶囊（L068）。
 * 防止已到期但尚未被清扫的挂牌在过期窗口内被卖家撤单置为 CANCELLED，确保其严格流转至 EXPIRED 清扫链路。
 */
public final class L068_AuctionCancelExpiryGuard {
  /** 对应 Phase9Auction.java:L500 的最小 CAS SQL 模板，补齐 AND expires_at > ? 约束。 */
  public static final String CANCEL_CAS_SQL =
      "UPDATE auction_listings SET status='CANCELLED' "
          + "WHERE listing_id=? AND status='ACTIVE' AND current_bidder_id=0 AND expires_at>?";

  /** 带卖家归属与到期时间窗双重原子约束的撤单 CAS SQL 模板。 */
  public static final String CANCEL_OWNED_CAS_SQL =
      "UPDATE auction_listings SET status='CANCELLED' "
          + "WHERE listing_id=? AND seller_id=? AND status='ACTIVE' "
          + "AND current_bidder_id=0 AND expires_at>?";

  private L068_AuctionCancelExpiryGuard() {}

  /**
   * 判定给定时间戳是否位于允许撤单的时间窗内（严格小于 expiresAt）。
   * 与 Phase9Auction.executeBid/executeBuyout（nowSec < expiresAt）一致，
   * 且与 AuctionListingStore.expiredAfter（expires_at <= nowSec）构成严格互斥划分。
   */
  public static boolean canCancelAt(long nowSec, long expiresAt) {
    return nowSec < expiresAt;
  }

  /**
   * 判定给定时间戳是否已归属到期清扫链路（expiresAt <= nowSec）。
   * 在任意 (nowSec, expiresAt) 下恒满足 canCancelAt(nowSec, expiresAt) ^ belongsToExpirySweep(nowSec, expiresAt)。
   */
  public static boolean belongsToExpirySweep(long nowSec, long expiresAt) {
    return expiresAt <= nowSec;
  }

  /** 校验当前时间戳严格小于挂牌到期时间；若已到期（含 nowSec == expiresAt），抛出 IllegalArgumentException。 */
  public static void requireCancelableTimeWindow(long nowSec, long expiresAt) {
    if (!canCancelAt(nowSec, expiresAt)) {
      throw new IllegalArgumentException(
          "Auction listing expired for cancellation: nowSec="
              + nowSec
              + ", expiresAt="
              + expiresAt);
    }
  }

  /**
   * 校验挂牌快照是否满足撤单前置条件：状态 ACTIVE、卖家匹配、无出价者且未到期（nowSec < expiresAt）。
   */
  public static void requireCancelableListing(
      Phase9Auction.Listing listing, long sellerId, long nowSec) {
    if (listing == null || sellerId <= 0L) {
      throw new IllegalArgumentException("Invalid auction listing or sellerId=" + sellerId);
    }
    if (!"ACTIVE".equals(listing.status())
        || listing.sellerId() != sellerId
        || listing.currentBidderId() != 0L) {
      throw new IllegalArgumentException(
          "Auction listing not cancelable: listingId="
              + listing.listingId()
              + ", status="
              + listing.status()
              + ", sellerId="
              + listing.sellerId()
              + ", currentBidderId="
              + listing.currentBidderId());
    }
    requireCancelableTimeWindow(nowSec, listing.expiresAt());
  }

  /**
   * 在调用方事务连接内执行带 expires_at > ? 的原子撤单 CAS，返回受影响行数（1=撤单成功，0=已过期/已出价/非本人/非活跃）。
   */
  public static int executeCancelCas(
      Connection conn, long listingId, long sellerId, long nowSec) throws SQLException {
    if (conn == null || listingId <= 0L || sellerId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid auction cancel CAS arguments: listingId="
              + listingId
              + ", sellerId="
              + sellerId);
    }
    try (PreparedStatement stmt = conn.prepareStatement(CANCEL_OWNED_CAS_SQL)) {
      stmt.setLong(1, listingId);
      stmt.setLong(2, sellerId);
      stmt.setLong(3, nowSec);
      return stmt.executeUpdate();
    }
  }

  /**
   * 供 Phase9Auction.executeCancel 1 行接线的原子断言入口：未命中未过期活跃无出价挂牌时抛出 IllegalArgumentException。
   */
  public static void assertCancelCas(
      Connection conn, long listingId, long sellerId, long nowSec) throws SQLException {
    int updated = executeCancelCas(conn, listingId, sellerId, nowSec);
    if (updated != 1) {
      throw new IllegalArgumentException(
          "Auction cancellation rejected by expiry/state CAS guard: listingId="
              + listingId
              + ", sellerId="
              + sellerId
              + ", nowSec="
              + nowSec);
    }
  }
}
