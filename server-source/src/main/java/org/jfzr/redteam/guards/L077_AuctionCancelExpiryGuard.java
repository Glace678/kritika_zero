// 【职责】封装拍卖撤单的到期时间窗校验与带 expires_at > ? 条件的原子 SQL CAS 守卫。
// 【上下游】由 Phase9Auction.executeCancel 与 AuctionMarket.settleDisplayedListing 调用，复用调用方 SQLite 事务连接。
// 【线程与不变量】完全无状态且零外部新依赖；严格维持 nowSec < expiresAt 与过期清扫 expires_at <= nowSec 互斥。
// 【验证入口】运行 org.jfzr.redteam.guards.L077_AuctionCancelExpiryGuard 自检或 AuctionBidCancelRaceTest 32 线程回归。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

/**
 * Stateless expiry-window guard for auction listing cancellation (L077).
 * Ensures cancellation cannot hijack an expired listing away from the EXPIRED settlement pipeline.
 */
public final class L077_AuctionCancelExpiryGuard {
  private static final String ATOMIC_CANCEL_SQL =
      "UPDATE auction_listings SET status='CANCELLED' "
          + "WHERE listing_id=? AND seller_id=? AND status='ACTIVE' "
          + "AND current_bidder_id=0 AND expires_at>?";

  private L077_AuctionCancelExpiryGuard() {}

  /**
   * Returns true iff {@code nowSec} is strictly before {@code expiresAt}.
   * Mirrors {@code AuctionListingStore.expiredAfter} ({@code expires_at <= nowSec}) as an exact partition.
   */
  public static boolean isWithinCancelWindow(long nowSec, long expiresAt) {
    return nowSec < expiresAt;
  }

  /**
   * Rejects cancellation attempts at or after {@code expiresAt} with {@link IllegalArgumentException}.
   */
  public static void requireWithinCancelWindow(long nowSec, long expiresAt) {
    if (!isWithinCancelWindow(nowSec, expiresAt)) {
      throw new IllegalArgumentException(
          "Auction listing already expired for cancellation: nowSec="
              + nowSec
              + ", expiresAt="
              + expiresAt);
    }
  }

