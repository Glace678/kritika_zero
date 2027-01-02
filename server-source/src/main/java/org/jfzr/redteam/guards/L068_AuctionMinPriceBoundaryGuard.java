/* 【职责】无状态拍卖 1 金最低挂单与竞价边界防线胶囊，阻断计税保底 1 金导致的买断死锁与 100% 税费没收。
 * 【上下游】独立零冲突防御胶囊，复用 L068_AuctionFeeGuard；供次日接线 AuctionMarket、AuctionEscrow、Phase9Auction 单行调用。
 * 【线程/不变量】纯无状态静态方法，线程安全；feeBps > 0 时强制单价/起拍价/一口价/竞价 >= 2 以保障拆单至 1 件仍满足 sellerNet > 0，feeBps == 0 维持 >= 1。
 * 【验证入口】执行 org.jfzr.redteam.fuzz.L068_AuctionMinPriceBoundaryTest 验证实弹复现、边界拦截、免税放行与历史旧单判定。
 */
package org.jfzr.redteam.guards;

public final class L068_AuctionMinPriceBoundaryGuard {
  public static final long MAX_UNIT_PRICE = 1_000_000L;
  public static final long MAX_FULL_LISTING_PRICE = Integer.MAX_VALUE;

  public enum LegacySettlementAction {
    SETTLE_NORMAL,
    LEGACY_ONE_GOLD_FORFEIT_RISK
  }

  public record LegacySettlementDecision(
      LegacySettlementAction action,
      long gross,
      int feeBps,
      long fee,
      long sellerNet,
      boolean requiresFallbackCancel) {
    public boolean canSettleNormally() {
      return action == LegacySettlementAction.SETTLE_NORMAL && !requiresFallbackCancel;
    }
  }

  private L068_AuctionMinPriceBoundaryGuard() {}

  /** 返回指定税率下的最低合法成交/挂单价：feeBps > 0 为 2 金，显式 0 bps 为 1 金。 */
  public static long minValidPrice(int feeBps) {
    return L068_AuctionFeeGuard.minValidGross(feeBps);
  }

  /**
   * 校验材料/单价挂牌入口（AuctionMarket.register / AuctionEscrow.register）：
   * 要求单价满足 [minValidPrice(feeBps), MAX_UNIT_PRICE]，确保任意拆单至最后 1 件时 sellerNet > 0。
   */
  public static void requireValidUnitPrice(long unitPrice, int feeBps) {
    L068_AuctionFeeGuard.requireValidTaxedGross(unitPrice, feeBps);
    if (unitPrice > MAX_UNIT_PRICE) {
      throw new IllegalArgumentException(
          "Auction unit price "
              + unitPrice
              + " exceeds maximum allowed unit price "
              + MAX_UNIT_PRICE);
    }
  }

  /**
   * 校验全品类拍卖挂单入口（Phase9Auction.listItem）：
   * 复用 L068_AuctionFeeGuard.requireValidListingPrices，确保一口价与起拍价均满足税率下限与 32 位上限。
   */
  public static void requireValidFullListing(long buyoutPrice, long startBid, int feeBps) {
    L068_AuctionFeeGuard.requireValidListingPrices(buyoutPrice, startBid, feeBps);
  }

  /** 计算竞价入口（Phase9Auction.executeBid）允许的最低出价，确保首笔竞价不触发 1 金全额没收。 */
  public static long minValidBid(long currentBid, long startBid, int feeBps) {
    long minPrice = minValidPrice(feeBps);
    if (currentBid < 0L || startBid < 0L) {
      throw new IllegalArgumentException(
          "Bid baseline cannot be negative: currentBid=" + currentBid + ", startBid=" + startBid);
    }
    if (currentBid > 0L) {
      return Math.max(minPrice, Math.addExact(currentBid, 1L));
    }
    return Math.max(minPrice, startBid);
  }

  /** 校验竞价出价金额（Phase9Auction.executeBid），拦截 1 金有税出价、低于最小加价及越界出价。 */
  public static void requireValidBid(
      long bidAmount, long currentBid, long startBid, long buyoutPrice, int feeBps) {
    long minBid = minValidBid(currentBid, startBid, feeBps);
    if (bidAmount < minBid || bidAmount > MAX_FULL_LISTING_PRICE) {
      throw new IllegalArgumentException(
          "Bid amount "
              + bidAmount
              + " is out of valid range ["
              + minBid
              + ", "
              + MAX_FULL_LISTING_PRICE
              + "] for feeBps="
              + feeBps);
    }
    if (buyoutPrice > 0L && bidAmount >= buyoutPrice) {
      throw new IllegalArgumentException(
          "Bid amount " + bidAmount + " must be strictly less than buyout price " + buyoutPrice);
    }
  }

  /**
   * 判定历史已上架的 1 金存量 ACTIVE 挂单在结算/到期清扫时的处理策略：
   * - 若按当前税率计算后 sellerNet <= 0（如 gross == 1 && feeBps > 0），返回 LEGACY_ONE_GOLD_FORFEIT_RISK
   *   并标记 requiresFallbackCancel=true，供清扫/结算逻辑安全流拍退物退币，避免抛异常中断或 100% 没收；
   * - 否则校验资金守恒并返回 SETTLE_NORMAL。
   */
  public static LegacySettlementDecision settleOrGuardLegacyOneGold(long gross, int feeBps) {
    minValidPrice(feeBps);
    if (gross <= 0L) {
      throw new IllegalArgumentException("Settlement gross must be positive: " + gross);
    }
    long fee = L068_AuctionFeeGuard.calculateFeeCeil(gross, feeBps);
    long sellerNet = Math.subtractExact(gross, fee);
    if (sellerNet <= 0L) {
      return new LegacySettlementDecision(
          LegacySettlementAction.LEGACY_ONE_GOLD_FORFEIT_RISK, gross, feeBps, fee, 0L, true);
    }
    L068_AuctionFeeGuard.assertConservation(gross, fee, sellerNet);
    return new LegacySettlementDecision(
        LegacySettlementAction.SETTLE_NORMAL, gross, feeBps, fee, sellerNet, false);
  }
}
