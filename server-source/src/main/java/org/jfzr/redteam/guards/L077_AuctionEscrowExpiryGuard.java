// 【职责】封装材料托管拍卖撤单的到期时间窗校验与带 AND expires > ? 条件的双表原子删行守卫。
// 【上下游】供 AuctionEscrow.settle（L167）与 AuctionEscrow.release（L375-L376）复用调用方 SQLite 事务连接。
// 【线程与不变量】无状态纯静态工具类；维持撤单窗口 nowEpochSec < expiresEpochSec 与过期扫描 expires <= nowEpochSec 严格互斥。
// 【验证入口】运行 org.jfzr.redteam.guards.L077_AuctionEscrowExpiryGuard 自检或 L077_AuctionEscrowExpiryRaceTest 32 线程压测。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;

/**
 * Stateless expiry-boundary guard for material auction escrow cancellation (L077).
 * Prevents seller cancellations at or after {@code expires} from preempting {@code expireListings}.
 */
public final class L077_AuctionEscrowExpiryGuard {
  private static final String EXPIRED_LISTING_MSG = "Invalid or expired player listing";
  private static final String DELETE_P9_TRADE_SQL =
      "DELETE FROM p9_trades WHERE oid=? AND qty=? AND expires>?";
  private static final String DELETE_ESCROW_SQL =
      "DELETE FROM economy_auction_escrow WHERE oid=? AND qty=? AND expires>?";

  private L077_AuctionEscrowExpiryGuard() {}

  /**
   * Returns true iff {@code nowEpochSec} is strictly before {@code expiresEpochSec}.
   * Forms an exact disjoint partition with {@code AuctionEscrow.expireListings} ({@code expires <= now}).
   */
  public static boolean isCancelableBeforeExpiry(long nowEpochSec, long expiresEpochSec) {
    return nowEpochSec < expiresEpochSec;
  }

  /**
   * Single-line guard for {@code AuctionEscrow.settle} (L167): rejects cancellation or settlement
   * once {@code nowEpochSec >= expiresEpochSec}.
   */
  public static void assertCancelableBeforeExpiry(long nowEpochSec, long expiresEpochSec) {
    if (!isCancelableBeforeExpiry(nowEpochSec, expiresEpochSec)) {
      throw new IllegalArgumentException(EXPIRED_LISTING_MSG);
    }
  }