  /**
   * Atomically transitions an active, unbid, unexpired listing owned by {@code sellerId} to CANCELLED.
   *
   * @return updated row count (1 on success, 0 if expired/bid/not owned/non-active)
   */
  public static int tryCancelUnexpiredListing(
      Connection conn, long listingId, long sellerId, long nowSec) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (listingId <= 0L || sellerId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid auction cancel guard arguments: listingId="
              + listingId
              + ", sellerId="
              + sellerId);
    }
    try (PreparedStatement stmt = conn.prepareStatement(ATOMIC_CANCEL_SQL)) {
      stmt.setLong(1, listingId);
      stmt.setLong(2, sellerId);
      stmt.setLong(3, nowSec);
      return stmt.executeUpdate();
    }
  }

  /**
   * Single-line wiring entry for {@code Phase9Auction.executeCancel}: performs the atomic SQL CAS
   * with {@code expires_at > ?} and throws {@link IllegalArgumentException} if no row was updated.
   */
  public static void assertAtomicCancelUnexpired(
      Connection conn, long listingId, long sellerId, long nowSec) throws SQLException {
    int updated = tryCancelUnexpiredListing(conn, listingId, sellerId, nowSec);
    if (updated != 1) {
      throw new IllegalArgumentException(
          "Auction cancellation rejected by expiry/state guard: listingId="
              + listingId
              + ", sellerId="
              + sellerId
              + ", nowSec="
              + nowSec);
    }
  }

  /**
   * Independent self-test verifying window boundary predicates and real SQLite atomic CAS behavior.
   */
  public static boolean selfTest() {
    verifyWindowPredicates();
    verifySqliteAtomicCas();
    return true;
  }

  private static void verifyWindowPredicates() {
    check(isWithinCancelWindow(999L, 1000L), "nowSec < expiresAt must be allowed");
    check(!isWithinCancelWindow(1000L, 1000L), "nowSec == expiresAt must be rejected");
    check(!isWithinCancelWindow(1001L, 1000L), "nowSec > expiresAt must be rejected");
    check(isWithinCancelWindow(Long.MIN_VALUE, 0L), "MIN_VALUE < 0 must not overflow");
    check(!isWithinCancelWindow(Long.MAX_VALUE, Long.MAX_VALUE), "MAX_VALUE == MAX_VALUE rejected");
    requireWithinCancelWindow(999L, 1000L);
    expectIllegalArgument(() -> requireWithinCancelWindow(1000L, 1000L), "exact expiry rejected");
    expectIllegalArgument(() -> requireWithinCancelWindow(1001L, 1000L), "past expiry rejected");
  }

  private static void verifySqliteAtomicCas() {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      createSelfTestSchema(conn);
      seedListing(conn, 1L, 101L, 0L, 2000L, "ACTIVE");
      seedListing(conn, 2L, 101L, 0L, 2000L, "ACTIVE");
      seedListing(conn, 3L, 101L, 202L, 3000L, "ACTIVE");
      seedListing(conn, 4L, 101L, 0L, 3000L, "EXPIRED");

      check(tryCancelUnexpiredListing(conn, 1L, 101L, 2000L) == 0, "exact expiry must not cancel");
      check(tryCancelUnexpiredListing(conn, 1L, 101L, 2001L) == 0, "past expiry must not cancel");
      check("ACTIVE".equals(readStatus(conn, 1L)), "listing 1 must remain ACTIVE");

      check(tryCancelUnexpiredListing(conn, 2L, 999L, 1999L) == 0, "wrong seller must not cancel");
      assertAtomicCancelUnexpired(conn, 2L, 101L, 1999L);
      check("CANCELLED".equals(readStatus(conn, 2L)), "unexpired unbid listing must cancel");

      check(tryCancelUnexpiredListing(conn, 3L, 101L, 1999L) == 0, "bid listing must not cancel");
      check(tryCancelUnexpiredListing(conn, 4L, 101L, 1999L) == 0, "expired row must not cancel");
      expectIllegalArgument(
          () -> assertAtomicCancelUnexpired(conn, 1L, 101L, 2000L), "assert must throw on expiry");
      expectIllegalArgument(
          () -> tryCancelUnexpiredListing(conn, 0L, 101L, 1999L), "non-positive listingId throws");
    } catch (SQLException failure) {
      throw new IllegalStateException("L077 guard self-test SQLite failure", failure);
    }
  }

  private static void createSelfTestSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE auction_listings ("
              + "listing_id INTEGER PRIMARY KEY, seller_id INTEGER NOT NULL,"
              + "current_bidder_id INTEGER NOT NULL DEFAULT 0,"
              + "expires_at INTEGER NOT NULL, status TEXT NOT NULL)");
    }
  }

  private static void seedListing(
      Connection conn, long listingId, long sellerId, long bidderId, long expiresAt, String status)
      throws SQLException {
    String sql =
        "INSERT INTO auction_listings(listing_id,seller_id,current_bidder_id,expires_at,status) "
            + "VALUES(?,?,?,?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, listingId);
      stmt.setLong(2, sellerId);
      stmt.setLong(3, bidderId);
      stmt.setLong(4, expiresAt);
      stmt.setString(5, status);
      stmt.executeUpdate();
    }
  }

  private static String readStatus(Connection conn, long listingId) throws SQLException {
    String sql = "SELECT status FROM auction_listings WHERE listing_id=?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, listingId);
      try (ResultSet rows = stmt.executeQuery()) {
        check(rows.next(), "listing must exist: " + listingId);
        return rows.getString(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingCheck {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingCheck action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(label + " threw unexpected exception: " + unexpected, unexpected);
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L077_AuctionCancelExpiryGuard selfTest failed: " + message);
    }
  }

  public static void main(String[] args) {
    selfTest();
    System.out.println("PASS L077_AuctionCancelExpiryGuard.selfTest");
  }
}
