// 【职责】封装拍卖行一口价专属挂单（start_bid <= 0）禁拍校验与正常竞价最低加价计算守卫。
// 【上下游】由 Phase9Auction.executeBid（L273）1 行委托调用；输入挂单价格字段与出价金额，输出最低合法出价。
// 【线程与不变量】完全无状态且零外部依赖；严格拒绝 startBid <= 0 的一口价专属挂单竞价，保留 startBid > 0 的原版竞价规则。
// 【验证入口】运行 org.jfzr.redteam.guards.L077_BuyoutOnlyBidGuard 自检或 L077_BuyoutOnlyBidHijackTest 回归套件。

package org.jfzr.redteam.guards;

/**
 * Stateless guard preventing bid hijacking on buyout-only auction listings ({@code startBid <= 0}).
 * Online {@code 0x7373} non-material listings intentionally persist {@code start_bid = 0} to indicate
 * buyout-only mode; this capsule rejects all bids against such listings while preserving normal
 * bidding rules for listings created with {@code start_bid > 0}.
 */
public final class L077_BuyoutOnlyBidGuard {
  private L077_BuyoutOnlyBidGuard() {}

  /**
   * Returns {@code true} iff the listing explicitly supports bidding ({@code startBid > 0}).
   */
  public static boolean isBiddableListing(long startBid) {
    return startBid > 0L;
  }

  /**
   * Computes the minimum accepted bid for a biddable listing.
   * Rejects buyout-only listings ({@code startBid <= 0}) and invalid/overflowing {@code currentBid}.
   */
  public static long computeMinimumBid(long startBid, long currentBid) {
    if (!isBiddableListing(startBid)) {
      throw new IllegalArgumentException(
          "Buyout-only auction listing does not accept bids: startBid=" + startBid);
    }
    if (currentBid < 0L || currentBid >= Integer.MAX_VALUE) {
      throw new IllegalArgumentException(
          "Invalid or saturated currentBid for auction bidding: currentBid=" + currentBid);
    }
    if (currentBid > 0L) {
      return Math.addExact(currentBid, 1L);
    }
    return startBid;
  }

  /**
   * Single-line wiring entry for {@code Phase9Auction.executeBid} (L273).
   * Rejects any bid on buyout-only listings ({@code startBid <= 0}), enforces the buyout ceiling,
   * and verifies {@code bidAmount >= minBid} for normal biddable listings.
   *
   * @return the computed minimum required bid for this listing state
   */
  public static long requireBiddableListing(
      long startBid, long buyoutPrice, long currentBid, long bidAmount) {
    if (!isBiddableListing(startBid)) {
      throw new IllegalArgumentException(
          "Buyout-only auction listing does not accept bids: startBid="
              + startBid
              + ", buyoutPrice="
              + buyoutPrice);
    }
    if (buyoutPrice < 0L || bidAmount <= 0L || bidAmount > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(
          "Invalid auction bid parameters: buyoutPrice="
              + buyoutPrice
              + ", bidAmount="
              + bidAmount);
    }
    if (buyoutPrice > 0L && bidAmount >= buyoutPrice) {
      throw new IllegalArgumentException(
          "Bid amount must be below buyout price: bidAmount="
              + bidAmount
              + ", buyoutPrice="
              + buyoutPrice);
    }
    long minBid = computeMinimumBid(startBid, currentBid);
    if (bidAmount < minBid) {
      throw new IllegalArgumentException(
          "Bid amount below minimum bid: bidAmount=" + bidAmount + ", minBid=" + minBid);
    }
    return minBid;
  }

  /**
   * Independent unit self-test covering buyout-only rejection, boundary checks, and normal bidding.
   */
  public static boolean selfTest() {
    verifyBuyoutOnlyRejection();
    verifyNormalBiddingRules();
    verifyBoundaryErrors();
    return true;
  }

  private static void verifyBuyoutOnlyRejection() {
    check(!isBiddableListing(0L), "startBid=0 must not be biddable");
    check(!isBiddableListing(-1L), "negative startBid must not be biddable");
    check(isBiddableListing(1L), "positive startBid must be biddable");

    expectIllegalArgument(
        () -> requireBiddableListing(0L, 1_000_000L, 0L, 1L),
        "1-gold hijack on 1,000,000 buyout-only listing must be rejected");
    expectIllegalArgument(
        () -> requireBiddableListing(0L, 1_000_000L, 0L, 999_999L),
        "high bid on buyout-only listing must be rejected");
    expectIllegalArgument(
        () -> requireBiddableListing(-100L, 50_000L, 0L, 100L),
        "negative startBid listing must be rejected");
    expectIllegalArgument(
        () -> computeMinimumBid(0L, 0L), "computeMinimumBid must reject startBid=0");
  }

  private static void verifyNormalBiddingRules() {
    check(computeMinimumBid(500L, 0L) == 500L, "initial minBid equals startBid");
    check(computeMinimumBid(500L, 500L) == 501L, "subsequent minBid equals currentBid + 1");

    check(
        requireBiddableListing(500L, 10_000L, 0L, 500L) == 500L,
        "exact startBid accepted on first bid");
    check(
        requireBiddableListing(500L, 10_000L, 500L, 501L) == 501L,
        "currentBid + 1 accepted on outbid");
    check(
        requireBiddableListing(500L, 0L, 0L, 1_000_000L) == 500L,
        "bid-only listing (buyoutPrice=0) accepts any bid >= startBid");
  }

  private static void verifyBoundaryErrors() {
    expectIllegalArgument(
        () -> requireBiddableListing(500L, 10_000L, 0L, 499L),
        "bid below startBid must be rejected");
    expectIllegalArgument(
        () -> requireBiddableListing(500L, 10_000L, 500L, 500L),
        "bid equal to currentBid must be rejected");
    expectIllegalArgument(
        () -> requireBiddableListing(500L, 10_000L, 0L, 10_000L),
        "bid equal to buyoutPrice must be rejected");
    expectIllegalArgument(
        () -> requireBiddableListing(500L, 10_000L, 0L, 10_001L),
        "bid above buyoutPrice must be rejected");
    expectIllegalArgument(
        () -> requireBiddableListing(500L, -1L, 0L, 500L),
        "negative buyoutPrice must be rejected");
    expectIllegalArgument(
        () -> requireBiddableListing(500L, 0L, -1L, 500L),
        "negative currentBid must be rejected");
    expectIllegalArgument(
        () -> requireBiddableListing(500L, 0L, 0L, (long) Integer.MAX_VALUE + 1L),
        "bid exceeding Integer.MAX_VALUE must be rejected");
    expectIllegalArgument(
        () -> computeMinimumBid(500L, Integer.MAX_VALUE),
        "saturated currentBid must be rejected");
  }

  private static void expectIllegalArgument(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L077_BuyoutOnlyBidGuard selfTest failed: " + message);
    }
  }

  public static void main(String[] args) {
    selfTest();
    System.out.println("PASS L077_BuyoutOnlyBidGuard.selfTest");
  }
}