  /**
   * Atomically deletes an unexpired escrow lot from both {@code p9_trades} and
   * {@code economy_auction_escrow} with {@code AND expires > ?}.
   *
   * @return true if both tables deleted exactly 1 row; false if {@code p9_trades} matched 0 rows
   * @throws IllegalArgumentException if arguments are invalid or table drift is detected
   */
  public static boolean tryDeleteUnexpiredEscrowRows(
      Connection conn, long oid, int expectedQty, long nowEpochSec) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (oid <= 0L || expectedQty <= 0) {
      throw new IllegalArgumentException(
          "Invalid escrow delete arguments: oid=" + oid + ", expectedQty=" + expectedQty);
    }
    int tradeDeleted = executeDelete(conn, DELETE_P9_TRADE_SQL, oid, expectedQty, nowEpochSec);
    if (tradeDeleted == 0) {
      return false;
    }
    int escrowDeleted = executeDelete(conn, DELETE_ESCROW_SQL, oid, expectedQty, nowEpochSec);
    if (tradeDeleted != 1 || escrowDeleted != 1) {
      throw new IllegalArgumentException(EXPIRED_LISTING_MSG);
    }
    return true;
  }

  /**
   * Single-line guard for {@code AuctionEscrow.release} (L375-L376) on non-expiry paths:
   * atomically deletes both escrow tables with {@code AND expires > ?} or throws.
   */
  public static void deleteUnexpiredEscrowRows(
      Connection conn, long oid, int expectedQty, long nowEpochSec) throws SQLException {
    if (!tryDeleteUnexpiredEscrowRows(conn, oid, expectedQty, nowEpochSec)) {
      throw new IllegalArgumentException(EXPIRED_LISTING_MSG);
    }
  }

  private static int executeDelete(
      Connection conn, String sql, long oid, int expectedQty, long nowEpochSec)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, oid);
      stmt.setInt(2, expectedQty);
      stmt.setLong(3, nowEpochSec);
      return stmt.executeUpdate();
    }
  }

  /** Independent self-test verifying boundary predicates and real SQLite atomic delete guards. */
  public static boolean selfTest() {
    verifyBoundaryPredicates();
    verifySqliteAtomicDelete();
    return true;
  }

  private static void verifyBoundaryPredicates() {
    check(isCancelableBeforeExpiry(999L, 1_000L), "now < expires must be allowed");
    check(!isCancelableBeforeExpiry(1_000L, 1_000L), "now == expires must be rejected");
    check(!isCancelableBeforeExpiry(1_001L, 1_000L), "now > expires must be rejected");
    check(isCancelableBeforeExpiry(Long.MIN_VALUE, 0L), "MIN_VALUE < 0 must not overflow");
    check(!isCancelableBeforeExpiry(Long.MAX_VALUE, Long.MAX_VALUE), "MAX_VALUE == MAX_VALUE rejected");
    assertCancelableBeforeExpiry(999L, 1_000L);
    expectIllegalArgument(() -> assertCancelableBeforeExpiry(1_000L, 1_000L), "exact expiry throws");
    expectIllegalArgument(() -> assertCancelableBeforeExpiry(1_001L, 1_000L), "past expiry throws");
  }

  private static void verifySqliteAtomicDelete() {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      createSelfTestSchema(conn);
      seedEscrowRow(conn, 1L, 3, 2_000L, 2_000L);
      seedEscrowRow(conn, 2L, 4, 2_000L, 2_000L);
      seedEscrowRow(conn, 3L, 5, 2_000L, 1_500L);

      check(!tryDeleteUnexpiredEscrowRows(conn, 1L, 3, 2_000L), "now == expires must delete 0");
      check(!tryDeleteUnexpiredEscrowRows(conn, 1L, 3, 2_001L), "now > expires must delete 0");
      check(countRows(conn, "p9_trades", 1L) == 1L, "expired p9_trades row preserved");
      check(countRows(conn, "economy_auction_escrow", 1L) == 1L, "expired escrow row preserved");

      check(!tryDeleteUnexpiredEscrowRows(conn, 2L, 99, 1_999L), "qty mismatch must delete 0");
      deleteUnexpiredEscrowRows(conn, 2L, 4, 1_999L);
      check(countRows(conn, "p9_trades", 2L) == 0L, "unexpired p9_trades row deleted");
      check(countRows(conn, "economy_auction_escrow", 2L) == 0L, "unexpired escrow row deleted");

      expectIllegalArgument(
          () -> deleteUnexpiredEscrowRows(conn, 1L, 3, 2_000L), "assert delete throws on expiry");
      expectIllegalArgument(
          () -> tryDeleteUnexpiredEscrowRows(conn, 3L, 5, 1_600L), "drifted escrow expiry throws");
      expectIllegalArgument(
          () -> tryDeleteUnexpiredEscrowRows(conn, 0L, 1, 1_000L), "non-positive oid throws");
      expectIllegalArgument(
          () -> tryDeleteUnexpiredEscrowRows(conn, 1L, 0, 1_000L), "non-positive qty throws");
    } catch (SQLException failure) {
      throw new IllegalStateException("L077_AuctionEscrowExpiryGuard selfTest SQLite failure", failure);
    }
  }

  private static void createSelfTestSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE p9_trades ("
              + "oid INTEGER PRIMARY KEY, owner INTEGER NOT NULL, item TEXT NOT NULL,"
              + "qty INTEGER NOT NULL, price INTEGER NOT NULL, expires INTEGER NOT NULL)");
      stmt.execute(
          "CREATE TABLE economy_auction_escrow ("
              + "oid INTEGER PRIMARY KEY, seller INTEGER NOT NULL, item_uid INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL, qty INTEGER NOT NULL, price INTEGER NOT NULL,"
              + "expires INTEGER NOT NULL)");
    }
  }

  private static void seedEscrowRow(
      Connection conn, long oid, int qty, long tradeExpires, long escrowExpires)
      throws SQLException {
    try (PreparedStatement t =
        conn.prepareStatement(
            "INSERT INTO p9_trades(oid,owner,item,qty,price,expires) VALUES(?,1,'Material_01',?,100,?)")) {
      t.setLong(1, oid);
      t.setInt(2, qty);
      t.setLong(3, tradeExpires);
      t.executeUpdate();
    }
    try (PreparedStatement e =
        conn.prepareStatement(
            "INSERT INTO economy_auction_escrow(oid,seller,item_uid,item_id,qty,price,expires) "
                + "VALUES(?,1,?,'Material_01',?,100,?)")) {
      e.setLong(1, oid);
      e.setLong(2, 70_000L + oid);
      e.setInt(3, qty);
      e.setLong(4, escrowExpires);
      e.executeUpdate();
    }
  }

  private static long countRows(Connection conn, String table, long oid) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement("SELECT count(*) FROM " + table + " WHERE oid=?")) {
      stmt.setLong(1, oid);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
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
      throw new AssertionError("L077_AuctionEscrowExpiryGuard selfTest failed: " + message);
    }
  }

  public static void main(String[] args) {
    selfTest();
    System.out.println("PASS L077_AuctionEscrowExpiryGuard.selfTest");
  }
}
